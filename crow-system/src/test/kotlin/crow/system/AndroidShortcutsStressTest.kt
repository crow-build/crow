package crow.system

import android.content.pm.ShortcutManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.Icon
import crow.runtime.TestProcessHost
import crow.signals.SignalInspection
import crow.signals.flush
import crow.signals.root
import crow.signals.signal
import crow.signals.subscriberCount
import crow.ui.node.CrowApplication
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.asCoroutineDispatcher
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@OptIn(SignalInspection::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidShortcutsStressTest {

    class StressShortcutsApp : CrowApplication()

    private fun solidIcon(color: Int): Icon {
        val bmp = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(color)
        return Icon.createWithAdaptiveBitmap(bmp)
    }

    private fun samplePng(seed: Int): ByteArray {
        val bmp = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(0xFF000000.toInt() or ((seed * 2654435761L).toInt() and 0x00FFFFFF))
        return ByteArrayOutputStream().use { out ->
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            bmp.recycle()
            out.toByteArray()
        }
    }

    @Test
    fun propertyIconCacheEnforcesBoundedSizeAndLruEviction() {
        val rng = Random(20261208L)
        for (capacity in listOf(0, 1, 3, 4, 8, 16)) {
            val cache = ShortcutIconCache(capacity)
            val pngPool = List(24) { i -> samplePng(i) }

            repeat(300) { step ->
                when (rng.nextInt(10)) {
                    0 -> cache.trimTo(rng.nextInt(0, capacity + 2))
                    1 -> if (step % 37 == 0) cache.clear()
                    else -> {
                        val icon: ShortcutIcon =
                            when (rng.nextInt(3)) {
                                0 ->
                                    ShortcutIcon.Monogram(
                                        text = "M${rng.nextInt(0, 20)}",
                                        backgroundColor = 0xFF000000.toInt() or rng.nextInt(0, 12),
                                    )
                                1 ->
                                    ShortcutIcon.AdaptiveImage(
                                        pngPool[rng.nextInt(pngPool.size)].copyOf()
                                    )
                                else ->
                                    ShortcutIcon.AdaptiveFile(
                                        "/virtual/avatar_${rng.nextInt(0, 16)}.png"
                                    )
                            }
                        val key = assertNotNull(ShortcutIconCacheKey.from(icon, 216))
                        cache.getOrPut(key) { solidIcon(0xFF102030.toInt() + step) }
                    }
                }
                assertTrue(
                    cache.size <= capacity,
                    "capacity=$capacity step=$step exceeded bound (size=${cache.size})",
                )
            }

            if (capacity >= 3) {
                cache.clear()
                val k1 = assertNotNull(ShortcutIconCacheKey.from(ShortcutIcon.Monogram("A1", Color.RED), 216))
                val k2 = assertNotNull(ShortcutIconCacheKey.from(ShortcutIcon.Monogram("B2", Color.GREEN), 216))
                val k3 = assertNotNull(ShortcutIconCacheKey.from(ShortcutIcon.Monogram("C3", Color.BLUE), 216))
                val k4 = assertNotNull(ShortcutIconCacheKey.from(ShortcutIcon.Monogram("D4", Color.CYAN), 216))

                val i1 = solidIcon(Color.RED)
                val i2 = solidIcon(Color.GREEN)
                val i3 = solidIcon(Color.BLUE)
                val i4 = solidIcon(Color.CYAN)

                cache.getOrPut(k1) { i1 }
                cache.getOrPut(k2) { i2 }
                cache.getOrPut(k3) { i3 }
                // Touch k1 so k2 becomes least-recently-used.
                assertEquals(i1, cache.get(k1))
                // Fill remaining slots up to capacity, then insert one more to trigger eviction.
                for (extra in 4..capacity) {
                    val kx =
                        assertNotNull(
                            ShortcutIconCacheKey.from(
                                ShortcutIcon.Monogram("X$extra", 0xFF000000.toInt() or extra),
                                216,
                            )
                        )
                    cache.getOrPut(kx) { solidIcon(0xFF000000.toInt() or extra) }
                }
                cache.getOrPut(k4) { i4 }
                assertEquals(capacity, cache.size)
                assertEquals(i1, cache.get(k1), "Recently accessed k1 must survive eviction")
                assertEquals(null, cache.get(k2), "Least-recently-used k2 must be evicted first")
            }
        }
    }

    @Test
    @Config(application = StressShortcutsApp::class)
    fun stressRapidSetDynamicBurstsNeverPublishStaleIconsOrExceedCacheCap() {
        val app = RuntimeEnvironment.getApplication() as StressShortcutsApp
        val sm = app.getSystemService(ShortcutManager::class.java)
        shadowOf(sm).setMaxShortcutCountPerActivity(5)

        val executor = Executors.newFixedThreadPool(4)
        val rng = Random(424242L)
        val maxCache = 6

        TestProcessHost().use { process ->
            val iconByKey = HashMap<Int, Icon>()
            val androidShortcuts =
                AndroidShortcuts(
                    process = process,
                    context = app,
                    rasterDispatcher = executor.asCoroutineDispatcher(),
                    maxCacheEntries = maxCache,
                    iconRasterizer = { _, icon, _ ->
                        // Randomized delay creates aggressive out-of-order decode completions.
                        val sleepMs = rng.nextLong(0, 6)
                        if (sleepMs > 0) Thread.sleep(sleepMs)
                        val color = (icon as ShortcutIcon.Monogram).backgroundColor
                        synchronized(iconByKey) { iconByKey.getOrPut(color) { solidIcon(color) } }
                    },
                )
            try {
                var lastExpected = emptyList<Shortcut>()
                repeat(60) { wave ->
                    val count = rng.nextInt(1, 5)
                    val list =
                        List(count) { idx ->
                            val color = 0xFF100000.toInt() or ((wave * 31 + idx) and 0x00FFFFFF)
                            Shortcut(
                                id = "w${wave}_$idx",
                                shortLabel = "W$wave-$idx",
                                target = ShortcutTarget.Uri("crow://wave/$wave/$idx"),
                                icon = ShortcutIcon.Monogram("W$idx", color),
                                rank = idx,
                            )
                        }
                    lastExpected = list
                    assertTrue(androidShortcuts.setDynamic(list))
                    assertTrue(
                        androidShortcuts.iconCache.size <= maxCache,
                        "Cache exceeded cap during wave $wave: ${androidShortcuts.iconCache.size}",
                    )
                }

                androidShortcuts.awaitPendingPublish(timeoutMs = 10_000L)
                // Allow any cancelled older worker threads to finish unwinding.
                Thread.sleep(60)

                val published = sm.dynamicShortcuts.sortedBy { it.rank }
                assertEquals(
                    lastExpected.map { it.id },
                    published.map { it.id },
                    "Final published shortcut ids must match the exact newest wave",
                )
                for (i in lastExpected.indices) {
                    val expectedColor = (lastExpected[i].icon as ShortcutIcon.Monogram).backgroundColor
                    val expectedIcon = synchronized(iconByKey) { iconByKey[expectedColor] }
                    val actualIcon =
                        ReflectionHelpers.callInstanceMethod<Icon?>(published[i], "getIcon")
                    assertNotNull(actualIcon, "Shortcut ${published[i].id} missing icon")
                    assertEquals(
                        expectedIcon,
                        actualIcon,
                        "Shortcut ${published[i].id} must carry newest wave's icon, not a stale one",
                    )
                }
                assertTrue(
                    androidShortcuts.iconCache.size <= maxCache,
                    "Final cache size must stay <= $maxCache",
                )
            } finally {
                androidShortcuts.close()
                executor.shutdownNow()
            }
        }
    }

    @Test
    @Config(application = StressShortcutsApp::class)
    fun ownerDisposalCancelsInFlightRasterizationClearsCacheAndLeavesZeroLeaks() {
        val app = RuntimeEnvironment.getApplication() as StressShortcutsApp
        val sm = app.getSystemService(ShortcutManager::class.java)
        shadowOf(sm).setMaxShortcutCountPerActivity(5)
        sm.removeAllDynamicShortcuts()

        val executor = Executors.newFixedThreadPool(2)
        val enteredSlow = CountDownLatch(1)
        val releaseSlow = CountDownLatch(1)

        val items = signal(listOf("alpha"))
        val process = TestProcessHost()
        val androidShortcuts =
            AndroidShortcuts(
                process = process,
                context = app,
                rasterDispatcher = executor.asCoroutineDispatcher(),
                maxCacheEntries = 8,
                iconRasterizer = { ctx, icon, sizePx ->
                    if (icon is ShortcutIcon.Monogram && icon.text.equals("bl", ignoreCase = true)) {
                        enteredSlow.countDown()
                        releaseSlow.await(5, TimeUnit.SECONDS)
                    }
                    AndroidShortcuts.buildShortcutIcon(ctx, icon, sizePx)
                },
            )
        try {
            val disposeSync = root { dispose ->
                androidShortcuts.sync {
                    for (name in items.value) {
                        shortcut(
                            id = name,
                            shortLabel = name,
                            uri = "crow://$name",
                            icon = ShortcutIcon.Monogram(name.take(2), Color.BLUE),
                        )
                    }
                }
                dispose
            }
            flush()
            androidShortcuts.awaitPendingPublish()
            assertEquals(listOf("alpha"), sm.dynamicShortcuts.map { it.id })
            assertEquals(1, androidShortcuts.iconCache.size)

            // Trigger an in-flight slow rasterization.
            items.value = listOf("blocked")
            flush()
            assertTrue(enteredSlow.await(5, TimeUnit.SECONDS))

            // Dispose UI sync owner and then process owner while rasterization is still blocked.
            disposeSync()
            process.close()

            assertTrue(
                androidShortcuts.isRasterScopeCancelled,
                "Disposing process owner must cancel raster coroutine scope",
            )
            assertEquals(
                0,
                androidShortcuts.iconCache.size,
                "Disposing process owner must clear icon cache",
            )
            assertEquals(0, subscriberCount(items), "Disposing sync owner must leak zero signal subscribers")
            assertEquals(
                0,
                subscriberCount(process.isForeground),
                "Disposing process owner must leak zero isForeground subscribers",
            )

            // Release the blocked rasterizer; it must neither publish nor repopulate the cache.
            releaseSlow.countDown()
            Thread.sleep(60)
            assertEquals(
                listOf("alpha"),
                sm.dynamicShortcuts.map { it.id },
                "Cancelled in-flight rasterization must not publish after owner disposal",
            )
            assertEquals(
                0,
                androidShortcuts.iconCache.size,
                "Cache must remain empty after owner disposal",
            )
            assertFalse(
                androidShortcuts.setDynamic(
                    listOf(Shortcut("after", "After", ShortcutTarget.Uri("crow://after")))
                ),
                "setDynamic after owner disposal must be a safe no-op returning false",
            )
        } finally {
            releaseSlow.countDown()
            process.close()
            executor.shutdownNow()
        }
    }
}
