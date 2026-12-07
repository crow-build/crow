package crow.raven.safety

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import crow.signals.Disposable
import crow.signals.Owner
import crow.signals.Read
import crow.signals.effect
import crow.signals.externalSignal
import crow.signals.runWithOwner
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Copies a revealed vault field to the Android clipboard with API 33+
 * [ClipDescription.EXTRA_IS_SENSITIVE] hiding it from the system clipboard preview and
 * automatically clears the clipboard after [clearDelayMs] (default 60 seconds) iff the clipboard
 * still holds that secret (`RAVEN-R7.md` §8).
 *
 * Security & Android 10+ behavior:
 * - Retains only a SHA-256 digest of the copied secret (never the plaintext string) while waiting
 *   for the auto-clear timer.
 * - On Android 10+ (API 29+), `ClipboardManager.getPrimaryClip()` returns `null` while the app is
 *   backgrounded. If the 60 s timer elapses while [isForeground] is `false`, the pending clear is
 *   kept armed and executes immediately when [isForeground] returns to `true`.
 * - Scheduled on a process-lifetime [scope] so leaving the Vault screen still clears the clipboard.
 */
public class SensitiveClipboard(
    private val scope: CoroutineScope,
    private val isForeground: Read<Boolean> = externalSignal(true),
    private val owner: Owner? = null,
    private val clearDelayMs: Long = DEFAULT_CLEAR_DELAY_MS,
) : AutoCloseable {
    private val lock = Any()
    private var generation: Long = 0L
    private var clearJob: Job? = null
    private var foregroundRetryJob: Job? = null
    private var pendingForegroundContext: Context? = null
    private var pendingForegroundDigest: ByteArray? = null

    private val foregroundDisposable: Disposable? =
        if (owner != null && !owner.isDisposed) {
            runWithOwner(owner) {
                effect({ isForeground.value }) { fg, _ ->
                    if (fg) flushPendingClearIfForeground()
                }
            }
        } else {
            null
        }

    /**
     * Copies [secret] to [context]'s system clipboard labeled [label], marks it sensitive on
     * API 33+, and schedules automatic clearing after [clearDelayMs].
     */
    public fun copy(context: Context, secret: String, label: String = "Vault field") {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        val clip = ClipData.newPlainText(label, secret)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val extras = PersistableBundle().apply {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
            clip.description.extras = extras
        }
        cm.setPrimaryClip(clip)

        val expectedDigest = sha256(secret)
        val appCtx = context.applicationContext ?: context
        synchronized(lock) {
            val gen = ++generation
            clearJob?.cancel()
            foregroundRetryJob?.cancel()
            foregroundRetryJob = null
            pendingForegroundContext = null
            pendingForegroundDigest = null
            clearJob =
                scope.launch {
                    try {
                        delay(clearDelayMs)
                        if (isForeground.peek()) {
                            if (!clearIfStillMatches(appCtx, expectedDigest)) {
                                scheduleForegroundRetry(appCtx, expectedDigest, gen)
                            }
                        } else {
                            // Android 10+ hides clipboard reads in background: defer until foreground return.
                            synchronized(lock) {
                                if (generation != gen) return@launch
                                pendingForegroundContext = appCtx
                                pendingForegroundDigest = expectedDigest
                            }
                            if (isForeground.peek()) {
                                flushPendingClearIfForeground()
                            }
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Exception) {
                        // Best-effort clipboard clear.
                    }
                }
        }
    }

    /** Cancels any pending scheduled or deferred clear. */
    public fun cancelPendingClear() {
        synchronized(lock) {
            generation++
            clearJob?.cancel()
            clearJob = null
            foregroundRetryJob?.cancel()
            foregroundRetryJob = null
            pendingForegroundContext = null
            pendingForegroundDigest = null
        }
    }

    override fun close() {
        cancelPendingClear()
        foregroundDisposable?.dispose()
    }

    private fun flushPendingClearIfForeground() {
        val ctx: Context
        val digest: ByteArray
        val gen: Long
        synchronized(lock) {
            ctx = pendingForegroundContext ?: return
            digest = pendingForegroundDigest ?: return
            gen = generation
            pendingForegroundContext = null
            pendingForegroundDigest = null
            foregroundRetryJob?.cancel()
            foregroundRetryJob = null
        }
        if (clearIfStillMatches(ctx, digest)) return
        scheduleForegroundRetry(ctx, digest, gen)
    }

    /**
     * On Android 10+ (API 29+), `ProcessHost.isForeground` flips on `onActivityStarted` before
     * window focus arrives, so `getPrimaryClip()` can transiently return `null`. Retries briefly
     * while foregrounded until focus lands; if backgrounded again, re-arms the pending clear.
     */
    private fun scheduleForegroundRetry(ctx: Context, digest: ByteArray, gen: Long) {
        synchronized(lock) {
            if (generation != gen || pendingForegroundDigest != null) return
            foregroundRetryJob?.cancel()
            foregroundRetryJob =
                scope.launch {
                    try {
                        repeat(FOREGROUND_RETRY_ATTEMPTS) {
                            delay(FOREGROUND_RETRY_DELAY_MS)
                            if (!isForeground.peek()) {
                                synchronized(lock) {
                                    if (generation == gen && pendingForegroundDigest == null) {
                                        pendingForegroundContext = ctx
                                        pendingForegroundDigest = digest
                                    }
                                }
                                return@launch
                            }
                            if (clearIfStillMatches(ctx, digest)) return@launch
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Exception) {
                        // Best-effort clipboard clear.
                    }
                }
        }
    }

    /**
     * Checks the current primary clip and clears it if its SHA-256 matches [expectedDigest].
     * Returns `true` when the clipboard was readable (cleared or already replaced by another
     * copy), or `false` when `primaryClip` was `null` (e.g. window focus not yet acquired).
     */
    private fun clearIfStillMatches(context: Context, expectedDigest: ByteArray): Boolean {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return true
        val current = cm.primaryClip ?: return false
        if (current.itemCount <= 0) return true
        val text = current.getItemAt(0).coerceToText(context)?.toString() ?: return true
        if (!sha256(text).contentEquals(expectedDigest)) return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            cm.clearPrimaryClip()
        } else {
            cm.setPrimaryClip(ClipData.newPlainText("", ""))
        }
        return true
    }

    private fun sha256(value: String): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))

    public companion object {
        /** Default delay before automatically clearing a copied vault field (60 seconds). */
        public const val DEFAULT_CLEAR_DELAY_MS: Long = 60_000L
        private const val FOREGROUND_RETRY_ATTEMPTS: Int = 5
        private const val FOREGROUND_RETRY_DELAY_MS: Long = 200L
    }
}
