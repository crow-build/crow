package crow.ui.test

import crow.signals.currentCoroutineScope
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Test hosts and owner coroutine scopes (docs/proposal/OWNER-SCOPE.md §3–4). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OwnerScopeHostTest {

    @Test
    fun headlessCloseRunsCancelledJobsFinallyBlocksBeforeReturning() {
        val log = ArrayList<String>()
        val app =
            headless(widthDp = 100, heightDp = 100, density = 1f) {
                currentCoroutineScope().launch {
                    try {
                        awaitCancellation()
                    } finally {
                        log += "finally"
                    }
                }
            }
        app.frame()
        app.close()
        assertEquals(listOf("finally"), log)
    }

    @Test
    fun theProcessScopeExistsFromTheStartAndDrainsOnClose() {
        val log = ArrayList<String>()
        val process = TestProcessHost()
        val scope = process.owner.coroutineScope
        assertTrue(scope === process.owner.coroutineScope, "made once, at creation")
        scope.launch {
            try {
                awaitCancellation()
            } finally {
                log += "finally"
            }
        }
        crow.signals.flush()
        process.close()
        assertEquals(listOf("finally"), log)
    }
}
