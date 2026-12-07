package crow.raven.safety

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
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
 * Scheduled on a process-lifetime [scope] so navigating away from the Vault screen still clears
 * the clipboard on time.
 */
public class SensitiveClipboard(
    private val scope: CoroutineScope,
    private val clearDelayMs: Long = DEFAULT_CLEAR_DELAY_MS,
) {
    private val lock = Any()
    private var clearJob: Job? = null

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

        val appCtx = context.applicationContext ?: context
        synchronized(lock) {
            clearJob?.cancel()
            clearJob =
                scope.launch {
                    try {
                        delay(clearDelayMs)
                        clearIfStillMatches(appCtx, secret)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Exception) {
                        // Best-effort clipboard clear.
                    }
                }
        }
    }

    /** Cancels any pending scheduled clear (for cleanup in tests). */
    public fun cancelPendingClear() {
        synchronized(lock) {
            clearJob?.cancel()
            clearJob = null
        }
    }

    private fun clearIfStillMatches(context: Context, expected: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        val current = cm.primaryClip
        val text =
            if (current != null && current.itemCount > 0) {
                current.getItemAt(0).coerceToText(context)?.toString()
            } else {
                null
            }
        if (text != expected) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            cm.clearPrimaryClip()
        } else {
            cm.setPrimaryClip(ClipData.newPlainText("", ""))
        }
    }

    public companion object {
        /** Default delay before automatically clearing a copied vault field (60 seconds). */
        public const val DEFAULT_CLEAR_DELAY_MS: Long = 60_000L
    }
}
