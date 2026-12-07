package crow.system

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import crow.runtime.ProcessHost
import crow.runtime.ProcessKey
import crow.ui.node.androidContext

/**
 * Normalized reason why the previous app process terminated (`RAVEN-R6.md` §§2, 9).
 *
 * Mapped from Android's `ApplicationExitInfo.getReason()` on API 30+. Use [UserRequested] to
 * distinguish an intentional user Force Stop (or Android 13+ Active Apps Stop) from crashes,
 * low-memory kills, and signals so crash-resumable work does not resume after the user explicitly
 * stopped the app.
 */
public enum class ProcessExitReason {
    /** User explicitly stopped the app (Settings → Force stop or Android 13+ Active Apps Stop). */
    UserRequested,

    /** Process was killed by the OS due to low memory pressure (LMK). */
    LowMemory,

    /** Process died from an unhandled Java/Kotlin exception. */
    Crash,

    /** Process died from a native crash (`SIGSEGV`, `SIGABRT`, etc.). */
    NativeCrash,

    /** Process was killed because it stopped responding (Application Not Responding). */
    Anr,

    /** Process was killed by an OS signal (such as `SIGKILL` / `kill -9`). */
    Signaled,

    /** Process was killed for excessive CPU, memory, or resource usage. */
    ExcessiveResource,

    /** Process exited normally on its own (`System.exit` / `exit`). */
    ExitSelf,

    /** Any other platform exit reason (update, permission change, freezer, or unknown). */
    Other,
}

/**
 * Snapshot describing why the previous process exited, read once per process start via
 * [ProcessHost.lastExit] (`RAVEN-R6.md` §§2, 9).
 *
 * @property reason Categorized exit reason mapped from `ApplicationExitInfo`.
 * @property timestampMillis Epoch timestamp in milliseconds when the previous process exited.
 * @property description Optional platform diagnostic description, if reported by Android.
 */
public data class ProcessExit(
    public val reason: ProcessExitReason,
    public val timestampMillis: Long,
    public val description: String? = null,
)

/**
 * Process-scoped source backing [ProcessHost.lastExit] under [LastExitProcessKey].
 *
 * On Android API 30+, reads `ActivityManager.getHistoricalProcessExitReasons` once and caches the
 * result for the process lifetime. On non-Android hosts (`TestProcessHost`), defaults to
 * [FakeProcessExit] so tests can control the previous-process exit reason deterministically.
 */
public interface ProcessExitSource {
    /** The cached previous-process [ProcessExit], or `null` when unavailable (or on API 26–29). */
    public val lastExit: ProcessExit?
}

/**
 * Deterministic test double for [ProcessHost.lastExit] (`RAVEN-R6.md` §9).
 *
 * Pre-install on `TestProcessHost` via `process.put(LastExitProcessKey, FakeProcessExit(...))` or
 * mutate via [set] before production code reads [ProcessHost.lastExit].
 *
 * @param initial Initial previous-process exit (defaults to `null`).
 */
public class FakeProcessExit(initial: ProcessExit? = null) : ProcessExitSource {
    @Volatile private var current: ProcessExit? = initial

    override val lastExit: ProcessExit?
        get() = current

    /** Sets the simulated previous-process exit returned by [ProcessHost.lastExit]. */
    public fun set(exit: ProcessExit?) {
        current = exit
    }
}

/**
 * [ProcessKey] attaching the cached [ProcessExitSource] per [ProcessHost].
 *
 * Tests using `TestProcessHost` can pre-install a [FakeProcessExit] via
 * `process.put(LastExitProcessKey, FakeProcessExit(ProcessExit(...)))` before reading
 * [ProcessHost.lastExit].
 */
public val LastExitProcessKey: ProcessKey<ProcessExitSource> = ProcessKey("crow.system.lastExit")

/**
 * Process-scoped [ProcessExitSource] attached lazily under [LastExitProcessKey].
 *
 * Obtain on the graph thread before hopping to a background dispatcher so capability attachment
 * (`ProcessHost.getOrPut`) never touches reactive owner state off the graph thread, then read
 * [ProcessExitSource.lastExit] on `Dispatchers.IO` (where Android performs the one-time
 * `ActivityManager.getHistoricalProcessExitReasons` binder call).
 */
public val ProcessHost.lastExitSource: ProcessExitSource
    get() =
        getOrPut(LastExitProcessKey) {
            val ctx = runCatching { androidContext }.getOrNull()
            if (ctx != null) AndroidProcessExitSource(ctx) else FakeProcessExit()
        }

/**
 * Previous-process exit reason read once per process start (`RAVEN-R6.md` §§2, 9).
 *
 * On Android API 30+, queries `ActivityManager.getHistoricalProcessExitReasons(packageName, 0, 1)`
 * once and caches the result for the lifetime of this [ProcessHost]. Always `null` on API 26–29
 * and when Android has no prior exit record. On non-Android hosts (`TestProcessHost`), reads from
 * the host's [FakeProcessExit] (default `null`).
 */
public val ProcessHost.lastExit: ProcessExit?
    get() = lastExitSource.lastExit

/**
 * Android [ProcessExitSource] reading `ActivityManager.getHistoricalProcessExitReasons` lazily
 * once on first [lastExit] read on API 30+ and caching the mapped [ProcessExit].
 */
internal class AndroidProcessExitSource(
    context: Context,
    sdkInt: Int = Build.VERSION.SDK_INT,
) : ProcessExitSource {
    override val lastExit: ProcessExit? by lazy { queryLastExit(context, sdkInt) }

    internal companion object {
        internal fun queryLastExit(
            context: Context,
            sdkInt: Int = Build.VERSION.SDK_INT,
        ): ProcessExit? {
            if (sdkInt < Build.VERSION_CODES.R) return null
            return runCatching {
                val am =
                    context.getSystemService(ActivityManager::class.java) ?: return@runCatching null
                val info =
                    am.getHistoricalProcessExitReasons(context.packageName, 0, 1).firstOrNull()
                        ?: return@runCatching null
                ProcessExit(
                    reason = mapExitReason(info.reason),
                    timestampMillis = info.timestamp,
                    description = info.description,
                )
            }
                .getOrNull()
        }

        internal fun mapExitReason(reason: Int): ProcessExitReason =
            when (reason) {
                ApplicationExitInfo.REASON_USER_REQUESTED -> ProcessExitReason.UserRequested
                ApplicationExitInfo.REASON_LOW_MEMORY -> ProcessExitReason.LowMemory
                ApplicationExitInfo.REASON_CRASH -> ProcessExitReason.Crash
                ApplicationExitInfo.REASON_CRASH_NATIVE -> ProcessExitReason.NativeCrash
                ApplicationExitInfo.REASON_ANR -> ProcessExitReason.Anr
                ApplicationExitInfo.REASON_SIGNALED -> ProcessExitReason.Signaled
                ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE ->
                    ProcessExitReason.ExcessiveResource
                ApplicationExitInfo.REASON_EXIT_SELF -> ProcessExitReason.ExitSelf
                else -> ProcessExitReason.Other
            }
    }
}
