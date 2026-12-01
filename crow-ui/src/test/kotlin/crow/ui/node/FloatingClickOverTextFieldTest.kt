package crow.ui.node

import crow.runtime.TextState
import crow.ui.Alignment
import crow.ui.Box
import crow.ui.Modifier
import crow.ui.Text
import crow.ui.TextField
import crow.ui.align
import crow.ui.clickable
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.size
import crow.ui.test.headless
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Regression tests for draw-order hit-testing between [TextFieldNode] and overlapping clickable
 * nodes (e.g. a floating glass Back pill painted above a scrolled form containing a `TextField`).
 */
@RunWith(RobolectricTestRunner::class)
class FloatingClickOverTextFieldTest {

    @Test
    fun floatingClickableButtonInFrontOfTextFieldWinsTapAndDoesNotFocusField() {
        val fieldState = TextState("")
        var backClicks = 0

        headless(widthDp = 360, heightDp = 400, density = 1f) {
                Box(Modifier.fillMaxSize()) {
                    // Background form field positioned at top-start (as if scrolled under top
                    // chrome).
                    TextField(
                        state = fieldState,
                        modifier = Modifier.fillMaxWidth().height(56.dp),
                    )
                    // Floating button painted IN FRONT of the TextField.
                    Box(
                        Modifier.size(120.dp, 48.dp).align(Alignment.TopStart).clickable {
                            backClicks++
                        },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("Back")
                    }
                }
            }
            .use { app ->
                app.settle()
                val fieldNode =
                    app.root.let { root ->
                        var found: TextFieldNode? = null
                        fun walk(n: LNode) {
                            if (n is TextFieldNode) found = n
                            n.children?.forEach(::walk)
                        }
                        walk(root)
                        requireNotNull(found)
                    }

                // Tapping the floating Back button over the TextField must trigger onClick, not
                // focus the field.
                app.tap(60f, 24f)
                app.settle()
                assertEquals(1, backClicks, "Floating button in front must receive the tap")
                assertFalse(
                    fieldNode.isFocused,
                    "Occluded TextField behind button must not steal focus",
                )

                // Tapping the exposed part of the TextField to the right of the button focuses it
                // normally.
                app.tap(240f, 24f)
                app.settle()
                assertTrue(
                    fieldNode.isFocused,
                    "Exposed portion of TextField must still focus when tapped",
                )
                assertEquals(1, backClicks)
            }
    }

    @Test
    fun textFieldInFrontOfClickableSiblingStillFocusesOnTap() {
        val fieldState = TextState("")
        var bgClicks = 0

        headless(widthDp = 360, heightDp = 400, density = 1f) {
                Box(Modifier.fillMaxSize()) {
                    // Background clickable row behind a floating composer TextField.
                    Box(
                        Modifier.fillMaxWidth()
                            .height(80.dp)
                            .align(Alignment.BottomCenter)
                            .clickable { bgClicks++ }
                    ) {
                        Text("Background row")
                    }
                    TextField(
                        state = fieldState,
                        modifier =
                            Modifier.fillMaxWidth().height(56.dp).align(Alignment.BottomCenter),
                    )
                }
            }
            .use { app ->
                app.settle()
                val fieldNode =
                    app.root.let { root ->
                        var found: TextFieldNode? = null
                        fun walk(n: LNode) {
                            if (n is TextFieldNode) found = n
                            n.children?.forEach(::walk)
                        }
                        walk(root)
                        requireNotNull(found)
                    }

                app.tap(180f, 372f)
                app.settle()
                assertTrue(
                    fieldNode.isFocused,
                    "TextField in front of clickable sibling must focus",
                )
                assertEquals(
                    0,
                    bgClicks,
                    "Background clickable sibling must not fire under TextField",
                )
            }
    }
}
