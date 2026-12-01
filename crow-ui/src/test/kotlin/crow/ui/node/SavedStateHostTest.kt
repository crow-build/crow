package crow.ui.node

import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import crow.runtime.savedState
import crow.signals.Reactivity
import crow.signals.Scheduler
import crow.signals.Signal
import crow.signals.flush
import crow.ui.saveInstanceState
import crow.ui.setContent
import kotlin.test.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Process death on Android: a host saves into the activity's Bundle and a new host restores from
 * it.
 */
@RunWith(RobolectricTestRunner::class)
class SavedStateHostTest {
    private fun host() = CrowView(ApplicationProvider.getApplicationContext())

    @Test
    fun savedValuesComeBackInANewHostFromTheBundle() {
        Reactivity.scheduler = Scheduler.Manual
        lateinit var query: Signal<String>
        val first = host()
        val owner = first.setContent(null) { query = savedState("query", "") }
        flush()
        query.value = "bulbasaur"
        val outState = Bundle()
        first.saveInstanceState(outState)
        owner.dispose()

        // The process died; the activity is recreated with the Bundle it saved.
        lateinit var restored: Signal<String>
        val second = host()
        val owner2 = second.setContent(outState) { restored = savedState("query", "") }
        flush()
        assertEquals("bulbasaur", restored.value)
        owner2.dispose()
    }

    @Test
    fun aBundleFromAnotherBuildIsIgnored() {
        Reactivity.scheduler = Scheduler.Manual
        val outState = Bundle()
        val first = host()
        lateinit var s: Signal<Int>
        first
            .setContent(null) { s = savedState("page", 1) }
            .also {
                flush()
                s.value = 9
                first.saveInstanceState(outState)
                it.dispose()
            }
        outState
            .getBundle("crow.saved")!!
            .putLong("version", -42L) // saved by a different versionCode

        lateinit var restored: Signal<Int>
        host()
            .setContent(outState) { restored = savedState("page", 1) }
            .also {
                flush()
                it.dispose()
            }
        assertEquals(1, restored.value)
    }
}
