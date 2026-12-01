package crow.ui

import android.app.WallpaperColors
import android.app.WallpaperManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import crow.runtime.LocalProcessHost
import crow.runtime.ProcessKey
import crow.runtime.Ui
import crow.signals.Lane
import crow.signals.Read
import crow.signals.externalSignal
import crow.ui.node.androidContext

/**
 * Watches the home-screen wallpaper's colors for the whole process and exposes its most colorful
 * one, so an app can follow the wallpaper the way Material You does without adopting Material's
 * palette. A design system turns that seed into its own colors (Lens: `LensColors.fromSeed`).
 *
 * Wallpaper colors exist from Android 8.1 (API 27); before that, and while the wallpaper has no
 * colors to report, [color] is `null`.
 */
public class WallpaperColorMonitor internal constructor(context: Context) : AutoCloseable {
    private val manager: WallpaperManager? =
        if (Build.VERSION.SDK_INT >= 27)
            runCatching { WallpaperManager.getInstance(context) }.getOrNull()
        else null
    private val colorSignal =
        externalSignal(manager?.let { mostColorful(it) }, lane = Lane.Immediate)
    private val listener: Any? =
        if (Build.VERSION.SDK_INT >= 27 && manager != null) {
            WallpaperManager.OnColorsChangedListener { colors, which ->
                    if (which and WallpaperManager.FLAG_SYSTEM != 0)
                        colorSignal.value = mostColorful(colors)
                }
                .also { manager.addOnColorsChangedListener(it, Handler(Looper.getMainLooper())) }
        } else {
            null
        }

    /** The wallpaper's most colorful main color, or `null` (no API or no colors). Tracked. */
    public val color: Read<Int?>
        get() = colorSignal

    override fun close() {
        if (
            Build.VERSION.SDK_INT >= 27 &&
                manager != null &&
                listener is WallpaperManager.OnColorsChangedListener
        ) {
            manager.removeOnColorsChangedListener(listener)
        }
    }

    private fun mostColorful(manager: WallpaperManager): Int? =
        if (Build.VERSION.SDK_INT >= 27)
            mostColorful(manager.getWallpaperColors(WallpaperManager.FLAG_SYSTEM))
        else null

    internal companion object {
        /**
         * The most chromatic of the wallpaper's primary, secondary and tertiary colors: a mostly
         * gray photo with a red flower should seed red, not gray. Chroma here is max − min over
         * sRGB channels, plenty to rank three candidates; perceptual tuning is the design system's
         * job.
         */
        internal fun mostColorful(colors: WallpaperColors?): Int? {
            if (colors == null || Build.VERSION.SDK_INT < 27) return null
            return listOfNotNull(colors.primaryColor, colors.secondaryColor, colors.tertiaryColor)
                .map { it.toArgb() }
                .maxByOrNull(::rgbChroma)
        }

        internal fun rgbChroma(argb: Int): Int {
            val r = (argb shr 16) and 0xFF
            val g = (argb shr 8) and 0xFF
            val b = argb and 0xFF
            return maxOf(r, g, b) - minOf(r, g, b)
        }
    }
}

/** [ProcessKey] attaching one [WallpaperColorMonitor] per Android OS process. */
public val WallpaperColorProcessKey: ProcessKey<WallpaperColorMonitor> =
    ProcessKey("crow.ui.wallpaperColor")

/**
 * The wallpaper's most colorful color as a live [Read] (see [WallpaperColorMonitor]), updating when
 * the user changes wallpaper. `null` without a process host (tests), before Android 8.1, or while
 * the wallpaper reports no colors.
 */
@Ui
public fun wallpaperColor(): Read<Int?> {
    val process = LocalProcessHost.current
    val ctx = process?.let { runCatching { it.androidContext }.getOrNull() }
    if (process != null && ctx != null) {
        return process.getOrPut(WallpaperColorProcessKey) { WallpaperColorMonitor(ctx) }.color
    }
    return externalSignal<Int?>(null, lane = Lane.Immediate)
}
