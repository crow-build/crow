package crow.raven

import android.graphics.Bitmap
import crow.agent.AgentIdentity
import crow.agent.AgentDirectory
import crow.agent.AgentImage
import crow.agent.FakeModelProvider
import crow.agent.ModelResponse
import crow.agent.ModelRole
import crow.agent.PrivacyReceipt
import crow.agent.Provenance
import crow.raven.data.ChatKeys
import crow.raven.backend.ChatBackends
import crow.raven.backend.FakeBackend
import crow.raven.backend.FakeImageBackend
import crow.raven.conversation.LiveMessage
import crow.raven.conversation.ShareAttachments
import crow.raven.data.BackendMode
import crow.raven.data.ChatMessage
import crow.raven.data.ChatSettings
import crow.raven.data.ConversationRepository
import crow.raven.data.InMemoryApiKeyStore
import crow.raven.data.MessageCodec
import crow.raven.data.MessageRole
import crow.raven.models.OpenRouterModels
import crow.raven.ravens.RavenReplies
import crow.raven.ravens.Ravens
import crow.raven.safety.ReceiptFormatter
import crow.runtime.TestProcessHost
import crow.signals.flush
import crow.store.InMemoryStoreBackend
import crow.store.ReactiveStore
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Photos the person sends a raven: what's stored, what the model gets, and what a resend brings. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RavenPhotosTest {
    private val dir = Files.createTempDirectory("raven-photos").toFile()
    private val process = TestProcessHost(dataDir = dir.absolutePath)
    private val store = ReactiveStore(InMemoryStoreBackend())
    private val ravens = Ravens(AgentDirectory(File(dir, "ravens")))
    private val raven =
        ravens.createPrimary(AgentIdentity("Huginn", Ravens.AVATARS.first(), Ravens.COLORS.first()), "")

    @AfterTest
    fun cleanUp() {
        process.close()
        dir.deleteRecursively()
    }

    private fun photo(name: String): String {
        val file = File(ravens.directory.home(raven.id).workspace, "shared/$name")
        file.parentFile?.mkdirs()
        val bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        file.writeBytes(ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray())
        return "shared/$name"
    }

    private fun replies(provider: FakeModelProvider, sees: Boolean = true): RavenReplies {
        val fake = FakeBackend(synchronous = true)
        val image = FakeImageBackend(synchronous = true)
        return RavenReplies(
            process = process,
            ravens = ravens,
            repository = ConversationRepository(store),
            store = store,
            settings = ChatSettings(store, BackendMode.Fake),
            keys = ChatKeys(InMemoryApiKeyStore(""), InMemoryApiKeyStore("")),
            backends = ChatBackends(chat = fake, fakeChat = fake, image = image, fakeImage = image),
            images = null,
            providers = { provider },
            recoverOnStart = false,
            seesPictures = { sees },
        )
    }

    private fun message(id: String, at: Long, text: String, photos: List<String> = emptyList()) =
        LiveMessage(id, Ravens.conversationId(raven.id), MessageRole.User, at, initialText = text, photos = photos)

    private fun await(what: String, done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!done()) {
            check(System.currentTimeMillis() < deadline) { what }
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            flush()
            Thread.sleep(10)
        }
    }

    /**
     * A photo sent before there was a key never reached the raven, and the message is all that's
     * left of it: the next message has to bring it along, as outside content.
     */
    @Test
    fun aPhotoThatNeverReachedTheRavenGoesWithTheNextMessage() {
        val provider = FakeModelProvider(listOf(ModelResponse("Two cats.")))
        val replies = replies(provider)
        val alone = message("m1", 1_000, "", listOf(photo("cat.jpg")))
        val next = message("m2", 2_000, "What is it?")
        replies.sendUserMessage(Ravens.conversationId(raven.id), next, listOf(alone, next))
        await("no request") { provider.recordedRequests.isNotEmpty() }

        val sent = provider.recordedRequests.single().messages.filter { it.role == ModelRole.User }
        assertEquals(2, sent.size, "the photo and the question, and no empty message: $sent")
        assertEquals(listOf(1, 0), sent.map { it.images.size })
        assertTrue("What is it?" in sent[1].content)
    }

    @Test
    fun aModelThatCannotSeeIsToldSo() {
        val provider = FakeModelProvider(listOf(ModelResponse("I can't see it.")))
        val replies = replies(provider, sees = false)
        val sent = message("m1", 1_000, "What is it?", listOf(photo("cat.jpg")))
        replies.sendUserMessage(Ravens.conversationId(raven.id), sent, listOf(sent))
        await("no request") { provider.recordedRequests.isNotEmpty() }

        val messages = provider.recordedRequests.single().messages.filter { it.role == ModelRole.User }
        assertTrue(messages.all { it.images.isEmpty() })
        assertTrue("can't see the picture" in messages.first().content, messages.first().content)
    }

    @Test
    fun theEventForAMessagesPhotosIsOutsideContent() {
        val event = ShareAttachments.photoEvent("m1", listOf("shared/a.jpg", "shared/b.png", "shared/notes.txt"), 5L)
        assertEquals(Provenance.Untrusted, event.provenance)
        assertEquals(
            listOf(AgentImage("shared/a.jpg", "image/jpeg"), AgentImage("shared/b.png", "image/png")),
            event.images,
        )
    }

    @Test
    fun aMessageKeepsItsPhotosInTheStoreAndOlderOnesHaveNone() {
        val message = ChatMessage("m", "raven:a", MessageRole.User, "", photos = listOf("shared/a.jpg", "shared/b c.jpg"))
        assertEquals(message.photos, MessageCodec.decode(MessageCodec.encode(message)).photos)
        assertEquals(emptyList(), MessageCodec.decode(MessageCodec.encode(message.copy(photos = emptyList()))).photos)
        assertEquals(message.photos, LiveMessage.fromSnapshot(message).toSnapshot().photos)
    }

    @Test
    fun theModelListKnowsWhoTakesPictures() {
        fun entry(id: String, inputs: String?) =
            """{"id":"$id","name":"$id","supported_parameters":["tools"],"architecture":{""" +
                (if (inputs == null) "" else """"input_modalities":$inputs,""") +
                """"output_modalities":["text"]}}"""
        val parsed =
            OpenRouterModels.parseResponse(
                """{"data":[${entry("a/sees", """["text","image"]""")},${entry("a/blind", """["text"]""")},${entry("a/unknown", null)}]}"""
            )
        assertEquals(listOf(true, false, null), parsed.map { it.images })
        assertEquals(parsed, OpenRouterModels.decode(OpenRouterModels.encode(parsed)))
    }

    @Test
    fun aReceiptShowsAPhotoByItsSize() {
        val body =
            """{"messages":[{"role":"user","content":[{"type":"text","text":"Look"},{"type":"image_url","image_url":{"url":"data:image/jpeg;base64,[2048 bytes, not repeated here]"}}]}]}"""
        val receipt = PrivacyReceipt("r", "openrouter", "m", "https://openrouter.ai", body, emptyList(), 1L)
        assertEquals("Look\n\nPhoto · 2.0 KB", ReceiptFormatter.parseMessages(receipt).single().body)
    }
}
