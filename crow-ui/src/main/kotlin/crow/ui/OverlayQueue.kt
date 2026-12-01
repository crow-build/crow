@file:kotlin.jvm.JvmMultifileClass
@file:kotlin.jvm.JvmName("OverlayQueueKt")

package crow.ui

import crow.runtime.OverlayQueueState
import crow.runtime.Ui
import kotlin.time.Duration

@Ui internal fun currentUiEnv(): UiEnv = (crow.runtime.currentUiScope() as UiNodeScope).env

/**
 * Returns the host's accessibility timeout scaler (backed on Android by
 * `AccessibilityManager.getRecommendedTimeoutMillis`, API 29+).
 *
 * Use when driving timed transient UI (snackbars, banners, toasts) that honors the user's "Time to
 * take action" setting without allocating a throwaway [overlayQueueState]. Must be called on the UI
 * thread inside a mounted `@Ui` scope.
 */
@Ui
public fun timeoutScaler(): (duration: Duration, hasControls: Boolean) -> Duration =
    currentUiEnv().timeoutScaler()

/**
 * Creates an [OverlayQueueState] configured with the host's accessibility timeout scaler.
 *
 * Must be called on the UI thread inside a mounted `@Ui` scope.
 */
@Ui
public fun <T> overlayQueueState(): OverlayQueueState<T> =
    OverlayQueueState(timeoutScaler = currentUiEnv().timeoutScaler())
