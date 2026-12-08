package crow.system

import android.app.assist.AssistContent
import android.app.assist.AssistStructure
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import crow.runtime.ProcessHost
import crow.signals.Read
import crow.ui.node.crowProcessHost
import java.util.UUID

/**
 * Opt-in Android [VoiceInteractionService] backing [ProcessHost.assistant] (`RAVEN-R8.md` §4.1).
 *
 * This service is **never** declared in `crow-system`'s library manifest (`SYSTEM.md` Principle 3);
 * instead, `CrowSystemManifestContributor` emits it (`android:exported="true"`,
 * `android:permission="android.permission.BIND_VOICE_INTERACTION"`,
 * `android.voice_interaction` → `@xml/crow_voice_interaction`, and the
 * `android.service.voice.VoiceInteractionService` intent filter) only when the app sets
 * `android.system.assistant: true` in `crow.jsonc`.
 *
 * Public solely so Android can instantiate and bind it from the generated manifest; apps interact
 * with the assistant role through [ProcessHost.assistant] and [ProcessHost.permissions].
 */
public class CrowVoiceInteractionService : VoiceInteractionService() {
    /** Flags last passed to `setDisabledShowContext`, read by tests. */
    internal var appliedDisabledShowContext: Int? = null
        private set

    override fun onReady() {
        super.onReady()
        val assistant = resolveAndroidAssistant()
        assistant?.onServiceReady(this)
        applyShowContext(screenTextEnabled = assistant?.screenTextEnabled ?: false)
    }

    override fun onShutdown() {
        resolveExistingAndroidAssistant()?.onServiceShutdown(this)
        super.onShutdown()
    }

    /**
     * Tells Android what it may collect when the assistant is invoked: never a screenshot (R8
     * discards them, `RAVEN-R8.md` §4.3), and no `AssistStructure` while screen text is off
     * (decision 10C). Ignoring the data in the session would still let Android gather it from
     * the foreground app and hand it to this process; this stops it at the source.
     */
    internal fun applyShowContext(screenTextEnabled: Boolean) {
        val flags = disabledShowContextFlags(screenTextEnabled)
        appliedDisabledShowContext = flags
        try {
            setDisabledShowContext(flags)
        } catch (e: Exception) {
            // Only the active assistant may call this; the session's own checks still hold.
            SystemLog.warn(TAG, "Could not limit what Android collects for the assistant", e)
        }
    }

    private fun resolveAndroidAssistant(): AndroidAssistant? {
        val processHost = applicationContext?.crowProcessHost ?: this.crowProcessHost
        if (processHost == null) {
            SystemLog.error(
                TAG,
                "CrowVoiceInteractionService bound without a CrowApplication. Add " +
                    "@CrowApplication or @CrowApp(process = ...) so crow-system has a ProcessHost.",
            )
            return null
        }
        val assistant = processHost.assistant as? AndroidAssistant
        if (assistant == null) {
            SystemLog.error(
                TAG,
                "CrowVoiceInteractionService bound while ProcessHost.assistant is not backed by " +
                    "AndroidAssistant.",
            )
        }
        return assistant
    }

    private fun resolveExistingAndroidAssistant(): AndroidAssistant? {
        val processHost = applicationContext?.crowProcessHost ?: this.crowProcessHost
        return processHost?.get(AssistantProcessKey) as? AndroidAssistant
    }

    internal companion object {
        private const val TAG = "CrowVoiceInteraction"

        /** `setDisabledShowContext` flags for [screenTextEnabled]. */
        internal fun disabledShowContextFlags(screenTextEnabled: Boolean): Int =
            if (screenTextEnabled) {
                VoiceInteractionSession.SHOW_WITH_SCREENSHOT
            } else {
                VoiceInteractionSession.SHOW_WITH_ASSIST or VoiceInteractionSession.SHOW_WITH_SCREENSHOT
            }
    }
}

/**
 * Opt-in Android [VoiceInteractionSessionService] creating [CrowVoiceInteractionSession]
 * instances (`RAVEN-R8.md` §4.1).
 *
 * Never declared in `crow-system`'s library manifest; emitted by `CrowSystemManifestContributor`
 * only when `android.system.assistant: true` is set in `crow.jsonc`.
 */
public class CrowVoiceInteractionSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession =
        CrowVoiceInteractionSession(this)
}

/**
 * Android [VoiceInteractionSession] that hands off assistant invocations to the app's main Activity
 * via `<scheme>://assistant?token=<id>` (`RAVEN-R8.md` §4.2–4.3).
 *
 * - When [Assistant.screenTextEnabled] is `false` (default, Decision 10C), `AssistStructure` is
 *   **never read**; [onShow] immediately reports an invocation with `snapshot = null`, opens the
 *   app, and closes the system session.
 * - When [Assistant.screenTextEnabled] is `true`, waits for [onHandleAssist], extracts bounded
 *   non-password screen text via [AssistStructureExtractor], reports the [AssistInvocation]
 *   synchronously so an in-memory relay can filter and store the snapshot under its single-use
 *   token, launches `<scheme>://assistant?token=<id>`, and closes the system session.
 * - [onHandleScreenshot] is unconditionally ignored in R8.
 */
public class CrowVoiceInteractionSession(context: Context) : VoiceInteractionSession(context) {
    private var handledCurrentShow: Boolean = false
    private var awaitingAssistState: Boolean = false
    private val mainHandler = Handler(Looper.getMainLooper())

    // Android may never deliver assist data (the foreground app is slow or gone); the person
    // still gets the app, without screen text.
    private val assistTimeout = Runnable {
        if (awaitingAssistState && !handledCurrentShow) {
            deliverAndOpenApp(resolveAndroidAssistant(), snapshot = null)
        }
    }

    internal var tokenGenerator: () -> String = { UUID.randomUUID().toString() }
    internal var clock: () -> Long = System::currentTimeMillis
    internal var activityLauncher: ((Intent) -> Unit)? = null
    internal var onSessionFinished: (() -> Unit)? = null

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        handledCurrentShow = false
        val assistant = resolveAndroidAssistant()
        if (assistant == null) {
            awaitingAssistState = false
            hideAndFinish()
            return
        }
        val expectsAssist = (showFlags and SHOW_WITH_ASSIST) != 0
        if (!assistant.screenTextEnabled || !expectsAssist) {
            awaitingAssistState = false
            deliverAndOpenApp(assistant, snapshot = null)
        } else {
            awaitingAssistState = true
            mainHandler.postDelayed(assistTimeout, ASSIST_TIMEOUT_MILLIS)
        }
    }

    override fun onHandleAssist(state: AssistState) {
        // Do not call super.onHandleAssist(state): on API 29+ the platform default forwards to the
        // deprecated 3-arg overload, which would duplicate delivery.
        if (handledCurrentShow) return
        val assistant = resolveAndroidAssistant()
        if (assistant == null || !assistant.screenTextEnabled) {
            // Decision 10C: never read state.assistStructure when screen text is disabled.
            deliverAndOpenApp(assistant, snapshot = null)
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (state.count > 1 && !state.isFocused && state.index < state.count - 1) {
                return
            }
        }
        val snapshot =
            AssistStructureExtractor.extract(
                structure = state.assistStructure,
                content = state.assistContent,
                context = context,
                capturedAtMillis = clock(),
            )
        deliverAndOpenApp(assistant, snapshot)
    }

    @Deprecated("Deprecated in API 29; retained for API 26–28 devices.")
    @Suppress("DEPRECATION")
    override fun onHandleAssist(
        data: Bundle?,
        structure: AssistStructure?,
        content: AssistContent?,
    ) {
        if (handledCurrentShow) return
        val assistant = resolveAndroidAssistant()
        if (assistant == null || !assistant.screenTextEnabled) {
            // Decision 10C: never read AssistStructure when screen text is disabled.
            deliverAndOpenApp(assistant, snapshot = null)
            return
        }
        val snapshot =
            AssistStructureExtractor.extract(
                structure = structure,
                content = content,
                context = context,
                capturedAtMillis = clock(),
            )
        deliverAndOpenApp(assistant, snapshot)
    }

    override fun onHandleScreenshot(screenshot: Bitmap?) {
        // Deferred to R9+ (RAVEN-R8.md §4.3): discard raw screenshots without storing or sending.
    }

    override fun onHide() {
        awaitingAssistState = false
        mainHandler.removeCallbacks(assistTimeout)
        super.onHide()
    }

    private fun deliverAndOpenApp(assistant: AndroidAssistant?, snapshot: ScreenSnapshot?) {
        if (handledCurrentShow) return
        handledCurrentShow = true
        awaitingAssistState = false
        mainHandler.removeCallbacks(assistTimeout)

        val token = tokenGenerator()
        assistant?.deliverInvocation(AssistInvocation(token = token, snapshot = snapshot))

        val intent = buildHandoffIntent(context, assistant?.deepLinkScheme, token)
        if (intent != null) {
            launchApp(intent)
        }
        hideAndFinish()
    }

    private fun launchApp(intent: Intent) {
        val custom = activityLauncher
        if (custom != null) {
            custom(intent)
            return
        }
        val launchedViaSession =
            runCatching {
                    startAssistantActivity(intent)
                    true
                }
                .getOrDefault(false)
        if (!launchedViaSession) {
            runCatching { context.startActivity(intent) }
                .onFailure { err ->
                    SystemLog.warn(TAG, "Failed to hand off assistant session to app activity", err)
                }
        }
    }

    private fun hideAndFinish() {
        val hook = onSessionFinished
        if (hook != null) {
            hook()
            return
        }
        try {
            hide()
        } catch (_: Exception) {
            // Session may not have an attached window token in tests or after rapid dismiss.
        }
        try {
            finish()
        } catch (_: Exception) {
            // Ignore platform tear-down errors when session is already finishing.
        }
    }

    private fun resolveAndroidAssistant(): AndroidAssistant? {
        val processHost = context.applicationContext?.crowProcessHost ?: context.crowProcessHost
        return processHost?.assistant as? AndroidAssistant
    }

    internal companion object {
        private const val TAG = "CrowVoiceSession"

        /** How long [onShow] waits for assist data before opening the app without it. */
        internal const val ASSIST_TIMEOUT_MILLIS: Long = 3_000L

        internal fun buildDeepLinkUri(scheme: String, token: String): Uri =
            Uri.Builder()
                .scheme(scheme.trim())
                .authority("assistant")
                .appendQueryParameter("token", token)
                .build()

        internal fun buildHandoffIntent(
            context: Context,
            scheme: String?,
            token: String,
        ): Intent? {
            val cleanScheme = scheme?.trim()?.takeIf { it.isNotEmpty() }
            if (cleanScheme != null) {
                return Intent(Intent.ACTION_VIEW, buildDeepLinkUri(cleanScheme, token)).apply {
                    setPackage(context.packageName)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
            }
            return runCatching {
                    context.packageManager.getLaunchIntentForPackage(context.packageName)?.apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    }
                }
                .getOrNull()
        }
    }
}

/**
 * Stub Android [RecognitionService] paired with [CrowVoiceInteractionService] (`RAVEN-R8.md`
 * Decision 7).
 *
 * AOSP's `VoiceInteractionServiceInfo` rejects a `VoiceInteractionService` whose metadata XML
 * omits `android:recognitionService`. This stub satisfies that platform requirement while
 * immediately reporting [SpeechRecognizer.ERROR_CLIENT] if any caller binds it. Never declared in
 * `crow-system`'s library manifest; emitted by `CrowSystemManifestContributor` only when
 * `android.system.assistant: true` is set in `crow.jsonc`.
 */
public class CrowRecognitionService : RecognitionService() {
    override fun onStartListening(recognizerIntent: Intent?, listener: Callback?) {
        try {
            listener?.error(SpeechRecognizer.ERROR_CLIENT)
        } catch (_: Exception) {
            // Remote binder may already be dead.
        }
    }

    override fun onCancel(listener: Callback?) {}

    override fun onStopListening(listener: Callback?) {
        try {
            listener?.error(SpeechRecognizer.ERROR_CLIENT)
        } catch (_: Exception) {
            // Remote binder may already be dead.
        }
    }

    internal fun dispatchStartListeningForTest(intent: Intent?, callback: Callback?) {
        onStartListening(intent, callback)
    }

    internal fun dispatchStopListeningForTest(callback: Callback?) {
        onStopListening(callback)
    }
}

/**
 * Android implementation of [Assistant] bridging [CrowVoiceInteractionService] and
 * [CrowVoiceInteractionSession] into [ProcessHost].
 */
internal class AndroidAssistant(
    process: ProcessHost,
    private val context: Context,
    private val allowedSource: AssistantAllowedSource,
) : Assistant, AutoCloseable {
    private val lock = Any()
    private val listeners = LinkedHashSet<(AssistInvocation) -> Unit>()

    @Volatile private var closed: Boolean = process.owner.isDisposed

    @Volatile private var service: CrowVoiceInteractionService? = null

    @Volatile
    override var screenTextEnabled: Boolean = false
        set(value) {
            field = value
            service?.applyShowContext(value)
        }

    @Volatile override var deepLinkScheme: String? = null

    override val isDefaultAssistant: Read<Boolean>
        get() = allowedSource.allowed

    override fun onAssist(listener: (AssistInvocation) -> Unit): () -> Unit {
        if (closed) return {}
        synchronized(lock) {
            if (!closed) {
                listeners += listener
            }
        }
        return { synchronized(lock) { listeners -= listener } }
    }

    internal fun onServiceReady(service: CrowVoiceInteractionService) {
        if (closed) return
        this.service = service
        allowedSource.onServiceReady()
    }

    internal fun onServiceShutdown(service: CrowVoiceInteractionService) {
        if (this.service === service) this.service = null
        if (closed) return
        allowedSource.onServiceShutdown()
    }

    internal fun deliverInvocation(invocation: AssistInvocation) {
        if (closed) return
        val snapshot = synchronized(lock) { listeners.toList() }
        for (listener in snapshot) {
            listener(invocation)
        }
    }

    override fun close() {
        closed = true
        service = null
        synchronized(lock) { listeners.clear() }
    }
}
