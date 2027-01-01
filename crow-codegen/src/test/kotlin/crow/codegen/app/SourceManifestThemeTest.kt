package crow.codegen.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SourceManifestThemeTest {
    private fun manifest(application: String, activities: String = ""): String =
        """
        <manifest xmlns:android="http://schemas.android.com/apk/res/android">
            <application $application>
                $activities
            </application>
        </manifest>
        """
            .trimIndent()

    private val launcher =
        """
        <intent-filter>
            <action android:name="android.intent.action.MAIN" />
            <category android:name="android.intent.category.LAUNCHER" />
        </intent-filter>
        """
            .trimIndent()

    @Test
    fun noManifestOrNoThemePasses() {
        checkSourceManifestTheme(null, CrowThemeResources.THEME)
        checkSourceManifestTheme("  ", CrowThemeResources.THEME)
        checkSourceManifestTheme(manifest("""android:label="App""""), CrowThemeResources.THEME)
    }

    @Test
    fun manifestThemeEqualToConfiguredPasses() {
        checkSourceManifestTheme(
            manifest("""android:theme="@style/Crow.Theme""""),
            CrowThemeResources.THEME,
        )
        checkSourceManifestTheme(manifest("""android:theme="@style/Mine""""), "@style/Mine")
    }

    @Test
    fun applicationThemeReplacingCrowThemeFailsWithTheFix() {
        val e =
            assertFailsWith<CrowAppException> {
                checkSourceManifestTheme(
                    manifest("""android:theme="@android:style/Theme.Material.NoActionBar""""),
                    CrowThemeResources.THEME,
                )
            }
        val message = e.errors.single()
        assertTrue("<application>" in message, message)
        assertTrue(
            "android.background, android.backgroundDark and android.splash" in message,
            message,
        )
        assertTrue(
            "\"android\": { \"theme\": \"@android:style/Theme.Material.NoActionBar\" }" in message,
            message,
        )
    }

    @Test
    fun withoutCrowJsoncTheErrorNamesTheBuildScriptOnly() {
        val xml = manifest("""android:theme="@style/Mine"""")
        val replaced =
            assertFailsWith<CrowAppException> {
                checkSourceManifestTheme(xml, CrowThemeResources.THEME, usesCrowJsonc = false)
            }
        assertTrue("crowApp { theme.set(\"@style/Mine\") }" in replaced.errors.single())
        val different =
            assertFailsWith<CrowAppException> {
                checkSourceManifestTheme(xml, "@style/Other", usesCrowJsonc = false)
            }
        assertTrue("crowApp { theme } is \"@style/Other\"" in different.errors.single())
        for (e in replaced.errors + different.errors) assertTrue("crow.jsonc" !in e, e)
    }

    @Test
    fun applicationThemeDisagreeingWithCustomConfiguredThemeFails() {
        val e =
            assertFailsWith<CrowAppException> {
                checkSourceManifestTheme(manifest("""android:theme="@style/A""""), "@style/B")
            }
        val message = e.errors.single()
        assertTrue("crow.jsonc android.theme is \"@style/B\"" in message, message)
        assertTrue("Set the theme in one place" in message, message)
    }

    @Test
    fun launcherActivityThemeFailsButOtherActivitiesMayHaveTheirOwn() {
        val other =
            """
            <activity android:name=".Picker" android:theme="@style/Translucent">
                <intent-filter>
                    <action android:name="android.intent.action.VIEW" />
                    <category android:name="android.intent.category.LAUNCHER" />
                </intent-filter>
            </activity>
            """
                .trimIndent()
        checkSourceManifestTheme(manifest("", other), CrowThemeResources.THEME)

        val main =
            """<activity android:name=".Main" android:theme="@style/Other">$launcher</activity>"""
        val e =
            assertFailsWith<CrowAppException> {
                checkSourceManifestTheme(manifest("", other + main), CrowThemeResources.THEME)
            }
        assertTrue("<activity android:name=\".Main\">" in e.errors.single(), e.errors.single())
    }

    @Test
    fun reportsApplicationAndLauncherTogether() {
        val main =
            """<activity android:name=".Main" android:theme="@style/Other">$launcher</activity>"""
        val e =
            assertFailsWith<CrowAppException> {
                checkSourceManifestTheme(
                    manifest("""android:theme="@style/Other"""", main),
                    CrowThemeResources.THEME,
                )
            }
        assertEquals(2, e.errors.size)
    }

    @Test
    fun themeInsideACommentIsIgnored() {
        checkSourceManifestTheme(
            """
            <manifest xmlns:android="http://schemas.android.com/apk/res/android">
                <!-- <application android:theme="@style/Old"> -->
                <application />
            </manifest>
            """
                .trimIndent(),
            CrowThemeResources.THEME,
        )
    }

    @Test
    fun malformedXmlIsLeftToTheMerger() {
        checkSourceManifestTheme("<manifest><application android:theme=", CrowThemeResources.THEME)
    }

    @Test
    fun overlayAddsTheThemeOnlyWhenTheManifestHasNone() {
        val withTheme =
            renderCrowManifest(
                buildSourceManifestOverlayModel(
                    theme = CrowThemeResources.THEME,
                    permissions = listOf("android.permission.INTERNET"),
                    backgroundAudio = false,
                    system = CrowSystemManifestConfig(),
                    existingAppAttrs = setOf("android:label"),
                )
            )
        assertTrue("""<application android:theme="@style/Crow.Theme" />""" in withTheme, withTheme)
        assertTrue("android.permission.INTERNET" in withTheme, withTheme)

        val without =
            renderCrowManifest(
                buildSourceManifestOverlayModel(
                    theme = CrowThemeResources.THEME,
                    permissions = emptyList(),
                    backgroundAudio = false,
                    system = CrowSystemManifestConfig(),
                    existingAppAttrs = setOf("android:theme"),
                )
            )
        assertTrue("android:theme" !in without, without)
    }
}
