@file:OptIn(crow.signals.SignalInspection::class)

package crow.raven

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import crow.agent.AgentDirectory
import crow.agent.AgentIdentity
import crow.agent.AgentProfile
import crow.agent.FakeModelProvider
import crow.agent.InboxEvent
import crow.agent.ModelResponse
import crow.agent.Provenance
import crow.inject.createGraph
import crow.raven.backend.ChatBackends
import crow.raven.backend.FakeBackend
import crow.raven.backend.FakeImageBackend
import crow.raven.data.BackendMode
import crow.raven.data.ChatKeys
import crow.raven.data.ChatMessage
import crow.raven.data.ChatSettings
import crow.raven.data.Conversation
import crow.raven.data.ConversationRepository
import crow.raven.data.ImageStore
import crow.raven.data.InMemoryApiKeyStore
import crow.raven.data.MediaRepository
import crow.raven.data.MessageRole
import crow.raven.notify.NEW_MESSAGE_DEEP_LINK
import crow.raven.notify.RAVENS_DEEP_LINK
import crow.raven.notify.RavenDeepLink
import crow.raven.notify.RavenNotifications
import crow.raven.notify.RavenShortcuts
import crow.raven.notify.parseRavenDeepLink
import crow.raven.ravens.Ravens
import crow.runtime.TestProcessHost
import crow.signals.flush
import crow.signals.subscriberCount
import crow.store.InMemoryStoreBackend
import crow.store.ReactiveStore
import crow.system.FakeNotifications
import crow.system.FakeShortcuts
import crow.system.NotificationStyle
import crow.system.NotificationsProcessKey
import crow.system.Shortcut
import crow.system.ShortcutCategories
import crow.system.ShortcutIcon
import crow.system.ShortcutTarget
import crow.system.ShortcutsProcessKey
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Headless and Robolectric tests for Raven's static and dynamic conversation shortcuts,
 * `AgentNotifier.shortcutId` linking, 4-item launcher budget, `pushDynamic` recency/caching,
 * delete cleanup, and zero reactive leaks (`SHORTCUTS.md` §6–7).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RavenShortcutsTest {

    private fun tempDir(prefix: String): File =
        Files.createTempDirectory(prefix).toFile().apply { deleteOnExit() }

    private fun staticRavenShortcuts(): List<Shortcut> =
        listOf(
            Shortcut(
                id = "new_message",
                shortLabel = "New chat",
                longLabel = "New message",
                target = ShortcutTarget.Uri(NEW_MESSAGE_DEEP_LINK),
            ),
            Shortcut(
                id = "ravens",
                shortLabel = "Ravens",
                longLabel = "All ravens",
                target = ShortcutTarget.Uri(RAVENS_DEEP_LINK),
            ),
        )

    private fun awaitCondition(
        timeoutMs: Long = 10_000L,
        message: () -> String = { "Condition not met within ${timeoutMs}ms" },
        predicate: () -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            flush()
            if (predicate()) return
            check(System.currentTimeMillis() < deadline, message)
            Thread.sleep(2)
        }
    }

    private class ShortcutRig(
        val dir: File = Files.createTempDirectory("raven-sh5").toFile().apply { deleteOnExit() },
        val store: ReactiveStore = ReactiveStore(InMemoryStoreBackend()),
        val ravens: Ravens =
            Ravens(AgentDirectory(File(dir, "ravens"))).apply {
                createPrimary(AgentIdentity("Huginn", "🐦‍⬛", 0xFF4F46E5.toInt()), "Ada")
            },
        maxShortcutCountPerActivity: Int = FakeShortcuts.DEFAULT_MAX_SHORTCUT_COUNT,
        staticShortcuts: List<Shortcut> =
            listOf(
                Shortcut("new_message", "New chat", ShortcutTarget.Uri(NEW_MESSAGE_DEEP_LINK)),
                Shortcut("ravens", "Ravens", ShortcutTarget.Uri(RAVENS_DEEP_LINK)),
            ),
        provider: FakeModelProvider = FakeModelProvider(listOf(ModelResponse("Background reply."))),
        initialForeground: Boolean = false,
    ) : AutoCloseable {
        val process = TestProcessHost(initialForeground = initialForeground, dataDir = dir.absolutePath)
        val fakeShortcuts =
            FakeShortcuts(
                    process = process,
                    maxShortcutCountPerActivity = maxShortcutCountPerActivity,
                    staticShortcuts = staticShortcuts,
                )
                .also { process.put(ShortcutsProcessKey, it) }
        val fakeNotifications =
            FakeNotifications(process).also { process.put(NotificationsProcessKey, it) }
        val chat =
            TestChat(
                store = store,
                ravens = ravens,
                provider = provider,
                io = Dispatchers.IO,
                process = process,
            )
        val notifications =
            RavenNotifications(
                process = process,
                outboxFile = File(dir, "outbox.json"),
                ravens = ravens,
                ravenReplies = checkNotNull(chat.ravenReplies),
                conversation = chat.state,
                store = store,
                settings = chat.settings,
                scope = process.owner.coroutineScope,
                io = Dispatchers.IO,
                minIntervalMillis = 0L,
            )
        val shortcuts =
            RavenShortcuts(
                process = process,
                ravens = ravens,
                conversation = chat.state,
            )
        val primary: AgentProfile = checkNotNull(ravens.primary())

        fun touchConversation(ravenId: String, updatedAtMs: Long, text: String = "hi") {
            val convId = Ravens.conversationId(ravenId)
            val conv = Conversation(convId, ravenId, updatedAtMs, updatedAtMs, text)
            chat.repository.saveMessage(
                ChatMessage("m-$ravenId-$updatedAtMs", convId, MessageRole.User, text, createdAtMs = updatedAtMs),
                conv,
            )
            flush()
        }

        override fun close() {
            shortcuts.close()
            notifications.close()
            chat.close()
        }
    }

    @Test
    fun publishesActiveRavensAsLongLivedBotConversationShortcutsAndUpdatesOnRename() {
        ShortcutRig().use { rig ->
            flush()
            val huginn = rig.primary
            val published = rig.fakeShortcuts.dynamicShortcuts.single()
            assertEquals("raven:${huginn.id}", published.id)
            assertEquals("Huginn", published.shortLabel)
            assertEquals("Huginn", published.longLabel)
            assertEquals(ShortcutTarget.Uri("raven://agent/${huginn.id}"), published.target)
            assertTrue(published.longLived)
            assertEquals("raven:${huginn.id}", published.locusId)
            assertEquals(RavenShortcuts.DELETED_MESSAGE, published.disabledMessage)
            assertEquals(setOf(ShortcutCategories.TEXT_SHARE_TARGET), published.categories)
            val icon = assertIs<ShortcutIcon.Monogram>(published.icon)
            assertEquals("H", icon.text)
            assertEquals(0xFF4F46E5.toInt(), icon.backgroundColor)
            val person = published.persons.single()
            assertEquals("Huginn", person.name)
            assertEquals("raven:${huginn.id}", person.key)
            // A bot-only shortcut keeps the notification out of Android's Conversations section.
            assertFalse(person.isBot)
            assertEquals(icon, person.icon)

            // Redundant flush must not re-publish unchanged shortcuts.
            val setCountBefore = rig.fakeShortcuts.setDynamicCallCount
            flush()
            assertEquals(setCountBefore, rig.fakeShortcuts.setDynamicCallCount)

            // Creating a specialist with color = 0 falls back to a visible non-zero palette color,
            // and multi-word names produce two-letter initials.
            val planner =
                rig.ravens.create(AgentProfile(id = "", identity = AgentIdentity("Meal Planner", "🍳", 0)))
            flush()
            assertEquals(
                listOf("raven:${huginn.id}", "raven:${planner.id}"),
                rig.fakeShortcuts.dynamicShortcuts.map { it.id },
            )
            val plannerShortcut = rig.fakeShortcuts.dynamicShortcuts[1]
            val plannerIcon = assertIs<ShortcutIcon.Monogram>(plannerShortcut.icon)
            assertEquals("MP", plannerIcon.text)
            assertEquals(Ravens.COLORS.first(), plannerIcon.backgroundColor)

            // Renaming and recoloring updates label, person name, and monogram icon.
            rig.ravens.update(
                planner.copy(identity = planner.identity.copy(name = "Chef", color = 0xFF10B981.toInt()))
            )
            flush()
            val renamed = rig.fakeShortcuts.dynamicShortcuts.first { it.id == "raven:${planner.id}" }
            assertEquals("Chef", renamed.shortLabel)
            assertEquals("Chef", renamed.persons.single().name)
            val renamedIcon = assertIs<ShortcutIcon.Monogram>(renamed.icon)
            assertEquals("C", renamedIcon.text)
            assertEquals(0xFF10B981.toInt(), renamedIcon.backgroundColor)
        }
    }

    @Test
    fun respectsFourItemLauncherBudgetRanksByRecencyAndCachesOverflowAsLongLived() {
        ShortcutRig().use { rig ->
            val huginn = rig.primary
            val muninn = rig.ravens.create(AgentProfile(id = "", identity = AgentIdentity("Muninn", "🦉", 0xFF0EA5E9.toInt())))
            val shopper = rig.ravens.create(AgentProfile(id = "", identity = AgentIdentity("Shopper", "🛒", 0xFF10B981.toInt())))
            flush()

            // 2 static shortcuts + 2 dynamic conversation shortcuts = 4-item launcher menu budget.
            assertEquals(2, rig.fakeShortcuts.staticShortcuts.size)
            assertEquals(2, rig.fakeShortcuts.dynamicShortcuts.size)
            assertEquals(
                listOf("raven:${huginn.id}", "raven:${muninn.id}"),
                rig.fakeShortcuts.dynamicShortcuts.map { it.id },
            )
            // Overflow raven ("Shopper") was pushed into cached long-lived storage so its
            // notifications still land in Android 11+ Conversations.
            val cachedShopper = assertNotNull(rig.fakeShortcuts.longLivedShortcuts["raven:${shopper.id}"])
            assertTrue(cachedShopper.longLived)
            assertTrue(rig.fakeShortcuts.pushDynamicCallCount >= 1)

            // Renaming an overflow raven updates its cached long-lived shortcut without exceeding budget.
            rig.ravens.update(shopper.copy(identity = shopper.identity.copy(name = "Groceries")))
            flush()
            assertEquals(2, rig.fakeShortcuts.dynamicShortcuts.size)
            assertEquals("Groceries", rig.fakeShortcuts.longLivedShortcuts["raven:${shopper.id}"]?.shortLabel)

            // Conversation activity on Groceries pushes it via pushDynamic and promotes it to rank 0.
            val pushesBefore = rig.fakeShortcuts.pushDynamicCallCount
            rig.touchConversation(shopper.id, updatedAtMs = 5_000L, text = "Buy oat milk")
            assertTrue(rig.fakeShortcuts.pushDynamicCallCount > pushesBefore)
            assertEquals(
                listOf("raven:${shopper.id}", "raven:${huginn.id}"),
                rig.fakeShortcuts.dynamicShortcuts.map { it.id },
            )
            assertEquals(0, rig.fakeShortcuts.dynamicShortcuts[0].rank)
            assertEquals(1, rig.fakeShortcuts.dynamicShortcuts[1].rank)
            // Evicted Muninn remains cached in long-lived storage.
            assertNotNull(rig.fakeShortcuts.longLivedShortcuts["raven:${muninn.id}"])

            // Tighter platform budget (3 total - 2 static = 1 dynamic) is also honored.
            rig.fakeShortcuts.setMaxShortcutCount(3)
            rig.touchConversation(muninn.id, updatedAtMs = 9_000L, text = "Latest note")
            assertEquals(listOf("raven:${muninn.id}"), rig.fakeShortcuts.dynamicShortcuts.map { it.id })
        }
    }

    @Test
    fun backgroundReplyNotificationCarriesMatchingConversationShortcutId() {
        ShortcutRig(
            provider = FakeModelProvider(listOf(ModelResponse("Groceries list ready."))),
            initialForeground = false,
        ).use { rig ->
            val shopper = rig.ravens.create(AgentProfile(id = "", identity = AgentIdentity("Shopper", "🛒", 0xFF10B981.toInt())))
            flush()

            checkNotNull(rig.chat.ravenReplies).host.enqueue(
                agentId = shopper.id,
                event = InboxEvent.TimerFired("t1", "Shop", "Summarize", 100_000L, Provenance.Trusted),
                wake = true,
                canStartForeground = true,
            )
            awaitCondition { "conversation:${shopper.id}" in rig.fakeNotifications.posted }

            val posted = rig.fakeNotifications.posted.getValue("conversation:${shopper.id}").notification
            assertIs<NotificationStyle.Messaging>(posted.style)
            assertEquals("raven:${shopper.id}", posted.shortcutId)
            assertNotNull(rig.fakeShortcuts.longLivedShortcuts[posted.shortcutId])
        }
    }

    @Test
    fun deletingRavenRemovesLongLivedShortcutAndDisablesPinnedCopy() {
        ShortcutRig().use { rig ->
            val huginn = rig.primary
            val muninn = rig.ravens.create(AgentProfile(id = "", identity = AgentIdentity("Muninn", "🦉", 0xFF0EA5E9.toInt())))
            val shopper = rig.ravens.create(AgentProfile(id = "", identity = AgentIdentity("Shopper", "🛒", 0xFF10B981.toInt())))
            flush()

            // Pin Muninn to Home before deleting it.
            val muninnShortcut = rig.fakeShortcuts.dynamicShortcuts.first { it.id == "raven:${muninn.id}" }
            rig.fakeShortcuts.requestPin(muninnShortcut)
            assertTrue(rig.fakeShortcuts.confirmPin("raven:${muninn.id}"))

            // Delete Muninn: removed from dynamic + long-lived, disabled on Home, and Shopper promotes.
            rig.ravens.delete(muninn.id)
            flush()
            assertNull(rig.fakeShortcuts.longLivedShortcuts["raven:${muninn.id}"])
            assertTrue(rig.fakeShortcuts.dynamicShortcuts.none { it.id == "raven:${muninn.id}" })
            assertEquals(RavenShortcuts.DELETED_MESSAGE, rig.fakeShortcuts.disabledShortcuts["raven:${muninn.id}"])
            assertNull(rig.fakeShortcuts.tap("raven:${muninn.id}"))
            assertEquals(
                listOf("raven:${huginn.id}", "raven:${shopper.id}"),
                rig.fakeShortcuts.dynamicShortcuts.map { it.id },
            )

            // Deleting unpinned Shopper removes dynamic + long-lived without adding a disabled entry.
            rig.ravens.delete(shopper.id)
            flush()
            assertNull(rig.fakeShortcuts.longLivedShortcuts["raven:${shopper.id}"])
            assertNull(rig.fakeShortcuts.disabledShortcuts["raven:${shopper.id}"])
            assertEquals(listOf("raven:${huginn.id}"), rig.fakeShortcuts.dynamicShortcuts.map { it.id })
        }
    }

    @Test
    fun staticAndDynamicShortcutLinksRouteCleanlyInHeadlessRavenRoot() {
        assertEquals(RavenDeepLink.NewMessage, parseRavenDeepLink(NEW_MESSAGE_DEEP_LINK))
        assertEquals(RavenDeepLink.NewMessage, parseRavenDeepLink("raven://new/"))
        assertEquals(RavenDeepLink.Ravens, parseRavenDeepLink(RAVENS_DEEP_LINK))
        assertEquals(RavenDeepLink.Ravens, parseRavenDeepLink("raven://ravens/"))
        assertNull(parseRavenDeepLink("raven://new/extra"))
        assertNull(parseRavenDeepLink("raven://ravens/extra"))

        val dir = tempDir("sh5-headless-routes")
        val store = ReactiveStore(InMemoryStoreBackend())
        val ravens =
            Ravens(AgentDirectory(File(dir, "ravens"))).apply {
                createPrimary(AgentIdentity("Huginn", "🐦‍⬛", 0xFF4F46E5.toInt()), "Ada")
                create(AgentProfile(id = "", identity = AgentIdentity("Muninn", "🦉", 0xFF0EA5E9.toInt())))
            }
        val huginn = checkNotNull(ravens.primary())
        val muninn = checkNotNull(ravens.list.peek().first { !it.primary })
        val process = TestProcessHost(initialForeground = true, dataDir = dir.absolutePath)
        val fakeShortcuts =
            FakeShortcuts(process = process, staticShortcuts = staticRavenShortcuts()).also {
                process.put(ShortcutsProcessKey, it)
            }
        val fake = FakeBackend(synchronous = true)
        val fakeImg = FakeImageBackend(synchronous = true)
        val graph =
            createGraph<RavenGraph>(process) {
                replace<ReactiveStore>(store)
                replace<ChatSettings>(ChatSettings(store, BackendMode.Fake))
                replace<ChatKeys>(ChatKeys(InMemoryApiKeyStore(), InMemoryApiKeyStore()))
                replace<Ravens>(ravens)
                replace<ChatBackends>(ChatBackends(fake, fake, fakeImg, fakeImg))
                replace<ImageStore>(ImageStore(MediaRepository(store), File(dir, "media")))
            }

        try {
            // Initialize graph.shortcuts + graph.notifications just like createRavenGraph().
            graph.notifications
            graph.shortcuts
            flush()

            headless(widthDp = 411, heightDp = 891, density = 1f, processHost = process) {
                    RavenRoot(graph, initialRoute = ChatRoute.Settings)
                }
                .use { app ->
                    app.settle()
                    assertNotNull(onScreen(app, "OPENROUTER API KEY"), "Starts on Settings")

                    // Tapping the "Ravens" static shortcut pops Settings and opens the Ravens page.
                    val ravensUri = assertNotNull(fakeShortcuts.tap("ravens"))
                    app.openDeepLink(ravensUri)
                    app.settle()
                    assertNull(onScreen(app, "OPENROUTER API KEY"))
                    assertNotNull(onScreen(app, "About you"), "Ravens page must be visible")

                    // Tapping Muninn's dynamic conversation shortcut opens Muninn's conversation.
                    val muninnUri = assertNotNull(fakeShortcuts.tap("raven:${muninn.id}"))
                    app.openDeepLink(muninnUri)
                    app.settle()
                    assertEquals(Ravens.conversationId(muninn.id), graph.conversation.activeConversationId.peek())
                    assertTrue("raven:${muninn.id}" in fakeShortcuts.usedIds)

                    // Tapping "New message" static shortcut switches back to the primary raven's chat.
                    val newMsgUri = assertNotNull(fakeShortcuts.tap("new_message"))
                    app.openDeepLink(newMsgUri)
                    app.settle()
                    assertEquals(Ravens.conversationId(huginn.id), graph.conversation.activeConversationId.peek())
                    assertNotNull(onScreen(app, "Huginn"))

                    // Full deleteRaven(graph, muninn.id) removes Muninn's shortcut too.
                    deleteRaven(graph, muninn.id)
                    app.settle()
                    assertNull(fakeShortcuts.longLivedShortcuts["raven:${muninn.id}"])
                    assertTrue(fakeShortcuts.dynamicShortcuts.none { it.id == "raven:${muninn.id}" })
                }
        } finally {
            graph.close()
            process.close()
        }
    }

    @Test
    fun closeReleasesAllReactiveSubscribers() {
        val dir = tempDir("sh5-leaks")
        val store = ReactiveStore(InMemoryStoreBackend())
        val ravens =
            Ravens(AgentDirectory(File(dir, "ravens"))).apply {
                createPrimary(AgentIdentity("Huginn", "🐦‍⬛", 0xFF4F46E5.toInt()), "Ada")
            }
        val process = TestProcessHost(initialForeground = false, dataDir = dir.absolutePath)
        FakeShortcuts(process = process).also { process.put(ShortcutsProcessKey, it) }
        val chat = TestChat(store = store, ravens = ravens, io = Dispatchers.IO, process = process)
        try {
            val listSubsBefore = subscriberCount(ravens.list)
            val convSubsBefore = subscriberCount(chat.state.conversations)

            val shortcuts = RavenShortcuts(process = process, ravens = ravens, conversation = chat.state)
            flush()
            assertEquals(listSubsBefore + 1, subscriberCount(ravens.list))
            assertEquals(convSubsBefore + 1, subscriberCount(chat.state.conversations))

            shortcuts.close()
            assertEquals(listSubsBefore, subscriberCount(ravens.list))
            assertEquals(convSubsBefore, subscriberCount(chat.state.conversations))
        } finally {
            chat.close()
        }
    }

    private fun onScreen(app: HeadlessApp, text: String): Rect? =
        visibleBounds(app) { label, _ -> label != null && text in label }

    private fun visibleBounds(
        app: HeadlessApp,
        matches: (label: String?, info: AccessibilityNodeInfo) -> Boolean,
    ): Rect? {
        val provider = checkNotNull(app.host.accessibilityNodeProvider)
        val getChildId =
            AccessibilityNodeInfo::class.java.getMethod("getChildId", Int::class.javaPrimitiveType)
        fun search(virtualId: Int): Rect? {
            val info = provider.createAccessibilityNodeInfo(virtualId) ?: return null
            val label =
                listOfNotNull(info.contentDescription, info.text).joinToString(" ").ifEmpty { null }
            if (virtualId != AccessibilityNodeProvider.HOST_VIEW_ID && matches(label, info)) {
                return Rect().also { info.getBoundsInScreen(it) }
            }
            for (i in 0 until info.childCount) {
                val childId = ((getChildId.invoke(info, i) as Long) shr 32).toInt()
                if (childId != AccessibilityNodeProvider.HOST_VIEW_ID) {
                    search(childId)?.let { return it }
                }
            }
            return null
        }
        return search(AccessibilityNodeProvider.HOST_VIEW_ID)
    }
}
