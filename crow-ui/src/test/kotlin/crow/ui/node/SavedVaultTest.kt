package crow.ui.node

import android.app.Activity
import android.content.Context
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import crow.runtime.BackStack
import crow.runtime.Saver
import crow.runtime.savedBackStack
import crow.runtime.savedState
import crow.signals.Reactivity
import crow.signals.Scheduler
import crow.signals.Signal
import crow.signals.flush
import crow.ui.SavedBundle
import crow.ui.Vault
import crow.ui.saveInstanceState
import crow.ui.setContent
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

/**
 * Tests for the encrypted AES-256-GCM saved-state vault ([Vault] and [SavedBundle]).
 *
 * Uses a real JCE AES-256 [SecretKey] (Robolectric has no AndroidKeyStore provider) so every test
 * exercises real `AES/GCM/NoPadding` encryption, GCM AAD authentication, atomic renames, and GC.
 */
@RunWith(RobolectricTestRunner::class)
class SavedVaultTest {
    private lateinit var testKey: SecretKey
    private lateinit var vaultDir: File
    private var nowMs: Long = 1_700_000_000_000L
    private var bootCount: Int = 7
    private var fingerprint: String = "google/test/device:15/AP4A/12345:user/release-keys"
    private var appVersion: Long = 100L
    private var writeFailure: IOException? = null

    private fun context(): Context = ApplicationProvider.getApplicationContext()

    private fun host(): CrowView = CrowView(context())

    private val stringRouteSaver = Saver<String>(save = { it }, restore = { it as String })

    @Before
    fun setUp() {
        Reactivity.scheduler = Scheduler.Manual
        testKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        vaultDir =
            File(context().noBackupFilesDir, "crow-vault-test-${System.nanoTime()}").apply {
                mkdirs()
            }
        nowMs = 1_700_000_000_000L
        bootCount = 7
        fingerprint = "google/test/device:15/AP4A/12345:user/release-keys"
        appVersion = 100L
        writeFailure = null
        Vault.env =
            object : Vault.Env {
                override fun getOrCreateKey(): SecretKey = testKey

                override fun nowMillis(): Long = nowMs

                override fun bootCount(context: Context): Int = bootCount

                override fun buildFingerprint(): String = fingerprint

                override fun appVersion(context: Context): Long = appVersion

                override fun vaultDir(context: Context): File = vaultDir

                override fun writeBytes(file: File, bytes: ByteArray) {
                    writeFailure?.let { throw it }
                    FileOutputStream(file).use { it.write(bytes) }
                }
            }
    }

    @After
    fun tearDown() {
        Vault.resetEnv()
        vaultDir.deleteRecursively()
    }

    @Test
    fun smallStateStaysInBundleWithNoVaultFile() {
        val first = host()
        lateinit var small: Signal<String>
        val owner = first.setContent(null) { small = savedState("query", "") }
        flush()
        small.value = "pikachu"

        val outState = Bundle()
        first.saveInstanceState(outState)
        owner.dispose()

        val saved = outState.getBundle("crow.saved")!!
        assertNull(saved.getString("vaultId"), "State under 64 KB should not spill to disk")
        assertEquals(0, vaultDir.listFiles()?.size ?: 0)
    }

    @Test
    fun largeStateSpillsToEncryptedVaultWhileKeepingBackStackAndSmallValuesInBundle() {
        val secretMarker = "SUPER_SECRET_DRAFT_TOKEN_987654321"
        val bigPayload = (secretMarker + "_").repeat(3_000) // ~105 KB (> 64 KB budget)

        val first = host()
        lateinit var stack: BackStack<String>
        lateinit var small: Signal<String>
        lateinit var big: Signal<String>
        val owner =
            first.setContent(null) {
                stack = savedBackStack("nav", "home", stringRouteSaver)
                small = savedState("filter", "all")
                big = savedState("draft", "")
            }
        flush()
        stack.push("details/25")
        small.value = "electric"
        big.value = bigPayload

        val outState = Bundle()
        first.saveInstanceState(outState)

        val saved = outState.getBundle("crow.saved")!!
        val vaultId = saved.getString("vaultId")
        val vaultGen = saved.getInt("vaultGen", 0)
        assertNotNull(vaultId, "State > 64 KB should spill to vault")
        assertEquals(1, vaultGen)

        // Back stack and small value must remain inline in the Bundle; big payload must not.
        val inlineKeys = saved.getStringArray("keys")!!.toSet()
        assertTrue("nav" in inlineKeys, "Back stack must always stay in the Bundle")
        assertTrue("filter" in inlineKeys, "Small values must stay in the Bundle")
        assertFalse("draft" in inlineKeys, "Large value should spill to vault")

        // Verify encryption by inspecting the raw vault file bytes on disk.
        val vaultFile = File(vaultDir, "$vaultId.1")
        assertTrue(vaultFile.isFile, "Vault file should exist on disk")
        val rawText = vaultFile.readBytes().decodeToString()
        assertFalse(
            rawText.contains(secretMarker),
            "Plaintext must never appear in the encrypted vault file",
        )

        // A second save writes generation 2 and deletes generation 1.
        big.value = bigPayload + "_v2"
        val outState2 = Bundle()
        first.saveInstanceState(outState2)
        owner.dispose()
        assertFalse(File(vaultDir, "$vaultId.1").exists(), "Previous generation should be deleted")
        assertTrue(File(vaultDir, "$vaultId.2").isFile, "New generation should exist")

        // Restore into a brand-new host.
        val second = host()
        lateinit var restoredStack: BackStack<String>
        lateinit var restoredSmall: Signal<String>
        lateinit var restoredBig: Signal<String>
        val owner2 =
            second.setContent(outState2) {
                restoredStack = savedBackStack("nav", "home", stringRouteSaver)
                restoredSmall = savedState("filter", "all")
                restoredBig = savedState("draft", "")
            }
        flush()
        assertEquals(listOf("home", "details/25"), restoredStack.entries.map { it.route })
        assertEquals("electric", restoredSmall.value)
        assertEquals(bigPayload + "_v2", restoredBig.value)
        owner2.dispose()
    }

    @Test
    fun tamperedCiphertextOrHeaderFailsGcmAuthAndDiscardsVault() {
        val bigPayload = "A".repeat(80_000)
        val first = host()
        lateinit var small: Signal<String>
        lateinit var big: Signal<String>
        first
            .setContent(null) {
                small = savedState("small", "")
                big = savedState("big", "")
            }
            .also {
                flush()
                small.value = "kept-in-bundle"
                big.value = bigPayload
            }
        val outState = Bundle()
        first.saveInstanceState(outState)

        val saved = outState.getBundle("crow.saved")!!
        val vaultFile = File(vaultDir, "${saved.getString("vaultId")}.${saved.getInt("vaultGen")}")
        assertTrue(vaultFile.isFile)

        // Flip a byte near the end (ciphertext / GCM tag).
        val bytes = vaultFile.readBytes()
        bytes[bytes.size - 5] = (bytes[bytes.size - 5].toInt() xor 0xFF).toByte()
        vaultFile.writeBytes(bytes)

        lateinit var restoredSmall: Signal<String>
        lateinit var restoredBig: Signal<String>
        host()
            .setContent(outState) {
                restoredSmall = savedState("small", "default")
                restoredBig = savedState("big", "default-big")
            }
            .also {
                flush()
                it.dispose()
            }

        // Inline Bundle value still restores; tampered vault is discarded and deleted.
        assertEquals("kept-in-bundle", restoredSmall.value)
        assertEquals("default-big", restoredBig.value)
        assertFalse(vaultFile.exists(), "Tampered vault should be deleted")
    }

    @Test
    fun tornTempFileIsIgnoredOnRestoreAndCleanedUpByGc() {
        val bigPayload = "B".repeat(80_000)
        val first = host()
        lateinit var big: Signal<String>
        val owner = first.setContent(null) { big = savedState("big", "") }
        flush()
        big.value = bigPayload
        val outState = Bundle()
        first.saveInstanceState(outState)
        owner.dispose()

        val saved = outState.getBundle("crow.saved")!!
        val vaultId = saved.getString("vaultId")!!
        // Simulate a process kill mid-write leaving a torn .tmp file alongside the valid
        // generation.
        val tornTmp = File(vaultDir, "$vaultId.2.tmp").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        assertTrue(tornTmp.isFile)

        lateinit var restoredBig: Signal<String>
        val second = host()
        val owner2 = second.setContent(outState) { restoredBig = savedState("big", "") }
        flush()
        assertEquals(bigPayload, restoredBig.value)
        assertFalse(tornTmp.exists(), "Startup GC should remove orphaned .tmp files")
        owner2.dispose()
    }

    @Test
    fun headerMismatchesDiscardVault() {
        val bigPayload = "C".repeat(80_000)
        fun saveState(): Bundle {
            val h = host()
            lateinit var small: Signal<String>
            lateinit var big: Signal<String>
            val o =
                h.setContent(null) {
                    small = savedState("small", "")
                    big = savedState("big", "")
                }
            flush()
            small.value = "inline-ok"
            big.value = bigPayload
            val out = Bundle()
            h.saveInstanceState(out)
            o.dispose()
            return out
        }

        // 1. Build.FINGERPRINT mismatch: vault discarded, inline Bundle value still restores.
        val outFp = saveState()
        val fpVault =
            outFp.getBundle("crow.saved")!!.let {
                File(vaultDir, "${it.getString("vaultId")}.${it.getInt("vaultGen")}")
            }
        assertTrue(fpVault.isFile)
        fingerprint = "google/test/device:16/BP2A/99999:user/release-keys"
        lateinit var s1: Signal<String>
        lateinit var b1: Signal<String>
        host()
            .setContent(outFp) {
                s1 = savedState("small", "def")
                b1 = savedState("big", "def")
            }
            .also {
                flush()
                it.dispose()
            }
        assertEquals("inline-ok", s1.value)
        assertEquals("def", b1.value)
        assertFalse(fpVault.exists())

        // 2. BOOT_COUNT mismatch: vault discarded, inline Bundle value still restores.
        val outBoot = saveState()
        val bootVault =
            outBoot.getBundle("crow.saved")!!.let {
                File(vaultDir, "${it.getString("vaultId")}.${it.getInt("vaultGen")}")
            }
        assertTrue(bootVault.isFile)
        bootCount += 1
        lateinit var s2: Signal<String>
        lateinit var b2: Signal<String>
        host()
            .setContent(outBoot) {
                s2 = savedState("small", "def")
                b2 = savedState("big", "def")
            }
            .also {
                flush()
                it.dispose()
            }
        assertEquals("inline-ok", s2.value)
        assertEquals("def", b2.value)
        assertFalse(bootVault.exists())

        // 3. appVersionCode mismatch: both Bundle and vault discarded.
        val outVer = saveState()
        val verVault =
            outVer.getBundle("crow.saved")!!.let {
                File(vaultDir, "${it.getString("vaultId")}.${it.getInt("vaultGen")}")
            }
        assertTrue(verVault.isFile)
        appVersion += 1
        lateinit var s3: Signal<String>
        lateinit var b3: Signal<String>
        host()
            .setContent(outVer) {
                s3 = savedState("small", "def")
                b3 = savedState("big", "def")
            }
            .also {
                flush()
                it.dispose()
            }
        assertEquals("def", s3.value)
        assertEquals("def", b3.value)
        assertFalse(verVault.exists())
    }

    @Test
    fun enospcFallsBackToBundleOnlyWithoutCrashing() {
        val first = host()
        lateinit var stack: BackStack<String>
        lateinit var small: Signal<String>
        lateinit var huge: Signal<String>
        val owner =
            first.setContent(null) {
                stack = savedBackStack("nav", "home", stringRouteSaver)
                small = savedState("small", "")
                huge = savedState("huge", "")
            }
        flush()
        stack.push("screen2")
        small.value = "kept"
        huge.value = "X".repeat(600_000) // > MAX_BYTES (512 KB), cannot fit in Bundle fallback

        writeFailure = IOException("write failed: ENOSPC (No space left on device)")
        val outState = Bundle()
        first.saveInstanceState(outState) // must not throw
        owner.dispose()

        val saved = outState.getBundle("crow.saved")!!
        assertNull(
            saved.getString("vaultId"),
            "Failed vault write must not leave a vaultId in Bundle",
        )
        assertEquals(0, vaultDir.listFiles()?.size ?: 0, "Failed write must clean up its .tmp file")

        // Restoring recovers back stack and small value from the Bundle fallback.
        writeFailure = null
        lateinit var rStack: BackStack<String>
        lateinit var rSmall: Signal<String>
        lateinit var rHuge: Signal<String>
        host()
            .setContent(outState) {
                rStack = savedBackStack("nav", "home", stringRouteSaver)
                rSmall = savedState("small", "def")
                rHuge = savedState("huge", "def-huge")
            }
            .also {
                flush()
                it.dispose()
            }

        assertEquals(listOf("home", "screen2"), rStack.entries.map { it.route })
        assertEquals("kept", rSmall.value)
        assertEquals("def-huge", rHuge.value)
    }

    @Test
    fun gcDeletesEarlierBootsExpiredFilesAndLruOver10MbWhileProtectingLiveHosts() {
        // 1. Vault from an earlier boot.
        bootCount = 5
        val oldBootFile =
            Vault.writeSnapshot(context(), "old-boot", 1, mapOf("k" to ByteArray(1024)))

        // 2. Vault from current boot, older than 14 days.
        bootCount = 7
        val expiredFile =
            Vault.writeSnapshot(context(), "expired", 1, mapOf("k" to ByteArray(1024)))
        expiredFile.setLastModified(nowMs - Vault.MAX_AGE_MS - 1_000L)

        // 3. Three non-live current-boot vaults totaling ~12 MB (4 MB each) -> oldest must be
        // evicted.
        val payload4Mb = ByteArray(4 * 1024 * 1024) { 0x42 }
        val lruOldest = Vault.writeSnapshot(context(), "lru-oldest", 1, mapOf("k" to payload4Mb))
        lruOldest.setLastModified(nowMs - 30_000L)
        val lruMiddle = Vault.writeSnapshot(context(), "lru-middle", 1, mapOf("k" to payload4Mb))
        lruMiddle.setLastModified(nowMs - 20_000L)
        val lruNewest = Vault.writeSnapshot(context(), "lru-newest", 1, mapOf("k" to payload4Mb))
        lruNewest.setLastModified(nowMs - 10_000L)

        // 4. A live host's current-boot vault (~4 MB, oldest timestamp!) must NEVER be evicted.
        val liveHost = host()
        val liveSession = Vault.sessionFor(liveHost)
        val liveFile =
            Vault.writeSnapshot(context(), liveSession.vaultId, 1, mapOf("k" to payload4Mb))
        liveFile.setLastModified(nowMs - 100_000L)

        // Trigger GC.
        Vault.gc(context(), protectedVaultIds = setOf(liveSession.vaultId))

        assertFalse(oldBootFile.exists(), "Earlier-boot vault should be deleted")
        assertFalse(expiredFile.exists(), "Vault older than 14 days should be deleted")
        assertTrue(liveFile.exists(), "Current-boot vault of a live host must never be deleted")
        assertFalse(
            lruOldest.exists(),
            "Oldest non-live vault should be evicted to get under 10 MB",
        )
        assertFalse(
            lruMiddle.exists(),
            "Second oldest non-live vault should be evicted (live 4 MB + newest 4 MB <= 10 MB)",
        )
        assertTrue(
            lruNewest.exists(),
            "Newest non-live vault should survive within the 10 MB budget",
        )
    }

    @Test
    fun clearDeletesHostVaultImmediatelyAndOnNextSave() {
        val bigPayload = "Z".repeat(80_000)
        val first = host()
        lateinit var big: Signal<String>
        val owner = first.setContent(null) { big = savedState("big", "") }
        flush()
        big.value = bigPayload
        val outState = Bundle()
        first.saveInstanceState(outState)

        val vaultId = outState.getBundle("crow.saved")!!.getString("vaultId")!!
        val vaultFile = File(vaultDir, "$vaultId.1")
        assertTrue(vaultFile.isFile)

        // The registry's own clear() (an app's logout) deletes the host's vault immediately.
        assertNotNull(first.savedStateRegistry).clear()
        assertFalse(vaultFile.exists(), "clear() should delete the host's vault immediately")

        // Saving again after registry.clear() also leaves no vault on disk.
        big.value = bigPayload
        val outState2 = Bundle()
        first.saveInstanceState(outState2)
        owner.dispose()
        assertEquals(0, vaultDir.listFiles()?.size ?: 0)
    }

    @Test
    fun restoredVaultIsDeletedOnceActivityResumes() {
        val bigPayload = "R".repeat(80_000)
        val first = host()
        lateinit var big: Signal<String>
        val owner = first.setContent(null) { big = savedState("big", "") }
        flush()
        big.value = bigPayload
        val outState = Bundle()
        first.saveInstanceState(outState)
        owner.dispose()

        val saved = outState.getBundle("crow.saved")!!
        val vaultFile = File(vaultDir, "${saved.getString("vaultId")}.${saved.getInt("vaultGen")}")
        assertTrue(vaultFile.isFile)

        // Restore inside a real Robolectric Activity lifecycle.
        val controller = Robolectric.buildActivity(Activity::class.java).create()
        val activity = controller.get()
        val activityHost = CrowView(activity)
        lateinit var restoredBig: Signal<String>
        val owner2 = activityHost.setContent(outState) { restoredBig = savedState("big", "") }
        flush()
        assertEquals(bigPayload, restoredBig.value)
        assertTrue(vaultFile.isFile, "Vault file stays until onResume completes")

        controller.start().resume()
        assertFalse(
            vaultFile.exists(),
            "Restored vault file should be deleted once the activity resumes",
        )

        owner2.dispose()
        controller.pause().stop().destroy()
    }
}
