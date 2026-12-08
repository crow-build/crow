package crow.system

import crow.runtime.ProcessHost
import crow.runtime.ProcessKey
import crow.signals.Read
import crow.ui.node.androidContext

/**
 * Immutable snapshot of visible screen text extracted from Android's `AssistStructure` and
 * `AssistContent` when the person invokes the digital assistant (`RAVEN-R8.md` §4.3, §11).
 *
 * Extraction only runs when [Assistant.screenTextEnabled] is `true` (default `false`, Decision
 * 10C). Password inputs, sensitive autofill hints, and `FLAG_SECURE` windows are excluded.
 * [appLabel] is capped at [MAX_APP_LABEL_LENGTH] characters (Decision 6), and [text] is capped at
 * [MAX_TEXT_BYTES] UTF-8 bytes across at most [MAX_NODES] visited nodes.
 *
 * @property packageName Package name of the foreground app whose window was inspected.
 * @property appLabel Human-readable app label resolved from `PackageManager` (falling back to
 *   [packageName]), capped at [MAX_APP_LABEL_LENGTH] characters.
 * @property webUri Optional URL reported by `AssistContent.webUri` with query, fragment, and
 *   embedded credentials stripped.
 * @property text Flattened visible screen text, capped at [MAX_TEXT_BYTES] UTF-8 bytes.
 * @property capturedAtMillis Epoch timestamp in milliseconds when extraction ran.
 */
public data class ScreenSnapshot(
    public val packageName: String,
    public val appLabel: String,
    public val webUri: String? = null,
    public val text: String,
    public val capturedAtMillis: Long,
) {
    public companion object {
        /**
         * Maximum character length of [appLabel] (`RAVEN-R8.md` Decision 6). Caps developer-written
         * app labels before they cross out of `crow-system`.
         */
        public const val MAX_APP_LABEL_LENGTH: Int = 50

        /** Maximum UTF-8 byte length of extracted [text] (`RAVEN-R8.md` §4.3). */
        public const val MAX_TEXT_BYTES: Int = 16 * 1024

        /** Maximum number of `AssistStructure.ViewNode`s visited per capture (`RAVEN-R8.md` §4.3). */
        public const val MAX_NODES: Int = 200
    }
}

/**
 * One invocation of the Android digital assistant (`RAVEN-R8.md` §4.2–4.3).
 *
 * @property token Random single-use identifier passed in the `<scheme>://assistant?token=<token>`
 *   deep link that opens the app's main Activity.
 * @property snapshot Extracted visible screen text when [Assistant.screenTextEnabled] is `true` and
 *   the foreground window exposed a non-empty, non-secure `AssistStructure`; `null` otherwise.
 */
public data class AssistInvocation(
    public val token: String,
    public val snapshot: ScreenSnapshot? = null,
)

/**
 * Process-scoped bridge to Android's digital assistant role (`VoiceInteractionService` /
 * `VoiceInteractionSession`, `RAVEN-R8.md` §4, §11).
 *
 * Opt-in only (`SYSTEM.md` Principle 3): apps must set `"android": { "system": { "assistant": true
 * } }` in `crow.jsonc` and guide the person to select the app as the digital assistant
 * (`ProcessHost.permissions.openSettings(SpecialAccess.AssistantRole)`). Apps that do not enable
 * the flag declare zero assistant services or XML metadata in their manifest.
 *
 * Screen text extraction is **off by default** ([screenTextEnabled] = `false`, Decision 10C). While
 * off, [CrowVoiceInteractionSession] never inspects `AssistStructure` and [AssistInvocation.snapshot]
 * is always `null`. Screenshots (`onHandleScreenshot`) are ignored.
 */
public interface Assistant {
    /**
     * Reactive signal of whether this app currently holds Android's digital assistant role.
     *
     * Shares the exact same [Read] instance as
     * `ProcessHost.permissions.special(SpecialAccess.AssistantRole)` so permission checks and
     * assistant state never drift.
     */
    public val isDefaultAssistant: Read<Boolean>

    /**
     * Controls whether [CrowVoiceInteractionSession] reads Android's `AssistStructure` when
     * invoked. Defaults to `false` (`RAVEN-R8.md` Decision 10C).
     *
     * While `false`, `AssistStructure` is never read and [AssistInvocation.snapshot] is always
     * `null`.
     */
    public var screenTextEnabled: Boolean

    /**
     * Optional custom URI scheme (for example, `"raven"`) used to build
     * `<scheme>://assistant?token=<id>` when [CrowVoiceInteractionSession] hands off to the app's
     * main Activity. When `null` or blank, the session falls back to the app's launcher intent.
     */
    public var deepLinkScheme: String?

    /**
     * Registers [listener] to be called synchronously on the main thread when the assistant is
     * invoked, right before the session launches the `<scheme>://assistant?token=<id>` deep link.
     *
     * Keep listeners fast (for example, filtering and buffering the snapshot in memory under
     * [AssistInvocation.token]). Returns an idempotent unsubscribe function.
     */
    public fun onAssist(listener: (AssistInvocation) -> Unit): () -> Unit
}

/**
 * [ProcessKey] attaching a single [Assistant] per [ProcessHost].
 *
 * Tests using `TestProcessHost` can pre-install a configured [FakeAssistant] under this key via
 * `TestProcessHost.put(AssistantProcessKey, ...)` before production code reads
 * [ProcessHost.assistant].
 */
public val AssistantProcessKey: ProcessKey<Assistant> = ProcessKey("crow.system.assistant")

/**
 * Process-scoped [Assistant] attached lazily to this [ProcessHost] via [AssistantProcessKey]
 * (`RAVEN-R8.md` §4).
 *
 * On an Android `CrowApplication`-backed [ProcessHost], bridges [CrowVoiceInteractionService] and
 * [CrowVoiceInteractionSession] callbacks into [ProcessHost]. On a non-Android [ProcessHost] (such
 * as `TestProcessHost`), automatically installs and returns a [FakeAssistant] bound to this host
 * unless a test has already installed one under [AssistantProcessKey].
 */
public val ProcessHost.assistant: Assistant
    get() =
        getOrPut(AssistantProcessKey) {
            val ctx = runCatching { androidContext }.getOrNull()
            if (ctx != null) {
                AndroidAssistant(
                    process = this,
                    context = ctx,
                    allowedSource = assistantAllowedSource,
                )
            } else {
                FakeAssistant(this)
            }
        }
