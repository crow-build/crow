package crow.agent

import crow.schema.Schemas
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * Integration tests verifying [SensitiveContentFilter] ingestion wiring in [AgentRunner],
 * [AgentToolRegistry], [AgentJsonCodec], [PrivacyReceipt], and R8 [TaintSources] helpers
 * (`RAVEN-R8.md` §2.1, §11).
 */
class SensitiveFilterIntegrationTest {
    @Test
    fun externalEventsAndTaintedTimersAreFilteredWhilePersonTypedTextIsNeverFiltered() = runBlocking {
        val clock = TestAgentClock()
        val log = InMemoryAgentEventLog()
        val inbox = InMemoryAgentInbox()
        val provider =
            FakeModelProvider(
                listOf(
                    ModelResponse("Checked."),
                    ModelResponse("Noted."),
                    ModelResponse("Done."),
                )
            )
        val runner =
            AgentRunner(
                agentId = "raven-filter",
                model = "test/m",
                systemPrompt = "Help.",
                provider = provider,
                eventLog = log,
                inbox = inbox,
                clock = clock,
            )

        // 1. Untrusted ExternalEvent with OTP + bank alert -> filtered before eventLog & provider.
        inbox.enqueue(
            InboxEvent.ExternalEvent(
                id = "ext_1",
                source = "notification:com.chase.sig.android",
                text = "Your verification code is 849201. Rent \$1,850.00 debited from account 4242.",
                provenance = Provenance.Untrusted,
                createdAtMillis = clock.nowMillis(),
            )
        )
        val run1 = runner.runPending()
        assertEquals(AgentRunStatus.Completed, run1.status)

        val absorbedExt =
            log.readFrom(0L)
                .map { it.event }
                .filterIsInstance<AgentEvent.UserMessage>()
                .single { it.id == "ext_1" }
        assertFalse("849201" in absorbedExt.text)
        assertFalse("1,850.00" in absorbedExt.text)
        assertFalse("4242" in absorbedExt.text)
        assertTrue(SensitiveContentFilter.TOKEN_OTP_CODE in absorbedExt.text)
        assertTrue(SensitiveContentFilter.TOKEN_AMOUNT in absorbedExt.text)
        assertTrue(SensitiveContentFilter.TOKEN_ACCOUNT in absorbedExt.text)
        assertEquals(
            listOf(
                HiddenItem(HiddenItemKind.OtpCode, 1),
                HiddenItem(HiddenItemKind.MoneyAmount, 2),
            ),
            absorbedExt.hiddenItems,
        )

        val receipt1 = run1.receipts.single()
        assertFalse("849201" in receipt1.requestPayloadRedacted)
        assertFalse("1,850.00" in receipt1.requestPayloadRedacted)
        assertEquals(absorbedExt.hiddenItems, receipt1.hiddenItems)

        // 2. Tainted TimerFired payload -> filtered; Trusted TimerFired -> NOT filtered.
        inbox.enqueue(
            InboxEvent.TimerFired(
                timerId = "t_tainted",
                label = "Bank check",
                payload = "Security code 551122 and key AKIAIOSFODNN7EXAMPLE",
                createdAtMillis = clock.nowMillis(),
                provenance = Provenance.Untrusted,
            )
        )
        inbox.enqueue(
            InboxEvent.TimerFired(
                timerId = "t_clean",
                label = "Clean reminder",
                payload = "Your verification code is 777888",
                createdAtMillis = clock.nowMillis(),
                provenance = Provenance.Trusted,
            )
        )
        val run2 = runner.runPending()
        assertEquals(AgentRunStatus.Completed, run2.status)

        val notes = log.readFrom(0L).map { it.event }.filterIsInstance<AgentEvent.SystemNote>()
        val taintedNote = notes.single { it.id.startsWith("timer:t_tainted:") }
        assertFalse("551122" in taintedNote.text)
        assertFalse("AKIAIOSFODNN7EXAMPLE" in taintedNote.text)
        assertEquals(
            listOf(
                HiddenItem(HiddenItemKind.OtpCode, 1),
                HiddenItem(HiddenItemKind.RawCredential, 1),
            ),
            taintedNote.hiddenItems,
        )

        val cleanNote = notes.single { it.id.startsWith("timer:t_clean:") }
        assertTrue("777888" in cleanNote.text, "Trusted timer payload must not be filtered")
        assertTrue(cleanNote.hiddenItems.isEmpty())

        // 3. Person-typed UserMessage is NEVER filtered even with OTP / card / credential.
        runner.startFresh()
        val typedText =
            "My verification code is 991122, card 4111-1111-1111-1111, rent \$1,850.00 debited from account 4242"
        runner.sendUserMessage(typedText, id = "user_typed_1")
        val run3 = runner.runPending()
        assertEquals(AgentRunStatus.Completed, run3.status)

        val typedEvent =
            log.readFrom(0L)
                .map { it.event }
                .filterIsInstance<AgentEvent.UserMessage>()
                .single { it.id == "user_typed_1" }
        assertEquals(typedText, typedEvent.text)
        assertTrue(typedEvent.hiddenItems.isEmpty())
        assertTrue(run3.receipts.single().hiddenItems.isEmpty())
        assertTrue("991122" in run3.receipts.single().requestPayloadRedacted)
    }

    @Test
    fun untrustedToolOutputsAreFilteredBeforeLogAppendAndAggregatedIntoReceipt() = runBlocking {
        val emptySchema = Schemas.objectOf<Unit> { construct {} }
        val untrustedTool =
            object : AgentTool<Unit> {
                override val name = "read_sms"
                override val description = "Reads SMS"
                override val parameters = emptySchema
                override val risk = ToolRisk.ReadOnly

                override suspend fun execute(args: Unit, context: ToolCallContext) =
                    ToolExecutionResult(
                        output = "Chase Alert: \$450.00 debited from account ending 4242. Code: 849201 verification code.",
                        provenance = Provenance.Untrusted,
                        source = TaintSources.notification("com.chase.sig.android"),
                    )
            }
        val trustedTool =
            object : AgentTool<Unit> {
                override val name = "trusted_echo"
                override val description = "Trusted local echo"
                override val parameters = emptySchema
                override val risk = ToolRisk.ReadOnly

                override suspend fun execute(args: Unit, context: ToolCallContext) =
                    ToolExecutionResult(
                        output = "Your verification code is 112233",
                        provenance = Provenance.Trusted,
                    )
            }

        val log = InMemoryAgentEventLog()
        val inbox = InMemoryAgentInbox()
        val provider =
            FakeModelProvider(
                listOf(
                    ModelResponse(
                        "",
                        toolCalls =
                            listOf(
                                ModelToolCall("c1", "read_sms", "{}"),
                                ModelToolCall("c2", "trusted_echo", "{}"),
                            ),
                    ),
                    ModelResponse("Finished."),
                )
            )
        val runner =
            AgentRunner(
                agentId = "raven-tools",
                model = "test/m",
                systemPrompt = "Help.",
                provider = provider,
                tools = AgentToolRegistry(listOf(untrustedTool, trustedTool)),
                eventLog = log,
                inbox = inbox,
                clock = TestAgentClock(),
            )

        runner.sendUserMessage("Check messages", id = "m1")
        val result = runner.runPending()
        assertEquals(AgentRunStatus.Completed, result.status)

        val toolResults = log.readFrom(0L).map { it.event }.filterIsInstance<AgentEvent.ToolResult>()
        val smsResult = toolResults.single { it.callId == "c1" }
        assertFalse("450.00" in smsResult.output)
        assertFalse("4242" in smsResult.output)
        assertFalse("849201" in smsResult.output)
        assertEquals(
            listOf(
                HiddenItem(HiddenItemKind.OtpCode, 1),
                HiddenItem(HiddenItemKind.MoneyAmount, 2),
            ),
            smsResult.hiddenItems,
        )

        val trustedResult = toolResults.single { it.callId == "c2" }
        assertTrue("112233" in trustedResult.output, "Trusted tool output must not be filtered")
        assertTrue(trustedResult.hiddenItems.isEmpty())

        // Turn 1 receipt had no hidden items; Turn 2 receipt carries the untrusted tool's hiddenItems.
        assertEquals(2, result.receipts.size)
        assertTrue(result.receipts[0].hiddenItems.isEmpty())
        assertEquals(smsResult.hiddenItems, result.receipts[1].hiddenItems)
        assertFalse("849201" in result.receipts[1].requestPayloadRedacted)
    }

    @Test
    fun sensitiveFilterModeOffDisablesRedactionForExternalEventsAndTools() = runBlocking {
        val emptySchema = Schemas.objectOf<Unit> { construct {} }
        val untrustedTool =
            object : AgentTool<Unit> {
                override val name = "read_sms"
                override val description = "Reads SMS"
                override val parameters = emptySchema
                override val risk = ToolRisk.ReadOnly

                override suspend fun execute(args: Unit, context: ToolCallContext) =
                    ToolExecutionResult(
                        output = "Your verification code is 849201",
                        provenance = Provenance.Untrusted,
                        source = TaintSources.notification("com.example.sms"),
                    )
            }
        val log = InMemoryAgentEventLog()
        val inbox = InMemoryAgentInbox()
        val provider =
            FakeModelProvider(
                listOf(
                    ModelResponse("", toolCalls = listOf(ModelToolCall("c1", "read_sms", "{}"))),
                    ModelResponse("Done."),
                )
            )
        val runner =
            AgentRunner(
                agentId = "raven-off",
                model = "test/m",
                systemPrompt = "Help.",
                provider = provider,
                tools = AgentToolRegistry(listOf(untrustedTool)),
                eventLog = log,
                inbox = inbox,
                clock = TestAgentClock(),
                sensitiveFilterMode = { SensitiveFilterMode.Off },
            )

        inbox.enqueue(
            InboxEvent.ExternalEvent(
                id = "ext_off",
                source = "notification:com.example.sms",
                text = "Login code 445566",
                provenance = Provenance.Untrusted,
                createdAtMillis = 100L,
            )
        )
        val res = runner.runPending()
        assertEquals(AgentRunStatus.Completed, res.status)

        val ext = log.readFrom(0L).map { it.event }.filterIsInstance<AgentEvent.UserMessage>().single()
        assertTrue("445566" in ext.text)
        assertTrue(ext.hiddenItems.isEmpty())

        val toolRes = log.readFrom(0L).map { it.event }.filterIsInstance<AgentEvent.ToolResult>().single()
        assertTrue("849201" in toolRes.output)
        assertTrue(toolRes.hiddenItems.isEmpty())
        assertTrue(res.receipts.all { it.hiddenItems.isEmpty() })
    }

    @Test
    fun codecRoundTripsHiddenItemsAndDecodesLegacyLogsWithoutHiddenItems() {
        val items =
            listOf(
                HiddenItem(HiddenItemKind.OtpCode, 2),
                HiddenItem(HiddenItemKind.MoneyAmount, 3),
            )
        val events =
            listOf(
                AgentEvent.UserMessage(
                    id = "u1",
                    text = "Code [hidden:2fa-code]",
                    provenance = Provenance.Untrusted,
                    timestampMillis = 10L,
                    source = TaintSources.notification("com.whatsapp"),
                    hiddenItems = items,
                ),
                AgentEvent.SystemNote(
                    id = "s1",
                    text = "[Timer: bank] [hidden:amount]",
                    provenance = Provenance.Untrusted,
                    timestampMillis = 20L,
                    source = TaintSources.timer("bank"),
                    hiddenItems = listOf(HiddenItem(HiddenItemKind.MoneyAmount, 1)),
                ),
                AgentEvent.ToolResult(
                    runId = "run_1",
                    callId = "c1",
                    toolName = "read_sms",
                    output = "[hidden:credential]",
                    isError = false,
                    provenance = Provenance.Untrusted,
                    timestampMillis = 30L,
                    source = TaintSources.screen("com.android.chrome"),
                    hiddenItems = listOf(HiddenItem(HiddenItemKind.RawCredential, 1)),
                ),
                AgentEvent.PrivacyReceiptRecorded(
                    receipt =
                        PrivacyReceipt(
                            runId = "run_1",
                            provider = "fake",
                            model = "m",
                            destination = "fake://local",
                            requestPayloadRedacted = "{}",
                            substitutedSecrets = emptyList(),
                            timestampMillis = 40L,
                            turnIndex = 1,
                            hiddenItems = items,
                        ),
                    timestampMillis = 40L,
                ),
            )

        val dir = Files.createTempDirectory("crow-hidden-wal").toFile().apply { deleteOnExit() }
        val wal = File(dir, "events.wal")
        FileAgentEventLog(wal, fsync = false).use { log ->
            for (ev in events) log.append(ev)
        }
        FileAgentEventLog(wal, fsync = false).use { log ->
            assertEquals(events, log.readFrom(0L).map { it.event })
        }

        // Legacy events written before R8a1 (no hiddenItems key) decode cleanly with emptyList().
        val legacyJsons =
            listOf(
                """{"type":"user_message","id":"old_u","text":"hi","provenance":"Trusted","source":null,"ts":1}""",
                """{"type":"system_note","id":"old_s","text":"note","provenance":"Trusted","source":null,"ts":2}""",
                """{"type":"tool_result","runId":"r1","callId":"c1","toolName":"t","output":"ok","isError":false,"provenance":"Trusted","source":null,"ts":3}""",
                """{"type":"privacy_receipt","receipt":{"runId":"r1","provider":"fake","model":"m","destination":"fake://local","requestPayloadRedacted":"{}","substitutedSecrets":[],"timestampMillis":4},"ts":4}""",
            )
        for (raw in legacyJsons) {
            when (val decoded = AgentJsonCodec.decodeEvent(raw)) {
                is AgentEvent.UserMessage -> assertTrue(decoded.hiddenItems.isEmpty())
                is AgentEvent.SystemNote -> assertTrue(decoded.hiddenItems.isEmpty())
                is AgentEvent.ToolResult -> assertTrue(decoded.hiddenItems.isEmpty())
                is AgentEvent.PrivacyReceiptRecorded -> assertTrue(decoded.receipt.hiddenItems.isEmpty())
                else -> error("Unexpected event: $decoded")
            }
        }
    }

    @Test
    fun taintSourcesR8HelpersNormalizeAndRedactSecrets() {
        assertEquals("notification:com.whatsapp", TaintSources.notification("  com.whatsapp \n"))
        assertEquals("notification:unknown", TaintSources.notification("   "))
        assertEquals(
            "notification:com.[redacted]",
            TaintSources.notification("com.secret1234", secretValues = listOf("secret1234")),
        )

        assertEquals("screen:com.android.chrome", TaintSources.screen("com.android.chrome\t"))
        assertEquals("screen:unknown", TaintSources.screen(""))
        assertEquals(
            "screen:app.[redacted]",
            TaintSources.screen("app.topsecret", secretValues = listOf("topsecret")),
        )

        assertEquals("contacts", TaintSources.CONTACTS)
        assertEquals("calendar", TaintSources.CALENDAR)
    }

    @Test
    fun preFilteredExternalEventPreservesAndMergesHiddenItemsOnPrivacyReceipt() = runBlocking {
        val preFiltered =
            SensitiveContentFilter.filter(
                text = "Your Chase verification code is 849201.",
                source = TaintSources.screen("com.bank.app"),
            )
        assertEquals(listOf(HiddenItem(HiddenItemKind.OtpCode, 1)), preFiltered.hiddenItems)

        val clock = TestAgentClock(initialMillis = 5_000L)
        val log = InMemoryAgentEventLog()
        val inbox = InMemoryAgentInbox()
        val provider =
            FakeModelProvider(
                listOf(
                    ModelResponse("Summarized."),
                    ModelResponse("Merged."),
                )
            )
        val runner =
            AgentRunner(
                agentId = "primary",
                model = "test/m",
                systemPrompt = "Help.",
                provider = provider,
                eventLog = log,
                inbox = inbox,
                clock = clock,
            )

        // 1. Pre-filtered screen snapshot (no raw OTP remains in text) still reports OtpCode(1) on receipt.
        inbox.enqueue(
            InboxEvent.ExternalEvent(
                id = "screen:tok_1",
                source = TaintSources.screen("com.bank.app"),
                text = preFiltered.text,
                provenance = Provenance.Untrusted,
                createdAtMillis = clock.nowMillis(),
                hiddenItems = preFiltered.hiddenItems,
            )
        )
        inbox.enqueue(
            InboxEvent.UserMessage(
                id = "u_1",
                text = "Summarize this",
                provenance = Provenance.Trusted,
                createdAtMillis = clock.nowMillis() + 1L,
            )
        )
        val run1 = runner.runPending()
        assertEquals(AgentRunStatus.Completed, run1.status)
        val absorbed1 =
            log.readFrom(0L)
                .map { it.event }
                .filterIsInstance<AgentEvent.UserMessage>()
                .single { it.id == "screen:tok_1" }
        assertEquals(listOf(HiddenItem(HiddenItemKind.OtpCode, 1)), absorbed1.hiddenItems)
        assertEquals(listOf(HiddenItem(HiddenItemKind.OtpCode, 1)), run1.receipts.single().hiddenItems)

        // 2. When pre-filtered hiddenItems combine with newly caught tokens during ingestion, counts merge.
        runner.startFresh()
        inbox.enqueue(
            InboxEvent.ExternalEvent(
                id = "screen:tok_2",
                source = TaintSources.screen("com.bank.app"),
                text = "${preFiltered.text} Backup token sk-proj-abcdefghijklmnopqrstuvwxyz1234",
                provenance = Provenance.Untrusted,
                createdAtMillis = clock.nowMillis() + 10L,
                hiddenItems = preFiltered.hiddenItems,
            )
        )
        val run2 = runner.runPending()
        assertEquals(AgentRunStatus.Completed, run2.status)
        val expectedMerged =
            listOf(
                HiddenItem(HiddenItemKind.OtpCode, 1),
                HiddenItem(HiddenItemKind.RawCredential, 1),
            )
        assertEquals(expectedMerged, run2.receipts.single().hiddenItems)
    }

    @Test
    fun fileAgentInboxRoundTripsExternalEventHiddenItemsAndDecodesLegacyFormat() {
        val dir = Files.createTempDirectory("crow-inbox-hidden").toFile().apply { deleteOnExit() }
        val hidden =
            listOf(
                HiddenItem(HiddenItemKind.OtpCode, 1),
                HiddenItem(HiddenItemKind.MoneyAmount, 2),
            )
        val withHidden =
            InboxEvent.ExternalEvent(
                id = "screen:tok_a",
                source = TaintSources.screen("com.android.chrome"),
                text = "Code [hidden:2fa-code] balance [hidden:amount] [hidden:account]",
                provenance = Provenance.Untrusted,
                createdAtMillis = 100L,
                hiddenItems = hidden,
            )
        val withoutHidden =
            InboxEvent.ExternalEvent(
                id = "screen:tok_b",
                source = TaintSources.screen("com.android.chrome"),
                text = "Plain recipe text",
                provenance = Provenance.Untrusted,
                createdAtMillis = 200L,
            )

        // Encoded JSON omits "hiddenItems" when empty and includes it when non-empty.
        val encodedEmpty = FileAgentInbox.encodeInboxEvent(withoutHidden)
        assertFalse("hiddenItems" in encodedEmpty, "Empty hiddenItems should be omitted: $encodedEmpty")
        val encodedNonEmpty = FileAgentInbox.encodeInboxEvent(withHidden)
        assertTrue("hiddenItems" in encodedNonEmpty, "Non-empty hiddenItems should be persisted: $encodedNonEmpty")

        FileAgentInbox(dir, fsync = false).use { inbox ->
            inbox.enqueue(withHidden)
            inbox.enqueue(withoutHidden)
        }
        FileAgentInbox(dir, fsync = false).use { inbox ->
            val pending = inbox.pending().map { it.event }
            assertEquals(listOf(withHidden, withoutHidden), pending)
        }

        // Legacy external_event WAL payload written before hiddenItems existed decodes with emptyList().
        val legacyRaw =
            """{"type":"external_event","id":"old_ext","source":"notification:com.chat","text":"hello","provenance":"Untrusted","ts":42}"""
        val decoded = FileAgentInbox.decodeInboxEvent(legacyRaw) as InboxEvent.ExternalEvent
        assertEquals("old_ext", decoded.id)
        assertEquals("notification:com.chat", decoded.source)
        assertEquals("hello", decoded.text)
        assertEquals(Provenance.Untrusted, decoded.provenance)
        assertEquals(42L, decoded.createdAtMillis)
        assertTrue(decoded.hiddenItems.isEmpty())
    }
}
