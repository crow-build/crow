package crow.ui.test

import crow.runtime.LayoutDirection
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Box
import crow.ui.FabPosition
import crow.ui.Layout
import crow.ui.Modifier
import crow.ui.ScaffoldBase
import crow.ui.Text
import crow.ui.TextStyle
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.padding
import crow.ui.size
import kotlin.math.max
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * App-side proof of the public [Layout] API (using strictly public APIs, no internal `LNode`
 * access): the chat-bubble example from `docs/proposal/LAYOUT.md` in LTR and RTL, reactive measure
 * vs. placement invalidation, and `ScaffoldBase` custom sizing.
 */
@RunWith(RobolectricTestRunner::class)
class CustomLayoutProofTest {

    @Ui
    private fun ChatBubble(
        message: String,
        time: String,
        @Once modifier: Modifier = Modifier,
    ) {
        val body = TextStyle(fontSizeSp = 14f)
        val caption = TextStyle(fontSizeSp = 11f)
        Layout(
            modifier = modifier,
            measurePolicy = { (text, stamp), maxW, maxH ->
                val t = text.measure(maxW, maxH)
                val s = stamp.measure(maxW, maxH)
                val beside = t.width + s.width <= maxW
                val w = if (beside) t.width + s.width else max(t.width, s.width)
                val h = if (beside) max(t.height, s.height) else t.height + s.height
                layout(w, h) {
                    t.placeRelative(0, 0)
                    s.placeRelative(width - s.width, height - s.height)
                }
            },
        ) {
            Text(message, style = body)
            Text(time, style = caption)
        }
    }

    @Test
    fun chatBubblePlacesTimestampBesideShortTextAndBelowLongTextInLtrAndRtl() {
        for (dir in listOf(LayoutDirection.Ltr, LayoutDirection.Rtl)) {
            // Short message: fits beside the timestamp on one row.
            headless(widthDp = 240, heightDp = 120, density = 1f, layoutDirection = dir) {
                    ChatBubble(
                        message = "Hi",
                        time = "12:04",
                        modifier = Modifier.contentDescription("Bubble"),
                    )
                }
                .use { app ->
                    app.settle()
                    val bubble = app.find("Bubble")
                    val msg = app.find("Hi")
                    val stamp = app.find("12:04")

                    assertTrue(
                        msg.width + stamp.width <= 240f,
                        "Short message + timestamp must fit in 240 dp ($dir)",
                    )
                    assertEquals(
                        msg.width + stamp.width,
                        bubble.width,
                        1.5f,
                        "Bubble width wraps beside pair ($dir)",
                    )
                    assertEquals(
                        max(msg.height, stamp.height),
                        bubble.height,
                        1.5f,
                        "Bubble height is single row ($dir)",
                    )
                    assertEquals(bubble.top, msg.top, 1f, "Message sits at top ($dir)")
                    assertEquals(
                        bubble.bottom,
                        stamp.bottom,
                        1f,
                        "Timestamp aligns to bottom ($dir)",
                    )

                    if (dir == LayoutDirection.Ltr) {
                        assertEquals(bubble.left, msg.left, 1f, "LTR: message at start (left)")
                        assertEquals(bubble.right, stamp.right, 1f, "LTR: timestamp at end (right)")
                        assertTrue(
                            msg.right <= stamp.left + 1f,
                            "LTR: timestamp sits to the right of message",
                        )
                    } else {
                        assertEquals(bubble.right, msg.right, 1f, "RTL: message at start (right)")
                        assertEquals(bubble.left, stamp.left, 1f, "RTL: timestamp at end (left)")
                        assertTrue(
                            stamp.right <= msg.left + 1f,
                            "RTL: timestamp sits to the left of message",
                        )
                    }
                }

            // Long message: message + timestamp exceed 120 dp, so timestamp wraps onto the next
            // row.
            headless(widthDp = 120, heightDp = 200, density = 1f, layoutDirection = dir) {
                    ChatBubble(
                        message = "This message is long enough to wrap the timestamp below",
                        time = "12:04",
                        modifier = Modifier.contentDescription("Bubble"),
                    )
                }
                .use { app ->
                    app.settle()
                    val bubble = app.find("Bubble")
                    val msg = app.find("This message is long enough to wrap the timestamp below")
                    val stamp = app.find("12:04")

                    assertTrue(
                        msg.width + stamp.width > 120f,
                        "Long message + timestamp must exceed 120 dp ($dir)",
                    )
                    assertEquals(
                        max(msg.width, stamp.width),
                        bubble.width,
                        1.5f,
                        "Bubble width is max of stacked rows ($dir)",
                    )
                    assertEquals(
                        msg.height + stamp.height,
                        bubble.height,
                        1.5f,
                        "Bubble height is sum of stacked rows ($dir)",
                    )
                    assertTrue(stamp.top >= msg.bottom - 1f, "Timestamp sits below message ($dir)")

                    if (dir == LayoutDirection.Ltr) {
                        assertEquals(bubble.left, msg.left, 1f, "LTR stacked: message at left")
                        assertEquals(
                            bubble.right,
                            stamp.right,
                            1f,
                            "LTR stacked: timestamp at bottom-right",
                        )
                    } else {
                        assertEquals(bubble.right, msg.right, 1f, "RTL stacked: message at right")
                        assertEquals(
                            bubble.left,
                            stamp.left,
                            1f,
                            "RTL stacked: timestamp at bottom-left",
                        )
                    }
                }
        }
    }

    @Test
    fun reactivePlacementSignalReplacesWithoutRemeasuringWhileMeasureSignalRemeasures() {
        var gap by signal(10)
        var shiftX by signal(0)
        var measureCount = 0
        var placeCount = 0

        headless(widthDp = 200, heightDp = 100, density = 1f) {
                Layout(
                    modifier = Modifier.fillMaxSize(),
                    measurePolicy = { measurables, maxW, maxH ->
                        measureCount++
                        val spacing = gap
                        val a = measurables[0].measure(maxW, maxH)
                        val b = measurables[1].measure(maxW, maxH)
                        layout(a.width + spacing + b.width, max(a.height, b.height)) {
                            placeCount++
                            val x = shiftX
                            a.place(x, 0)
                            b.place(x + a.width + spacing, 0)
                        }
                    },
                ) {
                    Box(Modifier.size(20.dp, 20.dp).contentDescription("A"))
                    Box(Modifier.size(20.dp, 20.dp).contentDescription("B"))
                }
            }
            .use { app ->
                app.settle()
                assertEquals(1, measureCount)
                assertEquals(1, placeCount)
                assertEquals(0f, app.find("A").left, 0.5f)
                assertEquals(30f, app.find("B").left, 0.5f)

                // Placement-only read changes: re-places without re-measuring.
                shiftX = 25
                app.settle()
                assertEquals(
                    1,
                    measureCount,
                    "Signal read only in layout { } must not trigger re-measure",
                )
                assertEquals(2, placeCount)
                assertEquals(25f, app.find("A").left, 0.5f)
                assertEquals(55f, app.find("B").left, 0.5f)

                // Measure-phase read changes: re-measures and re-places.
                gap = 40
                app.settle()
                assertEquals(
                    2,
                    measureCount,
                    "Signal read in measurePolicy must trigger re-measure",
                )
                assertEquals(3, placeCount)
                assertEquals(25f, app.find("A").left, 0.5f)
                assertEquals(85f, app.find("B").left, 0.5f)
            }
    }

    @Test
    fun scaffoldBaseRespectsCallerSizeModifierAndBarPadding() {
        headless(widthDp = 360, heightDp = 640, density = 1f) {
                ScaffoldBase(
                    modifier = Modifier.size(200.dp, 300.dp).contentDescription("SizedScaffold"),
                    topBar = {
                        Box(Modifier.fillMaxWidth().height(48.dp).contentDescription("TopBar"))
                    },
                    bottomBar = {
                        Box(Modifier.fillMaxWidth().height(56.dp).contentDescription("BottomBar"))
                    },
                    floatingActionButton = { Box(Modifier.size(40.dp).contentDescription("Fab")) },
                    fabPosition = FabPosition.End,
                ) { padding ->
                    Box(Modifier.fillMaxSize().padding(padding)) {
                        Box(Modifier.size(20.dp).contentDescription("BodyStart"))
                    }
                }
            }
            .use { app ->
                app.settle()
                val scaffold = app.find("SizedScaffold")
                assertEquals(200f, scaffold.width, 0.5f)
                assertEquals(300f, scaffold.height, 0.5f)
                assertEquals(48f, app.find("BodyStart").top, 0.5f)
                assertEquals(300f - 56f, app.find("BottomBar").top, 0.5f)
                val fab = app.find("Fab")
                assertEquals(200f - 16f - 40f, fab.left, 0.5f)
                assertEquals(300f - 56f - 16f - 40f, fab.top, 0.5f)
            }
    }
}
