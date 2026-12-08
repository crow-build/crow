package crow.raven

import crow.agent.CalendarBackend
import crow.agent.ContactsBackend
import crow.agent.IntentBackend
import crow.agent.LocationBackend
import crow.agent.ModelProvider
import crow.agent.NotificationBackend
import crow.agent.PhonePoolState
import crow.raven.backend.ChatBackend
import crow.raven.backend.ChatBackends
import crow.raven.backend.FakeBackend
import crow.raven.backend.FakeImageBackend
import crow.raven.backend.ImageBackend
import crow.raven.conversation.ConversationState
import crow.raven.conversation.TurnRunner
import crow.raven.data.BackendMode
import crow.raven.data.ChatKeys
import crow.raven.data.ChatSettings
import crow.raven.data.ConversationRepository
import crow.raven.data.ImageStore
import crow.raven.data.InMemoryApiKeyStore
import crow.raven.ravens.RavenReplies
import crow.raven.ravens.Ravens
import crow.runtime.TestProcessHost
import crow.signals.Read
import crow.signals.flush
import crow.store.InMemoryStoreBackend
import crow.store.ReactiveStore
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * Chat's state classes wired with fakes, a fixed clock, a controllable [TestProcessHost], and
 * sequential ids. Replies run on [process]'s owner coroutine scope, so a test sends and then calls
 * [flush] (as [send] does).
 */
internal class TestChat(
    val chat: ChatBackend = FakeBackend(synchronous = true),
    val store: ReactiveStore = ReactiveStore(InMemoryStoreBackend()),
    backend: BackendMode = BackendMode.Fake,
    images: ImageStore? = null,
    imageBackend: ImageBackend = FakeImageBackend(synchronous = true),
    openRouterKey: String = "",
    falKey: String = "",
    customClock: (() -> Long)? = null,
    /** The person's ravens; a raven's conversation replies on `AgentHost` through [RavenReplies]. */
    val ravens: Ravens? = null,
    /** The model a raven runs on; FakeBackend mode's adapter when `null`. */
    provider: ModelProvider? = null,
    /** Where a raven's run works; the owner's scope (so [flush] drives it) unless a test needs real threads. */
    io: CoroutineContext = EmptyCoroutineContext,
    /** Controllable process host providing `foreground`, `work`, `lastExit`, `power`, and `notifications`. */
    val process: TestProcessHost = TestProcessHost(),
    /** Whether [RavenReplies] runs `host.recoverOpenRuns()` on construction. */
    recoverOnStart: Boolean = true,
    /** Opens other apps for the intent tools; `null` offers ravens none. */
    intents: IntentBackend? = null,
    /** Live device phone-pool state (when provided, enables PhonePoolMissing auto-resume). */
    phonePoolState: Read<PhonePoolState>? = null,
    /** Reads the device's location for `DeviceDataTools`; `null` offers ravens none. */
    location: LocationBackend? = null,
    /** Searches device contacts for `DeviceDataTools`; `null` offers ravens none. */
    contacts: ContactsBackend? = null,
    /** Lists device calendar events for `DeviceDataTools`; `null` offers ravens none. */
    calendar: CalendarBackend? = null,
    /** Reads and replies to allow-listed notifications for `NotificationTools`; `null` offers none. */
    notificationBackend: NotificationBackend? = null,
) {
    // Atomic: with real IO threads, raven replies read these off the test's thread.
    private val now = java.util.concurrent.atomic.AtomicLong(1_000L)
    private val nextId = java.util.concurrent.atomic.AtomicInteger(1)
    private val clock: () -> Long = customClock ?: { now.addAndGet(10L) }
    private val ids: () -> String = { "id-${nextId.getAndIncrement()}" }

    val repository = ConversationRepository(store)
    val settings = ChatSettings(store, backend)
    val keys = ChatKeys(InMemoryApiKeyStore(openRouterKey), InMemoryApiKeyStore(falKey))
    val runner =
        TurnRunner(
            settings,
            keys,
            ChatBackends(chat, chat, imageBackend, imageBackend),
            images,
            process.owner.coroutineScope,
            clock,
            ids,
        )

    /** Raven replies run on `AgentHost` at [process] scope. */
    val ravenReplies: RavenReplies? =
        ravens?.let {
            RavenReplies(
                process = process,
                ravens = it,
                repository = repository,
                store = store,
                settings = settings,
                keys = keys,
                backends = ChatBackends(chat, chat, imageBackend, imageBackend),
                images = images,
                scope = process.owner.coroutineScope,
                io = io,
                clock = clock,
                ids = ids,
                providers = provider?.let { model -> { _ -> model } },
                recoverOnStart = recoverOnStart,
                intents = intents,
                phonePoolState = phonePoolState,
                location = location,
                contacts = contacts,
                calendar = calendar,
                notificationBackend = notificationBackend,
            )
        }
    val state =
        ConversationState(
            repository,
            runner,
            ravenReplies,
            { Ravens.ravenIdOf(it) != null },
            clock,
            ids,
        )

    /** Sends [text] and lets the reply's queued work run. */
    fun send(text: String): Boolean = state.send(text).also { flush() }

    /** Closes [ravenReplies], disposes [process], and closes [store]. */
    fun close() {
        ravenReplies?.close()
        process.close()
        flush()
        store.close()
    }
}
