package crow.style

import android.graphics.Bitmap
import android.graphics.Canvas
import android.util.DisplayMetrics
import androidx.test.core.app.ApplicationProvider
import crow.motion.FrameClock
import crow.motion.Motion
import crow.signals.flush
import crow.signals.root
import crow.signals.signal
import crow.ui.RoundedCornerShape
import crow.ui.UiEnv
import crow.ui.Unspecified
import crow.ui.dp
import crow.ui.node.LNode
import crow.ui.node.Oklab
import crow.ui.node.TextNode
import crow.ui.node.TextNodeStyle
import crow.ui.node.draw
import crow.ui.node.measure
import crow.ui.node.place
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The style engine (RFC §13.2; decisions in docs/proposal/reviews/style-gemini.md). */
@RunWith(RobolectricTestRunner::class)
class StyleTest {
    private class StepClock : FrameClock {
        var pending: ((Long) -> Unit)? = null
        var now = 0L

        override fun requestFrame(onFrame: (frameTimeNanos: Long) -> Unit) {
            pending = onFrame
        }

        fun frames(n: Int) =
            repeat(n) {
                now += 16_666_667
                pending?.let { f ->
                    pending = null
                    f(now)
                }
            }
    }

    private val clock = StepClock()

    @Before
    fun setUp() {
        Motion.clock = clock
        Motion.timeScale = 1f
        crow.signals.Reactivity.scheduler = crow.signals.Scheduler.Manual
    }

    @After
    fun tearDown() {
        Motion.clock = null
        crow.ui.node.NodeAnimations.reset()
    }

    private fun env(): UiEnv =
        UiEnv(DisplayMetrics().apply { density = 1f }, ApplicationProvider.getApplicationContext())

    private fun drawn(node: LNode) {
        node.measure(100, 100)
        node.place()
        node.draw(Canvas(Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888)), 0f, 0f)
    }

    private val Red = 0xFFFF0000.toInt()
    private val Blue = 0xFF0000FF.toInt()
    private val Gray = 0xFF808080.toInt()

    @Test
    fun plusMergesStateBlocksPropertyByProperty() {
        val primary = style {
            background(Red)
            pressed {
                scale(0.96f)
                overlay(0x29FFFFFF)
            }
        }
        val small = style { pressed { padding(all = 4.dp) } }
        val merged = (primary + small).resolve(Interaction.PRESSED)
        assertEquals(0.96f, merged.scale) // kept from Primary's pressed block
        assertEquals(0x29FFFFFF, merged.overlay?.invoke())
        assertEquals(4f, merged.padding?.get(0))
        assertEquals(Red, merged.background?.invoke())
    }

    @Test
    fun laterStatesWinAndDisabledBeatsPressed() {
        val s = style {
            background(Gray)
            hovered { background(Blue) }
            pressed { background(Red) }
            disabled { background(0xFF111111.toInt()) }
        }
        assertEquals(Blue, s.resolve(Interaction.HOVERED).background?.invoke())
        assertEquals(
            Red,
            s.resolve(Interaction.HOVERED or Interaction.PRESSED).background?.invoke(),
        )
        assertEquals(
            0xFF111111.toInt(),
            s.resolve(Interaction.PRESSED or Interaction.DISABLED).background?.invoke(),
        )
        assertEquals(Gray, s.resolve(0).background?.invoke())
    }

    @Test
    fun oklabMixesStayVividAndEndpointsAreExact() {
        assertEquals(Red, Oklab.mix(Red, Blue, 0f))
        assertEquals(Blue, Oklab.mix(Red, Blue, 1f))
        val mid = Oklab.mix(Red, Blue, 0.5f)
        val r = (mid shr 16) and 0xFF
        val g = (mid shr 8) and 0xFF
        val b = mid and 0xFF
        // CSS color-mix(in oklab, red, blue) is #8C53A2: brighter than the sRGB mix (#800080), not
        // muddy.
        assertTrue(
            kotlin.math.abs(r - 0x8C) <= 2 &&
                kotlin.math.abs(g - 0x53) <= 2 &&
                kotlin.math.abs(b - 0xA2) <= 2,
            "mid = ${Integer.toHexString(mid)}",
        )
    }

    @Test
    fun aStyledNodeSnapsAtMountThenSpringsToItsPressedLook() = root { dispose ->
        val node =
            LNode(LNode.BOX).apply {
                width = 50
                height = 20
            }
        val interaction = Interaction()
        val s = style {
            background(Gray)
            shape(RoundedCornerShape(8.dp))
            pressed {
                background(Red)
                scale(0.9f)
            }
        }
        applyStyle(node, env(), s, interaction)
        flush()
        assertEquals(Gray, node.background) // first frame: no animation
        drawn(node)

        interaction.set(Interaction.PRESSED, true)
        flush()
        clock.frames(3)
        val midway = node.background
        assertNotEquals(Gray, midway)
        assertNotEquals(Red, midway)
        assertTrue(node.layerProperties()[3] in 0.9f..0.9999f)
        clock.frames(120)
        assertEquals(Red, node.background)
        assertEquals(0.9f, node.layerProperties()[3])

        interaction.set(Interaction.PRESSED, false) // released: springs back
        flush()
        clock.frames(120)
        assertEquals(Gray, node.background)
        assertEquals(1f, node.layerProperties()[3])
        dispose()
    }

    @Test
    fun tokensAreReadWhenAppliedAndFollowTheirSignals() = root { dispose ->
        val primary = signal(Blue)
        val s = style { background { primary.value } } // a top-level style reading a token later
        val node = LNode(LNode.BOX)
        applyStyle(node, env(), s, null)
        flush()
        assertEquals(Blue, node.background)
        drawn(node)
        primary.value = Red // a theme switch
        flush()
        clock.frames(120)
        assertEquals(Red, node.background)
        dispose()
    }

    @Test
    fun textTakesTheContentColorOnlyWhenNothingMoreSpecificIsSet() {
        val plain = TextNode("a", TextNodeStyle(14f, Unspecified))
        assertEquals(0xFF000000.toInt(), plain.color) // nothing set: black
        plain.setContentColor(Blue)
        assertEquals(Blue, plain.color) // a button's content color
        val styled = TextNode("b", TextNodeStyle(14f, Red))
        styled.setContentColor(Blue)
        assertEquals(Red, styled.color) // the style's color wins
        styled.setColor(Gray)
        assertEquals(Gray, styled.color) // an explicit color wins over both
    }

    @Test
    fun fadingFromTransparentKeepsTheColorAndMovesOnlyAlpha() {
        // A white overlay fading in from transparent (stored as transparent black) must stay white.
        val mid = Oklab.mix(0x00000000, 0x29FFFFFF, 0.5f)
        assertEquals(0xFFFFFF, mid and 0xFFFFFF, "mid = ${Integer.toHexString(mid)}")
        assertTrue((mid ushr 24) in 0x13..0x15)
    }

    @Test
    fun aSnapWinsOverARunningLayerSpring() = root { dispose ->
        val node =
            LNode(LNode.BOX).apply {
                width = 50
                height = 20
            }
        drawn(node)
        node.animateLayer(1f, 0.5f, 0f, 0f, crow.motion.Spring.Default, crow.motion.Spring.Default)
        clock.frames(2)
        node.animateLayer(1f, 0.8f, 0f, 0f, null, null) // e.g. the system's "remove animations"
        clock.frames(30)
        assertEquals(0.8f, node.layerProperties()[3])
        dispose()
    }

    @Test
    fun stateBlocksSwitchShapeAndBorderWidthInTheDrawPhase() = root { dispose ->
        val node =
            LNode(LNode.BOX).apply {
                width = 50
                height = 20
            }
        val interaction = Interaction()
        val s = style {
            shape(RoundedCornerShape(8.dp))
            border(1.dp, Gray)
            pressed { shape(crow.ui.Shape.Circle) }
            focused { border(3.dp, Blue) }
        }
        applyStyle(node, env(), s, interaction)
        flush()
        drawn(node)
        assertEquals(LNode.SHAPE_ROUNDED, node.backgroundShape)
        assertEquals(1f, node.borderWidth)

        interaction.set(Interaction.PRESSED, true)
        flush()
        assertEquals(LNode.SHAPE_CIRCLE, node.backgroundShape)

        interaction.set(Interaction.PRESSED, false)
        interaction.set(Interaction.FOCUSED, true)
        flush()
        assertEquals(LNode.SHAPE_ROUNDED, node.backgroundShape)
        assertEquals(3f, node.borderWidth)
        assertEquals(Blue, node.borderColor)
        dispose()
    }

    @Test
    fun aTextStyleInAStateBlockFailsInsteadOfBeingIgnored() {
        val error =
            kotlin
                .runCatching {
                    style { pressed { textStyle(crow.ui.TextStyle(fontSizeSp = 20f)) } }
                }
                .exceptionOrNull()
        assertTrue(error is IllegalArgumentException, "got $error")
    }

    @Test
    fun textStylePropertyExposesBaseTextStyleAndMergesWithPlus() {
        val label = crow.ui.TextStyle(fontSizeSp = 14f, fontWeight = crow.ui.FontWeight.Medium)
        val large = crow.ui.TextStyle(fontSizeSp = 18f, fontWeight = crow.ui.FontWeight.Bold)
        assertEquals(null, Style.None.textStyle)
        val base = style { textStyle(label) }
        assertEquals(label, base.textStyle)
        assertEquals(label, (base + style { background(Red) }).textStyle)
        assertEquals(large, (base + style { textStyle(large) }).textStyle)
    }
}
