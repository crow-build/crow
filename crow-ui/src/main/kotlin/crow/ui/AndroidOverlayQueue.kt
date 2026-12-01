@file:kotlin.jvm.JvmMultifileClass
@file:kotlin.jvm.JvmName("OverlayQueueKt")

package crow.ui

import android.content.Context
import android.os.Build
import android.view.accessibility.AccessibilityManager
import crow.runtime.OverlayQueueState
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * Returns a timeout scaler for [OverlayQueueState] backed by Android's
 * [AccessibilityManager.getRecommendedTimeoutMillis] (API 29+, RFC §8.8).
 *
 * When the user configures "Time to take action" or runs an accessibility service that extends UI
 * timeouts, finite positive durations are scaled accordingly (with
 * [AccessibilityManager.FLAG_CONTENT_CONTROLS] included when `hasControls` is `true`). Zero,
 * negative, and infinite durations—as well as calls on API < 29 or when no [AccessibilityManager]
 * is available—return the original duration unchanged.
 */
public fun androidTimeoutScaler(
    context: Context
): (duration: Duration, hasControls: Boolean) -> Duration {
    val app = context.applicationContext ?: context
    val manager = app.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
    return scaler@{ duration, hasControls ->
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || manager == null) return@scaler duration
        if (duration <= Duration.ZERO || duration.isInfinite()) return@scaler duration
        val rawMs = duration.inWholeMilliseconds
        if (rawMs >= Int.MAX_VALUE.toLong()) return@scaler Duration.INFINITE
        val flags =
            AccessibilityManager.FLAG_CONTENT_TEXT or
                AccessibilityManager.FLAG_CONTENT_ICONS or
                if (hasControls) AccessibilityManager.FLAG_CONTENT_CONTROLS else 0
        val recommended = manager.getRecommendedTimeoutMillis(rawMs.toInt(), flags)
        when {
            recommended == Int.MAX_VALUE -> Duration.INFINITE
            recommended < 0 -> duration
            else -> recommended.milliseconds
        }
    }
}
