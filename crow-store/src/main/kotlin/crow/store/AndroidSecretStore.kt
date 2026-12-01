package crow.store

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import crow.signals.Read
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
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Opens the app's encrypted [SecretStore] on Android. Most apps use `ProcessHost.secrets` from
 * crow-ui, which opens one per process; call this directly only where no `ProcessHost` exists.
 *
 * Entries are encrypted with AES-256-GCM under an `AndroidKeyStore` key (`crow.secrets.v1`, no
 * user-authentication requirement, random 12-byte IV per write, entry name bound as GCM AAD) and
 * written atomically inside `context.noBackupFilesDir`, so secrets never reach cloud backup or
 * device transfer.
 *
 * **Failure semantics:**
 * - Data that can never be read again is dropped: a dead key (for example after a restore to a new
 *   device or a credential reset), a corrupt file, or a tampered entry. Secrets can therefore
 *   disappear, and callers must handle `null` from [SecretStore.get].
 * - A transient failure (an I/O error, a busy Keystore) keeps the file. [SecretStore.get] returns
 *   `null` for now, writes throw `IllegalStateException` instead of overwriting unread entries, and
 *   the next access tries again.
 * - A failed write throws `IllegalStateException` and leaves the store unchanged.
 * - Secret values are never logged or put in exception messages.
 */
public fun openSecretStore(context: Context): SecretStore = AndroidSecretStore(context)

/**
 * Internal testability seam for the AES-256-GCM key backing [AndroidSecretStore].
 *
 * Production uses [AndroidKeyStoreKeyProvider]; Robolectric unit tests (which have no
 * `AndroidKeyStore` JCA provider) inject a software AES-256 key.
 */
internal interface SecretKeyProvider {
    fun getOrCreateKey(): SecretKey

    fun resetKey(): SecretKey
}

internal object AndroidKeyStoreKeyProvider : SecretKeyProvider {
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    internal const val KEY_ALIAS = "crow.secrets.v1"

    override fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing
        return generateKey()
    }

    override fun resetKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        runCatching { ks.deleteEntry(KEY_ALIAS) }
        return generateKey()
    }

    private fun generateKey(): SecretKey {
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec =
            KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        gen.init(spec)
        return gen.generateKey()
    }
}

internal fun defaultSecretsFile(context: Context): File =
    File(File(context.noBackupFilesDir, "crow-secrets"), "secrets.bin")

/**
 * File-backed, AES-256-GCM encrypted [SecretStore] stored in `context.noBackupFilesDir`.
 *
 * Wire format (big-endian):
 * - `magic`: 4 bytes (`"CRWS"`, `0x43525753`)
 * - `version`: 2 bytes (`Short`, currently `1`)
 * - `entryCount`: 4 bytes (`Int`)
 * - Repeated `entryCount` times:
 *     - `nameLen`: 4 bytes (`Int`), `nameUtf8`: `nameLen` bytes
 *     - `ivLen`: 1 byte (`UnsignedByte`, must be `12`), `iv`: `ivLen` bytes
 *     - `ciphertextLen`: 4 bytes (`Int`, `>= 16`), `ciphertext`: `ciphertextLen` bytes (includes
 *       128-bit GCM tag)
 *
 * Each entry's GCM AAD binds the format domain and entry name so ciphertexts cannot be swapped
 * between names.
 */
internal class AndroidSecretStore
internal constructor(
    internal val file: File,
    private val keyProvider: SecretKeyProvider = AndroidKeyStoreKeyProvider,
) : SecretStore {
    internal constructor(
        context: Context
    ) : this(
        file = defaultSecretsFile(context),
        keyProvider = AndroidKeyStoreKeyProvider,
    )

    private val lock = Any()
    private var loaded: Boolean = false
    private val cache = LinkedHashMap<String, String>()
    private val presence = SecretPresence()

    override fun get(name: String): String? {
        requireNonBlankName(name)
        return synchronized(lock) { if (ensureLoadedLocked()) cache[name] else null }
    }

    override fun has(name: String): Read<Boolean> {
        requireNonBlankName(name)
        return synchronized(lock) {
            val present = if (ensureLoadedLocked()) name in cache else false
            presence.observe(name, present)
        }
    }

    override fun put(name: String, value: String) {
        requireNonBlankName(name)
        synchronized(lock) {
            checkLoadedLocked()
            val previous = cache.put(name, value)
            try {
                writeLocked()
            } catch (e: Exception) {
                if (previous == null) cache.remove(name) else cache[name] = previous
                throw IllegalStateException("Couldn't save the secret", e)
            }
            presence.set(name, true)
        }
    }

    override fun remove(name: String) {
        requireNonBlankName(name)
        synchronized(lock) {
            checkLoadedLocked()
            val previous = cache.remove(name) ?: return
            try {
                writeLocked()
            } catch (e: Exception) {
                cache[name] = previous
                throw IllegalStateException("Couldn't remove the secret", e)
            }
            presence.set(name, false)
        }
    }

    override fun toString(): String = "AndroidSecretStore"

    /**
     * Writing while the file couldn't be read would replace every entry still on disk with only the
     * ones in memory, so writes wait until a load has succeeded.
     */
    private fun checkLoadedLocked() {
        check(ensureLoadedLocked()) { "Secret store is unavailable; nothing was changed" }
    }

    /**
     * Loads the file into [cache] once. Data is discarded only when it can never be read again: a
     * corrupt or unknown-format file, a dead Keystore key, or an entry whose GCM tag fails (wrong
     * key or tampering). Anything else (an I/O error, a busy Keystore) leaves the file alone and
     * returns `false`, so the next access tries again.
     */
    private fun ensureLoadedLocked(): Boolean {
        if (loaded) return true
        if (!file.isFile) {
            loaded = true
            presence.syncAll(cache.keys)
            return true
        }
        val raw =
            try {
                file.readBytes()
            } catch (_: IOException) {
                return false
            }
        val parsed = parseFile(raw)
        if (parsed == null) {
            loaded = true
            presence.syncAll(cache.keys)
            writeIgnoringFailure(encodeFile(emptyList()))
            return true
        }
        if (parsed.isEmpty()) {
            loaded = true
            presence.syncAll(cache.keys)
            return true
        }
        val key =
            try {
                keyProvider.getOrCreateKey()
            } catch (e: Exception) {
                if (!isKeyDead(e)) return false
                return discardEverythingLocked()
            }
        var dropped = false
        for (entry in parsed) {
            try {
                cache[entry.name] = decryptEntry(key, entry.name, entry.iv, entry.ciphertext)
            } catch (_: AEADBadTagException) {
                dropped = true
            } catch (e: Exception) {
                cache.clear()
                if (!isKeyDead(e)) return false
                return discardEverythingLocked()
            }
        }
        loaded = true
        presence.syncAll(cache.keys)
        if (dropped) runCatching { writeLocked() }
        return true
    }

    /** The key is gone for good, so is everything encrypted with it: start over with a new key. */
    private fun discardEverythingLocked(): Boolean {
        runCatching { keyProvider.resetKey() }
        loaded = true
        presence.syncAll(cache.keys)
        writeIgnoringFailure(encodeFile(emptyList()))
        return true
    }

    /**
     * Encrypts and writes [cache]; a key that died mid-session is replaced once. Throws on failure.
     */
    private fun writeLocked() {
        if (cache.isEmpty()) {
            writeFileAtomically(encodeFile(emptyList()))
            return
        }
        val key =
            try {
                keyProvider.getOrCreateKey()
            } catch (e: Exception) {
                if (!isKeyDead(e)) throw e
                keyProvider.resetKey()
            }
        val entries = ArrayList<RawEntry>(cache.size)
        for ((name, value) in cache) {
            entries += encryptEntry(key, name, value)
        }
        writeFileAtomically(encodeFile(entries))
    }

    private fun writeIgnoringFailure(bytes: ByteArray) {
        runCatching { writeFileAtomically(bytes) }
    }

    internal fun encryptEntry(key: SecretKey, name: String, value: String): RawEntry {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        // AndroidKeyStore defaults to randomizedEncryptionRequired=true and forbids caller-supplied
        // IVs;
        // letting Cipher.init generate the IV gives a fresh random 12-byte IV on both
        // AndroidKeyStore and JCE.
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(aadFor(name))
        val ciphertext = cipher.doFinal(value.encodeToByteArray())
        val iv = cipher.iv
        if (iv == null || iv.size != IV_BYTES) {
            throw GeneralSecurityException("Unexpected GCM IV length")
        }
        return RawEntry(name = name, iv = iv, ciphertext = ciphertext)
    }

    internal fun decryptEntry(
        key: SecretKey,
        name: String,
        iv: ByteArray,
        ciphertext: ByteArray,
    ): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        cipher.updateAAD(aadFor(name))
        return cipher.doFinal(ciphertext).decodeToString()
    }

    private fun writeFileAtomically(bytes: ByteArray) {
        val parent = file.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
            throw IOException("Could not create secrets directory")
        }
        val tmp = File(parent ?: File("."), "${file.name}.tmp")
        try {
            FileOutputStream(tmp).use { fos ->
                fos.write(bytes)
                fos.flush()
                fos.channel.force(true)
            }
            try {
                Files.move(
                    tmp.toPath(),
                    file.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: Exception) {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (t: Throwable) {
            tmp.delete()
            throw t
        }
    }

    internal class RawEntry(
        val name: String,
        val iv: ByteArray,
        val ciphertext: ByteArray,
    )

    internal companion object {
        internal const val TRANSFORMATION = "AES/GCM/NoPadding"
        internal const val GCM_TAG_BITS = 128
        internal const val GCM_TAG_BYTES = GCM_TAG_BITS / 8
        internal const val IV_BYTES = 12
        internal const val MAGIC = 0x43525753 // "CRWS"
        internal const val FORMAT_VERSION: Short = 1
        private const val AAD_PREFIX = "crow.secrets.v1\u0000"
        private const val MAX_ENTRIES = 4096

        internal fun aadFor(name: String): ByteArray = (AAD_PREFIX + name).encodeToByteArray()

        internal fun encodeFile(entries: List<RawEntry>): ByteArray {
            val out = ByteArrayOutputStream()
            DataOutputStream(out).use { d ->
                d.writeInt(MAGIC)
                d.writeShort(FORMAT_VERSION.toInt())
                d.writeInt(entries.size)
                for (entry in entries) {
                    val nameBytes = entry.name.encodeToByteArray()
                    d.writeInt(nameBytes.size)
                    d.write(nameBytes)
                    d.writeByte(entry.iv.size)
                    d.write(entry.iv)
                    d.writeInt(entry.ciphertext.size)
                    d.write(entry.ciphertext)
                }
            }
            return out.toByteArray()
        }

        internal fun parseFile(bytes: ByteArray): List<RawEntry>? {
            return try {
                val bais = ByteArrayInputStream(bytes)
                val d = DataInputStream(bais)
                if (d.readInt() != MAGIC) return null
                if (d.readShort() != FORMAT_VERSION) return null
                val count = d.readInt()
                if (count < 0 || count > MAX_ENTRIES) return null
                val out = ArrayList<RawEntry>(count)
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

                    out += RawEntry(name = name, iv = iv, ciphertext = ct)
                }
                if (bais.available() != 0) return null
                out
            } catch (_: EOFException) {
                null
            } catch (_: IOException) {
                null
            }
        }

        /**
         * Only failures that mean the key can never decrypt again. A `KeyStoreException` or a plain
         * `InvalidKeyException` can be transient (a busy Keystore daemon), and treating it as dead
         * would delete the key and every secret with it.
         */
        private fun isKeyDead(e: Throwable): Boolean =
            e is KeyPermanentlyInvalidatedException ||
                e is UnrecoverableKeyException ||
                e is UnrecoverableEntryException

        private fun requireNonBlankName(name: String) {
            require(name.isNotBlank()) { "Secret name must not be blank" }
        }
    }
}
