package crow.agent

import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AgentOutboxTest {
    private val minute = 60_000L
    private val hour = 60 * minute
    private val day = 24 * hour

    private fun tempFile(): File = Files.createTempDirectory("outbox").toFile().resolve("outbox.json")

    private fun msg(key: String, agent: String = "a", proactive: Boolean = true, at: Long = 0) =
        OutboxItem(key, agent, OutboxKind.Message, agent.uppercase(), "text $key", at, proactive)

    private fun approval(key: String, agent: String = "a", proactive: Boolean = true) =
        OutboxItem(key, agent, OutboxKind.Approval, agent.uppercase(), "may I?", 0, proactive)

    private fun at(now: Long, dnd: Boolean = false, viewing: String? = null, minuteOfDay: Int = 12 * 60) =
        OutboxConditions(now, minuteOfDay, viewing, dnd)

    @Test
    fun aDirectReplyGoesOutAtOnceEvenInDoNotDisturbAndSpendsNoBudget() {
        val outbox = AgentOutbox(tempFile()) { OutboxPolicy(level = NotificationLevel.Muted) }
        outbox.enqueue(msg("msg:1", proactive = false))
        val plan = outbox.evaluate(at(0, dnd = true))
        assertEquals(listOf("msg:1"), plan.posts.single().messages.map { it.key })
        assertTrue(plan.posts.single().alert)
    }

    @Test
    fun aBurstWaitsForThePacingGapThenGoesOutAsOneNotification() {
        val outbox = AgentOutbox(tempFile())
        outbox.enqueue(msg("msg:1"))
        assertEquals(1, outbox.evaluate(at(0)).posts.size)
        outbox.enqueue(msg("msg:2"))
        outbox.enqueue(msg("msg:3"))
        assertTrue(outbox.evaluate(at(2 * minute)).isEmpty, "inside the 5-minute gap")
        assertEquals(5 * minute, outbox.nextCheckAt(at(2 * minute)))
        val post = outbox.evaluate(at(5 * minute)).posts.single()
        assertEquals(listOf("msg:1", "msg:2", "msg:3"), post.messages.map { it.key }, "unseen history")
    }

    @Test
    fun theDailyBudgetHoldsMessagesButNeverApprovals() {
        val outbox = AgentOutbox(tempFile()) { OutboxPolicy(level = NotificationLevel.Quiet) }
        for (i in 0 until 2) {
            outbox.enqueue(msg("msg:$i"))
            assertEquals(1, outbox.evaluate(at(i * hour)).posts.size)
        }
        outbox.enqueue(msg("msg:x"))
        outbox.enqueue(approval("apr:1"))
        val post = outbox.evaluate(at(3 * hour)).posts.single()
        assertEquals(listOf("apr:1"), post.newApprovals.map { it.key })
        assertTrue(post.messages.isEmpty(), "out of budget: the message waits")
        assertEquals(day, outbox.nextCheckAt(at(3 * hour)), "the first alert ages out after a day")
        assertEquals(listOf("msg:x"), outbox.evaluate(at(day)).posts.single().messages.map { it.key }.takeLast(1))
    }

    @Test
    fun mutedAgentsNeverAlertOnTheirOwnAndNothingWaitsOnTime() {
        val outbox = AgentOutbox(tempFile()) { OutboxPolicy(level = NotificationLevel.Muted) }
        outbox.enqueue(msg("msg:1"))
        assertTrue(outbox.evaluate(at(0)).isEmpty)
        assertNull(outbox.nextCheckAt(at(0)))
        assertTrue(outbox.evaluate(at(0, viewing = "a")).isEmpty)
        assertTrue(outbox.pending.isEmpty(), "seen in the app")
    }

    @Test
    fun quietHoursHoldUntilTheyEndAcrossMidnight() {
        val quiet = QuietHours(22 * 60, 7 * 60)
        val outbox = AgentOutbox(tempFile()) { OutboxPolicy(quietHours = quiet) }
        outbox.enqueue(msg("msg:1"))
        assertTrue(outbox.evaluate(at(0, minuteOfDay = 23 * 60)).isEmpty)
        assertEquals(8 * hour, outbox.nextCheckAt(at(0, minuteOfDay = 23 * 60)))
        assertEquals(1, outbox.evaluate(at(8 * hour, minuteOfDay = 7 * 60)).posts.size)
    }

    @Test
    fun doNotDisturbHoldsProactiveItemsAndIsNotATimer() {
        val outbox = AgentOutbox(tempFile())
        outbox.enqueue(approval("apr:1"))
        assertTrue(outbox.evaluate(at(0, dnd = true)).isEmpty)
        assertNull(outbox.nextCheckAt(at(0, dnd = true)))
        assertEquals(1, outbox.evaluate(at(1)).posts.size)
    }

    @Test
    fun viewingAnAgentClearsItsNotificationsAndKeysNeverNotifyTwice() {
        val file = tempFile()
        val outbox = AgentOutbox(file)
        outbox.enqueue(msg("msg:1"))
        outbox.enqueue(approval("apr:1"))
        outbox.evaluate(at(0))
        val plan = outbox.evaluate(at(1, viewing = "a"))
        assertEquals(listOf("a"), plan.clearAgents)
        assertEquals(listOf("apr:1"), plan.clearApprovals)
        assertFalse(outbox.enqueue(msg("msg:1")), "a replayed key is a duplicate")
        assertFalse(AgentOutbox(file).enqueue(msg("msg:1")), "also after a restart")
    }

    @Test
    fun resolvingAnApprovalSaysWhetherItsNotificationShouldGo() {
        val outbox = AgentOutbox(tempFile())
        outbox.enqueue(approval("apr:1"))
        assertFalse(outbox.resolve("apr:1"), "never shown")
        outbox.enqueue(approval("apr:2"))
        outbox.evaluate(at(0))
        assertTrue(outbox.resolve("apr:2"))
        assertTrue(outbox.shown.isEmpty())
    }

    @Test
    fun proactiveApprovalSkipsPacingGapWhileMessagesWaitAndSpendsNoBudget() {
        val outbox = AgentOutbox(tempFile()) { OutboxPolicy(level = NotificationLevel.Quiet) }
        outbox.enqueue(msg("msg:1"))
        assertEquals(1, outbox.evaluate(at(0)).posts.size)

        // Inside the 5-minute pacing gap: proactive approval posts at once, proactive message waits.
        outbox.enqueue(msg("msg:2"))
        outbox.enqueue(approval("apr:1"))
        val post = outbox.evaluate(at(1 * minute)).posts.single()
        assertEquals(listOf("apr:1"), post.newApprovals.map { it.key })
        assertTrue(post.messages.isEmpty(), "proactive message still obeys pacing gap")

        // Approval did not spend the daily budget (Quiet = 2; msg:1 spent 1, so msg:2 still fits
        // once the pacing gap from the 1-minute alert ends at 6 minutes).
        assertEquals(6 * minute, outbox.nextCheckAt(at(1 * minute)))
        assertTrue(outbox.evaluate(at(5 * minute)).isEmpty)
        val later = outbox.evaluate(at(6 * minute)).posts.single()
        assertEquals(listOf("msg:1", "msg:2"), later.messages.map { it.key })
    }

    @Test
    fun proactiveApprovalObeysQuietHoursAndNextCheckAtSkipsPacingGapForApproval() {
        val quiet = QuietHours(22 * 60, 7 * 60)
        val outbox = AgentOutbox(tempFile()) { OutboxPolicy(quietHours = quiet) }
        // Direct reply sets lastAlert at 06:58 (2 minutes before quiet hours end).
        outbox.enqueue(msg("msg:direct", proactive = false))
        assertEquals(1, outbox.evaluate(at(0, minuteOfDay = 6 * 60 + 58)).posts.size)

        // Proactive approval at 06:59 is held by quiet hours, NOT by the 5-minute pacing gap.
        outbox.enqueue(approval("apr:1"))
        val t0659 = 1 * minute
        assertTrue(outbox.evaluate(at(t0659, minuteOfDay = 6 * 60 + 59)).isEmpty)
        assertEquals(2 * minute, outbox.nextCheckAt(at(t0659, minuteOfDay = 6 * 60 + 59)))
        val post = outbox.evaluate(at(2 * minute, minuteOfDay = 7 * 60)).posts.single()
        assertEquals(listOf("apr:1"), post.newApprovals.map { it.key })
    }

    /**
     * Random agents, policies, items, screens, Do Not Disturb and restarts. After every step: no
     * agent beats its budget in any day or the pacing gap between proactive message alerts; nothing
     * proactive alerts in Do Not Disturb, quiet hours or on screen; no key is delivered twice; a
     * restart loses nothing. At the end, with the phone free, everything except muted messages goes
     * out.
     */
    @Test
    fun budgetPacingHoldsAndDeliveryHoldForRandomHistories() {
        repeat(300) { seed ->
            val rnd = Random(seed)
            val agents = listOf("a", "b", "c")
            val policies =
                agents.associateWith {
                    OutboxPolicy(
                        level = NotificationLevel.entries.random(rnd),
                        quietHours = if (rnd.nextBoolean()) QuietHours(22 * 60, 7 * 60) else null,
                    )
                }
            val file = tempFile()
            var outbox = AgentOutbox(file) { policies.getValue(it) }
            val delivered = HashSet<String>()
            val budgeted = HashMap<String, MutableList<Long>>()
            val lastAny = HashMap<String, Long>()
            val enqueued = HashSet<String>()
            var now = 0L
            var n = 0

            fun check(c: OutboxConditions, plan: OutboxPlan) {
                for (post in plan.posts) {
                    val fresh = (post.messages + post.newApprovals).filter { it.key !in delivered }
                    assertTrue(fresh.isNotEmpty(), "seed $seed: a post with nothing new")
                    for (item in fresh) assertTrue(delivered.add(item.key), "seed $seed: ${item.key} twice")
                    assertTrue(post.agentId != c.viewingAgentId, "seed $seed: notified the agent on screen")
                    val direct = fresh.any { !it.proactive }
                    val policy = policies.getValue(post.agentId)
                    if (!direct) {
                        assertFalse(c.doNotDisturb, "seed $seed: proactive in DND")
                        assertTrue(policy.quietHours?.contains(c.minuteOfDay) != true, "seed $seed: quiet hours")
                        if (fresh.any { it.kind == OutboxKind.Message }) {
                            lastAny[post.agentId]?.let {
                                assertTrue(c.nowMillis - it >= policy.minIntervalMillis, "seed $seed: pacing")
                            }
                            val times = budgeted.getOrPut(post.agentId) { ArrayList() }
                            times += c.nowMillis
                            val inDay = times.count { c.nowMillis - it < day }
                            assertTrue(inDay <= policy.level.dailyAlerts, "seed $seed: budget $inDay")
                        }
                    }
                    lastAny[post.agentId] = c.nowMillis
                }
            }

            repeat(80) {
                now += listOf(10_000L, 3 * minute, 40 * minute, 7 * hour).random(rnd)
                val c =
                    at(
                        now,
                        dnd = rnd.nextInt(5) == 0,
                        viewing = if (rnd.nextInt(6) == 0) agents.random(rnd) else null,
                        minuteOfDay = ((now / minute) % (24 * 60)).toInt(),
                    )
                when (rnd.nextInt(10)) {
                    in 0..4 -> {
                        val agent = agents.random(rnd)
                        val key = if (rnd.nextInt(4) == 0) "apr:${n++}" else "msg:${n++}"
                        val kind = if (key.startsWith("apr")) OutboxKind.Approval else OutboxKind.Message
                        outbox.enqueue(OutboxItem(key, agent, kind, agent, key, now, rnd.nextInt(4) != 0))
                        enqueued += key
                    }
                    5 -> {
                        val before = outbox.pending to outbox.shown
                        outbox = AgentOutbox(file) { policies.getValue(it) }
                        assertEquals(before, outbox.pending to outbox.shown, "seed $seed: restart lost state")
                    }
                    else -> Unit
                }
                if (c.viewingAgentId != null) {
                    // Items the person saw on screen count as delivered.
                    (outbox.pending + outbox.shown).filter { it.agentId == c.viewingAgentId }.forEach { delivered += it.key }
                }
                check(c, outbox.evaluate(c))
            }

            // The phone is free: follow nextCheckAt until nothing waits on time.
            repeat(200) {
                val c = at(now, minuteOfDay = ((now / minute) % (24 * 60)).toInt())
                check(c, outbox.evaluate(c))
                val next = outbox.nextCheckAt(at(now, minuteOfDay = ((now / minute) % (24 * 60)).toInt())) ?: return@repeat
                now = maxOf(next, now + 1)
            }
            val left = outbox.pending
            assertTrue(
                left.all { it.kind == OutboxKind.Message && policies.getValue(it.agentId).level == NotificationLevel.Muted },
                "seed $seed: still waiting: ${left.map { it.key }}",
            )
        }
    }

    @Test
    fun biometricFlagPersistsAcrossRestartAndDefaultsFalse() {
        val file = Files.createTempDirectory("outbox-bio").toFile().resolve("outbox.json")
        val first = AgentOutbox(file) { OutboxPolicy() }
        first.enqueue(
            OutboxItem(
                key = "apr:a:1",
                agentId = "a",
                kind = OutboxKind.Approval,
                title = "Huginn",
                text = "Pay $24?",
                createdAtMillis = 100L,
                proactive = true,
                requiresBiometrics = true,
            )
        )
        first.enqueue(
            OutboxItem(
                key = "apr:a:2",
                agentId = "a",
                kind = OutboxKind.Approval,
                title = "Huginn",
                text = "Run sh?",
                createdAtMillis = 200L,
                proactive = true,
            )
        )

        val reloaded = AgentOutbox(file) { OutboxPolicy() }
        assertEquals(true, reloaded.pending.first { it.key == "apr:a:1" }.requiresBiometrics)
        assertEquals(false, reloaded.pending.first { it.key == "apr:a:2" }.requiresBiometrics)
    }
}
