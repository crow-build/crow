package crow.ui.node

import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Color
import android.graphics.Path
import android.graphics.RenderNode
import android.graphics.RuntimeShader
import android.os.Build
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Box
import crow.ui.Brush
import crow.ui.Canvas
import crow.ui.Column
import crow.ui.LinearGradient
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.ShaderBrush
import crow.ui.Shape
import crow.ui.SolidColor
import crow.ui.Stroke
import crow.ui.TileMode
import crow.ui.VerticalScroll
import crow.ui.background
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.padding
import crow.ui.size
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Tests for [Brush] (`SolidColor`, `LinearGradient`, `RadialGradient`, `ShaderBrush`), per-node
 * shader caching, reactive uniform tracking, `uTime` motion-clock lifecycle, `DrawScope` brush
 * overloads, `Modifier.background(brush, shape)`, and API < 33 fallback.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ShaderTest {
    private val Red = 0xFFFF0000.toInt()
    private val Green = 0xFF00FF00.toInt()
    private val Blue = 0xFF0000FF.toInt()
    private val White = 0xFFFFFFFF.toInt()

    private fun HeadlessApp.pixels(): Bitmap {
        val bitmap = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
        host.draw(AndroidCanvas(bitmap))
        return bitmap
    }

    /**
     * Draws the host into a hardware-accelerated RecordingCanvas (required by Android's
     * RuntimeShader).
     */
    private fun HeadlessApp.drawHardware() {
        val rn = RenderNode("shader-test-hw")
        rn.setPosition(0, 0, widthPx, heightPx)
        val c = rn.beginRecording()
        try {
            host.draw(c)
        } finally {
            rn.endRecording()
        }
    }

    @Test
    fun portableBrushesRenderInBackgroundAndDrawScope() {
        val solid = Brush.solid(Red)
        val linear = Brush.horizontalGradient(listOf(Red, Blue))
        val radial = Brush.radialGradient(listOf(White, Blue))

        headless(widthDp = 120, heightDp = 120, density = 1f) {
                Column {
                    Row {
                        Box(Modifier.size(40.dp).background(solid))
                        Box(Modifier.size(40.dp).background(linear))
                        Box(Modifier.size(40.dp).background(radial, shape = Shape.Circle))
                    }
                    // All DrawScope brush overloads render without leaking paint.shader onto later
                    // solid draws.
                    Canvas(Modifier.size(120.dp, 80.dp)) {
                        drawRect(solid, left = 0f, top = 0f, right = 20f, bottom = 20f)
                        strokeRect(
                            linear,
                            strokeWidth = 2f,
                            left = 22f,
                            top = 2f,
                            right = 38f,
                            bottom = 18f,
                        )
                        drawRoundRect(
                            linear,
                            cornerRadius = 4f,
                            left = 40f,
                            top = 0f,
                            right = 60f,
                            bottom = 20f,
                        )
                        drawCircle(radial, radius = 10f, centerX = 70f, centerY = 10f)
                        drawOval(linear, left = 80f, top = 0f, right = 100f, bottom = 20f)
                        drawLine(
                            linear,
                            startX = 0f,
                            startY = 30f,
                            endX = 40f,
                            endY = 30f,
                            strokeWidth = 4f,
                        )
                        drawArc(
                            linear,
                            startAngle = 0f,
                            sweepAngle = 180f,
                            useCenter = true,
                            left = 45f,
                            top = 22f,
                            right = 75f,
                            bottom = 52f,
                        )
                        val tri =
                            Path().apply {
                                moveTo(90f, 25f)
                                lineTo(110f, 25f)
                                lineTo(100f, 45f)
                                close()
                            }
                        drawPath(tri, solid)
                        // Solid color draw right after brush draws must not inherit a stale shader.
                        drawRect(Green, left = 0f, top = 55f, right = 20f, bottom = 75f)
                        drawRoundRect(
                            linear,
                            cornerRadius = 3f,
                            left = 25f,
                            top = 55f,
                            right = 45f,
                            bottom = 75f,
                            style = Stroke(2f),
                        )
                    }
                }
            }
            .use { app ->
                app.settle()
                val px = app.pixels()
                // Top row: solid red, horizontal red->blue, radial white->blue in circle.
                assertEquals(Red, px.getPixel(10, 10))
                val leftGrad = px.getPixel(42, 20)
                val rightGrad = px.getPixel(78, 20)
                assertTrue(
                    Color.red(leftGrad) > Color.blue(leftGrad),
                    "left side of red->blue gradient should be reddish",
                )
                assertTrue(
                    Color.blue(rightGrad) > Color.red(rightGrad),
                    "right side of red->blue gradient should be bluish",
                )
                // Circle corner outside radial circle is transparent; center is bright.
                assertEquals(0, px.getPixel(81, 1))
                val radialCenter = px.getPixel(100, 20)
                assertTrue(Color.red(radialCenter) > 200 && Color.green(radialCenter) > 200)
                // Bottom canvas: solid green after brush draws is pure green (no leaked shader).
                assertEquals(Green, px.getPixel(10, 105))
            }
    }

    @Suppress("CR4004") // Robolectric's native SkSL rejects AGSL's `layout(color)` qualifier.
    @Test
    fun shaderBrushUniformsTrackSignalsAndReRecordOnlyThatNode() {
        val agsl =
            """
            uniform float2 uRes;
            uniform float uMix;
            uniform half4 uTint;
            half4 main(float2 fragCoord) {
                half4 base = half4(0.0, 0.0, 1.0, 1.0);
                return mix(base, uTint, uMix);
            }
            """
                .trimIndent()

        var mixAmount by signal(0f)
        var tint by signal(Red)
        var unrelated by signal(0)
        var uniformRuns = 0
        var lastWidth = 0f
        var lastHeight = 0f
        var lastMix = -1f
        var lastTint = 0
        var siblingDraws = 0

        val brush =
            ShaderBrush(agsl = agsl, fallback = SolidColor(Green)) {
                uniformRuns++
                lastWidth = width
                lastHeight = height
                lastMix = mixAmount
                lastTint = tint
                float2("uRes", width, height)
                float("uMix", mixAmount)
                color("uTint", tint)
            }

        headless(widthDp = 100, heightDp = 100, density = 1f) {
                Column {
                    Box(Modifier.size(40.dp).background(brush))
                    Canvas(Modifier.size(40.dp)) {
                        siblingDraws++
                        drawRect(Blue)
                    }
                }
            }
            .use { app ->
                app.settle()
                // Software canvas gracefully draws the fallback without crashing.
                assertEquals(Green, app.pixels().getPixel(20, 20))
                assertEquals(0, uniformRuns)

                // Hardware canvas runs the real RuntimeShader and tracks uniform signal reads.
                app.drawHardware()
                assertEquals(1, uniformRuns)
                assertEquals(40f, lastWidth)
                assertEquals(40f, lastHeight)
                assertEquals(0f, lastMix)
                assertEquals(Red, lastTint)
                val siblingAfterFirstHw = siblingDraws

                // Unrelated signal does not invalidate the shader node.
                unrelated = 42
                app.settle()
                assertFalse(app.host.hasPendingFrame)
                assertEquals(1, uniformRuns)
                assertEquals(siblingAfterFirstHw, siblingDraws)

                // Updating a signal read in uniforms invalidates draw only (no layout) and
                // re-records.
                mixAmount = 1f
                app.frame(dtMillis = 0L)
                assertFalse(app.host.isLayoutRequested, "uniform change must not request layout")
                app.drawHardware()
                assertEquals(2, uniformRuns)
                assertEquals(1f, lastMix)

                // Updating the color uniform also re-records the shader node in the draw phase.
                tint = Green
                app.frame(dtMillis = 0L)
                assertFalse(app.host.isLayoutRequested)
                app.drawHardware()
                assertEquals(3, uniformRuns)
                assertEquals(Green, lastTint)
            }
    }

    @Test
    fun twoNodesSharingOneBrushKeepIsolatedCachedShaders() {
        val agsl =
            """
            uniform float2 uSize;
            half4 main(float2 fragCoord) {
                return half4(fragCoord.x / max(uSize.x, 1.0), 0.0, 0.0, 1.0);
            }
            """
                .trimIndent()
        val sharedShader =
            ShaderBrush(agsl = agsl, fallback = SolidColor(Red)) {
                float2("uSize", width, height)
            }
        val sharedGradient = LinearGradient(listOf(Red, Blue), tileMode = TileMode.Clamp)

        headless(widthDp = 200, heightDp = 100, density = 1f) {
                Column {
                    Row {
                        Box(Modifier.size(30.dp).background(sharedShader))
                        Box(Modifier.size(70.dp).background(sharedShader))
                    }
                    Row {
                        Box(Modifier.size(30.dp).background(sharedGradient))
                        Box(Modifier.size(70.dp).background(sharedGradient))
                    }
                }
            }
            .use { app ->
                app.settle()
                app.drawHardware()
                val col = app.root.child(0)
                val shaderRow = col.child(0)
                val nodeA = shaderRow.child(0)
                val nodeB = shaderRow.child(1)

                val runtimeA1 = assertNotNull(nodeA.shaderCache?.cachedShader(sharedShader))
                val runtimeB1 = assertNotNull(nodeB.shaderCache?.cachedShader(sharedShader))
                assertIs<RuntimeShader>(runtimeA1)
                assertIs<RuntimeShader>(runtimeB1)
                assertNotSame(
                    runtimeA1,
                    runtimeB1,
                    "two nodes sharing a ShaderBrush must not share a RuntimeShader",
                )

                // Redrawing reuses the exact same cached RuntimeShader on each node.
                app.drawHardware()
                assertSame(runtimeA1, nodeA.shaderCache?.cachedShader(sharedShader))
                assertSame(runtimeB1, nodeB.shaderCache?.cachedShader(sharedShader))

                // Same isolation guarantee for platform LinearGradient shaders.
                val gradRow = col.child(1)
                val gradNodeA = gradRow.child(0)
                val gradNodeB = gradRow.child(1)
                val gradA1 = assertNotNull(gradNodeA.shaderCache?.cachedShader(sharedGradient))
                val gradB1 = assertNotNull(gradNodeB.shaderCache?.cachedShader(sharedGradient))
                assertNotSame(
                    gradA1,
                    gradB1,
                    "two nodes sharing a LinearGradient must not share a platform Shader",
                )
                app.drawHardware()
                assertSame(gradA1, gradNodeA.shaderCache?.cachedShader(sharedGradient))
                assertSame(gradB1, gradNodeB.shaderCache?.cachedShader(sharedGradient))
            }
    }

    @Test
    fun uTimeAdvancesWhileShownAndStopsRequestingFramesWhenDormant() {
        val agsl =
            """
            uniform float uTime;
            half4 main(float2 fragCoord) {
                return half4(fract(uTime), 0.0, 0.0, 1.0);
            }
            """
                .trimIndent()
        val timeBrush = ShaderBrush(agsl = agsl, fallback = SolidColor(Red))

        headless(widthDp = 100, heightDp = 100, density = 1f) {
                Column {
                    Box(Modifier.size(40.dp).background(timeBrush))
                }
            }
            .use { app ->
                val container = app.root.child(0)
                val shaderNode = container.child(0)

                // Initial hardware draw happens at t = 0 and arms the motion clock.
                app.drawHardware()
                val timer =
                    assertNotNull(
                        shaderNode.shaderCache?.timer,
                        "uTime shader should attach a ShaderTimer",
                    )
                assertEquals(0f, timer.elapsedSeconds)
                assertTrue(
                    app.hasPendingWork(),
                    "shown uTime shader should request the next motion frame",
                )

                // Advance 2 frames: uTime progresses monotonically on each hardware draw.
                app.frame()
                val t1 = timer.elapsedSeconds
                assertTrue(t1 > 0f, "uTime should advance after one frame (was $t1)")
                app.drawHardware()
                assertTrue(app.hasPendingWork(), "re-drawn uTime shader should arm next frame")

                app.frame()
                val t2 = timer.elapsedSeconds
                assertTrue(t2 > t1, "uTime should keep advancing across frames ($t2 <= $t1)")
                app.drawHardware()

                // Mark the ancestor container dormant (as NavHost does for covered screens).
                container.isDormant = true
                app.frame()
                app.drawHardware()
                assertFalse(
                    app.hasPendingWork(),
                    "dormant uTime shader must stop requesting frames",
                )
                val pausedTime = timer.elapsedSeconds

                // Further frames while dormant must neither advance uTime nor request work.
                app.frames(5)
                assertEquals(
                    pausedTime,
                    timer.elapsedSeconds,
                    "uTime must stay frozen while dormant",
                )
                assertFalse(app.hasPendingWork())

                // Waking the container resumes drawing and smoothly advances uTime from pausedTime.
                container.isDormant = false
                app.frame()
                app.drawHardware()
                assertEquals(pausedTime, timer.elapsedSeconds)
                assertTrue(
                    app.hasPendingWork(),
                    "woken uTime shader should resume requesting frames",
                )

                app.frame()
                assertTrue(timer.elapsedSeconds > pausedTime, "uTime should advance after waking")
                assertTrue(
                    timer.elapsedSeconds - pausedTime < 0.05f,
                    "resuming should not jump across the dormant pause",
                )
            }
    }

    @Test
    fun uTimeStopsRequestingFramesWhileScrolledOutOfViewAndResumesWhenBack() {
        val agsl =
            """
            uniform float uTime;
            half4 main(float2 fragCoord) {
                return half4(fract(uTime), 0.0, 0.0, 1.0);
            }
            """
                .trimIndent()
        val timeBrush = ShaderBrush(agsl = agsl, fallback = SolidColor(Red))

        headless(widthDp = 100, heightDp = 100, density = 1f) {
                VerticalScroll(Modifier.fillMaxSize()) {
                    Column(Modifier.fillMaxWidth()) {
                        Box(Modifier.size(40.dp).background(timeBrush))
                        Box(Modifier.fillMaxWidth().height(400.dp))
                    }
                }
            }
            .use { app ->
                val scroll = app.root.child(0)
                val shaderNode = scroll.child(0).child(0)
                app.drawHardware()
                val timer = assertNotNull(shaderNode.shaderCache?.timer)
                // A few animated frames: the node gets its own layer, which scrolling only moves.
                repeat(4) {
                    app.frame()
                    app.drawHardware()
                }
                assertTrue(app.hasPendingWork(), "visible uTime shader keeps requesting frames")

                // Scroll it entirely out of view.
                scroll.scrollY = 200
                app.drawHardware()
                app.frame()
                assertFalse(
                    app.hasPendingWork(),
                    "uTime shader scrolled out of view must stop requesting frames",
                )
                val pausedTime = timer.elapsedSeconds
                app.frames(5)
                assertEquals(pausedTime, timer.elapsedSeconds, "uTime stays frozen out of view")
                assertFalse(app.hasPendingWork())

                // Scrolling back draws the host once; that frame wakes the timer.
                scroll.scrollY = 0
                app.drawHardware()
                assertTrue(
                    app.hasPendingWork(),
                    "scrolling the shader back into view must resume its frames",
                )
                app.frame()
                assertTrue(timer.elapsedSeconds > pausedTime, "uTime advances again in view")
                assertTrue(
                    timer.elapsedSeconds - pausedTime < 0.05f,
                    "resuming must not jump across the time spent out of view",
                )
            }
    }

    @Test
    @OptIn(crow.signals.SignalInspection::class)
    fun uTimePausesOnInactiveOwnerAloneAndResumesWithoutUnrelatedRedraw() {
        val agsl =
            """
            uniform float uTime;
            half4 main(float2 fragCoord) {
                return half4(fract(uTime), 0.0, 0.0, 1.0);
            }
            """
                .trimIndent()
        val timeBrush = ShaderBrush(agsl = agsl, fallback = SolidColor(Red))
        var capturedOwner: crow.signals.Owner? = null

        headless(widthDp = 100, heightDp = 100, density = 1f) {
                capturedOwner = crow.signals.currentOwner()
                Column {
                    Box(Modifier.size(40.dp).background(timeBrush))
                }
            }
            .use { app ->
                val owner = assertNotNull(capturedOwner)
                val container = app.root.child(0)
                val shaderNode = container.child(0)

                app.drawHardware()
                val timer = assertNotNull(shaderNode.shaderCache?.timer)
                app.frame()
                val t1 = timer.elapsedSeconds
                assertTrue(t1 > 0f, "uTime should advance while owner is active (was $t1)")
                app.drawHardware()

                // Deactivate owner ALONE (do NOT set container.isDormant = true).
                owner.setActive(false)
                app.frame()
                assertFalse(container.isDormant)
                assertFalse(shaderNode.isDormant)
                assertFalse(
                    app.hasPendingWork(),
                    "ShaderTimer must stop requesting frames when owner becomes inactive alone",
                )
                val pausedTime = timer.elapsedSeconds

                // Multiple frames while inactive keep uTime frozen with zero pending work.
                app.frames(5)
                assertEquals(pausedTime, timer.elapsedSeconds)
                assertFalse(app.hasPendingWork())

                // Reactivate owner WITHOUT calling app.drawHardware() or changing unrelated state:
                // ShaderTimer must re-arm and resume advancing uTime on its own.
                owner.setActive(true)
                app.frame(dtMillis = 0L)
                assertTrue(
                    app.hasPendingWork(),
                    "Reactivating owner must re-arm ShaderTimer without an unrelated redraw",
                )
                app.frame()
                assertTrue(
                    timer.elapsedSeconds > pausedTime,
                    "uTime should advance after owner reactivation (${timer.elapsedSeconds} <= $pausedTime)",
                )
                assertTrue(
                    timer.elapsedSeconds - pausedTime < 0.05f,
                    "Resuming should not jump across the inactive pause",
                )
            }

        assertEquals(
            0,
            crow.signals.subscriberCount(assertNotNull(capturedOwner).active),
            "ShaderTimer must not leak owner.active subscribers after disposal",
        )
    }

    @Test
    fun shaderWithoutUTimeDoesNotRequestAnimationFrames() {
        val agsl =
            """
            // uniform float uTime; (commented out: must not trigger clock)
            half4 main(float2 fragCoord) {
                return half4(0.0, 1.0, 0.0, 1.0);
            }
            """
                .trimIndent()
        val staticBrush = ShaderBrush(agsl = agsl, fallback = SolidColor(Red))

        headless(widthDp = 60, heightDp = 60, density = 1f) {
                Box(Modifier.size(40.dp).background(staticBrush))
            }
            .use { app ->
                app.settle()
                app.drawHardware()
                assertFalse(
                    app.hasPendingWork(),
                    "static shader without uTime must not request frames",
                )
                assertNull(app.root.child(0).shaderCache?.timer)
                assertIs<RuntimeShader>(app.root.child(0).shaderCache?.cachedShader(staticBrush))
            }
    }

    @Test
    fun liveBrushBackgroundUpdatesInDrawPhaseOnly() {
        var current by signal<Brush>(SolidColor(Red))
        headless(widthDp = 60, heightDp = 60, density = 1f) {
                Box(
                    Modifier.padding(all = 5.dp)
                        .size(30.dp)
                        .background(current, shape = RoundedCornerShape(6.dp))
                )
            }
            .use { app ->
                app.settle()
                assertEquals(Red, app.pixels().getPixel(20, 20))

                current = SolidColor(Blue)
                assertFalse(
                    app.host.isLayoutRequested,
                    "switching brush background must be draw-phase only",
                )
                app.settle()
                assertEquals(Blue, app.pixels().getPixel(20, 20))
            }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.S])
    fun preApi33DrawsFallbackAndNeverRequestsUTimeFrames() {
        val agsl =
            """
            uniform float uTime;
            half4 main(float2 fragCoord) {
                return half4(1.0, 0.0, 0.0, 1.0);
            }
            """
                .trimIndent()
        var uniformRuns = 0
        val solidFallback =
            ShaderBrush(agsl = agsl, fallback = SolidColor(Blue)) {
                uniformRuns++
            }
        val gradientFallback =
            ShaderBrush(
                agsl = agsl,
                fallback = Brush.horizontalGradient(listOf(Red, Green)),
            ) {
                uniformRuns++
            }

        headless(widthDp = 100, heightDp = 100, density = 1f) {
                Column {
                    Box(Modifier.size(40.dp).background(solidFallback))
                    Canvas(Modifier.size(40.dp)) {
                        drawRect(gradientFallback)
                    }
                }
            }
            .use { app ->
                app.settle()
                assertFalse(app.hasPendingWork(), "API 31 fallback must not arm uTime clock")
                assertEquals(0, uniformRuns, "API 31 fallback must not invoke AGSL uniforms block")

                val px = app.pixels()
                assertEquals(Blue, px.getPixel(20, 20))
                val leftPx = px.getPixel(2, 60)
                val rightPx = px.getPixel(38, 60)
                assertTrue(
                    Color.red(leftPx) > Color.green(leftPx),
                    "fallback gradient left should be reddish",
                )
                assertTrue(
                    Color.green(rightPx) > Color.red(rightPx),
                    "fallback gradient right should be greenish",
                )
                assertNotEquals(leftPx, rightPx)
            }
    }

    @Suppress("CR4004") // Robolectric's native SkSL rejects AGSL's `layout(color)` qualifier.
    @Test
    fun typedUniformSettersBindFloatVectorsIntsAndArrays() {
        val agsl =
            """
            uniform float3 uPos;
            uniform float4 uRect;
            uniform float uWeights[2];
            uniform int uMode;
            uniform int2 uGrid;
            uniform int3 uTriple;
            uniform int4 uQuad;
            uniform int uFlags[2];
            uniform half4 uTint;
            half4 main(float2 fragCoord) {
                float s = uPos.x + uRect.w + uWeights[0] + float(uMode + uGrid.x + uTriple.z + uQuad.w + uFlags[1]);
                return half4(uTint.rgb * clamp(s, 0.0, 1.0), 1.0);
            }
            """
                .trimIndent()
        var ran = 0
        val brush =
            ShaderBrush(agsl = agsl, fallback = SolidColor(Red)) {
                ran++
                float3("uPos", 1f, 2f, 3f)
                float4("uRect", 0f, 0f, width, height)
                floatArray("uWeights", floatArrayOf(0.25f, 0.75f))
                int("uMode", 1)
                int2("uGrid", 2, 3)
                int3("uTriple", 4, 5, 6)
                int4("uQuad", 7, 8, 9, 10)
                intArray("uFlags", intArrayOf(1, 0))
                color("uTint", Blue)
            }

        headless(widthDp = 60, heightDp = 60, density = 1f) {
                Box(Modifier.size(40.dp).background(brush))
            }
            .use { app ->
                app.settle()
                app.drawHardware()
                assertEquals(1, ran)
                assertIs<RuntimeShader>(app.root.child(0).shaderCache?.cachedShader(brush))
            }
    }

    @Suppress("CR4004")
    @Test
    fun colorSetterFallsBackForPlainHalf4WithoutLayoutColor() {
        val agsl =
            """
            uniform half4 uTint;
            half4 main(float2 fragCoord) {
                return uTint;
            }
            """
                .trimIndent()
        var ran = 0
        val brush =
            ShaderBrush(agsl = agsl, fallback = SolidColor(Red)) {
                ran++
                color("uTint", Green)
            }
        headless(widthDp = 60, heightDp = 60, density = 1f) {
                Box(Modifier.size(40.dp).background(brush))
            }
            .use { app ->
                app.settle()
                app.drawHardware()
                assertEquals(1, ran)
            }
    }
}
