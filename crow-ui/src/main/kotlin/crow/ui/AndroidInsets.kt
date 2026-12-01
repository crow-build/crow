package crow.ui

import android.os.Build
import android.view.WindowInsets

/** Takes the insets the Android window dispatched to the host view. */
internal fun WindowInsetsState.update(insets: WindowInsets) {
    val next = IntArray(values.size)
    if (Build.VERSION.SDK_INT >= 30) {
        putInsets(next, 0, insets.getInsets(WindowInsets.Type.statusBars()))
        putInsets(next, 1, insets.getInsets(WindowInsets.Type.navigationBars()))
        putInsets(next, 2, insets.getInsets(WindowInsets.Type.ime()))
        putInsets(next, 3, insets.getInsets(WindowInsets.Type.displayCutout()))
        putInsets(next, 4, insets.getInsets(WindowInsets.Type.systemGestures()))
    } else {
        // Before API 30 only the combined system-window insets exist: the status bar is their
        // top, the navigation bar the other sides (the keyboard is not reported separately).
        @Suppress("DEPRECATION") val l = insets.systemWindowInsetLeft
        @Suppress("DEPRECATION") val t = insets.systemWindowInsetTop
        @Suppress("DEPRECATION") val r = insets.systemWindowInsetRight
        @Suppress("DEPRECATION") val b = insets.systemWindowInsetBottom
        putSides(next, 0, 0, t, 0, 0)
        putSides(next, 1, l, 0, r, b)
        if (Build.VERSION.SDK_INT >= 28) {
            insets.displayCutout?.let {
                putSides(
                    next,
                    3,
                    it.safeInsetLeft,
                    it.safeInsetTop,
                    it.safeInsetRight,
                    it.safeInsetBottom,
                )
            }
        }
    }
    applyValues(next)
}

private fun putInsets(into: IntArray, kind: Int, insets: android.graphics.Insets) =
    putSides(into, kind, insets.left, insets.top, insets.right, insets.bottom)

private fun putSides(into: IntArray, kind: Int, left: Int, top: Int, right: Int, bottom: Int) {
    into[kind * 4] = left
    into[kind * 4 + 1] = top
    into[kind * 4 + 2] = right
    into[kind * 4 + 3] = bottom
}
