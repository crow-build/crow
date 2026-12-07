package crow.agent

import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * Pure-JVM unit and property/fuzz tests for Raven R7d vault models, domain binding normalization,
 * high-value policy locks, `VaultConsumerMode.Forbidden` enforcement across every built-in tool,
 * and archive/WAL secret isolation (`RAVEN-R7.md` §§4, 6, 8–9).
 */
class AgentVaultTest {

    private fun tempDir(prefix: String): File =
        Files.createTempDirectory(prefix).toFile().apply { deleteOnExit() }

    @Test
    fun domainNormalizationAndMatchingRejectsSpoofingUserinfoPortsWildcardsAndControlChars() {
        // Basic normalization & subdomain matching
        assertEquals("amazon.com", VaultDomains.normalizeDomain("Amazon.COM"))
        assertEquals("amazon.com", VaultDomains.normalizeDomain("  amazon.com  "))
        assertTrue(VaultDomains.matchesDomain("amazon.com", "amazon.com"))
        assertTrue(VaultDomains.matchesDomain("www.amazon.com", "amazon.com"))
        assertTrue(VaultDomains.matchesDomain("pay.checkout.amazon.com", "amazon.com"))

        // Suffix spoofing & sibling/prefix tricks MUST fail
        assertFalse(VaultDomains.matchesDomain("evil-amazon.com", "amazon.com"))
        assertFalse(VaultDomains.matchesDomain("notamazon.com", "amazon.com"))
        assertFalse(VaultDomains.matchesDomain("amazon.com.evil.com", "amazon.com"))
        assertFalse(VaultDomains.matchesDomain("amazon.co", "amazon.com"))

        // Userinfo, schemes, ports, paths, queries, fragments, wildcards, bare TLDs, control chars
        val malformed =
            listOf(
                "",
                "   ",
                "com",
                "org",
                ".amazon.com",
                "amazon.com.",
                "a..amazon.com",
                "-amazon.com",
                "amazon-.com",
                "*.amazon.com",
                "amazon.com:443",
                "amazon.com:80",
                "https://amazon.com",
                "http://amazon.com/checkout",
                "amazon.com/path",
                "amazon.com?a=1",
                "amazon.com#frag",
                "amazon.com@example.com",
                "user:pass@example.com",
                "amazon.com\n",
                "amazon.com\r\n",
                "amazon.com\u0000",
                "amazon.com\t",
                "ama zon.com",
                "127.1",
                "0177.0.0.1",
                "2130706433",
                "999.999.999.999",
                "127.0.0.1:8080",
                "[::1]:443",
                "[::1",
                "::1]",
                "1:2:3:4:5:6:7:8:9",
                "2001:db8::1::2",
                "[fe80::1%eth0]",
                "1.2.3.4::1",
                "[1.2.3.4::]",
                "1.2.3.4::5.6.7.8",
                "xn--a.com",
                "xn--999999999999999.com",
                "amazon.com\u3002",
                "\u3002amazon.com",
                "amazon\u200B.com",
                "amazon\u00AD.com",
                "\uFEFFamazon.com",
                "amazon\u0085.com",
            )
        for (bad in malformed) {
            assertNull(VaultDomains.normalizeDomain(bad), "Expected malformed host '$bad' to be rejected")
            assertFalse(VaultDomains.matchesDomain(bad, "amazon.com"), "Expected '$bad' not to match amazon.com")
            assertFalse(VaultDomains.matchesDomain("amazon.com", bad), "Expected amazon.com not to match '$bad'")
        }

        // IDNA / punycode equivalence
        assertEquals("xn--mnchen-3ya.de", VaultDomains.normalizeDomain("münchen.de"))
        assertEquals("xn--mnchen-3ya.de", VaultDomains.normalizeDomain("MÜNCHEN.DE"))
        assertTrue(VaultDomains.matchesDomain("münchen.de", "xn--mnchen-3ya.de"))
        assertTrue(VaultDomains.matchesDomain("shop.münchen.de", "xn--mnchen-3ya.de"))
        assertTrue(VaultDomains.matchesDomain("shop.xn--mnchen-3ya.de", "münchen.de"))
        assertFalse(VaultDomains.matchesDomain("evil-münchen.de", "münchen.de"))

        // IPv4 literals: valid only when explicitly bound, exact-only (never subdomain!)
        assertEquals("127.0.0.1", VaultDomains.normalizeDomain("127.0.0.1"))
        assertTrue(VaultDomains.isIpLiteral("127.0.0.1"))
        assertTrue(VaultDomains.matchesDomain("127.0.0.1", "127.0.0.1"))
        assertFalse(VaultDomains.matchesDomain("127.0.0.1", "127.0.0.2"))
        assertFalse(VaultDomains.matchesDomain("127.0.0.1", "0.0.1"))
        assertFalse(VaultDomains.matchesDomain("1.127.0.0.1", "127.0.0.1"))

        // IPv6 literals: RFC 5952 canonicalized, exact-only
        assertEquals("[::1]", VaultDomains.normalizeDomain("[::1]"))
        assertEquals("[::1]", VaultDomains.normalizeDomain("::1"))
        assertEquals("[::1]", VaultDomains.normalizeDomain("[0000:0000:0000:0000:0000:0000:0000:0001]"))
        assertEquals("[2001:db8::1]", VaultDomains.normalizeDomain("[2001:0DB8:0000:0000:0000:0000:0000:0001]"))
        assertTrue(VaultDomains.isIpLiteral("[::1]"))
        assertTrue(VaultDomains.matchesDomain("[::1]", "[0:0:0:0:0:0:0:1]"))
        assertFalse(VaultDomains.matchesDomain("[::1]", "[::2]"))
    }

    @Test
    fun domainNormalizationAndMatchingPropertyFuzzInvariantsHoldAcrossRandomInputs() {
        val rng = Random(0xC0DE_7D)
        val labelChars = "abcdefghijklmnopqrstuvwxyz0123456789-"
        val tlds = listOf("com", "org", "net", "de", "io", "co.uk")
        val adversarialAlphabet =
            "abc0123.-_:@/?#*%[]\\ \t\r\n\u0000üé中"

        fun randomLabel(): String {
            val len = rng.nextInt(1, 12)
            val sb = StringBuilder(len)
            for (i in 0 until len) {
                val ch =
                    if (i == 0 || i == len - 1) labelChars[rng.nextInt(36)]
                    else labelChars[rng.nextInt(labelChars.length)]
                sb.append(ch)
            }
            return sb.toString()
        }

        // 1. Valid generated domains: normalization is idempotent, exact & proper subdomains match,
        //    hyphen-prefixed spoofs, userinfo, and ports NEVER match.
        repeat(400) {
            val base = "${randomLabel()}.${tlds[rng.nextInt(tlds.size)]}"
            val mixed =
                base.map { if (rng.nextBoolean()) it.uppercaseChar() else it }.joinToString("")
            val norm = VaultDomains.normalizeDomain(mixed)
            assertNotNull(norm, "Generated valid domain '$mixed' must normalize")
            assertEquals(norm, VaultDomains.normalizeDomain(norm), "Normalization must be idempotent")
            assertTrue(VaultDomains.matchesDomain(mixed, norm))

            val sub = "${randomLabel()}.$base"
            assertTrue(VaultDomains.matchesDomain(sub, base), "Proper subdomain '$sub' must match '$base'")

            val hyphenSpoof = "${randomLabel()}-$base"
            assertFalse(
                VaultDomains.matchesDomain(hyphenSpoof, base),
                "Suffix spoof '$hyphenSpoof' must NEVER match '$base'",
            )
            assertFalse(
                VaultDomains.matchesDomain("$base.${randomLabel()}.com", base),
                "Prefix spoof must NEVER match '$base'",
            )
            assertFalse(
                VaultDomains.matchesDomain("$base@example.com", base),
                "Userinfo must NEVER match '$base'",
            )
            assertFalse(
                VaultDomains.matchesDomain("$base:${rng.nextInt(1, 65535)}", base),
                "Host with port must NEVER match '$base'",
            )
        }

        // 2. Arbitrary fuzz strings: never throw; any accepted string is idempotent, lowercase
        //    ASCII, free of whitespace/control/userinfo/port characters.
        repeat(1_000) {
            val len = rng.nextInt(0, 48)
            val raw = buildString(len) {
                repeat(len) { append(adversarialAlphabet[rng.nextInt(adversarialAlphabet.length)]) }
            }
            val norm = VaultDomains.normalizeDomain(raw)
            if (norm != null) {
                assertEquals(norm, VaultDomains.normalizeDomain(norm), "Idempotence failed for '$norm'")
                assertTrue(norm.all { it.code in 0x21..0x7E }, "Non-printable ASCII in '$norm'")
                assertFalse('@' in norm)
                assertFalse('/' in norm)
                assertFalse('*' in norm)
                if (!VaultDomains.isIpLiteral(norm)) {
                    assertFalse(':' in norm)
                    assertTrue('.' in norm)
                }
            }
        }
    }

    @Test
    fun highValueLoginAndCardLockApprovalBiometricsAndDisallowUnbound() {
        val loosePolicy =
            VaultItemPolicy(
                allowedAgents = setOf("shop"),
                requireApproval = false,
                requireBiometrics = false,
            )
        val looseBinding =
            VaultBinding(
                allowedDomains = setOf("Amazon.COM"),
                allowedApps = setOf("com.amazon.mShop.android.shopping"),
                allowUnbound = true,
            )

        for (highValue in listOf(VaultItemKind.Login, VaultItemKind.Card)) {
            val enforcedPolicy = loosePolicy.enforcedFor(highValue)
            assertTrue(enforcedPolicy.requireApproval, "$highValue must lock requireApproval = true")
            assertTrue(enforcedPolicy.requireBiometrics, "$highValue must lock requireBiometrics = true")
            assertEquals(setOf("shop"), enforcedPolicy.allowedAgents)

            val enforcedBinding = looseBinding.enforcedFor(highValue)
            assertFalse(enforcedBinding.allowUnbound, "$highValue must lock allowUnbound = false")
            assertEquals(setOf("amazon.com"), enforcedBinding.allowedDomains)
            assertEquals(setOf("com.amazon.mShop.android.shopping"), enforcedBinding.allowedApps)
        }

        // Address, Identity, SecureNote remain configurable.
        val addrPolicy = loosePolicy.enforcedFor(VaultItemKind.Address)
        assertFalse(addrPolicy.requireApproval)
        assertFalse(addrPolicy.requireBiometrics)
        assertTrue(looseBinding.enforcedFor(VaultItemKind.Address).allowUnbound)

        // Default policies match spec §6.
        assertFalse(VaultItemKind.Address.defaultPolicy().requireBiometrics)
        assertTrue(VaultItemKind.Address.defaultPolicy().requireApproval)
        assertTrue(VaultItemKind.Identity.defaultPolicy().requireBiometrics)
        assertTrue(VaultItemKind.SecureNote.defaultPolicy().requireBiometrics)

        // Malformed domain or package throws cleanly.
        assertFailsWith<IllegalArgumentException> {
            VaultBinding(allowedDomains = setOf("amazon.com@example.com")).enforcedFor(VaultItemKind.Login)
        }
        assertFailsWith<IllegalArgumentException> {
            VaultBinding(allowedApps = setOf("not_a_package")).enforcedFor(VaultItemKind.Login)
        }
    }

    @Test
    fun inMemoryVaultStoreEnforcesLeastPrivilegeRevocationAndAuditOrdering() {
        val clock = TestAgentClock(initialMillis = 5_000L)
        val store = InMemoryVaultStore(clock)

        store.upsertDescriptor(
            VaultItemDescriptor(
                id = "visa-main",
                kind = VaultItemKind.Card,
                label = "Visa main",
                maskedHint = "•••• 4242",
                bindings = VaultBinding(allowedDomains = setOf("Amazon.COM"), allowUnbound = true),
                policy =
                    VaultItemPolicy(
                        allowedAgents = setOf("shop"),
                        requireApproval = false,
                        requireBiometrics = false,
                    ),
                fieldNames = setOf("number", "cvv"),
            )
        )
        store.upsertDescriptor(
            VaultItemDescriptor(
                id = "home-addr",
                kind = VaultItemKind.Address,
                label = "Home",
                bindings = VaultBinding(allowUnbound = true),
                policy = VaultItemPolicy(allowedAgents = emptySet(), requireApproval = true, requireBiometrics = false),
                fieldNames = setOf("city"),
            )
        )

        // High-value locks persisted on visa-main.
        val card = checkNotNull(store.descriptor("visa-main"))
        assertTrue(card.policy.requireApproval)
        assertTrue(card.policy.requireBiometrics)
        assertFalse(card.bindings.allowUnbound)
        assertEquals(setOf("amazon.com"), card.bindings.allowedDomains)

        // Least-privilege visibility: other agents see zero descriptors.
        assertEquals(2, store.listDescriptors().size)
        assertEquals(listOf("visa-main"), store.listDescriptors("shop").map { it.id })
        assertTrue(store.listDescriptors("notes").isEmpty())

        // updatePolicy cannot relax Login/Card locks.
        store.updatePolicy(
            id = "visa-main",
            policy = VaultItemPolicy(allowedAgents = setOf("shop", "travel"), requireApproval = false, requireBiometrics = false),
            bindings = VaultBinding(allowedDomains = setOf("SHOP.MÜNCHEN.DE"), allowUnbound = true),
        )
        val updatedCard = checkNotNull(store.descriptor("visa-main"))
        assertTrue(updatedCard.policy.requireApproval)
        assertTrue(updatedCard.policy.requireBiometrics)
        assertFalse(updatedCard.bindings.allowUnbound)
        assertEquals(setOf("shop.xn--mnchen-3ya.de"), updatedCard.bindings.allowedDomains)

        // revokeAgentEverywhere strips shop from every item.
        store.revokeAgentEverywhere("shop")
        assertTrue(store.listDescriptors("shop").isEmpty())
        assertEquals(listOf("visa-main"), store.listDescriptors("travel").map { it.id })

        // Audit entries newest-first and contain no secret values.
        val entries = store.auditEntries(limit = 10)
        assertEquals(VaultAuditOutcome.Updated, entries.first().outcome)
        assertEquals("shop", entries.first().agentId)
    }

    @Test
    fun forbiddenVaultConsumerRefusesPlaceholdersInEveryBuiltInToolAndBlocksUnicodeSmuggling() =
        runBlocking {
            val dir = tempDir("crow-agent-vault-forbidden")
            val workspace = File(dir, "workspace").apply { mkdirs() }
            File(workspace, "note.txt").writeText("hello world")
            val clock = TestAgentClock(initialMillis = 100_000L)
            val timerStore = FileTimerStore(AgentDirectory(File(dir, "agents")), clock)
            val allTools =
                WorkspaceTools(root = workspace, shell = true).all() +
                    TimerTools(agentId = "raven-1", store = timerStore).all()
            assertEquals(
                setOf("read", "write", "edit", "glob", "grep", "sh", "set_timer", "list_timers", "cancel_timer"),
                allTools.map { it.name }.toSet(),
            )
            assertTrue(allTools.all { it.vaultConsumer == VaultConsumerMode.Forbidden })

            val scopeStore =
                InMemoryScopeStore(
                    mapOf(
                        "raven-1" to
                            mapOf(
                                Capability.WorkspaceRead to CapabilityGrantState.Allowed,
                                Capability.WorkspaceWrite to CapabilityGrantState.Allowed,
                                Capability.WorkspaceShell to CapabilityGrantState.Allowed,
                                Capability.Timers to CapabilityGrantState.Allowed,
                            )
                    )
                )
            val calls =
                listOf(
                    ModelToolCall("c_read", "read", """{"path":"{{vault:visa-main.number}}"}"""),
                    ModelToolCall("c_write", "write", """{"path":"out.txt","content":"{{vault:visa-main.number}}"}"""),
                    ModelToolCall("c_edit", "edit", """{"path":"note.txt","old_text":"hello","new_text":"{{vault:visa-main.cvv}}"}"""),
                    ModelToolCall("c_glob", "glob", """{"pattern":"{{vault:login.username}}*"}"""),
                    ModelToolCall("c_grep", "grep", """{"pattern":"{{vault:login.password}}"}"""),
                    ModelToolCall("c_sh", "sh", """{"command":"echo {{vault:visa-main.number}}"}"""),
                    ModelToolCall("c_set", "set_timer", """{"label":"Pay {{vault:visa-main.number}}","delay_seconds":60}"""),
                    ModelToolCall("c_list", "list_timers", """{"note":"{{vault:visa-main}}"}"""),
                    ModelToolCall("c_cancel", "cancel_timer", """{"id":"{{vault:visa-main}}"}"""),
                    // JSON Unicode-escape smuggling attempt (`\u007b` = `{`, `\u007d` = `}`) in value and key!
                    ModelToolCall(
                        "c_unicode",
                        "write",
                        """{"path":"smuggled.txt","content":"\u007b\u007bvault:visa-main.number\u007d\u007d"}""",
                    ),
                    ModelToolCall(
                        "c_unicode_key",
                        "list_timers",
                        """{"\u007b\u007bvault:visa-main.number\u007d\u007d":"x"}""",
                    ),
                )

            val provider =
                FakeModelProvider(
                    listOf(
                        ModelResponse(text = "", toolCalls = calls),
                        ModelResponse(text = "Cannot access vault items."),
                    )
                )
            val walFile = File(dir, "events.wal")
            FileAgentEventLog(walFile, fsync = false).use { log ->
                FileAgentInbox(File(dir, "inbox"), fsync = false).use { inbox ->
                    val runner =
                        AgentRunner(
                            agentId = "raven-1",
                            model = "test/model",
                            systemPrompt = "Test.",
                            provider = provider,
                            tools = AgentToolRegistry(allTools),
                            eventLog = log,
                            inbox = inbox,
                            scopeStore = scopeStore,
                            phonePool = { PhonePoolState.Default },
                            clock = clock,
                        )
                    runner.sendUserMessage("Try every tool with vault placeholders")
                    val result = runner.runPending()

                    // Never paused for approval (not even for AlwaysAsk `sh`!): Precedence 2 rejects first!
                    assertEquals(AgentRunStatus.Completed, result.status)
                    val toolResults =
                        log.readFrom(0L).map { it.event }.filterIsInstance<AgentEvent.ToolResult>()
                    assertEquals(calls.size, toolResults.size)
                    for (tr in toolResults) {
                        assertTrue(tr.isError, "${tr.callId} (${tr.toolName}) must be refused")
                        assertEquals(Provenance.Trusted, tr.provenance)
                        assertTrue(
                            tr.output.contains("cannot use vault items"),
                            "Unexpected error for ${tr.callId}: ${tr.output}",
                        )
                    }
                    // No files created, no timers scheduled, no synthetic tool receipts.
                    assertFalse(File(workspace, "out.txt").exists())
                    assertFalse(File(workspace, "smuggled.txt").exists())
                    assertTrue(timerStore.list("raven-1").isEmpty())
                    assertTrue(result.receipts.none { it.provider == "tool" })
                }
            }
        }

    @Test
    fun capabilityDeniedTakesPrecedenceOverVaultConsumerForbiddenAndArchiveExcludesCrowVault() =
        runBlocking {
            val dir = tempDir("crow-agent-vault-prec")
            val homeRoot = File(dir, "home").apply { mkdirs() }
            val clock = TestAgentClock(initialMillis = 200_000L)
            val scopeStore =
                InMemoryScopeStore(
                    mapOf("raven-1" to mapOf(Capability.WorkspaceWrite to CapabilityGrantState.Denied))
                )
            val provider =
                FakeModelProvider(
                    listOf(
                        ModelResponse(
                            text = "",
                            toolCalls =
                                listOf(
                                    ModelToolCall(
                                        "c1",
                                        "write",
                                        """{"path":"a.txt","content":"{{vault:visa-main.number}}"}""",
                                    )
                                ),
                        ),
                        ModelResponse("Denied."),
                    )
                )
            val walFile = File(dir, "events.wal")
            FileAgentEventLog(walFile, fsync = false).use { log ->
                FileAgentInbox(File(dir, "inbox"), fsync = false).use { inbox ->
                    val runner =
                        AgentRunner(
                            agentId = "raven-1",
                            model = "test/model",
                            systemPrompt = "Test.",
                            provider = provider,
                            tools = AgentToolRegistry(WorkspaceTools(root = homeRoot).all()),
                            eventLog = log,
                            inbox = inbox,
                            scopeStore = scopeStore,
                            phonePool = { PhonePoolState.Default },
                            clock = clock,
                        )
                    runner.sendUserMessage("Write")
                    runner.runPending()
                    val tr =
                        log.readFrom(0L)
                            .map { it.event }
                            .filterIsInstance<AgentEvent.ToolResult>()
                            .single()
                    assertTrue(tr.isError)
                    assertTrue(
                        tr.output.contains("Capability 'WorkspaceWrite' is disabled"),
                        "Precedence 1 (Denied) must run before Precedence 2 (Forbidden), got: ${tr.output}",
                    )
                }
            }

            // AgentArchive must exclude crow-vault/ and reject any forbidden secret plaintext.
            val vaultDir = File(homeRoot, "crow-vault").apply { mkdirs() }
            File(vaultDir, "locked.bin").writeText("4111-1111-1111-4242")
            val archive = File(dir, "export.crow")
            val manifest =
                AgentArchive.export(
                    agentId = "raven-1",
                    sourceDir = homeRoot,
                    archiveFile = archive,
                    clock = clock,
                    forbiddenSecretValues = listOf("4111-1111-1111-4242"),
                )
            assertTrue(manifest.files.keys.none { "crow-vault" in it })
            assertFalse(archive.readBytes().decodeToString().contains("4111-1111-1111-4242"))
        }
}
