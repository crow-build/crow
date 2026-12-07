package crow.agent.android

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.Settings
import crow.agent.IntentLaunch
import crow.agent.IntentRequest
import crow.agent.SettingsPage
import java.time.DayOfWeek
import java.util.Calendar
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AndroidIntentExecutorTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private var foreground = true
    private val executor = AndroidIntentExecutor(app, isForegroundNow = { foreground }, io = Dispatchers.Unconfined)

    private fun launch(request: IntentRequest): Pair<IntentLaunch, Intent?> = runBlocking {
        val result = executor.launch(request)
        result to shadowOf(app).nextStartedActivity
    }

    @Test
    fun eachRequestBecomesItsExactIntent() {
        val (alarm, alarmIntent) = launch(IntentRequest.SetAlarm(7, 30, "Gym", listOf(DayOfWeek.MONDAY, DayOfWeek.SUNDAY)))
        assertEquals(IntentLaunch.Opened(), alarm)
        alarmIntent!!.run {
            assertEquals(AlarmClock.ACTION_SET_ALARM, action)
            assertEquals(7, getIntExtra(AlarmClock.EXTRA_HOUR, -1))
            assertEquals(30, getIntExtra(AlarmClock.EXTRA_MINUTES, -1))
            assertEquals(false, getBooleanExtra(AlarmClock.EXTRA_SKIP_UI, true))
            assertEquals("Gym", getStringExtra(AlarmClock.EXTRA_MESSAGE))
            assertEquals(arrayListOf(Calendar.MONDAY, Calendar.SUNDAY), getIntegerArrayListExtra(AlarmClock.EXTRA_DAYS))
            assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK, flags and Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        val (_, timer) = launch(IntentRequest.SetCountdown(90, null))
        assertEquals(AlarmClock.ACTION_SET_TIMER, timer!!.action)
        assertEquals(90, timer.getIntExtra(AlarmClock.EXTRA_LENGTH, -1))
        assertEquals(false, timer.getBooleanExtra(AlarmClock.EXTRA_SKIP_UI, true))

        val (_, event) = launch(IntentRequest.InsertCalendarEvent("Lunch", 1_000L, 2_000L, false, "Cafe", null))
        assertEquals(Intent.ACTION_INSERT, event!!.action)
        assertEquals(CalendarContract.Events.CONTENT_URI, event.data)
        assertEquals("Lunch", event.getStringExtra(CalendarContract.Events.TITLE))
        assertEquals(1_000L, event.getLongExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, -1))
        assertEquals(2_000L, event.getLongExtra(CalendarContract.EXTRA_EVENT_END_TIME, -1))
        assertEquals("Cafe", event.getStringExtra(CalendarContract.Events.EVENT_LOCATION))

        val (_, mail) = launch(IntentRequest.ComposeEmail(listOf("a@example.com"), "Hi", "Body"))
        assertEquals(Intent.ACTION_SENDTO, mail!!.action)
        assertEquals("mailto:", mail.dataString)
        assertEquals(listOf("a@example.com"), mail.getStringArrayExtra(Intent.EXTRA_EMAIL)!!.toList())

        val (_, share) = launch(IntentRequest.ShareText("Hello", null))
        assertEquals(Intent.ACTION_CHOOSER, share!!.action)
        @Suppress("DEPRECATION") // The typed overload needs API 33; this test runs on 35 but reads both.
        val inner = share.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
        assertEquals(Intent.ACTION_SEND, inner.action)
        assertEquals("Hello", inner.getStringExtra(Intent.EXTRA_TEXT))

        val (_, dial) = launch(IntentRequest.DialNumber("+1 (555) 010-0199"))
        assertEquals(Intent.ACTION_DIAL, dial!!.action)
        assertEquals("tel", dial.data!!.scheme)
        assertEquals("+1 (555) 010-0199", dial.data!!.schemeSpecificPart)

        val (_, mapsQuery) = launch(IntentRequest.OpenMaps("coffee & tea", null, null, null))
        assertEquals(Intent.ACTION_VIEW, mapsQuery!!.action)
        assertEquals("geo:0,0?q=coffee%20%26%20tea", mapsQuery.dataString)

        val (_, mapsPoint) = launch(IntentRequest.OpenMaps(null, 52.52, 13.405, "Office"))
        assertEquals("geo:52.520000,13.405000?q=52.520000,13.405000(Office)", mapsPoint!!.dataString)

        val (_, wifi) = launch(IntentRequest.OpenSettings(SettingsPage.Wifi))
        assertEquals(Settings.ACTION_WIFI_SETTINGS, wifi!!.action)
        val (_, info) = launch(IntentRequest.OpenSettings(SettingsPage.AppInfo))
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, info!!.action)
        assertEquals("package:${app.packageName}", info.dataString)
    }

    @Test
    fun nothingStartsWhileTheAppIsInTheBackground() {
        foreground = false
        val (result, started) = launch(IntentRequest.SetCountdown(60, null))
        assertEquals(IntentLaunch.NotForeground, result)
        assertNull(started)
    }

    @Test
    fun aMissingAppIsNoAppNotACrash() {
        shadowOf(app).checkActivities(true)
        val (result, started) = launch(IntentRequest.OpenMaps("cafe", null, null, null))
        assertEquals(IntentLaunch.NoApp, result)
        assertNull(started)
    }

    @Test
    fun openAppFindsLauncherAppsByPackageOrLabelAndNeverItself() {
        installLauncherApp("com.example.notes", "Notes")
        installLauncherApp("org.other.notes", "Notes")
        installLauncherApp("com.example.maps", "Maps")
        installLauncherApp("com.example.mapsplus", "Maps Plus")
        installLauncherApp("com.example.gmaps", "Google Maps")
        installLauncherApp(app.packageName, "Self")

        val (byPkg, started) = launch(IntentRequest.OpenApp("com.example.maps"))
        assertEquals(IntentLaunch.Opened(packageName = "com.example.maps"), byPkg)
        assertEquals("com.example.maps", started!!.component?.packageName ?: started.`package`)

        assertEquals(IntentLaunch.Opened(packageName = "com.example.maps"), launch(IntentRequest.OpenApp("maps")).first)
        // Candidate order is the package manager's, not a contract.
        val ambiguous = launch(IntentRequest.OpenApp("Notes")).first as IntentLaunch.AppAmbiguous
        assertEquals(setOf("com.example.notes", "org.other.notes"), ambiguous.candidates.toSet())
        val close = launch(IntentRequest.OpenApp("map")).first as IntentLaunch.AppNotFound
        assertEquals(setOf("com.example.maps", "com.example.mapsplus", "com.example.gmaps"), close.candidates.toSet())
        assertEquals(IntentLaunch.AppNotFound(), launch(IntentRequest.OpenApp("Self")).first)
    }

    private fun installLauncherApp(pkg: String, label: String) {
        val pm = shadowOf(app.packageManager)
        val component = ComponentName(pkg, "$pkg.Main")
        if (pkg != app.packageName) {
            pm.installPackage(
                PackageInfo().apply {
                    packageName = pkg
                    applicationInfo = ApplicationInfo().apply {
                        packageName = pkg
                        nonLocalizedLabel = label
                    }
                }
            )
        }
        pm.addActivityIfNotPresent(component)
        pm.addIntentFilterForActivity(
            component,
            IntentFilter(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_LAUNCHER) },
        )
        pm.addOrUpdateActivity(
            ActivityInfo().apply {
                packageName = pkg
                name = component.className
                nonLocalizedLabel = label
                applicationInfo = ApplicationInfo().apply { packageName = pkg }
            }
        )
    }
}
