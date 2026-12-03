package crow.runtime

import crow.signals.currentOwner
import crow.signals.detachedRoot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AgentBridgeRuntimeTest {
    @Test
    fun backDispatcherTracksIsGestureInProgress() {
        val dispatcher = BackDispatcher()
        val preview =
            object : BackPreview {
                override fun progress(event: BackEvent) {}

                override fun cancel() {}
            }
        val owner = detachedRoot {
            val o = currentOwner()!!
            dispatcher.register(
                owner = o,
                enabled = { true },
                preview = { preview },
                handle = {},
            )
            o
        }
        try {
            assertFalse(dispatcher.isGestureInProgress)
            assertTrue(dispatcher.startGesture(BackEvent(0f, 0f, BackEdge.Start)))
            assertTrue(dispatcher.isGestureInProgress)

            dispatcher.cancelGesture()
            assertFalse(dispatcher.isGestureInProgress)

            assertTrue(dispatcher.startGesture(BackEvent(0f, 0f, BackEdge.Start)))
            assertTrue(dispatcher.isGestureInProgress)
            dispatcher.commitGesture()
            assertFalse(dispatcher.isGestureInProgress)
        } finally {
            owner.dispose()
        }
    }

    @Test
    fun textChangeReportsRevertedOnMaxLengthAndInputTransformation() {
        val state = TextState("ab").apply { maxLength = 3 }
        val changes = ArrayList<TextChange>()
        val stop = state.addChangeListener { changes += it }
        try {
            // Accepted edit
            state.edit {
                replace(0, length, "abc")
                select(length)
            }
            assertEquals("abc", state.text)
            assertEquals(1, changes.size)
            assertFalse(changes.last().reverted)

            // Rejected by maxLength -> reverted = true
            state.edit {
                replace(0, length, "abcd")
                select(length)
            }
            assertEquals("abc", state.text)
            assertTrue(changes.last().reverted)

            // Rejected by InputTransformation
            state.inputTransformation = InputTransformation { edit, _ ->
                if (edit.toString().contains("x")) edit.revertAllChanges()
            }
            state.edit {
                replace(0, length, "ax")
                select(length)
            }
            assertEquals("abc", state.text)
            assertTrue(changes.last().reverted)

            // Accepted by InputTransformation
            state.edit {
                replace(0, length, "ok")
                select(length)
            }
            assertEquals("ok", state.text)
            assertFalse(changes.last().reverted)
        } finally {
            stop()
        }
    }
}
