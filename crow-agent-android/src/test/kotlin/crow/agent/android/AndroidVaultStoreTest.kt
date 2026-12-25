package crow.agent.android

import crow.agent.AgentClock
import crow.agent.AgentDirectory
import crow.agent.AgentIdentity
import crow.agent.AgentProfile
import crow.agent.AgentToolRegistry
import crow.agent.FakeModelProvider
import crow.agent.InboxEvent
import crow.agent.ModelResponse
import crow.agent.Provenance
import crow.agent.TestAgentClock
import crow.agent.VaultAuditOutcome
import crow.agent.VaultBinding
import crow.agent.VaultItemKind
import crow.agent.VaultItemPolicy
import crow.runtime.TestProcessHost
import crow.signals.flush
import crow.store.FileAppendOnlyLog
import crow.store.InMemoryBiometricSecretStore
import crow.store.SecretKeyTier
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Tests [AndroidVaultStore] and [AgentHost] vault revocation (`RAVEN-R7.md` §§1, 6, 8–9):
 * - Atomic `meta.json` persistence, high-value `Login`/`Card` policy locks on save AND disk reload.
 * - `updatePolicy` and `revokeAgentEverywhere` touch only `meta.json` & `audit.wal`, never locked
 *   secret blobs or Keystore.
 * - Biometric key invalidation marks `keyInvalidated = true` in `meta.json` without wiping
 *   `meta.json` or `standard.bin`, and recovers cleanly on re-save.
 * - CRC32-verified `audit.wal` records every operation with zero secret plaintext on disk.
 * - `AgentHost.forget` revokes deleted agent access across every vault item before `then()`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidVaultStoreTest {

    @Test
    fun theDefaultVaultStaysOutOfCrowUisSavedStateDirectory() {
        val context = RuntimeEnvironment.getApplication()
        // crow-ui spills saved state to noBackupFilesDir/crow-vault and, at every start, deletes any
        // file there it didn't write: sharing that directory wiped the whole vault on relaunch.
        AndroidVaultStore(context).use { store ->
            assertEquals(File(context.noBackupFilesDir, "crow-secret-vault"), store.dir)
        }
    }

    private fun tempDir(prefix: String): File =
        Files.createTempDirectory(prefix).toFile().apply { deleteOnExit() }

    @Test
    fun roundTripPersistenceKeyInvalidationRecoveryAuditWalZeroPlaintextAndPolicyIsolation() {
        val vaultDir = tempDir("android-vault-store")
        val secrets = InMemoryBiometricSecretStore()
        val clock = TestAgentClock(initialMillis = 50_000L)

        val secretCardNumber = "4111222233334242"
        val secretCvv = "987"
        val secretAddress = "742 Evergreen Terrace"

        AndroidVaultStore(vaultDir, secrets, clock, fsync = false).use { store ->
            // High-value Card refuses Standard tier.
            assertFailsWith<IllegalArgumentException> {
                store.saveItem(
                    id = "visa-main",
                    kind = VaultItemKind.Card,
                    label = "Visa Main",
                    fields = mapOf("number" to secretCardNumber, "cvv" to secretCvv),
                    maskedHint = "•••• 4242",
                    bindings = VaultBinding(allowedDomains = setOf("Amazon.COM"), allowUnbound = true),
                    policy = VaultItemPolicy(allowedAgents = setOf("shop"), requireApproval = false, requireBiometrics = false),
                    tier = SecretKeyTier.Standard,
                )
            }

            // Save biometric-protected Card and standard-tier Address.
            val encCipher = checkNotNull(store.prepareEncryptCipher(SecretKeyTier.Biometric))
            val cardDesc =
                store.saveItem(
                    id = "visa-main",
                    kind = VaultItemKind.Card,
                    label = "Visa Main",
                    fields = mapOf("number" to secretCardNumber, "cvv" to secretCvv),
                    maskedHint = "•••• 4242",
                    bindings = VaultBinding(allowedDomains = setOf("Amazon.COM"), allowUnbound = true),
                    policy = VaultItemPolicy(allowedAgents = setOf("shop"), requireApproval = false, requireBiometrics = false),
                    tier = SecretKeyTier.Biometric,
                    authenticatedCipher = encCipher,
                )
            assertTrue(cardDesc.policy.requireApproval)
            assertTrue(cardDesc.policy.requireBiometrics)
            assertFalse(cardDesc.bindings.allowUnbound)
            assertEquals(setOf("amazon.com"), cardDesc.bindings.allowedDomains)
            assertEquals(SecretKeyTier.Biometric, store.keyTierOf("visa-main"))

            store.saveItem(
                id = "home-addr",
                kind = VaultItemKind.Address,
                label = "Home",
                fields = mapOf("line1" to secretAddress, "city" to "Springfield"),
                maskedHint = "Springfield",
                bindings = VaultBinding(allowUnbound = true),
                policy = VaultItemPolicy(allowedAgents = setOf("shop", "delivery"), requireApproval = true, requireBiometrics = false),
                tier = SecretKeyTier.Standard,
            )
            assertEquals(SecretKeyTier.Standard, store.keyTierOf("home-addr"))

            // Reveal without cipher -> AuthRequired + BiometricFailed audit entry.
            assertEquals(VaultFieldReadResult.AuthRequired, store.revealFields("visa-main"))

            // Reveal with prepared biometric cipher -> succeeds + redacted toString + RevealedInUi audit.
            val decCipher = checkNotNull(store.prepareDecryptCipher("visa-main"))
            val revealed = store.revealFields("visa-main", decCipher)
            assertTrue(revealed is VaultFieldReadResult.Value)
            assertEquals(secretCardNumber, revealed.fields["number"])
            assertEquals(secretCvv, revealed.fields["cvv"])
            assertFalse(revealed.toString().contains(secretCardNumber))
            assertFalse(revealed.toString().contains(secretCvv))

            // Updating policy does NOT touch locked blob or require biometrics, and preserves locks.
            store.updatePolicy(
                id = "visa-main",
                policy = VaultItemPolicy(allowedAgents = setOf("shop", "travel"), requireApproval = false, requireBiometrics = false),
                bindings = VaultBinding(allowedDomains = setOf("SHOP.MÜNCHEN.DE"), allowUnbound = true),
            )
            val updated = checkNotNull(store.descriptor("visa-main"))
            assertTrue(updated.policy.requireApproval)
            assertTrue(updated.policy.requireBiometrics)
            assertFalse(updated.bindings.allowUnbound)
            assertEquals(setOf("shop.xn--mnchen-3ya.de"), updated.bindings.allowedDomains)
        }

        // Verify meta.json and audit.wal on disk NEVER contain any secret plaintext and audit.wal passes CRC32 verification!
        val metaFile = File(vaultDir, "meta.json")
        val auditFile = File(vaultDir, "audit.wal")
        assertTrue(metaFile.isFile)
        assertTrue(auditFile.isFile)
        val metaText = metaFile.readText(Charsets.UTF_8)
        val auditRaw = auditFile.readBytes().decodeToString()
        for (secret in listOf(secretCardNumber, secretCvv, secretAddress)) {
            assertFalse(secret in metaText, "Secret leaked into meta.json")
            assertFalse(secret in auditRaw, "Secret leaked into audit.wal")
        }
        val walCheck = FileAppendOnlyLog.verify(auditFile)
        assertTrue(walCheck.isValid, "audit.wal CRC32 check failed: ${walCheck.errorMessage}")
        assertTrue(walCheck.validEntryCount >= 5)

        // Tamper with meta.json to try relaxing Card locks -> reload MUST re-enforce them!
        metaFile.writeText(
            metaText
                .replace("\"requireApproval\":true", "\"requireApproval\":false")
                .replace("\"requireBiometrics\":true", "\"requireBiometrics\":false")
                .replace("\"allowUnbound\":false", "\"allowUnbound\":true")
        )

        // Simulate biometric key permanent invalidation (e.g. new fingerprint enrolled).
        secrets.invalidateTier(SecretKeyTier.Biometric)

        AndroidVaultStore(vaultDir, secrets, clock, fsync = false).use { reopened ->
            val reloadedCard = checkNotNull(reopened.descriptor("visa-main"))
            assertTrue(reloadedCard.policy.requireApproval, "Tampered meta.json cannot unlock Card approval")
            assertTrue(reloadedCard.policy.requireBiometrics, "Tampered meta.json cannot unlock Card biometrics")
            assertFalse(reloadedCard.bindings.allowUnbound, "Tampered meta.json cannot allow unbound Card")

            // Least-privilege descriptor listing: other agents see zero items.
            assertEquals(listOf("visa-main"), reopened.listDescriptors("travel").map { it.id })
            assertTrue(reopened.listDescriptors("stranger").isEmpty())

            // Biometric item returns KeyInvalidated and persists keyInvalidated = true in meta.json,
            // while Standard item remains completely readable!
            assertNull(reopened.prepareDecryptCipher("visa-main"))
            assertEquals(VaultFieldReadResult.KeyInvalidated, reopened.revealFields("visa-main"))
            assertTrue(checkNotNull(reopened.descriptor("visa-main")).keyInvalidated)

            val addrResult = reopened.revealFields("home-addr")
            assertTrue(addrResult is VaultFieldReadResult.Value)
            assertEquals(secretAddress, addrResult.fields["line1"])

            // Re-saving the card with a fresh biometric cipher clears keyInvalidated.
            val freshEnc = checkNotNull(reopened.prepareEncryptCipher(SecretKeyTier.Biometric))
            val recovered =
                reopened.saveItem(
                    id = "visa-main",
                    kind = VaultItemKind.Card,
                    label = "Visa Main",
                    fields = mapOf("number" to "4111000000009999", "cvv" to "321"),
                    maskedHint = "•••• 9999",
                    bindings = VaultBinding(allowedDomains = setOf("amazon.com")),
                    policy = VaultItemPolicy(allowedAgents = setOf("shop")),
                    tier = SecretKeyTier.Biometric,
                    authenticatedCipher = freshEnc,
                )
            assertFalse(recovered.keyInvalidated)

            val audit = reopened.auditEntries(limit = 50)
            assertTrue(audit.any { it.outcome == VaultAuditOutcome.Created && it.itemId == "visa-main" })
            assertTrue(audit.any { it.outcome == VaultAuditOutcome.BiometricFailed && it.itemId == "visa-main" })
            assertTrue(audit.any { it.outcome == VaultAuditOutcome.RevealedInUi && it.itemId == "visa-main" })
            assertTrue(audit.any { it.outcome == VaultAuditOutcome.RevealedInUi && it.itemId == "home-addr" })
        }

        // Key-invalidated flag recovery persisted cleanly across another restart.
        AndroidVaultStore(vaultDir, secrets, clock, fsync = false).use { third ->
            assertFalse(checkNotNull(third.descriptor("visa-main")).keyInvalidated)

            // Upgrading a Standard item to requireBiometrics via updatePolicy MUST fail closed.
            assertFailsWith<IllegalArgumentException> {
                third.updatePolicy(
                    id = "home-addr",
                    policy = VaultItemPolicy(allowedAgents = setOf("shop"), requireApproval = true, requireBiometrics = true),
                )
            }
            // Blank delete is a clean no-op.
            third.delete("")
            third.delete("home-addr")
            assertNull(third.descriptor("home-addr"))
            assertEquals(VaultFieldReadResult.Missing, third.revealFields("home-addr"))
            assertEquals(VaultAuditOutcome.Deleted, third.auditEntries(limit = 1).single().outcome)
        }

        // Defense-in-depth: tampering meta.json to mark a Standard item requireBiometrics = true
        // causes revealFields to refuse with AuthRequired instead of leaking plaintext without auth.
        val tamperDir = tempDir("android-vault-tamper-std")
        val tamperSecrets = InMemoryBiometricSecretStore()
        AndroidVaultStore(tamperDir, tamperSecrets, clock, fsync = false).use { s ->
            s.saveItem(
                id = "addr-std",
                kind = VaultItemKind.Address,
                label = "Office",
                fields = mapOf("city" to "Tehran"),
                policy = VaultItemPolicy(requireApproval = true, requireBiometrics = false),
                tier = SecretKeyTier.Standard,
            )
        }
        val tamperMeta = File(tamperDir, "meta.json")
        tamperMeta.writeText(
            tamperMeta.readText(Charsets.UTF_8)
                .replace("\"requireBiometrics\":false", "\"requireBiometrics\":true")
        )
        AndroidVaultStore(tamperDir, tamperSecrets, clock, fsync = false).use { s ->
            assertEquals(VaultFieldReadResult.AuthRequired, s.revealFields("addr-std"))
        }
    }

    @Test
    fun agentHostForgetRevokesDeletedAgentFromEveryVaultItemBeforeThenCallback() {
        val root = tempDir("agent-host-vault-forget")
        val dir = AgentDirectory(File(root, "agents"))
        val shopId =
            dir.create(
                    AgentProfile(
                        id = "",
                        identity = AgentIdentity(name = "Shopping", avatar = "🛒", color = 0),
                    )
                )
                .id
        val notesId =
            dir.create(
                    AgentProfile(
                        id = "",
                        identity = AgentIdentity(name = "Notes", avatar = "📝", color = 1),
                    )
                )
                .id

        val secrets = InMemoryBiometricSecretStore()
        val vaultStore =
            AndroidVaultStore(File(root, "crow-vault"), secrets, TestAgentClock(1_000L), fsync = false)
        val enc = checkNotNull(vaultStore.prepareEncryptCipher(SecretKeyTier.Biometric))
        vaultStore.saveItem(
            id = "visa-main",
            kind = VaultItemKind.Card,
            label = "Visa",
            fields = mapOf("number" to "4111111111114242"),
            bindings = VaultBinding(allowedDomains = setOf("amazon.com")),
            policy = VaultItemPolicy(allowedAgents = setOf(shopId, notesId)),
            tier = SecretKeyTier.Biometric,
            authenticatedCipher = enc,
        )
        vaultStore.saveItem(
            id = "home-addr",
            kind = VaultItemKind.Address,
            label = "Home",
            fields = mapOf("city" to "Tehran"),
            policy = VaultItemPolicy(allowedAgents = setOf(shopId), requireApproval = true, requireBiometrics = false),
            tier = SecretKeyTier.Standard,
        )

        val process = TestProcessHost()
        val host =
            AgentHost(
                process = process,
                directory = dir,
                factory =
                    AgentRuntimeFactory {
                        AgentRuntimeConfig(
                            model = "test/model",
                            provider = FakeModelProvider(listOf(ModelResponse("ok"))),
                            tools = AgentToolRegistry(),
                        )
                    },
                scope = process.owner.coroutineScope,
                io = Dispatchers.IO,
                vaultStore = vaultStore,
            )

        try {
            // 1. Cold (slot == null) forget path revokes vault access before then().
            assertEquals(2, vaultStore.listDescriptors(shopId).size)
            val done = CountDownLatch(1)
            var shopDescriptorsInsideThen = -1
            host.forget(shopId) {
                shopDescriptorsInsideThen = vaultStore.listDescriptors(shopId).size
                done.countDown()
            }
            assertTrue(done.await(10, TimeUnit.SECONDS), "forget() did not complete")
            flush()

            // Revocation completed BEFORE `then()` ran!
            assertEquals(0, shopDescriptorsInsideThen)
            assertTrue(vaultStore.listDescriptors(shopId).isEmpty())
            // Other agents' vault access stays intact.
            assertEquals(listOf("visa-main"), vaultStore.listDescriptors(notesId).map { it.id })
            assertNotNull(vaultStore.descriptor("home-addr"))

            // 2. Active/draining (slot != null) forget path also revokes vault access before then().
            host.enqueue(notesId, InboxEvent.UserMessage("u1", "Hello", Provenance.Trusted, 1_500L))
            val activeDone = CountDownLatch(1)
            var notesDescriptorsInsideThen = -1
            host.forget(notesId) {
                notesDescriptorsInsideThen = vaultStore.listDescriptors(notesId).size
                activeDone.countDown()
            }
            assertTrue(activeDone.await(10, TimeUnit.SECONDS), "active-slot forget() did not complete")
            flush()
            assertEquals(0, notesDescriptorsInsideThen)
            assertTrue(vaultStore.listDescriptors(notesId).isEmpty())
        } finally {
            host.close()
            vaultStore.close()
            process.close()
        }
    }

    @Test
    fun closingHostAndVaultDuringForgetStillRevokesGrantsAndCallsThen() {
        // An agent the host never opened, and one whose queue drains first, take different paths.
        for (slotOpen in listOf(false, true)) {
            val root = tempDir("vault-close-during-forget")
            val dir = AgentDirectory(File(root, "agents"))
            val agentId =
                dir.create(
                        AgentProfile(
                            id = "",
                            identity = AgentIdentity(name = "Shopping", avatar = "🛒", color = 0),
                        )
                    )
                    .id
            val vaultDir = File(root, "crow-vault")
            val secrets = InMemoryBiometricSecretStore()
            val vaultStore = AndroidVaultStore(vaultDir, secrets, TestAgentClock(1_000L), fsync = false)
            vaultStore.saveAddress("home-addr", allowedAgents = setOf(agentId))

            val io = HeldDispatcher()
            val process = TestProcessHost()
            val host =
                AgentHost(
                    process = process,
                    directory = dir,
                    factory =
                        AgentRuntimeFactory {
                            AgentRuntimeConfig(
                                model = "test/model",
                                provider = FakeModelProvider(listOf(ModelResponse("ok"))),
                                tools = AgentToolRegistry(),
                            )
                        },
                    scope = process.owner.coroutineScope,
                    io = io,
                    vaultStore = vaultStore,
                )
            if (slotOpen) {
                host.enqueue(
                    agentId,
                    InboxEvent.UserMessage("u1", "Hello", Provenance.Trusted, 1_500L),
                    wake = false,
                )
            }

            val done = CountDownLatch(1)
            host.forget(agentId) {
                dir.delete(agentId)
                done.countDown()
            }
            // The order Raven's graph closes them in, before any of forget's work has started.
            host.close()
            vaultStore.close()
            process.close()
            io.open()

            assertTrue(done.await(10, TimeUnit.SECONDS), "then() never ran (slotOpen=$slotOpen)")
            assertFalse(dir.home(agentId).exists(), "agent folder survived (slotOpen=$slotOpen)")
            AndroidVaultStore(vaultDir, secrets, TestAgentClock(2_000L), fsync = false).use {
                assertTrue(it.listDescriptors(agentId).isEmpty(), "grant survived (slotOpen=$slotOpen)")
                assertNotNull(it.descriptor("home-addr"))
            }
        }
    }

    @Test
    fun closeReturnsWhileAKeptOpenStoreIsStillWritingAndTheLastHandleClosesIt() {
        val vaultDir = tempDir("vault-keep-open")
        val secrets = InMemoryBiometricSecretStore()
        AndroidVaultStore(vaultDir, secrets, TestAgentClock(1_000L), fsync = false).use {
            it.saveAddress("home-addr", allowedAgents = setOf("shop"))
        }
        // The store reads the clock in the middle of a revocation, so this clock stops it there.
        val writing = CountDownLatch(1)
        val finishWrite = CountDownLatch(1)
        val stalledClock =
            object : AgentClock {
                override fun nowMillis(): Long {
                    writing.countDown()
                    finishWrite.await(10, TimeUnit.SECONDS)
                    return 2_000L
                }
            }
        val store = AndroidVaultStore(vaultDir, secrets, stalledClock, fsync = false)
        val first = store.keepOpen()
        val second = store.keepOpen()
        val threads = Executors.newFixedThreadPool(2)
        try {
            val revoking = threads.submit { store.revokeAgentEverywhere("shop") }
            assertTrue(writing.await(10, TimeUnit.SECONDS), "revocation never started")
            // Would time out if close() waited for the write.
            threads.submit { store.close() }.get(5, TimeUnit.SECONDS)
            finishWrite.countDown()
            revoking.get(10, TimeUnit.SECONDS)
        } finally {
            finishWrite.countDown()
            threads.shutdown()
        }

        assertFailsWith<IllegalStateException> { store.keepOpen() }
        first.close()
        first.close() // Counts once, so the second handle still keeps the store open.
        assertTrue(store.listDescriptors("shop").isEmpty())
        second.close()
        assertFailsWith<IllegalStateException> { store.listDescriptors(null) }
    }

    private fun AndroidVaultStore.saveAddress(id: String, allowedAgents: Set<String>) {
        saveItem(
            id = id,
            kind = VaultItemKind.Address,
            label = "Home",
            fields = mapOf("city" to "Tehran"),
            policy =
                VaultItemPolicy(
                    allowedAgents = allowedAgents,
                    requireApproval = true,
                    requireBiometrics = false,
                ),
            tier = SecretKeyTier.Standard,
        )
    }

    /** Holds every task dispatched before [open], then runs them and later ones on IO. */
    private class HeldDispatcher : CoroutineDispatcher() {
        private val lock = Any()
        private var held: ArrayList<Runnable>? = ArrayList()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            synchronized(lock) { held?.let { it += block; return } }
            Dispatchers.IO.dispatch(context, block)
        }

        fun open() {
            val tasks = synchronized(lock) { held.orEmpty().also { held = null } }
            for (task in tasks) Dispatchers.IO.dispatch(EmptyCoroutineContext, task)
        }
    }

    @Test
    fun concurrentRevokeAgentFromItemHasZeroLostUpdates() {
        val vaultDir = tempDir("android-vault-concurrent-revoke")
        val secrets = InMemoryBiometricSecretStore()
        val clock = TestAgentClock(initialMillis = 70_000L)
        val agentIds = (1..16).map { "raven-$it" }
        val pool = Executors.newFixedThreadPool(agentIds.size)
        try {
            AndroidVaultStore(vaultDir, secrets, clock, fsync = false).use { store ->
                val enc = checkNotNull(store.prepareEncryptCipher(SecretKeyTier.Biometric))
                store.saveItem(
                    id = "shared-card",
                    kind = VaultItemKind.Card,
                    label = "Shared Card",
                    fields = mapOf("number" to "4111222233334242"),
                    bindings = VaultBinding(allowedDomains = setOf("amazon.com")),
                    policy = VaultItemPolicy(allowedAgents = agentIds.toSet()),
                    tier = SecretKeyTier.Biometric,
                    authenticatedCipher = enc,
                )
                val barrier = CyclicBarrier(agentIds.size)
                val futures =
                    agentIds.map { agentId ->
                        pool.submit<Boolean> {
                            barrier.await(10, TimeUnit.SECONDS)
                            store.revokeAgentFromItem("shared-card", agentId)
                        }
                    }
                for (f in futures) {
                    assertTrue(f.get(15, TimeUnit.SECONDS), "Every concurrent revocation must return true")
                }
                assertTrue(
                    checkNotNull(store.descriptor("shared-card")).policy.allowedAgents.isEmpty(),
                    "Concurrent revocations must never suffer a lost-update race",
                )
            }
            // Re-open from disk to confirm persisted meta.json has zero lingering agents.
            AndroidVaultStore(vaultDir, secrets, clock, fsync = false).use { reopened ->
                assertTrue(checkNotNull(reopened.descriptor("shared-card")).policy.allowedAgents.isEmpty())
            }
        } finally {
            pool.shutdownNow()
        }
    }
}
