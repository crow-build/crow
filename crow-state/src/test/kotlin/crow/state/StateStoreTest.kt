package crow.state

import crow.signals.SignalInspection
import crow.signals.effect
import crow.signals.flush
import crow.signals.getValue
import crow.signals.root
import crow.signals.setValue
import crow.signals.signal
import crow.signals.subscriberCount
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class StateStoreTest {

    private sealed interface EditorIntent {
        data class SetTitle(val text: String) : EditorIntent

        data class SetBody(val text: String) : EditorIntent

        data class SetBoth(val title: String, val body: String) : EditorIntent

        data class ChainToBody(val title: String, val body: String) : EditorIntent

        data object Undo : EditorIntent

        data object Redo : EditorIntent
    }

    private class EditorStore(capacity: Int = 3) : StateStore<EditorIntent>() {
        val titleSignal = signal("")
        val bodySignal = signal("")
        var title by titleSignal
        var body by bodySignal
        var clearedCount = 0

        val history =
            undoHistory(
                capacity = capacity,
                snapshot = { title to body },
                restore = { (t, b) ->
                    title = t
                    body = b
                },
            )

        override fun handle(intent: EditorIntent) {
            when (intent) {
                is EditorIntent.SetTitle -> {
                    history.record("Edit title")
                    title = intent.text
                }
                is EditorIntent.SetBody -> {
                    history.record("Edit body")
                    body = intent.text
                }
                is EditorIntent.SetBoth -> {
                    history.record("Edit both")
                    title = intent.title
                    body = intent.body
                }
                is EditorIntent.ChainToBody -> {
                    title = intent.title
                    dispatch(EditorIntent.SetBody(intent.body))
                }
                EditorIntent.Undo -> {
                    history.undo()
                }
                EditorIntent.Redo -> {
                    history.redo()
                }
            }
        }

        override fun onCleared() {
            clearedCount++
        }
    }

    @OptIn(SignalInspection::class)
    @Test
    fun fineGrainedSignalsBatchingReentrantDispatchAndDisposal() {
        lateinit var store: EditorStore
        val titleLog = ArrayList<String>()
        val bodyLog = ArrayList<String>()
        val combinedLog = ArrayList<Pair<String, String>>()

        val disposeRoot = root { d ->
            store = EditorStore()
            effect({ store.title }) { v, _ -> titleLog += v }
            effect({ store.body }) { v, _ -> bodyLog += v }
            effect({ store.title to store.body }) { v, _ -> combinedLog += v }
            d
        }
        flush()
        assertEquals(listOf(""), titleLog)
        assertEquals(listOf(""), bodyLog)
        assertEquals(listOf("" to ""), combinedLog)

        // Fine-grained: updating title never wakes body observer.
        store.dispatch(EditorIntent.SetTitle("Hello"))
        flush()
        assertEquals(listOf("", "Hello"), titleLog)
        assertEquals(listOf(""), bodyLog)
        assertEquals(listOf("" to "", "Hello" to ""), combinedLog)

        // Single batch: updating both signals inside one dispatch triggers combined observer ONCE.
        store.dispatch(EditorIntent.SetBoth("A", "B"))
        flush()
        assertEquals(listOf("" to "", "Hello" to "", "A" to "B"), combinedLog)

        // Reentrant dispatch queues FIFO and drains before returning.
        store.dispatch(EditorIntent.ChainToBody("C", "D"))
        assertEquals("C", store.title)
        assertEquals("D", store.body)
        flush()
        assertEquals(listOf("" to "", "Hello" to "", "A" to "B", "C" to "D"), combinedLog)

        // Disposing owner disposes store and all observers cleanly.
        disposeRoot()
        assertTrue(store.isDisposed)
        assertEquals(1, store.clearedCount)
        assertEquals(0, subscriberCount(store.titleSignal))
        assertEquals(0, subscriberCount(store.bodySignal))

        // Post-disposal dispatches are ignored; close() is idempotent.
        store.dispatch(EditorIntent.SetTitle("Ignored"))
        assertEquals("C", store.title)
        store.close()
        assertEquals(1, store.clearedCount)
    }

    @Test
    fun middlewareChainTransformsInterceptsAndCanBeRemoved() {
        val log = ArrayList<String>()
        val store = EditorStore()

        val d1 = store.use { intent, next ->
            log += "m1:before:$intent"
            next(intent)
            log += "m1:after:$intent"
        }
        store.use { intent, next ->
            log += "m2:before"
            val rewritten =
                if (intent is EditorIntent.SetTitle) {
                    EditorIntent.SetTitle(intent.text.uppercase())
                } else {
                    intent
                }
            next(rewritten)
            log += "m2:after"
        }

        store.dispatch(EditorIntent.SetTitle("crow"))
        assertEquals("CROW", store.title)
        assertEquals(
            listOf(
                "m1:before:SetTitle(text=crow)",
                "m2:before",
                "m2:after",
                "m1:after:SetTitle(text=crow)",
            ),
            log,
        )

        // Removing first middleware leaves only second.
        log.clear()
        d1.dispose()
        store.dispatch(EditorIntent.SetTitle("state"))
        assertEquals("STATE", store.title)
        assertEquals(listOf("m2:before", "m2:after"), log)

        // Suppression middleware skips handle.
        store.use { _, _ -> /* drop */ }
        store.dispatch(EditorIntent.SetTitle("dropped"))
        assertEquals("STATE", store.title)

        store.dispose()
    }

    @OptIn(SignalInspection::class)
    @Test
    fun undoHistoryRingBufferBoundsLabelsAndZeroLeaks() {
        var text = "v0"
        val history =
            undoHistory(
                capacity = 3,
                snapshot = { text },
                restore = { text = it },
            )

        val undoCounts = ArrayList<Int>()
        val dispose = root { d ->
            effect({ history.undoCount.value }) { c, _ -> undoCounts += c }
            d
        }
        flush()
        assertEquals(listOf(0), undoCounts)
        assertFalse(history.canUndo.value)
        assertFalse(history.canRedo.value)
        assertFalse(history.undo())
        assertFalse(history.redo())

        // Push 4 edits into capacity-3 ring buffer -> oldest ("v0") evicted.
        history.record("e1")
        text = "v1"
        history.record("e2")
        text = "v2"
        history.record("e3")
        text = "v3"
        history.record("e4")
        text = "v4"
        flush()

        assertEquals(3, history.undoCount.value)
        assertTrue(history.canUndo.value)
        assertEquals("e4", history.lastUndoLabel.value)
        assertNull(history.lastRedoLabel.value)

        assertTrue(history.undo())
        assertEquals("v3", text)
        assertEquals("e4", history.lastRedoLabel.value)
        assertTrue(history.undo())
        assertEquals("v2", text)
        assertTrue(history.undo())
        assertEquals("v1", text)
        // "v0" was evicted due to capacity = 3.
        assertFalse(history.undo())
        assertEquals(0, history.undoCount.value)
        assertEquals(3, history.redoCount.value)

        // Redo restores v2, then a new record clears remaining redo entries.
        assertTrue(history.redo())
        assertEquals("v2", text)
        assertEquals(1, history.undoCount.value)
        assertEquals(2, history.redoCount.value)

        history.record("branch")
        text = "v2-branch"
        assertEquals(2, history.undoCount.value)
        assertEquals(0, history.redoCount.value)
        assertFalse(history.canRedo.value)

        history.clear()
        assertEquals(0, history.undoCount.value)
        assertEquals(0, history.redoCount.value)
        assertNull(history.lastUndoLabel.value)

        dispose()
        assertEquals(0, subscriberCount(history.undoCount))
        assertEquals(0, subscriberCount(history.canUndo))
        assertEquals(0, subscriberCount(history.redoCount))
        assertEquals(0, subscriberCount(history.canRedo))
    }

    @OptIn(SignalInspection::class)
    @Test
    fun timeTravelControllerRingBufferJumpStepAndMiddleware() {
        val clock = TestMachineClock(initialTimeMs = 1_000L)
        val store = EditorStore()
        val controller =
            TimeTravelController<Pair<String, String>>(
                capacity = 3,
                clock = clock,
                restore = { (t, b) ->
                    store.title = t
                    store.body = b
                },
            )
        store.use(controller.recordingMiddleware(snapshot = { store.title to store.body }))

        val indices = ArrayList<Int>()
        val dispose = root { d ->
            effect({ controller.currentIndex.value }) { idx, _ -> indices += idx }
            d
        }
        flush()
        assertEquals(listOf(-1), indices)
        assertFalse(controller.stepBack())
        assertFalse(controller.stepForward())

        controller.record("initial", "" to "")
        clock.advanceBy(100.milliseconds)
        store.dispatch(EditorIntent.SetTitle("t1"))
        clock.advanceBy(250.milliseconds)
        store.dispatch(EditorIntent.SetBody("b1"))
        clock.advanceBy(50.milliseconds)
        // Capacity 3: evicts "initial", keeps t1, b1, t2.
        store.dispatch(EditorIntent.SetTitle("t2"))
        flush()

        assertEquals(3, controller.entries.value.size)
        assertEquals(2, controller.currentIndex.value)
        assertEquals(listOf(1100L, 1350L, 1400L), controller.entries.value.map { it.timestampMs })
        assertTrue(controller.canStepBack.value)
        assertFalse(controller.canStepForward.value)

        assertTrue(controller.stepBack())
        assertEquals("t1" to "b1", store.title to store.body)
        assertEquals(1, controller.currentIndex.value)

        assertTrue(controller.jumpTo(0))
        assertEquals("t1" to "", store.title to store.body)
        assertFalse(controller.canStepBack.value)
        assertTrue(controller.canStepForward.value)

        // Recording from index 0 truncates future entries (indices 1 and 2).
        clock.advanceBy(20.milliseconds)
        controller.record("forked", "fork" to "data")
        assertEquals(2, controller.entries.value.size)
        assertEquals(1, controller.currentIndex.value)
        assertEquals("forked", controller.entries.value.last().label)
        assertEquals(1420L, controller.entries.value.last().timestampMs)

        assertFalse(controller.jumpTo(-1))
        assertFalse(controller.jumpTo(99))

        dispose()
        store.dispose()
        assertEquals(0, subscriberCount(controller.entries))
        assertEquals(0, subscriberCount(controller.currentIndex))
    }
}
