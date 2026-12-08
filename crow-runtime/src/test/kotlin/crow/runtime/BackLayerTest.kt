package crow.runtime

import crow.signals.Owner
import crow.signals.contextOf
import crow.signals.currentOwner
import crow.signals.root
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Back layers: an overlay's handlers stay above the screen's, whenever the screen registers. */
class BackLayerTest {
    @Test
    fun aLayerKeepsBackFromHandlersRegisteredLaterBelowIt() = root { dispose ->
        val back = BackDispatcher()
        val log = ArrayList<String>()
        LocalBack(back) {
            val dialog = BackLayer(1)
            LocalBackLayer(dialog) { onBack { log += "dialog" } }
            onBack { log += "screen, registered after the dialog opened" }
            back.dispatch()
            // A menu opened from the dialog is a higher layer; inside a layer, the latest wins.
            LocalBackLayer(BackLayer(2)) { onBack { log += "menu" } }
            LocalBackLayer(dialog) { onBack { log += "a field inside the dialog" } }
            back.dispatch()
        }
        assertEquals(listOf("dialog", "menu"), log)
        dispose()
    }

    @Test
    fun aDisabledLayerHandlerLetsBackThroughAndReorderingMovesALayerUp() = root { dispose ->
        val back = BackDispatcher()
        val log = ArrayList<String>()
        LocalBack(back) {
            var tooltipOpen = false
            val a = BackLayer(1)
            val b = BackLayer(2)
            LocalBackLayer(a) { onBack { log += "a" } }
            LocalBackLayer(b) { onBack(enabled = { tooltipOpen }) { log += "b" } }
            back.dispatch() // b declines: a gets it
            a.order = 3 // a was reopened above b
            tooltipOpen = true
            back.dispatch()
        }
        assertEquals(listOf("a", "a"), log)
        dispose()
    }

    @Test
    fun hasHandlerReactsToOwnerActivationChanges() = root { dispose ->
        crow.signals.Reactivity.scheduler = crow.signals.Scheduler.Manual
        val back = BackDispatcher()
        val observed = ArrayList<Boolean>()
        lateinit var screenOwner: crow.signals.Owner

        LocalBack(back) {
            crow.signals.renderEffect({ back.hasHandler }) { v, _ -> observed += v }
            root {
                screenOwner = crow.signals.currentOwner()!!
                onBack {}
            }
        }
        crow.signals.flush()
        assertEquals(listOf(false, true), observed)

        screenOwner.setActive(false)
        crow.signals.flush()
        assertEquals(listOf(false, true, false), observed)

        screenOwner.setActive(true)
        crow.signals.flush()
        assertEquals(listOf(false, true, false, true), observed)
        dispose()
    }

    @Test
    fun dispatchAndPredictiveGestureRestoreHandlerOwnerContext() {
        val localTag = contextOf("default")
        val back = BackDispatcher()
        val seen = ArrayList<String>()
        lateinit var disposeRoot: () -> Unit

        root { dispose ->
            disposeRoot = dispose
            LocalBack(back) {
                localTag("screen-a") {
                    onBack(
                        preview = {
                            seen += "preview:${localTag.current}"
                            object : BackPreview {
                                override fun progress(event: BackEvent) {}

                                override fun cancel() {}
                            }
                        }
                    ) {
                        seen += "handle:${localTag.current}"
                    }
                }
            }
        }

        // Dispatch from outside any owner still sees the handler's provided context.
        assertTrue(back.dispatch())
        // Dispatch from under a different context provider still sees the handler's context.
        root { dispose ->
            localTag("caller") {
                assertTrue(back.startGesture(BackEvent(0.2f)))
                assertTrue(back.commitGesture())
            }
            dispose()
        }

        assertEquals(listOf("handle:screen-a", "preview:screen-a", "handle:screen-a"), seen)
        disposeRoot()
    }

    @Test
    fun commitGestureSkipsDisposedOwnerWhenRestoringContext() {
        val localTag = contextOf("default")
        val back = BackDispatcher()
        lateinit var disposeHandlerOwner: () -> Unit
        var ownerDuringHandle: Owner? = null
        var tagDuringHandle: String? = null

        val disposeOuter = root { d ->
            LocalBack(back) {
                localTag("inner") {
                    root { dispose ->
                        disposeHandlerOwner = dispose
                        onBack(
                            preview = {
                                object : BackPreview {
                                    override fun progress(event: BackEvent) {}

                                    override fun cancel() {}

                                    override fun commit() {
                                        // Disposing during commit must prevent runWithOwner from
                                        // restoring the disposed owner.
                                        disposeHandlerOwner()
                                    }
                                }
                            }
                        ) {
                            ownerDuringHandle = currentOwner()
                            tagDuringHandle = localTag.current
                        }
                    }
                }
            }
            d
        }

        assertTrue(back.startGesture())
        assertTrue(back.commitGesture())
        assertNull(ownerDuringHandle, "disposed handler owner must not be restored")
        assertEquals("default", tagDuringHandle)
        assertFalse(back.dispatch(), "disposed handler must not be selected again")
        disposeOuter()
    }
}
