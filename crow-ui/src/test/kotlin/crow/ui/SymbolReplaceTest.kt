package crow.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.node.LNode
import crow.ui.node.drawSelf
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

/** An [Icon] whose symbol changes: the old one leaves before the new one is there. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SymbolReplaceTest {
    private val left = vectorSymbol("left", "M0,0h8v24h-8z")
    private val right = vectorSymbol("right", "M16,0h8v24h-8z")

    /** Ink (sum of alpha) in the left and the right half. */
    private fun HeadlessApp.ink(): Pair<Int, Int> {
        val bitmap = Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888)
        icon(root)!!.drawSelf(Canvas(bitmap), 0f, 0f) // the test's only icon
        fun sum(from: Int) =
            (from until from + 24).sumOf { x -> (0 until 48).sumOf { bitmap.getPixel(x, it) ushr 24 } }
        return sum(0) to sum(24)
    }

    private fun icon(node: LNode): LNode? =
        if (node is crow.ui.node.IconNode) node
        else (0 until node.childCount).firstNotNullOfOrNull { icon(node.child(it)) }

    @Test
    fun theOldSymbolMakesRoomForTheNewOne() {
        var on by signal(false)
        headless(widthDp = 48, heightDp = 48, density = 1f) {
                Icon(if (on) right else left, size = 48.dp, tint = Color.BLACK)
            }
            .use { app ->
                app.settle()
                val (full, none) = app.ink()
                assertTrue(full > 0)
                assertEquals(0, none)

                on = true
                var mostOfBoth = 0f
                var changing = 0
                repeat(60) {
                    app.frame(dtMillis = 8L)
                    val (old, new) = app.ink()
                    if (old > 0 && new < full) changing++
                    mostOfBoth = maxOf(mostOfBoth, minOf(old, new) / full.toFloat())
                }
                assertTrue(changing > 3, "it is animated")
                assertTrue(mostOfBoth < 0.3f, "two symbols on top of each other: $mostOfBoth")

                app.settle()
                assertEquals(0 to full, app.ink(), "sharp and whole at the end")
            }
    }
}
