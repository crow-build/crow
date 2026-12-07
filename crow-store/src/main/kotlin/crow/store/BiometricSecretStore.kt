package crow.store

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.security.keystore.UserNotAuthenticatedException
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.UnrecoverableEntryException
import java.security.UnrecoverableKeyException
import java.util.Collections
import java.util.WeakHashMap
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encryption key tier protecting an entry in [BiometricSecretStore] (`RAVEN-R7.md` §§5–6).
 *
 * Each tier maps to a distinct `AndroidKeyStore` AES-256-GCM key and isolated storage bucket so
 * editing a [Standard] entry never touches or re-encrypts [Biometric] or [DeviceCredential] blobs.
 */
public enum class SecretKeyTier {
    /** No user authentication required (`crow.vault.standard.v1`, stored in `standard.bin`). */
    Standard,

    /**
     * Per-use Strong biometric key requiring a `CryptoObject`-authenticated [Cipher]
     * (`crow.vault.biometric.v1`, stored in `locked.bin`). Invalidated if new biometrics are
     * enrolled.
     */
    Biometric,

    /**
     * Device lock-screen credential key unlocked for a short OS window after PIN/pattern/password
     * confirmation (`crow.vault.credential.v1`, stored in `locked.bin`).
     */
    DeviceCredential,
}

/**
 * Result of reading an entry from [BiometricSecretStore] (`RAVEN-R7.md` §9).
 *
 * Plaintext bytes are never exposed via [toString].
 */
public sealed interface SecretReadResult {
    /** Decryption succeeded; callers should zero [plaintext] after use. */
    public data class Value(val plaintext: ByteArray) : SecretReadResult {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Value) return false
            return plaintext.contentEquals(other.plaintext)
        }

        override fun hashCode(): Int = plaintext.contentHashCode()

        override fun toString(): String = "SecretReadResult.Value(<redacted>)"
    }

    /** No entry exists under the requested name. */
    public data object Missing : SecretReadResult

    /**
     * The Keystore key protecting this entry was permanently invalidated (for example after
     * enrolling a new fingerprint or resetting the lock screen) or cannot authenticate the stored
     * ciphertext. Other tiers remain intact; the caller should prompt the person to re-enter or
     * delete the item.
     */
    public data object KeyInvalidated : SecretReadResult

    /** Reading this entry requires fresh biometric or device-credential authentication. */
    public data object AuthRequired : SecretReadResult
}

/**
 * Tiered, AES-256-GCM encrypted binary secret store supporting standard, per-use biometric
 * (`CryptoObject`), and timed device-credential keys (`RAVEN-R7.md` §§5–6, 9).
 *
 * On Android ([openBiometricSecretStore]), entries live under `context.noBackupFilesDir/crow-secret-vault/`
 * split into `standard.bin` ([SecretKeyTier.Standard]) and `locked.bin` ([SecretKeyTier.Biometric]
 * and [SecretKeyTier.DeviceCredential]), so they never reach cloud backup or device-to-device
 * transfer and editing one tier never touches the other.
 */
public interface BiometricSecretStore {
    /**
     * Prepares a `DECRYPT_MODE` [Cipher] initialized with the stored IV for a
     * [SecretKeyTier.Biometric] entry so the caller can pass it to `BiometricPrompt` inside a
     * `CryptoObject`.
     *
     * Returns `null` if [name] is absent, belongs to [SecretKeyTier.Standard] or
     * [SecretKeyTier.DeviceCredential], or its biometric key has been permanently invalidated (in
     * which case [get] reports [SecretReadResult.KeyInvalidated]).
     */
    public fun prepareDecryptCipher(name: String): Cipher?

    /**
     * Prepares an `ENCRYPT_MODE` [Cipher] for [tier] when per-use `CryptoObject` authentication is
     * required ([SecretKeyTier.Biometric]), or returns `null` for [SecretKeyTier.Standard] and
     * [SecretKeyTier.DeviceCredential].
     *
     * If the previous biometric key was permanently invalidated, existing biometric entries are
     * preserved as [SecretReadResult.KeyInvalidated] and a fresh key is generated so new entries
     * can be stored.
     */
    public fun prepareEncryptCipher(tier: SecretKeyTier): Cipher?

    /**
     * Encrypts and stores [plaintext] under [name] in [tier].
     *
     * When [tier] is [SecretKeyTier.Biometric], [authenticatedCipher] must be the `ENCRYPT_MODE`
     * [Cipher] returned by [prepareEncryptCipher] after `BiometricPrompt` unlocked it.
     *
     * @throws IllegalArgumentException if [name] is blank or [authenticatedCipher] is missing for
     *   [SecretKeyTier.Biometric].
     * @throws IllegalStateException if authentication is missing/expired or persistence fails (the
     *   store is left unchanged).
     */
    public fun put(
        name: String,
        plaintext: ByteArray,
        tier: SecretKeyTier,
        authenticatedCipher: Cipher? = null,
    )

    /**
     * Decrypts the entry stored under [name].
     *
     * For [SecretKeyTier.Biometric] entries, pass the `DECRYPT_MODE` [Cipher] from
     * [prepareDecryptCipher] after `BiometricPrompt` unlocked it; passing `null` returns
     * [SecretReadResult.AuthRequired] (or [SecretReadResult.KeyInvalidated] if the key is dead).
     */
    public fun get(name: String, authenticatedCipher: Cipher? = null): SecretReadResult

    /**
     * Removes any entry stored under [name] across all tiers without requiring authentication or
     * re-encrypting any other entry. No-op if absent.
     */
    public fun remove(name: String)

    /**
     * Returns the [SecretKeyTier] currently holding [name], or `null` if absent. Never triggers
     * Keystore authentication or decrypts any payload.
     */
    public fun tierOf(name: String): SecretKeyTier?
}

/**
 * Opens the app's tiered encrypted [BiometricSecretStore] stored under
 * `context.noBackupFilesDir/crow-secret-vault/` (`RAVEN-R7.md` §§6, 9).
 */
public fun openBiometricSecretStore(context: Context): BiometricSecretStore =
    AndroidBiometricSecretStore(context)

/**
 * Pure in-memory, thread-safe [BiometricSecretStore] for JVM/Robolectric unit tests and previews.
 *
 * Models all three [SecretKeyTier]s faithfully:
 * - [SecretKeyTier.Biometric] entries require a [Cipher] prepared by [prepareEncryptCipher] or
 *   [prepareDecryptCipher]; calling [get] with `null` returns [SecretReadResult.AuthRequired].
 * - [SecretKeyTier.DeviceCredential] entries respect [setDeviceCredentialUnlocked] (default `true`
 *   so simple tests work out of the box; set `false` to test locked-credential rejection).
 * - [invalidateTier] simulates a `KeyPermanentlyInvalidatedException` for one tier while keeping
 *   entries in all other tiers completely readable.
 */
public class InMemoryBiometricSecretStore : BiometricSecretStore {
    private class StoredEntry(
        val tier: SecretKeyTier,
        val bytes: ByteArray,
        var invalidated: Boolean = false,
    )

    private val lock = Any()
    private val entries = LinkedHashMap<String, StoredEntry>()
    private val keys = HashMap<SecretKeyTier, SecretKey>()
    private val invalidatedTiers = HashSet<SecretKeyTier>()
    private var deviceCredentialUnlocked: Boolean = true
    private val pendingDecryptCiphers = HashMap<Cipher, String>()
    private val pendingEncryptCiphers = HashSet<Cipher>()

    /** Controls whether [SecretKeyTier.DeviceCredential] operations succeed or require auth. */
    public fun setDeviceCredentialUnlocked(unlocked: Boolean) {
        synchronized(lock) { deviceCredentialUnlocked = unlocked }
    }

    /**
     * Simulates permanent Keystore invalidation of [tier] (such as enrolling a new fingerprint).
     * Existing entries in [tier] become [SecretReadResult.KeyInvalidated]; other tiers stay intact.
     */
    public fun invalidateTier(tier: SecretKeyTier) {
        synchronized(lock) {
            invalidatedTiers += tier
            keys.remove(tier)
            for (entry in entries.values) {
                if (entry.tier == tier) entry.invalidated = true
            }
            if (tier == SecretKeyTier.Biometric) {
                pendingDecryptCiphers.clear()
                pendingEncryptCiphers.clear()
            }
        }
    }

    override fun prepareDecryptCipher(name: String): Cipher? {
        requireNonBlankEntryName(name)
        return synchronized(lock) {
            val entry = entries[name] ?: return@synchronized null
            if (entry.tier != SecretKeyTier.Biometric || entry.invalidated) {
                return@synchronized null
            }
            if (SecretKeyTier.Biometric in invalidatedTiers) return@synchronized null
            val key = keys.getOrPut(SecretKeyTier.Biometric) { generateMemoryKey() }
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, ByteArray(IV_BYTES)))
            pendingDecryptCiphers[cipher] = name
            cipher
        }
    }

    override fun prepareEncryptCipher(tier: SecretKeyTier): Cipher? {
        if (tier != SecretKeyTier.Biometric) return null
        return synchronized(lock) {
            if (SecretKeyTier.Biometric in invalidatedTiers) {
                invalidatedTiers.remove(SecretKeyTier.Biometric)
                keys.remove(SecretKeyTier.Biometric)
            }
            val key = keys.getOrPut(SecretKeyTier.Biometric) { generateMemoryKey() }
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key)
            pendingEncryptCiphers += cipher
            cipher
        }
    }

    override fun put(
        name: String,
        plaintext: ByteArray,
        tier: SecretKeyTier,
        authenticatedCipher: Cipher?,
    ) {
        requireNonBlankEntryName(name)
        synchronized(lock) {
            when (tier) {
                SecretKeyTier.Standard -> {
                    invalidatedTiers.remove(SecretKeyTier.Standard)
                    entries[name] = StoredEntry(tier, plaintext.copyOf())
                }
                SecretKeyTier.Biometric -> {
                    require(authenticatedCipher != null) {
                        "Biometric tier requires an authenticated encrypt cipher"
                    }
                    check(pendingEncryptCiphers.remove(authenticatedCipher)) {
                        "Authentication required to store biometric secret"
                    }
                    invalidatedTiers.remove(SecretKeyTier.Biometric)
                    entries[name] = StoredEntry(tier, plaintext.copyOf())
                }
                SecretKeyTier.DeviceCredential -> {
                    check(deviceCredentialUnlocked) {
                        "Authentication required to store device-credential secret"
                    }
                    invalidatedTiers.remove(SecretKeyTier.DeviceCredential)
                    entries[name] = StoredEntry(tier, plaintext.copyOf())
                }
            }
        }
    }

    override fun get(name: String, authenticatedCipher: Cipher?): SecretReadResult {
        requireNonBlankEntryName(name)
        return synchronized(lock) {
            val entry = entries[name] ?: return@synchronized SecretReadResult.Missing
            if (entry.invalidated || entry.tier in invalidatedTiers) {
                return@synchronized SecretReadResult.KeyInvalidated
            }
            when (entry.tier) {
                SecretKeyTier.Standard -> SecretReadResult.Value(entry.bytes.copyOf())
                SecretKeyTier.Biometric -> {
                    if (authenticatedCipher == null) {
                        return@synchronized SecretReadResult.AuthRequired
                    }
                    val expectedName = pendingDecryptCiphers.remove(authenticatedCipher)
                    if (expectedName != name) {
                        return@synchronized SecretReadResult.AuthRequired
                    }
                    SecretReadResult.Value(entry.bytes.copyOf())
                }
                SecretKeyTier.DeviceCredential -> {
                    if (!deviceCredentialUnlocked) {
                        return@synchronized SecretReadResult.AuthRequired
                    }
                    SecretReadResult.Value(entry.bytes.copyOf())
                }
            }
        }
    }

    override fun remove(name: String) {
        requireNonBlankEntryName(name)
        synchronized(lock) { entries.remove(name) }
    }

    override fun tierOf(name: String): SecretKeyTier? {
        requireNonBlankEntryName(name)
        return synchronized(lock) { entries[name]?.tier }
    }

    override fun toString(): String = "InMemoryBiometricSecretStore"

    private fun generateMemoryKey(): SecretKey =
        KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
}

/**
 * Internal testability seam for per-tier AES-256-GCM keys backing [AndroidBiometricSecretStore].
 *
 * Production uses [AndroidKeyStoreBiometricKeyProvider]; Robolectric unit tests inject a software
 * AES-256 provider capable of simulating `UserNotAuthenticatedException` and
 * `KeyPermanentlyInvalidatedException`.
 */
internal interface BiometricKeyProvider {
    fun getExistingKey(tier: SecretKeyTier): SecretKey?

    fun getOrCreateKey(tier: SecretKeyTier): SecretKey

    fun resetKey(tier: SecretKeyTier): SecretKey

    fun initCipher(tier: SecretKeyTier, mode: Int, key: SecretKey, iv: ByteArray? = null): Cipher {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        if (iv == null) {
            cipher.init(mode, key)
        } else {
            cipher.init(mode, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        }
        return cipher
    }

    fun finishCipher(tier: SecretKeyTier, cipher: Cipher, aad: ByteArray, input: ByteArray): ByteArray {
        cipher.updateAAD(aad)
        return cipher.doFinal(input)
    }
}

internal object AndroidKeyStoreBiometricKeyProvider : BiometricKeyProvider {
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    internal const val ALIAS_STANDARD = "crow.vault.standard.v1"
    internal const val ALIAS_BIOMETRIC = "crow.vault.biometric.v1"
    internal const val ALIAS_CREDENTIAL = "crow.vault.credential.v1"
    private const val CREDENTIAL_VALIDITY_SECONDS = 15

    internal fun aliasFor(tier: SecretKeyTier): String =
        when (tier) {
            SecretKeyTier.Standard -> ALIAS_STANDARD
            SecretKeyTier.Biometric -> ALIAS_BIOMETRIC
            SecretKeyTier.DeviceCredential -> ALIAS_CREDENTIAL
        }

    override fun getExistingKey(tier: SecretKeyTier): SecretKey? {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        return ks.getKey(aliasFor(tier), null) as? SecretKey
    }

    override fun getOrCreateKey(tier: SecretKeyTier): SecretKey {
        getExistingKey(tier)?.let { return it }
        return generateKey(tier)
    }

    override fun resetKey(tier: SecretKeyTier): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        try {
            ks.deleteEntry(aliasFor(tier))
        } catch (_: Exception) {
            // Best-effort cleanup before generating a replacement key.
        }
        return generateKey(tier)
    }

    private fun generateKey(tier: SecretKeyTier): SecretKey {
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val builder =
            KeyGenParameterSpec.Builder(
                    aliasFor(tier),
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)

        when (tier) {
            SecretKeyTier.Standard -> Unit
            SecretKeyTier.Biometric -> {
                builder.setUserAuthenticationRequired(true)
                builder.setInvalidatedByBiometricEnrollment(true)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    builder.setUserAuthenticationParameters(
                        0,
                        KeyProperties.AUTH_BIOMETRIC_STRONG,
                    )
                } else {
                    @Suppress("DEPRECATION")
                    builder.setUserAuthenticationValidityDurationSeconds(-1)
                }
            }
            SecretKeyTier.DeviceCredential -> {
                builder.setUserAuthenticationRequired(true)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    builder.setUserAuthenticationParameters(
                        CREDENTIAL_VALIDITY_SECONDS,
                        KeyProperties.AUTH_DEVICE_CREDENTIAL or KeyProperties.AUTH_BIOMETRIC_STRONG,
                    )
                } else {
                    @Suppress("DEPRECATION")
                    builder.setUserAuthenticationValidityDurationSeconds(CREDENTIAL_VALIDITY_SECONDS)
                }
            }
        }

        gen.init(builder.build())
        return gen.generateKey()
    }
}

/**
 * Directory of [openBiometricSecretStore]. Not `crow-vault`: crow-ui's saved-state spill owns that
 * one and deletes, at every start, any file it didn't write.
 */
internal const val VAULT_DIR_NAME: String = "crow-secret-vault"

internal fun defaultVaultDirectory(context: Context): File =
    File(context.noBackupFilesDir, VAULT_DIR_NAME)

/**
 * File-backed [BiometricSecretStore] storing `standard.bin` and `locked.bin` separately under
 * `context.noBackupFilesDir/crow-secret-vault/`.
 *
 * Raw encrypted records are kept per entry without decrypting sibling entries on write, so:
 * - Editing a [SecretKeyTier.Standard] entry never touches `locked.bin`.
 * - Adding, updating, or removing one [SecretKeyTier.Biometric] or [SecretKeyTier.DeviceCredential]
 *   entry never decrypts or re-encrypts any sibling entry in `locked.bin`.
 * - Key invalidation on `locked.bin` never touches `standard.bin`.
 */
internal class AndroidBiometricSecretStore
internal constructor(
    internal val dir: File,
    private val keyProvider: BiometricKeyProvider = AndroidKeyStoreBiometricKeyProvider,
) : BiometricSecretStore {
    internal constructor(
        context: Context
    ) : this(
        dir = defaultVaultDirectory(context),
        keyProvider = AndroidKeyStoreBiometricKeyProvider,
    )

    internal val standardFile: File = File(dir, STANDARD_FILE_NAME)
    internal val lockedFile: File = File(dir, LOCKED_FILE_NAME)

    private val lock = Any()
    private var standardLoaded: Boolean = false
    private var lockedLoaded: Boolean = false
    private val standardEntries = LinkedHashMap<String, StandardRecord>()
    private val lockedEntries = LinkedHashMap<String, LockedRecord>()
    private val pendingDecryptCiphers = WeakHashMap<Cipher, String>()
    private val pendingEncryptCiphers: MutableSet<Cipher> =
        Collections.newSetFromMap(WeakHashMap<Cipher, Boolean>())

    override fun prepareDecryptCipher(name: String): Cipher? {
        requireNonBlankEntryName(name)
        return synchronized(lock) {
            if (!ensureLockedLoadedLocked()) return@synchronized null
            val entry = lockedEntries[name] ?: return@synchronized null
            if (entry.tier != SecretKeyTier.Biometric || entry.invalidated) {
                return@synchronized null
            }
            val key =
                try {
                    keyProvider.getExistingKey(SecretKeyTier.Biometric) ?: return@synchronized null
                } catch (e: Exception) {
                    if (isKeyDead(e)) return@synchronized null
                    throw IllegalStateException("Biometric keystore is unavailable", e)
                }
            try {
                val cipher =
                    keyProvider.initCipher(SecretKeyTier.Biometric, Cipher.DECRYPT_MODE, key, entry.iv)
                pendingDecryptCiphers[cipher] = name
                cipher
            } catch (e: Exception) {
                if (isKeyDead(e)) return@synchronized null
                throw IllegalStateException("Couldn't initialize biometric decrypt cipher", e)
            }
        }
    }

    override fun prepareEncryptCipher(tier: SecretKeyTier): Cipher? {
        if (tier != SecretKeyTier.Biometric) return null
        return synchronized(lock) {
            checkLockedLoadedLocked()
            val key = getOrCreateLockedKeyLocked(SecretKeyTier.Biometric)
            try {
                val cipher = keyProvider.initCipher(SecretKeyTier.Biometric, Cipher.ENCRYPT_MODE, key)
                pendingEncryptCiphers += cipher
                cipher
            } catch (e: Exception) {
                if (!isKeyDead(e)) {
                    throw IllegalStateException("Couldn't initialize biometric encrypt cipher", e)
                }
                val freshKey = markTierInvalidatedAndResetLocked(SecretKeyTier.Biometric)
                val cipher =
                    keyProvider.initCipher(SecretKeyTier.Biometric, Cipher.ENCRYPT_MODE, freshKey)
                pendingEncryptCiphers += cipher
                cipher
            }
        }
    }

    override fun put(
        name: String,
        plaintext: ByteArray,
        tier: SecretKeyTier,
        authenticatedCipher: Cipher?,
    ) {
        requireNonBlankEntryName(name)
        synchronized(lock) {
            when (tier) {
                SecretKeyTier.Standard -> putStandardLocked(name, plaintext)
                SecretKeyTier.Biometric -> putBiometricLocked(name, plaintext, authenticatedCipher)
                SecretKeyTier.DeviceCredential -> putDeviceCredentialLocked(name, plaintext)
            }
        }
    }

    override fun get(name: String, authenticatedCipher: Cipher?): SecretReadResult {
        requireNonBlankEntryName(name)
        return synchronized(lock) {
            checkLockedLoadedLocked()
            val locked = lockedEntries[name]
            if (locked != null) {
                return@synchronized readLockedEntryLocked(locked, authenticatedCipher)
            }
            checkStandardLoadedLocked()
            val standard = standardEntries[name]
            if (standard != null) {
                return@synchronized readStandardEntryLocked(standard)
            }
            SecretReadResult.Missing
        }
    }

    override fun remove(name: String) {
        requireNonBlankEntryName(name)
        synchronized(lock) {
            if (standardFile.isFile || standardLoaded) {
                checkStandardLoadedLocked()
                val removedStandard = standardEntries.remove(name)
                if (removedStandard != null) {
                    try {
                        writeStandardLocked()
                    } catch (e: Exception) {
                        standardEntries[name] = removedStandard
                        throw IllegalStateException("Couldn't remove standard vault entry", e)
                    }
                }
            }
            if (lockedFile.isFile || lockedLoaded) {
                checkLockedLoadedLocked()
                val removedLocked = lockedEntries.remove(name)
                if (removedLocked != null) {
                    try {
                        writeLockedLocked()
                    } catch (e: Exception) {
                        lockedEntries[name] = removedLocked
                        throw IllegalStateException("Couldn't remove locked vault entry", e)
                    }
                }
            }
        }
    }

    override fun tierOf(name: String): SecretKeyTier? {
        requireNonBlankEntryName(name)
        return synchronized(lock) {
            if (ensureLockedLoadedLocked()) {
                lockedEntries[name]?.let { return@synchronized it.tier }
            }
            if (ensureStandardLoadedLocked()) {
                if (name in standardEntries) return@synchronized SecretKeyTier.Standard
            }
            null
        }
    }

    override fun toString(): String = "AndroidBiometricSecretStore"

    private fun putStandardLocked(name: String, plaintext: ByteArray) {
        checkStandardLoadedLocked()
        val hasLockedSibling =
            if (lockedFile.isFile || lockedLoaded) {
                checkLockedLoadedLocked()
                name in lockedEntries
            } else {
                false
            }
        val key =
            try {
                keyProvider.getOrCreateKey(SecretKeyTier.Standard)
            } catch (e: Exception) {
                if (!isKeyDead(e)) throw IllegalStateException("Couldn't access standard vault key", e)
                keyProvider.resetKey(SecretKeyTier.Standard)
            }
        val record =
            try {
                encryptStandard(key, name, plaintext)
            } catch (e: Exception) {
                if (!isKeyDead(e)) throw IllegalStateException("Couldn't encrypt standard vault entry", e)
                val fresh = keyProvider.resetKey(SecretKeyTier.Standard)
                encryptStandard(fresh, name, plaintext)
            }
        val previous = standardEntries.put(name, record)
        try {
            writeStandardLocked()
        } catch (e: Exception) {
            if (previous == null) standardEntries.remove(name) else standardEntries[name] = previous
            throw IllegalStateException("Couldn't save standard vault entry", e)
        }
        // Only touch locked.bin if this exact name previously lived in a locked tier; roll back
        // standard.bin on failure so a stale locked entry can never shadow the new standard entry.
        if (hasLockedSibling) {
            try {
                removeFromLockedIfPresentLocked(name)
            } catch (e: Exception) {
                if (previous == null) standardEntries.remove(name) else standardEntries[name] = previous
                try {
                    writeStandardLocked()
                } catch (_: Exception) {
                    // Best-effort rollback of standard.bin.
                }
                throw e
            }
        }
    }

    private fun putBiometricLocked(
        name: String,
        plaintext: ByteArray,
        authenticatedCipher: Cipher?,
    ) {
        require(authenticatedCipher != null) {
            "Biometric tier requires an authenticated encrypt cipher"
        }
        check(pendingEncryptCiphers.remove(authenticatedCipher)) {
            "Biometric write requires a fresh cipher prepared by prepareEncryptCipher(Biometric)"
        }
        checkLockedLoadedLocked()
        val hasStandardSibling =
            if (standardFile.isFile || standardLoaded) {
                checkStandardLoadedLocked()
                name in standardEntries
            } else {
                false
            }
        val record =
            try {
                val ciphertext =
                    keyProvider.finishCipher(
                        tier = SecretKeyTier.Biometric,
                        cipher = authenticatedCipher,
                        aad = lockedAadFor(name),
                        input = plaintext,
                    )
                val iv = authenticatedCipher.iv
                if (iv == null || iv.size != IV_BYTES) {
                    throw GeneralSecurityException("Unexpected GCM IV length")
                }
                LockedRecord(
                    name = name,
                    tier = SecretKeyTier.Biometric,
                    invalidated = false,
                    iv = iv.copyOf(),
                    ciphertext = ciphertext,
                )
            } catch (e: UserNotAuthenticatedException) {
                throw IllegalStateException("Authentication required to store biometric secret", e)
            } catch (e: Exception) {
                throw IllegalStateException("Couldn't encrypt biometric vault entry", e)
            }
        val previous = lockedEntries.put(name, record)
        try {
            writeLockedLocked()
        } catch (e: Exception) {
            if (previous == null) lockedEntries.remove(name) else lockedEntries[name] = previous
            throw IllegalStateException("Couldn't save biometric vault entry", e)
        }
        if (hasStandardSibling) {
            try {
                removeFromStandardIfPresentLocked(name)
            } catch (e: Exception) {
                if (previous == null) lockedEntries.remove(name) else lockedEntries[name] = previous
                try {
                    writeLockedLocked()
                } catch (_: Exception) {
                    // Best-effort rollback of locked.bin.
                }
                throw e
            }
        }
    }

    private fun putDeviceCredentialLocked(name: String, plaintext: ByteArray) {
        checkLockedLoadedLocked()
        val hasStandardSibling =
            if (standardFile.isFile || standardLoaded) {
                checkStandardLoadedLocked()
                name in standardEntries
            } else {
                false
            }
        val record =
            try {
                val key = getOrCreateLockedKeyLocked(SecretKeyTier.DeviceCredential)
                try {
                    encryptDeviceCredential(key, name, plaintext)
                } catch (e: Exception) {
                    if (!isKeyDead(e)) throw e
                    val fresh = markTierInvalidatedAndResetLocked(SecretKeyTier.DeviceCredential)
                    encryptDeviceCredential(fresh, name, plaintext)
                }
            } catch (e: UserNotAuthenticatedException) {
                throw IllegalStateException("Authentication required to store device-credential secret", e)
            } catch (e: Exception) {
                throw IllegalStateException("Couldn't encrypt device-credential vault entry", e)
            }
        val previous = lockedEntries.put(name, record)
        try {
            writeLockedLocked()
        } catch (e: Exception) {
            if (previous == null) lockedEntries.remove(name) else lockedEntries[name] = previous
            throw IllegalStateException("Couldn't save device-credential vault entry", e)
        }
        if (hasStandardSibling) {
            try {
                removeFromStandardIfPresentLocked(name)
            } catch (e: Exception) {
                if (previous == null) lockedEntries.remove(name) else lockedEntries[name] = previous
                try {
                    writeLockedLocked()
                } catch (_: Exception) {
                    // Best-effort rollback of locked.bin.
                }
                throw e
            }
        }
    }

    private fun readStandardEntryLocked(entry: StandardRecord): SecretReadResult {
        val key =
            try {
                keyProvider.getExistingKey(SecretKeyTier.Standard)
                    ?: return SecretReadResult.KeyInvalidated
            } catch (e: Exception) {
                return if (isKeyDead(e)) SecretReadResult.KeyInvalidated
                else throw IllegalStateException("Standard vault keystore is unavailable", e)
            }
        return try {
            val cipher =
                keyProvider.initCipher(SecretKeyTier.Standard, Cipher.DECRYPT_MODE, key, entry.iv)
            val plaintext =
                keyProvider.finishCipher(
                    tier = SecretKeyTier.Standard,
                    cipher = cipher,
                    aad = standardAadFor(entry.name),
                    input = entry.ciphertext,
                )
            SecretReadResult.Value(plaintext)
        } catch (_: AEADBadTagException) {
            SecretReadResult.KeyInvalidated
        } catch (e: Exception) {
            if (isKeyDead(e)) SecretReadResult.KeyInvalidated
            else throw IllegalStateException("Couldn't decrypt standard vault entry", e)
        }
    }

    private fun readLockedEntryLocked(
        entry: LockedRecord,
        authenticatedCipher: Cipher?,
    ): SecretReadResult {
        if (entry.invalidated) return SecretReadResult.KeyInvalidated
        return when (entry.tier) {
            SecretKeyTier.Biometric -> {
                if (authenticatedCipher == null) {
                    // Distinguish a permanently dead key from an ordinary missing authentication.
                    val key =
                        try {
                            keyProvider.getExistingKey(SecretKeyTier.Biometric)
                                ?: return SecretReadResult.KeyInvalidated
                        } catch (e: Exception) {
                            return if (isKeyDead(e)) SecretReadResult.KeyInvalidated
                            else SecretReadResult.AuthRequired
                        }
                    return try {
                        keyProvider.initCipher(
                            SecretKeyTier.Biometric,
                            Cipher.DECRYPT_MODE,
                            key,
                            entry.iv,
                        )
                        SecretReadResult.AuthRequired
                    } catch (_: UserNotAuthenticatedException) {
                        SecretReadResult.AuthRequired
                    } catch (e: Exception) {
                        if (isKeyDead(e)) SecretReadResult.KeyInvalidated
                        else SecretReadResult.AuthRequired
                    }
                }
                val expectedName = pendingDecryptCiphers.remove(authenticatedCipher)
                if (
                    expectedName != entry.name ||
                        authenticatedCipher.iv?.contentEquals(entry.iv) != true
                ) {
                    return SecretReadResult.AuthRequired
                }
                try {
                    val plaintext =
                        keyProvider.finishCipher(
                            tier = SecretKeyTier.Biometric,
                            cipher = authenticatedCipher,
                            aad = lockedAadFor(entry.name),
                            input = entry.ciphertext,
                        )
                    SecretReadResult.Value(plaintext)
                } catch (_: UserNotAuthenticatedException) {
                    SecretReadResult.AuthRequired
                } catch (_: AEADBadTagException) {
                    SecretReadResult.KeyInvalidated
                } catch (e: Exception) {
                    if (isKeyDead(e)) SecretReadResult.KeyInvalidated
                    else throw IllegalStateException("Couldn't decrypt biometric vault entry", e)
                }
            }
            SecretKeyTier.DeviceCredential -> {
                val key =
                    try {
                        keyProvider.getExistingKey(SecretKeyTier.DeviceCredential)
                            ?: return SecretReadResult.KeyInvalidated
                    } catch (_: UserNotAuthenticatedException) {
                        return SecretReadResult.AuthRequired
                    } catch (e: Exception) {
                        return if (isKeyDead(e)) SecretReadResult.KeyInvalidated
                        else throw IllegalStateException("Credential vault keystore is unavailable", e)
                    }
                try {
                    val cipher =
                        keyProvider.initCipher(
                            SecretKeyTier.DeviceCredential,
                            Cipher.DECRYPT_MODE,
                            key,
                            entry.iv,
                        )
                    val plaintext =
                        keyProvider.finishCipher(
                            tier = SecretKeyTier.DeviceCredential,
                            cipher = cipher,
                            aad = lockedAadFor(entry.name),
                            input = entry.ciphertext,
                        )
                    SecretReadResult.Value(plaintext)
                } catch (_: UserNotAuthenticatedException) {
                    SecretReadResult.AuthRequired
                } catch (_: AEADBadTagException) {
                    SecretReadResult.KeyInvalidated
                } catch (e: Exception) {
                    if (isKeyDead(e)) SecretReadResult.KeyInvalidated
                    else throw IllegalStateException("Couldn't decrypt device-credential vault entry", e)
                }
            }
            SecretKeyTier.Standard -> SecretReadResult.KeyInvalidated
        }
    }

    private fun getOrCreateLockedKeyLocked(tier: SecretKeyTier): SecretKey {
        val existing =
            try {
                keyProvider.getExistingKey(tier)
            } catch (e: Exception) {
                if (!isKeyDead(e)) {
                    throw IllegalStateException("Locked vault keystore is unavailable", e)
                }
                return markTierInvalidatedAndResetLocked(tier)
            }
        if (existing != null) return existing
        if (lockedEntries.values.any { it.tier == tier && !it.invalidated }) {
            return markTierInvalidatedAndResetLocked(tier)
        }
        return keyProvider.getOrCreateKey(tier)
    }

    private fun markTierInvalidatedAndResetLocked(tier: SecretKeyTier): SecretKey {
        var changed = false
        for (entry in lockedEntries.values) {
            if (entry.tier == tier && !entry.invalidated) {
                entry.invalidated = true
                changed = true
            }
        }
        if (changed) {
            writeLockedLocked()
        }
        if (tier == SecretKeyTier.Biometric) {
            pendingDecryptCiphers.clear()
            pendingEncryptCiphers.clear()
        }
        return keyProvider.resetKey(tier)
    }

    private fun encryptStandard(key: SecretKey, name: String, plaintext: ByteArray): StandardRecord {
        val cipher = keyProvider.initCipher(SecretKeyTier.Standard, Cipher.ENCRYPT_MODE, key)
        val ciphertext =
            keyProvider.finishCipher(
                tier = SecretKeyTier.Standard,
                cipher = cipher,
                aad = standardAadFor(name),
                input = plaintext,
            )
        val iv = cipher.iv
        if (iv == null || iv.size != IV_BYTES) {
            throw GeneralSecurityException("Unexpected GCM IV length")
        }
        return StandardRecord(name = name, iv = iv.copyOf(), ciphertext = ciphertext)
    }

    private fun encryptDeviceCredential(
        key: SecretKey,
        name: String,
        plaintext: ByteArray,
    ): LockedRecord {
        val cipher = keyProvider.initCipher(SecretKeyTier.DeviceCredential, Cipher.ENCRYPT_MODE, key)
        val ciphertext =
            keyProvider.finishCipher(
                tier = SecretKeyTier.DeviceCredential,
                cipher = cipher,
                aad = lockedAadFor(name),
                input = plaintext,
            )
        val iv = cipher.iv
        if (iv == null || iv.size != IV_BYTES) {
            throw GeneralSecurityException("Unexpected GCM IV length")
        }
        return LockedRecord(
            name = name,
            tier = SecretKeyTier.DeviceCredential,
            invalidated = false,
            iv = iv.copyOf(),
            ciphertext = ciphertext,
        )
    }

    private fun removeFromLockedIfPresentLocked(name: String) {
        if (!lockedFile.isFile && !lockedLoaded) return
        checkLockedLoadedLocked()
        val removed = lockedEntries.remove(name) ?: return
        try {
            writeLockedLocked()
        } catch (e: Exception) {
            lockedEntries[name] = removed
            throw IllegalStateException("Couldn't migrate vault entry out of locked storage", e)
        }
    }

    private fun removeFromStandardIfPresentLocked(name: String) {
        if (!standardFile.isFile && !standardLoaded) return
        checkStandardLoadedLocked()
        val removed = standardEntries.remove(name) ?: return
        try {
            writeStandardLocked()
        } catch (e: Exception) {
            standardEntries[name] = removed
            throw IllegalStateException("Couldn't migrate vault entry out of standard storage", e)
        }
    }

    private fun checkStandardLoadedLocked() {
        check(ensureStandardLoadedLocked()) { "Standard vault store is unavailable; nothing was changed" }
    }

    private fun checkLockedLoadedLocked() {
        check(ensureLockedLoadedLocked()) { "Locked vault store is unavailable; nothing was changed" }
    }

    private fun ensureStandardLoadedLocked(): Boolean {
        if (standardLoaded) return true
        if (!standardFile.isFile) {
            standardLoaded = true
            return true
        }
        val raw =
            try {
                standardFile.readBytes()
            } catch (_: IOException) {
                return false
            }
        val parsed = parseStandardFile(raw)
        if (parsed != null) {
            for (rec in parsed) standardEntries[rec.name] = rec
        } else {
            // Unreadable: start empty, but keep the bytes, since the next write replaces the file.
            preserveCorruptLocked(standardFile, raw)
        }
        standardLoaded = true
        return true
    }

    private fun ensureLockedLoadedLocked(): Boolean {
        if (lockedLoaded) return true
        if (!lockedFile.isFile) {
            lockedLoaded = true
            return true
        }
        val raw =
            try {
                lockedFile.readBytes()
            } catch (_: IOException) {
                return false
            }
        val parsed = parseLockedFile(raw)
        if (parsed != null) {
            for (rec in parsed) lockedEntries[rec.name] = rec
        } else {
            // Unreadable: start empty, but keep the bytes, since the next write replaces the file.
            preserveCorruptLocked(lockedFile, raw)
        }
        lockedLoaded = true
        return true
    }

    private fun preserveCorruptLocked(file: File, raw: ByteArray) {
        try {
            File(file.path + CORRUPT_SUFFIX).writeBytes(raw)
        } catch (_: IOException) {
            // Best effort, like a corrupt meta.json; the store stays usable either way.
        }
    }

    private fun writeStandardLocked() {
        writeFileAtomically(standardFile, encodeStandardFile(standardEntries.values.toList()))
    }

    private fun writeLockedLocked() {
        writeFileAtomically(lockedFile, encodeLockedFile(lockedEntries.values.toList()))
    }

    private fun writeFileAtomically(target: File, bytes: ByteArray) {
        val parent = target.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
            throw IOException("Could not create vault directory")
        }
        val tmp = File(parent ?: File("."), "${target.name}.tmp")
        try {
            FileOutputStream(tmp).use { fos ->
                fos.write(bytes)
                fos.flush()
                fos.channel.force(true)
            }
            try {
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: Exception) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (t: Throwable) {
            tmp.delete()
            throw t
        }
    }

    internal class StandardRecord(
        val name: String,
        val iv: ByteArray,
        val ciphertext: ByteArray,
    )

    internal class LockedRecord(
        val name: String,
        val tier: SecretKeyTier,
        var invalidated: Boolean,
        val iv: ByteArray,
        val ciphertext: ByteArray,
    )

    internal companion object {
        internal const val STANDARD_FILE_NAME = "standard.bin"
        internal const val LOCKED_FILE_NAME = "locked.bin"
        internal const val CORRUPT_SUFFIX = ".corrupt"
        private const val STANDARD_MAGIC = 0x43525653 // "CRVS"
        private const val LOCKED_MAGIC = 0x4352564C // "CRVL"
        private const val FORMAT_VERSION: Short = 1
        private const val TIER_BIOMETRIC: Int = 1
        private const val TIER_CREDENTIAL: Int = 2
        private const val FLAG_INVALIDATED: Int = 1
        private const val AAD_STANDARD_PREFIX = "crow.vault.standard.v1\u0000"
        private const val AAD_LOCKED_PREFIX = "crow.vault.locked.v1\u0000"
        private const val MAX_ENTRIES = 4096

        internal fun standardAadFor(name: String): ByteArray =
            (AAD_STANDARD_PREFIX + name).encodeToByteArray()

        internal fun lockedAadFor(name: String): ByteArray =
            (AAD_LOCKED_PREFIX + name).encodeToByteArray()

        internal fun encodeStandardFile(records: List<StandardRecord>): ByteArray {
            val out = ByteArrayOutputStream()
            DataOutputStream(out).use { d ->
                d.writeInt(STANDARD_MAGIC)
                d.writeShort(FORMAT_VERSION.toInt())
                d.writeInt(records.size)
                for (rec in records) {
                    val nameBytes = rec.name.encodeToByteArray()
                    d.writeInt(nameBytes.size)
                    d.write(nameBytes)
                    d.writeByte(rec.iv.size)
                    d.write(rec.iv)
                    d.writeInt(rec.ciphertext.size)
                    d.write(rec.ciphertext)
                }
            }
            return out.toByteArray()
        }

        internal fun parseStandardFile(bytes: ByteArray): List<StandardRecord>? =
            try {
                val bais = ByteArrayInputStream(bytes)
                val d = DataInputStream(bais)
                if (d.readInt() != STANDARD_MAGIC) return null
                if (d.readShort() != FORMAT_VERSION) return null
                val count = d.readInt()
                if (count < 0 || count > MAX_ENTRIES) return null
                val out = ArrayList<StandardRecord>(count)
                repeat(count) {
                    val nameLen = d.readInt()
                    if (nameLen <= 0 || nameLen > bais.available()) return null
                    val nameBytes = ByteArray(nameLen)
                    d.readFully(nameBytes)
                    val name = nameBytes.decodeToString()
                    if (name.isBlank()) return null

                    val ivLen = d.readUnsignedByte()
                    if (ivLen != IV_BYTES || ivLen > bais.available()) return null
                    val iv = ByteArray(ivLen)
                    d.readFully(iv)

                    val ctLen = d.readInt()
                    if (ctLen < GCM_TAG_BYTES || ctLen > bais.available()) return null
                    val ct = ByteArray(ctLen)
                    d.readFully(ct)

                    out += StandardRecord(name = name, iv = iv, ciphertext = ct)
                }
                if (bais.available() != 0) null else out
            } catch (_: EOFException) {
                null
            } catch (_: IOException) {
                null
            }

        internal fun encodeLockedFile(records: List<LockedRecord>): ByteArray {
            val out = ByteArrayOutputStream()
            DataOutputStream(out).use { d ->
                d.writeInt(LOCKED_MAGIC)
                d.writeShort(FORMAT_VERSION.toInt())
                d.writeInt(records.size)
                for (rec in records) {
                    val nameBytes = rec.name.encodeToByteArray()
                    d.writeInt(nameBytes.size)
                    d.write(nameBytes)
                    d.writeByte(
                        when (rec.tier) {
                            SecretKeyTier.Biometric -> TIER_BIOMETRIC
                            SecretKeyTier.DeviceCredential -> TIER_CREDENTIAL
                            SecretKeyTier.Standard ->
                                error("Standard record cannot be encoded in locked.bin")
                        }
                    )
                    d.writeByte(if (rec.invalidated) FLAG_INVALIDATED else 0)
                    d.writeByte(rec.iv.size)
                    d.write(rec.iv)
                    d.writeInt(rec.ciphertext.size)
                    d.write(rec.ciphertext)
                }
            }
            return out.toByteArray()
        }

        internal fun parseLockedFile(bytes: ByteArray): List<LockedRecord>? =
            try {
                val bais = ByteArrayInputStream(bytes)
                val d = DataInputStream(bais)
                if (d.readInt() != LOCKED_MAGIC) return null
                if (d.readShort() != FORMAT_VERSION) return null
                val count = d.readInt()
                if (count < 0 || count > MAX_ENTRIES) return null
                val out = ArrayList<LockedRecord>(count)
                repeat(count) {
                    val nameLen = d.readInt()
                    if (nameLen <= 0 || nameLen > bais.available()) return null
                    val nameBytes = ByteArray(nameLen)
                    d.readFully(nameBytes)
                    val name = nameBytes.decodeToString()
                    if (name.isBlank()) return null

                    val tier =
                        when (d.readUnsignedByte()) {
                            TIER_BIOMETRIC -> SecretKeyTier.Biometric
                            TIER_CREDENTIAL -> SecretKeyTier.DeviceCredential
                            else -> return null
                        }
                    val flags = d.readUnsignedByte()
                    val invalidated = (flags and FLAG_INVALIDATED) != 0

                    val ivLen = d.readUnsignedByte()
                    if (ivLen != IV_BYTES || ivLen > bais.available()) return null
                    val iv = ByteArray(ivLen)
                    d.readFully(iv)

                    val ctLen = d.readInt()
                    if (ctLen < GCM_TAG_BYTES || ctLen > bais.available()) return null
                    val ct = ByteArray(ctLen)
                    d.readFully(ct)

                    out +=
                        LockedRecord(
                            name = name,
                            tier = tier,
                            invalidated = invalidated,
                            iv = iv,
                            ciphertext = ct,
                        )
                }
                if (bais.available() != 0) null else out
            } catch (_: EOFException) {
                null
            } catch (_: IOException) {
                null
            }

        private fun isKeyDead(e: Throwable): Boolean =
            e is KeyPermanentlyInvalidatedException ||
                e is UnrecoverableKeyException ||
                e is UnrecoverableEntryException
    }
}

private const val TRANSFORMATION = "AES/GCM/NoPadding"
private const val GCM_TAG_BITS = 128
private const val GCM_TAG_BYTES = GCM_TAG_BITS / 8
private const val IV_BYTES = 12

private fun requireNonBlankEntryName(name: String) {
    require(name.isNotBlank()) { "Vault secret name must not be blank" }
}
