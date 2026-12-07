package crow.agent

import crow.schema.JsonValue
import crow.schema.Schema
import crow.schema.Schemas
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeParseException
import java.util.Locale
import kotlin.math.pow
import kotlin.math.round

/**
 * Requested location precision for `get_location` (`RAVEN-R8.md` §6.1).
 *
 * Defaults to [Approximate] so models do not ask for pinpoint GPS coordinates when city or
 * neighborhood granularity is enough.
 */
public enum class LocationPrecision {
    /** Neighborhood/city accuracy; coordinates are rounded to 3 decimal places (~110 m). */
    Approximate,

    /** Fine GPS/fused accuracy when granted; falls back to approximate when only coarse is granted. */
    Precise,
}

/**
 * Snapshot of the device's location returned by [LocationBackend] (`RAVEN-R8.md` §6.1).
 *
 * @property latitude Latitude in WGS-84 degrees.
 * @property longitude Longitude in WGS-84 degrees.
 * @property accuracyMeters Estimated horizontal accuracy radius in meters (`0f` if unknown).
 * @property ageSeconds Age of this fix in seconds at the time it was read.
 * @property provider Optional Android provider identifier (`"gps"`, `"network"`, `"fused"`, etc.).
 */
public data class DeviceLocation(
    val latitude: Double,
    val longitude: Double,
    val accuracyMeters: Float,
    val ageSeconds: Long,
    val provider: String? = null,
)

/**
 * Outcome of reading the device's location via [LocationBackend]. Carries no raw OS exception
 * strings so tool errors built from it stay [Provenance.Trusted].
 */
public sealed interface LocationOutcome {
    /** A current or last-known location fix was obtained. */
    public data class Available(val location: DeviceLocation) : LocationOutcome

    /** Neither coarse nor fine location runtime permission is granted. */
    public data object PermissionDenied : LocationOutcome

    /** The app is in the background; foreground-only location is refused. */
    public data object BackgroundNotAllowed : LocationOutcome

    /** Device location services are turned off or no location provider is enabled. */
    public data object ProvidersDisabled : LocationOutcome

    /** No fix arrived before the timeout and no last-known location was available. */
    public data object Unavailable : LocationOutcome
}

/**
 * Reads the device's current location for [DeviceDataTools] (`RAVEN-R8.md` §6.1); on Android,
 * `AndroidLocationBackend` in `crow-agent-android`. Fakes implement it in tests.
 */
public interface LocationBackend {
    /** Reads a location fix at [precision]. Never throws for missing permissions; returns [LocationOutcome]. */
    public suspend fun currentLocation(precision: LocationPrecision): LocationOutcome
}

/**
 * One contact entry returned by [ContactsBackend] (`RAVEN-R8.md` §6.1).
 *
 * Contact fields may come from synced third-party directories and are always returned as
 * [Provenance.Untrusted] with [TaintSources.CONTACTS].
 */
public data class ContactSummary(
    val displayName: String,
    val phones: List<String> = emptyList(),
    val emails: List<String> = emptyList(),
    val organization: String? = null,
)

/**
 * Outcome of searching contacts via [ContactsBackend]. Never throws for missing permissions so the
 * model receives a clear tool result it can explain to the person.
 */
public sealed interface ContactsOutcome {
    /** Search completed with zero or more matching contacts. */
    public data class Found(val contacts: List<ContactSummary>) : ContactsOutcome

    /** `READ_CONTACTS` runtime permission is not granted. */
    public data object PermissionDenied : ContactsOutcome

    /** Contact provider could not be queried. */
    public data object Unavailable : ContactsOutcome
}

/**
 * Searches contacts for [DeviceDataTools] (`RAVEN-R8.md` §6.1); on Android,
 * `AndroidContactsBackend` in `crow-agent-android`. Fakes implement it in tests.
 */
public interface ContactsBackend {
    /** Searches contacts matching [query], returning at most [limit] entries. */
    public suspend fun search(query: String, limit: Int): ContactsOutcome
}

/**
 * One expanded calendar event instance returned by [CalendarBackend] (`RAVEN-R8.md` §6.1).
 *
 * Event titles, locations, and descriptions may come from third-party invites and are always
 * returned as [Provenance.Untrusted] with [TaintSources.CALENDAR].
 */
public data class CalendarEventSummary(
    val id: String,
    val title: String,
    val startIso: String,
    val endIso: String,
    val allDay: Boolean,
    val location: String? = null,
    val calendarName: String? = null,
    val descriptionSnippet: String? = null,
)

/**
 * Outcome of listing calendar events via [CalendarBackend]. Never throws for missing permissions so
 * the model receives a clear tool result it can explain to the person.
 */
public sealed interface CalendarOutcome {
    /** Query completed with zero or more event instances in the requested window. */
    public data class Found(val events: List<CalendarEventSummary>) : CalendarOutcome

    /** `READ_CALENDAR` runtime permission is not granted. */
    public data object PermissionDenied : CalendarOutcome

    /** Calendar provider could not be queried. */
    public data object Unavailable : CalendarOutcome
}

/**
 * Reads expanded calendar instances for [DeviceDataTools] (`RAVEN-R8.md` §6.1); on Android,
 * `AndroidCalendarBackend` in `crow-agent-android`. Fakes implement it in tests.
 */
public interface CalendarBackend {
    /** Lists expanded calendar event instances overlapping `[fromMillis, toMillis]`, up to [limit]. */
    public suspend fun listEvents(fromMillis: Long, toMillis: Long, limit: Int): CalendarOutcome
}

/**
 * Runtime-permission device-data read tools (`RAVEN-R8.md` §6 and review decision 10A):
 * `get_location`, `search_contacts`, and `list_calendar_events`.
 *
 * Safety classification (per review decision 10A):
 * - All three are [ToolRisk.ReadOnly] (with default [ToolReplayPolicy.AtLeastOnce] and
 *   [VaultConsumerMode.Forbidden]) and remain scope-gated via [Capability.Location],
 *   [Capability.Contacts], and [Capability.Calendar]. They send nothing off the phone themselves;
 *   any subsequent off-device sink asks when tainted.
 * - `get_location` returns [Provenance.Trusted] coordinates (rounded to 3 decimal places when
 *   `precision` is `"approximate"`).
 * - `search_contacts` and `list_calendar_events` return [Provenance.Untrusted] with
 *   [TaintSources.CONTACTS] / [TaintSources.CALENDAR], so [AgentToolRegistry] automatically runs
 *   [SensitiveContentFilter] over their outputs and taints the run against hostile contact fields
 *   or third-party calendar invite descriptions.
 * - Missing OS permissions come back as clear [Provenance.Trusted] tool errors, never exceptions.
 *
 * @param location Reads the device's current location.
 * @param contacts Searches device contacts.
 * @param calendar Lists expanded calendar event instances.
 * @param zone The person's time zone, read per call, for calendar bounds without an offset.
 */
public class DeviceDataTools(
    private val location: LocationBackend,
    private val contacts: ContactsBackend,
    private val calendar: CalendarBackend,
    private val zone: () -> ZoneId = { ZoneId.systemDefault() },
) {
    /** The device-data tools, in the order models see them. */
    public fun all(): List<AgentTool<*>> =
        listOf(
            GetLocationTool(),
            SearchContactsTool(),
            ListCalendarEventsTool(),
        )

    // --- get_location -------------------------------------------------------------------------

    private data class LocationArgs(val precision: LocationPrecision)

    private inner class GetLocationTool : AgentTool<LocationArgs> {
        override val name: String = "get_location"
        override val description: String =
            "Reads the phone's current location while the app is open on screen. Use " +
                "'approximate' (default, rounded to ~110 m) unless exact coordinates are needed, " +
                "in which case pass 'precise'."
        override val risk: ToolRisk = ToolRisk.ReadOnly
        override val requiredCapabilities: Set<Capability> = setOf(Capability.Location)
        override val parameters: Schema<LocationArgs> = Schemas.objectOf {
            field(
                "precision",
                { if (it.precision == LocationPrecision.Precise) "precise" else "approximate" },
                Schemas.string().trim().oneOf("approximate", "precise").default("approximate"),
                required = false,
            )
            construct { m ->
                val raw = m["precision"] as String
                LocationArgs(
                    precision =
                        if (raw == "precise") LocationPrecision.Precise
                        else LocationPrecision.Approximate
                )
            }
        }

        override suspend fun execute(args: LocationArgs, context: ToolCallContext): ToolExecutionResult =
            when (val outcome = location.currentLocation(args.precision)) {
                is LocationOutcome.Available -> formatLocation(outcome.location, args.precision)
                LocationOutcome.PermissionDenied ->
                    trusted(
                        "Location permission is not granted on this phone. Ask the person to grant " +
                            "Location access in permissions or App Settings.",
                        isError = true,
                    )
                LocationOutcome.BackgroundNotAllowed ->
                    trusted(
                        "Location is only available while the app is open on screen. Ask the person " +
                            "to open the app and try again.",
                        isError = true,
                    )
                LocationOutcome.ProvidersDisabled ->
                    trusted(
                        "Location services are turned off on this phone. Ask the person to turn on " +
                            "Location in system settings.",
                        isError = true,
                    )
                LocationOutcome.Unavailable ->
                    trusted(
                        "Could not obtain a current or recent location fix right now.",
                        isError = true,
                    )
            }

        private fun formatLocation(loc: DeviceLocation, precision: LocationPrecision): ToolExecutionResult {
            if (!loc.latitude.isFinite() || !loc.longitude.isFinite()) {
                return trusted("Could not obtain a valid location fix right now.", isError = true)
            }
            val decimals = if (precision == LocationPrecision.Approximate) APPROXIMATE_DECIMALS else PRECISE_DECIMALS
            val lat = roundToDecimals(loc.latitude, decimals)
            val lng = roundToDecimals(loc.longitude, decimals)
            val accuracy =
                if (loc.accuracyMeters.isFinite() && loc.accuracyMeters >= 0f) loc.accuracyMeters else 0f
            val age = loc.ageSeconds.coerceAtLeast(0L)
            val provider = loc.provider?.let(::safeProvider)
            val fields = linkedMapOf<String, JsonValue>(
                "latitude" to JsonValue.Number(formatCoordinate(lat, decimals)),
                "longitude" to JsonValue.Number(formatCoordinate(lng, decimals)),
                "accuracyMeters" to JsonValue.Number(String.format(Locale.ROOT, "%.1f", accuracy)),
                "ageSeconds" to JsonValue.Number(age.toString()),
            )
            if (provider != null) {
                fields["provider"] = JsonValue.Str(provider)
            }
            return trusted(JsonValue.Obj(fields).toJsonString())
        }
    }

    // --- search_contacts ----------------------------------------------------------------------

    private data class ContactsArgs(val query: String, val limit: Int)

    private inner class SearchContactsTool : AgentTool<ContactsArgs> {
        override val name: String = "search_contacts"
        override val description: String =
            "Searches the phone's contacts by name, phone number, email, or organization " +
                "(read-only, up to 10 results per query)."
        override val risk: ToolRisk = ToolRisk.ReadOnly
        override val requiredCapabilities: Set<Capability> = setOf(Capability.Contacts)
        override val parameters: Schema<ContactsArgs> = Schemas.objectOf {
            field("query", ContactsArgs::query, Schemas.string().trim().nonBlank().max(MAX_QUERY))
            field(
                "limit",
                ContactsArgs::limit,
                Schemas.int().min(1).max(DEFAULT_CONTACTS_LIMIT).default(DEFAULT_CONTACTS_LIMIT),
                required = false,
            )
            construct { m ->
                ContactsArgs(query = m["query"] as String, limit = m["limit"] as Int)
            }
        }

        override suspend fun execute(args: ContactsArgs, context: ToolCallContext): ToolExecutionResult =
            when (val outcome = contacts.search(args.query, args.limit)) {
                is ContactsOutcome.Found -> {
                    val capped = outcome.contacts.take(minOf(args.limit, MAX_CONTACTS_RESULTS))
                    val items =
                        capped.map { contact ->
                            val fields = linkedMapOf<String, JsonValue>(
                                "displayName" to JsonValue.Str(contact.displayName),
                                "phones" to JsonValue.Arr(contact.phones.map { JsonValue.Str(it) }),
                                "emails" to JsonValue.Arr(contact.emails.map { JsonValue.Str(it) }),
                            )
                            contact.organization?.takeIf { it.isNotBlank() }?.let {
                                fields["organization"] = JsonValue.Str(it)
                            }
                            JsonValue.Obj(fields)
                        }
                    val root =
                        JsonValue.Obj(
                            linkedMapOf(
                                "count" to JsonValue.Number(items.size.toString()),
                                "contacts" to JsonValue.Arr(items),
                            )
                        )
                    ToolExecutionResult(
                        output = root.toJsonString(),
                        provenance = Provenance.Untrusted,
                        source = TaintSources.CONTACTS,
                    )
                }
                ContactsOutcome.PermissionDenied ->
                    trusted(
                        "Contacts permission is not granted on this phone. Ask the person to grant " +
                            "Contacts access in permissions or App Settings.",
                        isError = true,
                    )
                ContactsOutcome.Unavailable ->
                    trusted("Could not read contacts on this phone right now.", isError = true)
            }
    }

    // --- list_calendar_events -----------------------------------------------------------------

    private data class CalendarArgs(val from: String, val to: String, val limit: Int)

    private inner class ListCalendarEventsTool : AgentTool<CalendarArgs> {
        override val name: String = "list_calendar_events"
        override val description: String =
            "Lists calendar events (with recurring events expanded) between 'from' and 'to' " +
                "(ISO-8601 date-time with offset/Z, local date-time in the person's time zone, or " +
                "ISO date like 2026-12-09). Window is capped at 90 days, up to 30 events, with " +
                "description snippets capped at 500 characters."
        override val risk: ToolRisk = ToolRisk.ReadOnly
        override val requiredCapabilities: Set<Capability> = setOf(Capability.Calendar)
        override val parameters: Schema<CalendarArgs> = Schemas.objectOf {
            field("from", CalendarArgs::from, Schemas.string().trim().nonBlank().max(MAX_DATE))
            field("to", CalendarArgs::to, Schemas.string().trim().nonBlank().max(MAX_DATE))
            field(
                "limit",
                CalendarArgs::limit,
                Schemas.int().min(1).max(MAX_CALENDAR_LIMIT).default(MAX_CALENDAR_LIMIT),
                required = false,
            )
            construct { m ->
                CalendarArgs(
                    from = m["from"] as String,
                    to = m["to"] as String,
                    limit = m["limit"] as Int,
                )
            }
        }

        override suspend fun execute(args: CalendarArgs, context: ToolCallContext): ToolExecutionResult {
            val fromMillis = parseBound(args.from, "from", inclusiveEndOfDate = false)
            val toMillis = parseBound(args.to, "to", inclusiveEndOfDate = true)
            requireArgument(toMillis > fromMillis) { "'to' must be after 'from'." }
            requireArgument(toMillis - fromMillis <= MAX_CALENDAR_WINDOW_MILLIS) {
                "Calendar window between 'from' and 'to' cannot exceed $MAX_CALENDAR_WINDOW_DAYS days."
            }
            return when (val outcome = calendar.listEvents(fromMillis, toMillis, args.limit)) {
                is CalendarOutcome.Found -> {
                    val capped = outcome.events.take(minOf(args.limit, MAX_CALENDAR_LIMIT))
                    val items =
                        capped.map { event ->
                            val fields = linkedMapOf<String, JsonValue>(
                                "id" to JsonValue.Str(event.id),
                                "title" to JsonValue.Str(event.title),
                                "startIso" to JsonValue.Str(event.startIso),
                                "endIso" to JsonValue.Str(event.endIso),
                                "allDay" to JsonValue.Bool(event.allDay),
                            )
                            event.location?.takeIf { it.isNotBlank() }?.let {
                                fields["location"] = JsonValue.Str(it)
                            }
                            event.calendarName?.takeIf { it.isNotBlank() }?.let {
                                fields["calendarName"] = JsonValue.Str(it)
                            }
                            event.descriptionSnippet?.trim()?.takeIf { it.isNotEmpty() }?.let {
                                fields["descriptionSnippet"] =
                                    JsonValue.Str(capSnippet(it, MAX_DESCRIPTION_SNIPPET))
                            }
                            JsonValue.Obj(fields)
                        }
                    val root =
                        JsonValue.Obj(
                            linkedMapOf(
                                "count" to JsonValue.Number(items.size.toString()),
                                "events" to JsonValue.Arr(items),
                            )
                        )
                    ToolExecutionResult(
                        output = root.toJsonString(),
                        provenance = Provenance.Untrusted,
                        source = TaintSources.CALENDAR,
                    )
                }
                CalendarOutcome.PermissionDenied ->
                    trusted(
                        "Calendar permission is not granted on this phone. Ask the person to grant " +
                            "Calendar access in permissions or App Settings.",
                        isError = true,
                    )
                CalendarOutcome.Unavailable ->
                    trusted("Could not read calendar events on this phone right now.", isError = true)
            }
        }
    }

    // --- helpers ------------------------------------------------------------------------------

    private fun parseBound(raw: String, field: String, inclusiveEndOfDate: Boolean): Long {
        try {
            return OffsetDateTime.parse(raw).toInstant().toEpochMilli()
        } catch (_: DateTimeParseException) {}
        try {
            return Instant.parse(raw).toEpochMilli()
        } catch (_: DateTimeParseException) {}
        try {
            return LocalDateTime.parse(raw).atZone(zone()).toInstant().toEpochMilli()
        } catch (_: DateTimeParseException) {}
        try {
            val date = LocalDate.parse(raw)
            val bound = if (inclusiveEndOfDate) date.plusDays(1) else date
            return bound.atStartOfDay(zone()).toInstant().toEpochMilli()
        } catch (_: DateTimeParseException) {}
        throw ToolArgumentException(
            "'$field' must be an ISO-8601 date or date-time such as 2026-12-09 or 2026-12-09T14:30:00Z."
        )
    }

    private fun trusted(output: String, isError: Boolean = false): ToolExecutionResult =
        ToolExecutionResult(output = output, isError = isError, provenance = Provenance.Trusted)

    public companion object {
        /** Default and maximum `limit` argument for `search_contacts`. */
        public const val DEFAULT_CONTACTS_LIMIT: Int = 10

        /** Hard ceiling on contact results returned by `search_contacts` and backends (`RAVEN-R8.md` §6.1). */
        public const val MAX_CONTACTS_RESULTS: Int = 20

        /** Default and maximum `limit` argument for `list_calendar_events`. */
        public const val MAX_CALENDAR_LIMIT: Int = 30

        /** Maximum calendar query window in days (`RAVEN-R8.md` §6.1). */
        public const val MAX_CALENDAR_WINDOW_DAYS: Int = 90

        /** Maximum calendar query window in milliseconds (90 days). */
        public const val MAX_CALENDAR_WINDOW_MILLIS: Long = MAX_CALENDAR_WINDOW_DAYS * 86_400_000L

        /** Maximum length of a calendar event description snippet (`RAVEN-R8.md` §6.1). */
        public const val MAX_DESCRIPTION_SNIPPET: Int = 500

        private const val MAX_QUERY = 200
        private const val MAX_DATE = 40
        private const val APPROXIMATE_DECIMALS = 3
        private const val PRECISE_DECIMALS = 6
        private val PROVIDER_REGEX = Regex("^[A-Za-z0-9_-]{1,32}$")

        internal fun roundToDecimals(value: Double, decimals: Int): Double {
            val scale = 10.0.pow(decimals)
            val rounded = round(value * scale) / scale
            return if (rounded == -0.0) 0.0 else rounded
        }

        internal fun capSnippet(text: String, maxChars: Int): String =
            if (text.length <= maxChars) text else text.take(maxChars - 1) + "…"

        private fun formatCoordinate(value: Double, decimals: Int): String =
            String.format(Locale.ROOT, "%.${decimals}f", value)

        private fun safeProvider(raw: String): String? {
            val trimmed = raw.trim()
            return if (PROVIDER_REGEX.matches(trimmed)) trimmed else null
        }
    }
}
