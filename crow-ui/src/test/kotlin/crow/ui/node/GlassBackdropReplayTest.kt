package crow.ui.node

import crow.ui.Box
import crow.ui.GlassStyle
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.Text
import crow.ui.background
import crow.ui.dp
import crow.ui.drawBehind
import crow.ui.fillMaxSize
import crow.ui.glass
import crow.ui.size
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * What a glass backdrop records on the UI thread each frame something beneath it changes (Android
 * 13+). Glass seen through other glass is replayed as frost; on a Snapdragon 695 that replay, done
 * again for every glass above it, cost ~1 ms of a scrolling frame with six surfaces
 * (docs/benchmarks/GLASS.md). The drawing itself is checked on a device: headless rendering draws
 * no RenderNode effects.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GlassBackdropReplayTest {

    private val style = GlassStyle(blur = 12.dp, refractionAmount = 28.dp)

    /** Counts draws of the subtree holding the lowest glass, which the other two see through. */
    private var lowerDraws = 0

    /**
     * Content, then three glass surfaces stacked above it in z-order: the lowest one's subtree is
     * replayed into both backdrops above it.
     */
    private fun stackedGlass(): HeadlessApp =
        headless(widthDp = 300, heightDp = 300, density = 1f) {
            Box(Modifier.fillMaxSize()) {
                Box(Modifier.fillMaxSize().background(0xFF3366AA.toInt())) {
                    Box(Modifier.size(40.dp).background(0xFFFFFFFF.toInt()))
                }
                Box(Modifier.fillMaxSize().drawBehind { lowerDraws++ }) {
                    Box(Modifier.size(120.dp, 50.dp).glass(style, RoundedCornerShape(25.dp))) {
                        Text("lower")
                    }
                }
                Box(Modifier.fillMaxSize()) {
                    Box(Modifier.size(100.dp, 50.dp).glass(style, RoundedCornerShape(25.dp)))
                }
                Box(Modifier.fillMaxSize()) {
                    Box(Modifier.size(80.dp, 50.dp).glass(style, RoundedCornerShape(25.dp)))
                }
            }
        }

    private fun HeadlessApp.surface(sibling: Int): GlassSurface =
        root.child(0).child(sibling).child(0).glassSurface!!

    /**
     * Records [surface]'s backdrop at [generation], as the frame hook does. Robolectric's Skia
     * can't compile the glass shaders (no `layout(color)`); that happens after the backdrop.
     */
    private fun recordBackdrop(surface: GlassSurface, generation: Long) {
        GlassSurface.replayGeneration = generation
        val shaderError = runCatching { surface.render(generation) }.exceptionOrNull()
        assertTrue(
            shaderError == null || shaderError.message.orEmpty().contains("layout qualifier"),
            "only the shader compile may fail here: $shaderError",
        )
    }

    private fun HeadlessApp.prepared(): List<GlassSurface> {
        settle()
        return (1..3).map { surface(it).also { s -> s.prepare(1f / 60f, 0f) } }
    }

    @Test
    fun tintChangesKeepTheBlurRecordingButNewRadiiInvalidateIt() {
        stackedGlass().use { app ->
            val surface = app.prepared().first()
            recordBackdrop(surface, generation = 1L)
            val width = GlassSurface::class.java.getDeclaredField("contentW").apply {
                isAccessible = true
            }
            val recorded = width.getInt(surface)
            assertTrue(recorded > 0)
            surface.style = style.copy(tint = 0x44000000)
            assertEquals(recorded, width.getInt(surface))
            // Both radii use quarter resolution, but need different blur kernels.
            surface.style = style.copy(blur = 13.dp)
            assertEquals(-1, width.getInt(surface))
        }
    }

    @Test
    fun glassBeneathTwoOthersIsReplayedOncePerChangeNotOncePerGlass() {
        stackedGlass().use { app ->
            val (_, middle, top) = app.prepared()
            lowerDraws = 0
            recordBackdrop(middle, generation = 1L)
            recordBackdrop(top, generation = 1L)
            assertEquals(1, lowerDraws, "both backdrops above share one replay of the lowest glass")

            recordBackdrop(middle, generation = 2L)
            recordBackdrop(top, generation = 2L)
            assertEquals(2, lowerDraws, "a change beneath replays it again, once")
        }
    }

    @Test
    fun contentInsideGlassBeneathGlassIsDrawnByReference() {
        stackedGlass().use { app ->
            val (_, middle, _) = app.prepared()
            recordBackdrop(middle, generation = 1L)
            val label = app.root.child(0).child(1).child(0).child(0)
            assertTrue(
                label.has(LNode.F_PROMOTE),
                "the label on the lowest glass gets its own layer: a backdrop draws it in one call",
            )
        }
    }

    @Test
    fun aLayerRecordedDuringAReplayIsTheScreensRecordingAndPromotesNothingInside() {
        stackedGlass().use { app ->
            val (lower, _, _) = app.prepared()
            recordBackdrop(lower, generation = 1L)
            val content = app.root.child(0).child(0)
            assertTrue(content.has(LNode.F_PROMOTE), "the content beneath glass is a layer")
            // The frame after the promotion records the content's layer, then a backdrop again.
            app.frame()
            recordBackdrop(lower, generation = 2L)
            assertFalse(
                content.child(0).has(LNode.F_PROMOTE),
                "inside a glass-free layer nothing is replay-only: its children stay in it",
            )
        }
    }

    @Test
    fun disjointGlassSiblingsSkipBackdropReplay() {
        headless(widthDp = 300, heightDp = 600, density = 1f) {
            Box(Modifier.fillMaxSize()) {
                Box(Modifier.fillMaxSize().background(0xFF3366AA.toInt()))
                // Top bar inside a full-size positioning wrapper (disjoint from the bottom bar).
                Box(Modifier.fillMaxSize(), contentAlignment = crow.ui.Alignment.TopCenter) {
                    Box(Modifier.size(200.dp, 48.dp).glass(style, RoundedCornerShape(24.dp))) {
                        Text("top")
                    }
                }
                // Bottom bar inside a full-size positioning wrapper.
                Box(Modifier.fillMaxSize(), contentAlignment = crow.ui.Alignment.BottomCenter) {
                    Box(Modifier.size(200.dp, 48.dp).glass(style, RoundedCornerShape(24.dp))) {
                        Text("bottom")
                    }
                }
            }
        }.use { app ->
            app.settle()
            val topWrapper = app.root.child(0).child(1)
            val topGlass = topWrapper.child(0).glassSurface!!
            val bottomGlass = app.root.child(0).child(2).child(0).glassSurface!!
            topGlass.prepare(1f / 60f, 0f)
            bottomGlass.prepare(1f / 60f, 0f)

            recordBackdrop(bottomGlass, generation = 1L)
            assertEquals(
                null,
                topWrapper.extOrNull?.replayLayer,
                "disjoint top bar wrapper must not be replayed into bottom bar backdrop",
            )
        }
    }

    @Test
    fun layerOnlyContentChangeSkipsBackdropReRecordWhenSiblingsAreLayers() {
        headless(widthDp = 300, heightDp = 300, density = 1f) {
            Box(Modifier.fillMaxSize()) {
                Box(Modifier.fillMaxSize().background(0xFF3366AA.toInt()))
                Box(Modifier.fillMaxSize(), contentAlignment = crow.ui.Alignment.BottomCenter) {
                    Box(Modifier.size(200.dp, 48.dp).glass(style, RoundedCornerShape(24.dp)))
                }
            }
        }.use { app ->
            app.settle()
            val surface = app.root.child(0).child(1).child(0).glassSurface!!
            surface.prepare(1f / 60f, 0f)
            // First record promotes the content sibling to a hardware layer; second record draws
            // that promoted layer by reference.
            recordBackdrop(surface, generation = 1L)
            app.frame()
            recordBackdrop(surface, generation = 2L)

            val bdField = GlassSurface::class.java.getDeclaredField("backdrop").apply {
                isAccessible = true
            }
            val bd = bdField.get(surface) as android.graphics.RenderNode
            bd.setPosition(1, 0, bd.width + 1, bd.height)

            // Generation advances with unchanged structGen (layer-only update): backdrop stays put.
            GlassSurface.replayGeneration = 3L
            val err = runCatching { surface.render(generation = 3L, structGen = 2L) }.exceptionOrNull()
            assertTrue(
                err == null || err.message.orEmpty().contains("layout qualifier"),
                "only the shader compile may fail here: $err",
            )
            assertEquals(1, bd.left, "layer-only update must reuse recorded backdrop without re-recording")

            // Structural change forces a fresh backdrop record (resets left to 0).
            GlassSurface.replayGeneration = 4L
            val err2 = runCatching { surface.render(generation = 4L, structGen = 3L) }.exceptionOrNull()
            assertTrue(
                err2 == null || err2.message.orEmpty().contains("layout qualifier"),
                "only the shader compile may fail here: $err2",
            )
            assertEquals(0, bd.left, "structural change must re-record backdrop")
        }
    }

    @Test
    fun culledGlassSiblingMovingIntoBackdropViaLayerTranslationTriggersReplay() {
        headless(widthDp = 300, heightDp = 600, density = 1f) {
            Box(Modifier.fillMaxSize()) {
                Box(Modifier.fillMaxSize().background(0xFF3366AA.toInt()))
                Box(Modifier.fillMaxSize(), contentAlignment = crow.ui.Alignment.TopCenter) {
                    Box(Modifier.size(200.dp, 48.dp).glass(style, RoundedCornerShape(24.dp))) {
                        Text("top")
                    }
                }
                Box(Modifier.fillMaxSize(), contentAlignment = crow.ui.Alignment.BottomCenter) {
                    Box(Modifier.size(200.dp, 48.dp).glass(style, RoundedCornerShape(24.dp)))
                }
            }
        }.use { app ->
            app.settle()
            val topWrapper = app.root.child(0).child(1)
            val topGlass = topWrapper.child(0).glassSurface!!
            val bottomGlass = app.root.child(0).child(2).child(0).glassSurface!!
            topGlass.prepare(1f / 60f, 0f)
            bottomGlass.prepare(1f / 60f, 0f)

            recordBackdrop(bottomGlass, generation = 1L)
            app.frame()
            recordBackdrop(bottomGlass, generation = 2L)
            assertEquals(null, topWrapper.extOrNull?.replayLayer, "disjoint top bar starts culled")

            // Move the culled sibling into the bottom backdrop via a layer-only translation
            // (contentGeneration advances while structureGeneration stays unchanged).
            topWrapper.setLayerProperties(translationY = 550f)
            GlassSurface.replayGeneration = 3L
            val err = runCatching { bottomGlass.render(generation = 3L, structGen = 2L) }.exceptionOrNull()
            assertTrue(
                err == null || err.message.orEmpty().contains("layout qualifier"),
                "only the shader compile may fail here: $err",
            )
            assertTrue(
                topWrapper.extOrNull?.replayLayer != null,
                "culled glass sibling moved into backdrop via layer translation must be replayed",
            )
        }
    }

    @Test
    fun boundsTranslationMovesDisjointGlassSiblingIntoBackdrop() {
        headless(widthDp = 300, heightDp = 600, density = 1f) {
            Box(Modifier.fillMaxSize()) {
                Box(Modifier.fillMaxSize().background(0xFF3366AA.toInt()))
                Box(Modifier.fillMaxSize(), contentAlignment = crow.ui.Alignment.TopCenter) {
                    Box(Modifier.size(200.dp, 48.dp).glass(style, RoundedCornerShape(24.dp))) {
                        Text("top")
                    }
                }
                Box(Modifier.fillMaxSize(), contentAlignment = crow.ui.Alignment.BottomCenter) {
                    Box(Modifier.size(200.dp, 48.dp).glass(style, RoundedCornerShape(24.dp)))
                }
            }
        }.use { app ->
            app.settle()
            val topWrapper = app.root.child(0).child(1)
            val topBar = topWrapper.child(0)
            val topGlass = topBar.glassSurface!!
            val bottomGlass = app.root.child(0).child(2).child(0).glassSurface!!
            topGlass.prepare(1f / 60f, 0f)
            bottomGlass.prepare(1f / 60f, 0f)

            topBar.setBoundsTranslation(0f, 550f)
            recordBackdrop(bottomGlass, generation = 1L)
            assertTrue(
                topWrapper.extOrNull?.replayLayer != null,
                "glass sibling moved into backdrop by boundsTranslation must not be culled",
            )
        }
    }

    @Test
    fun ancestorWithLayerChangingInlineBackgroundReRecordsBackdrop() {
        headless(widthDp = 300, heightDp = 300, density = 1f) {
            Box(Modifier.fillMaxSize()) {
                Box(Modifier.fillMaxSize().background(0xFFFF0000.toInt())) {
                    Box(Modifier.size(120.dp, 50.dp).glass(style, RoundedCornerShape(25.dp)))
                }
            }
        }.use { app ->
            app.settle()
            val parent = app.root.child(0).child(0)
            parent.setLayerProperties(alpha = 0.99f)
            val hw = android.graphics.RenderNode("test-hw")
            hw.setPosition(0, 0, 300, 300)
            val c = hw.beginRecording()
            try {
                parent.draw(c, 0f, 0f)
            } finally {
                hw.endRecording()
                hw.discardDisplayList()
            }
            assertTrue(parent.extOrNull?.layer != null, "parent must own a hardware layer")

            val host = app.root.host as CrowView
            val surface = parent.child(0).glassSurface!!
            surface.prepare(1f / 60f, 0f)
            val structBefore = host.structureGeneration
            val gen1 = host.contentGeneration
            GlassSurface.replayGeneration = gen1
            val err1 = runCatching { surface.render(gen1, structBefore) }.exceptionOrNull()
            assertTrue(
                err1 == null || err1.message.orEmpty().contains("layout qualifier"),
                "only the shader compile may fail here: $err1",
            )

            val bdField = GlassSurface::class.java.getDeclaredField("backdrop").apply {
                isAccessible = true
            }
            val bd = bdField.get(surface) as android.graphics.RenderNode
            bd.setPosition(1, 0, bd.width + 1, bd.height)

            parent.applyInt(LNode.SLOT_BACKGROUND, 0xFF0000FF.toInt())
            assertEquals(structBefore, host.structureGeneration)
            val gen2 = host.contentGeneration
            assertTrue(gen2 > gen1)

            GlassSurface.replayGeneration = gen2
            val err2 = runCatching { surface.render(gen2, host.structureGeneration) }.exceptionOrNull()
            assertTrue(
                err2 == null || err2.message.orEmpty().contains("layout qualifier"),
                "only the shader compile may fail here: $err2",
            )
            assertEquals(
                0,
                bd.left,
                "glass backdrop must re-record when an ancestor with a layer changes its inline background",
            )
        }
    }

    @Test
    fun movingGlassSurfaceByLayoutOrTranslationForcesBackdropReRecord() {
        headless(widthDp = 300, heightDp = 300, density = 1f) {
            Box(Modifier.fillMaxSize()) {
                Box(Modifier.fillMaxSize().background(0xFF3366AA.toInt()))
                Box(Modifier.fillMaxSize(), contentAlignment = crow.ui.Alignment.Center) {
                    Box(Modifier.size(120.dp, 48.dp).glass(style, RoundedCornerShape(24.dp)))
                }
            }
        }.use { app ->
            app.settle()
            val glassNode = app.root.child(0).child(1).child(0)
            val surface = glassNode.glassSurface!!
            val host = app.root.host as CrowView
            surface.prepare(1f / 60f, 0f)

            // Promote the background sibling to a hardware layer so subsequent layer-only frames
            // can skip backdrop re-recording while the surface stays put.
            recordBackdrop(surface, generation = 1L)
            app.frame()
            recordBackdrop(surface, generation = 2L)

            val bdField = GlassSurface::class.java.getDeclaredField("backdrop").apply {
                isAccessible = true
            }
            val bd = bdField.get(surface) as android.graphics.RenderNode

            fun renderAt(gen: Long, structGen: Long) {
                GlassSurface.replayGeneration = gen
                val err = runCatching { surface.render(generation = gen, structGen = structGen) }.exceptionOrNull()
                assertTrue(
                    err == null || err.message.orEmpty().contains("layout qualifier"),
                    "only the shader compile may fail here: $err",
                )
            }

            // Control: unmoved surface with unchanged structGen skips re-recording.
            bd.setPosition(1, 0, bd.width + 1, bd.height)
            renderAt(gen = 3L, structGen = 2L)
            assertEquals(1, bd.left, "control: unmoved surface must skip backdrop re-record")

            // 1. Layout position moves (X, then Y) with unchanged structGen must re-record.
            glassNode.x += 12
            bd.setPosition(1, 0, bd.width + 1, bd.height)
            renderAt(gen = 4L, structGen = 2L)
            assertEquals(0, bd.left, "layout X move must re-record backdrop")

            glassNode.y += 14
            bd.setPosition(1, 0, bd.width + 1, bd.height)
            renderAt(gen = 5L, structGen = 2L)
            assertEquals(0, bd.left, "layout Y move must re-record backdrop")

            // 2. Give glassNode a hardware layer (as HWUI does once layer/offset props are active)
            // so placement offset and layer translation take the layer-only invalidation path
            // (contentGeneration advances while structureGeneration stays unchanged).
            glassNode.setLayerProperties(translationX = 0f, translationY = 0f)
            val hw = android.graphics.RenderNode("test-glass-hw")
            hw.setPosition(0, 0, 300, 300)
            val hwCanvas = hw.beginRecording()
            try {
                glassNode.draw(hwCanvas, 0f, 0f)
            } finally {
                hw.endRecording()
                hw.discardDisplayList()
            }
            assertTrue(glassNode.extOrNull?.layer != null, "glassNode must own a hardware layer")

            // Sync recorded generation with the host's real counters.
            renderAt(gen = host.contentGeneration, structGen = host.structureGeneration)
            val structBefore = host.structureGeneration

            // Placement offset (Modifier.offset) keeps host.structureGeneration unchanged.
            glassNode.setPlacementOffset(10, 0)
            assertEquals(structBefore, host.structureGeneration)
            bd.setPosition(1, 0, bd.width + 1, bd.height)
            renderAt(gen = host.contentGeneration, structGen = host.structureGeneration)
            assertEquals(0, bd.left, "placement offset X must re-record backdrop")

            glassNode.setPlacementOffset(10, -10)
            assertEquals(structBefore, host.structureGeneration)
            bd.setPosition(1, 0, bd.width + 1, bd.height)
            renderAt(gen = host.contentGeneration, structGen = host.structureGeneration)
            assertEquals(0, bd.left, "placement offset Y must re-record backdrop")

            // 3. Layer translation keeps host.structureGeneration unchanged and must re-record.
            glassNode.setLayerProperties(translationX = 8f)
            assertEquals(structBefore, host.structureGeneration)
            bd.setPosition(1, 0, bd.width + 1, bd.height)
            renderAt(gen = host.contentGeneration, structGen = host.structureGeneration)
            assertEquals(0, bd.left, "layer translation X must re-record backdrop")

            glassNode.setLayerProperties(translationX = 8f, translationY = -12f)
            assertEquals(structBefore, host.structureGeneration)
            bd.setPosition(1, 0, bd.width + 1, bd.height)
            renderAt(gen = host.contentGeneration, structGen = host.structureGeneration)
            assertEquals(0, bd.left, "layer translation Y must re-record backdrop")
        }
    }

    @Test
    fun scaledGlassSiblingExpandingIntoBackdropIsNotCulled() {
        headless(widthDp = 300, heightDp = 600, density = 1f) {
            Box(Modifier.fillMaxSize()) {
                Box(Modifier.fillMaxSize().background(0xFF3366AA.toInt()))
                Box(Modifier.fillMaxSize(), contentAlignment = crow.ui.Alignment.TopCenter) {
                    Box(Modifier.size(200.dp, 48.dp).glass(style, RoundedCornerShape(24.dp))) {
                        Text("top")
                    }
                }
                Box(Modifier.fillMaxSize(), contentAlignment = crow.ui.Alignment.BottomCenter) {
                    Box(Modifier.size(200.dp, 48.dp).glass(style, RoundedCornerShape(24.dp)))
                }
            }
        }.use { app ->
            app.settle()
            val topWrapper = app.root.child(0).child(1)
            val topBar = topWrapper.child(0)
            val topGlass = topBar.glassSurface!!
            val bottomGlass = app.root.child(0).child(2).child(0).glassSurface!!
            topGlass.prepare(1f / 60f, 0f)
            bottomGlass.prepare(1f / 60f, 0f)

            // Unscaled bounds (y = 0..48) are disjoint from the bottom bar backdrop (y ~ 539..600).
            recordBackdrop(bottomGlass, generation = 1L)
            assertEquals(null, topWrapper.extOrNull?.replayLayer, "unscaled top bar starts culled")

            // Scale the top bar vertically from its top edge so scaled bounds reach into the
            // bottom bar's backdrop while unscaled layout bounds remain at y = 0..48.
            topBar.setLayerProperties(scaleY = 15f, transformOriginY = 0f)
            topGlass.prepare(1f / 60f, 0f)
            recordBackdrop(bottomGlass, generation = 2L)
            assertTrue(
                topWrapper.extOrNull?.replayLayer != null,
                "scaled glass sibling reaching into backdrop must not be culled",
            )
        }
    }

    @Test
    fun glassSiblingWithOutsideBoundsDrawEntryIsNotCulled() {
        var outsideDraws = 0
        headless(widthDp = 300, heightDp = 600, density = 1f) {
            Box(Modifier.fillMaxSize()) {
                Box(Modifier.fillMaxSize().background(0xFF3366AA.toInt()))
                Box(Modifier.fillMaxSize(), contentAlignment = crow.ui.Alignment.TopCenter) {
                    Box(
                        Modifier.size(200.dp, 48.dp)
                            .drawBehind {
                                outsideDraws++
                                drawRect(
                                    color = 0xFFFF0000.toInt(),
                                    left = 0f,
                                    top = 550f,
                                    right = 200f,
                                    bottom = 590f,
                                )
                            }
                            .glass(style, RoundedCornerShape(24.dp))
                    ) {
                        Text("top")
                    }
                }
                Box(Modifier.fillMaxSize(), contentAlignment = crow.ui.Alignment.BottomCenter) {
                    Box(Modifier.size(200.dp, 48.dp).glass(style, RoundedCornerShape(24.dp)))
                }
            }
        }.use { app ->
            app.settle()
            val topWrapper = app.root.child(0).child(1)
            val topGlass = topWrapper.child(0).glassSurface!!
            val bottomGlass = app.root.child(0).child(2).child(0).glassSurface!!
            topGlass.prepare(1f / 60f, 0f)
            bottomGlass.prepare(1f / 60f, 0f)

            outsideDraws = 0
            recordBackdrop(bottomGlass, generation = 1L)
            assertTrue(
                topWrapper.extOrNull?.replayLayer != null,
                "glass sibling with drawEntries reaching outside its bounds must not be culled",
            )
            assertTrue(
                outsideDraws > 0,
                "outside-bounds drawBehind entry must execute during backdrop replay",
            )
        }
    }
}
