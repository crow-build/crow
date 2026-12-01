package crow.ui

import android.app.Activity
import android.content.res.Configuration
import android.graphics.Color
import android.os.Build
import android.view.View
import android.view.Window
import android.view.WindowInsetsController
import android.view.WindowManager

/**
 * Configures this activity's window to draw edge-to-edge behind transparent status and navigation
 * bars (including display cutouts, RFC §9 & §17), so Crow UI's window insets reach the UI tree:
 * scrims and sheets cover the full screen, glass bars refract scrolling content behind them, and
 * [Modifier.statusBarsPadding] / [Modifier.navigationBarsPadding] keep content clear of system
 * bars.
 *
 * Android 15 enables edge-to-edge by default for apps targeting API 35+; call this on the main
 * thread in `onCreate` before `setContentView` so older API levels match.
 *
 * System bar icon contrast is initialized from the system night mode (dark icons on a light theme,
 * light icons on a dark theme). Screens whose own theme differs should call [setSystemBarIcons].
 */
public fun Activity.enableEdgeToEdge() {
    val w = window
    // Ensure PhoneWindow has installed its decor view before touching insetsController or
    // setDecorFitsSystemWindows so calling enableEdgeToEdge() before setContentView never crashes.
    w.decorView
    @Suppress(
        "DEPRECATION"
    ) // Required on API 26–34; Android 15 (API 35+) draws transparent bars by default.
    w.statusBarColor = Color.TRANSPARENT
    @Suppress(
        "DEPRECATION"
    ) // Required on API 26–34; Android 15 (API 35+) draws transparent bars by default.
    w.navigationBarColor = Color.TRANSPARENT
    // No translucent scrim behind a three-button bar (content shows through, as on Android 15).
    if (Build.VERSION.SDK_INT >= 29) {
        @Suppress(
            "DEPRECATION"
        ) // Required on API 29–34; Android 15 disables status-bar contrast scrim by default.
        w.isStatusBarContrastEnforced = false
        w.isNavigationBarContrastEnforced = false
    }
    if (Build.VERSION.SDK_INT >= 28) {
        w.attributes =
            w.attributes.apply {
                layoutInDisplayCutoutMode =
                    if (Build.VERSION.SDK_INT >= 30) {
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                    } else {
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                    }
            }
    }
    if (Build.VERSION.SDK_INT >= 30) {
        @Suppress(
            "DEPRECATION"
        ) // Required on API 30–34; Android 15 enables edge-to-edge automatically.
        w.setDecorFitsSystemWindows(false)
    } else {
        @Suppress("DEPRECATION") // The only way below API 30.
        w.decorView.systemUiVisibility =
            w.decorView.systemUiVisibility or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
    }
    val night =
        resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
            Configuration.UI_MODE_NIGHT_YES
    w.setSystemBarIcons(dark = !night)
}

/**
 * Switches status and navigation bar icons to dark ([dark] = `true`, for light content behind the
 * bars) or light ([dark] = `false`, for dark content). Call on the main thread when a screen's
 * theme differs from the system theme (for example, a dark media player in a light app).
 */
public fun Window.setSystemBarIcons(dark: Boolean) {
    if (Build.VERSION.SDK_INT >= 30) {
        val c = insetsController ?: return
        val bits =
            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        c.setSystemBarsAppearance(if (dark) bits else 0, bits)
    } else {
        @Suppress("DEPRECATION") // The only way below API 30.
        val flags =
            View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or
                (if (Build.VERSION.SDK_INT >= 26) View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR else 0)
        @Suppress("DEPRECATION")
        decorView.systemUiVisibility =
            if (dark) decorView.systemUiVisibility or flags
            else decorView.systemUiVisibility and flags.inv()
    }
}
