package crow.system

import android.app.NotificationManager
import android.content.pm.ShortcutManager
import android.os.Build
import crow.runtime.TestProcessHost
import crow.signals.flush
import crow.signals.signal
import crow.ui.node.CrowApplication
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.asCoroutineDispatcher
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

/**
 * Multi-SDK Robolectric and fake integration tests for Shortcuts SH4 (`SHORTCUTS.md` §2, §2.2, §5):
 * conversation shortcuts (`longLived`, `ShortcutPerson`, `categories`, `locusId`), `pushDynamic`,
 * API 30+ `remove(ids, includeLongLived = true)`, and `Notification.shortcutId`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 29, 30, 34])
class ConversationShortcutsTest {

    class TestConvApp : CrowApplication()

    @Test
    fun buildShortcutInfoPopulatesConversationMetadataPerSdk() {
        val context = RuntimeEnvironment.getApplication()
        val shortcut =
            Shortcut(
                id = "raven:primary",
                shortLabel = "Raven",
                longLabel = "Primary Raven",
                target = ShortcutTarget.Uri("raven://agent/primary"),
                icon = ShortcutIcon.Monogram("R", backgroundColor = 0xFF4F46E5.toInt()),
                rank = 0,
                longLived = true,
                persons =
                    listOf(
                        ShortcutPerson(
                            name = "Raven",
                            key = "raven:primary",
                            icon = ShortcutIcon.Monogram("R", backgroundColor = 0xFF4F46E5.toInt()),
                            isBot = true,
                            isImportant = true,
                        )
                    ),
                categories = setOf(ShortcutCategories.TEXT_SHARE_TARGET),
                locusId = "raven:primary",
            )

        val info = AndroidShortcuts.buildShortcutInfo(context, shortcut, effectiveRank = 0)
        assertEquals("raven:primary", info.id)
        assertEquals("Raven", info.shortLabel.toString())
        assertEquals(setOf(ShortcutCategories.TEXT_SHARE_TARGET), info.categories)

        if (Build.VERSION.SDK_INT >= 29) {
            assertEquals("raven:primary", info.locusId?.id)
            val persons =
                ReflectionHelpers.callInstanceMethod<Array<android.app.Person>?>(info, "getPersons")
            assertNotNull(persons)
            assertEquals(1, persons.size)
            assertEquals("Raven", persons[0].name.toString())
            assertEquals("raven:primary", persons[0].key)
            assertTrue(persons[0].isBot)
            assertTrue(persons[0].isImportant)
            val isLongLived =
                ReflectionHelpers.callInstanceMethod<Boolean>(info, "isLongLived")
            assertTrue(isLongLived)
        }
    }

    @Test
    @Config(application = TestConvApp::class)
    fun pushAfterASlowSetDynamicLandsAfterIt() {
        // Raven re-syncs its shortcut list and pushes a conversation from the same change. The
        // push must land after the list, never under it, even while the list's icons are slow.
        val app = RuntimeEnvironment.getApplication() as TestConvApp
        val sm = app.getSystemService(ShortcutManager::class.java)
        val executor = Executors.newFixedThreadPool(2)
        val slowEntered = CountDownLatch(1)
        val releaseSlow = CountDownLatch(1)
        try {
            val shortcuts =
                AndroidShortcuts(
                    process = app.processHost,
                    context = app,
                    isRateLimiting = { false },
                    workDispatcher = executor.asCoroutineDispatcher(),
                    iconRasterizer = { ctx, icon, sizePx ->
                        if (icon is ShortcutIcon.Monogram && icon.text == "SL") {
                            slowEntered.countDown()
                            releaseSlow.await(5, TimeUnit.SECONDS)
                        }
                        AndroidShortcuts.buildShortcutIcon(ctx, icon, sizePx)
                    },
                )
            val list =
                Shortcut(
                    id = "home",
                    shortLabel = "Home",
                    target = ShortcutTarget.Uri("raven://home"),
                    icon = ShortcutIcon.Monogram("SL", backgroundColor = 0xFF2563EB.toInt()),
                )
            val conversation =
                Shortcut(
                    id = "raven:a",
                    shortLabel = "Alpha",
                    target = ShortcutTarget.Uri("raven://agent/a"),
                    rank = 1,
                    longLived = true,
                    categories = setOf(ShortcutCategories.TEXT_SHARE_TARGET),
                )
            assertTrue(shortcuts.setDynamic(listOf(list)))
            assertTrue(slowEntered.await(5, TimeUnit.SECONDS))
            assertTrue(shortcuts.pushDynamic(conversation))
            Thread.sleep(50) // room for a push that wrongly runs beside the blocked list
            releaseSlow.countDown()
            shortcuts.awaitPendingPublish()

            assertEquals(setOf("home", "raven:a"), sm.dynamicShortcuts.map { it.id }.toSet())
            shortcuts.close()
        } finally {
            releaseSlow.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    @Config(application = TestConvApp::class)
    fun pushDynamicAndRemoveLongLivedWorkAcrossApiLevels() {
        val app = RuntimeEnvironment.getApplication() as TestConvApp
        val sm = app.getSystemService(ShortcutManager::class.java)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val shortcuts =
                AndroidShortcuts(
                    process = app.processHost,
                    context = app,
                    isRateLimiting = { false },
                    workDispatcher = executor.asCoroutineDispatcher(),
                )
            val conv1 =
                Shortcut(
                    id = "raven:a",
                    shortLabel = "Alpha",
                    target = ShortcutTarget.Uri("raven://agent/a"),
                    icon = ShortcutIcon.Monogram("A", backgroundColor = 0xFF2563EB.toInt()),
                    rank = 0,
                    longLived = true,
                    persons = listOf(ShortcutPerson(name = "Alpha", key = "raven:a", isBot = true)),
                    categories = setOf(ShortcutCategories.TEXT_SHARE_TARGET),
                    locusId = "raven:a",
                )
            val conv2 =
                Shortcut(
                    id = "raven:b",
                    shortLabel = "Beta",
                    target = ShortcutTarget.Uri("raven://agent/b"),
                    icon = ShortcutIcon.Monogram("B", backgroundColor = 0xFF16A34A.toInt()),
                    rank = 1,
                    longLived = true,
                    persons = listOf(ShortcutPerson(name = "Beta", key = "raven:b", isBot = true)),
                    categories = setOf(ShortcutCategories.TEXT_SHARE_TARGET),
                    locusId = "raven:b",
                )

            assertTrue(shortcuts.pushDynamic(conv1))
            assertTrue(shortcuts.pushDynamic(conv2))
            shortcuts.awaitPendingPublish()

            val dynamicIds = sm.dynamicShortcuts.map { it.id }
            assertTrue("raven:a" in dynamicIds, "Expected raven:a in dynamicShortcuts=$dynamicIds")
            assertTrue("raven:b" in dynamicIds, "Expected raven:b in dynamicShortcuts=$dynamicIds")
            if (Build.VERSION.SDK_INT >= 29) {
                val infoA = sm.dynamicShortcuts.first { it.id == "raven:a" }
                assertEquals("raven:a", infoA.locusId?.id)
                assertEquals(setOf(ShortcutCategories.TEXT_SHARE_TARGET), infoA.categories)
            }

            // Removing with includeLongLived = true removes from dynamic shortcuts (and calls
            // removeLongLivedShortcuts cleanly on API 30+ without throwing on API 26-29).
            shortcuts.remove(listOf("raven:a"), includeLongLived = true)
            shortcuts.awaitPendingPublish()
            assertFalse(sm.dynamicShortcuts.any { it.id == "raven:a" })
            assertTrue(sm.dynamicShortcuts.any { it.id == "raven:b" })

            // Verify rate-limit behavior: API 30+ pushDynamic bypasses background rate limiting;
            // API 26-29 fallback defers cleanly until foreground.
            val rateLimitedShortcuts =
                AndroidShortcuts(
                    process = app.processHost,
                    context = app,
                    isRateLimiting = { true },
                    workDispatcher = executor.asCoroutineDispatcher(),
                )
            val conv3 = conv2.copy(id = "raven:c", shortLabel = "Gamma")
            val accepted = rateLimitedShortcuts.pushDynamic(conv3)
            rateLimitedShortcuts.awaitPendingPublish()
            if (Build.VERSION.SDK_INT >= 30) {
                assertTrue(accepted, "API 30+ pushDynamicShortcut must not be blocked by rate limit")
                assertTrue(sm.dynamicShortcuts.any { it.id == "raven:c" })
            } else {
                assertFalse(accepted, "API 26-29 fallback must defer when rate limiting is active")
            }
            rateLimitedShortcuts.close()
            shortcuts.close()
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun notificationShortcutIdIsAttachedOnPlatformBuilder() {
        val context = RuntimeEnvironment.getApplication()
        val withShortcut =
            Notification(
                id = "msg:raven:primary",
                channel = "messages",
                title = "Raven",
                text = "Weather is ready.",
                style =
                    NotificationStyle.Messaging(
                        messages =
                            listOf(
                                NotificationStyle.Messaging.Message(
                                    sender = "Raven",
                                    text = "Weather is ready.",
                                    time = 1_700_000_000_000L,
                                )
                            )
                    ),
                onTap = "raven://agent/primary",
                shortcutId = "raven:primary",
            )
        val built = AndroidNotifications.buildPlatformNotification(context, withShortcut)
        assertEquals("raven:primary", built.shortcutId)

        val withoutShortcut = withShortcut.copy(id = "msg:plain", shortcutId = null)
        val builtPlain = AndroidNotifications.buildPlatformNotification(context, withoutShortcut)
        assertNull(builtPlain.shortcutId)

        assertFailsWith<IllegalArgumentException> {
            withShortcut.copy(shortcutId = "   ")
        }
    }

    @Test
    fun fakeShortcutsAndFakeNotificationsConversationIntegration() {
        val process = TestProcessHost()
        try {
            val shortcuts = FakeShortcuts(process, maxShortcutCountPerActivity = 2)
            val notifications = FakeNotifications(process)
            notifications.channel("conversations", "Conversations")

            val ravens = signal(listOf("alpha", "beta"))
            val disposable =
                shortcuts.sync(process.owner) {
                    for (id in ravens.value) {
                        conversation(
                            id = "raven:$id",
                            name = id.replaceFirstChar { it.uppercaseChar() },
                            target = ShortcutTarget.Uri("raven://agent/$id"),
                            icon = ShortcutIcon.Monogram(id.take(1), backgroundColor = 0xFF4F46E5.toInt()),
                            isBot = true,
                        )
                    }
                }
            flush()

            assertEquals(listOf("raven:alpha", "raven:beta"), shortcuts.dynamicShortcuts.map { it.id })
            val alpha = shortcuts.dynamicShortcuts.first()
            assertTrue(alpha.longLived)
            assertEquals("raven:alpha", alpha.locusId)
            assertEquals(setOf(ShortcutCategories.TEXT_SHARE_TARGET), alpha.categories)
            assertEquals(1, alpha.persons.size)
            assertTrue(alpha.persons[0].isBot)
            assertEquals("raven:alpha", alpha.persons[0].key)
            assertEquals(setOf("raven:alpha", "raven:beta"), shortcuts.longLivedShortcuts.keys)

            // Pushing a 3rd long-lived shortcut evicts from dynamic budget (2) but retains
            // evicted long-lived shortcuts in cached storage until remove(includeLongLived = true).
            shortcuts.setRateLimited(true)
            val gamma =
                Shortcut(
                    id = "raven:gamma",
                    shortLabel = "Gamma",
                    target = ShortcutTarget.Uri("raven://agent/gamma"),
                    rank = 0,
                    longLived = true,
                    persons = listOf(ShortcutPerson(name = "Gamma", key = "raven:gamma", isBot = true)),
                )
            assertTrue(shortcuts.pushDynamic(gamma))
            assertEquals(1, shortcuts.pushDynamicCallCount)
            assertEquals(2, shortcuts.dynamicShortcuts.size)
            assertTrue("raven:gamma" in shortcuts.dynamicShortcuts.map { it.id })
            assertEquals(
                setOf("raven:alpha", "raven:beta", "raven:gamma"),
                shortcuts.longLivedShortcuts.keys,
            )

            // Link a Messaging notification to the conversation shortcut id.
            notifications.post(
                Notification(
                    id = "notif:gamma",
                    channel = "conversations",
                    title = "Gamma",
                    text = "Done!",
                    style =
                        NotificationStyle.Messaging(
                            listOf(
                                NotificationStyle.Messaging.Message(
                                    sender = "Gamma",
                                    text = "Done!",
                                    time = 1000L,
                                )
                            )
                        ),
                    shortcutId = "raven:gamma",
                )
            )
            assertEquals("raven:gamma", notifications.posted["notif:gamma"]?.notification?.shortcutId)

            // Cached long-lived shortcut remains tappable until evicted with includeLongLived = true.
            shortcuts.remove(listOf("raven:beta"), includeLongLived = false)
            assertTrue("raven:beta" in shortcuts.longLivedShortcuts)
            assertEquals("raven://agent/beta", shortcuts.tap("raven:beta"))

            shortcuts.remove(listOf("raven:beta"), includeLongLived = true)
            assertFalse("raven:beta" in shortcuts.longLivedShortcuts)
            assertFailsWith<IllegalStateException> { shortcuts.tap("raven:beta") }

            disposable.dispose()
        } finally {
            process.close()
        }
    }

    @Test
    fun validationRejectsBlankPersonCategoryAndLocusId() {
        assertFailsWith<IllegalArgumentException> { ShortcutPerson(name = "   ") }
        assertFailsWith<IllegalArgumentException> { ShortcutPerson(name = "Ada", key = " ") }
        assertFailsWith<IllegalArgumentException> {
            Shortcut(
                id = "a",
                shortLabel = "A",
                target = ShortcutTarget.Uri("crow://a"),
                categories = setOf(" "),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            Shortcut(
                id = "a",
                shortLabel = "A",
                target = ShortcutTarget.Uri("crow://a"),
                locusId = "  ",
            )
        }
    }
}
