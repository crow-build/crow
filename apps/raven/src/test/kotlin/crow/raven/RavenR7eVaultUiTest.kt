@file:OptIn(crow.signals.SignalInspection::class)

package crow.raven

import crow.raven.safety.NotificationAppInfo
import crow.raven.safety.InstalledApps
import android.view.KeyEvent
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Rect
import android.os.Looper
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import androidx.test.core.app.ApplicationProvider
import java.time.Duration
import org.robolectric.Shadows
import crow.agent.AgentDirectory
import crow.agent.AgentIdentity
import crow.agent.AgentProfile
import crow.agent.Capability
import crow.agent.CapabilityGrantState
import crow.agent.InMemoryScopeStore
import crow.agent.TestAgentClock
import crow.agent.VaultBinding
import crow.agent.VaultItemKind
import crow.agent.VaultItemPolicy
import crow.agent.android.AndroidVaultStore
import crow.lens.LensTheme
import crow.raven.ravens.Ravens
import crow.raven.safety.ActivityLogScreen
import crow.raven.safety.PermissionsMatrixScreen
import crow.raven.safety.ReactiveScopeStore
import crow.raven.safety.ReactiveVaultStore
import crow.raven.safety.SensitiveClipboard
import crow.raven.safety.VaultItemEditorScreen
import crow.raven.safety.VaultMeta
import crow.raven.safety.VaultScreen
import crow.runtime.TestProcessHost
import crow.signals.flush
import crow.signals.signal
import crow.signals.subscriberCount
import crow.store.InMemoryBiometricSecretStore
import crow.store.SecretKeyTier
import crow.system.BiometricAvailability
import crow.system.BiometricResult
import crow.system.FakeBiometrics
import crow.system.biometrics
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Headless UI and unit tests for Raven slice R7e (Vault UI & backup exclusions; `RAVEN-R7.md`
 * §§3, 6, 8):
 * - `SecureWindow()` (`FLAG_SECURE`) active on `VaultScreen` and `VaultItemEditorScreen`, cleared
 *   on unmount, with zero signal subscriber leaks.
 * - Masked hint only when locked; biometric reveal; 30 s timer auto-hide and immediate background
 *   auto-hide (`ProcessHost.isForeground == false`).
 * - `SensitiveClipboard` sets API 33+ `EXTRA_IS_SENSITIVE` and auto-clears after timeout without
 *   clobbering unrelated later copies.
 * - Lockless device refusal (`NoDeviceLock`) with Security Settings CTA, never downgrading to
 *   `Standard` tier.
 * - Per-item raven policy revocation reflected live in `PermissionsMatrixScreen` and `Vault`
 *   audit entries shown in `VaultScreen` Audit tab & `ActivityLogScreen`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RavenR7eVaultUiTest {

    private fun tempDir(prefix: String): File =
        Files.createTempDirectory(prefix).toFile().apply { deleteOnExit() }

    private fun awaitUiCondition(
        app: HeadlessApp,
        timeoutMs: Long = 10_000L,
        message: () -> String = { "UI condition not met within ${timeoutMs}ms" },
        predicate: () -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            app.frames(2)
            flush()
            if (predicate()) return
            check(System.currentTimeMillis() < deadline, message)
            Thread.sleep(5L)
        }
    }

    @Test
    fun vaultScreenEnforcesSecureWindowMaskedHintsBiometricRevealAutoHideAuditAndZeroLeaks() {
        val dir = tempDir("raven-r7e-vault-screen")
        val process = TestProcessHost(initialForeground = true, dataDir = dir.absolutePath)
        val fakeBio = process.biometrics as FakeBiometrics
        fakeBio.setAvailability(BiometricAvailability.StrongBiometric)
        fakeBio.nextResults(BiometricResult.Authenticated)

        val ravens =
            Ravens(AgentDirectory(File(dir, "ravens"))).apply {
                createPrimary(AgentIdentity("Huginn", "🐦‍⬛", Ravens.COLORS.first()), "Ada")
                create(
                    AgentProfile(
                        id = "",
                        identity = AgentIdentity("Shopping", "🛒", Ravens.COLORS[1]),
                    )
                )
            }
        val shopping = ravens.list.peek().first { !it.primary }
        val secrets = InMemoryBiometricSecretStore()
        val clock = TestAgentClock(initialMillis = 500_000L)
        val vault = AndroidVaultStore(File(dir, "crow-vault"), secrets, clock, fsync = false)
        val reactiveVault = ReactiveVaultStore(vault, process.owner.coroutineScope, io = Dispatchers.IO)
        val clipboard = SensitiveClipboard(process.owner.coroutineScope, clearDelayMs = 80L)

        // Seed one biometric-locked card shared with Shopping.
        val secretNumber = "4111222233334242"
        val shownNumber = "4111 2222 3333 4242"
        val secretCvv = "987"
        val enc = checkNotNull(vault.prepareEncryptCipher(SecretKeyTier.Biometric))
        vault.saveItem(
            id = "visa-main",
            kind = VaultItemKind.Card,
            label = "Visa Main",
            fields = mapOf("number" to secretNumber, "cvv" to secretCvv),
            maskedHint = VaultMeta.maskedHint(VaultItemKind.Card, mapOf("number" to secretNumber)),
            bindings = VaultBinding(allowedDomains = setOf("amazon.com")),
            policy = VaultItemPolicy(allowedAgents = setOf(shopping.id)),
            tier = SecretKeyTier.Biometric,
            authenticatedCipher = enc,
        )

        val mounted = signal(true)
        val dark = signal(true)

        try {
            headless(widthDp = 411, heightDp = 891, density = 1f, processHost = process) {
                if (mounted.value) {
                    LensTheme(dark = dark.value) {
                        VaultScreen(
                            ravens = ravens,
                            reactiveVault = reactiveVault,
                            clipboard = clipboard,
                            onAddItem = {},
                            onEditItem = {},
                            onBack = {},
                            revealTimeoutMs = 30_000L,
                            clock = { clock.nowMillis() },
                        )
                    }
                }
            }
                .use { app ->
                    app.setReducedMotion(true)
                    awaitUiCondition(app) { onScreen(app, "Visa Main") != null }
                    app.settle()

                    // 1. SecureWindow (FLAG_SECURE) MUST be active while VaultScreen is mounted!
                    assertTrue(app.windowState.secure, "VaultScreen must enable FLAG_SECURE via SecureWindow()")

                    // 2. Masked hint only when locked — zero plaintext card number or CVV on screen!
                    assertNotNull(onScreen(app, "•••• 4242"))
                    //SHOT list
                    tapVisible(app, "Visa Main")
                    app.settle()
                    assertNotNull(onScreen(app, "amazon.com"))
                    assertNotNull(onScreen(app, "Shopping"))
                    assertNull(onScreen(app, shownNumber), "Plaintext card number must not appear while locked")
                    assertNull(onScreen(app, secretNumber), "Plaintext card number must not appear while locked")
                    assertNull(onScreen(app, secretCvv), "Plaintext CVV must not appear while locked")

                    // 3. Tap Reveal -> FakeBiometrics authenticates -> plaintext becomes visible!
                    tapVisible(app, "Reveal")
                    awaitUiCondition(app) { onScreen(app, shownNumber) != null }
                    assertNotNull(onScreen(app, secretCvv))
                    assertEquals(1, fakeBio.requests.size)
                    //SHOT sheet

                    // 4. Tap Copy -> clipboard receives value with EXTRA_IS_SENSITIVE and auto-clears!
                    tapVisible(app, "Copy Card number")
                    app.frames(2)
                    val cm =
                        ApplicationProvider.getApplicationContext<Context>()
                            .getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    val clip = checkNotNull(cm.primaryClip)
                    assertEquals(secretNumber, clip.getItemAt(0).text.toString())
                    assertTrue(
                        clip.description.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false) == true,
                        "API 33+ clipboard copy of vault field must set EXTRA_IS_SENSITIVE",
                    )

                    // 5. Backgrounding IMMEDIATELY hides revealed fields (well before 30s revealTimeoutMs)!
                    process.setForeground(false)
                    flush()
                    app.frames(2)
                    assertNull(
                        onScreen(app, shownNumber),
                        "Backgrounding app must immediately hide revealed vault fields",
                    )
                    assertNull(onScreen(app, secretCvv))
                    process.setForeground(true)
                    app.frames(2)

                    // 6. History lists operations with ZERO secret plaintext!
                    app.back()
                    app.settle()
                    tapVisible(app, "History")
                    awaitUiCondition(app) { onScreen(app, "Revealed Visa Main (CVV, Card number)") != null }
                    //SHOT history
                    assertNotNull(onScreen(app, "Added Visa Main to vault"))
                    assertNull(onScreen(app, shownNumber))
                    assertNull(onScreen(app, secretCvv))

                    // 7. Unmounting clears FLAG_SECURE and leaves zero signal leaks!
                    mounted.value = false
                    app.settle()
                    assertFalse(app.windowState.secure, "FLAG_SECURE must release when VaultScreen unmounts")
                    assertEquals(0, subscriberCount(dark))
                    assertEquals(0, subscriberCount(reactiveVault.version))
                }

            // 8. Dedicated short-timer check proving auto-hide timer hides revealed fields while foregrounded.
            headless(widthDp = 411, heightDp = 891, density = 1f, processHost = process) {
                LensTheme(dark = true) {
                    VaultScreen(
                        ravens = ravens,
                        reactiveVault = reactiveVault,
                        clipboard = clipboard,
                        onAddItem = {},
                        onEditItem = {},
                        onBack = {},
                        revealTimeoutMs = 150L,
                        clock = { clock.nowMillis() },
                    )
                }
            }
                .use { app ->
                    app.setReducedMotion(true)
                    awaitUiCondition(app) { onScreen(app, "Visa Main") != null }
                    fakeBio.nextResults(BiometricResult.Authenticated)
                    tapVisible(app, "Visa Main")
                    app.settle()
                    tapVisible(app, "Reveal")
                    awaitUiCondition(app) { onScreen(app, shownNumber) != null }
                    awaitUiCondition(app, timeoutMs = 2_000L) { onScreen(app, shownNumber) == null }

                    // 9. Deleting asks first, then the item is gone from the list and the vault.
                    tapVisible(app, "Delete Visa Main")
                    app.settle()
                    //SHOT delete
                    tapVisible(app, "Cancel")
                    app.settle()
                    assertEquals(1, vault.listDescriptors().size)
                    tapVisible(app, "Delete Visa Main")
                    app.settle()
                    app.tap("Delete")
                    awaitUiCondition(app) { onScreen(app, "Nothing here yet") != null }
                    assertTrue(vault.listDescriptors().isEmpty())
                    //SHOT empty
                }
        } finally {
            clipboard.cancelPendingClear()
            reactiveVault.close()
            process.close()
        }
    }

    @Test
    fun sensitiveClipboardAutoClearsMatchingSecretAndPreservesUnrelatedUserCopies() {
        val process = TestProcessHost(initialForeground = true)
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clipboard =
            SensitiveClipboard(
                scope = process.owner.coroutineScope,
                isForeground = process.isForeground,
                owner = process.owner,
                clearDelayMs = 60L,
            )
        try {
            // 1. Secret copied -> auto-cleared after delay while foregrounded.
            clipboard.copy(ctx, "secret-pass-123", label = "Password")
            assertEquals("secret-pass-123", cm.primaryClip?.getItemAt(0)?.text?.toString())
            val deadline = System.currentTimeMillis() + 3_000L
            while (cm.primaryClip?.getItemAt(0)?.text?.toString() == "secret-pass-123") {
                check(System.currentTimeMillis() < deadline) { "Clipboard was not cleared" }
                Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20L))
                flush()
                Thread.sleep(10L)
            }

            // 2. If timer expires while backgrounded (Android 10+ hides clipboard reads), clear
            //    stays armed and executes immediately when returning to foreground!
            clipboard.copy(ctx, "secret-bg-456", label = "PIN")
            process.setForeground(false)
            flush()
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(120L))
            flush()
            Thread.sleep(100L)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            // Still armed because we were backgrounded when the timer fired.
            assertEquals("secret-bg-456", cm.primaryClip?.getItemAt(0)?.text?.toString())
            // Returning to foreground immediately clears the matching secret!
            process.setForeground(true)
            flush()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertFalse(
                cm.primaryClip?.getItemAt(0)?.text?.toString() == "secret-bg-456",
                "Deferred clipboard clear must run immediately upon foreground return",
            )

            // 3. If user copies something else before delay expires, auto-clear must NOT wipe it.
            clipboard.copy(ctx, "secret-cvv-999", label = "CVV")
            cm.setPrimaryClip(android.content.ClipData.newPlainText("Note", "hello user"))
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(120L))
            flush()
            Thread.sleep(100L)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals("hello user", cm.primaryClip?.getItemAt(0)?.text?.toString())
        } finally {
            clipboard.close()
            process.close()
        }
    }

    @Test
    fun editorEnforcesSecureWindowCreatesStandardAndBiometricItemsAndRefusesNoDeviceLock() {
        val dir = tempDir("raven-r7e-editor")
        val process = TestProcessHost(initialForeground = true, dataDir = dir.absolutePath)
        val fakeBio = process.biometrics as FakeBiometrics
        val ravens =
            Ravens(AgentDirectory(File(dir, "ravens"))).apply {
                createPrimary(AgentIdentity("Huginn", "🐦‍⬛", Ravens.COLORS.first()), "Ada")
            }
        val secrets = InMemoryBiometricSecretStore()
        val vault = AndroidVaultStore(File(dir, "crow-vault"), secrets, TestAgentClock(1_000L), fsync = false)
        val reactiveVault = ReactiveVaultStore(vault, process.owner.coroutineScope, io = Dispatchers.IO)

        try {
            // Lockless device: attempting to save a Login MUST refuse and offer Security Settings!
            fakeBio.setAvailability(BiometricAvailability.NoDeviceLock)
            var savedCount = 0
            headless(widthDp = 411, heightDp = 1600, density = 1f, processHost = process) {
                LensTheme(dark = true) {
                    VaultItemEditorScreen(
                        ravens = ravens,
                        reactiveVault = reactiveVault,
                        existingId = null,
                        onSaved = { savedCount++ },
                        onBack = {},
                    )
                }
            }
                .use { app ->
                    app.setReducedMotion(true)
                    app.settle()
                    assertTrue(app.windowState.secure, "VaultItemEditorScreen must enable FLAG_SECURE")

                    // Type label + username into the Login form.
                    tapVisible(app, "Name")
                    app.type("Amazon Login")
                    tapVisible(app, "Username")
                    app.type("ada@example.com")
                    app.settle()

                    tapVisible(app, "Save")
                    awaitUiCondition(app) { onScreen(app, "Set a screen lock first") != null }
                    //SHOT editor
                    assertEquals(0, savedCount)
                    assertTrue(vault.listDescriptors().isEmpty(), "NoDeviceLock must never save a Login in Standard tier")

                    // Once StrongBiometric is available, saving succeeds behind FakeBiometrics!
                    fakeBio.setAvailability(BiometricAvailability.StrongBiometric)
                    fakeBio.nextResults(BiometricResult.Authenticated)
                    tapVisible(app, "Save")
                    awaitUiCondition(app) { savedCount == 1 }
                    val stored = vault.listDescriptors().single()
                    assertEquals("Amazon Login", stored.label)
                    assertEquals(VaultItemKind.Login, stored.kind)
                    assertTrue(stored.policy.requireBiometrics)
                    assertEquals(SecretKeyTier.Biometric, vault.keyTierOf(stored.id))
                }

            // Editing a biometric-locked SecureNote without unlocking MUST refuse downgrading
            // requireBiometrics -> false (both in UI and in AndroidVaultStore.updatePolicy).
            val noteEnc = checkNotNull(vault.prepareEncryptCipher(SecretKeyTier.Biometric))
            vault.saveItem(
                id = "recovery-codes",
                kind = VaultItemKind.SecureNote,
                label = "Recovery Codes",
                fields = mapOf("body" to "ABCD-1234"),
                policy = VaultItemPolicy(requireApproval = true, requireBiometrics = true),
                tier = SecretKeyTier.Biometric,
                authenticatedCipher = noteEnc,
            )
            kotlin.test.assertFailsWith<IllegalArgumentException> {
                vault.updatePolicy(
                    id = "recovery-codes",
                    policy = VaultItemPolicy(requireApproval = true, requireBiometrics = false),
                )
            }
            var noteSaved = 0
            headless(widthDp = 411, heightDp = 1600, density = 1f, processHost = process) {
                LensTheme(dark = true) {
                    VaultItemEditorScreen(
                        ravens = ravens,
                        reactiveVault = reactiveVault,
                        existingId = "recovery-codes",
                        onSaved = { noteSaved++ },
                        onBack = {},
                    )
                }
            }
                .use { app ->
                    app.setReducedMotion(true)
                    awaitUiCondition(app) { onScreen(app, "Recovery Codes") != null }
                    //SHOT edit2
                    tapVisible(app, "Lock it")
                    app.settle()
                    tapVisible(app, "Save")
                    awaitUiCondition(app) {
                        onScreen(app, "Unlock what's inside first to turn off its lock") != null
                    }
                    assertEquals(0, noteSaved)
                    assertTrue(checkNotNull(vault.descriptor("recovery-codes")).policy.requireBiometrics)
                }
        } finally {
            reactiveVault.close()
            process.close()
        }
    }

    @Test
    fun editorKeepsTheWebsitesTypedAndTheAppsPickedByName() {
        val dir = tempDir("raven-r7e-places")
        val process = TestProcessHost(initialForeground = true, dataDir = dir.absolutePath)
        val fakeBio = process.biometrics as FakeBiometrics
        fakeBio.setAvailability(BiometricAvailability.StrongBiometric)
        fakeBio.nextResults(BiometricResult.Authenticated)
        val ravens =
            Ravens(AgentDirectory(File(dir, "ravens"))).apply {
                createPrimary(AgentIdentity("Huginn", "🐦‍⬛", Ravens.COLORS.first()), "Ada")
            }
        val vault =
            AndroidVaultStore(
                File(dir, "crow-vault"),
                InMemoryBiometricSecretStore(),
                TestAgentClock(1_000L),
                fsync = false,
            )
        val reactiveVault = ReactiveVaultStore(vault, process.owner.coroutineScope, io = Dispatchers.IO)
        try {
            var saved = 0
            headless(widthDp = 411, heightDp = 1600, density = 1f, processHost = process) {
                LensTheme(dark = false) {
                    VaultItemEditorScreen(
                        ravens = ravens,
                        reactiveVault = reactiveVault,
                        onSaved = { saved++ },
                        onBack = {},
                        apps =
                            InstalledApps(
                                load = {
                                    listOf(
                                        NotificationAppInfo("com.example.bank", "Bank"),
                                        NotificationAppInfo("com.example.shop", "Shop"),
                                    )
                                },
                                icon = { null },
                            ),
                    )
                }
            }
                .use { app ->
                    app.setReducedMotion(true)
                    app.settle()
                    tapVisible(app, "Name")
                    app.type("Shop login")
                    tapVisible(app, "Username")
                    app.type("ada")

                    // A website that isn't one is refused by name, and Done adds a real one.
                    tapVisible(app, "Add website")
                    app.type("not a site")
                    app.imeAction()
                    app.settle()
                    assertNotNull(onScreen(app, "isn't a website"))
                    repeat("not a site".length) { app.key(KeyEvent.KEYCODE_DEL) }
                    app.type("Amazon.com")
                    app.imeAction()
                    app.settle()
                    assertNull(onScreen(app, "isn't a website"))
                    assertNotNull(onScreen(app, "Remove amazon.com"))
                    // One still in the field when Save is tapped counts too.
                    app.type("example.org")

                    tapVisible(app, "Choose apps")
                    app.settle()
                    //SHOT picker
                    tapVisible(app, "Bank")
                    tapVisible(app, "Shop")
                    app.settle()
                    tapVisible(app, "Done")
                    app.settle()
                    tapVisible(app, "Remove Bank")
                    app.settle()
                    //SHOT places

                    tapVisible(app, "Save")
                    awaitUiCondition(app) { saved == 1 }
                    val bindings = vault.listDescriptors().single().bindings
                    assertEquals(setOf("amazon.com", "example.org"), bindings.allowedDomains)
                    assertEquals(setOf("com.example.shop"), bindings.allowedApps)
                }
        } finally {
            reactiveVault.close()
            process.close()
        }
    }

    @Test
    fun policyRevocationReflectsInPermissionsMatrixAndVaultAuditShowsInActivityLog() {
        val dir = tempDir("raven-r7e-matrix-activity")
        val process = TestProcessHost(initialForeground = true, dataDir = dir.absolutePath)
        val ravens =
            Ravens(AgentDirectory(File(dir, "ravens"))).apply {
                createPrimary(AgentIdentity("Huginn", "🐦‍⬛", Ravens.COLORS.first()), "Ada")
                create(
                    AgentProfile(
                        id = "",
                        identity = AgentIdentity("Shopping", "🛒", Ravens.COLORS[1]),
                    )
                )
            }
        val shopping = ravens.list.peek().first { !it.primary }
        val scopeStore =
            InMemoryScopeStore(
                mapOf(shopping.id to mapOf(Capability.Vault to CapabilityGrantState.Allowed))
            )
        val reactiveScopes = ReactiveScopeStore(scopeStore, process.owner.coroutineScope, io = Dispatchers.IO)
        val secrets = InMemoryBiometricSecretStore()
        val clock = TestAgentClock(initialMillis = 900_000L)
        val vault = AndroidVaultStore(File(dir, "crow-vault"), secrets, clock, fsync = false)
        val reactiveVault = ReactiveVaultStore(vault, process.owner.coroutineScope, io = Dispatchers.IO)

        val enc = checkNotNull(vault.prepareEncryptCipher(SecretKeyTier.Biometric))
        val primary = checkNotNull(ravens.primary())
        vault.saveItem(
            id = "visa-main",
            kind = VaultItemKind.Card,
            label = "Visa Main",
            fields = mapOf("number" to "4111222233334242"),
            maskedHint = "•••• 4242",
            bindings = VaultBinding(allowedDomains = setOf("amazon.com")),
            policy = VaultItemPolicy(allowedAgents = setOf(primary.id, shopping.id)),
            tier = SecretKeyTier.Biometric,
            authenticatedCipher = enc,
        )

        val chat = TestChat(ravens = ravens, process = process, io = Dispatchers.IO)
        try {
            // 1. PermissionsMatrixScreen shows Visa Main under both ravens; rapid back-to-back
            //    revokes + immediate screen unmount still persist BOTH revocations on process scope!
            val matrixMounted = signal(true)
            headless(widthDp = 411, heightDp = 2100, density = 1f, processHost = process) {
                if (matrixMounted.value) {
                    LensTheme(dark = true) {
                        PermissionsMatrixScreen(
                            ravens = ravens,
                            reactiveScopes = reactiveScopes,
                            reactiveVault = reactiveVault,
                            initialRavenId = null,
                            onOpenActivity = {},
                            onOpenVault = {},
                            onBack = {},
                        )
                    }
                }
            }
                .use { app ->
                    app.setReducedMotion(true)
                    awaitUiCondition(app) { onScreen(app, "Revoke Visa Main from Huginn") != null }
                    assertNull(onScreen(app, "4111222233334242"))

                    tapVisible(app, "Revoke Visa Main from Huginn")
                    tapVisible(app, "Shopping")
                    app.settle()
                    tapVisible(app, "Revoke Visa Main from Shopping")
                    // Immediately unmount (simulating pressing Back right after revoking).
                    matrixMounted.value = false
                    app.settle()

                    val deadline = System.currentTimeMillis() + 5_000L
                    while (
                        vault.listDescriptors(primary.id).isNotEmpty() ||
                            vault.listDescriptors(shopping.id).isNotEmpty()
                    ) {
                        check(System.currentTimeMillis() < deadline) {
                            "Process-scoped vault revocations did not persist after unmount"
                        }
                        flush()
                        Thread.sleep(10L)
                    }
                    assertTrue(vault.listDescriptors(primary.id).isEmpty())
                    assertTrue(vault.listDescriptors(shopping.id).isEmpty())
                }

            // 2. ActivityLogScreen Vault filter pill renders audit entries with zero secrets!
            headless(widthDp = 411, heightDp = 891, density = 1f, processHost = process) {
                LensTheme(dark = true) {
                    ActivityLogScreen(
                        ravens = ravens,
                        host = checkNotNull(chat.ravenReplies).host,
                        reactiveVault = reactiveVault,
                        ravenId = null,
                        onBack = {},
                        clock = { clock.nowMillis() },
                    )
                }
            }
                .use { app ->
                    app.setReducedMotion(true)
                    awaitUiCondition(app) { onScreen(app, "Vault") != null }
                    tapVisible(app, "Vault")
                    awaitUiCondition(app) { onScreen(app, "Added Visa Main to vault") != null }
                    assertNull(onScreen(app, "4111222233334242"))
                }
        } finally {
            chat.ravenReplies?.close()
            reactiveVault.close()
            process.close()
        }
    }

    private fun onScreen(app: HeadlessApp, text: String): Rect? =
        visibleBounds(app) { label, _ -> label == text || text in label }

    private fun tapVisible(app: HeadlessApp, text: String) {
        val rect =
            checkNotNull(
                visibleBounds(app) { label, info ->
                    (label == text || text in label) && info.isClickable
                } ?: visibleBounds(app) { label, _ -> label == text || text in label }
            ) {
                "Could not find visible '$text' on screen"
            }
        app.tap(rect.exactCenterX(), rect.exactCenterY())
    }

    private fun visibleBounds(
        app: HeadlessApp,
        match: (label: String, info: AccessibilityNodeInfo) -> Boolean,
    ): Rect? {
        val provider = app.host.accessibilityNodeProvider
        val getChildId =
            AccessibilityNodeInfo::class.java.getMethod("getChildId", Int::class.javaPrimitiveType)
        var found: Rect? = null
        fun dfs(vid: Int) {
            if (found != null) return
            val info = provider.createAccessibilityNodeInfo(vid) ?: return
            val label =
                listOfNotNull(info.text, info.contentDescription, info.hintText)
                    .joinToString(" ")
                    .trim()
            val rect = Rect()
            @Suppress("DEPRECATION") info.getBoundsInParent(rect)
            if (rect.width() > 0 && rect.height() > 0 && match(label, info)) {
                found = rect
                return
            }
            for (i in 0 until info.childCount) {
                val child = ((getChildId.invoke(info, i) as Long) shr 32).toInt()
                if (child != AccessibilityNodeProvider.HOST_VIEW_ID) dfs(child)
            }
        }
        dfs(AccessibilityNodeProvider.HOST_VIEW_ID)
        return found
    }
}
