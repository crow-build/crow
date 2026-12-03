package crow.store

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.DigestInputStream
import java.security.DigestOutputStream
import java.security.MessageDigest

/** Category of an entry stored inside a [StoreArchive]. */
public enum class ArchiveEntryKind {
    /** Key-value and collection snapshot exported from a [ReactiveStore]. */
    Store,

    /** Ordered event snapshot exported from an [AppendOnlyLog]. */
    Log,

    /** Arbitrary UTF-8 text or binary blob (for example markdown memory files). */
    Blob,
}

/** Integrity and sizing metadata for a single verified entry inside a [StoreArchive]. */
public data class ArchiveEntryInfo(
    public val kind: ArchiveEntryKind,
    public val name: String,
    public val payloadSizeBytes: Int,
    public val sha256Hex: String,
)

/**
 * Header metadata describing a [StoreArchive].
 *
 * [excludedSecretNames] records **only** the names of secrets intentionally omitted from the
 * archive—never [SecretStore] values—so an app importing the archive knows which credentials the
 * user must re-enter into its local [SecretStore].
 */
public data class StoreArchiveManifest(
    public val formatVersion: Int,
    public val createdAtMillis: Long,
    public val appId: String? = null,
    public val metadata: Map<String, String> = emptyMap(),
    public val excludedSecretNames: List<String> = emptyList(),
    public val entries: List<ArchiveEntryInfo> = emptyList(),
)

/** Snapshot of an [AppendOnlyLog] stored inside a [StoreArchive]. */
public data class ArchivedLog(
    public val lastSequence: Long,
    public val entries: List<LogEntry>,
)

/** Exception thrown when writing, parsing, verifying, or restoring a [StoreArchive] fails. */
public class StoreArchiveException(message: String, cause: Throwable? = null) :
    IOException(message, cause)

/**
 * Builder DSL for assembling a versioned, SHA-256-verified [StoreArchive].
 *
 * Secrets are kept strictly separate by construction: [StoreArchiveWriter] never accepts
 * [SecretStore] values, only secret key names via [recordExcludedSecrets].
 */
public class StoreArchiveWriter internal constructor() {
    internal class StagedEntry(
        val kind: ArchiveEntryKind,
        val name: String,
        val payload: ByteArray,
    )

    internal val stagedEntries = ArrayList<StagedEntry>()
    internal val excludedSecrets = LinkedHashSet<String>()
    private val seenKeys = HashSet<Pair<ArchiveEntryKind, String>>()

    /**
     * Snapshots all key-value entries and collections currently in [store] under [name].
     *
     * Flushes pending background writes before snapshotting so the export reflects committed state.
     */
    public fun addStore(name: String, store: ReactiveStore) {
        store.flushDisk()
        addStoreEntries(name, store.exportRawSnapshot())
    }

    /** Adds raw key-value [entries] as a named store section [name]. */
    public fun addStoreEntries(name: String, entries: Map<String, String>) {
        validateArchiveName(name, isBlobPath = false)
        registerUnique(ArchiveEntryKind.Store, name)
        stagedEntries.add(StagedEntry(ArchiveEntryKind.Store, name, encodeStorePayload(entries)))
    }

    /** Snapshots [log]'s high-water sequence and all committed entries under [name]. */
    public fun addLog(name: String, log: AppendOnlyLog) {
        validateArchiveName(name, isBlobPath = false)
        registerUnique(ArchiveEntryKind.Log, name)
        log.flush()
        val lastSeq = log.lastSequence()
        val entries = log.readFrom(afterSeq = 0L)
        val effectiveLast = maxOf(lastSeq, entries.lastOrNull()?.sequence ?: 0L)
        stagedEntries.add(
            StagedEntry(ArchiveEntryKind.Log, name, encodeLogPayload(effectiveLast, entries))
        )
    }

    /** Adds a binary blob at safe relative [path] (no `..`, leading `/`, `\`, or control chars). */
    public fun addBlob(path: String, bytes: ByteArray) {
        validateArchiveName(path, isBlobPath = true)
        registerUnique(ArchiveEntryKind.Blob, path)
        stagedEntries.add(StagedEntry(ArchiveEntryKind.Blob, path, bytes.copyOf()))
    }

    /** Adds a UTF-8 text document at safe relative [path]. */
    public fun addText(path: String, text: String) {
        addBlob(path, text.toByteArray(StandardCharsets.UTF_8))
    }

    /**
     * Records secret key [names] that exist in the app's [SecretStore] and are intentionally
     * excluded from the archive. Never pass secret values here.
     */
    public fun recordExcludedSecrets(names: Collection<String>) {
        for (name in names) {
            require(name.isNotBlank()) { "Excluded secret name must not be blank" }
            excludedSecrets.add(name)
        }
    }

    private fun registerUnique(kind: ArchiveEntryKind, name: String) {
        val key = kind to name
        require(seenKeys.add(key)) { "Duplicate archive entry ($kind, '$name')" }
    }
}

/**
 * A fully verified, single-file archive of Crow stores, append-only logs, and auxiliary files.
 *
 * Binary layout (`CROWARCH` v1):
 * - 16-byte header (`"CROWARCH"`, format version `1`, flags `0`)
 * - Length-prefixed manifest frame + 32-byte SHA-256 digest
 * - `N` length-prefixed entry frames (`Store`, `Log`, `Blob`), each followed by its own 32-byte
 *   SHA-256 digest covering kind, name, length, and payload
 * - 40-byte footer: 32-byte whole-archive SHA-256 digest covering all preceding bytes + `"ARCHEND1"`
 *
 * Secrets from [SecretStore] are never embedded; only optional secret key names appear in
 * [manifest].
 */
public class StoreArchive
internal constructor(
    /** Verified manifest metadata and entry inventory. */
    public val manifest: StoreArchiveManifest,
    /** Lowercase hex SHA-256 digest of the entire archive payload before the footer. */
    public val archiveSha256Hex: String,
    private val stores: Map<String, Map<String, String>>,
    private val logs: Map<String, ArchivedLog>,
    private val blobs: Map<String, ByteArray>,
) {
    /** Names of all [ArchiveEntryKind.Store] sections present in this archive. */
    public fun storeNames(): Set<String> = stores.keys.toSet()

    /** Names of all [ArchiveEntryKind.Log] sections present in this archive. */
    public fun logNames(): Set<String> = logs.keys.toSet()

    /** Relative paths of all [ArchiveEntryKind.Blob] entries present in this archive. */
    public fun blobPaths(): Set<String> = blobs.keys.toSet()

    /** Returns a copy of the raw key-value entries for store [name], or `null` if absent. */
    public fun readStoreEntries(name: String): Map<String, String>? =
        stores[name]?.let { LinkedHashMap(it) }

    /** Returns the archived log snapshot for [name], or `null` if absent. */
    public fun readLogEntries(name: String): ArchivedLog? = logs[name]

    /** Returns a defensive copy of the raw bytes at blob [path], or `null` if absent. */
    public fun readBlob(path: String): ByteArray? = blobs[path]?.copyOf()

    /** Returns the UTF-8 text at blob [path], or `null` if absent. */
    public fun readText(path: String): String? =
        blobs[path]?.let { String(it, StandardCharsets.UTF_8) }

    /**
     * Atomically imports the named store section [name] into [target], replacing its keys and
     * collections and updating live signals.
     *
     * Returns `true` if [name] existed and was restored, or `false` if absent from this archive.
     *
     * @throws StoreArchiveException if the archived schema version is newer than [target]'s.
     */
    public fun restoreStore(name: String, target: ReactiveStore): Boolean {
        val entries = stores[name] ?: return false
        target.importRawSnapshot(entries)
        return true
    }

    /**
     * Atomically imports the named log section [name] into [target], preserving exact sequence
     * numbers, timestamps, and payloads.
     *
     * Returns `true` if [name] existed and was restored, or `false` if absent from this archive.
     */
    public fun restoreLog(name: String, target: AppendOnlyLog): Boolean {
        val archived = logs[name] ?: return false
        target.restore(archived.entries, archived.lastSequence)
        return true
    }

    public companion object {
        /** Current binary format version emitted by [write]. */
        public const val CURRENT_FORMAT_VERSION: Int = 1

        /** Default maximum total archive size permitted when reading untrusted archives (128 MiB). */
        public const val DEFAULT_MAX_ARCHIVE_BYTES: Int = 128 * 1024 * 1024

        private val HEADER_MAGIC: ByteArray = "CROWARCH".toByteArray(StandardCharsets.US_ASCII)
        private val FOOTER_MAGIC: ByteArray = "ARCHEND1".toByteArray(StandardCharsets.US_ASCII)
        private const val FLAGS_NONE: Int = 0
        private const val KIND_STORE: Byte = 1
        private const val KIND_LOG: Byte = 2
        private const val KIND_BLOB: Byte = 3
        private const val SHA256_BYTES: Int = 32
        private const val MAX_MANIFEST_BYTES: Int = 4 * 1024 * 1024

        /** Builds and writes a new checksummed archive to [output]. */
        public fun write(
            output: OutputStream,
            appId: String? = null,
            createdAtMillis: Long = System.currentTimeMillis(),
            metadata: Map<String, String> = emptyMap(),
            block: StoreArchiveWriter.() -> Unit,
        ): StoreArchiveManifest {
            val writer = StoreArchiveWriter().apply(block)
            val excludedList = writer.excludedSecrets.toList()
            val manifestBytes =
                encodeManifestPayload(
                    createdAtMillis = createdAtMillis,
                    appId = appId,
                    metadata = metadata,
                    excludedSecretNames = excludedList,
                    entryCount = writer.stagedEntries.size,
                )
            val manifestSha = sha256(manifestBytes)

            val archiveDigest = MessageDigest.getInstance("SHA-256")
            val digestOut = DigestOutputStream(output, archiveDigest)
            val dos = DataOutputStream(digestOut)

            // Header (16 bytes).
            dos.write(HEADER_MAGIC)
            dos.writeInt(CURRENT_FORMAT_VERSION)
            dos.writeInt(FLAGS_NONE)

            // Manifest frame.
            dos.writeInt(manifestBytes.size)
            dos.write(manifestBytes)
            dos.write(manifestSha)

            // Entries.
            val entryInfos = ArrayList<ArchiveEntryInfo>(writer.stagedEntries.size)
            for (staged in writer.stagedEntries) {
                val kindByte = kindToByte(staged.kind)
                val nameBytes = staged.name.toByteArray(StandardCharsets.UTF_8)
                val entryDigest = MessageDigest.getInstance("SHA-256")
                val entryHeader = ByteArrayOutputStream(1 + 4 + nameBytes.size + 4)
                DataOutputStream(entryHeader).use { eh ->
                    eh.writeByte(kindByte.toInt())
                    eh.writeInt(nameBytes.size)
                    eh.write(nameBytes)
                    eh.writeInt(staged.payload.size)
                }
                val entryHeaderBytes = entryHeader.toByteArray()
                entryDigest.update(entryHeaderBytes)
                entryDigest.update(staged.payload)
                val entrySha = entryDigest.digest()

                dos.write(entryHeaderBytes)
                dos.write(staged.payload)
                dos.write(entrySha)

                entryInfos.add(
                    ArchiveEntryInfo(
                        kind = staged.kind,
                        name = staged.name,
                        payloadSizeBytes = staged.payload.size,
                        sha256Hex = toHex(entrySha),
                    )
                )
            }
            dos.flush()

            // Footer: whole-archive SHA-256 + trailer magic (outside the running archive digest).
            val archiveSha = archiveDigest.digest()
            output.write(archiveSha)
            output.write(FOOTER_MAGIC)
            output.flush()

            return StoreArchiveManifest(
                formatVersion = CURRENT_FORMAT_VERSION,
                createdAtMillis = createdAtMillis,
                appId = appId,
                metadata = LinkedHashMap(metadata),
                excludedSecretNames = excludedList,
                entries = entryInfos,
            )
        }

        /** Builds and atomically writes an archive to [file] (`tmp + fsync + atomic move`). */
        public fun writeToFile(
            file: File,
            appId: String? = null,
            createdAtMillis: Long = System.currentTimeMillis(),
            metadata: Map<String, String> = emptyMap(),
            block: StoreArchiveWriter.() -> Unit,
        ): StoreArchiveManifest {
            val parent = file.parentFile
            if (parent != null && !parent.exists()) parent.mkdirs()
            val tmp = File(parent ?: File("."), "${file.name}.tmp")
            val manifest: StoreArchiveManifest
            try {
                FileOutputStream(tmp).use { fos ->
                    manifest =
                        write(
                            output = fos,
                            appId = appId,
                            createdAtMillis = createdAtMillis,
                            metadata = metadata,
                            block = block,
                        )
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
                runCatching { tmp.delete() }
                throw t
            }
            return manifest
        }

        /** Builds an archive into a [ByteArray]. */
        public fun writeToBytes(
            appId: String? = null,
            createdAtMillis: Long = System.currentTimeMillis(),
            metadata: Map<String, String> = emptyMap(),
            block: StoreArchiveWriter.() -> Unit,
        ): ByteArray {
            val baos = ByteArrayOutputStream()
            write(baos, appId, createdAtMillis, metadata, block)
            return baos.toByteArray()
        }

        /**
         * Reads and fully verifies an archive from [input], checking header magic, format version,
         * manifest SHA-256, every entry's path safety and SHA-256, whole-archive SHA-256, trailer
         * magic, and exact EOF.
         *
         * @throws StoreArchiveException on any truncation, corruption, unknown version, unsafe
         *   path, duplicate entry, or size-limit violation.
         */
        public fun read(
            input: InputStream,
            maxBytes: Int = DEFAULT_MAX_ARCHIVE_BYTES,
        ): StoreArchive {
            require(maxBytes > 0) { "maxBytes must be > 0 (got $maxBytes)" }
            val bounded = BoundedInputStream(input, maxBytes)
            val archiveDigest = MessageDigest.getInstance("SHA-256")
            val digestIn = DigestInputStream(bounded, archiveDigest)
            val dis = DataInputStream(digestIn)

            try {
                val magic = readExactBytes(dis, HEADER_MAGIC.size, "archive header magic")
                if (!magic.contentEquals(HEADER_MAGIC)) {
                    throw StoreArchiveException("Unrecognized archive magic header")
                }
                val version = dis.readInt()
                if (version != CURRENT_FORMAT_VERSION) {
                    throw StoreArchiveException(
                        "Unsupported archive format version $version (expected $CURRENT_FORMAT_VERSION)"
                    )
                }
                val flags = dis.readInt()
                if (flags != FLAGS_NONE) {
                    throw StoreArchiveException("Unsupported archive flags: 0x${flags.toString(16)}")
                }

                // Manifest frame.
                val manifestLen = dis.readInt()
                if (manifestLen <= 0 || manifestLen > minOf(MAX_MANIFEST_BYTES, maxBytes)) {
                    throw StoreArchiveException("Invalid archive manifest length: $manifestLen")
                }
                val manifestBytes = readExactBytes(dis, manifestLen, "archive manifest")
                val expectedManifestSha = readExactBytes(dis, SHA256_BYTES, "manifest SHA-256")
                if (!sha256(manifestBytes).contentEquals(expectedManifestSha)) {
                    throw StoreArchiveException("Archive manifest SHA-256 verification failed")
                }
                val parsedManifest = decodeManifestPayload(manifestBytes)

                // Entries.
                val stores = LinkedHashMap<String, Map<String, String>>()
                val logs = LinkedHashMap<String, ArchivedLog>()
                val blobs = LinkedHashMap<String, ByteArray>()
                val entryInfos = ArrayList<ArchiveEntryInfo>(parsedManifest.entryCount)
                val seen = HashSet<Pair<ArchiveEntryKind, String>>()

                repeat(parsedManifest.entryCount) { idx ->
                    val kindByte = dis.readByte()
                    val kind =
                        byteToKind(kindByte)
                            ?: throw StoreArchiveException(
                                "Unknown archive entry kind $kindByte at entry #$idx"
                            )
                    val nameLen = dis.readInt()
                    if (nameLen <= 0 || nameLen > 2048) {
                        throw StoreArchiveException(
                            "Invalid archive entry name length $nameLen at entry #$idx"
                        )
                    }
                    val nameBytes = readExactBytes(dis, nameLen, "entry #$idx name")
                    val name = String(nameBytes, StandardCharsets.UTF_8)
                    try {
                        validateArchiveName(name, isBlobPath = kind == ArchiveEntryKind.Blob)
                    } catch (e: IllegalArgumentException) {
                        throw StoreArchiveException("Unsafe archive entry name '$name': ${e.message}", e)
                    }
                    if (!seen.add(kind to name)) {
                        throw StoreArchiveException("Duplicate archive entry ($kind, '$name')")
                    }

                    val payloadLen = dis.readInt()
                    if (payloadLen < 0 || payloadLen > bounded.remaining()) {
                        throw StoreArchiveException(
                            "Invalid archive entry payload length $payloadLen for '$name'"
                        )
                    }
                    val payloadBytes = readExactBytes(dis, payloadLen, "entry '$name' payload")
                    val expectedEntrySha = readExactBytes(dis, SHA256_BYTES, "entry '$name' SHA-256")

                    val entryDigest = MessageDigest.getInstance("SHA-256")
                    val headerBuf = ByteArrayOutputStream(1 + 4 + nameBytes.size + 4)
                    DataOutputStream(headerBuf).use { eh ->
                        eh.writeByte(kindByte.toInt())
                        eh.writeInt(nameBytes.size)
                        eh.write(nameBytes)
                        eh.writeInt(payloadBytes.size)
                    }
                    entryDigest.update(headerBuf.toByteArray())
                    entryDigest.update(payloadBytes)
                    val actualEntrySha = entryDigest.digest()
                    if (!actualEntrySha.contentEquals(expectedEntrySha)) {
                        throw StoreArchiveException(
                            "SHA-256 verification failed for archive entry ($kind, '$name')"
                        )
                    }

                    when (kind) {
                        ArchiveEntryKind.Store -> stores[name] = decodeStorePayload(payloadBytes, name)
                        ArchiveEntryKind.Log -> logs[name] = decodeLogPayload(payloadBytes, name)
                        ArchiveEntryKind.Blob -> blobs[name] = payloadBytes
                    }
                    entryInfos.add(
                        ArchiveEntryInfo(
                            kind = kind,
                            name = name,
                            payloadSizeBytes = payloadBytes.size,
                            sha256Hex = toHex(actualEntrySha),
                        )
                    )
                }

                // Footer is outside the running archive digest.
                digestIn.on(false)
                val computedArchiveSha = archiveDigest.digest()
                val storedArchiveSha = readExactBytes(dis, SHA256_BYTES, "archive SHA-256 footer")
                if (!computedArchiveSha.contentEquals(storedArchiveSha)) {
                    throw StoreArchiveException("Whole-archive SHA-256 verification failed")
                }
                val footerMagic = readExactBytes(dis, FOOTER_MAGIC.size, "archive trailer magic")
                if (!footerMagic.contentEquals(FOOTER_MAGIC)) {
                    throw StoreArchiveException("Invalid archive trailer magic")
                }
                if (bounded.read() != -1) {
                    throw StoreArchiveException("Unexpected trailing bytes after archive footer")
                }

                val manifest =
                    StoreArchiveManifest(
                        formatVersion = version,
                        createdAtMillis = parsedManifest.createdAtMillis,
                        appId = parsedManifest.appId,
                        metadata = parsedManifest.metadata,
                        excludedSecretNames = parsedManifest.excludedSecretNames,
                        entries = entryInfos,
                    )
                return StoreArchive(
                    manifest = manifest,
                    archiveSha256Hex = toHex(computedArchiveSha),
                    stores = stores,
                    logs = logs,
                    blobs = blobs,
                )
            } catch (e: StoreArchiveException) {
                throw e
            } catch (e: EOFException) {
                throw StoreArchiveException("Truncated archive: unexpected end of input", e)
            } catch (e: IOException) {
                throw StoreArchiveException("Failed to read archive: ${e.message}", e)
            }
        }

        /** Reads and verifies an archive from [file]. */
        public fun readFromFile(
            file: File,
            maxBytes: Int = DEFAULT_MAX_ARCHIVE_BYTES,
        ): StoreArchive {
            if (!file.isFile) {
                throw StoreArchiveException("Archive file does not exist: ${file.name}")
            }
            if (file.length() > maxBytes.toLong()) {
                throw StoreArchiveException(
                    "Archive file '${file.name}' (${file.length()} bytes) exceeds maxBytes ($maxBytes)"
                )
            }
            return FileInputStream(file).use { fis -> read(fis, maxBytes) }
        }

        /** Reads and verifies an archive from [bytes]. */
        public fun readFromBytes(
            bytes: ByteArray,
            maxBytes: Int = DEFAULT_MAX_ARCHIVE_BYTES,
        ): StoreArchive {
            if (bytes.size > maxBytes) {
                throw StoreArchiveException(
                    "Archive size (${bytes.size} bytes) exceeds maxBytes ($maxBytes)"
                )
            }
            return ByteArrayInputStream(bytes).use { bais -> read(bais, maxBytes) }
        }

        private class RawManifest(
            val createdAtMillis: Long,
            val appId: String?,
            val metadata: Map<String, String>,
            val excludedSecretNames: List<String>,
            val entryCount: Int,
        )

        private fun encodeManifestPayload(
            createdAtMillis: Long,
            appId: String?,
            metadata: Map<String, String>,
            excludedSecretNames: List<String>,
            entryCount: Int,
        ): ByteArray {
            val baos = ByteArrayOutputStream()
            DataOutputStream(baos).use { dos ->
                dos.writeLong(createdAtMillis)
                if (appId == null) {
                    dos.writeByte(0)
                } else {
                    dos.writeByte(1)
                    writeUtf8String(dos, appId)
                }
                dos.writeInt(metadata.size)
                for ((k, v) in metadata) {
                    writeUtf8String(dos, k)
                    writeUtf8String(dos, v)
                }
                dos.writeInt(excludedSecretNames.size)
                for (name in excludedSecretNames) {
                    writeUtf8String(dos, name)
                }
                dos.writeInt(entryCount)
            }
            return baos.toByteArray()
        }

        private fun decodeManifestPayload(bytes: ByteArray): RawManifest {
            val bais = ByteArrayInputStream(bytes)
            val dis = DataInputStream(bais)
            val createdAt = dis.readLong()
            val hasAppId = dis.readByte().toInt()
            val appId =
                when (hasAppId) {
                    0 -> null
                    1 -> readUtf8String(dis, bais.available(), "manifest appId")
                    else -> throw StoreArchiveException("Invalid appId flag ($hasAppId) in manifest")
                }
            val metaCount = dis.readInt()
            if (metaCount < 0 || metaCount > 10_000) {
                throw StoreArchiveException("Invalid metadata count ($metaCount) in manifest")
            }
            val meta = LinkedHashMap<String, String>(metaCount)
            repeat(metaCount) {
                val k = readUtf8String(dis, bais.available(), "manifest metadata key")
                val v = readUtf8String(dis, bais.available(), "manifest metadata value")
                meta[k] = v
            }
            val secretCount = dis.readInt()
            if (secretCount < 0 || secretCount > 10_000) {
                throw StoreArchiveException(
                    "Invalid excludedSecretNames count ($secretCount) in manifest"
                )
            }
            val secrets = ArrayList<String>(secretCount)
            repeat(secretCount) {
                secrets.add(readUtf8String(dis, bais.available(), "manifest excluded secret name"))
            }
            val entryCount = dis.readInt()
            if (entryCount < 0 || entryCount > 1_000_000) {
                throw StoreArchiveException("Invalid entry count ($entryCount) in manifest")
            }
            if (bais.available() != 0) {
                throw StoreArchiveException("Unexpected trailing bytes in archive manifest")
            }
            return RawManifest(createdAt, appId, meta, secrets, entryCount)
        }

        private fun decodeStorePayload(bytes: ByteArray, storeName: String): Map<String, String> {
            val bais = ByteArrayInputStream(bytes)
            val dis = DataInputStream(bais)
            val count = dis.readInt()
            if (count < 0 || count > bytes.size) {
                throw StoreArchiveException("Invalid key count ($count) in store '$storeName'")
            }
            val out = LinkedHashMap<String, String>(count)
            repeat(count) {
                val k = readUtf8String(dis, bais.available(), "store '$storeName' key")
                val v = readUtf8String(dis, bais.available(), "store '$storeName' value")
                out[k] = v
            }
            if (bais.available() != 0) {
                throw StoreArchiveException("Trailing bytes in store '$storeName' payload")
            }
            return out
        }

        private fun decodeLogPayload(bytes: ByteArray, logName: String): ArchivedLog {
            val bais = ByteArrayInputStream(bytes)
            val dis = DataInputStream(bais)
            val lastSeq = dis.readLong()
            if (lastSeq < 0L) {
                throw StoreArchiveException("Invalid lastSequence ($lastSeq) in log '$logName'")
            }
            val count = dis.readInt()
            if (count < 0 || count > bytes.size) {
                throw StoreArchiveException("Invalid record count ($count) in log '$logName'")
            }
            val entries = ArrayList<LogEntry>(count)
            var prevSeq = 0L
            repeat(count) {
                val seq = dis.readLong()
                if (seq < 1L || seq <= prevSeq) {
                    throw StoreArchiveException(
                        "Non-monotonic sequence $seq (after $prevSeq) in archived log '$logName'"
                    )
                }
                val ts = dis.readLong()
                val len = dis.readInt()
                if (len < 0 || len > bais.available()) {
                    throw StoreArchiveException("Invalid entry payload length $len in log '$logName'")
                }
                val data = readExactBytes(dis, len, "log '$logName' entry $seq")
                entries.add(LogEntry(seq, ts, data))
                prevSeq = seq
            }
            if (entries.isNotEmpty() && lastSeq != prevSeq) {
                throw StoreArchiveException(
                    "Archived log '$logName' lastSequence ($lastSeq) does not match last entry ($prevSeq)"
                )
            }
            if (bais.available() != 0) {
                throw StoreArchiveException("Trailing bytes in log '$logName' payload")
            }
            return ArchivedLog(lastSequence = lastSeq, entries = entries)
        }

        private fun kindToByte(kind: ArchiveEntryKind): Byte =
            when (kind) {
                ArchiveEntryKind.Store -> KIND_STORE
                ArchiveEntryKind.Log -> KIND_LOG
                ArchiveEntryKind.Blob -> KIND_BLOB
            }

        private fun byteToKind(b: Byte): ArchiveEntryKind? =
            when (b) {
                KIND_STORE -> ArchiveEntryKind.Store
                KIND_LOG -> ArchiveEntryKind.Log
                KIND_BLOB -> ArchiveEntryKind.Blob
                else -> null
            }

        private fun readUtf8String(dis: DataInputStream, maxRemaining: Int, label: String): String {
            val len = dis.readInt()
            if (len < 0 || len > maxRemaining) {
                throw StoreArchiveException("Invalid string length $len while reading $label")
            }
            val buf = readExactBytes(dis, len, label)
            return String(buf, StandardCharsets.UTF_8)
        }

        private fun readExactBytes(dis: DataInputStream, length: Int, label: String): ByteArray {
            val buf = ByteArray(length)
            try {
                dis.readFully(buf)
            } catch (e: EOFException) {
                throw StoreArchiveException("Truncated archive while reading $label", e)
            }
            return buf
        }

        private fun sha256(bytes: ByteArray): ByteArray =
            MessageDigest.getInstance("SHA-256").digest(bytes)

        private fun toHex(bytes: ByteArray): String =
            buildString(bytes.size * 2) {
                val digits = "0123456789abcdef"
                for (b in bytes) {
                    val v = b.toInt() and 0xFF
                    append(digits[v ushr 4])
                    append(digits[v and 0x0F])
                }
            }
    }
}

private class BoundedInputStream(
    private val delegate: InputStream,
    private val limit: Int,
) : InputStream() {
    private var readSoFar: Long = 0L

    fun remaining(): Int = (limit.toLong() - readSoFar).coerceAtLeast(0L).toInt()

    override fun read(): Int {
        val b = delegate.read()
        if (b >= 0) {
            readSoFar++
            if (readSoFar > limit.toLong()) {
                throw StoreArchiveException("Archive exceeds maximum permitted size of $limit bytes")
            }
        }
        return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        val n = delegate.read(b, off, len)
        if (n > 0) {
            readSoFar += n.toLong()
            if (readSoFar > limit.toLong()) {
                throw StoreArchiveException("Archive exceeds maximum permitted size of $limit bytes")
            }
        }
        return n
    }
}

private fun writeUtf8String(dos: DataOutputStream, text: String) {
    val utf8 = text.toByteArray(StandardCharsets.UTF_8)
    dos.writeInt(utf8.size)
    dos.write(utf8)
}

private fun encodeStorePayload(entries: Map<String, String>): ByteArray {
    val baos = ByteArrayOutputStream()
    DataOutputStream(baos).use { dos ->
        dos.writeInt(entries.size)
        for ((k, v) in entries) {
            writeUtf8String(dos, k)
            writeUtf8String(dos, v)
        }
    }
    return baos.toByteArray()
}

private fun encodeLogPayload(lastSequence: Long, entries: List<LogEntry>): ByteArray {
    val baos = ByteArrayOutputStream()
    DataOutputStream(baos).use { dos ->
        dos.writeLong(lastSequence)
        dos.writeInt(entries.size)
        for (entry in entries) {
            dos.writeLong(entry.sequence)
            dos.writeLong(entry.timestampMillis)
            val raw = entry.rawBytesUnsafe()
            dos.writeInt(raw.size)
            dos.write(raw)
        }
    }
    return baos.toByteArray()
}

internal fun validateArchiveName(name: String, isBlobPath: Boolean) {
    require(name.isNotEmpty() && name.isNotBlank()) { "Archive entry name must not be blank" }
    require(name.length <= 512) { "Archive entry name exceeds 512 characters" }
    require(!name.startsWith("/") && !name.endsWith("/")) {
        "Archive entry name '$name' must be relative without leading or trailing '/'"
    }
    require('\\' !in name) { "Archive entry name '$name' must not contain backslashes" }
    for (ch in name) {
        require(ch.code >= 0x20 && ch.code != 0x7F) {
            "Archive entry name '$name' must not contain control characters"
        }
    }
    val segments = name.split('/')
    for ((idx, seg) in segments.withIndex()) {
        require(seg.isNotEmpty()) { "Archive entry name '$name' contains an empty path segment" }
        require(seg != "." && seg != "..") {
            "Archive entry name '$name' must not contain path traversal segments ('.' or '..')"
        }
        if (isBlobPath && idx == 0 && ':' in seg) {
            throw IllegalArgumentException(
                "Archive blob path '$name' must not contain a drive-letter prefix"
            )
        }
    }
}
