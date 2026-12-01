package crow.inject

import crow.signals.flush
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch

/** `StateHolder.holderScope` (docs/proposal/OWNER-SCOPE.md §2). */
class StateHolderScopeTest {
    private class Holder : StateHolder() {
        val events = ArrayList<String>()
        lateinit var job: Job
        val scope: CoroutineScope
            get() = holderScope

        fun start() {
            job = holderScope.launch {
                try {
                    awaitCancellation()
                } finally {
                    events += "finally"
                }
            }
        }

        override fun onCleared() {
            if (::job.isInitialized) events += "cleared:cancelled=${job.isCancelled}"
        }
    }

    @Test
    fun closeCancelsBeforeOnClearedAndIsIdempotent() {
        val holder = Holder()
        holder.start()
        flush()
        assertTrue(holder.job.isActive)
        holder.close()
        holder.close()
        flush()
        assertEquals(listOf("cleared:cancelled=true", "finally"), holder.events)
    }

    @Test
    fun afterCloseTheScopeLaunchesNothing() {
        val used =
            Holder().apply {
                start()
                close()
            }
        val unused =
            object : StateHolder() {
                    val scope: CoroutineScope
                        get() = holderScope
                }
                .apply { close() }
        for (scope in listOf(used.scope, unused.scope)) {
            var ran = false
            scope.launch { ran = true }
            flush()
            assertFalse(ran)
        }
    }

    @Test
    fun anUncaughtFailureFailsTheFlushInsteadOfVanishing() {
        val holder = Holder()
        holder.scope.launch { error("holder boom") }
        val e = assertFailsWith<IllegalStateException> { flush() }
        assertEquals("holder boom", e.message)
        holder.close()
    }
}
