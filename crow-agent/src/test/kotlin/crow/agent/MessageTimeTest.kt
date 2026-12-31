package crow.agent

import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class MessageTimeTest {
    // 2023-11-14 22:13:20 UTC
    private val clock = TestAgentClock(1_700_000_000_000L)
    private val provider =
        FakeModelProvider(handler = { _, i -> ModelResponse("reply $i", finishReason = "stop") })

    private fun runner(zone: (() -> ZoneId)?) =
        AgentRunner(
            agentId = "huginn",
            model = "test/model",
            systemPrompt = "You are Huginn.",
            provider = provider,
            eventLog = InMemoryAgentEventLog(),
            inbox = InMemoryAgentInbox(),
            clock = clock,
            timeZone = zone,
        )

    @Test
    fun theModelSeesWhenEachMessageWasSentInThePersonsTimeZone() = runBlocking {
        val runner = runner { ZoneId.of("Asia/Tokyo") }
        runner.sendUserMessage("remind me tomorrow")
        runner.runPending()
        clock.advanceBy(25 * 3_600_000L)
        runner.sendUserMessage("did you?")
        runner.runPending()

        val (first, second) = provider.recordedRequests.map { it.messages }
        assertEquals("[Wed 2023-11-15 07:13 +09:00] remind me tomorrow", first[1].content)
        assertEquals("[Thu 2023-11-16 08:13 +09:00] did you?", second[3].content)
        assertEquals("did you?", MessageTime.unstamped(second[3].content))
        assertEquals("reply 0", second[2].content) // its own replies carry no stamp to copy
        // What was sent before is sent the same again, so a provider's prompt cache keeps working.
        assertEquals(first, second.take(first.size))
        assertTrue(first[0].content.startsWith("You are Huginn."))
        assertTrue(MessageTime.PROMPT in first[0].content)
    }

    @Test
    fun withoutATimeZoneNothingIsAdded() = runBlocking {
        val runner = runner(null)
        runner.sendUserMessage("hello")
        runner.runPending()
        val messages = provider.recordedRequests.single().messages
        assertEquals("You are Huginn.", messages[0].content)
        assertEquals("hello", messages[1].content)
    }

    @Test
    fun theLogKeepsThePersonsOwnWords() = runBlocking {
        val log = InMemoryAgentEventLog()
        val runner =
            AgentRunner(
                agentId = "huginn",
                model = "test/model",
                systemPrompt = "",
                provider = provider,
                eventLog = log,
                inbox = InMemoryAgentInbox(),
                clock = clock,
                timeZone = { ZoneId.of("UTC") },
            )
        runner.sendUserMessage("hello")
        runner.runPending()
        assertEquals("hello", AgentReplay.replay(log).messages.first().content)
        assertFalse("[Tue" in log.readFrom(0L).filter { it.event is AgentEvent.UserMessage }.toString())
    }
}
