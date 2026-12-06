package crow.raven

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
import crow.agent.ModelProvider
import kotlin.coroutines.EmptyCoroutineContext
import crow.signals.currentOwner
import crow.signals.detachedRoot
import crow.signals.flush
import crow.store.InMemoryStoreBackend
import crow.store.ReactiveStore

/**
 * Chat's state classes wired with fakes, a fixed clock and sequential ids. Replies run on a root
 * owner's coroutine scope, so a test sends and then calls [flush] (as [send] does).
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
    /** The person's ravens; a raven's conversation replies on `crow-agent` through them. */
    val ravens: Ravens? = null,
    /** The model a raven runs on; FakeBackend mode's adapter when `null`. */
    provider: ModelProvider? = null,
    /** Where a raven's run works; the owner's scope (so [flush] drives it) unless a test needs real threads. */
    io: kotlin.coroutines.CoroutineContext = EmptyCoroutineContext,
) {
    private val owner = detachedRoot { checkNotNull(currentOwner()) }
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
            owner.coroutineScope,
            clock,
            ids,
        )
    /** Raven replies run on the owner's scope too, and on [io], so [flush] drives them unless [io] is a real dispatcher. */
    val ravenReplies: RavenReplies? =
        ravens?.let {
            RavenReplies(
                it,
                settings,
                keys,
                ChatBackends(chat, chat, imageBackend, imageBackend),
                images,
                owner.coroutineScope,
                io = io,
                clock = clock,
                ids = ids,
                providers = provider?.let { model -> { _ -> model } },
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

    /** As the app shuts down: the owner (and its scope) goes first, then the graph closes. */
    fun close() {
        owner.dispose()
        ravenReplies?.close()
        flush()
        store.close()
    }
}
