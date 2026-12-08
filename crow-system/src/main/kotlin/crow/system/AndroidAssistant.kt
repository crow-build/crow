package crow.system

import android.app.assist.AssistContent
import android.app.assist.AssistStructure
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import crow.runtime.ProcessHost
import crow.signals.Read
import crow.signals.effect
import crow.signals.root
import crow.signals.runWithOwner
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
 * - Waits for the session window to become visible and focused (bounded by
 *   `WINDOW_READY_TIMEOUT_MILLIS`) before launching the handoff `Intent`, and keeps the session
 *   alive until `ProcessHost.isForeground` flips `true` so AOSP Background Activity Launch (BAL)
 *   recognizes the active visible session window and never races `finish()` against `doShow()`.
 * - When [Assistant.screenTextEnabled] is `false` (default, Decision 10C), `AssistStructure` is
 *   **never read**; [onShow] marks assist capture resolved with `snapshot = null` immediately so
 *   any subsequent [onHandleAssist] returns without inspecting `AssistStructure`.
 * - When [Assistant.screenTextEnabled] is `true`, waits for [onHandleAssist] (bounded by
 *   `ASSIST_TIMEOUT_MILLIS`), extracts bounded non-password screen text via
 *   [AssistStructureExtractor], reports the [AssistInvocation] synchronously right before launching
 *   `<scheme>://assistant?token=<id>`, and closes once the app foregrounds.
 * - If an OEM (such as Xiaomi MIUI/HyperOS with `MIUIOP(10021)` disabled by default) blocks the
 *   automatic background activity launch so the app does not foreground within
 *   `LAUNCH_VERIFY_TIMEOUT_MILLIS`, displays a lightweight native fallback card inside the
 *   session's own window offering **Open** and **Allow instant open** actions (and manual guidance
 *   if the OEM blocks those launches too).
 * - [onHandleScreenshot] is unconditionally ignored in R8.
 */
public class CrowVoiceInteractionSession(context: Context) : VoiceInteractionSession(context) {
    internal enum class SessionState {
        Idle,
        CollectingAssist,
        WaitingForWindow,
        Launching,
        FallbackPrompt,
        VerifyingFallbackOpenApp,
        FallbackManualGuidance,
        PendingFinish,
        Finishing,
        Destroyed,
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingRunnables = ArrayList<Runnable>()

    internal var currentState: SessionState = SessionState.Idle
        private set

    private var showGeneration: Int = 0
    private var assistResolved: Boolean = false
    private var windowReady: Boolean = false
    private var launchDispatched: Boolean = false
    private var pendingSnapshot: ScreenSnapshot? = null
    private var pendingIntent: Intent? = null

    private var foregroundObserverDispose: (() -> Unit)? = null
    private var windowAttachView: View? = null
    private var windowAttachListener: View.OnAttachStateChangeListener? = null
    private var windowFocusView: View? = null
    private var windowFocusListener: ViewTreeObserver.OnWindowFocusChangeListener? = null

    private var rootContainer: FrameLayout? = null
    private var cardContainer: LinearLayout? = null
    private var titleView: TextView? = null
    private var bodyView: TextView? = null
    private var primaryButton: TextView? = null
    private var secondaryButton: TextView? = null

    internal val fallbackBackdropView: View?
        get() = rootContainer

    internal val fallbackCardView: View?
        get() = cardContainer

    internal val fallbackTitleView: TextView?
        get() = titleView

    internal val fallbackBodyView: TextView?
        get() = bodyView

    internal val fallbackPrimaryButton: TextView?
        get() = primaryButton

    internal val fallbackSecondaryButton: TextView?
        get() = secondaryButton

    internal var tokenGenerator: () -> String = { UUID.randomUUID().toString() }
    internal var clock: () -> Long = System::currentTimeMillis
    internal var activityLauncher: ((Intent) -> Unit)? = null
    internal var settingsLauncher: ((Intent) -> Boolean)? = null
    internal var onSessionFinished: (() -> Unit)? = null
    internal var isMiuiDevice: () -> Boolean = ::defaultIsMiuiDevice
    internal var decorViewProvider: () -> View? = {
        runCatching { window?.window?.decorView }.getOrNull()
    }

    override fun onCreateContentView(): View = ensureFallbackViews()

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        if (currentState == SessionState.Destroyed) return
        val gen = ++showGeneration
        resetTransientState()

        val assistant = resolveAndroidAssistant()
        if (assistant == null) {
            currentState = SessionState.PendingFinish
            postMain(gen) { hideAndFinish() }
            return
        }

        windowReady = false
        launchDispatched = false

        val expectsAssist = (showFlags and SHOW_WITH_ASSIST) != 0
        if (!assistant.screenTextEnabled || !expectsAssist) {
            // Decision 10C: mark assist resolved synchronously so a late onHandleAssist never
            // touches AssistStructure while waiting for the session window to become visible.
            assistResolved = true
            pendingSnapshot = null
            currentState = SessionState.WaitingForWindow
        } else {
            assistResolved = false
            pendingSnapshot = null
            currentState = SessionState.CollectingAssist
            // Android may never deliver assist data (the foreground app is slow or gone); the
            // person still gets the app, without screen text.
            postMainDelayed(gen, ASSIST_TIMEOUT_MILLIS) {
                if (!assistResolved) {
                    resolveAssist(gen, snapshot = null)
                }
            }
        }

        // Wait until VoiceInteractionSession.doShow() finishes calling showWindow(), then await
        // window focus + first draw (capped by WINDOW_READY_TIMEOUT_MILLIS).
        postMain(gen) { observeWindowReadyAfterShow(gen) }
        postMainDelayed(gen, WINDOW_READY_TIMEOUT_MILLIS) { markWindowReady(gen) }
    }

    private fun observeWindowReadyAfterShow(gen: Int) {
        if (
            gen != showGeneration ||
                windowReady ||
                currentState == SessionState.Idle ||
                currentState == SessionState.PendingFinish ||
                currentState == SessionState.Finishing ||
                currentState == SessionState.Destroyed
        ) {
            return
        }
        val decor = decorViewProvider()
        if (decor == null) {
            markWindowReady(gen)
            return
        }
        if (decor.isAttachedToWindow) {
            awaitWindowFocusAndDraw(decor, gen)
            return
        }
        detachWindowListeners()
        val attachListener =
            object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    if (gen != showGeneration || windowReady) return
                    detachAttachListener()
                    awaitWindowFocusAndDraw(v, gen)
                }

                override fun onViewDetachedFromWindow(v: View) = Unit
            }
        windowAttachView = decor
        windowAttachListener = attachListener
        decor.addOnAttachStateChangeListener(attachListener)
    }

    override fun onHandleAssist(state: AssistState) {
        // Do not call super.onHandleAssist(state): on API 29+ the platform default forwards to the
        // deprecated 3-arg overload, which would duplicate delivery.
        if (assistResolved) return
        val gen = ensureGenerationForAssist() ?: return
        val assistant = resolveAndroidAssistant()
        if (assistant == null || !assistant.screenTextEnabled) {
            // Decision 10C: never read state.assistStructure when screen text is disabled.
            resolveAssist(gen, snapshot = null)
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
        resolveAssist(gen, snapshot)
    }

    @Deprecated("Deprecated in API 29; retained for API 26–28 devices.")
    @Suppress("DEPRECATION")
    override fun onHandleAssist(
        data: Bundle?,
        structure: AssistStructure?,
        content: AssistContent?,
    ) {
        if (assistResolved) return
        val gen = ensureGenerationForAssist() ?: return
        val assistant = resolveAndroidAssistant()
        if (assistant == null || !assistant.screenTextEnabled) {
            // Decision 10C: never read AssistStructure when screen text is disabled.
            resolveAssist(gen, snapshot = null)
            return
        }
        val snapshot =
            AssistStructureExtractor.extract(
                structure = structure,
                content = content,
                context = context,
                capturedAtMillis = clock(),
            )
        resolveAssist(gen, snapshot)
    }

    override fun onHandleScreenshot(screenshot: Bitmap?) {
        // Deferred to R9+ (RAVEN-R8.md §4.3): discard raw screenshots without storing or sending.
    }

    override fun onBackPressed() {
        hideAndFinish()
    }

    override fun onHide() {
        showGeneration++
        resetTransientState()
        // Preserve Finishing so a synchronous hide() -> onHide() callback cannot clear
        // hideAndFinish()'s re-entrancy guard before finish() executes, and preserve Destroyed.
        if (currentState != SessionState.Finishing && currentState != SessionState.Destroyed) {
            currentState = SessionState.Idle
        }
        super.onHide()
    }

    override fun onDestroy() {
        showGeneration++
        resetTransientState()
        clearFallbackViews()
        currentState = SessionState.Destroyed
        super.onDestroy()
    }

    private fun ensureGenerationForAssist(): Int? {
        if (currentState == SessionState.CollectingAssist) return showGeneration
        // Allow direct onHandleAssist only on an untouched session (before any onShow/onHide/
        // hideAndFinish/onDestroy). Late assist callbacks arriving after dismissal or completion
        // are ignored so they can never resurrect a closed session.
        if (currentState == SessionState.Idle && showGeneration == 0) {
            val gen = ++showGeneration
            resetTransientState()
            windowReady = false
            launchDispatched = false
            currentState = SessionState.CollectingAssist
            postMainDelayed(gen, WINDOW_READY_TIMEOUT_MILLIS) { markWindowReady(gen) }
            return gen
        }
        return null
    }

    private fun awaitWindowFocusAndDraw(decor: View, gen: Int) {
        fun postAfterDraw() {
            decor.postOnAnimation {
                if (gen != showGeneration || windowReady) return@postOnAnimation
                decor.post { markWindowReady(gen) }
            }
        }
        if (decor.hasWindowFocus()) {
            postAfterDraw()
            return
        }
        val vto = decor.viewTreeObserver
        if (!vto.isAlive) {
            decor.post { markWindowReady(gen) }
            return
        }
        detachFocusListener()
        val listener =
            ViewTreeObserver.OnWindowFocusChangeListener { focused ->
                if (!focused || gen != showGeneration || windowReady) {
                    return@OnWindowFocusChangeListener
                }
                detachFocusListener()
                postAfterDraw()
            }
        windowFocusView = decor
        windowFocusListener = listener
        vto.addOnWindowFocusChangeListener(listener)
    }

    private fun resolveAssist(gen: Int, snapshot: ScreenSnapshot?) {
        if (gen != showGeneration || assistResolved) return
        assistResolved = true
        pendingSnapshot = snapshot
        if (windowReady) {
            deliverAndLaunch(gen)
        } else {
            currentState = SessionState.WaitingForWindow
        }
    }

    private fun markWindowReady(gen: Int) {
        if (
            gen != showGeneration ||
                windowReady ||
                currentState == SessionState.Idle ||
                currentState == SessionState.PendingFinish ||
                currentState == SessionState.Finishing ||
                currentState == SessionState.Destroyed
        ) {
            return
        }
        windowReady = true
        detachWindowListeners()
        if (assistResolved) {
            deliverAndLaunch(gen)
        }
    }

    private fun deliverAndLaunch(gen: Int) {
        if (gen != showGeneration || launchDispatched) return
        launchDispatched = true
        cancelPendingRunnables()

        val assistant = resolveAndroidAssistant()
        val process = resolveProcessHost()
        val token = tokenGenerator()
        val snapshot = pendingSnapshot
        pendingSnapshot = null
        assistant?.deliverInvocation(AssistInvocation(token = token, snapshot = snapshot))

        val intent = buildHandoffIntent(context, assistant?.deepLinkScheme, token)
        pendingIntent = intent
        if (intent == null) {
            currentState = SessionState.PendingFinish
            postMain(gen) { hideAndFinish() }
            return
        }

        val alreadyForeground = process?.isForeground?.peek() == true
        if (alreadyForeground) {
            launchApp(intent)
            currentState = SessionState.PendingFinish
            postMain(gen) { hideAndFinish() }
            return
        }

        currentState = SessionState.Launching
        observeForeground(process, gen)
        launchApp(intent)
        if (currentState != SessionState.Launching || gen != showGeneration) return

        postMainDelayed(gen, LAUNCH_VERIFY_TIMEOUT_MILLIS) {
            if (currentState == SessionState.Launching) {
                showFallbackPrompt(gen)
            }
        }
    }

    private fun observeForeground(process: ProcessHost?, gen: Int) {
        disposeForegroundObserver()
        if (process == null || process.owner.isDisposed) return
        runWithOwner(process.owner) {
            foregroundObserverDispose =
                root { dispose ->
                    effect({ process.isForeground.value }) { fg, _ ->
                        if (fg && gen == showGeneration) {
                            onAppForegrounded()
                        }
                    }
                    dispose
                }
        }
    }

    private fun onAppForegrounded() {
        if (
            currentState == SessionState.Launching ||
                currentState == SessionState.FallbackPrompt ||
                currentState == SessionState.VerifyingFallbackOpenApp ||
                currentState == SessionState.FallbackManualGuidance
        ) {
            hideAndFinish()
        }
    }

    private fun showFallbackPrompt(gen: Int) {
        if (gen != showGeneration || currentState != SessionState.Launching) return
        cancelPendingRunnables()
        currentState = SessionState.FallbackPrompt

        ensureFallbackViews()
        val appLabel = resolveOwnAppLabel()
        applyFallbackTheme(showScrim = true)

        rootContainer?.apply {
            isClickable = true
            contentDescription = "Dismiss assistant overlay"
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            setOnClickListener { hideAndFinish() }
        }
        cardContainer?.visibility = View.VISIBLE
        titleView?.text = "Open $appLabel"
        bodyView?.text = "Your device blocked opening $appLabel automatically."

        primaryButton?.apply {
            text = "Open $appLabel"
            contentDescription = "Open $appLabel"
            visibility = View.VISIBLE
            setOnClickListener { onFallbackOpenAppClicked(gen) }
        }
        secondaryButton?.apply {
            text = "Allow instant open"
            contentDescription = "Allow instant open"
            visibility = View.VISIBLE
            setOnClickListener { onFallbackOpenSettingsClicked(gen) }
        }

        postMainDelayed(gen, FALLBACK_AUTO_DISMISS_MILLIS) { hideAndFinish() }
    }

    private fun onFallbackOpenAppClicked(gen: Int) {
        if (gen != showGeneration || currentState != SessionState.FallbackPrompt) return
        val intent = pendingIntent
        if (intent == null) {
            hideAndFinish()
            return
        }
        cancelPendingRunnables()
        currentState = SessionState.VerifyingFallbackOpenApp
        if (foregroundObserverDispose == null) {
            observeForeground(resolveProcessHost(), gen)
        }
        launchFromFallbackButton(intent)
        if (currentState != SessionState.VerifyingFallbackOpenApp || gen != showGeneration) return
        postMainDelayed(gen, LAUNCH_VERIFY_TIMEOUT_MILLIS) {
            if (currentState == SessionState.VerifyingFallbackOpenApp) {
                showFallbackManualGuidance(gen)
            }
        }
    }

    private fun onFallbackOpenSettingsClicked(gen: Int) {
        if (gen != showGeneration || currentState != SessionState.FallbackPrompt) return
        cancelPendingRunnables()

        // TYPE_VOICE_INTERACTION sits above TYPE_APPLICATION windows, so once a Settings Activity
        // dispatches cleanly we finish immediately to reveal it rather than staying layered over
        // Settings. Only show manual guidance when no settings intent could be dispatched.
        if (openPermissionSettings()) {
            hideAndFinish()
        } else {
            showFallbackManualGuidance(gen)
        }
    }

    private fun showFallbackManualGuidance(gen: Int) {
        if (
            gen != showGeneration ||
                (currentState != SessionState.FallbackPrompt &&
                    currentState != SessionState.VerifyingFallbackOpenApp)
        ) {
            return
        }
        cancelPendingRunnables()
        detachWindowListeners()
        currentState = SessionState.FallbackManualGuidance

        ensureFallbackViews()
        val appLabel = resolveOwnAppLabel()
        applyFallbackTheme(showScrim = true)

        rootContainer?.apply {
            isClickable = true
            contentDescription = "Dismiss assistant overlay"
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            setOnClickListener { hideAndFinish() }
        }
        cardContainer?.visibility = View.VISIBLE
        titleView?.text = "Allow $appLabel to open"
        bodyView?.text =
            if (isMiuiDevice()) {
                "MIUI blocked opening $appLabel from the assistant. Go to Settings → Apps → " +
                    "Manage apps → $appLabel → Other permissions → enable " +
                    "\"Display pop-up windows while running in the background\"."
            } else {
                "Your device blocked opening $appLabel from the assistant. Open $appLabel " +
                    "directly, or allow background pop-up permissions in App info."
            }

        primaryButton?.apply {
            text = "Got it"
            contentDescription = "Got it"
            visibility = View.VISIBLE
            setOnClickListener { hideAndFinish() }
        }
        secondaryButton?.apply {
            visibility = View.GONE
            setOnClickListener(null)
        }

        postMainDelayed(gen, FALLBACK_AUTO_DISMISS_MILLIS) { hideAndFinish() }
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

    private fun launchFromFallbackButton(intent: Intent) {
        val custom = activityLauncher
        if (custom != null) {
            custom(intent)
            return
        }
        // Prefer context.startActivity from an explicit user tap inside the focused session window
        // so ActivityTaskManager receives the real callingPid (unlike startAssistantActivity, which
        // passes caller = null / pid = -1), falling back to startAssistantActivity on exception.
        val launchedDirectly =
            runCatching {
                    context.startActivity(intent)
                    true
                }
                .getOrDefault(false)
        if (!launchedDirectly) {
            runCatching { startAssistantActivity(intent) }
                .onFailure { err ->
                    SystemLog.warn(TAG, "Failed to open app from assistant fallback card", err)
                }
        }
    }

    private fun openPermissionSettings(): Boolean {
        val candidates = buildPermissionSettingsIntents(context, isMiuiDevice())
        for (candidate in candidates) {
            val custom = settingsLauncher
            val started =
                if (custom != null) {
                    runCatching { custom(candidate) }.getOrDefault(false)
                } else {
                    runCatching {
                            context.startActivity(candidate)
                            true
                        }
                        .getOrDefault(false)
                }
            if (started) return true
        }
        return false
    }

    private fun hideAndFinish() {
        if (currentState == SessionState.Finishing || currentState == SessionState.Destroyed) return
        currentState = SessionState.Finishing
        showGeneration++
        resetTransientState()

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

    private fun resetTransientState() {
        cancelPendingRunnables()
        detachWindowListeners()
        disposeForegroundObserver()
        assistResolved = false
        windowReady = false
        launchDispatched = false
        pendingSnapshot = null
        pendingIntent = null
        hideFallbackCard()
    }

    private fun hideFallbackCard() {
        rootContainer?.apply {
            setBackgroundColor(Color.TRANSPARENT)
            isClickable = false
            contentDescription = null
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            setOnClickListener(null)
        }
        cardContainer?.visibility = View.GONE
        primaryButton?.setOnClickListener(null)
        secondaryButton?.setOnClickListener(null)
    }

    private fun disposeForegroundObserver() {
        val dispose = foregroundObserverDispose
        foregroundObserverDispose = null
        dispose?.invoke()
    }

    private fun detachWindowListeners() {
        detachAttachListener()
        detachFocusListener()
    }

    private fun detachAttachListener() {
        val view = windowAttachView
        val listener = windowAttachListener
        windowAttachView = null
        windowAttachListener = null
        if (view != null && listener != null) {
            view.removeOnAttachStateChangeListener(listener)
        }
    }

    private fun detachFocusListener() {
        val view = windowFocusView
        val listener = windowFocusListener
        windowFocusView = null
        windowFocusListener = null
        if (view != null && listener != null) {
            val vto = view.viewTreeObserver
            if (vto.isAlive) {
                vto.removeOnWindowFocusChangeListener(listener)
            }
        }
    }

    private fun postMain(gen: Int, block: () -> Unit) {
        val runnable =
            object : Runnable {
                override fun run() {
                    pendingRunnables.remove(this)
                    if (gen != showGeneration) return
                    block()
                }
            }
        pendingRunnables += runnable
        mainHandler.post(runnable)
    }

    private fun postMainDelayed(gen: Int, delayMillis: Long, block: () -> Unit) {
        val runnable =
            object : Runnable {
                override fun run() {
                    pendingRunnables.remove(this)
                    if (gen != showGeneration) return
                    block()
                }
            }
        pendingRunnables += runnable
        mainHandler.postDelayed(runnable, delayMillis)
    }

    private fun cancelPendingRunnables() {
        for (i in pendingRunnables.indices) {
            mainHandler.removeCallbacks(pendingRunnables[i])
        }
        pendingRunnables.clear()
    }

    private fun ensureFallbackViews(): View {
        rootContainer?.let { return it }

        val horizontalPadding = dp(16)
        val baseBottomPadding = dp(16)

        val root =
            FrameLayout(context).apply {
                layoutParams =
                    ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                setBackgroundColor(Color.TRANSPARENT)
                setPadding(horizontalPadding, 0, horizontalPadding, baseBottomPadding)
                isClickable = false
                contentDescription = null
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                setOnApplyWindowInsetsListener { view, insets ->
                    val (leftInset, rightInset, bottomInset) = extractSystemInsets(insets)
                    view.setPadding(
                        horizontalPadding + leftInset,
                        0,
                        horizontalPadding + rightInset,
                        baseBottomPadding + bottomInset,
                    )
                    insets
                }
            }

        val card =
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams =
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
                    )
                val pad = dp(20)
                setPadding(pad, pad, pad, pad)
                elevation = dp(12).toFloat()
                // Absorbs backdrop touches without being announced as a clickable container by
                // TalkBack (its child title, body, and action buttons stay accessible).
                isClickable = true
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                visibility = View.GONE
            }

        val title =
            TextView(context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                setTypeface(Typeface.DEFAULT, Typeface.BOLD)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    isAccessibilityHeading = true
                }
                layoutParams =
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    )
            }

        val body =
            TextView(context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setLineSpacing(0f, 1.25f)
                layoutParams =
                    LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        )
                        .apply { topMargin = dp(8) }
            }

        val primary =
            createActionPill(topMarginDp = 18).apply {
                setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            }

        val secondary = createActionPill(topMarginDp = 10)

        card.addView(title)
        card.addView(body)
        card.addView(primary)
        card.addView(secondary)
        root.addView(card)

        rootContainer = root
        cardContainer = card
        titleView = title
        bodyView = body
        primaryButton = primary
        secondaryButton = secondary
        applyFallbackTheme(showScrim = false)
        return root
    }

    private fun createActionPill(topMarginDp: Int): TextView =
        TextView(context).apply {
            gravity = Gravity.CENTER
            minHeight = dp(48)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            isClickable = true
            isFocusable = true
            accessibilityDelegate =
                object : View.AccessibilityDelegate() {
                    override fun onInitializeAccessibilityNodeInfo(
                        host: View,
                        info: AccessibilityNodeInfo,
                    ) {
                        super.onInitializeAccessibilityNodeInfo(host, info)
                        info.className = Button::class.java.name
                    }
                }
            layoutParams =
                LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    )
                    .apply { topMargin = dp(topMarginDp) }
        }

    private fun applyFallbackTheme(showScrim: Boolean) {
        val isDark =
            (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
        val scrimColor =
            if (!showScrim) {
                Color.TRANSPARENT
            } else if (isDark) {
                0x66000000
            } else {
                0x4D000000
            }
        val cardFill = if (isDark) 0xFF18181B.toInt() else 0xFFFFFFFF.toInt()
        val cardBorder = if (isDark) 0x26FFFFFF else 0x1A000000
        val titleColor = if (isDark) 0xFFFAFAFA.toInt() else 0xFF09090B.toInt()
        val bodyColor = if (isDark) 0xFFA1A1AA.toInt() else 0xFF52525B.toInt()
        val primaryFill = if (isDark) 0xFFFAFAFA.toInt() else 0xFF18181B.toInt()
        val primaryText = if (isDark) 0xFF09090B.toInt() else 0xFFFAFAFA.toInt()
        val primaryRipple = if (isDark) 0x33000000 else 0x33FFFFFF
        val secondaryFill = if (isDark) 0xFF27272A.toInt() else 0xFFF4F4F5.toInt()
        val secondaryText = if (isDark) 0xFFFAFAFA.toInt() else 0xFF18181B.toInt()
        val secondaryRipple = if (isDark) 0x33FFFFFF else 0x1F000000

        rootContainer?.setBackgroundColor(scrimColor)
        cardContainer?.background =
            GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(20).toFloat()
                setColor(cardFill)
                setStroke(dp(1), cardBorder)
            }
        titleView?.setTextColor(titleColor)
        bodyView?.setTextColor(bodyColor)
        primaryButton?.apply {
            setTextColor(primaryText)
            background =
                RippleDrawable(
                    ColorStateList.valueOf(primaryRipple),
                    GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(12).toFloat()
                        setColor(primaryFill)
                    },
                    null,
                )
        }
        secondaryButton?.apply {
            setTextColor(secondaryText)
            background =
                RippleDrawable(
                    ColorStateList.valueOf(secondaryRipple),
                    GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(12).toFloat()
                        setColor(secondaryFill)
                        setStroke(dp(1), cardBorder)
                    },
                    null,
                )
        }
    }

    private fun clearFallbackViews() {
        rootContainer?.setOnClickListener(null)
        rootContainer?.setOnApplyWindowInsetsListener(null)
        primaryButton?.setOnClickListener(null)
        secondaryButton?.setOnClickListener(null)
        rootContainer = null
        cardContainer = null
        titleView = null
        bodyView = null
        primaryButton = null
        secondaryButton = null
    }

    private fun resolveOwnAppLabel(): String =
        AssistStructureExtractor.resolveAppLabel(context, context.packageName)

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP,
                value.toFloat(),
                context.resources.displayMetrics,
            )
            .toInt()
            .coerceAtLeast(1)

    @Suppress("DEPRECATION")
    private fun extractSystemInsets(insets: WindowInsets): Triple<Int, Int, Int> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bars =
                insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
                )
            Triple(bars.left, bars.right, bars.bottom)
        } else {
            Triple(
                insets.systemWindowInsetLeft,
                insets.systemWindowInsetRight,
                insets.systemWindowInsetBottom,
            )
        }

    private fun resolveProcessHost(): ProcessHost? =
        context.applicationContext?.crowProcessHost ?: context.crowProcessHost

    private fun resolveAndroidAssistant(): AndroidAssistant? =
        resolveProcessHost()?.assistant as? AndroidAssistant

    internal companion object {
        private const val TAG = "CrowVoiceSession"

        /** How long [onShow] waits for assist data before opening the app without it. */
        internal const val ASSIST_TIMEOUT_MILLIS: Long = 3_000L

        /**
         * Maximum wait for `VoiceInteractionSession`'s window to draw and gain input focus after
         * [onShow] before dispatching the handoff `Intent`.
         */
        internal const val WINDOW_READY_TIMEOUT_MILLIS: Long = 300L

        /**
         * How long the session waits after dispatching the handoff `Intent` (automatically or from
         * the fallback card's **Open** button) for `ProcessHost.isForeground` to become `true`
         * before escalating to the fallback card / manual OEM guidance.
         *
         * Sized above cold Activity startup latency on mid-range hardware (~430 ms measured on a
         * Snapdragon 695) so slow cold starts never flash the fallback card prematurely, while an
         * OEM-blocked launch still surfaces guidance in under a second.
         */
        internal const val LAUNCH_VERIFY_TIMEOUT_MILLIS: Long = 900L

        /** Auto-dismiss timeout for the fallback card (< 60 s `AndroidAssistantRelay` TTL). */
        internal const val FALLBACK_AUTO_DISMISS_MILLIS: Long = 30_000L

        internal const val MIUI_PERM_EDITOR_ACTION: String = "miui.intent.action.APP_PERM_EDITOR"
        internal const val MIUI_SECURITY_CENTER_PACKAGE: String = "com.miui.securitycenter"
        internal const val MIUI_EXTRA_PKGNAME: String = "extra_pkgname"

        internal fun defaultIsMiuiDevice(): Boolean =
            Build.MANUFACTURER.equals("Xiaomi", ignoreCase = true) ||
                Build.BRAND.equals("Xiaomi", ignoreCase = true) ||
                Build.BRAND.equals("Redmi", ignoreCase = true) ||
                Build.BRAND.equals("POCO", ignoreCase = true)

        internal fun buildPermissionSettingsIntents(
            context: Context,
            isMiui: Boolean,
        ): List<Intent> {
            val result = ArrayList<Intent>(2)
            if (isMiui) {
                result +=
                    Intent(MIUI_PERM_EDITOR_ACTION).apply {
                        setPackage(MIUI_SECURITY_CENTER_PACKAGE)
                        putExtra(MIUI_EXTRA_PKGNAME, context.packageName)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
            }
            result +=
                Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", context.packageName, null),
                    )
                    .apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            return result
        }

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
