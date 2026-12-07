package crow.agent

import crow.schema.Schema
import crow.schema.Schemas
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeParseException
import java.util.Locale

/**
 * A system settings screen `open_settings` may open (`RAVEN-R8.md` §5). A closed set, so a model
 * (or text it read) can never name an arbitrary intent action or URI.
 */
public enum class SettingsPage {
    /** Wi-Fi networks. */
    Wifi,

    /** Bluetooth devices. */
    Bluetooth,

    /** Display and brightness. */
    Display,

    /** Sound and volume. */
    Sound,

    /** Battery usage and saver. */
    Battery,

    /** This app's notification settings. */
    Notifications,

    /** This app's App info page (permissions, storage, force stop). */
    AppInfo,

    /** Location services. */
    Location,

    /** Date and time. */
    Date,

    /** Accessibility services. */
    Accessibility,

    /** Security and screen lock. */
    Security,
}

/**
 * One validated hand-off to another app (`RAVEN-R8.md` §5). [IntentTools] builds these from model
 * arguments after validation; an [IntentBackend] turns each into exactly one Android intent.
 */
public sealed interface IntentRequest {
    /**
     * Asks the clock app to add an alarm. Most clock apps (Google Clock among them) add it at once
     * and show it, so the person sees it and can change or delete it there.
     */
    public data class SetAlarm(
        val hour: Int,
        val minute: Int,
        val label: String?,
        /** Repeat days; empty for a one-time alarm. */
        val days: List<DayOfWeek>,
    ) : IntentRequest

    /** Asks the clock app to start a countdown of [seconds]; most start it at once and show it. */
    public data class SetCountdown(val seconds: Int, val label: String?) : IntentRequest

    /**
     * Opens the calendar app's new-event editor prefilled; the person picks the account and saves.
     * For [allDay] events, [startMillis] and [endMillis] are UTC midnights (end exclusive), as
     * Android's calendar provider expects.
     */
    public data class InsertCalendarEvent(
        val title: String,
        val startMillis: Long,
        val endMillis: Long,
        val allDay: Boolean,
        val location: String?,
        val description: String?,
    ) : IntentRequest

    /** Opens an email draft; the person sends it from their mail app. */
    public data class ComposeEmail(val to: List<String>, val subject: String, val body: String) :
        IntentRequest

    /** Opens Android's share sheet with [text]; the person picks the app and the recipient. */
    public data class ShareText(val text: String, val subject: String?) : IntentRequest

    /** Opens the dialer with [number] filled in; the person presses Call. Never calls. */
    public data class DialNumber(val number: String) : IntentRequest

    /** Opens a maps app at a search [query] or at [latitude]/[longitude]. */
    public data class OpenMaps(
        val query: String?,
        val latitude: Double?,
        val longitude: Double?,
        val label: String?,
    ) : IntentRequest

    /** Opens the launchable app whose name or package is [name]. */
    public data class OpenApp(val name: String) : IntentRequest

    /** Opens one [SettingsPage]. */
    public data class OpenSettings(val page: SettingsPage) : IntentRequest
}

/**
 * What happened to an [IntentRequest]. The cases carry no text from other apps, so tool results
 * built from them stay trusted.
 */
public sealed interface IntentLaunch {
    /** The other app opened. [packageName] is set for [IntentRequest.OpenApp]. */
    public data class Opened(val packageName: String? = null) : IntentLaunch

    /** No installed app handles this kind of request. */
    public data object NoApp : IntentLaunch

    /** The app was in the background, where Android refuses to open another app's screen. */
    public data object NotForeground : IntentLaunch

    /** No launchable app matched; [candidates] are package names that partly matched. */
    public data class AppNotFound(val candidates: List<String> = emptyList()) : IntentLaunch

    /** Several launchable apps matched; [candidates] are their package names. */
    public data class AppAmbiguous(val candidates: List<String>) : IntentLaunch

    /** Android refused the launch (a `SecurityException`). */
    public data object Refused : IntentLaunch
}

/**
 * Opens other apps for [IntentTools] (`RAVEN-R8.md` §5); on Android, `AndroidIntentExecutor` in
 * `crow-agent-android`. Fakes implement it in tests.
 */
public interface IntentBackend {
    /**
     * `true` while the app is on screen. Android blocks opening another app's screen from the
     * background, so tools ask the person (and run once they're in the app) when this is `false`.
     */
    public val isForeground: Boolean

    /** Opens [request] in another app. Never throws for a missing app; returns [IntentLaunch]. */
    public suspend fun launch(request: IntentRequest): IntentLaunch
}

/**
 * The intent tools (`RAVEN-R8.md` §5): hand-offs to the clock, calendar, mail, share sheet, dialer,
 * maps, another app, or a settings page. Each opens a screen in another app where the person
 * finishes (saves, sends, calls); none acts silently.
 *
 * Every tool needs [Capability.Intents], is [ToolRisk.SideEffect] (a tainted run asks first),
 * [ToolReplayPolicy.AtMostOnce] (never reopens an app after a crash) and refuses vault
 * placeholders. `compose_email`, `share_text` and `dial_number` always ask
 * ([AlwaysAskCategory.ActingAsPerson], without biometrics: the other app's own Send or Call button
 * still stands between the draft and the person's contacts). While the app is in the background
 * every call asks ([AlwaysAskCategory.OpensApp]), so it runs after the person opens the app.
 *
 * @param backend Opens the requests.
 * @param zone The person's time zone, read per call, for calendar times without an offset.
 */
public class IntentTools(
    private val backend: IntentBackend,
    private val zone: () -> ZoneId = { ZoneId.systemDefault() },
) {
    /** The intent tools, in the order models see them. */
    public fun all(): List<AgentTool<*>> =
        listOf(
            SetAlarmTool(),
            SetCountdownTool(),
            InsertCalendarEventTool(),
            ComposeEmailTool(),
            ShareTextTool(),
            DialNumberTool(),
            OpenMapsTool(),
            OpenAppTool(),
            OpenSettingsTool(),
        )

    private abstract inner class IntentTool<A> : AgentTool<A> {
        override val risk: ToolRisk = ToolRisk.SideEffect
        override val replayPolicy: ToolReplayPolicy = ToolReplayPolicy.AtMostOnce
        override val requiredCapabilities: Set<Capability> = setOf(Capability.Intents)

        override fun callSafety(args: A): ToolCallSafety {
            val base = super.callSafety(args)
            if (base.alwaysAskCategory != null || backend.isForeground) return base
            return ToolCallSafety(alwaysAskCategory = AlwaysAskCategory.OpensApp)
        }

        /** Validates [args] into the request this call opens. */
        abstract fun request(args: A): IntentRequest

        /** The result text once the other app opened. */
        abstract fun opened(request: IntentRequest, launch: IntentLaunch.Opened): String

        /** What this tool opens, for errors ("the clock app"). */
        abstract val target: String

        override suspend fun execute(args: A, context: ToolCallContext): ToolExecutionResult {
            val request = request(args)
            return when (val launch = backend.launch(request)) {
                is IntentLaunch.Opened -> trusted(opened(request, launch))
                IntentLaunch.NoApp -> trusted("No app on this phone can open $target.", isError = true)
                IntentLaunch.NotForeground ->
                    trusted(
                        "Couldn't open $target: the app must be open on screen. Ask the person to open " +
                            "it and try again.",
                        isError = true,
                    )
                IntentLaunch.Refused -> trusted("Android didn't allow opening $target.", isError = true)
                is IntentLaunch.AppNotFound -> trusted(appNotFound(launch.candidates), isError = true)
                is IntentLaunch.AppAmbiguous ->
                    trusted(
                        "Several apps match. Call open_app again with one package name: " +
                            safePackages(launch.candidates).joinToString() + ".",
                        isError = true,
                    )
            }
        }

        private fun appNotFound(candidates: List<String>): String {
            val safe = safePackages(candidates)
            return if (safe.isEmpty()) "No launchable app has that name."
            else "No launchable app has that exact name. Close matches: ${safe.joinToString()}."
        }
    }

    // --- set_alarm ----------------------------------------------------------------------------

    private data class AlarmArgs(val hour: Int, val minute: Int, val label: String?, val days: List<DayOfWeek>)

    private inner class SetAlarmTool : IntentTool<AlarmArgs>() {
        override val name: String = "set_alarm"
        override val description: String =
            "Asks the phone's clock app to add an alarm (24-hour time, optional label and repeat " +
                "days). Most clock apps add it right away and show it. For reminders that should " +
                "wake you (the agent), use set_timer instead."
        override val target: String = "the clock app"
        override val parameters: Schema<AlarmArgs> = Schemas.objectOf {
            field("hour", AlarmArgs::hour, Schemas.int().min(0).max(23))
            field("minute", AlarmArgs::minute, Schemas.int().min(0).max(59))
            field("label", AlarmArgs::label, Schemas.string().trim().max(MAX_LABEL).nullable(), required = false)
            field(
                "days",
                AlarmArgs::days,
                Schemas.list(Schemas.enumOf(DayOfWeek.entries)).max(7).default(emptyList()),
                required = false,
            )
            construct { m ->
                @Suppress("UNCHECKED_CAST") // The "days" field's schema decodes a List<DayOfWeek>.
                AlarmArgs(
                    hour = m["hour"] as Int,
                    minute = m["minute"] as Int,
                    label = (m["label"] as String?)?.ifBlank { null },
                    days = (m["days"] as List<DayOfWeek>).distinct(),
                )
            }
        }

        override fun request(args: AlarmArgs): IntentRequest =
            IntentRequest.SetAlarm(args.hour, args.minute, args.label, args.days)

        override fun opened(request: IntentRequest, launch: IntentLaunch.Opened): String {
            val r = request as IntentRequest.SetAlarm
            val days = if (r.days.isEmpty()) "" else " repeating ${r.days.joinToString { it.name.lowercase() }}"
            return "Asked the clock app to add an alarm for %02d:%02d$days. It shows the alarm, so the person can change or delete it."
                .format(Locale.ROOT, r.hour, r.minute)
        }
    }

    // --- set_countdown ------------------------------------------------------------------------

    private data class CountdownArgs(val seconds: Int, val label: String?)

    private inner class SetCountdownTool : IntentTool<CountdownArgs>() {
        override val name: String = "set_countdown"
        override val description: String =
            "Asks the phone's clock app to start a countdown of 'seconds' (1 to 86400); most clock " +
                "apps start it right away. This is the clock app's kitchen timer, not set_timer " +
                "(which wakes you later)."
        override val target: String = "the clock app"
        override val parameters: Schema<CountdownArgs> = Schemas.objectOf {
            field("seconds", CountdownArgs::seconds, Schemas.int().min(1).max(MAX_COUNTDOWN_SECONDS))
            field("label", CountdownArgs::label, Schemas.string().trim().max(MAX_LABEL).nullable(), required = false)
            construct { m ->
                CountdownArgs(m["seconds"] as Int, (m["label"] as String?)?.ifBlank { null })
            }
        }

        override fun request(args: CountdownArgs): IntentRequest = IntentRequest.SetCountdown(args.seconds, args.label)

        override fun opened(request: IntentRequest, launch: IntentLaunch.Opened): String =
            "Asked the clock app to start a ${formatSeconds((request as IntentRequest.SetCountdown).seconds)} countdown."
    }

    // --- insert_calendar_event ----------------------------------------------------------------

    private data class EventArgs(
        val title: String,
        val start: String,
        val end: String?,
        val allDay: Boolean,
        val location: String?,
        val description: String?,
    )

    private inner class InsertCalendarEventTool : IntentTool<EventArgs>() {
        override val name: String = "insert_calendar_event"
        override val description: String =
            "Opens the calendar app's new-event editor filled in; the person picks the calendar and " +
                "saves. 'start' and 'end' are ISO-8601: a date-time with an offset or Z, a local " +
                "date-time (the person's time zone), or a date for all_day events. 'end' defaults " +
                "to one hour after start (the same day for all-day events)."
        override val target: String = "a calendar app"
        override val parameters: Schema<EventArgs> = Schemas.objectOf {
            field("title", EventArgs::title, Schemas.string().trim().nonBlank().max(MAX_TITLE))
            field("start", EventArgs::start, Schemas.string().trim().nonBlank().max(MAX_DATE))
            field("end", EventArgs::end, Schemas.string().trim().max(MAX_DATE).nullable(), required = false)
            field("all_day", EventArgs::allDay, Schemas.boolean().default(false), required = false)
            field("location", EventArgs::location, Schemas.string().trim().max(MAX_LOCATION).nullable(), required = false)
            field(
                "description",
                EventArgs::description,
                Schemas.string().trim().max(MAX_DESCRIPTION).nullable(),
                required = false,
            )
            construct { m ->
                EventArgs(
                    title = m["title"] as String,
                    start = m["start"] as String,
                    end = (m["end"] as String?)?.ifBlank { null },
                    allDay = m["all_day"] as Boolean,
                    location = (m["location"] as String?)?.ifBlank { null },
                    description = (m["description"] as String?)?.ifBlank { null },
                )
            }
        }

        override fun request(args: EventArgs): IntentRequest {
            val (start, end) =
                if (args.allDay) {
                    val first = parseDate(args.start, "start")
                    val last = args.end?.let { parseDate(it, "end") } ?: first
                    requireArgument(!last.isBefore(first)) { "'end' must not be before 'start'." }
                    utcMidnight(first) to utcMidnight(last.plusDays(1))
                } else {
                    val s = parseDateTime(args.start, "start")
                    val e = args.end?.let { parseDateTime(it, "end") } ?: (s + HOUR_MILLIS)
                    requireArgument(e > s) { "'end' must be after 'start'." }
                    s to e
                }
            return IntentRequest.InsertCalendarEvent(args.title, start, end, args.allDay, args.location, args.description)
        }

        override fun opened(request: IntentRequest, launch: IntentLaunch.Opened): String =
            "Opened a calendar event draft \"${(request as IntentRequest.InsertCalendarEvent).title}\". " +
                "The person saves it there."
    }

    // --- compose_email ------------------------------------------------------------------------

    private data class EmailArgs(val to: List<String>, val subject: String, val body: String)

    private inner class ComposeEmailTool : IntentTool<EmailArgs>() {
        override val name: String = "compose_email"
        override val description: String =
            "Opens an email draft in the person's mail app (up to 10 recipients); the person " +
                "reviews and sends it there. Always asks the person first."
        override val target: String = "an email app"
        override val alwaysAskCategory: AlwaysAskCategory = AlwaysAskCategory.ActingAsPerson
        override val requiresBiometrics: Boolean = false
        override val parameters: Schema<EmailArgs> = Schemas.objectOf {
            field("to", EmailArgs::to, Schemas.list(Schemas.string().trim().max(MAX_EMAIL).email()).max(MAX_RECIPIENTS))
            field("subject", EmailArgs::subject, Schemas.string().trim().max(MAX_SUBJECT).default(""), required = false)
            field("body", EmailArgs::body, Schemas.string().max(MAX_TEXT).default(""), required = false)
            construct { m ->
                @Suppress("UNCHECKED_CAST") // The "to" field's schema decodes a List<String>.
                EmailArgs(m["to"] as List<String>, m["subject"] as String, m["body"] as String)
            }
        }

        override fun request(args: EmailArgs): IntentRequest {
            requireArgument('\n' !in args.subject && '\r' !in args.subject) { "'subject' must be one line." }
            return IntentRequest.ComposeEmail(args.to.distinct(), args.subject, args.body)
        }

        override fun opened(request: IntentRequest, launch: IntentLaunch.Opened): String {
            val count = (request as IntentRequest.ComposeEmail).to.size
            return "Opened an email draft to $count recipient${if (count == 1) "" else "s"}. The person sends it from their mail app."
        }
    }

    // --- share_text ---------------------------------------------------------------------------

    private data class ShareArgs(val text: String, val subject: String?)

    private inner class ShareTextTool : IntentTool<ShareArgs>() {
        override val name: String = "share_text"
        override val description: String =
            "Opens Android's share sheet with text; the person picks the app and the recipient. " +
                "Always asks the person first."
        override val target: String = "the share sheet"
        override val alwaysAskCategory: AlwaysAskCategory = AlwaysAskCategory.ActingAsPerson
        override val requiresBiometrics: Boolean = false
        override val parameters: Schema<ShareArgs> = Schemas.objectOf {
            field("text", ShareArgs::text, Schemas.string().nonBlank().max(MAX_TEXT))
            field("subject", ShareArgs::subject, Schemas.string().trim().max(MAX_SUBJECT).nullable(), required = false)
            construct { m -> ShareArgs(m["text"] as String, (m["subject"] as String?)?.ifBlank { null }) }
        }

        override fun request(args: ShareArgs): IntentRequest = IntentRequest.ShareText(args.text, args.subject)

        override fun opened(request: IntentRequest, launch: IntentLaunch.Opened): String =
            "Opened the share sheet. The person picks where it goes."
    }

    // --- dial_number --------------------------------------------------------------------------

    private data class DialArgs(val number: String)

    private inner class DialNumberTool : IntentTool<DialArgs>() {
        override val name: String = "dial_number"
        override val description: String =
            "Opens the phone's dialer with a number filled in; the person presses Call. Digits, " +
                "spaces, +, -, ( ) and . only. Always asks the person first."
        override val target: String = "the dialer"
        override val alwaysAskCategory: AlwaysAskCategory = AlwaysAskCategory.ActingAsPerson
        override val requiresBiometrics: Boolean = false
        override val parameters: Schema<DialArgs> = Schemas.objectOf {
            field(
                "number",
                DialArgs::number,
                // No '*' or '#': they turn a number into an MMI/USSD code (call forwarding, SIM
                // and device codes) that some dialers act on as soon as it's typed.
                Schemas.string().trim().matches(DIAL_REGEX, "Only digits, spaces, +, -, ( ) and . (3 to 25 characters)"),
            )
            construct { m -> DialArgs(m["number"] as String) }
        }

        override fun request(args: DialArgs): IntentRequest {
            requireArgument(args.number.count { it.isDigit() } >= 3) { "'number' needs at least 3 digits." }
            return IntentRequest.DialNumber(args.number)
        }

        override fun opened(request: IntentRequest, launch: IntentLaunch.Opened): String =
            "Opened the dialer with ${(request as IntentRequest.DialNumber).number}. The person presses Call."
    }

    // --- open_maps ----------------------------------------------------------------------------

    private data class MapsArgs(val query: String?, val latitude: Double?, val longitude: Double?, val label: String?)

    private inner class OpenMapsTool : IntentTool<MapsArgs>() {
        override val name: String = "open_maps"
        override val description: String =
            "Opens a maps app at a place search ('query') or at 'latitude' and 'longitude' (with an " +
                "optional 'label'). Give the query or both coordinates."
        override val target: String = "a maps app"
        override val parameters: Schema<MapsArgs> = Schemas.objectOf {
            field("query", MapsArgs::query, Schemas.string().trim().max(MAX_QUERY).nullable(), required = false)
            field("latitude", MapsArgs::latitude, Schemas.double().min(-90.0).max(90.0).nullable(), required = false)
            field("longitude", MapsArgs::longitude, Schemas.double().min(-180.0).max(180.0).nullable(), required = false)
            field("label", MapsArgs::label, Schemas.string().trim().max(MAX_LABEL).nullable(), required = false)
            construct { m ->
                MapsArgs(
                    query = (m["query"] as String?)?.ifBlank { null },
                    latitude = m["latitude"] as Double?,
                    longitude = m["longitude"] as Double?,
                    label = (m["label"] as String?)?.ifBlank { null },
                )
            }
        }

        override fun request(args: MapsArgs): IntentRequest {
            val hasCoords = args.latitude != null && args.longitude != null
            requireArgument((args.latitude == null) == (args.longitude == null)) {
                "Give both 'latitude' and 'longitude', or neither."
            }
            requireArgument(args.query != null || hasCoords) { "Give a 'query' or 'latitude' and 'longitude'." }
            requireArgument(!(args.query != null && hasCoords)) { "Give a 'query' or coordinates, not both." }
            return IntentRequest.OpenMaps(args.query, args.latitude, args.longitude, args.label)
        }

        override fun opened(request: IntentRequest, launch: IntentLaunch.Opened): String {
            val r = request as IntentRequest.OpenMaps
            val where = r.query?.let { "\"$it\"" } ?: "%.5f, %.5f".format(Locale.ROOT, r.latitude, r.longitude)
            return "Opened maps at $where."
        }
    }

    // --- open_app -----------------------------------------------------------------------------

    private data class AppArgs(val name: String)

    private inner class OpenAppTool : IntentTool<AppArgs>() {
        override val name: String = "open_app"
        override val description: String =
            "Opens another installed app by its name (as on the home screen) or package name."
        override val target: String = "that app"
        override val parameters: Schema<AppArgs> = Schemas.objectOf {
            field("name", AppArgs::name, Schemas.string().trim().nonBlank().max(MAX_LABEL))
            construct { m -> AppArgs(m["name"] as String) }
        }

        override fun request(args: AppArgs): IntentRequest = IntentRequest.OpenApp(args.name)

        override fun opened(request: IntentRequest, launch: IntentLaunch.Opened): String {
            val pkg = launch.packageName?.let { safePackages(it).firstOrNull() }
            return if (pkg != null) "Opened $pkg." else "Opened the app."
        }
    }

    // --- open_settings ------------------------------------------------------------------------

    private data class SettingsArgs(val page: SettingsPage)

    private inner class OpenSettingsTool : IntentTool<SettingsArgs>() {
        override val name: String = "open_settings"
        override val description: String = "Opens one system settings page so the person can change something there."
        override val target: String = "that settings page"
        override val parameters: Schema<SettingsArgs> = Schemas.objectOf {
            field("page", SettingsArgs::page, Schemas.enumOf(SettingsPage.entries))
            construct { m -> SettingsArgs(m["page"] as SettingsPage) }
        }

        override fun request(args: SettingsArgs): IntentRequest = IntentRequest.OpenSettings(args.page)

        override fun opened(request: IntentRequest, launch: IntentLaunch.Opened): String =
            "Opened ${(request as IntentRequest.OpenSettings).page} settings."
    }

    // --- helpers ------------------------------------------------------------------------------

    private fun parseDateTime(raw: String, field: String): Long {
        try {
            return OffsetDateTime.parse(raw).toInstant().toEpochMilli()
        } catch (_: DateTimeParseException) {}
        try {
            return Instant.parse(raw).toEpochMilli()
        } catch (_: DateTimeParseException) {}
        try {
            return LocalDateTime.parse(raw).atZone(zone()).toInstant().toEpochMilli()
        } catch (_: DateTimeParseException) {}
        throw ToolArgumentException(
            "'$field' must be an ISO-8601 date-time such as 2026-12-09T14:30 or 2026-12-09T14:30:00+01:00."
        )
    }

    private fun parseDate(raw: String, field: String): LocalDate {
        try {
            return LocalDate.parse(raw)
        } catch (_: DateTimeParseException) {}
        try {
            return LocalDateTime.parse(raw).toLocalDate()
        } catch (_: DateTimeParseException) {}
        try {
            return OffsetDateTime.parse(raw).atZoneSameInstant(zone()).toLocalDate()
        } catch (_: DateTimeParseException) {}
        throw ToolArgumentException("'$field' must be an ISO-8601 date such as 2026-12-09 for all-day events.")
    }

    private fun utcMidnight(date: LocalDate): Long = date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()

    private fun formatSeconds(total: Int): String {
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return buildList {
            if (h > 0) add("${h}h")
            if (m > 0) add("${m}m")
            if (s > 0 || (h == 0 && m == 0)) add("${s}s")
        }.joinToString(" ")
    }

    private fun trusted(output: String, isError: Boolean = false): ToolExecutionResult =
        ToolExecutionResult(output = output, isError = isError, provenance = Provenance.Trusted)

    private companion object {
        const val MAX_LABEL = 100
        const val MAX_TITLE = 150
        const val MAX_DATE = 40
        const val MAX_LOCATION = 200
        const val MAX_DESCRIPTION = 2000
        const val MAX_SUBJECT = 200
        const val MAX_TEXT = 8000
        const val MAX_EMAIL = 254
        const val MAX_RECIPIENTS = 10
        const val MAX_QUERY = 200
        const val MAX_COUNTDOWN_SECONDS = 86_400
        const val HOUR_MILLIS = 3_600_000L
        const val MAX_CANDIDATES = 5
        val DIAL_REGEX = Regex("^[0-9+\\-(). ]{3,25}$")
        val PACKAGE_REGEX = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$")

        /**
         * Package names are the only app identifiers results echo: an app's label is written by its
         * developer and could carry instructions; a package name's charset can't.
         */
        fun safePackages(names: List<String>): List<String> =
            names.filter { it.length <= MAX_LABEL && PACKAGE_REGEX.matches(it) }.take(MAX_CANDIDATES)

        fun safePackages(name: String): List<String> = safePackages(listOf(name))
    }
}
