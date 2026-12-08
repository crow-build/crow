package crow.system

import android.app.Activity
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import crow.router.Route
import crow.runtime.EXTRA_SHORTCUT_ID
import crow.runtime.reportShortcutUsed
import crow.signals.effect
import crow.signals.flush
import crow.signals.runWithOwner
import crow.ui.node.CrowApplication
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowShortcutManager
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 34])
class AndroidShortcutsTest {

    class TestShortcutsApp : CrowApplication()

    class ForegroundProbeActivity : Activity()

    private data class ChatRoute(val id: Long) : Route {
        override val url: String = "/chats/$id?from=shortcut"
    }

    @After
    fun tearDown() {
        SystemLog.sink = null
    }

    private fun samplePngBytes(color: Int, width: Int = 64, height: Int = 32): ByteArray {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(color)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        bmp.recycle()
        return out.toByteArray()
    }

    @Test
    @Config(application = TestShortcutsApp::class)
    fun processHostResolvesAndroidShortcutsAndEnforcesBudgetAndOrdering() {
        val app = RuntimeEnvironment.getApplication() as TestShortcutsApp
        val sm = app.getSystemService(ShortcutManager::class.java)
        val shadowSm = shadowOf(sm)
        shadowSm.setMaxShortcutCountPerActivity(4)
        shadowSm.setManifestShortcuts(
            listOf(
                ShortcutInfo.Builder(app, "static_glass")
                    .setShortLabel("Glass")
                    .setIntent(Intent(Intent.ACTION_VIEW, Uri.parse("crow://showcase/glass")))
                    .build()
            )
        )

        val shortcuts = app.processHost.shortcuts
        assertTrue(shortcuts is AndroidShortcuts, "Expected AndroidShortcuts on CrowApplication")
        assertEquals(3, shortcuts.maxDynamicCount)

        val applied =
            shortcuts.setDynamic(
                listOf(
                    Shortcut(
                        id = "third",
                        shortLabel = "Third",
                        target = ShortcutTarget.Uri("crow://third"),
                        rank = 10,
                    ),
                    Shortcut(
                        id = "first",
                        shortLabel = "First",
                        target = ShortcutTarget.Route(ChatRoute(42L)),
                        longLabel = "Open Chat 42",
                        disabledMessage = "Chat gone",
                        icon = ShortcutIcon.Monogram("ch", backgroundColor = Color.BLUE),
                        rank = 1,
                    ),
                    Shortcut(
                        id = "second",
                        shortLabel = "Second",
                        target = ShortcutTarget.Uri("crow://second"),
                        icon = ShortcutIcon.Resource(android.R.drawable.ic_menu_add),
                        rank = 1,
                    ),
                    Shortcut(
                        id = "dropped",
                        shortLabel = "Dropped",
                        target = ShortcutTarget.Uri("crow://dropped"),
                        rank = 99,
                    ),
                )
            )
        assertTrue(applied)

        val published = sm.dynamicShortcuts.sortedBy { it.rank }
        assertEquals(listOf("first", "second", "third"), published.map { it.id })
        assertEquals(listOf(0, 1, 2), published.map { it.rank })

        val firstInfo = published[0]
        assertEquals("First", firstInfo.shortLabel?.toString())
        assertEquals("Open Chat 42", firstInfo.longLabel?.toString())
        assertEquals("Chat gone", firstInfo.disabledMessage?.toString())
        assertEquals(Intent.ACTION_VIEW, firstInfo.intent?.action)
        assertEquals("crow-shortcut://chats/42?from=shortcut", firstInfo.intent?.dataString)
        assertEquals("first", firstInfo.intent?.getStringExtra(EXTRA_SHORTCUT_ID))
        assertEquals(app.packageName, firstInfo.intent?.`package` ?: firstInfo.intent?.component?.packageName)
        assertTrue(
            ((firstInfo.intent?.flags ?: 0) and Intent.FLAG_ACTIVITY_SINGLE_TOP) != 0,
            "Dynamic shortcut intent should include FLAG_ACTIVITY_SINGLE_TOP",
        )

        // Remove one, then remove all.
        shortcuts.remove(listOf("second"))
        assertEquals(listOf("first", "third"), sm.dynamicShortcuts.sortedBy { it.rank }.map { it.id })
        shortcuts.removeAll()
        assertTrue(sm.dynamicShortcuts.isEmpty())
        ShadowLooper.idleMainLooper()
    }

    @Test
    @Config(application = TestShortcutsApp::class)
    fun reportUsedAndProcessHostHookRecordUsageInShortcutManager() {
        val app = RuntimeEnvironment.getApplication() as TestShortcutsApp
        val sm = app.getSystemService(ShortcutManager::class.java)
        val shadowSm = shadowOf(sm)
        val shortcuts = app.processHost.shortcuts

        shortcuts.reportUsed("chat:1")
        assertTrue(app.processHost.reportShortcutUsed("chat:2"))

        assertEquals(listOf("chat:1", "chat:2"), shadowSm.reportedShortcutsUsed)
    }

    @Test
    @Config(application = TestShortcutsApp::class)
    fun requestPinUpdatesPinnedIdsReactivelyHandlesAlreadyPinnedAndDisables() {
        val app = RuntimeEnvironment.getApplication() as TestShortcutsApp
        val sm = app.getSystemService(ShortcutManager::class.java)
        val shadowSm = shadowOf(sm)
        val shortcuts = app.processHost.shortcuts

        val pinnedHistory = ArrayList<Set<String>>()
        runWithOwner(app.processHost.owner) {
            effect({ shortcuts.pinnedIds.value }) { ids, _ -> pinnedHistory += ids }
        }
        flush()
        assertEquals(listOf(emptySet()), pinnedHistory)

        val target =
            Shortcut(
                id = "pin_1",
                shortLabel = "Pinned",
                target = ShortcutTarget.Uri("crow://pinned/1"),
                icon = ShortcutIcon.Monogram("P1", backgroundColor = Color.MAGENTA),
            )

        // Unsupported launcher -> ShortcutPinResult.Unsupported.
        shadowSm.setIsRequestPinShortcutSupported(false)
        assertFalse(shortcuts.isPinSupported)
        assertEquals(ShortcutPinResult.Unsupported, shortcuts.requestPin(target))

        // Supported launcher -> Requested; ShadowShortcutManager adds to pinnedShortcuts and fires
        // IntentSender callback broadcast so pinnedIds refreshes reactively.
        shadowSm.setIsRequestPinShortcutSupported(true)
        assertTrue(shortcuts.isPinSupported)
        assertEquals(ShortcutPinResult.Requested, shortcuts.requestPin(target))
        ShadowLooper.idleMainLooper()
        flush()

        assertTrue("pin_1" in sm.pinnedShortcuts.map { it.id })
        assertEquals(setOf("pin_1"), shortcuts.pinnedIds.peek())
        assertEquals(listOf(emptySet(), setOf("pin_1")), pinnedHistory)

        // Second requestPin for an already-pinned id returns AlreadyPinned.
        assertEquals(ShortcutPinResult.AlreadyPinned, shortcuts.requestPin(target))

        // Disable moves the pinned shortcut from activePinnedShortcuts into disabledPinnedShortcuts
        // in Robolectric's ShadowShortcutManager.
        shortcuts.disable(listOf("pin_1"), "No longer available")
        val activePinned =
            ReflectionHelpers.getStaticField<Map<String, ShortcutInfo>>(
                ShadowShortcutManager::class.java,
                "activePinnedShortcuts",
            )
        val disabledPinned =
            ReflectionHelpers.getStaticField<Map<String, ShortcutInfo>>(
                ShadowShortcutManager::class.java,
                "disabledPinnedShortcuts",
            )
        assertFalse("pin_1" in activePinned, "Disabled pinned shortcut must leave activePinnedShortcuts")
        assertTrue("pin_1" in disabledPinned, "Disabled pinned shortcut must enter disabledPinnedShortcuts")
        ShadowLooper.idleMainLooper()
    }

    @Test
    @Config(application = TestShortcutsApp::class)
    fun rateLimitingDefersDynamicSyncUntilProcessReturnsToForeground() {
        val app = RuntimeEnvironment.getApplication() as TestShortcutsApp
        val sm = app.getSystemService(ShortcutManager::class.java)
        shadowOf(sm).setMaxShortcutCountPerActivity(5)

        var simulatedRateLimited = true
        val androidShortcuts =
            AndroidShortcuts(
                process = app.processHost,
                context = app,
                isRateLimiting = { simulatedRateLimited },
            )
        try {
            // While backgrounded and rate-limited, setDynamic defers and returns false.
            assertFalse(app.processHost.isForeground.peek())
            assertFalse(
                androidShortcuts.setDynamic(
                    listOf(
                        Shortcut("s1", "One", ShortcutTarget.Uri("crow://1")),
                        Shortcut("s2", "Two", ShortcutTarget.Uri("crow://2")),
                    )
                )
            )
            assertTrue(sm.dynamicShortcuts.isEmpty())

            // Removing s1 while deferred must filter it before foreground flush.
            androidShortcuts.remove(listOf("s1"))

            // Returning to foreground lifts rate limit and flushes the remaining deferred list.
            simulatedRateLimited = false
            val actCtrl = Robolectric.buildActivity(ForegroundProbeActivity::class.java).setup()
            assertTrue(app.processHost.isForeground.peek())
            assertEquals(listOf("s2"), sm.dynamicShortcuts.map { it.id })
            actCtrl.pause().stop().destroy()
        } finally {
            androidShortcuts.close()
        }
    }

    @Test
    @Config(application = TestShortcutsApp::class)
    fun shortcutIconsBuildAdaptiveBitmapsAndResourceIconsCleanly() {
        val app = RuntimeEnvironment.getApplication() as TestShortcutsApp

        // 1. Resource icon.
        val resIcon =
            AndroidShortcuts.buildShortcutIcon(
                app,
                ShortcutIcon.Resource(android.R.drawable.ic_menu_search),
            )
        assertNotNull(resIcon)
        if (Build.VERSION.SDK_INT >= 28) {
            assertEquals(Icon.TYPE_RESOURCE, resIcon.type)
        }

        // 2. Monogram bitmap dimensions, background fill, and 2-char formatting.
        assertEquals("DS", AndroidShortcuts.formatMonogramText("  ds  "))
        assertEquals("AL", AndroidShortcuts.formatMonogramText("Alice"))
        assertEquals("H", AndroidShortcuts.formatMonogramText("h"))
        val monoBmp =
            AndroidShortcuts.renderMonogramBitmap(
                ShortcutIcon.Monogram("DS", backgroundColor = 0xFF4F46E5.toInt())
            )
        assertEquals(AndroidShortcuts.ADAPTIVE_ICON_SIZE_PX, monoBmp.width)
        assertEquals(AndroidShortcuts.ADAPTIVE_ICON_SIZE_PX, monoBmp.height)
        assertEquals(0xFF4F46E5.toInt(), monoBmp.getPixel(0, 0))
        monoBmp.recycle()

        val monoIcon =
            AndroidShortcuts.buildShortcutIcon(
                app,
                ShortcutIcon.Monogram("DS", backgroundColor = 0xFF4F46E5.toInt()),
            )
        assertNotNull(monoIcon)
        if (Build.VERSION.SDK_INT >= 28) {
            assertEquals(Icon.TYPE_ADAPTIVE_BITMAP, monoIcon.type)
        }

        // 3. AdaptiveImage bytes & AdaptiveFile path.
        val png = samplePngBytes(Color.GREEN)
        val imgIcon = AndroidShortcuts.buildShortcutIcon(app, ShortcutIcon.AdaptiveImage(png))
        assertNotNull(imgIcon)
        if (Build.VERSION.SDK_INT >= 28) {
            assertEquals(Icon.TYPE_ADAPTIVE_BITMAP, imgIcon.type)
        }

        val tmpFile = File.createTempFile("crow-shortcut-icon", ".png", app.cacheDir)
        try {
            tmpFile.writeBytes(png)
            val fileIcon =
                AndroidShortcuts.buildShortcutIcon(app, ShortcutIcon.AdaptiveFile(tmpFile.path))
            assertNotNull(fileIcon)
            if (Build.VERSION.SDK_INT >= 28) {
                assertEquals(Icon.TYPE_ADAPTIVE_BITMAP, fileIcon.type)
            }
        } finally {
            tmpFile.delete()
        }
    }

    @Test
    @Config(application = TestShortcutsApp::class)
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun adaptiveImageAndFileDownsampleCenterCropAndHandleCorruptInputs() {
        val app = RuntimeEnvironment.getApplication() as TestShortcutsApp

        assertEquals(1, AndroidShortcuts.computeInSampleSize(100, 100))
        assertEquals(1, AndroidShortcuts.computeInSampleSize(431, 1000))
        assertEquals(2, AndroidShortcuts.computeInSampleSize(1024, 512))
        assertEquals(8, AndroidShortcuts.computeInSampleSize(2048, 2048))
        assertEquals(1, AndroidShortcuts.computeInSampleSize(0, 0))

        // 1024x512 image: red outer strips (x < 256 or x >= 768), green 512x512 center square.
        val wide = Bitmap.createBitmap(1024, 512, Bitmap.Config.ARGB_8888)
        wide.eraseColor(Color.RED)
        val canvas = android.graphics.Canvas(wide)
        val greenPaint = android.graphics.Paint().apply { color = Color.GREEN }
        canvas.drawRect(256f, 0f, 768f, 512f, greenPaint)
        val out = ByteArrayOutputStream()
        wide.compress(Bitmap.CompressFormat.PNG, 100, out)
        wide.recycle()
        val widePng = out.toByteArray()

        val croppedBytes = AndroidShortcuts.decodeAdaptiveBitmapFromBytes(widePng)
        assertNotNull(croppedBytes)
        assertEquals(AndroidShortcuts.ADAPTIVE_ICON_SIZE_PX, croppedBytes.width)
        assertEquals(AndroidShortcuts.ADAPTIVE_ICON_SIZE_PX, croppedBytes.height)
        assertEquals(Color.GREEN, croppedBytes.getPixel(0, 0))
        assertEquals(Color.GREEN, croppedBytes.getPixel(108, 108))
        assertEquals(Color.GREEN, croppedBytes.getPixel(215, 215))
        croppedBytes.recycle()

        val tmpFile = File.createTempFile("crow-shortcut-wide", ".png", app.cacheDir)
        try {
            tmpFile.writeBytes(widePng)
            val croppedFile = AndroidShortcuts.decodeAdaptiveBitmapFromFile(tmpFile.path)
            assertNotNull(croppedFile)
            assertEquals(AndroidShortcuts.ADAPTIVE_ICON_SIZE_PX, croppedFile.width)
            assertEquals(AndroidShortcuts.ADAPTIVE_ICON_SIZE_PX, croppedFile.height)
            assertEquals(Color.GREEN, croppedFile.getPixel(0, 0))
            assertEquals(Color.GREEN, croppedFile.getPixel(108, 108))
            croppedFile.recycle()
        } finally {
            tmpFile.delete()
        }

        // Corrupt bytes & missing file log warnings and return null cleanly.
        val warnings = ArrayList<String>()
        SystemLog.sink = { _, _, msg, _ -> warnings += msg }
        assertNull(
            AndroidShortcuts.buildShortcutIcon(
                app,
                ShortcutIcon.AdaptiveImage(byteArrayOf(1, 2, 3, 4)),
            )
        )
        assertNull(
            AndroidShortcuts.buildShortcutIcon(
                app,
                ShortcutIcon.AdaptiveFile(File(app.cacheDir, "does-not-exist.png").path),
            )
        )
        assertTrue(warnings.size >= 2, "Expected warnings for corrupt bytes and missing file")
    }

    @Test
    @Config(application = TestShortcutsApp::class)
    fun closeStopsFurtherPinRequests() {
        val app = RuntimeEnvironment.getApplication() as TestShortcutsApp
        shadowOf(app.getSystemService(ShortcutManager::class.java))
            .setIsRequestPinShortcutSupported(true)
        val androidShortcuts = AndroidShortcuts(app.processHost, app)
        androidShortcuts.close()
        assertEquals(
            ShortcutPinResult.Unsupported,
            androidShortcuts.requestPin(
                Shortcut("after_close", "Closed", ShortcutTarget.Uri("crow://closed"))
            ),
        )
    }
}
