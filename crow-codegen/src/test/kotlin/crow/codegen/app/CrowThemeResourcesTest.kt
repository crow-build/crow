package crow.codegen.app

import crow.codegen.manifest.ConfigNode
import crow.codegen.manifest.ManifestFormat
import crow.codegen.manifest.ManifestLoader
import crow.codegen.manifest.ManifestValidationException
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The default window theme and splash resources (`docs/proposal/SPLASH.md` §1). */
class CrowThemeResourcesTest {

    @Test
    fun backgroundOnlyKeepsBackwardCompatibilityPlusBarAndCutoutFixes() {
        val files = CrowThemeResources.files("#0b0b0c")
        assertEquals(
            setOf(
                "values/crow_theme.xml",
                "values-v27/crow_theme.xml",
                "values-v28/crow_theme.xml",
                "values-v29/crow_theme.xml",
                "values-v30/crow_theme.xml",
                "values-v31/crow_theme.xml",
            ),
            files.keys,
        )

        val base = files.getValue("values/crow_theme.xml")
        val v27 = files.getValue("values-v27/crow_theme.xml")
        val v28 = files.getValue("values-v28/crow_theme.xml")
        val v29 = files.getValue("values-v29/crow_theme.xml")
        val v30 = files.getValue("values-v30/crow_theme.xml")
        val v31 = files.getValue("values-v31/crow_theme.xml")

        // Base colors, bools, transparent bars, light status bar flag, no splash attributes
        assertTrue("""<color name="crow_window_background">#0B0B0C</color>""" in base, base)
        assertTrue("""<bool name="crow_light_system_bars">false</bool>""" in base, base)
        assertTrue(
            """<style name="Base.Crow.Theme" parent="@android:style/Theme.Material.NoActionBar">""" in
                base,
            base,
        )
        assertTrue("""<style name="Crow.Theme" parent="Base.Crow.Theme" />""" in base, base)
        assertTrue(
            """<item name="android:windowBackground">@color/crow_window_background</item>""" in
                base,
            base,
        )
        assertTrue(
            """<item name="android:colorBackground">@color/crow_window_background</item>""" in base,
            base,
        )
        assertTrue(
            """<item name="android:statusBarColor">@android:color/transparent</item>""" in base,
            base,
        )
        assertTrue(
            """<item name="android:navigationBarColor">@android:color/transparent</item>""" in base,
            base,
        )
        assertTrue(
            """<item name="android:windowLightStatusBar">@bool/crow_light_system_bars</item>""" in
                base,
            base,
        )
        assertFalse(
            "crowSplash" in base,
            "No crowSplash* attributes when android.splash is unset: $base",
        )
        assertFalse(
            "windowSplashScreen" in base,
            "API 31+ attributes must not appear in base values/: $base",
        )
        assertFalse("DeviceDefault" in base, "DeviceDefault takes the wallpaper's colors")

        // API 27: windowLightNavigationBar
        assertTrue("""<style name="Base.V27.Crow.Theme" parent="Base.Crow.Theme">""" in v27, v27)
        assertTrue(
            """<item name="android:windowLightNavigationBar">@bool/crow_light_system_bars</item>""" in
                v27,
            v27,
        )
        assertTrue("""<style name="Crow.Theme" parent="Base.V27.Crow.Theme" />""" in v27, v27)

        // API 28: shortEdges display cutout
        assertTrue(
            """<style name="Base.V28.Crow.Theme" parent="Base.V27.Crow.Theme">""" in v28,
            v28,
        )
        assertTrue(
            """<item name="android:windowLayoutInDisplayCutoutMode">shortEdges</item>""" in v28,
            v28,
        )
        assertTrue("""<style name="Crow.Theme" parent="Base.V28.Crow.Theme" />""" in v28, v28)

        // API 29: disable contrast enforcement
        assertTrue(
            """<style name="Base.V29.Crow.Theme" parent="Base.V28.Crow.Theme">""" in v29,
            v29,
        )
        assertTrue("""<item name="android:enforceStatusBarContrast">false</item>""" in v29, v29)
        assertTrue("""<item name="android:enforceNavigationBarContrast">false</item>""" in v29, v29)
        assertTrue("""<style name="Crow.Theme" parent="Base.V29.Crow.Theme" />""" in v29, v29)

        // API 30: always display cutout
        assertTrue(
            """<style name="Base.V30.Crow.Theme" parent="Base.V29.Crow.Theme">""" in v30,
            v30,
        )
        assertTrue(
            """<item name="android:windowLayoutInDisplayCutoutMode">always</item>""" in v30,
            v30,
        )
        assertTrue("""<style name="Crow.Theme" parent="Base.V30.Crow.Theme" />""" in v30, v30)

        // API 31: splash background only (no animated icon or icon background when splash is unset)
        assertTrue(
            """<style name="Base.V31.Crow.Theme" parent="Base.V30.Crow.Theme">""" in v31,
            v31,
        )
        assertTrue(
            """<item name="android:windowSplashScreenBackground">@color/crow_window_background</item>""" in
                v31,
            v31,
        )
        assertFalse("windowSplashScreenAnimatedIcon" in v31, v31)
        assertFalse("windowSplashScreenIconBackgroundColor" in v31, v31)
        assertTrue("""<style name="Crow.Theme" parent="Base.V31.Crow.Theme" />""" in v31, v31)
    }

    @Test
    fun backgroundDarkOverridesColorAndBarIconLuminanceInValuesNight() {
        val files =
            CrowThemeResources.files(
                CrowThemeConfig(
                    background = "#ffffff",
                    backgroundDark = "#09090b",
                )
            )
        assertTrue("values-night/crow_theme.xml" in files, files.keys.toString())

        val day = files.getValue("values/crow_theme.xml")
        assertTrue("""<color name="crow_window_background">#FFFFFF</color>""" in day, day)
        assertTrue("""<bool name="crow_light_system_bars">true</bool>""" in day, day)

        val night = files.getValue("values-night/crow_theme.xml")
        assertTrue("""<color name="crow_window_background">#09090B</color>""" in night, night)
        assertTrue("""<bool name="crow_light_system_bars">false</bool>""" in night, night)
        assertFalse(
            "<style" in night,
            "values-night must not redefine <style> or it would shadow values-v27..v33: $night",
        )

        // Inverted polarity: dark day background with light night background also computes each
        // independently.
        val inverted =
            CrowThemeResources.files(
                CrowThemeConfig(background = "#101012", backgroundDark = "#F4F4F5")
            )
        assertTrue(
            """<bool name="crow_light_system_bars">false</bool>""" in
                inverted.getValue("values/crow_theme.xml")
        )
        assertTrue(
            """<bool name="crow_light_system_bars">true</bool>""" in
                inverted.getValue("values-night/crow_theme.xml")
        )
    }

    @Test
    fun luminanceFollowsWcagRelativeLuminanceAndContrastCrossover() {
        assertEquals(0.0, CrowThemeResources.relativeLuminance("#000000"), 1e-9)
        assertEquals(1.0, CrowThemeResources.relativeLuminance("#FFFFFF"), 1e-9)
        assertTrue(abs(CrowThemeResources.relativeLuminance("#808080") - 0.2158605) < 1e-5)
        assertTrue(abs(CrowThemeResources.relativeLuminance("#09090B") - 0.00281) < 1e-4)
        // Alpha is ignored, matching crow.color.ColorContrast.relativeLuminance.
        assertEquals(
            CrowThemeResources.relativeLuminance("#F4F4F5"),
            CrowThemeResources.relativeLuminance("#80F4F4F5"),
            1e-9,
        )

        // WCAG contrast crossover is at Y = sqrt(0.0525) - 0.05 ≈ 0.1791 (#757575 < crossover <
        // #767676).
        assertFalse(CrowThemeResources.isLightBackground("#000000"))
        assertFalse(CrowThemeResources.isLightBackground("#09090B"))
        assertFalse(CrowThemeResources.isLightBackground("#1F1F23"))
        assertFalse(CrowThemeResources.isLightBackground("#757575"))
        assertTrue(CrowThemeResources.isLightBackground("#767676"))
        assertTrue(CrowThemeResources.isLightBackground("#808080"))
        assertTrue(CrowThemeResources.isLightBackground("#B8B8B8"))
        assertTrue(CrowThemeResources.isLightBackground("#F4F4F5"))
        assertTrue(CrowThemeResources.isLightBackground("#FFFFFF"))
    }

    @Test
    fun splashWithoutIconBackgroundGenerates288DpCanvasAnd192DpCircleMaskAndV31V33Attrs() {
        val files =
            CrowThemeResources.files(
                CrowThemeConfig(
                    background = "#FFFFFF",
                    backgroundDark = "#000000",
                    splash = true,
                    splashIcon = "@drawable/splash_icon",
                )
            )
        assertEquals(
            setOf(
                "values/crow_theme.xml",
                "values-night/crow_theme.xml",
                "values-v27/crow_theme.xml",
                "values-v28/crow_theme.xml",
                "values-v29/crow_theme.xml",
                "values-v30/crow_theme.xml",
                "values-v31/crow_theme.xml",
                "values-v33/crow_theme.xml",
                "drawable/crow_splash_icon.xml",
                "drawable/crow_splash_icon_mask.xml",
                "drawable/crow_splash_window_background.xml",
            ),
            files.keys,
        )

        val base = files.getValue("values/crow_theme.xml")
        assertTrue(
            """<item name="android:windowBackground">@drawable/crow_splash_window_background</item>""" in
                base,
            base,
        )
        assertTrue(
            """<item name="crowSplashBackground">@color/crow_window_background</item>""" in base,
            base,
        )
        assertTrue("""<item name="crowSplashIcon">@drawable/splash_icon</item>""" in base, base)
        assertFalse("crowSplashIconBackground" in base, base)
        assertFalse("crow_splash_icon_background" in base, base)

        val v31 = files.getValue("values-v31/crow_theme.xml")
        assertTrue(
            """<item name="android:windowBackground">@color/crow_window_background</item>""" in v31,
            v31,
        )
        assertTrue(
            """<item name="android:windowSplashScreenBackground">@color/crow_window_background</item>""" in
                v31,
            v31,
        )
        assertTrue(
            """<item name="android:windowSplashScreenAnimatedIcon">@drawable/crow_splash_icon</item>""" in
                v31,
            v31,
        )
        val masked = files.getValue("drawable/crow_splash_icon.xml")
        assertTrue("""<item android:drawable="@drawable/splash_icon" />""" in masked, masked)
        assertTrue(
            """<item android:drawable="@drawable/crow_splash_icon_mask" />""" in masked,
            masked,
        )
        assertFalse("windowSplashScreenIconBackgroundColor" in v31, v31)

        val v33 = files.getValue("values-v33/crow_theme.xml")
        assertTrue(
            """<style name="Base.V33.Crow.Theme" parent="Base.V31.Crow.Theme">""" in v33,
            v33,
        )
        assertTrue(
            """<item name="android:windowSplashScreenBehavior">icon_preferred</item>""" in v33,
            v33,
        )
        assertTrue("""<style name="Crow.Theme" parent="Base.V33.Crow.Theme" />""" in v33, v33)

        val layerList = files.getValue("drawable/crow_splash_window_background.xml")
        assertTrue(
            """<item android:drawable="@color/crow_window_background" />""" in layerList,
            layerList,
        )
        assertFalse("crow_splash_icon_background" in layerList, layerList)
        assertTrue(
            """android:width="288dp"""" in layerList && """android:height="288dp"""" in layerList,
            layerList,
        )
        assertTrue("""android:drawable="@drawable/splash_icon"""" in layerList, layerList)
        assertTrue(
            """android:width="412dp"""" in layerList && """android:height="412dp"""" in layerList,
            layerList,
        )
        assertTrue("""android:width="110dp"""" in layerList, layerList)
        assertTrue("""android:color="@color/crow_window_background"""" in layerList, layerList)

        // Verify the ring geometry mathematically: inner hole = 192dp, outer diameter >
        // 288*sqrt(2).
        val innerDiameter =
            CrowThemeResources.MASK_SIZE_DP_NO_BACKGROUND -
                2 * CrowThemeResources.MASK_STROKE_DP_NO_BACKGROUND
        assertEquals(192, innerDiameter)
        assertTrue(
            CrowThemeResources.MASK_SIZE_DP_NO_BACKGROUND >
                CrowThemeResources.ICON_CANVAS_DP_NO_BACKGROUND * sqrt(2.0)
        )
    }

    @Test
    fun splashWithIconBackgroundGenerates240DpCanvas160DpCircleAndMask() {
        val files =
            CrowThemeResources.files(
                CrowThemeConfig(
                    background = "#09090B",
                    splash = true,
                    splashIcon = "@mipmap/ic_launcher",
                    splashIconBackground = "#1f1f23",
                )
            )

        val base = files.getValue("values/crow_theme.xml")
        assertTrue("""<color name="crow_splash_icon_background">#1F1F23</color>""" in base, base)
        assertTrue(
            """<item name="crowSplashBackground">@color/crow_window_background</item>""" in base,
            base,
        )
        assertTrue("""<item name="crowSplashIcon">@mipmap/ic_launcher</item>""" in base, base)
        assertTrue(
            """<item name="crowSplashIconBackground">@color/crow_splash_icon_background</item>""" in
                base,
            base,
        )

        val v31 = files.getValue("values-v31/crow_theme.xml")
        assertTrue(
            """<item name="android:windowSplashScreenAnimatedIcon">@drawable/crow_splash_icon</item>""" in
                v31,
            v31,
        )
        assertTrue(
            """<item name="android:windowSplashScreenIconBackgroundColor">@color/crow_splash_icon_background</item>""" in
                v31,
            v31,
        )

        val layerList = files.getValue("drawable/crow_splash_window_background.xml")
        val bgCircleIdx = layerList.indexOf("""@color/crow_splash_icon_background""")
        val iconIdx = layerList.indexOf("""android:drawable="@mipmap/ic_launcher"""")
        val maskIdx = layerList.indexOf("""android:width="92dp"""")
        assertTrue(
            bgCircleIdx in 0 until iconIdx && iconIdx < maskIdx,
            "Layer order must be background -> iconBackground circle -> icon -> clip ring:\n$layerList",
        )
        assertTrue(
            """android:width="160dp"""" in layerList && """android:height="160dp"""" in layerList,
            layerList,
        )
        assertTrue(
            """android:width="240dp"""" in layerList && """android:height="240dp"""" in layerList,
            layerList,
        )
        assertTrue(
            """android:width="344dp"""" in layerList && """android:height="344dp"""" in layerList,
            layerList,
        )
        assertTrue("""android:width="92dp"""" in layerList, layerList)

        val innerDiameter =
            CrowThemeResources.MASK_SIZE_DP_WITH_BACKGROUND -
                2 * CrowThemeResources.MASK_STROKE_DP_WITH_BACKGROUND
        assertEquals(160, innerDiameter)
        assertTrue(
            CrowThemeResources.MASK_SIZE_DP_WITH_BACKGROUND >
                CrowThemeResources.ICON_CANVAS_DP_WITH_BACKGROUND * sqrt(2.0)
        )
    }

    @Test
    fun splashWithoutResolvedIconOmitsLayerListAndAnimatedIconButKeepsV33AndCrowAttrs() {
        val files =
            CrowThemeResources.files(
                CrowThemeConfig(
                    background = "#09090B",
                    splash = true,
                    splashIcon = null,
                    splashIconBackground = "#1F1F23",
                )
            )
        assertFalse("drawable/crow_splash_window_background.xml" in files, files.keys.toString())
        assertTrue("values-v33/crow_theme.xml" in files, files.keys.toString())
        val base = files.getValue("values/crow_theme.xml")
        assertTrue(
            """<item name="android:windowBackground">@color/crow_window_background</item>""" in
                base,
            base,
        )
        assertTrue(
            """<item name="crowSplashBackground">@color/crow_window_background</item>""" in base,
            base,
        )
        assertTrue(
            """<item name="crowSplashIconBackground">@color/crow_splash_icon_background</item>""" in
                base,
            base,
        )
        assertFalse("crowSplashIcon\"" in base, base)
        val v31 = files.getValue("values-v31/crow_theme.xml")
        assertFalse("windowSplashScreenAnimatedIcon" in v31, v31)
        assertTrue("windowSplashScreenIconBackgroundColor" in v31, v31)
    }

    @Test
    fun colorAndIconRefValidationRejectsMalformedValues() {
        for (ok in listOf("#000000", "#0B0B0C", "#FF0B0B0C")) assertTrue(
            CrowThemeResources.isColor(ok),
            ok,
        )
        for (bad in listOf("black", "#000", "0B0B0C", "#0B0B0CZ", "#FF0B0B0C00")) {
            assertFalse(CrowThemeResources.isColor(bad), bad)
            assertFailsWith<IllegalArgumentException> { CrowThemeResources.files(bad) }
            assertFailsWith<IllegalArgumentException> {
                CrowThemeResources.files(
                    CrowThemeConfig(background = "#000000", backgroundDark = bad)
                )
            }
            assertFailsWith<IllegalArgumentException> {
                CrowThemeResources.files(
                    CrowThemeConfig(
                        background = "#000000",
                        splash = true,
                        splashIconBackground = bad,
                    )
                )
            }
        }

        for (ok in listOf("@drawable/splash_icon", "@mipmap/ic_launcher", "@drawable/_mark_2")) {
            assertTrue(CrowThemeResources.isIconRef(ok), ok)
        }
        for (bad in
            listOf(
                "",
                "res/drawable/icon.png",
                "drawable/icon",
                "@color/bg",
                "@drawable/",
                "@drawable/1bad",
                "@drawable/my icon",
                "@drawable/a-b",
            )) {
            assertFalse(CrowThemeResources.isIconRef(bad), bad)
            assertFailsWith<IllegalArgumentException> {
                CrowThemeResources.files(
                    CrowThemeConfig(background = "#000000", splash = true, splashIcon = bad)
                )
            }
        }
    }

    @Test
    fun crowJsoncAndTomlParseBackgroundDarkAndSplashAndValidateAllRules() {
        val defaulted =
            ManifestLoader.parseString(
                """{"name": "demo", "package": "com.example.demo"}""",
                ManifestFormat.Jsonc,
            )
        assertEquals(CrowThemeResources.THEME, defaulted.android.theme)
        assertEquals(CrowThemeResources.DEFAULT_BACKGROUND, defaulted.android.background)
        assertEquals(null, defaulted.android.backgroundDark)
        assertEquals(null, defaulted.android.splash)
        val defaultAndroidNode =
            defaulted.toCanonicalConfigNode().entries["android"] as ConfigNode.ObjectNode
        assertFalse(
            "backgroundDark" in defaultAndroidNode.entries,
            "Unset backgroundDark must stay out of canonical hash",
        )
        assertFalse(
            "splash" in defaultAndroidNode.entries,
            "Unset splash must stay out of canonical hash",
        )

        val jsonc =
            """
            {
              "name": "demo",
              "package": "com.example.demo",
              "android": {
                "background": "#FFFFFF",
                "backgroundDark": "#09090B",
                "splash": {
                  "icon": "@drawable/splash_icon",
                  "iconBackground": "#1F1F23"
                }
              }
            }
            """
                .trimIndent()
        val toml =
            """
            name = "demo"
            package = "com.example.demo"

            [android]
            background = "#FFFFFF"
            backgroundDark = "#09090B"

            [android.splash]
            icon = "@drawable/splash_icon"
            iconBackground = "#1F1F23"
            """
                .trimIndent()
        val fromJsonc = ManifestLoader.parseString(jsonc, ManifestFormat.Jsonc)
        val fromToml = ManifestLoader.parseString(toml, ManifestFormat.Toml)
        assertEquals(fromJsonc, fromToml)
        assertEquals(fromJsonc.manifestHash(), fromToml.manifestHash())
        assertEquals("#FFFFFF", fromJsonc.android.background)
        assertEquals("#09090B", fromJsonc.android.backgroundDark)
        assertEquals("@drawable/splash_icon", fromJsonc.android.splash?.icon)
        assertEquals("#1F1F23", fromJsonc.android.splash?.iconBackground)

        // Canonical round-trip preserves backgroundDark and splash.
        val canonical = fromJsonc.toCanonicalConfigNode()
        assertEquals(fromJsonc, ManifestLoader.decode(canonical))

        // Invalid background / backgroundDark / splash.icon / splash.iconBackground
        val badBg =
            assertFailsWith<ManifestValidationException> {
                ManifestLoader.parseString(
                    """{"name": "demo", "package": "com.example.demo", "android": {"background": "dark"}}""",
                    ManifestFormat.Jsonc,
                )
            }
        assertTrue(
            badBg.issues.any {
                it.pathString == "android.background" && it.code == "invalid_regex"
            },
            badBg.message,
        )

        val badDark =
            assertFailsWith<ManifestValidationException> {
                ManifestLoader.parseString(
                    """{"name": "demo", "package": "com.example.demo", "android": {"backgroundDark": "#FFF"}}""",
                    ManifestFormat.Jsonc,
                )
            }
        assertTrue(
            badDark.issues.any {
                it.pathString == "android.backgroundDark" && it.code == "invalid_regex"
            },
            badDark.message,
        )

        val badIcon =
            assertFailsWith<ManifestValidationException> {
                ManifestLoader.parseString(
                    """{"name": "demo", "package": "com.example.demo", "android": {"splash": {"icon": "res/icon.png"}}}""",
                    ManifestFormat.Jsonc,
                )
            }
        assertTrue(
            badIcon.issues.any {
                it.pathString == "android.splash.icon" && it.code == "invalid_regex"
            },
            badIcon.message,
        )

        val badIconBg =
            assertFailsWith<ManifestValidationException> {
                ManifestLoader.parseString(
                    """{"name": "demo", "package": "com.example.demo", "android": {"splash": {"iconBackground": "red"}}}""",
                    ManifestFormat.Jsonc,
                )
            }
        assertTrue(
            badIconBg.issues.any {
                it.pathString == "android.splash.iconBackground" && it.code == "invalid_regex"
            },
            badIconBg.message,
        )

        // Custom android.theme together with android.splash is rejected; explicit @style/Crow.Theme
        // is allowed.
        val customThemeWithSplash =
            assertFailsWith<ManifestValidationException> {
                ManifestLoader.parseString(
                    """{"name": "demo", "package": "com.example.demo", "android": {"theme": "@style/MyTheme", "splash": {"icon": "@mipmap/ic_launcher"}}}""",
                    ManifestFormat.Jsonc,
                )
            }
        assertTrue(
            customThemeWithSplash.issues.any {
                it.pathString == "android.splash" && it.code == "forbidden"
            },
            customThemeWithSplash.message,
        )

        val crowThemeWithSplash =
            ManifestLoader.parseString(
                """{"name": "demo", "package": "com.example.demo", "android": {"theme": "@style/Crow.Theme", "splash": {}}}""",
                ManifestFormat.Jsonc,
            )
        assertEquals(CrowThemeResources.THEME, crowThemeWithSplash.android.theme)
        assertTrue(crowThemeWithSplash.android.splash != null)

        // Unknown key inside android.splash fails with file:line:col span.
        val unknownSplashKey =
            assertFailsWith<ManifestValidationException> {
                ManifestLoader.parseString(
                    """{"name": "demo", "package": "com.example.demo", "android": {"splash": {"branding": "@drawable/brand"}}}""",
                    ManifestFormat.Jsonc,
                    "crow.jsonc",
                )
            }
        assertTrue(
            "android.splash.branding" in unknownSplashKey.message.orEmpty(),
            unknownSplashKey.message,
        )
    }

    /**
     * Android 12–13 and skins such as MIUI draw a static icon as a square: Crow masks it to the
     * circle.
     */
    @Test
    fun staticSplashIconsGetAScalableCircularMaskSizedToTheCanvas() {
        for ((iconBg, size) in listOf(null to 288, "#FF336699" to 240)) {
            val files =
                CrowThemeResources.files(
                    CrowThemeConfig(
                        background = "#09090B",
                        splash = true,
                        splashIcon = "@drawable/mark",
                        splashIconBackground = iconBg,
                    )
                )
            val mask = files.getValue("drawable/crow_splash_icon_mask.xml")
            val c = size / 2
            val r = size / 3 // the visible circle: the canvas inset by a sixth on each side
            assertTrue("""android:viewportWidth="$size"""" in mask, mask)
            assertTrue("""android:fillType="evenOdd"""" in mask, mask)
            assertTrue("""android:fillColor="@color/crow_window_background"""" in mask, mask)
            assertTrue(
                "M0,0H${size}V${size}H0ZM$c,${c - r}A$r,$r 0,1 1,$c,${c + r}A$r,$r 0,1 1,$c,${c - r}Z" in
                    mask,
                mask,
            )
        }
    }

    @Test
    fun anAnimatedSplashIconIsLeftUnwrappedSoThePlatformCanAnimateIt() {
        val files =
            CrowThemeResources.files(
                CrowThemeConfig(
                    background = "#09090B",
                    splash = true,
                    splashIcon = "@drawable/anim",
                    splashIconAnimated = true,
                )
            )
        val v31 = files.getValue("values-v31/crow_theme.xml")
        assertTrue(
            """<item name="android:windowSplashScreenAnimatedIcon">@drawable/anim</item>""" in v31,
            v31,
        )
        assertFalse("drawable/crow_splash_icon.xml" in files)
        assertFalse("drawable/crow_splash_icon_mask.xml" in files)
    }

    @Test
    fun animatedVectorIconsAreDetectedFromTheirResourceFile() {
        val res = java.nio.file.Files.createTempDirectory("crow-res").toFile()
        try {
            java.io.File(res, "drawable").mkdirs()
            java.io
                .File(res, "drawable/anim.xml")
                .writeText(
                    """
                    |<?xml version="1.0" encoding="utf-8"?>
                    |<!-- a splash icon -->
                    |<animated-vector xmlns:android="http://schemas.android.com/apk/res/android" android:drawable="@drawable/still" />
                    |"""
                        .trimMargin()
                )
            java.io
                .File(res, "drawable/still.xml")
                .writeText(
                    """<vector xmlns:android="http://schemas.android.com/apk/res/android" />"""
                )
            assertTrue(CrowThemeResources.isAnimatedVectorIcon(res, "@drawable/anim"))
            assertFalse(CrowThemeResources.isAnimatedVectorIcon(res, "@drawable/still"))
            assertFalse(CrowThemeResources.isAnimatedVectorIcon(res, "@mipmap/ic_launcher"))
            assertFalse(CrowThemeResources.isAnimatedVectorIcon(res, "@drawable/missing"))
            assertFalse(CrowThemeResources.isAnimatedVectorIcon(null, "@drawable/anim"))
        } finally {
            res.deleteRecursively()
        }
    }
}
