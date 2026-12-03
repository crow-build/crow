package crow.ui

import crow.ui.test.headless
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class BalloonStateTest {
    @Test
    fun toggleFlipsVisibilityFromHiddenAndShown() {
        val state = BalloonState()
        assertFalse(state.isVisible.value)

        state.toggle()
        assertTrue(state.isVisible.value)

        state.toggle()
        assertFalse(state.isVisible.value)

        val initiallyVisible = BalloonState(visible = true)
        assertTrue(initiallyVisible.isVisible.value)
        initiallyVisible.toggle()
        assertFalse(initiallyVisible.isVisible.value)
        initiallyVisible.toggle()
        assertTrue(initiallyVisible.isVisible.value)
    }

    @Test
    fun toggleShowsAndDismissesMountedBalloonBase() {
        val anchorRef = AnchorRef()
        val state = BalloonState()
        headless(widthDp = 240, heightDp = 200, density = 1f) {
                Box(Modifier.fillMaxSize().padding(top = 120.dp, start = 80.dp)) {
                    Box(Modifier.size(40.dp).anchor(anchorRef))
                    BalloonBase(
                        state = state,
                        anchor = anchorRef,
                        side = PopupSide.Above,
                    ) {
                        Text("Hint")
                    }
                }
            }
            .use { app ->
                app.settle()
                assertNull(app.findOrNull("Hint"))

                state.toggle()
                app.settle()
                assertEquals(true, state.isVisible.value)
                assertNotNull(app.findOrNull("Hint"))

                state.toggle()
                app.settle()
                assertEquals(false, state.isVisible.value)
                assertNull(app.findOrNull("Hint"))
            }
    }
}
