package crow.system

import android.app.role.RoleManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.provider.Settings
import crow.runtime.ProcessHost
import crow.runtime.ProcessKey
import crow.signals.Equality
import crow.signals.Lane
import crow.signals.Read
import crow.signals.effect
import crow.signals.externalSignal
import crow.signals.flush
import crow.signals.runWithOwner
import crow.ui.node.androidContext

/**
 * [ProcessKey] attaching the single shared [AssistantAllowedSource] per [ProcessHost].
 *
 * Shared by `ProcessHost.permissions.special(SpecialAccess.AssistantRole)` and
 * `ProcessHost.assistant.isDefaultAssistant` so both expose the exact same [Read] signal instance
 * and never drift (`RAVEN-R8.md` §4.1).
 */
internal val AssistantAllowedSourceKey: ProcessKey<AssistantAllowedSource> =
    ProcessKey("crow.system.assistantAllowed")

/**
 * Shared process-scoped reactive source for whether this app currently holds Android's digital
 * assistant role (`RoleManager.isRoleHeld(RoleManager.ROLE_ASSISTANT)` on API 29+, and
 * `Settings.Secure` `"assistant"` / `"voice_interaction_service"` component match on API 26–28;
 * controllable in fakes).
 *
 * On Android:
 * - Initialized from the OS role / secure-settings check for [CrowVoiceInteractionService].
 * - Refreshes whenever [ProcessHost.isForeground] returns to `true` (user returned from Settings).
 * - Updates immediately when [CrowVoiceInteractionService] reports `onReady` or `onShutdown`.
 *
 * On non-Android hosts (`context == null`, such as `TestProcessHost`), defaults to `false` and is
 * updated directly via [set] by [FakePermissions] and [FakeAssistant].
 */
internal class AssistantAllowedSource(
    process: ProcessHost,
    private val context: Context?,
    private val sdkInt: Int = Build.VERSION.SDK_INT,
) : AutoCloseable {
    @Volatile private var closed: Boolean = process.owner.isDisposed

    private val allowedSignal =
        externalSignal(
            initial = if (context != null) queryAndroidAllowed(context, sdkInt) else false,
            equality = Equality.Structural,
            lane = Lane.Immediate,
        )

    /** Reactive signal for whether this app currently holds Android's digital assistant role. */
    internal val allowed: Read<Boolean>
        get() = allowedSignal

    init {
        val ctx = context
        if (ctx != null && !closed) {
            var lastForeground = process.isForeground.peek()
            runWithOwner(process.owner) {
                effect({ process.isForeground.value }) { fg, _ ->
                    val wasForeground = lastForeground
                    lastForeground = fg
                    if (fg && !wasForeground) {
                        refresh()
                    }
                }
            }
        }
    }

    /**
     * Re-queries Android's digital assistant role state and updates [allowed]. No-ops on
     * non-Android hosts or after [close].
     */
    internal fun refresh(flushAfter: Boolean = false): Boolean {
        val ctx = context ?: return allowedSignal.peek()
        if (closed) return allowedSignal.peek()
        val next = queryAndroidAllowed(ctx, sdkInt)
        if (allowedSignal.peek() != next) {
            allowedSignal.value = next
            if (flushAfter) flush()
        }
        return next
    }

    /** Called by [AndroidAssistant] when [CrowVoiceInteractionService.onReady] fires. */
    internal fun onServiceReady(flushAfter: Boolean = true) {
        if (closed) return
        if (!allowedSignal.peek()) {
            allowedSignal.value = true
            if (flushAfter) flush()
        }
    }

    /**
     * Called by [AndroidAssistant] when [CrowVoiceInteractionService.onShutdown] fires; reconciles
     * against the OS role state.
     */
    internal fun onServiceShutdown(flushAfter: Boolean = true) {
        if (closed) return
        val ctx = context
        val next = if (ctx != null) queryAndroidAllowed(ctx, sdkInt) else false
        if (allowedSignal.peek() != next) {
            allowedSignal.value = next
            if (flushAfter) flush()
        }
    }

    /** Directly sets [allowed] (used by [FakePermissions] and [FakeAssistant]). */
    internal fun set(allowed: Boolean) {
        if (closed) return
        if (allowedSignal.peek() != allowed) {
            allowedSignal.value = allowed
        }
    }

    override fun close() {
        closed = true
    }

    internal companion object {
        /** `Settings.Secure` key naming the active assistant component on API 26–28. */
        internal const val SECURE_ASSISTANT: String = "assistant"

        /** `Settings.Secure` key naming the active voice interaction service on API 26–28. */
        internal const val SECURE_VOICE_INTERACTION_SERVICE: String = "voice_interaction_service"

        internal fun serviceComponent(packageName: String): ComponentName =
            ComponentName(packageName, CrowVoiceInteractionService::class.java.name)

        internal fun queryAndroidAllowed(
            context: Context,
            sdkInt: Int = Build.VERSION.SDK_INT,
        ): Boolean {
            if (sdkInt >= Build.VERSION_CODES.Q) {
                val roleManager =
                    runCatching { context.getSystemService(RoleManager::class.java) }.getOrNull()
                if (roleManager != null) {
                    val held =
                        runCatching { roleManager.isRoleHeld(RoleManager.ROLE_ASSISTANT) }
                            .getOrNull()
                    if (held != null) return held
                }
            }
            return isConfiguredInSecureSettings(context, serviceComponent(context.packageName))
        }

        internal fun isConfiguredInSecureSettings(
            context: Context,
            component: ComponentName,
        ): Boolean {
            for (key in listOf(SECURE_ASSISTANT, SECURE_VOICE_INTERACTION_SERVICE)) {
                val raw =
                    runCatching { Settings.Secure.getString(context.contentResolver, key) }
                        .getOrNull()
                if (raw.isNullOrBlank()) continue
                if (ComponentName.unflattenFromString(raw.trim()) == component) {
                    return true
                }
            }
            return false
        }
    }
}

/**
 * Returns the shared [AssistantAllowedSource] for this [ProcessHost], creating it lazily via
 * [AssistantAllowedSourceKey].
 */
internal val ProcessHost.assistantAllowedSource: AssistantAllowedSource
    get() =
        getOrPut(AssistantAllowedSourceKey) {
            val ctx = runCatching { androidContext }.getOrNull()
            AssistantAllowedSource(this, ctx)
        }
