@file:OptIn(crow.signals.SignalInspection::class)

package crow.raven

import android.Manifest
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import crow.agent.AgentDirectory
import crow.agent.AgentIdentity
import crow.lens.LensTheme
import crow.raven.connect.OpenRouterConnector
import crow.raven.conversation.AttachedShareContext
import crow.raven.conversation.ConversationScreen
import crow.raven.data.ChatSettings
import crow.raven.data.DictationEngine
import crow.raven.ravens.Ravens
import crow.runtime.PermissionStatus
import crow.runtime.TestProcessHost
import crow.signals.flush
import crow.signals.signal
import crow.signals.subscriberCount
import crow.store.InMemoryStoreBackend
import crow.store.ReactiveStore
import crow.system.DictationProcessKey
import crow.system.DictationState
import crow.system.FakeDictation
import crow.system.FakePermissions
import crow.system.FakeVoiceRecorder
import crow.system.PermissionsProcessKey
import crow.system.VoiceRecorderProcessKey
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The composer's mic on the conversation screen, with the phone's recognizer faked. */
@RunWith(RobolectricTestRunner::class)
class RavenDictationTest {

    private class Screen(val app: HeadlessApp, val chat: TestChat, val phone: FakeDictation)

    private fun withScreen(
        phone: FakeDictation = FakeDictation(),
        share: ((conversationId: String) -> AttachedShareContext)? = null,
        block: Screen.(mounted: crow.signals.Signal<Boolean>) -> Unit,
    ) {
        val dir = Files.createTempDirectory("raven-dictation").toFile()
        val process = TestProcessHost(dataDir = dir.absolutePath)
        val permissions = FakePermissions(process)
        permissions.setStatus(Manifest.permission.RECORD_AUDIO, PermissionStatus.Granted)
        process.put(PermissionsProcessKey, permissions)
        process.put(DictationProcessKey, phone)
        process.put(VoiceRecorderProcessKey, FakeVoiceRecorder())
        val ravens = Ravens(AgentDirectory(File(dir, "ravens")))
        val primary =
            ravens.createPrimary(
                AgentIdentity("Huginn", Ravens.AVATARS.first(), Ravens.COLORS.first()),
                "",
            )
        val chat = TestChat(ravens = ravens, provider = null, process = process)
        val conversationId = Ravens.conversationId(primary.id)
        chat.state.open(conversationId)
        val shared = signal(share?.invoke(conversationId))
        val mounted = signal(true)
        try {
            headless(widthDp = 411, heightDp = 891, density = 1f, processHost = process) {
                    LensTheme(dark = true) {
                        if (mounted.value) {
                            ConversationScreen(
                                state = chat.state,
                                ravens = ravens,
                                settings = chat.settings,
                                keys = chat.keys,
                                connector = OpenRouterConnector(chat.keys.openRouter, CoroutineScope(Dispatchers.Unconfined)),
                                onOpenRavens = {},
                                onOpenMedia = {},
                                onOpenSettings = {},
                                onOpenImage = {},
                                shareAttachment = shared,
                            )
                        }
                    }
                }
                .use { app ->
                    app.settle()
                    Screen(app, chat, phone).block(mounted)
                }
        } finally {
            chat.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun theMicTypesWhatIsSaidAndSendsNothing() = withScreen {
        tap("Dictate")
        val session = assertNotNull(phone.current, "the mic didn't start a session")
        assertNotNull(onScreen("Stop dictation"))

        phone.partial("pick up the")
        settle()
        assertEquals("pick up the", composerText())

        tap("Stop dictation")
        assertEquals(DictationState.Finishing, session.state.peek())
        phone.finish("Pick up the kids at five.")
        settle()
        assertEquals("Pick up the kids at five.", composerText())
        assertNotNull(onScreen("Dictate"), "the button goes back to the mic")
        assertEquals(0, chat.state.messages.peek().size, "dictation sent a message")
    }

    @Test
    fun sendingEndsTheSession() = withScreen {
        tap("Dictate")
        phone.partial("on my way")
        settle()
        val session = checkNotNull(phone.current)
        tap("Send")
        assertEquals(DictationState.Cancelled, session.state.peek())
        assertEquals("on my way", chat.state.messages.peek().first().text.peek())
    }

    @Test
    fun sendingASharedTextWithAnEmptyFieldStillEndsTheSession() =
        withScreen(share = { AttachedShareContext("s1", it, text = "Dinner ideas") }) {
            tap("Dictate")
            val session = checkNotNull(phone.current)
            assertEquals("", composerText(), "no words yet: clearing the field changes nothing")
            tap("Send")
            assertEquals(DictationState.Cancelled, session.state.peek())
        }

    @Test
    fun aRefusedMicrophoneShowsWhyAndHowToFixIt() =
        withScreen(FakeDictation().apply { setPermissionGranted(false) }) {
            tap("Dictate")
            assertNotNull(onScreen("Raven needs the microphone to hear you."))
            assertNotNull(onScreen("Allow"))
            tap("Dismiss")
            assertNull(onScreen("Raven needs the microphone to hear you."))
        }

    @Test
    fun leavingTheScreenEndsTheSessionAndLeavesNoSubscribers() = withScreen { mounted ->
        tap("Dictate")
        val session = checkNotNull(phone.current)
        phone.partial("half a thought")
        settle()
        mounted.value = false
        settle()
        assertEquals(DictationState.Cancelled, session.state.peek())
        assertEquals(0, subscriberCount(session.text))
        assertEquals(0, subscriberCount(session.state))
        assertEquals(0, subscriberCount(session.level))
    }

    @Test
    fun theEngineChoiceSurvivesARestart() {
        val disk = InMemoryStoreBackend()
        assertEquals(
            DictationEngine.OnDevice,
            ChatSettings(ReactiveStore(disk)).dictationEngine.peek(),
            "on-device needs no key, so it is the default",
        )
        ChatSettings(ReactiveStore(disk)).dictationEngine.value = DictationEngine.Whisper
        flush()
        assertEquals(
            DictationEngine.Whisper,
            ChatSettings(ReactiveStore(disk)).dictationEngine.peek(),
        )
    }

    private fun Screen.settle() {
        flush()
        app.settle()
    }

    private fun Screen.tap(label: String) {
        val r = checkNotNull(onScreen(label)) { "\"$label\" isn't on screen" }
        app.tap(r.exactCenterX(), r.exactCenterY())
        settle()
    }

    private fun Screen.onScreen(label: String): Rect? = find {
        it.contentDescription?.toString() == label || it.text?.toString() == label
    }?.let { info -> Rect().also { info.getBoundsInScreen(it) } }

    private fun Screen.composerText(): String =
        checkNotNull(find { it.isEditable }) { "no composer" }.text?.toString().orEmpty()

    private fun Screen.find(matches: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        val provider = checkNotNull(app.host.accessibilityNodeProvider)
        val getChildId =
            AccessibilityNodeInfo::class.java.getMethod("getChildId", Int::class.javaPrimitiveType)
        fun search(id: Int): AccessibilityNodeInfo? {
            val info = provider.createAccessibilityNodeInfo(id) ?: return null
            if (id != AccessibilityNodeProvider.HOST_VIEW_ID && matches(info)) return info
            for (i in 0 until info.childCount) {
                val child = ((getChildId.invoke(info, i) as Long) shr 32).toInt()
                if (child != AccessibilityNodeProvider.HOST_VIEW_ID)
                    search(child)?.let {
                        return it
                    }
            }
            return null
        }
        return search(AccessibilityNodeProvider.HOST_VIEW_ID)
    }
}
