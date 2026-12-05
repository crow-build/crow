package crow.raven

import crow.raven.backend.ChatBackend
import crow.raven.backend.ChatBackends
import crow.raven.backend.FakeBackend
import crow.raven.backend.FakeImageBackend
import crow.raven.backend.ImageBackend
import crow.raven.conversation.ConversationState
import crow.raven.conversation.ReplyContext
import crow.raven.conversation.TurnRunner
import crow.raven.data.BackendMode
import crow.raven.data.ChatKeys
import crow.raven.data.ChatSettings
import crow.raven.data.ConversationRepository
import crow.raven.data.ImageStore
import crow.raven.data.InMemoryApiKeyStore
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
    replyContext: (String) -> ReplyContext = { ReplyContext() },
) {
    private val owner = detachedRoot { checkNotNull(currentOwner()) }
    private var now = 1_000L
    private var nextId = 1
    private val clock: () -> Long =
        customClock
            ?: {
                now += 10L
                now
            }
    private val ids: () -> String = { "id-${nextId++}" }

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
    val state = ConversationState(repository, runner, replyContext, clock, ids)

    /** Sends [text] and lets the reply's queued work run. */
    fun send(text: String): Boolean = state.send(text).also { flush() }

    fun close() {
        owner.dispose()
        flush()
        store.close()
    }
}
