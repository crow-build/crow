package crow.ui.test

import android.graphics.BitmapFactory
import crow.runtime.LocalAppHost
import crow.signals.getValue
import crow.signals.provideDelegate
import crow.ui.Box
import crow.ui.Modifier
import crow.ui.background
import crow.ui.fillMaxSize
import crow.ui.systemDarkTheme
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class HeadlessDarkThemeTest {
    @Test
    fun darkThemeTrueMountsDarkFromFrameZero() {
        val darkColor = 0xFF121212.toInt()
        val lightColor = 0xFFFAFAFA.toInt()
        var initialSystemDark: Boolean? = null
        var initialHostDark: Boolean? = null

        headless(widthDp = 64, heightDp = 64, density = 1f, darkTheme = true) {
                val dark = systemDarkTheme()
                val host = LocalAppHost.current
                initialSystemDark = dark.peek()
                initialHostDark = host?.config?.isDarkTheme?.peek()
                val bg by { if (dark.value) darkColor else lightColor }
                Box(Modifier.fillMaxSize().background(bg))
            }
            .use { app ->
                assertEquals(true, initialSystemDark, "systemDarkTheme() should be true at mount")
                assertEquals(
                    true,
                    initialHostDark,
                    "LocalAppHost.config.isDarkTheme should be true at mount",
                )
                assertTrue(app.appHost.config.isDarkTheme.peek())

                val file = File.createTempFile("crow-dark-", ".png")
                try {
                    app.png(file)
                    val bmp = BitmapFactory.decodeFile(file.absolutePath)
                    assertNotNull(bmp)
                    assertEquals(darkColor, bmp.getPixel(32, 32))
                    bmp.recycle()
                } finally {
                    file.delete()
                }
            }
    }

    @Test
    fun darkThemeDefaultsLightAndFlipsLiveWithSetDarkTheme() {
        val darkColor = 0xFF101820.toInt()
        val lightColor = 0xFFF5F5F5.toInt()
        var systemDarkRead: crow.signals.Read<Boolean>? = null

        headless(widthDp = 64, heightDp = 64, density = 1f) {
                val dark = systemDarkTheme()
                systemDarkRead = dark
                val bg by { if (dark.value) darkColor else lightColor }
                Box(Modifier.fillMaxSize().background(bg))
            }
            .use { app ->
                assertFalse(app.appHost.config.isDarkTheme.peek())
                assertEquals(false, systemDarkRead?.peek())

                val lightPng = File.createTempFile("crow-light-", ".png")
                val darkPng = File.createTempFile("crow-flipped-dark-", ".png")
                try {
                    app.png(lightPng)
                    val lightBmp = BitmapFactory.decodeFile(lightPng.absolutePath)
                    assertNotNull(lightBmp)
                    assertEquals(lightColor, lightBmp.getPixel(32, 32))
                    lightBmp.recycle()

                    app.setDarkTheme(true)
                    assertTrue(app.appHost.config.isDarkTheme.peek())
                    assertEquals(true, systemDarkRead?.peek())

                    app.png(darkPng)
                    val darkBmp = BitmapFactory.decodeFile(darkPng.absolutePath)
                    assertNotNull(darkBmp)
                    assertEquals(darkColor, darkBmp.getPixel(32, 32))
                    darkBmp.recycle()
                } finally {
                    lightPng.delete()
                    darkPng.delete()
                }
            }
    }
}
