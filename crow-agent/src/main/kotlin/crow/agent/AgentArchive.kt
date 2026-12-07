package crow.agent

import crow.agent.AgentJsonCodec.bool
import crow.agent.AgentJsonCodec.num
import crow.agent.AgentJsonCodec.obj
import crow.agent.AgentJsonCodec.parseObject
import crow.agent.AgentJsonCodec.reqArray
import crow.agent.AgentJsonCodec.reqBool
import crow.agent.AgentJsonCodec.reqLong
import crow.agent.AgentJsonCodec.reqString
import crow.agent.AgentJsonCodec.str
import crow.schema.JsonValue
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest

/** Metadata header stored inside an [AgentArchive] bundle (`RAVEN.md` §7, §10 R2). */
public data class AgentArchiveManifest(
    /** Archive format version (`1`). */
    val formatVersion: Int,
    /** Identifier of the exported agent. */
    val agentId: String,
    /** Epoch timestamp in milliseconds when the archive was written. */
    val createdAtMillis: Long,
    /** Always `true`: vault secrets are strictly excluded from portable archives. */
    val secretsExcluded: Boolean,
    /** Relative paths and SHA-256 hex digests of every bundled file. */
    val files: Map<String, String>,
)

/**
 * Backup-ready portable archive format for an agent's durable state (`RAVEN.md` §7, §10 R2).
 *
 * Bundles the event log, inbox files, and any workspace/memory files inside a single SHA-256
 * verified binary container (`"CARA"`, version 1) while explicitly excluding vault secrets and
 * rejecting path-traversal or tampered entries on import.
 */
public object AgentArchive {
    private val MAGIC = byteArrayOf('C'.code.toByte(), 'A'.code.toByte(), 'R'.code.toByte(), 'A'.code.toByte())
    private const val FORMAT_VERSION = 1

    /**
     * Exports every regular file under [sourceDir] into [archiveFile], excluding any relative path
     * matching [excludeRelativePaths] (such as secret key stores) and optionally asserting that no
     * secret value in [forbiddenSecretValues] appears anywhere in the exported payload.
     */
    public fun export(
        agentId: String,
        sourceDir: File,
        archiveFile: File,
        clock: AgentClock = SystemAgentClock,
        excludeRelativePaths: Set<String> = DEFAULT_EXCLUDED_PATHS,
        forbiddenSecretValues: Collection<String> = emptyList(),
    ): AgentArchiveManifest {
        require(agentId.isNotBlank()) { "agentId must not be blank" }
        require(sourceDir.isDirectory) { "sourceDir must be an existing directory: $sourceDir" }

        val entries = LinkedHashMap<String, ByteArray>()
        val digests = LinkedHashMap<String, String>()
        val rootPath = sourceDir.canonicalFile.toPath()

        val collected =
            sourceDir
                .walkTopDown()
                .filter { it.isFile }
                .sortedBy { it.canonicalFile.toPath().toString() }
                .toList()

        for (file in collected) {
            val canonicalFile = file.canonicalFile.toPath()
            require(canonicalFile.startsWith(rootPath)) {
                "Refusing to export symlink outside sourceDir: '${file.path}'"
            }
            val rel = rootPath.relativize(canonicalFile).toString().replace('\\', '/')
            if (isExcluded(rel, excludeRelativePaths)) continue
            val bytes = file.readBytes()
            if (forbiddenSecretValues.isNotEmpty()) {
                val asText = bytes.toString(Charsets.UTF_8)
                for (secret in forbiddenSecretValues) {
                    if (secret.length >= 4 && asText.contains(secret)) {
                        throw IllegalStateException(
                            "Refusing to export archive: secret material detected in '$rel'"
                        )
                    }
                }
            }
            entries[rel] = bytes
            digests[rel] = sha256Hex(bytes)
        }

        val manifest =
            AgentArchiveManifest(
                formatVersion = FORMAT_VERSION,
                agentId = agentId,
                createdAtMillis = clock.nowMillis(),
                secretsExcluded = true,
                files = digests,
            )
        val manifestBytes = encodeManifest(manifest).toByteArray(Charsets.UTF_8)

        archiveFile.parentFile?.mkdirs()
        val tmp = File(archiveFile.parentFile, "${archiveFile.name}.tmp")
        DataOutputStream(BufferedOutputStream(FileOutputStream(tmp))).use { out ->
            out.write(MAGIC)
            out.writeInt(FORMAT_VERSION)
            out.writeInt(manifestBytes.size)
            out.write(manifestBytes)
            out.writeInt(entries.size)
            for ((rel, bytes) in entries) {
                val pathBytes = rel.toByteArray(Charsets.UTF_8)
                out.writeInt(pathBytes.size)
                out.write(pathBytes)
                out.writeInt(bytes.size)
                out.write(bytes)
            }
            out.flush()
        }
        if (!tmp.renameTo(archiveFile)) {
            tmp.copyTo(archiveFile, overwrite = true)
            tmp.delete()
        }
        return manifest
    }

    /**
     * Reads, verifies SHA-256 digests, and extracts [archiveFile] into [targetDir], returning its
     * verified [AgentArchiveManifest]. Fails without leaving partial files if any digest or path
     * check fails.
     */
    public fun import(
        archiveFile: File,
        targetDir: File,
    ): AgentArchiveManifest {
        require(archiveFile.isFile) { "archiveFile does not exist: $archiveFile" }
        val extracted = LinkedHashMap<String, ByteArray>()
        val manifest: AgentArchiveManifest

        DataInputStream(BufferedInputStream(FileInputStream(archiveFile))).use { input ->
            val magic = ByteArray(4)
            input.readFully(magic)
            if (!magic.contentEquals(MAGIC)) {
                throw IllegalArgumentException("Not a valid Crow agent archive (bad magic)")
            }
            val version = input.readInt()
            if (version != FORMAT_VERSION) {
                throw IllegalArgumentException("Unsupported agent archive version: $version")
            }
            val manifestLen = input.readInt()
            require(manifestLen in 1..4_194_304) { "Invalid manifest size: $manifestLen" }
            val manifestBytes = ByteArray(manifestLen)
            input.readFully(manifestBytes)
            manifest = decodeManifest(manifestBytes.toString(Charsets.UTF_8))
            require(manifest.secretsExcluded) { "Archive manifest does not declare secretsExcluded=true" }

            val entryCount = input.readInt()
            require(entryCount == manifest.files.size) {
                "Archive entry count ($entryCount) does not match manifest (${manifest.files.size})"
            }
            var totalBytes = 0L
            repeat(entryCount) {
                val pathLen = input.readInt()
                require(pathLen in 1..4096) { "Invalid archive entry path length: $pathLen" }
                val pathBytes = ByteArray(pathLen)
                input.readFully(pathBytes)
                val relPath = pathBytes.toString(Charsets.UTF_8)
                validateSafeRelativePath(relPath)
                require(relPath !in extracted) {
                    "Duplicate archive entry '$relPath'"
                }

                val dataLen = input.readInt()
                require(dataLen in 0..MAX_ENTRY_BYTES) { "Invalid archive entry size: $dataLen" }
                totalBytes += dataLen.toLong()
                require(totalBytes <= MAX_TOTAL_ARCHIVE_BYTES) {
                    "Archive exceeds maximum total size ($MAX_TOTAL_ARCHIVE_BYTES bytes)"
                }
                val data = ByteArray(dataLen)
                input.readFully(data)

                val expectedDigest =
                    manifest.files[relPath]
                        ?: throw IllegalArgumentException("Unexpected archive entry '$relPath'")
                val actualDigest = sha256Hex(data)
                if (actualDigest != expectedDigest) {
                    throw IllegalArgumentException(
                        "SHA-256 mismatch for '$relPath': expected $expectedDigest, got $actualDigest"
                    )
                }
                extracted[relPath] = data
            }
            require(extracted.size == manifest.files.size) {
                "Archive is missing declared entries (${extracted.size} != ${manifest.files.size})"
            }
        }

        targetDir.mkdirs()
        val canonicalTarget = targetDir.canonicalFile.toPath()
        for ((relPath, bytes) in extracted) {
            val dest = File(targetDir, relPath).canonicalFile
            require(dest.toPath().startsWith(canonicalTarget)) {
                "Refusing to extract outside target directory: '$relPath'"
            }
            dest.parentFile?.mkdirs()
            dest.writeBytes(bytes)
        }
        return manifest
    }

    private val DEFAULT_EXCLUDED_PATHS =
        setOf("vault", "crow-vault", "crow-secret-vault", "secrets", "crow-secrets", "keys", ".secrets")
    private const val MAX_ENTRY_BYTES = 64 * 1024 * 1024
    private const val MAX_TOTAL_ARCHIVE_BYTES = 128L * 1024 * 1024

    private fun isExcluded(relPath: String, excluded: Set<String>): Boolean {
        val segments = relPath.split('/')
        return segments.any { seg -> seg in excluded } || relPath in excluded
    }

    private fun validateSafeRelativePath(relPath: String) {
        require(relPath.isNotEmpty() && !relPath.startsWith("/") && !relPath.startsWith("\\")) {
            "Unsafe absolute archive path: '$relPath'"
        }
        require(!relPath.contains('\\')) { "Backslash not permitted in archive path: '$relPath'" }
        val segments = relPath.split('/')
        require(segments.none { it.isEmpty() || it == "." || it == ".." }) {
            "Unsafe path traversal segment in archive path: '$relPath'"
        }
    }

    private fun encodeManifest(manifest: AgentArchiveManifest): String {
        val filesArr =
            JsonValue.Arr(
                manifest.files.entries.map { (path, sha) ->
                    obj("path" to str(path), "sha256" to str(sha))
                }
            )
        return obj(
            "formatVersion" to num(manifest.formatVersion.toLong()),
            "agentId" to str(manifest.agentId),
            "createdAtMillis" to num(manifest.createdAtMillis),
            "secretsExcluded" to bool(manifest.secretsExcluded),
            "files" to filesArr,
        ).toJsonString()
    }

    private fun decodeManifest(raw: String): AgentArchiveManifest {
        val o = parseObject(raw)
        val files = LinkedHashMap<String, String>()
        for (elem in o.reqArray("files")) {
            val fo = elem as? JsonValue.Obj ?: throw IllegalArgumentException("Invalid file entry")
            files[fo.reqString("path")] = fo.reqString("sha256")
        }
        return AgentArchiveManifest(
            formatVersion = o.reqLong("formatVersion").toInt(),
            agentId = o.reqString("agentId"),
            createdAtMillis = o.reqLong("createdAtMillis"),
            secretsExcluded = o.reqBool("secretsExcluded"),
            files = files,
        )
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xFF
            sb.append(HEX[v ushr 4])
            sb.append(HEX[v and 0x0F])
        }
        return sb.toString()
    }

    private const val HEX = "0123456789abcdef"
}
