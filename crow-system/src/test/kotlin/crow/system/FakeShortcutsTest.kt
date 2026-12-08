package crow.system

import crow.router.Route
import crow.router.RouteSpec
import crow.router.RouteTable
import crow.router.Router
import crow.router.routeConfig
import crow.runtime.LocalProcessHost
import crow.runtime.TestAppHost
import crow.runtime.TestProcessHost
import crow.runtime.reportShortcutUsed
import crow.signals.NoOwnerException
import crow.signals.SignalInspection
import crow.signals.effect
import crow.signals.flush
import crow.signals.root
import crow.signals.runWithOwner
import crow.signals.signal
import crow.signals.subscriberCount
import crow.signals.untrack
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(SignalInspection::class)
class FakeShortcutsTest {

    private sealed interface TestRoute : Route {
        data class Home(val tab: String? = null) : TestRoute {
            override val url: String = if (tab == null) "/" else "/?tab=$tab"
        }

        data class Chat(val id: Long, val draft: String? = null) : TestRoute {
            override val url: String =
                if (draft == null) "/chats/$id" else "/chats/$id?draft=$draft"
        }

        data object Secret : TestRoute {
            override val url: String = "/secret"
        }
    }

    private fun testRouter(): Router =
        Router(
            RouteTable(
                initial = TestRoute.Home(),
                pages =
                    listOf(
                        RouteSpec(
                            id = "home",
                            pattern = "/",
                            type = TestRoute.Home::class,
                            config = routeConfig { deepLink = true },
                            decode = { _, query, _ -> TestRoute.Home(query["tab"]) },
                            identity = { "home" },
                            render = { _, _ -> },
                        ),
                        RouteSpec(
                            id = "chats/_id",
                            pattern = "/chats/{id}",
                            type = TestRoute.Chat::class,
                            config = routeConfig { deepLink = true },
                            decode = { path, query, _ ->
                                path["id"]?.toLongOrNull()?.let {
                                    TestRoute.Chat(it, query["draft"])
                                }
                            },
                            identity = { it.id },
                            render = { _, _ -> },
                        ),
                        RouteSpec(
                            id = "secret",
                            pattern = "/secret",
                            type = TestRoute.Secret::class,
                            config = routeConfig { deepLink = false },
                            decode = { _, _, _ -> TestRoute.Secret },
                            identity = { it },
                            render = { _, _ -> },
                        ),
                    ),
            )
        )

    @Test
    fun autoInstallsFakeShortcutsOnTestProcessHostAndRespectsPreInstalledOverride() {
        TestProcessHost().use { process ->
            val first = process.shortcuts
            assertIs<FakeShortcuts>(first)
            assertSame(first, process.shortcuts)
            assertEquals(FakeShortcuts.DEFAULT_MAX_SHORTCUT_COUNT, first.maxDynamicCount)
        }

        TestProcessHost().use { process ->
            val custom = FakeShortcuts(process, maxShortcutCountPerActivity = 3)
            process.put(ShortcutsProcessKey, custom)
            assertSame(custom, process.shortcuts)
            assertEquals(3, process.shortcuts.maxDynamicCount)
        }
    }

    @Test
    fun dataValidationAndAdaptiveImageByteEquality() {
        assertFailsWith<IllegalArgumentException> {
            Shortcut(id = " ", shortLabel = "Chat", target = ShortcutTarget.Uri("app://chat"))
        }
        assertFailsWith<IllegalArgumentException> {
            Shortcut(id = "a", shortLabel = "", target = ShortcutTarget.Uri("app://chat"))
        }
        assertFailsWith<IllegalArgumentException> {
            Shortcut(
                id = "a",
                shortLabel = "Chat",
                target = ShortcutTarget.Uri("app://chat"),
                longLabel = "   ",
            )
        }
        assertFailsWith<IllegalArgumentException> {
            Shortcut(
                id = "a",
                shortLabel = "Chat",
                target = ShortcutTarget.Uri("app://chat"),
                disabledMessage = "",
            )
        }
        assertFailsWith<IllegalArgumentException> {
            Shortcut(
                id = "a",
                shortLabel = "Chat",
                target = ShortcutTarget.Uri("app://chat"),
                rank = -1,
            )
        }
        assertFailsWith<IllegalArgumentException> { ShortcutTarget.Uri("  ") }
        assertFailsWith<IllegalArgumentException> { ShortcutIcon.Resource(0) }
        assertFailsWith<IllegalArgumentException> { ShortcutIcon.AdaptiveImage(byteArrayOf()) }
        assertFailsWith<IllegalArgumentException> { ShortcutIcon.AdaptiveFile(" ") }
        assertFailsWith<IllegalArgumentException> { ShortcutIcon.Monogram(" ", 0xFF000000.toInt()) }

        // AdaptiveImage uses content equality so reactive diffs don't false-trigger on fresh arrays.
        val imgA = ShortcutIcon.AdaptiveImage(byteArrayOf(1, 2, 3))
        val imgB = ShortcutIcon.AdaptiveImage(byteArrayOf(1, 2, 3))
        val imgC = ShortcutIcon.AdaptiveImage(byteArrayOf(1, 2, 4))
        assertEquals(imgA, imgB)
        assertEquals(imgA.hashCode(), imgB.hashCode())
        assertNotEquals(imgA, imgC)
    }

    @Test
    fun routeEncodingAndRouterDeepLinkOptIn() {
        assertEquals("crow-shortcut:///", ShortcutTarget.Route(TestRoute.Home()).toUriString())
        assertEquals(
            "crow-shortcut:///?tab=inbox",
            ShortcutTarget.Route(TestRoute.Home("inbox")).toUriString(),
        )
        assertEquals(
            "crow-shortcut://chats/42?draft=hi",
            ShortcutTarget.Route(TestRoute.Chat(42L, "hi")).toUriString(),
        )
        assertEquals(
            "raven://agent/primary",
            ShortcutTarget.Uri("raven://agent/primary").toUriString(),
        )

        TestProcessHost().use { process ->
            val fake = process.shortcuts as FakeShortcuts
            val appHost = TestAppHost()
            val router = testRouter()
            fake.onDeepLink { uri -> appHost.openDeepLink(uri) }
            appHost.onDeepLink { uri -> router.open(uri, cold = true) }

            assertTrue(
                fake.setDynamic(
                    listOf(
                        Shortcut(
                            id = "chat",
                            shortLabel = "Chat",
                            target = ShortcutTarget.Route(TestRoute.Chat(42L, "hi")),
                        ),
                        Shortcut(
                            id = "secret",
                            shortLabel = "Secret",
                            target = ShortcutTarget.Route(TestRoute.Secret),
                        ),
                    )
                )
            )

            // deepLink = true route opens cleanly.
            val openedUri = fake.tap("chat")
            assertEquals("crow-shortcut://chats/42?draft=hi", openedUri)
            assertEquals(TestRoute.Chat(42L, "hi"), untrack { router.current })
            assertEquals(listOf("chat"), fake.usedIds)

            // deepLink = false route is rejected by Router.open (Decision 2).
            val blockedUri = fake.tap("secret")
            assertEquals("crow-shortcut://secret", blockedUri)
            assertEquals(TestRoute.Chat(42L, "hi"), untrack { router.current })
        }
    }

    @Test
    fun orderingTruncationDuplicatesAndStaticBudget() {
        TestProcessHost().use { process ->
            val staticShortcuts =
                listOf(
                    Shortcut("s1", "Static 1", ShortcutTarget.Uri("crow://s1")),
                    Shortcut("s2", "Static 2", ShortcutTarget.Uri("crow://s2")),
                )
            val fake =
                FakeShortcuts(
                    process = process,
                    maxShortcutCountPerActivity = 4,
                    staticShortcuts = staticShortcuts,
                )
            assertEquals(2, fake.maxDynamicCount)

            // Duplicate ids throw IllegalArgumentException even if beyond budget.
            assertFailsWith<IllegalArgumentException> {
                fake.setDynamic(
                    listOf(
                        Shortcut("a", "A", ShortcutTarget.Uri("crow://a")),
                        Shortcut("b", "B", ShortcutTarget.Uri("crow://b")),
                        Shortcut("a", "A2", ShortcutTarget.Uri("crow://a2")),
                    )
                )
            }

            // Sorts stably by rank and truncates to maxDynamicCount (2).
            assertTrue(
                fake.setDynamic(
                    listOf(
                        Shortcut("z", "Z", ShortcutTarget.Uri("crow://z"), rank = 5),
                        Shortcut("first", "First", ShortcutTarget.Uri("crow://1"), rank = 1),
                        Shortcut("second", "Second", ShortcutTarget.Uri("crow://2"), rank = 1),
                        Shortcut("top", "Top", ShortcutTarget.Uri("crow://0"), rank = 0),
                    )
                )
            )
            assertEquals(listOf("top", "first"), fake.dynamicShortcuts.map { it.id })

            // Static shortcut can still be tapped.
            assertEquals("crow://s1", fake.tap("s1"))
            assertEquals(listOf("s1"), fake.usedIds)
        }
    }

    @Test
    fun pinLifecycleAndDisableRemoveBehavior() {
        TestProcessHost().use { process ->
            val fake = process.shortcuts as FakeShortcuts
            val pinnedHistory = ArrayList<Set<String>>()
            runWithOwner(process.owner) {
                effect({ fake.pinnedIds.value }) { ids, _ -> pinnedHistory += ids }
            }
            flush()
            assertEquals(listOf(emptySet()), pinnedHistory)

            val pinShortcut =
                Shortcut(
                    id = "home_chat",
                    shortLabel = "Huginn",
                    target = ShortcutTarget.Uri("raven://agent/primary"),
                    icon = ShortcutIcon.Monogram("HU", 0xFF4F46E5.toInt()),
                )

            // Unsupported launcher returns Unsupported.
            fake.setPinSupported(false)
            assertEquals(ShortcutPinResult.Unsupported, fake.requestPin(pinShortcut))
            assertTrue(fake.pendingPins.isEmpty())

            // Supported launcher queues pending pin; reject clears it.
            fake.setPinSupported(true)
            assertEquals(ShortcutPinResult.Requested, fake.requestPin(pinShortcut))
            assertTrue("home_chat" in fake.pendingPins)
            assertTrue(fake.rejectPin("home_chat"))
            assertTrue(fake.pendingPins.isEmpty())
            assertTrue(fake.pinnedIds.peek().isEmpty())

            // Confirm moves into pinnedShortcuts and updates reactive pinnedIds.
            assertEquals(ShortcutPinResult.Requested, fake.requestPin(pinShortcut))
            assertTrue(fake.confirmPin("home_chat"))
            flush()
            assertEquals(setOf("home_chat"), fake.pinnedIds.peek())
            assertEquals(listOf(emptySet(), setOf("home_chat")), pinnedHistory)

            // Requesting pin again returns AlreadyPinned.
            assertEquals(ShortcutPinResult.AlreadyPinned, fake.requestPin(pinShortcut))

            // Disabling removes from dynamic, keeps pinned disabled, and blocks tap.
            fake.setDynamic(
                listOf(
                    pinShortcut,
                    Shortcut("other", "Other", ShortcutTarget.Uri("raven://other")),
                )
            )
            fake.disable(listOf("home_chat"), "Agent deleted")
            assertEquals(listOf("other"), fake.dynamicShortcuts.map { it.id })
            assertEquals("Agent deleted", fake.disabledShortcuts["home_chat"])
            assertNull(fake.tap("home_chat"))
            assertTrue(fake.usedIds.isEmpty())

            // Unpinning removes from pinnedIds reactively.
            assertTrue(fake.unpin("home_chat"))
            flush()
            assertTrue(fake.pinnedIds.peek().isEmpty())

            // remove & removeAll clean active dynamic entries.
            fake.remove(listOf("other"))
            assertTrue(fake.dynamicShortcuts.isEmpty())
            fake.setDynamic(listOf(Shortcut("x", "X", ShortcutTarget.Uri("crow://x"))))
            fake.removeAll()
            assertTrue(fake.dynamicShortcuts.isEmpty())
        }
    }

    @Test
    fun rateLimitDefersDynamicUpdatesUntilForegroundAndRespectsRemovals() {
        TestProcessHost(initialForeground = false).use { process ->
            val fake = process.shortcuts as FakeShortcuts
            fake.setRateLimited(true)

            assertFalse(
                fake.setDynamic(
                    listOf(
                        Shortcut("a", "A", ShortcutTarget.Uri("crow://a")),
                        Shortcut("b", "B", ShortcutTarget.Uri("crow://b")),
                    )
                )
            )
            assertTrue(fake.dynamicShortcuts.isEmpty())

            // Removing "a" while deferred must prevent "a" from appearing on foreground flush.
            fake.remove(listOf("a"))

            // Returning to foreground lifts rate limit and applies the remaining deferred list.
            process.setForeground(true)
            flush()
            assertFalse(fake.rateLimited)
            assertEquals(listOf("b"), fake.dynamicShortcuts.map { it.id })
        }
    }

    @Test
    fun appShortcutsSyncsReactivelyAndCleansUpZeroLeaks() {
        TestProcessHost().use { process ->
            val fake = process.shortcuts as FakeShortcuts
            val items = signal(listOf("alpha", "beta"))
            val unrelated = signal(0)

            val disposeUi = root { dispose ->
                LocalProcessHost(process) {
                    AppShortcuts {
                        val list = items.value
                        // Read unrelated signal without changing emitted shortcuts.
                        val ignored = unrelated.value
                        if (ignored >= 0) {
                            for (name in list) {
                                shortcut(
                                    id = name,
                                    shortLabel = name,
                                    uri = "crow://$name",
                                )
                            }
                        }
                    }
                }
                dispose
            }
            flush()

            assertEquals(listOf("alpha", "beta"), fake.dynamicShortcuts.map { it.id })
            assertEquals(1, fake.setDynamicCallCount)
            assertEquals(1, subscriberCount(items))
            assertEquals(1, subscriberCount(unrelated))

            // Changing unrelated signal produces identical normalized list -> zero redundant calls.
            unrelated.value = 1
            flush()
            assertEquals(1, fake.setDynamicCallCount)

            // Changing items updates dynamic shortcuts.
            items.value = listOf("gamma")
            flush()
            assertEquals(listOf("gamma"), fake.dynamicShortcuts.map { it.id })
            assertEquals(2, fake.setDynamicCallCount)

            // Disposing UI owner unsubscribes all signals while leaving published shortcuts intact.
            disposeUi()
            assertEquals(0, subscriberCount(items))
            assertEquals(0, subscriberCount(unrelated))
            assertEquals(listOf("gamma"), fake.dynamicShortcuts.map { it.id })

            // Null process is a safe no-op; sync without owner throws NoOwnerException.
            AppShortcuts(process = null) { shortcut("noop", "Noop", "crow://noop") }
            assertFailsWith<NoOwnerException> { fake.sync(owner = null) {} }
        }
    }

    @Test
    fun processHostReportShortcutUsedForwardsToFakeShortcuts() {
        TestProcessHost().use { process ->
            val fake = process.shortcuts as FakeShortcuts
            assertTrue(process.reportShortcutUsed("chat:99"))
            assertEquals(listOf("chat:99"), fake.usedIds)
        }
    }

    @Test
    fun syncOverwritesDeferredListWhenRevertingToPreviouslyAppliedShortcuts() {
        TestProcessHost(initialForeground = true).use { process ->
            val fake = process.shortcuts as FakeShortcuts
            val active = signal(listOf("a"))

            val dispose = root { d ->
                fake.sync {
                    for (id in active.value) {
                        shortcut(id = id, shortLabel = id.uppercase(), uri = "crow://$id")
                    }
                }
                d
            }
            flush()
            assertEquals(listOf("a"), fake.dynamicShortcuts.map { it.id })

            // Background + rate-limited: mutate to [b] (deferred), then revert back to [a].
            process.setForeground(false)
            flush()
            fake.setRateLimited(true)

            active.value = listOf("b")
            flush()
            assertEquals(listOf("a"), fake.dynamicShortcuts.map { it.id })

            active.value = listOf("a")
            flush()

            // Returning to foreground must flush [a], not stale deferred [b].
            process.setForeground(true)
            flush()
            assertEquals(listOf("a"), fake.dynamicShortcuts.map { it.id })

            dispose()
            assertEquals(0, subscriberCount(active))
        }
    }
}
