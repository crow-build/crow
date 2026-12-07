package crow.agent.android

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.Settings
import crow.agent.IntentBackend
import crow.agent.IntentLaunch
import crow.agent.IntentRequest
import crow.agent.SettingsPage
import java.time.DayOfWeek
import java.util.Locale
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Opens [IntentRequest]s as Android intents for `crow.agent.IntentTools` (`RAVEN-R8.md` §5).
 *
 * Each request becomes one fixed intent (an alarm or countdown in the clock app, the calendar
 * editor, a `mailto:` draft, the share sheet, the dialer, a `geo:` link, a launcher activity, or
 * one settings page), started only while the app is on screen: Android blocks background activity starts, and
 * `IntentTools` asks the person first in that case. A missing app comes back as
 * [IntentLaunch.NoApp], never as an exception.
 *
 * `open_app` lists launcher activities, which on Android 11+ needs the app to declare a
 * `MAIN`/`LAUNCHER` `<queries>` entry; without it, only apps visible to every app are found.
 *
 * @param context Any context; the application context is used.
 * @param isForegroundNow Whether the app is on screen now (e.g. `ProcessHost.isForeground.peek()`).
 * @param io Where package lookups run.
 */
public class AndroidIntentExecutor(
    context: Context,
    private val isForegroundNow: () -> Boolean,
    private val io: CoroutineContext = Dispatchers.IO,
) : IntentBackend {
    private val app: Context = context.applicationContext ?: context

    override val isForeground: Boolean
        get() = isForegroundNow()

    override suspend fun launch(request: IntentRequest): IntentLaunch {
        if (!isForegroundNow()) return IntentLaunch.NotForeground
        val intent: Intent
        var opened: String? = null
        when (request) {
            is IntentRequest.OpenApp -> {
                when (val match = withContext(io) { findApp(request.name) }) {
                    is AppMatch.One -> {
                        intent = match.intent
                        opened = match.packageName
                    }
                    is AppMatch.Many -> return IntentLaunch.AppAmbiguous(match.packages)
                    is AppMatch.None -> return IntentLaunch.AppNotFound(match.close)
                }
            }
            else -> intent = intentFor(request)
        }
        return try {
            app.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            IntentLaunch.Opened(packageName = opened)
        } catch (_: ActivityNotFoundException) {
            IntentLaunch.NoApp
        } catch (_: SecurityException) {
            IntentLaunch.Refused
        }
    }

    /** The intent for every request but [IntentRequest.OpenApp]. */
    internal fun intentFor(request: IntentRequest): Intent =
        when (request) {
            is IntentRequest.SetAlarm ->
                Intent(AlarmClock.ACTION_SET_ALARM)
                    .putExtra(AlarmClock.EXTRA_HOUR, request.hour)
                    .putExtra(AlarmClock.EXTRA_MINUTES, request.minute)
                    .putExtra(AlarmClock.EXTRA_SKIP_UI, false)
                    .apply {
                        request.label?.let { putExtra(AlarmClock.EXTRA_MESSAGE, it) }
                        if (request.days.isNotEmpty()) {
                            putIntegerArrayListExtra(AlarmClock.EXTRA_DAYS, ArrayList(request.days.map(::calendarDay)))
                        }
                    }
            is IntentRequest.SetCountdown ->
                Intent(AlarmClock.ACTION_SET_TIMER)
                    .putExtra(AlarmClock.EXTRA_LENGTH, request.seconds)
                    .putExtra(AlarmClock.EXTRA_SKIP_UI, false)
                    .apply { request.label?.let { putExtra(AlarmClock.EXTRA_MESSAGE, it) } }
            is IntentRequest.InsertCalendarEvent ->
                Intent(Intent.ACTION_INSERT, CalendarContract.Events.CONTENT_URI)
                    .putExtra(CalendarContract.Events.TITLE, request.title)
                    .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, request.startMillis)
                    .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, request.endMillis)
                    .putExtra(CalendarContract.EXTRA_EVENT_ALL_DAY, request.allDay)
                    .apply {
                        request.location?.let { putExtra(CalendarContract.Events.EVENT_LOCATION, it) }
                        request.description?.let { putExtra(CalendarContract.Events.DESCRIPTION, it) }
                    }
            is IntentRequest.ComposeEmail ->
                Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:"))
                    .putExtra(Intent.EXTRA_EMAIL, request.to.toTypedArray())
                    .putExtra(Intent.EXTRA_SUBJECT, request.subject)
                    .putExtra(Intent.EXTRA_TEXT, request.body)
            is IntentRequest.ShareText ->
                Intent.createChooser(
                    Intent(Intent.ACTION_SEND)
                        .setType("text/plain")
                        .putExtra(Intent.EXTRA_TEXT, request.text)
                        .apply { request.subject?.let { putExtra(Intent.EXTRA_SUBJECT, it) } },
                    null,
                )
            // ACTION_DIAL only fills the dialer; it never places a call (that needs CALL_PHONE).
            is IntentRequest.DialNumber -> Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", request.number, null))
            is IntentRequest.OpenMaps -> Intent(Intent.ACTION_VIEW, geoUri(request))
            is IntentRequest.OpenSettings -> settingsIntent(request.page)
            is IntentRequest.OpenApp -> error("open_app resolves its intent through findApp")
        }

    private fun geoUri(request: IntentRequest.OpenMaps): Uri {
        val query = request.query
        if (query != null) return Uri.parse("geo:0,0?q=" + Uri.encode(query))
        // A null coordinate pair is refused by IntentTools before a request exists.
        val lat = requireNotNull(request.latitude)
        val lng = requireNotNull(request.longitude)
        val point = String.format(Locale.ROOT, "%.6f,%.6f", lat, lng)
        val label = request.label?.let { "(" + Uri.encode(it) + ")" }.orEmpty()
        return Uri.parse("geo:$point?q=$point$label")
    }

    private fun settingsIntent(page: SettingsPage): Intent =
        when (page) {
            SettingsPage.Wifi -> Intent(Settings.ACTION_WIFI_SETTINGS)
            SettingsPage.Bluetooth -> Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
            SettingsPage.Display -> Intent(Settings.ACTION_DISPLAY_SETTINGS)
            SettingsPage.Sound -> Intent(Settings.ACTION_SOUND_SETTINGS)
            SettingsPage.Battery -> Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS)
            SettingsPage.Notifications ->
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, app.packageName)
            SettingsPage.AppInfo ->
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", app.packageName, null))
            SettingsPage.Location -> Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
            SettingsPage.Date -> Intent(Settings.ACTION_DATE_SETTINGS)
            SettingsPage.Accessibility -> Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            SettingsPage.Security -> Intent(Settings.ACTION_SECURITY_SETTINGS)
        }

    private sealed interface AppMatch {
        class One(val packageName: String, val intent: Intent) : AppMatch

        class Many(val packages: List<String>) : AppMatch

        class None(val close: List<String>) : AppMatch
    }

    /**
     * Finds the launcher app named [name]: an exact package name, else a label equal to [name]
     * (ignoring case), else none with up to [MAX_CANDIDATES] labels containing it as suggestions.
     * The app itself is never a match.
     */
    private fun findApp(name: String): AppMatch {
        val pm = app.packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps =
            pm.queryIntentActivities(launcher, 0)
                .map { it.activityInfo.packageName to it.loadLabel(pm).toString() }
                .filter { (pkg, _) -> pkg != app.packageName }
                .distinctBy { it.first }
        val wanted = name.trim()
        val matches =
            apps.filter { it.first == wanted }.ifEmpty { apps.filter { it.second.equals(wanted, ignoreCase = true) } }
        return when {
            matches.size == 1 -> {
                val pkg = matches.single().first
                val intent = pm.getLaunchIntentForPackage(pkg) ?: return AppMatch.None(emptyList())
                AppMatch.One(pkg, intent)
            }
            matches.size > 1 -> AppMatch.Many(matches.map { it.first }.take(MAX_CANDIDATES))
            else ->
                AppMatch.None(
                    apps.filter { it.second.contains(wanted, ignoreCase = true) }.map { it.first }.take(MAX_CANDIDATES)
                )
        }
    }

    private companion object {
        const val MAX_CANDIDATES = 5

        /** `java.util.Calendar` numbers days from Sunday = 1; `DayOfWeek` from Monday = 1. */
        fun calendarDay(day: DayOfWeek): Int = day.value % 7 + 1
    }
}
