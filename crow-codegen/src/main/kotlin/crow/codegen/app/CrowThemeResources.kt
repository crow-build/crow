package crow.codegen.app

import kotlin.math.pow

/**
 * Inputs to [CrowThemeResources.files] describing the generated `Crow.Theme` and optional splash
 * screen resources (`docs/proposal/SPLASH.md` §1).
 *
 * @property background Window and splash background (`#RRGGBB` or `#AARRGGBB`).
 * @property backgroundDark Optional dark-mode window and splash background (`#RRGGBB` or
 *   `#AARRGGBB`) emitted in `values-night/crow_theme.xml`.
 * @property splash Whether `android.splash` is configured. When `false`, only the window/splash
 *   background and system-bar/cutout theme attributes are emitted (preserving backward
 *   compatibility for apps that only set `android.background`).
 * @property splashIcon Resolved `@drawable/...` or `@mipmap/...` resource reference for the splash
 *   icon (already defaulted from `android.icon` / detected launcher icon by the build path).
 * @property splashIconBackground Optional `#RRGGBB` or `#AARRGGBB` circular backdrop behind
 *   [splashIcon].
 */
public data class CrowThemeConfig(
    public val background: String = CrowThemeResources.DEFAULT_BACKGROUND,
    public val backgroundDark: String? = null,
    public val splash: Boolean = false,
    public val splashIcon: String? = null,
    public val splashIconBackground: String? = null,
    /**
     * `true` when [splashIcon] is an animated vector: the platform plays it only if the splash
     * attribute names it directly, so it is not wrapped in the circular mask (see
     * [isAnimatedVectorIcon]).
     */
    public val splashIconAnimated: Boolean = false,
)

/**
 * The window theme every Crow app gets unless `crow.jsonc` names its own `android.theme`.
 *
 * Crow draws the whole UI, so the platform theme only shows where Crow hasn't drawn yet: the splash
 * screen and the window behind the first frame. `Theme.DeviceDefault` paints those with the
 * wallpaper's Material You colors, which belong to no Crow app. This theme paints them with the
 * app's own `android.background` (and optional `android.backgroundDark` / `android.splash`)
 * instead, makes system bars transparent, disables contrast scrims, extends into display cutouts,
 * and sets light/dark bar icon polarity from each background's WCAG 2.1 luminance. Both build paths
 * (the Gradle plugin and `crow-build`) add [files] to the app's resources, so they stay
 * byte-for-byte equal.
 */
public object CrowThemeResources {
    /** The `android:theme` reference used when `crow.jsonc` sets none. */
    public const val THEME: String = "@style/Crow.Theme"

    /** The generated, circularly masked splash icon the API 31+ theme points at. */
    public const val MASKED_SPLASH_ICON: String = "@drawable/crow_splash_icon"

    /**
     * Whether [iconRef] (`@drawable/name`) is an `<animated-vector>` in [resDir]: such an icon must
     * be the splash attribute itself for the platform to animate it. Mipmaps never are.
     */
    public fun isAnimatedVectorIcon(resDir: java.io.File?, iconRef: String?): Boolean {
        if (resDir == null || iconRef == null || !iconRef.startsWith("@drawable/")) return false
        val name = iconRef.removePrefix("@drawable/")
        val files =
            resDir
                .listFiles()
                .orEmpty()
                .filter {
                    it.isDirectory && (it.name == "drawable" || it.name.startsWith("drawable-"))
                }
                .mapNotNull { dir -> java.io.File(dir, "$name.xml").takeIf { it.isFile } }
        return files.any { file ->
            val firstTag =
                Regex("<([A-Za-z][\\w.-]*)")
                    .findAll(file.readText())
                    .map { it.groupValues[1] }
                    .firstOrNull() // a letter after '<' skips the XML declaration and comments
            firstTag == "animated-vector"
        }
    }

    /**
     * Window and splash color when `android.background` is unset: black, never wallpaper colors.
     */
    public const val DEFAULT_BACKGROUND: String = "#000000"

    /** `#RRGGBB` or `#AARRGGBB`, the forms Android color resources accept here. */
    public val COLOR_PATTERN: Regex = Regex("#([0-9a-fA-F]{6}|[0-9a-fA-F]{8})")

    /** `@drawable/...` or `@mipmap/...` resource reference accepted by `android.splash.icon`. */
    public val ICON_REF_PATTERN: Regex = Regex("@(drawable|mipmap)/[A-Za-z_][A-Za-z0-9_]*")

    /** Validation message for malformed `#RRGGBB` / `#AARRGGBB` color values. */
    public const val COLOR_ERROR: String = "Must be a color like #0B0B0C or #FF0B0B0C"

    /** Validation message for malformed `android.splash.icon` resource references. */
    public const val ICON_REF_ERROR: String =
        "Must be a drawable or mipmap resource reference like @drawable/splash_icon or @mipmap/ic_launcher"

    /** Validation message when `android.splash` is combined with a custom `android.theme`. */
    public const val CUSTOM_THEME_WITH_SPLASH_ERROR: String =
        "android.splash cannot be used with a custom android.theme; remove android.theme to use Crow.Theme or remove android.splash"

    // Android 12+ splash icon geometry (SPLASH.md §1):
    // - Without iconBackground: 288dp icon canvas clipped to a 192dp circle (mask 412dp - 2*110dp =
    // 192dp, 412dp > 288*sqrt(2) = 407.3dp).
    // - With iconBackground: 240dp icon canvas over a 160dp circle clipped to a 160dp circle (mask
    // 344dp - 2*92dp = 160dp, 344dp > 240*sqrt(2) = 339.4dp).
    internal const val ICON_CANVAS_DP_NO_BACKGROUND: Int = 288
    internal const val MASK_SIZE_DP_NO_BACKGROUND: Int = 412
    internal const val MASK_STROKE_DP_NO_BACKGROUND: Int = 110

    internal const val ICON_CANVAS_DP_WITH_BACKGROUND: Int = 240
    internal const val ICON_BG_CIRCLE_DP: Int = 160
    internal const val MASK_SIZE_DP_WITH_BACKGROUND: Int = 344
    internal const val MASK_STROKE_DP_WITH_BACKGROUND: Int = 92

    /** True when [value] matches [COLOR_PATTERN]. */
    public fun isColor(value: String): Boolean = COLOR_PATTERN.matches(value)

    /** True when [value] matches [ICON_REF_PATTERN]. */
    public fun isIconRef(value: String): Boolean = ICON_REF_PATTERN.matches(value)

    /**
     * Returns the WCAG 2.1 relative luminance `Y` in `0.0..1.0` for [color] (`#RRGGBB` or
     * `#AARRGGBB`; alpha is ignored, matching `crow.color.ColorContrast.relativeLuminance`).
     *
     * Formula mirrored verbatim from `crow-color/src/main/kotlin/crow/color/Contrast.kt`
     * (`ColorContrast.relativeLuminance`) and `ColorSpace.kt` (`srgbToLinear`). Copied here because
     * `crow-codegen` is a standalone included build loaded by `build-logic` before root subprojects
     * (including `:crow-color`) exist.
     */
    public fun relativeLuminance(color: String): Double {
        require(isColor(color)) { "Color must be #RRGGBB or #AARRGGBB, got \"$color\"" }
        val hex = color.substring(1)
        val rgbOffset = if (hex.length == 8) 2 else 0
        val r = srgbToLinear(hex.substring(rgbOffset, rgbOffset + 2).toInt(16) / 255.0)
        val g = srgbToLinear(hex.substring(rgbOffset + 2, rgbOffset + 4).toInt(16) / 255.0)
        val b = srgbToLinear(hex.substring(rgbOffset + 4, rgbOffset + 6).toInt(16) / 255.0)
        return 0.2126 * r + 0.7152 * g + 0.0722 * b
    }

    /**
     * Returns `true` when dark system-bar icons (`windowLightStatusBar` /
     * `windowLightNavigationBar`) have higher WCAG 2.1 contrast against [color] than light icons.
     */
    public fun isLightBackground(color: String): Boolean {
        val y = relativeLuminance(color)
        // WCAG 2.1 contrast against black (Y=0) vs white (Y=1); crossover at Y = sqrt(0.0525) -
        // 0.05 ≈ 0.1791.
        return (y + 0.05) / 0.05 > 1.05 / (y + 0.05)
    }

    /**
     * Resource files for [background] (`#RRGGBB` or `#AARRGGBB`), keyed by path inside a `res`
     * directory. Equivalent to `files(CrowThemeConfig(background = background))`.
     */
    public fun files(background: String): Map<String, String> =
        files(CrowThemeConfig(background = background))

    /**
     * Resource files for [config], keyed by path inside a `res` directory.
     *
     * Style inheritance is chained across API-level qualifiers (`Base.Crow.Theme` ->
     * `Base.V27.Crow.Theme` -> ... -> `Base.V33.Crow.Theme`), while night-mode values live in
     * `<color>` and `<bool>` resources in `values/` and `values-night/`. Keeping `-night` on value
     * resources rather than `<style>` avoids Android's qualifier precedence where `-night` shadows
     * `-v27`..`-v33`.
     */
    public fun files(config: CrowThemeConfig): Map<String, String> {
        require(isColor(config.background)) {
            "android.background must be #RRGGBB or #AARRGGBB, got \"${config.background}\""
        }
        config.backgroundDark?.let { dark ->
            require(isColor(dark)) {
                "android.backgroundDark must be #RRGGBB or #AARRGGBB, got \"$dark\""
            }
        }
        if (config.splash) {
            config.splashIcon?.let { icon ->
                require(isIconRef(icon)) {
                    "android.splash.icon must be @drawable/... or @mipmap/..., got \"$icon\""
                }
            }
            config.splashIconBackground?.let { iconBg ->
                require(isColor(iconBg)) {
                    "android.splash.iconBackground must be #RRGGBB or #AARRGGBB, got \"$iconBg\""
                }
            }
        } else {
            require(config.splashIcon == null && config.splashIconBackground == null) {
                "splashIcon and splashIconBackground require splash = true"
            }
        }

        val bg = config.background.uppercase()
        val bgDark = config.backgroundDark?.uppercase()
        val iconBg = config.splashIconBackground?.uppercase()
        val splashIcon = config.splashIcon
        val hasLayerList = config.splash && splashIcon != null
        // Android 12–13 and some OEM skins (MIUI) draw a non-adaptive splash icon as a plain
        // square. A static icon is wrapped with a scalable mask so every device shows the circle.
        val maskedIcon = config.splash && splashIcon != null && !config.splashIconAnimated

        val out = LinkedHashMap<String, String>()
        out["values/crow_theme.xml"] =
            baseValues(
                background = bg,
                lightBars = isLightBackground(bg),
                splash = config.splash,
                splashIcon = splashIcon,
                splashIconBackground = iconBg,
                useLayerListWindowBackground = hasLayerList,
            )
        if (bgDark != null) {
            out["values-night/crow_theme.xml"] =
                nightValues(
                    backgroundDark = bgDark,
                    lightBars = isLightBackground(bgDark),
                )
        }
        out["values-v27/crow_theme.xml"] = v27Values()
        out["values-v28/crow_theme.xml"] = v28Values()
        out["values-v29/crow_theme.xml"] = v29Values()
        out["values-v30/crow_theme.xml"] = v30Values()
        out["values-v31/crow_theme.xml"] =
            v31Values(
                splash = config.splash,
                splashIcon = if (maskedIcon) MASKED_SPLASH_ICON else splashIcon,
                hasSplashIconBackground = iconBg != null,
                resetLayerListWindowBackground = hasLayerList,
            )
        if (config.splash) {
            out["values-v33/crow_theme.xml"] = v33Values()
        }
        if (maskedIcon) {
            out["drawable/crow_splash_icon.xml"] = maskedSplashIcon(checkNotNull(splashIcon))
            out["drawable/crow_splash_icon_mask.xml"] =
                splashIconMask(hasIconBackground = iconBg != null)
        }
        if (hasLayerList) {
            out["drawable/crow_splash_window_background.xml"] =
                splashLayerList(
                    splashIcon = splashIcon,
                    hasIconBackground = iconBg != null,
                )
        }
        return out
    }

    private fun srgbToLinear(c: Double): Double =
        if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)

    private fun baseValues(
        background: String,
        lightBars: Boolean,
        splash: Boolean,
        splashIcon: String?,
        splashIconBackground: String?,
        useLayerListWindowBackground: Boolean,
    ): String = buildString {
        append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n")
        append("<!-- Generated by Crow from crow.jsonc. Do not edit. -->\n")
        append("<resources>\n")
        append("    <color name=\"crow_window_background\">")
            .append(background)
            .append("</color>\n")
        append("    <bool name=\"crow_light_system_bars\">").append(lightBars).append("</bool>\n")
        if (splash && splashIconBackground != null) {
            append("    <color name=\"crow_splash_icon_background\">")
                .append(splashIconBackground)
                .append("</color>\n")
        }
        append(
            "    <style name=\"Base.Crow.Theme\" parent=\"@android:style/Theme.Material.NoActionBar\">\n"
        )
        val windowBg =
            if (useLayerListWindowBackground) "@drawable/crow_splash_window_background"
            else "@color/crow_window_background"
        append("        <item name=\"android:windowBackground\">")
            .append(windowBg)
            .append("</item>\n")
        append(
            "        <item name=\"android:colorBackground\">@color/crow_window_background</item>\n"
        )
        append("        <item name=\"android:statusBarColor\">@android:color/transparent</item>\n")
        append(
            "        <item name=\"android:navigationBarColor\">@android:color/transparent</item>\n"
        )
        append(
            "        <item name=\"android:windowLightStatusBar\">@bool/crow_light_system_bars</item>\n"
        )
        if (splash) {
            append(
                "        <item name=\"crowSplashBackground\">@color/crow_window_background</item>\n"
            )
            if (splashIcon != null) {
                append("        <item name=\"crowSplashIcon\">")
                    .append(splashIcon)
                    .append("</item>\n")
            }
            if (splashIconBackground != null) {
                append(
                    "        <item name=\"crowSplashIconBackground\">@color/crow_splash_icon_background</item>\n"
                )
            }
        }
        append("    </style>\n")
        append("    <style name=\"Crow.Theme\" parent=\"Base.Crow.Theme\" />\n")
        append("</resources>\n")
    }

    private fun nightValues(
        backgroundDark: String,
        lightBars: Boolean,
    ): String = buildString {
        append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n")
        append("<!-- Generated by Crow from crow.jsonc android.backgroundDark. Do not edit. -->\n")
        append("<resources>\n")
        append("    <color name=\"crow_window_background\">")
            .append(backgroundDark)
            .append("</color>\n")
        append("    <bool name=\"crow_light_system_bars\">").append(lightBars).append("</bool>\n")
        append("</resources>\n")
    }

    private fun v27Values(): String = buildString {
        append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n")
        append("<!-- Generated by Crow from crow.jsonc. Do not edit. -->\n")
        append("<resources>\n")
        append("    <style name=\"Base.V27.Crow.Theme\" parent=\"Base.Crow.Theme\">\n")
        append(
            "        <item name=\"android:windowLightNavigationBar\">@bool/crow_light_system_bars</item>\n"
        )
        append("    </style>\n")
        append("    <style name=\"Crow.Theme\" parent=\"Base.V27.Crow.Theme\" />\n")
        append("</resources>\n")
    }

    private fun v28Values(): String = buildString {
        append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n")
        append("<!-- Generated by Crow from crow.jsonc. Do not edit. -->\n")
        append("<resources>\n")
        append("    <style name=\"Base.V28.Crow.Theme\" parent=\"Base.V27.Crow.Theme\">\n")
        append("        <item name=\"android:windowLayoutInDisplayCutoutMode\">shortEdges</item>\n")
        append("    </style>\n")
        append("    <style name=\"Crow.Theme\" parent=\"Base.V28.Crow.Theme\" />\n")
        append("</resources>\n")
    }

    private fun v29Values(): String = buildString {
        append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n")
        append("<!-- Generated by Crow from crow.jsonc. Do not edit. -->\n")
        append("<resources>\n")
        append("    <style name=\"Base.V29.Crow.Theme\" parent=\"Base.V28.Crow.Theme\">\n")
        append("        <item name=\"android:enforceStatusBarContrast\">false</item>\n")
        append("        <item name=\"android:enforceNavigationBarContrast\">false</item>\n")
        append("    </style>\n")
        append("    <style name=\"Crow.Theme\" parent=\"Base.V29.Crow.Theme\" />\n")
        append("</resources>\n")
    }

    private fun v30Values(): String = buildString {
        append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n")
        append("<!-- Generated by Crow from crow.jsonc. Do not edit. -->\n")
        append("<resources>\n")
        append("    <style name=\"Base.V30.Crow.Theme\" parent=\"Base.V29.Crow.Theme\">\n")
        append("        <item name=\"android:windowLayoutInDisplayCutoutMode\">always</item>\n")
        append("    </style>\n")
        append("    <style name=\"Crow.Theme\" parent=\"Base.V30.Crow.Theme\" />\n")
        append("</resources>\n")
    }

    private fun v31Values(
        splash: Boolean,
        splashIcon: String?,
        hasSplashIconBackground: Boolean,
        resetLayerListWindowBackground: Boolean,
    ): String = buildString {
        append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n")
        append("<!-- Generated by Crow from crow.jsonc. Do not edit. -->\n")
        append("<resources>\n")
        append("    <style name=\"Base.V31.Crow.Theme\" parent=\"Base.V30.Crow.Theme\">\n")
        if (resetLayerListWindowBackground) {
            append(
                "        <item name=\"android:windowBackground\">@color/crow_window_background</item>\n"
            )
        }
        append(
            "        <item name=\"android:windowSplashScreenBackground\">@color/crow_window_background</item>\n"
        )
        if (splash && splashIcon != null) {
            append("        <item name=\"android:windowSplashScreenAnimatedIcon\">")
                .append(splashIcon)
                .append("</item>\n")
        }
        if (splash && hasSplashIconBackground) {
            append(
                "        <item name=\"android:windowSplashScreenIconBackgroundColor\">@color/crow_splash_icon_background</item>\n"
            )
        }
        append("    </style>\n")
        append("    <style name=\"Crow.Theme\" parent=\"Base.V31.Crow.Theme\" />\n")
        append("</resources>\n")
    }

    private fun v33Values(): String = buildString {
        append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n")
        append("<!-- Generated by Crow from crow.jsonc android.splash. Do not edit. -->\n")
        append("<resources>\n")
        append("    <style name=\"Base.V33.Crow.Theme\" parent=\"Base.V31.Crow.Theme\">\n")
        append("        <item name=\"android:windowSplashScreenBehavior\">icon_preferred</item>\n")
        append("    </style>\n")
        append("    <style name=\"Crow.Theme\" parent=\"Base.V33.Crow.Theme\" />\n")
        append("</resources>\n")
    }

    /** The splash icon under its circular mask; both fill the bounds the platform gives them. */
    private fun maskedSplashIcon(splashIcon: String): String = buildString {
        append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n")
        append("<!-- Generated by Crow from crow.jsonc android.splash. Do not edit. -->\n")
        append("<layer-list xmlns:android=\"http://schemas.android.com/apk/res/android\">\n")
        append("    <item android:drawable=\"").append(splashIcon).append("\" />\n")
        append("    <item android:drawable=\"@drawable/crow_splash_icon_mask\" />\n")
        append("</layer-list>\n")
    }

    /**
     * A square with a circular hole, in the window color: the visible circle is the icon canvas
     * inset by a sixth on each side (Android 12's geometry). A vector, so it scales with whatever
     * size a device draws the icon at; fixed dp sizes would miss on skins that shrink it.
     */
    private fun splashIconMask(hasIconBackground: Boolean): String = buildString {
        val size =
            if (hasIconBackground) ICON_CANVAS_DP_WITH_BACKGROUND else ICON_CANVAS_DP_NO_BACKGROUND
        val center = size / 2
        val radius = size / 3
        append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n")
        append("<!-- Generated by Crow from crow.jsonc android.splash. Do not edit. -->\n")
        append("<vector xmlns:android=\"http://schemas.android.com/apk/res/android\"\n")
        append("    android:width=\"").append(size).append("dp\"\n")
        append("    android:height=\"").append(size).append("dp\"\n")
        append("    android:viewportWidth=\"").append(size).append("\"\n")
        append("    android:viewportHeight=\"").append(size).append("\">\n")
        append("    <path\n")
        append("        android:fillType=\"evenOdd\"\n")
        append("        android:fillColor=\"@color/crow_window_background\"\n")
        append("        android:pathData=\"M0,0H")
            .append(size)
            .append("V")
            .append(size)
            .append("H0Z")
        append("M").append(center).append(",").append(center - radius)
        append("A")
            .append(radius)
            .append(",")
            .append(radius)
            .append(" 0,1 1,")
            .append(center)
            .append(",")
            .append(center + radius)
        append("A")
            .append(radius)
            .append(",")
            .append(radius)
            .append(" 0,1 1,")
            .append(center)
            .append(",")
            .append(center - radius)
        append("Z\" />\n")
        append("</vector>\n")
    }

    private fun splashLayerList(
        splashIcon: String,
        hasIconBackground: Boolean,
    ): String = buildString {
        val iconSize =
            if (hasIconBackground) ICON_CANVAS_DP_WITH_BACKGROUND else ICON_CANVAS_DP_NO_BACKGROUND
        val maskSize =
            if (hasIconBackground) MASK_SIZE_DP_WITH_BACKGROUND else MASK_SIZE_DP_NO_BACKGROUND
        val maskStroke =
            if (hasIconBackground) MASK_STROKE_DP_WITH_BACKGROUND else MASK_STROKE_DP_NO_BACKGROUND

        append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n")
        append("<!-- Generated by Crow from crow.jsonc android.splash. Do not edit. -->\n")
        append("<layer-list xmlns:android=\"http://schemas.android.com/apk/res/android\">\n")
        append("    <item android:drawable=\"@color/crow_window_background\" />\n")
        if (hasIconBackground) {
            append("    <item\n")
            append("        android:width=\"").append(ICON_BG_CIRCLE_DP).append("dp\"\n")
            append("        android:height=\"").append(ICON_BG_CIRCLE_DP).append("dp\"\n")
            append("        android:gravity=\"center\">\n")
            append("        <shape android:shape=\"oval\">\n")
            append("            <solid android:color=\"@color/crow_splash_icon_background\" />\n")
            append("        </shape>\n")
            append("    </item>\n")
        }
        append("    <item\n")
        append("        android:width=\"").append(iconSize).append("dp\"\n")
        append("        android:height=\"").append(iconSize).append("dp\"\n")
        append("        android:gravity=\"center\"\n")
        append("        android:drawable=\"").append(splashIcon).append("\" />\n")
        append("    <item\n")
        append("        android:width=\"").append(maskSize).append("dp\"\n")
        append("        android:height=\"").append(maskSize).append("dp\"\n")
        append("        android:gravity=\"center\">\n")
        append("        <shape android:shape=\"oval\">\n")
        append("            <solid android:color=\"@android:color/transparent\" />\n")
        append("            <stroke\n")
        append("                android:width=\"").append(maskStroke).append("dp\"\n")
        append("                android:color=\"@color/crow_window_background\" />\n")
        append("        </shape>\n")
        append("    </item>\n")
        append("</layer-list>\n")
    }
}
