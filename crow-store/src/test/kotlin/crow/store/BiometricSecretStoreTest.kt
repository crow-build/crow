package crow.store

import android.content.Context
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.UserNotAuthenticatedException
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.security.UnrecoverableKeyException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Tests [AndroidBiometricSecretStore] and [InMemoryBiometricSecretStore] (`RAVEN-R7.md` §§5–6, 8–9):
 * - Key-tier isolation: editing `Standard` never touches `locked.bin`; editing one locked entry
 *   never decrypts or re-encrypts sibling locked entries.
 * - Per-use biometric `CryptoObject` cipher gating and `DeviceCredential` timed unlock gating.
 * - `KeyPermanentlyInvalidatedException` / `UnrecoverableKeyException` recovery without wiping
 *   `standard.bin` or sibling tiers, and clean re-encryption under a fresh key.
 * - GCM AAD binding rejecting ciphertext swaps across names.
 * - Redacted `toString()` on `SecretReadResult.Value` and store implementations.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BiometricSecretStoreTest {

    private lateinit var testDir: File

    private fun context(): Context = ApplicationProvider.getApplicationContext()

    private class SimulatedKeyProvider : BiometricKeyProvider {
        private val keys = HashMap<SecretKeyTier, SecretKey>()
        private val deadErrors = HashMap<SecretKeyTier, Throwable>()
        val authenticatedCiphers = HashSet<Cipher>()
        var credentialUnlocked: Boolean = true
        var resetCounts = HashMap<SecretKeyTier, Int>()

        private fun genKey(): SecretKey =
            KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

        fun invalidate(tier: SecretKeyTier, error: Throwable = KeyPermanentlyInvalidatedException("new finger")) {
            deadErrors[tier] = error
        }

        fun replaceKeySilently(tier: SecretKeyTier) {
            keys[tier] = genKey()
        }

        fun authenticate(cipher: Cipher): Cipher {
            authenticatedCiphers += cipher
            return cipher
        }

        fun deleteKeyWithoutError(tier: SecretKeyTier) {
            keys.remove(tier)
        }

        override fun getExistingKey(tier: SecretKeyTier): SecretKey? {
            deadErrors[tier]?.let { throw it }
            return keys[tier]
        }

        override fun getOrCreateKey(tier: SecretKeyTier): SecretKey {
            deadErrors[tier]?.let { throw it }
            return keys.getOrPut(tier) { genKey() }
        }

        override fun resetKey(tier: SecretKeyTier): SecretKey {
            deadErrors.remove(tier)
            resetCounts[tier] = (resetCounts[tier] ?: 0) + 1
            val fresh = genKey()
            keys[tier] = fresh
            return fresh
        }

        override fun initCipher(
            tier: SecretKeyTier,
            mode: Int,
            key: SecretKey,
            iv: ByteArray?,
        ): Cipher {
            deadErrors[tier]?.let { throw it }
            if (tier == SecretKeyTier.DeviceCredential && !credentialUnlocked) {
                throw UserNotAuthenticatedException("screen lock required")
            }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            if (iv == null) {
                cipher.init(mode, key)
            } else {
                cipher.init(mode, key, GCMParameterSpec(128, iv))
            }
            return cipher
        }

        override fun finishCipher(
            tier: SecretKeyTier,
            cipher: Cipher,
            aad: ByteArray,
            input: ByteArray,
        ): ByteArray {
            if (tier == SecretKeyTier.Biometric && cipher !in authenticatedCiphers) {
                throw UserNotAuthenticatedException("biometric prompt not completed")
            }
            if (tier == SecretKeyTier.DeviceCredential && !credentialUnlocked) {
                throw UserNotAuthenticatedException("credential window expired")
            }
            cipher.updateAAD(aad)
            return cipher.doFinal(input)
        }
    }

    @BeforeTest
    fun setUp() {
        testDir =
            File(context().noBackupFilesDir, "crow-vault-test-${System.nanoTime()}").apply {
                mkdirs()
            }
    }

    @AfterTest
    fun tearDown() {
        testDir.deleteRecursively()
    }

    @Test
    fun keyTierIsolationEditingStandardNeverTouchesLockedBinAndEditingOneLockedPreservesSiblings() {
        val provider = SimulatedKeyProvider()
        val store = AndroidBiometricSecretStore(testDir, provider)

        val addressBytes = """{"city":"Tehran"}""".encodeToByteArray()
        val card1Bytes = """{"number":"4111111111114242"}""".encodeToByteArray()
        val card2Bytes = """{"number":"5500000000001111"}""".encodeToByteArray()

        // Write a Standard entry: locked.bin must not even be created.
        store.put("home-addr", addressBytes, SecretKeyTier.Standard)
        assertTrue(store.standardFile.isFile)
        assertFalse(store.lockedFile.exists(), "Standard write must not create locked.bin")
        assertEquals(SecretKeyTier.Standard, store.tierOf("home-addr"))

        // Write two Biometric entries.
        val enc1 = provider.authenticate(checkNotNull(store.prepareEncryptCipher(SecretKeyTier.Biometric)))
        store.put("visa-main", card1Bytes, SecretKeyTier.Biometric, enc1)
        val enc2 = provider.authenticate(checkNotNull(store.prepareEncryptCipher(SecretKeyTier.Biometric)))
        store.put("mc-backup", card2Bytes, SecretKeyTier.Biometric, enc2)

        assertTrue(store.lockedFile.isFile)
        assertFalse(store.lockedFile.readBytes().decodeToString().contains("4111111111114242"))
        assertFalse(store.standardFile.readBytes().decodeToString().contains("Tehran"))

        // Capture locked.bin exact bytes and mtime before editing Standard tier.
        val lockedBytesBefore = store.lockedFile.readBytes()
        store.put("home-addr", """{"city":"Shiraz"}""".encodeToByteArray(), SecretKeyTier.Standard)
        store.put("work-addr", """{"city":"Isfahan"}""".encodeToByteArray(), SecretKeyTier.Standard)
        assertContentEquals(
            lockedBytesBefore,
            store.lockedFile.readBytes(),
            "Editing Standard entries must never touch locked.bin bytes",
        )

        // Updating visa-main must leave mc-backup's raw ciphertext & IV completely intact.
        val beforeRecords =
            checkNotNull(AndroidBiometricSecretStore.parseLockedFile(store.lockedFile.readBytes()))
        val mcBefore = beforeRecords.single { it.name == "mc-backup" }

        val enc1Updated = provider.authenticate(checkNotNull(store.prepareEncryptCipher(SecretKeyTier.Biometric)))
        store.put("visa-main", """{"number":"4111111111119999"}""".encodeToByteArray(), SecretKeyTier.Biometric, enc1Updated)

        val afterRecords =
            checkNotNull(AndroidBiometricSecretStore.parseLockedFile(store.lockedFile.readBytes()))
        val mcAfter = afterRecords.single { it.name == "mc-backup" }
        assertContentEquals(mcBefore.iv, mcAfter.iv)
        assertContentEquals(mcBefore.ciphertext, mcAfter.ciphertext)

        // Fresh store instance reads everything back cleanly.
        val reopened = AndroidBiometricSecretStore(testDir, provider)
        assertEquals(SecretKeyTier.Standard, reopened.tierOf("home-addr"))
        assertEquals(SecretKeyTier.Biometric, reopened.tierOf("visa-main"))
        assertEquals(SecretKeyTier.Biometric, reopened.tierOf("mc-backup"))
        assertNull(reopened.prepareDecryptCipher("home-addr"))

        val readAddr = reopened.get("home-addr")
        assertTrue(readAddr is SecretReadResult.Value)
        assertEquals("""{"city":"Shiraz"}""", readAddr.plaintext.decodeToString())

        // Without biometric cipher, biometric entries report AuthRequired.
        assertEquals(SecretReadResult.AuthRequired, reopened.get("visa-main"))

        // Unauthenticated cipher also reports AuthRequired.
        val unauthed = checkNotNull(reopened.prepareDecryptCipher("visa-main"))
        assertEquals(SecretReadResult.AuthRequired, reopened.get("visa-main", unauthed))

        // Authenticated cipher succeeds for each entry independently.
        val dec1 = provider.authenticate(checkNotNull(reopened.prepareDecryptCipher("visa-main")))
        val val1 = reopened.get("visa-main", dec1)
        assertTrue(val1 is SecretReadResult.Value)
        assertEquals("""{"number":"4111111111119999"}""", val1.plaintext.decodeToString())

        val dec2 = provider.authenticate(checkNotNull(reopened.prepareDecryptCipher("mc-backup")))
        val val2 = reopened.get("mc-backup", dec2)
        assertTrue(val2 is SecretReadResult.Value)
        assertEquals("""{"number":"5500000000001111"}""", val2.plaintext.decodeToString())
    }

    @Test
    fun biometricKeyInvalidationReportsKeyInvalidatedWithoutWipingStandardOrCredentialEntries() {
        val provider = SimulatedKeyProvider()
        val store = AndroidBiometricSecretStore(testDir, provider)

        store.put("std-addr", "123 Elm St".encodeToByteArray(), SecretKeyTier.Standard)
        store.put("cred-note", "PIN-protected note".encodeToByteArray(), SecretKeyTier.DeviceCredential)
        val encBio1 = provider.authenticate(checkNotNull(store.prepareEncryptCipher(SecretKeyTier.Biometric)))
        store.put("bio-card", "4242".encodeToByteArray(), SecretKeyTier.Biometric, encBio1)
        val encBio2 = provider.authenticate(checkNotNull(store.prepareEncryptCipher(SecretKeyTier.Biometric)))
        store.put("bio-login", "hunter2".encodeToByteArray(), SecretKeyTier.Biometric, encBio2)

        // Simulate enrolling a new fingerprint -> biometric key permanently invalidated.
        provider.invalidate(SecretKeyTier.Biometric, KeyPermanentlyInvalidatedException("new fingerprint"))

        val reopened = AndroidBiometricSecretStore(testDir, provider)
        assertNull(reopened.prepareDecryptCipher("bio-card"))
        assertEquals(SecretReadResult.KeyInvalidated, reopened.get("bio-card"))
        assertEquals(SecretReadResult.KeyInvalidated, reopened.get("bio-login"))

        // Standard and DeviceCredential tiers are completely unaffected!
        val stdVal = reopened.get("std-addr")
        assertTrue(stdVal is SecretReadResult.Value)
        assertEquals("123 Elm St", stdVal.plaintext.decodeToString())

        val credVal = reopened.get("cred-note")
        assertTrue(credVal is SecretReadResult.Value)
        assertEquals("PIN-protected note", credVal.plaintext.decodeToString())

        // Re-entering bio-card resets ONLY the biometric key, stores the new card, and keeps
        // bio-login marked KeyInvalidated across restarts until re-entered or deleted.
        val freshEnc = provider.authenticate(checkNotNull(reopened.prepareEncryptCipher(SecretKeyTier.Biometric)))
        assertEquals(1, provider.resetCounts[SecretKeyTier.Biometric])
        reopened.put("bio-card", "9999".encodeToByteArray(), SecretKeyTier.Biometric, freshEnc)

        val afterRecovery = AndroidBiometricSecretStore(testDir, provider)
        val decNew = provider.authenticate(checkNotNull(afterRecovery.prepareDecryptCipher("bio-card")))
        val newCard = afterRecovery.get("bio-card", decNew)
        assertTrue(newCard is SecretReadResult.Value)
        assertEquals("9999", newCard.plaintext.decodeToString())

        assertNull(afterRecovery.prepareDecryptCipher("bio-login"))
        assertEquals(SecretReadResult.KeyInvalidated, afterRecovery.get("bio-login"))

        // Deleting an invalidated entry works without authentication.
        afterRecovery.remove("bio-login")
        assertEquals(SecretReadResult.Missing, afterRecovery.get("bio-login"))
        assertNull(afterRecovery.tierOf("bio-login"))
    }

    @Test
    fun deviceCredentialTierEnforcesUnlockWindowAndHandlesUnrecoverableKey() {
        val provider = SimulatedKeyProvider()
        val store = AndroidBiometricSecretStore(testDir, provider)

        assertNull(store.prepareEncryptCipher(SecretKeyTier.DeviceCredential))
        provider.credentialUnlocked = false
        assertFailsWith<IllegalStateException> {
            store.put("cred-item", "secret".encodeToByteArray(), SecretKeyTier.DeviceCredential)
        }
        assertNull(store.tierOf("cred-item"))

        provider.credentialUnlocked = true
        store.put("cred-item", "secret".encodeToByteArray(), SecretKeyTier.DeviceCredential)
        assertNull(store.prepareDecryptCipher("cred-item"))

        provider.credentialUnlocked = false
        assertEquals(SecretReadResult.AuthRequired, store.get("cred-item"))

        provider.credentialUnlocked = true
        val value = store.get("cred-item")
        assertTrue(value is SecretReadResult.Value)
        assertEquals("secret", value.plaintext.decodeToString())

        // Unrecoverable credential key reports KeyInvalidated cleanly.
        provider.invalidate(SecretKeyTier.DeviceCredential, UnrecoverableKeyException("lock removed"))
        assertEquals(SecretReadResult.KeyInvalidated, store.get("cred-item"))
    }

    @Test
    fun aadBindingRejectsSwappedCiphertextsAcrossItemNames() {
        val provider = SimulatedKeyProvider()
        val store = AndroidBiometricSecretStore(testDir, provider)
        store.put("alpha", "secret-alpha".encodeToByteArray(), SecretKeyTier.Standard)
        store.put("beta", "secret-beta".encodeToByteArray(), SecretKeyTier.Standard)

        val recs = checkNotNull(AndroidBiometricSecretStore.parseStandardFile(store.standardFile.readBytes()))
        val a = recs.single { it.name == "alpha" }
        val b = recs.single { it.name == "beta" }
        val swapped =
            listOf(
                AndroidBiometricSecretStore.StandardRecord("alpha", b.iv, b.ciphertext),
                AndroidBiometricSecretStore.StandardRecord("beta", a.iv, a.ciphertext),
            )
        store.standardFile.writeBytes(AndroidBiometricSecretStore.encodeStandardFile(swapped))

        val reopened = AndroidBiometricSecretStore(testDir, provider)
        assertEquals(SecretReadResult.KeyInvalidated, reopened.get("alpha"))
        assertEquals(SecretReadResult.KeyInvalidated, reopened.get("beta"))
    }

    @Test
    fun aBiometricCipherIsGoodForOneOperationOnTheExactEntryItWasPreparedFor() {
        val provider = SimulatedKeyProvider()
        val store = AndroidBiometricSecretStore(testDir, provider)
        fun save(name: String, value: String) =
            store.put(
                name,
                value.encodeToByteArray(),
                SecretKeyTier.Biometric,
                provider.authenticate(checkNotNull(store.prepareEncryptCipher(SecretKeyTier.Biometric))),
            )
        save("item-a", "secret-A")

        // One read per prompt: the same unlocked cipher can't read again.
        val dec = provider.authenticate(checkNotNull(store.prepareDecryptCipher("item-a")))
        assertTrue(store.get("item-a", dec) is SecretReadResult.Value)
        assertEquals(SecretReadResult.AuthRequired, store.get("item-a", dec))

        // A cipher prepared before the entry was saved again holds the old IV: not this entry.
        val stale = provider.authenticate(checkNotNull(store.prepareDecryptCipher("item-a")))
        save("item-a", "secret-A2")
        assertEquals(SecretReadResult.AuthRequired, store.get("item-a", stale))

        // Only an encrypt cipher this store prepared may write, even one under the same key.
        val foreign =
            Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(Cipher.ENCRYPT_MODE, provider.getExistingKey(SecretKeyTier.Biometric))
            }
        provider.authenticate(foreign)
        assertFailsWith<IllegalStateException> {
            store.put("item-x", "secret-X".encodeToByteArray(), SecretKeyTier.Biometric, foreign)
        }
        assertNull(store.tierOf("item-x"))
    }

    @Test
    fun anUnreadableFileIsKeptAsideBeforeTheNextWriteReplacesIt() {
        val provider = SimulatedKeyProvider()
        val garbage = "not a vault file".encodeToByteArray()
        File(testDir, AndroidBiometricSecretStore.STANDARD_FILE_NAME).writeBytes(garbage)
        File(testDir, AndroidBiometricSecretStore.LOCKED_FILE_NAME).writeBytes(garbage)

        val store = AndroidBiometricSecretStore(testDir, provider)
        assertEquals(SecretReadResult.Missing, store.get("alpha"))
        store.put("alpha", "secret-alpha".encodeToByteArray(), SecretKeyTier.Standard)
        store.put("beta", "secret-beta".encodeToByteArray(), SecretKeyTier.DeviceCredential)

        for (name in listOf(AndroidBiometricSecretStore.STANDARD_FILE_NAME, AndroidBiometricSecretStore.LOCKED_FILE_NAME)) {
            assertContentEquals(garbage, File(testDir, name + AndroidBiometricSecretStore.CORRUPT_SUFFIX).readBytes(), name)
        }
        val reopened = AndroidBiometricSecretStore(testDir, provider)
        assertEquals(SecretReadResult.Value("secret-alpha".encodeToByteArray()), reopened.get("alpha"))
        assertEquals(SecretReadResult.Value("secret-beta".encodeToByteArray()), reopened.get("beta"))
    }

    @Test
    fun inMemoryBiometricSecretStoreModelsTiersInvalidationAndRedactedToString() {
        val store = InMemoryBiometricSecretStore()
        store.put("addr", "Main St".encodeToByteArray(), SecretKeyTier.Standard)
        val enc = checkNotNull(store.prepareEncryptCipher(SecretKeyTier.Biometric))
        store.put("card", "super-secret-cvv-999".encodeToByteArray(), SecretKeyTier.Biometric, enc)

        assertEquals(SecretReadResult.AuthRequired, store.get("card"))
        val dec = checkNotNull(store.prepareDecryptCipher("card"))
        val result = store.get("card", dec)
        assertTrue(result is SecretReadResult.Value)
        assertEquals("super-secret-cvv-999", result.plaintext.decodeToString())
        assertFalse(result.toString().contains("super-secret-cvv-999"))
        assertFalse(store.toString().contains("card"))

        // Reusing a single-use decrypt cipher fails with AuthRequired.
        assertEquals(SecretReadResult.AuthRequired, store.get("card", dec))

        // Invalidating Biometric tier leaves Standard intact.
        store.invalidateTier(SecretKeyTier.Biometric)
        assertNull(store.prepareDecryptCipher("card"))
        assertEquals(SecretReadResult.KeyInvalidated, store.get("card"))
        assertTrue(store.get("addr") is SecretReadResult.Value)

        // Device credential toggle works.
        store.setDeviceCredentialUnlocked(false)
        assertFailsWith<IllegalStateException> {
            store.put("pin-note", "hi".encodeToByteArray(), SecretKeyTier.DeviceCredential)
        }
        store.setDeviceCredentialUnlocked(true)
        store.put("pin-note", "hi".encodeToByteArray(), SecretKeyTier.DeviceCredential)
        assertTrue(store.get("pin-note") is SecretReadResult.Value)
        store.setDeviceCredentialUnlocked(false)
        assertEquals(SecretReadResult.AuthRequired, store.get("pin-note"))

        // Missing entry returns Missing.
        assertEquals(SecretReadResult.Missing, store.get("nope"))
        assertNotNull(openBiometricSecretStore(context()))
    }

    @Test
    fun preparedCiphersAreBoundToModeAndItemNameAndMissingKeyMarksOldEntriesInvalidated() {
        val provider = SimulatedKeyProvider()
        val store = AndroidBiometricSecretStore(testDir, provider)

        val encA = provider.authenticate(checkNotNull(store.prepareEncryptCipher(SecretKeyTier.Biometric)))
        store.put("item-a", "secret-A".encodeToByteArray(), SecretKeyTier.Biometric, encA)
        val encB = provider.authenticate(checkNotNull(store.prepareEncryptCipher(SecretKeyTier.Biometric)))
        store.put("item-b", "secret-B".encodeToByteArray(), SecretKeyTier.Biometric, encB)

        // Passing item-a's decrypt cipher into get("item-b") must return AuthRequired, NEVER KeyInvalidated!
        val decA = provider.authenticate(checkNotNull(store.prepareDecryptCipher("item-a")))
        assertEquals(SecretReadResult.AuthRequired, store.get("item-b", decA))

        // Passing an ENCRYPT_MODE cipher into get("item-a") must return AuthRequired, NEVER garbage bytes!
        val wrongModeEnc = provider.authenticate(checkNotNull(store.prepareEncryptCipher(SecretKeyTier.Biometric)))
        assertEquals(SecretReadResult.AuthRequired, store.get("item-a", wrongModeEnc))

        // Passing a DECRYPT_MODE cipher into put(..., Biometric) must throw IllegalStateException!
        val decB = provider.authenticate(checkNotNull(store.prepareDecryptCipher("item-b")))
        assertFailsWith<IllegalStateException> {
            store.put("item-c", "secret-C".encodeToByteArray(), SecretKeyTier.Biometric, decB)
        }

        // Healthy items remain completely readable with their own prepared decrypt ciphers.
        val validDecB = provider.authenticate(checkNotNull(store.prepareDecryptCipher("item-b")))
        val readB = store.get("item-b", validDecB)
        assertTrue(readB is SecretReadResult.Value)
        assertEquals("secret-B", readB.plaintext.decodeToString())

        // Tier migration Biometric -> Standard removes locked entry cleanly so Standard value is read.
        store.put("item-a", "standard-A".encodeToByteArray(), SecretKeyTier.Standard)
        assertEquals(SecretKeyTier.Standard, store.tierOf("item-a"))
        val migrated = AndroidBiometricSecretStore(testDir, provider).get("item-a")
        assertTrue(migrated is SecretReadResult.Value)
        assertEquals("standard-A", migrated.plaintext.decodeToString())

        // If Keystore key disappeared (getExistingKey == null without exception) while item-b exists,
        // prepareEncryptCipher(Biometric) must mark item-b invalidated before generating a new key.
        provider.deleteKeyWithoutError(SecretKeyTier.Biometric)
        val freshStore = AndroidBiometricSecretStore(testDir, provider)
        val freshEnc = provider.authenticate(checkNotNull(freshStore.prepareEncryptCipher(SecretKeyTier.Biometric)))
        freshStore.put("item-new", "fresh".encodeToByteArray(), SecretKeyTier.Biometric, freshEnc)

        val reopened = AndroidBiometricSecretStore(testDir, provider)
        assertNull(reopened.prepareDecryptCipher("item-b"))
        assertEquals(SecretReadResult.KeyInvalidated, reopened.get("item-b"))
        val decNew = provider.authenticate(checkNotNull(reopened.prepareDecryptCipher("item-new")))
        val readNew = reopened.get("item-new", decNew)
        assertTrue(readNew is SecretReadResult.Value)
        assertEquals("fresh", readNew.plaintext.decodeToString())
    }
}
