package crow.system

import crow.runtime.TestProcessHost
import crow.signals.SignalInspection
import crow.signals.flush
import crow.signals.root
import crow.signals.signal
import crow.signals.subscriberCount
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(SignalInspection::class)
class ShortcutsSyncPropertyTest {

    private data class DraftItem(
        val id: String,
        val label: String,
        val rank: Int,
        val iconSeed: Int,
    )

    @Test
    fun propertySyncEnforcesTruncationOrderingNoRedundantPushesNoLeaksAndCleanRemovals() {
        val rng = Random(20261208L)
        repeat(60) { trial ->
            val maxPerActivity = rng.nextInt(0, 10)
            val staticCount = rng.nextInt(0, 6)
            val staticShortcuts =
                List(staticCount) { i ->
                    Shortcut(
                        id = "static_$i",
                        shortLabel = "S$i",
                        target = ShortcutTarget.Uri("crow://static/$i"),
                    )
                }

            TestProcessHost().use { process ->
                val fake =
                    FakeShortcuts(
                        process = process,
                        maxShortcutCountPerActivity = maxPerActivity,
                        staticShortcuts = staticShortcuts,
                    )
                val expectedBudget = (maxPerActivity - staticCount).coerceAtLeast(0)
                assertEquals(expectedBudget, fake.maxDynamicCount)

                val drafts = signal<List<DraftItem>>(emptyList())
                val noise = signal(0)

                lateinit var handle: crow.signals.Disposable
                val disposeRoot = root { dispose ->
                    handle =
                        fake.sync {
                            val tick = noise.value
                            val current = drafts.value
                            for (item in current) {
                                // Use fresh ByteArray per run to prove AdaptiveImage value equality
                                // prevents redundant setDynamic calls.
                                val icon =
                                    when (item.iconSeed % 3) {
                                        0 ->
                                            ShortcutIcon.Monogram(
                                                item.label.take(2),
                                                0xFF000000.toInt() or (item.iconSeed * 7919),
                                            )
                                        1 ->
                                            ShortcutIcon.AdaptiveImage(
                                                byteArrayOf(
                                                    (item.iconSeed and 0xFF).toByte(),
                                                    ((item.iconSeed ushr 8) and 0xFF).toByte(),
                                                )
                                            )
                                        else -> null
                                    }
                                add(
                                    Shortcut(
                                        id = item.id,
                                        shortLabel = item.label,
                                        target = ShortcutTarget.Uri("crow://item/${item.id}"),
                                        icon = icon,
                                        rank = item.rank,
                                    )
                                )
                            }
                            if (tick < 0) {
                                // Never taken; ensures noise signal is tracked.
                                shortcut("unreachable", "U", "crow://u")
                            }
                        }
                    dispose
                }
                flush()

                var prevNormalized = emptyList<Shortcut>()
                var expectedCalls = 1
                assertEquals(expectedCalls, fake.setDynamicCallCount, "trial=$trial initial push")
                assertTrue(fake.dynamicShortcuts.size <= fake.maxDynamicCount)

                repeat(20) { step ->
                    when (rng.nextInt(5)) {
                        0 -> {
                            // Unrelated signal tick with identical list -> zero redundant push.
                            val beforeCalls = fake.setDynamicCallCount
                            noise.value = noise.peek() + 1
                            flush()
                            assertEquals(
                                beforeCalls,
                                fake.setDynamicCallCount,
                                "trial=$trial step=$step redundant setDynamic on unchanged output",
                            )
                        }
                        1 -> {
                            // Mutate list with random distinct ids and ranks.
                            val count = rng.nextInt(0, 12)
                            val nextDrafts =
                                (0 until count).map { idx ->
                                    DraftItem(
                                        id = "dyn_${trial}_${rng.nextInt(0, 20)}_$idx",
                                        label = "L$idx",
                                        rank = rng.nextInt(0, 8),
                                        iconSeed = rng.nextInt(0, 1000),
                                    )
                                }
                            val expected =
                                nextDrafts
                                    .map { item ->
                                        val icon =
                                            when (item.iconSeed % 3) {
                                                0 ->
                                                    ShortcutIcon.Monogram(
                                                        item.label.take(2),
                                                        0xFF000000.toInt() or
                                                            (item.iconSeed * 7919),
                                                    )
                                                1 ->
                                                    ShortcutIcon.AdaptiveImage(
                                                        byteArrayOf(
                                                            (item.iconSeed and 0xFF).toByte(),
                                                            ((item.iconSeed ushr 8) and 0xFF)
                                                                .toByte(),
                                                        )
                                                    )
                                                else -> null
                                            }
                                        Shortcut(
                                            id = item.id,
                                            shortLabel = item.label,
                                            target = ShortcutTarget.Uri("crow://item/${item.id}"),
                                            icon = icon,
                                            rank = item.rank,
                                        )
                                    }
                                    .sortedBy { it.rank }
                                    .take(expectedBudget)

                            val beforeCalls = fake.setDynamicCallCount
                            drafts.value = nextDrafts
                            flush()

                            assertTrue(
                                fake.dynamicShortcuts.size <= expectedBudget,
                                "trial=$trial step=$step exceeded maxDynamicCount=$expectedBudget",
                            )
                            assertEquals(
                                expected,
                                fake.dynamicShortcuts,
                                "trial=$trial step=$step ordering/truncation mismatch",
                            )
                            if (expected == prevNormalized) {
                                assertEquals(
                                    beforeCalls,
                                    fake.setDynamicCallCount,
                                    "trial=$trial step=$step equal normalized output must not re-push",
                                )
                            } else {
                                expectedCalls = beforeCalls + 1
                                assertEquals(expectedCalls, fake.setDynamicCallCount)
                                prevNormalized = expected
                            }
                        }
                        2 -> {
                            // Append an item with rank strictly higher than all active slots when
                            // already full -> normalized list is unchanged -> zero redundant push.
                            val current = drafts.peek()
                            if (current.size >= expectedBudget && expectedBudget > 0) {
                                val maxRank = current.maxOf { it.rank }
                                val tailItem =
                                    DraftItem(
                                        id = "tail_${trial}_$step",
                                        label = "Tail",
                                        rank = maxRank + 10,
                                        iconSeed = step,
                                    )
                                val beforeCalls = fake.setDynamicCallCount
                                drafts.value = current + tailItem
                                flush()
                                assertEquals(
                                    beforeCalls,
                                    fake.setDynamicCallCount,
                                    "trial=$trial step=$step truncated-only change must not re-push",
                                )
                            }
                        }
                        3 -> {
                            // Disable subset of active shortcuts -> never leaves stale active entries.
                            val active = fake.dynamicShortcuts
                            if (active.isNotEmpty()) {
                                val victim = active[rng.nextInt(active.size)].id
                                fake.disable(listOf(victim), "Disabled in test")
                                assertTrue(
                                    fake.dynamicShortcuts.none { it.id == victim },
                                    "trial=$trial step=$step disabled shortcut '$victim' remained active",
                                )
                                assertEquals("Disabled in test", fake.disabledShortcuts[victim])
                            }
                        }
                        4 -> {
                            // Remove subset of active shortcuts -> never leaves stale active entries.
                            val active = fake.dynamicShortcuts
                            if (active.isNotEmpty()) {
                                val victim = active[rng.nextInt(active.size)].id
                                fake.remove(listOf(victim))
                                assertTrue(
                                    fake.dynamicShortcuts.none { it.id == victim },
                                    "trial=$trial step=$step removed shortcut '$victim' remained active",
                                )
                            }
                        }
                    }
                }

                // Alternate between explicit handle.dispose() and full owner disposal.
                if (trial % 2 == 0) {
                    handle.dispose()
                } else {
                    disposeRoot()
                }
                assertEquals(
                    0,
                    subscriberCount(drafts),
                    "trial=$trial leaked subscriber on drafts signal",
                )
                assertEquals(
                    0,
                    subscriberCount(noise),
                    "trial=$trial leaked subscriber on noise signal",
                )
                disposeRoot()
            }
        }
    }

    @Test
    fun propertySyncWithRateLimitingAlwaysConvergesOnForegroundReturn() {
        val rng = Random(20261209L)
        repeat(40) { trial ->
            val maxPerActivity = rng.nextInt(1, 7)
            val staticCount = rng.nextInt(0, 3)
            val staticShortcuts =
                List(staticCount) { i ->
                    Shortcut("st_$i", "ST$i", ShortcutTarget.Uri("crow://st/$i"))
                }

            TestProcessHost(initialForeground = true).use { process ->
                val fake =
                    FakeShortcuts(
                        process = process,
                        maxShortcutCountPerActivity = maxPerActivity,
                        staticShortcuts = staticShortcuts,
                    )
                val budget = fake.maxDynamicCount
                val pool =
                    List(5) { idx ->
                        Shortcut(
                            id = "p_$idx",
                            shortLabel = "P$idx",
                            target = ShortcutTarget.Uri("crow://p/$idx"),
                            rank = idx,
                        )
                    }
                val desired = signal(listOf(pool[0]))

                val dispose = root { d ->
                    fake.sync {
                        for (s in desired.value) add(s)
                    }
                    d
                }
                flush()

                repeat(15) { step ->
                    val goBackground = rng.nextBoolean()
                    if (goBackground) {
                        process.setForeground(false)
                        flush()
                        if (rng.nextBoolean()) {
                            fake.setRateLimited(true)
                        }
                    } else {
                        process.setForeground(true)
                        flush()
                    }
                    val count = rng.nextInt(0, pool.size + 1)
                    val next = pool.shuffled(rng).take(count)
                    desired.value = next
                    flush()

                    if (process.isForeground.peek()) {
                        val expected = next.sortedBy { it.rank }.take(budget)
                        assertEquals(
                            expected,
                            fake.dynamicShortcuts,
                            "trial=$trial step=$step mismatch while in foreground",
                        )
                    }
                }

                // Force a background->foreground cycle and assert exact convergence to latest desired.
                process.setForeground(false)
                flush()
                process.setForeground(true)
                flush()
                val finalExpected = desired.peek().sortedBy { it.rank }.take(budget)
                assertEquals(
                    finalExpected,
                    fake.dynamicShortcuts,
                    "trial=$trial failed to converge after foreground return",
                )

                dispose()
                assertEquals(0, subscriberCount(desired))
            }
        }
    }
}
