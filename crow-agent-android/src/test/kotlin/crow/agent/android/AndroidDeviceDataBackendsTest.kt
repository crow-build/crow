package crow.agent.android

import android.Manifest
import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.location.Location
import android.location.LocationManager
import android.net.Uri
import android.os.Looper
import android.provider.CalendarContract
import android.provider.ContactsContract
import crow.agent.CalendarEventSummary
import crow.agent.CalendarOutcome
import crow.agent.ContactSummary
import crow.agent.ContactsOutcome
import crow.agent.LocationOutcome
import crow.agent.LocationPrecision
import crow.agent.TestAgentClock
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

/**
 * Robolectric tests for [AndroidLocationBackend], [AndroidContactsBackend], and
 * [AndroidCalendarBackend] (`RAVEN-R8.md` §6.1).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AndroidDeviceDataBackendsTest {

    private val app: Application
        get() = RuntimeEnvironment.getApplication()

    private fun locationManager(): LocationManager =
        app.getSystemService(Context.LOCATION_SERVICE) as LocationManager

    private fun makeLocation(
        provider: String,
        lat: Double,
        lng: Double,
        accuracy: Float = 12f,
        timeMillis: Long = 10_000L,
    ): Location =
        Location(provider).apply {
            latitude = lat
            longitude = lng
            this.accuracy = accuracy
            time = timeMillis
        }

    // --- AndroidLocationBackend (API 35) ------------------------------------------------------

    @Test
    fun locationBackendChecksPermissionBeforeForegroundOrProviders() = runBlocking {
        val lm = locationManager()
        shadowOf(lm).setProviderEnabled(LocationManager.GPS_PROVIDER, false)
        shadowOf(lm).setProviderEnabled(LocationManager.NETWORK_PROVIDER, false)

        val backend =
            AndroidLocationBackend(
                context = app,
                isForegroundNow = { false },
                io = Dispatchers.Unconfined,
                timeoutMillis = 100L,
            )
        // Neither coarse nor fine granted -> PermissionDenied takes precedence over background/providers.
        assertEquals(LocationOutcome.PermissionDenied, backend.currentLocation(LocationPrecision.Approximate))

        // Grant coarse while backgrounded -> BackgroundNotAllowed.
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_COARSE_LOCATION)
        assertEquals(LocationOutcome.BackgroundNotAllowed, backend.currentLocation(LocationPrecision.Approximate))
    }

    @Test
    fun locationBackendReturnsProvidersDisabledWhenNoEligibleProviderIsEnabled() = runBlocking {
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        val lm = locationManager()
        shadowOf(lm).setProviderEnabled(LocationManager.FUSED_PROVIDER, false)
        shadowOf(lm).setProviderEnabled(LocationManager.GPS_PROVIDER, false)
        shadowOf(lm).setProviderEnabled(LocationManager.NETWORK_PROVIDER, false)

        val backend =
            AndroidLocationBackend(
                context = app,
                isForegroundNow = { true },
                io = Dispatchers.Unconfined,
                timeoutMillis = 100L,
            )
        assertEquals(LocationOutcome.ProvidersDisabled, backend.currentLocation(LocationPrecision.Precise))
    }

    @Test
    fun locationBackendApi35GetsLiveFixAndRoundsApproximate() = runBlocking {
        shadowOf(app).grantPermissions(
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.ACCESS_FINE_LOCATION,
        )
        val lm = locationManager()
        shadowOf(lm).setProviderEnabled(LocationManager.FUSED_PROVIDER, false)
        shadowOf(lm).setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        shadowOf(lm).setProviderEnabled(LocationManager.NETWORK_PROVIDER, true)

        val clock = TestAgentClock(initialMillis = 25_000L)
        val backend =
            AndroidLocationBackend(
                context = app,
                isForegroundNow = { true },
                io = Dispatchers.Default,
                timeoutMillis = 2_000L,
                clock = clock,
            )

        // 1. Precise fix via API 30+ getCurrentLocation.
        val preciseJob = async { backend.currentLocation(LocationPrecision.Precise) }
        delay(50L)
        shadowOf(lm).simulateLocation(makeLocation(LocationManager.GPS_PROVIDER, 52.520008, 13.404954, 8.5f, 20_000L))
        val precise = assertIs<LocationOutcome.Available>(preciseJob.await()).location
        assertEquals(52.520008, precise.latitude)
        assertEquals(13.404954, precise.longitude)
        assertEquals(8.5f, precise.accuracyMeters)
        assertEquals(5L, precise.ageSeconds)
        assertEquals(LocationManager.GPS_PROVIDER, precise.provider)

        // 2. Approximate request uses network provider and rounds to 3 decimal places.
        val approxJob = async { backend.currentLocation(LocationPrecision.Approximate) }
        delay(50L)
        shadowOf(lm).simulateLocation(makeLocation(LocationManager.NETWORK_PROVIDER, 52.520008, 13.404954, 45f, 22_000L))
        val approx = assertIs<LocationOutcome.Available>(approxJob.await()).location
        assertEquals(52.52, approx.latitude)
        assertEquals(13.405, approx.longitude)
        assertEquals(3L, approx.ageSeconds)
    }

    @Test
    fun locationBackendApi35DegradesPreciseToCoarseWhenOnlyCoarsePermissionGranted() = runBlocking {
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_COARSE_LOCATION)
        val lm = locationManager()
        shadowOf(lm).setProviderEnabled(LocationManager.FUSED_PROVIDER, false)
        shadowOf(lm).setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        shadowOf(lm).setProviderEnabled(LocationManager.NETWORK_PROVIDER, true)

        val clock = TestAgentClock(initialMillis = 25_000L)
        val backend =
            AndroidLocationBackend(
                context = app,
                isForegroundNow = { true },
                io = Dispatchers.Default,
                timeoutMillis = 2_000L,
                clock = clock,
            )

        // Coarse-only permission: Precise uses network provider (never GPS) and rounds to 3 decimals.
        val coarseJob = async { backend.currentLocation(LocationPrecision.Precise) }
        delay(50L)
        shadowOf(lm).simulateLocation(makeLocation(LocationManager.NETWORK_PROVIDER, 40.712776, -74.005974, 850f, 24_000L))
        val coarse = assertIs<LocationOutcome.Available>(coarseJob.await()).location
        assertEquals(40.713, coarse.latitude)
        assertEquals(-74.006, coarse.longitude)
        assertEquals(850f, coarse.accuracyMeters)
        assertEquals(LocationManager.NETWORK_PROVIDER, coarse.provider)
    }

    @Test
    fun locationBackendApi35FallsBackToFreshestLastKnownOnTimeoutAndReturnsUnavailableWhenEmpty() = runBlocking {
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        val lm = locationManager()
        shadowOf(lm).setProviderEnabled(LocationManager.FUSED_PROVIDER, false)
        shadowOf(lm).setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        shadowOf(lm).setProviderEnabled(LocationManager.NETWORK_PROVIDER, true)

        val clock = TestAgentClock(initialMillis = 60_000L)
        val backend =
            AndroidLocationBackend(
                context = app,
                isForegroundNow = { true },
                io = Dispatchers.Default,
                timeoutMillis = 60L,
                clock = clock,
            )

        // No live fix and no last-known -> Unavailable.
        assertEquals(LocationOutcome.Unavailable, backend.currentLocation(LocationPrecision.Precise))

        // GPS has no cached fix so getCurrentLocation(GPS) times out; fallback picks the freshest
        // last-known across eligible providers (Network 50s > Passive 10s).
        @Suppress("DEPRECATION") // Robolectric helper for seeding per-provider last-known fixes.
        shadowOf(lm).setLastKnownLocation(
            LocationManager.PASSIVE_PROVIDER,
            makeLocation(LocationManager.PASSIVE_PROVIDER, 10.0, 20.0, 5f, 10_000L),
        )
        @Suppress("DEPRECATION")
        shadowOf(lm).setLastKnownLocation(
            LocationManager.NETWORK_PROVIDER,
            makeLocation(LocationManager.NETWORK_PROVIDER, 37.7749, -122.4194, 30f, 50_000L),
        )

        val fallback = assertIs<LocationOutcome.Available>(backend.currentLocation(LocationPrecision.Precise)).location
        assertEquals(37.7749, fallback.latitude)
        assertEquals(-122.4194, fallback.longitude)
        assertEquals(10L, fallback.ageSeconds)
        assertEquals(LocationManager.NETWORK_PROVIDER, fallback.provider)
    }

    // --- AndroidLocationBackend (API 26 legacy requestSingleUpdate path) ----------------------

    @Test
    @Config(sdk = [26])
    fun locationBackendApi26GetsLiveFixViaRequestSingleUpdate() = runBlocking {
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        val lm = locationManager()
        shadowOf(lm).setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        shadowOf(lm).setProviderEnabled(LocationManager.NETWORK_PROVIDER, true)

        val clock = TestAgentClock(initialMillis = 30_000L)
        val backend =
            AndroidLocationBackend(
                context = app,
                isForegroundNow = { true },
                io = Dispatchers.Default,
                timeoutMillis = 2_000L,
                clock = clock,
            )

        val liveJob = async { backend.currentLocation(LocationPrecision.Precise) }
        delay(50L)
        shadowOf(lm).simulateLocation(makeLocation(LocationManager.GPS_PROVIDER, 48.856614, 2.352222, 10f, 28_000L))
        shadowOf(Looper.getMainLooper()).idle()
        val live = assertIs<LocationOutcome.Available>(liveJob.await()).location
        assertEquals(48.856614, live.latitude)
        assertEquals(2.352222, live.longitude)
        assertEquals(2L, live.ageSeconds)
    }

    @Test
    @Config(sdk = [26])
    fun locationBackendApi26FallsBackToLastKnownOnTimeout() = runBlocking {
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        val lm = locationManager()
        shadowOf(lm).setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        shadowOf(lm).setProviderEnabled(LocationManager.NETWORK_PROVIDER, true)

        @Suppress("DEPRECATION")
        shadowOf(lm).setLastKnownLocation(
            LocationManager.GPS_PROVIDER,
            makeLocation(LocationManager.GPS_PROVIDER, 51.507351, -0.127758, 25f, 20_000L),
        )
        val clock = TestAgentClock(initialMillis = 30_000L)
        val backend =
            AndroidLocationBackend(
                context = app,
                isForegroundNow = { true },
                io = Dispatchers.Default,
                timeoutMillis = 60L,
                clock = clock,
            )
        val fallback = assertIs<LocationOutcome.Available>(backend.currentLocation(LocationPrecision.Approximate)).location
        assertEquals(51.507, fallback.latitude)
        assertEquals(-0.128, fallback.longitude)
        assertEquals(10L, fallback.ageSeconds)
    }

    // --- AndroidContactsBackend ---------------------------------------------------------------

    @Test
    fun contactsBackendChecksPermissionFirstAndQueriesPhoneEmailAndOrganization() = runBlocking {
        val provider =
            FakeContactsProvider(
                listOf(
                    ContactDataRow(1L, "Alice Smith", ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE, "+1-555-0101", null),
                    ContactDataRow(1L, "Alice Smith", ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE, "+1-555-0102", null),
                    ContactDataRow(1L, "Alice Smith", ContactsContract.CommonDataKinds.Email.CONTENT_ITEM_TYPE, "alice@example.com", null),
                    ContactDataRow(1L, "Alice Smith", ContactsContract.CommonDataKinds.Organization.CONTENT_ITEM_TYPE, "Acme Corp", "Engineer"),
                    ContactDataRow(2L, "Bob Jones", ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE, "+1-555-0199", null),
                    ContactDataRow(2L, "Bob Jones", ContactsContract.CommonDataKinds.Organization.CONTENT_ITEM_TYPE, "Beta LLC", null),
                )
            )
        ShadowContentResolver.registerProviderInternal(ContactsContract.AUTHORITY, provider)

        val backend = AndroidContactsBackend(app, io = Dispatchers.Unconfined)

        // Without READ_CONTACTS -> PermissionDenied without touching ContentResolver.
        assertEquals(ContactsOutcome.PermissionDenied, backend.search("Alice", limit = 10))
        assertEquals(0, provider.queryCount)

        // Grant READ_CONTACTS -> searching by organization finds Alice with all her phones, emails, and org.
        shadowOf(app).grantPermissions(Manifest.permission.READ_CONTACTS)
        val found = assertIs<ContactsOutcome.Found>(backend.search("Acme", limit = 10)).contacts
        assertEquals(
            listOf(
                ContactSummary(
                    displayName = "Alice Smith",
                    phones = listOf("+1-555-0101", "+1-555-0102"),
                    emails = listOf("alice@example.com"),
                    organization = "Acme Corp (Engineer)",
                )
            ),
            found,
        )

        // Wildcard characters in query do not match unrelated contacts.
        val wildcard = assertIs<ContactsOutcome.Found>(backend.search("%", limit = 10)).contacts
        assertTrue(wildcard.isEmpty())
    }

    @Test
    fun contactsBackendHardCapsResultsAt20AndHandlesMissingProvider() = runBlocking {
        shadowOf(app).grantPermissions(Manifest.permission.READ_CONTACTS)
        val backend = AndroidContactsBackend(app, io = Dispatchers.Unconfined)

        // Missing provider -> Unavailable, never throws.
        assertEquals(ContactsOutcome.Unavailable, backend.search("Person", limit = 10))

        val rows =
            (1L..30L).map { id ->
                ContactDataRow(
                    id,
                    "Person %02d".format(id),
                    ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE,
                    "+1-555-01%02d".format(id),
                    null,
                )
            }
        ShadowContentResolver.registerProviderInternal(ContactsContract.AUTHORITY, FakeContactsProvider(rows))

        // Caller asks for 100 -> hard-capped at 20.
        val capped = assertIs<ContactsOutcome.Found>(backend.search("Person", limit = 100)).contacts
        assertEquals(20, capped.size)
        // Caller asks for 3 -> honors 3.
        val limited = assertIs<ContactsOutcome.Found>(backend.search("Person", limit = 3)).contacts
        assertEquals(3, limited.size)

        // One contact with 15 numbers -> at most 10 phones reach the model.
        val busy =
            (1..15).map { n ->
                ContactDataRow(99L, "Switchboard", ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE, "+1-555-02%02d".format(n), null)
            }
        ShadowContentResolver.registerProviderInternal(ContactsContract.AUTHORITY, FakeContactsProvider(busy))
        val board = assertIs<ContactsOutcome.Found>(backend.search("Switchboard", limit = 1)).contacts.single()
        assertEquals((1..10).map { "+1-555-02%02d".format(it) }, board.phones)
    }

    // --- AndroidCalendarBackend ---------------------------------------------------------------

    @Test
    fun calendarBackendChecksPermissionFirstQueriesInstancesExpandsRecurringAndCapsWindowAndSnippets() = runBlocking {
        val zone = ZoneId.of("Europe/Berlin")
        val day1Start = ZonedDateTime.of(2026, 12, 9, 9, 0, 0, 0, zone).toInstant().toEpochMilli()
        val day1End = ZonedDateTime.of(2026, 12, 9, 9, 30, 0, 0, zone).toInstant().toEpochMilli()
        val day2Start = ZonedDateTime.of(2026, 12, 10, 9, 0, 0, 0, zone).toInstant().toEpochMilli()
        val day2End = ZonedDateTime.of(2026, 12, 10, 9, 30, 0, 0, zone).toInstant().toEpochMilli()
        val holidayStart = ZonedDateTime.of(2026, 12, 11, 0, 0, 0, 0, ZoneOffset.UTC).toInstant().toEpochMilli()
        val holidayEnd = ZonedDateTime.of(2026, 12, 12, 0, 0, 0, 0, ZoneOffset.UTC).toInstant().toEpochMilli()

        val provider =
            FakeCalendarInstancesProvider(
                listOf(
                    // Two expanded instances of the same recurring event (EVENT_ID = 7).
                    CalendarInstanceRow(7L, "Daily Standup", day1Start, day1End, false, "Zoom", "Work", "d".repeat(600)),
                    CalendarInstanceRow(7L, "Daily Standup", day2Start, day2End, false, "Zoom", "Work", "Day 2 notes"),
                    CalendarInstanceRow(8L, "Company Holiday", holidayStart, holidayEnd, true, null, "Holidays", null),
                )
            )
        ShadowContentResolver.registerProviderInternal(CalendarContract.AUTHORITY, provider)

        val backend = AndroidCalendarBackend(app, io = Dispatchers.Unconfined, zone = { zone })

        val from = ZonedDateTime.of(2026, 12, 1, 0, 0, 0, 0, ZoneOffset.UTC).toInstant().toEpochMilli()
        val over200Days = from + 200L * 86_400_000L

        // Without READ_CALENDAR -> PermissionDenied without touching ContentResolver.
        assertEquals(CalendarOutcome.PermissionDenied, backend.listEvents(from, over200Days, limit = 30))
        assertNull(provider.lastQueriedUri)

        // Grant READ_CALENDAR -> queries CalendarContract.Instances URI with window capped to 90 days.
        shadowOf(app).grantPermissions(Manifest.permission.READ_CALENDAR)
        val events = assertIs<CalendarOutcome.Found>(backend.listEvents(from, over200Days, limit = 30)).events

        val queriedUri = assertNotNull(provider.lastQueriedUri)
        assertTrue(queriedUri.toString().startsWith("${CalendarContract.Instances.CONTENT_URI}/"))
        val segments = queriedUri.pathSegments
        val uriFrom = segments[segments.size - 2].toLong()
        val uriTo = segments[segments.size - 1].toLong()
        assertEquals(from, uriFrom)
        assertEquals(from + 90L * 86_400_000L, uriTo)

        assertEquals(3, events.size)
        // Recurring instances have distinct IDs and 500-char capped description snippet.
        assertEquals("7:$day1Start", events[0].id)
        assertEquals("7:$day2Start", events[1].id)
        assertEquals("2026-12-09T09:00+01:00", events[0].startIso)
        assertEquals("2026-12-09T09:30+01:00", events[0].endIso)
        val snippet = assertNotNull(events[0].descriptionSnippet)
        assertEquals(500, snippet.length)
        assertTrue(snippet.endsWith("…"))

        // All-day event uses UTC ISO dates.
        assertEquals(
            CalendarEventSummary(
                id = "8:$holidayStart",
                title = "Company Holiday",
                startIso = "2026-12-11",
                endIso = "2026-12-12",
                allDay = true,
                location = null,
                calendarName = "Holidays",
                descriptionSnippet = null,
            ),
            events[2],
        )
    }

    @Test
    fun calendarBackendHandlesMissingProviderSafely() = runBlocking {
        shadowOf(app).grantPermissions(Manifest.permission.READ_CALENDAR)
        val backend = AndroidCalendarBackend(app, io = Dispatchers.Unconfined)
        assertEquals(CalendarOutcome.Unavailable, backend.listEvents(1_000L, 2_000L, limit = 10))
    }

    // --- Fake ContentProviders ----------------------------------------------------------------

    private data class ContactDataRow(
        val contactId: Long,
        val displayName: String,
        val mimeType: String,
        val data1: String,
        val data4: String?,
    )

    private class FakeContactsProvider(private val rows: List<ContactDataRow>) : ContentProvider() {
        var queryCount: Int = 0

        override fun onCreate(): Boolean = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor {
            queryCount++
            val cols = projection ?: arrayOf(
                ContactsContract.Data.CONTACT_ID,
                ContactsContract.Data.DISPLAY_NAME,
                ContactsContract.Data.MIMETYPE,
                ContactsContract.Data.DATA1,
                ContactsContract.Data.DATA4,
            )
            val cursor = MatrixCursor(cols)
            val filtered =
                if (selection != null && "IN (" in selection && selection.startsWith(ContactsContract.Data.CONTACT_ID)) {
                    // Detail query: CONTACT_ID IN (...) AND MIMETYPE IN (?, ?, ?)
                    val args = selectionArgs.orEmpty()
                    val idCount = args.size - 3
                    val ids = args.take(idCount).mapNotNull { it.toLongOrNull() }.toSet()
                    rows.filter { it.contactId in ids }
                } else {
                    // Search query: args[3] is "%needle%"
                    val like = selectionArgs?.getOrNull(3)?.removePrefix("%")?.removeSuffix("%").orEmpty()
                    rows.filter {
                        it.displayName.contains(like, ignoreCase = true) ||
                            it.data1.contains(like, ignoreCase = true)
                    }
                }
            for (row in filtered) {
                cursor.addRow(
                    Array<Any?>(cols.size) { i ->
                        when (cols[i]) {
                            ContactsContract.Data.CONTACT_ID -> row.contactId
                            ContactsContract.Data.DISPLAY_NAME -> row.displayName
                            ContactsContract.Data.MIMETYPE -> row.mimeType
                            ContactsContract.Data.DATA1 -> row.data1
                            ContactsContract.Data.DATA4 -> row.data4
                            else -> null
                        }
                    }
                )
            }
            return cursor
        }

        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
    }

    private data class CalendarInstanceRow(
        val eventId: Long,
        val title: String,
        val begin: Long,
        val end: Long,
        val allDay: Boolean,
        val location: String?,
        val calendarName: String?,
        val description: String?,
    )

    private class FakeCalendarInstancesProvider(private val rows: List<CalendarInstanceRow>) : ContentProvider() {
        var lastQueriedUri: Uri? = null

        override fun onCreate(): Boolean = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor {
            lastQueriedUri = uri
            val cols = projection ?: arrayOf(
                CalendarContract.Instances.EVENT_ID,
                CalendarContract.Instances.TITLE,
                CalendarContract.Instances.BEGIN,
                CalendarContract.Instances.END,
                CalendarContract.Instances.ALL_DAY,
                CalendarContract.Instances.EVENT_LOCATION,
                CalendarContract.Instances.CALENDAR_DISPLAY_NAME,
                CalendarContract.Instances.DESCRIPTION,
            )
            val cursor = MatrixCursor(cols)
            for (row in rows) {
                cursor.addRow(
                    Array<Any?>(cols.size) { i ->
                        when (cols[i]) {
                            CalendarContract.Instances.EVENT_ID -> row.eventId
                            CalendarContract.Instances.TITLE -> row.title
                            CalendarContract.Instances.BEGIN -> row.begin
                            CalendarContract.Instances.END -> row.end
                            CalendarContract.Instances.ALL_DAY -> if (row.allDay) 1 else 0
                            CalendarContract.Instances.EVENT_LOCATION -> row.location
                            CalendarContract.Instances.CALENDAR_DISPLAY_NAME -> row.calendarName
                            CalendarContract.Instances.DESCRIPTION -> row.description
                            else -> null
                        }
                    }
                )
            }
            return cursor
        }

        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
    }
}
