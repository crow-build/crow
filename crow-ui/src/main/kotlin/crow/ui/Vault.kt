package crow.ui

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import crow.ui.node.CrowView
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.util.UUID
import java.util.WeakHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypted, atomic disk spillover for [SavedBundle] when a host's saved state exceeds the 64 KB
 * Bundle budget (`docs/proposal/SAVED-STATE.md`, `docs/proposal/reviews/saved-state-gemini.md`).
 *
 * Files live under `context.noBackupFilesDir/crow-vault/<vaultId>.<generation>` and are encrypted
 * with AES-256-GCM under an Android Keystore key (without `setUnlockedDeviceRequired`, so saving
 * still succeeds when the screen locks). The plaintext header carries `appVersionCode`,
 * `Build.FINGERPRINT`, and `Settings.Global.BOOT_COUNT` and is authenticated as GCM AAD so any
 * mismatch or tampering discards the vault cleanly.
 */
internal object Vault {
    private const val TAG = "CrowSavedVault"
    private const val DIR_NAME = "crow-vault"
    private const val KEY_ALIAS = "crow.saved.vault.v1"
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_TAG_BITS = 128

    /** 4-byte file magic: "CRWV". */
    private const val MAGIC = 0x43525756
    private const val FORMAT_VERSION: Short = 1
    private const val MAX_FINGERPRINT_BYTES = 1024
    private const val MAX_IV_BYTES = 32

    /** Maximum age of a vault file before GC removes it (14 days). */
    internal const val MAX_AGE_MS: Long = 14L * 24 * 60 * 60 * 1000

    /** Maximum total size of all vault files before LRU eviction (10 MB). */
    internal const val MAX_TOTAL_BYTES: Long = 10L * 1024 * 1024

    /** Per-host vault state, keyed weakly by host so disposed hosts never leak. */
    private val sessions = WeakHashMap<CrowView, HostSession>()

    internal class HostSession(
        var vaultId: String = UUID.randomUUID().toString(),
        var generation: Int = 0,
        var restoredGeneration: Int = 0,
        var resumeCallback: Application.ActivityLifecycleCallbacks? = null,
    )

    /** Header parsed from a vault file's unencrypted prefix (authenticated via GCM AAD). */
    internal data class Header(
        val appVersionCode: Long,
        val bootCount: Int,
        val buildFingerprint: String,
    )

    /**
     * Hookable environment for deterministic unit tests (Keystore, clock, boot count, I/O faults).
     */
    internal interface Env {
        fun getOrCreateKey(): SecretKey

        fun nowMillis(): Long = System.currentTimeMillis()

        fun bootCount(context: Context): Int = readBootCount(context)

        fun buildFingerprint(): String = Build.FINGERPRINT

        fun appVersion(context: Context): Long = readAppVersion(context)

        fun vaultDir(context: Context): File = File(context.noBackupFilesDir, DIR_NAME)

        @Throws(IOException::class)
        fun writeBytes(file: File, bytes: ByteArray) {
            FileOutputStream(file).use { it.write(bytes) }
        }
    }

    private object AndroidEnv : Env {
        override fun getOrCreateKey(): SecretKey = getOrCreateKeystoreKey()
    }

    /** Overridable in tests only; production always uses [AndroidEnv]. */
    @Volatile internal var env: Env = AndroidEnv

    internal fun resetEnv() {
        env = AndroidEnv
    }

    /** Returns (or creates) the [HostSession] tracking [host]'s vault id and generation. */
    internal fun sessionFor(host: CrowView): HostSession =
        synchronized(sessions) {
            sessions.getOrPut(host) { HostSession() }
        }

    /** Returns the set of vault IDs currently owned by live hosts in this process. */
    internal fun liveVaultIds(): Set<String> =
        synchronized(sessions) {
            sessions.values.mapTo(HashSet()) { it.vaultId }
        }

    /**
     * Atomically writes [entries] to `<vaultId>.<generation>` via `<vaultId>.<generation>.tmp` and
     * removes older generations for the same [vaultId]. Returns the written snapshot [File] on
     * success, or throws [IOException] / [GeneralSecurityException] on failure so the caller can
     * fall back to Bundle-only without crashing `onSaveInstanceState`.
     */
    @Throws(IOException::class, GeneralSecurityException::class)
    internal fun writeSnapshot(
        context: Context,
        vaultId: String,
        generation: Int,
        entries: Map<String, ByteArray>,
    ): File {
        val dir = env.vaultDir(context)
        if (!dir.isDirectory && !dir.mkdirs()) {
            throw IOException("Could not create vault directory: ${dir.path}")
        }
        val header =
            Header(
                appVersionCode = env.appVersion(context),
                bootCount = env.bootCount(context),
                buildFingerprint = env.buildFingerprint(),
            )
        val headerBytes = encodeHeader(header)
        val plaintext = encodeEntries(entries)

        val key = env.getOrCreateKey()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(headerBytes)
        val ciphertext = cipher.doFinal(plaintext)
        val iv = cipher.iv ?: throw GeneralSecurityException("Cipher returned null IV")

        val fileBytes =
            ByteArrayOutputStream(headerBytes.size + 1 + iv.size + ciphertext.size)
                .apply {
                    write(headerBytes)
                    write(iv.size)
                    write(iv)
                    write(ciphertext)
                }
                .toByteArray()

        val tmp = File(dir, "$vaultId.$generation.tmp")
        val target = File(dir, "$vaultId.$generation")
        try {
            env.writeBytes(tmp, fileBytes)
            if (!tmp.renameTo(target)) {
                tmp.delete()
                throw IOException("Atomic rename failed: ${tmp.name} -> ${target.name}")
            }
        } catch (t: Throwable) {
            tmp.delete()
            throw t
        }
        // Remove previous generations of this vault so only the latest snapshot stays on disk.
        deleteOtherGenerations(dir, vaultId, keepGeneration = generation)
        return target
    }

    /**
     * Reads and decrypts `<vaultId>.<generation>`. Returns `null` (and deletes the invalid file)
     * when the file is missing, truncated, tampered with, or its header does not match the current
     * app version, build fingerprint, and boot count.
     */
    internal fun readSnapshot(
        context: Context,
        vaultId: String,
        generation: Int,
    ): Map<String, ByteArray>? {
        val dir = env.vaultDir(context)
        val file = File(dir, "$vaultId.$generation")
        if (!file.isFile) return null
        return try {
            val all = file.readBytes()
            val parsed = parseHeaderAndBody(all)
            if (parsed == null) {
                Log.w(TAG, "Discarding corrupt vault ${file.name}")
                file.delete()
                return null
            }
            val (header, headerBytes, iv, ciphertext) = parsed
            val expectedVersion = env.appVersion(context)
            val expectedBoot = env.bootCount(context)
            val expectedFingerprint = env.buildFingerprint()
            if (
                header.appVersionCode != expectedVersion ||
                    header.bootCount != expectedBoot ||
                    header.buildFingerprint != expectedFingerprint
            ) {
                Log.i(
                    TAG,
                    "Discarding stale vault ${file.name} (version=${header.appVersionCode}/$expectedVersion, " +
                        "boot=${header.bootCount}/$expectedBoot)",
                )
                file.delete()
                return null
            }
            val key = env.getOrCreateKey()
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(headerBytes)
            val plaintext = cipher.doFinal(ciphertext)
            decodeEntries(plaintext)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to read vault ${file.name}; discarding", e)
            file.delete()
            null
        }
    }

    /** Deletes all vault files (and any stray `.tmp` files) belonging to [vaultId]. */
    internal fun deleteVault(context: Context, vaultId: String) {
        val dir = env.vaultDir(context)
        if (!dir.isDirectory) return
        val prefix = "$vaultId."
        dir.listFiles()?.forEach { file ->
            if (file.name.startsWith(prefix)) file.delete()
        }
    }

    /** Deletes a single generation file `<vaultId>.<generation>` if present. */
    internal fun deleteGeneration(context: Context, vaultId: String, generation: Int) {
        val file = File(env.vaultDir(context), "$vaultId.$generation")
        if (file.exists()) file.delete()
    }

    /** Clears [host]'s in-memory registry and deletes any vault files it owns on disk. */
    internal fun clearHost(host: CrowView) {
        val registry = host.savedStateRegistry
        // The registry's clear listener (set by setContent) deletes the files.
        if (registry != null) registry.clear() else deleteHostVault(host)
    }

    /** Deletes [host]'s vault files and forgets its generations (its registry was cleared). */
    internal fun deleteHostVault(host: CrowView) {
        val session = synchronized(sessions) { sessions[host] } ?: return
        unregisterResumeCallback(host.context, session)
        deleteVault(host.context, session.vaultId)
        session.generation = 0
        session.restoredGeneration = 0
    }

    /**
     * Schedules deletion of the restored `<vaultId>.<generation>` file once the host's [Activity]
     * resumes, narrowing on-disk dwell time to backgrounded periods only. Returns a cleanup lambda
     * that unregisters the callback if the UI owner is disposed before resume.
     */
    internal fun deleteOnResume(
        host: CrowView,
        session: HostSession,
        restoredGen: Int,
    ): () -> Unit {
        val activity = findActivity(host.context) ?: return {}
        val app = activity.application ?: return {}
        unregisterResumeCallback(host.context, session)
        session.restoredGeneration = restoredGen
        val callback =
            object : Application.ActivityLifecycleCallbacks {
                override fun onActivityResumed(resumed: Activity) {
                    if (resumed !== activity) return
                    // Only delete if no newer save has already replaced or superseded it.
                    if (session.restoredGeneration == restoredGen) {
                        deleteGeneration(activity, session.vaultId, restoredGen)
                        session.restoredGeneration = 0
                    }
                    app.unregisterActivityLifecycleCallbacks(this)
                    if (session.resumeCallback === this) session.resumeCallback = null
                }

                override fun onActivityDestroyed(destroyed: Activity) {
                    if (destroyed !== activity) return
                    app.unregisterActivityLifecycleCallbacks(this)
                    if (session.resumeCallback === this) session.resumeCallback = null
                }

                override fun onActivityCreated(a: Activity, b: Bundle?) {}

                override fun onActivityStarted(a: Activity) {}

                override fun onActivityPaused(a: Activity) {}

                override fun onActivityStopped(a: Activity) {}

                override fun onActivitySaveInstanceState(a: Activity, outState: Bundle) {}
            }
        session.resumeCallback = callback
        app.registerActivityLifecycleCallbacks(callback)
        return { unregisterResumeCallback(host.context, session) }
    }

    private fun unregisterResumeCallback(context: Context, session: HostSession) {
        val cb = session.resumeCallback ?: return
        session.resumeCallback = null
        findActivity(context)?.application?.unregisterActivityLifecycleCallbacks(cb)
    }

    /**
     * Runs startup GC on `noBackupFilesDir/crow-vault/`:
     * 1. Deletes orphaned `.tmp` files left by killed writes.
     * 2. Deletes vaults with corrupt headers, from earlier boots, or older than [MAX_AGE_MS] (14
     *    days).
     * 3. If remaining files exceed [MAX_TOTAL_BYTES] (10 MB), evicts oldest-modified files (LRU)
     *    whose vault IDs are not in [protectedVaultIds] (never deleting current-boot vaults of
     *    other live hosts).
     */
    internal fun gc(context: Context, protectedVaultIds: Set<String> = liveVaultIds()) {
        val dir = env.vaultDir(context)
        if (!dir.isDirectory) return
        val files = dir.listFiles() ?: return
        val now = env.nowMillis()
        val currentBoot = env.bootCount(context)

        data class Survivor(
            val file: File,
            val vaultId: String,
            val size: Long,
            val lastModified: Long,
        )
        val survivors = ArrayList<Survivor>(files.size)

        for (file in files) {
            if (!file.isFile) continue
            val name = file.name
            if (name.endsWith(".tmp")) {
                file.delete()
                continue
            }
            val vaultId = parseVaultId(name)
            if (vaultId == null) {
                file.delete()
                continue
            }
            val header = readHeaderOnly(file)
            if (header == null) {
                file.delete()
                continue
            }
            val isProtected = vaultId in protectedVaultIds
            if (header.bootCount != currentBoot) {
                file.delete()
                continue
            }
            if (!isProtected && now - file.lastModified() > MAX_AGE_MS) {
                file.delete()
                continue
            }
            survivors += Survivor(file, vaultId, file.length(), file.lastModified())
        }

        var totalBytes = survivors.sumOf { it.size }
        if (totalBytes <= MAX_TOTAL_BYTES) return

        // Evict oldest-modified non-live vaults first until under budget.
        survivors.sortBy { it.lastModified }
        for (s in survivors) {
            if (totalBytes <= MAX_TOTAL_BYTES) break
            if (s.vaultId in protectedVaultIds) continue
            if (s.file.delete()) totalBytes -= s.size
        }
    }

    private fun deleteOtherGenerations(dir: File, vaultId: String, keepGeneration: Int) {
        val prefix = "$vaultId."
        val keepName = "$vaultId.$keepGeneration"
        dir.listFiles()?.forEach { file ->
            if (file.name.startsWith(prefix) && file.name != keepName) {
                file.delete()
            }
        }
    }

    private fun parseVaultId(fileName: String): String? {
        val dot = fileName.lastIndexOf('.')
        if (dot <= 0 || dot == fileName.lastIndex) return null
        val gen = fileName.substring(dot + 1).toIntOrNull() ?: return null
        if (gen <= 0) return null
        return fileName.substring(0, dot)
    }

    private fun encodeHeader(header: Header): ByteArray {
        val fpBytes = header.buildFingerprint.encodeToByteArray()
        val out = ByteArrayOutputStream(4 + 2 + 8 + 4 + 4 + fpBytes.size)
        DataOutputStream(out).use { d ->
            d.writeInt(MAGIC)
            d.writeShort(FORMAT_VERSION.toInt())
            d.writeLong(header.appVersionCode)
            d.writeInt(header.bootCount)
            d.writeInt(fpBytes.size)
            d.write(fpBytes)
        }
        return out.toByteArray()
    }

    private data class ParsedFile(
        val header: Header,
        val headerBytes: ByteArray,
        val iv: ByteArray,
        val ciphertext: ByteArray,
    )

    private fun parseHeaderAndBody(all: ByteArray): ParsedFile? {
        return try {
            val bais = ByteArrayInputStream(all)
            val d = DataInputStream(bais)
            if (d.readInt() != MAGIC) return null
            if (d.readShort() != FORMAT_VERSION) return null
            val versionCode = d.readLong()
            val bootCount = d.readInt()
            val fpLen = d.readInt()
            if (fpLen < 0 || fpLen > MAX_FINGERPRINT_BYTES) return null
            val fpBytes = ByteArray(fpLen)
            d.readFully(fpBytes)
            val headerLen = all.size - bais.available()
            val ivLen = d.readUnsignedByte()
            if (ivLen <= 0 || ivLen > MAX_IV_BYTES) return null
            val iv = ByteArray(ivLen)
            d.readFully(iv)
            val remaining = bais.available()
            if (remaining <= 0) return null
            val ciphertext = ByteArray(remaining)
            d.readFully(ciphertext)
            ParsedFile(
                header = Header(versionCode, bootCount, fpBytes.decodeToString()),
                headerBytes = all.copyOfRange(0, headerLen),
                iv = iv,
                ciphertext = ciphertext,
            )
        } catch (_: EOFException) {
            null
        } catch (_: IOException) {
            null
        }
    }

    private fun readHeaderOnly(file: File): Header? {
        return try {
            DataInputStream(file.inputStream().buffered()).use { d ->
                if (d.readInt() != MAGIC) return null
                if (d.readShort() != FORMAT_VERSION) return null
                val versionCode = d.readLong()
                val bootCount = d.readInt()
                val fpLen = d.readInt()
                if (fpLen < 0 || fpLen > MAX_FINGERPRINT_BYTES) return null
                val fpBytes = ByteArray(fpLen)
                d.readFully(fpBytes)
                Header(versionCode, bootCount, fpBytes.decodeToString())
            }
        } catch (_: IOException) {
            null
        }
    }

    private fun encodeEntries(entries: Map<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { d ->
            d.writeInt(entries.size)
            for ((k, v) in entries) {
                val kb = k.encodeToByteArray()
                d.writeInt(kb.size)
                d.write(kb)
                d.writeInt(v.size)
                d.write(v)
            }
        }
        return out.toByteArray()
    }

    private fun decodeEntries(bytes: ByteArray): Map<String, ByteArray> {
        val bais = ByteArrayInputStream(bytes)
        val d = DataInputStream(bais)
        val count = d.readInt()
        if (count < 0 || count > bytes.size) throw IOException("Invalid entry count: $count")
        val out = HashMap<String, ByteArray>(count)
        repeat(count) {
            val kLen = d.readInt()
            if (kLen < 0 || kLen > bais.available()) throw IOException("Invalid key length: $kLen")
            val kb = ByteArray(kLen)
            d.readFully(kb)
            val vLen = d.readInt()
            if (vLen < 0 || vLen > bais.available())
                throw IOException("Invalid value length: $vLen")
            val vb = ByteArray(vLen)
            d.readFully(vb)
            out[kb.decodeToString()] = vb
        }
        return out
    }

    private fun getOrCreateKeystoreKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing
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

    private fun readBootCount(context: Context): Int =
        try {
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
        } catch (_: Exception) {
            -1
        }

    @Suppress("DEPRECATION") // versionCode is the only option below API 28
    internal fun readAppVersion(context: Context): Long =
        try {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
        } catch (_: android.content.pm.PackageManager.NameNotFoundException) {
            0L
        }

    private fun findActivity(context: Context): Activity? {
        var current: Context? = context
        while (current is ContextWrapper) {
            if (current is Activity) return current
            current = current.baseContext
        }
        return current as? Activity
    }
}
