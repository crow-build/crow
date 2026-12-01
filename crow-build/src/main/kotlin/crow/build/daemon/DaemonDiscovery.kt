package crow.build.daemon

import crow.codegen.CrowVersion
import crow.codegen.manifest.ConfigNode
import crow.codegen.manifest.JsoncParser
import crow.codegen.manifest.toPrettyJson
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileLock
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom

/**
 * Persisted daemon discovery record stored at `~/.crow/daemon.json` (`BUILD.md §4.2`, mode `0600`
 * on Unix).
 */
public data class DaemonInfo(
    public val protocolVersion: Int = DaemonFraming.PROTOCOL_VERSION,
    public val transport: String,
    public val endpoint: String,
    public val token: String,
    public val pid: Long,
    public val crowVersion: String,
    public val javaHome: String,
    public val startedAt: String,
) {
    /** Redacts the authentication [token] so accidental logging never exposes the bearer secret. */
    override fun toString(): String =
        "DaemonInfo(protocolVersion=$protocolVersion, transport=$transport, endpoint=$endpoint, " +
            "token=***, pid=$pid, crowVersion=$crowVersion, javaHome=$javaHome, startedAt=$startedAt)"

    /** Serializes this discovery record as pretty JSON. */
    public fun toJson(): String =
        ConfigNode.ObjectNode(
                linkedMapOf(
                    "crowVersion" to ConfigNode.StringNode(crowVersion),
                    "endpoint" to ConfigNode.StringNode(endpoint),
                    "javaHome" to ConfigNode.StringNode(javaHome),
                    "pid" to ConfigNode.IntNode(pid),
                    "protocolVersion" to ConfigNode.IntNode(protocolVersion.toLong()),
                    "startedAt" to ConfigNode.StringNode(startedAt),
                    "token" to ConfigNode.StringNode(token),
                    "transport" to ConfigNode.StringNode(transport),
                )
            )
            .toPrettyJson(2) + "\n"

    public companion object {
        /** Parses a `daemon.json` string into [DaemonInfo]. */
        public fun parse(json: String): DaemonInfo {
            val obj = JsoncParser.parseObject(json, "daemon.json")
            return DaemonInfo(
                protocolVersion =
                    (obj.entries["protocolVersion"] as? ConfigNode.IntNode)?.value?.toInt()
                        ?: DaemonFraming.PROTOCOL_VERSION,
                transport =
                    (obj.entries["transport"] as? ConfigNode.StringNode)?.value
                        ?: error("Missing 'transport' in daemon.json"),
                endpoint =
                    (obj.entries["endpoint"] as? ConfigNode.StringNode)?.value
                        ?: error("Missing 'endpoint' in daemon.json"),
                token =
                    (obj.entries["token"] as? ConfigNode.StringNode)?.value
                        ?: error("Missing 'token' in daemon.json"),
                pid = (obj.entries["pid"] as? ConfigNode.IntNode)?.value ?: -1L,
                crowVersion =
                    (obj.entries["crowVersion"] as? ConfigNode.StringNode)?.value
                        ?: CrowVersion.CURRENT,
                javaHome = (obj.entries["javaHome"] as? ConfigNode.StringNode)?.value.orEmpty(),
                startedAt = (obj.entries["startedAt"] as? ConfigNode.StringNode)?.value.orEmpty(),
            )
        }
    }
}

/**
 * Manages `~/.crow/daemon.json`, `~/.crow/daemon.sock`, `~/.crow/daemon.lock`, 64-hex random
 * authentication tokens, and `0600` POSIX permissions (`BUILD.md §4.2`).
 */
public object DaemonDiscovery {
    private val secureRandom = SecureRandom()
    public val isWindows: Boolean =
        System.getProperty("os.name").orEmpty().lowercase().contains("win")

    /** Default Crow user directory (`~/.crow`, or overridden by `CROW_HOME`). */
    public fun defaultCrowHome(): File {
        val env = System.getenv("CROW_HOME")?.trim()
        if (!env.isNullOrEmpty()) return File(env)
        return File(System.getProperty("user.home"), ".crow")
    }

    /** Path to `daemon.json` under [crowHome]. */
    public fun infoFile(crowHome: File = defaultCrowHome()): File = File(crowHome, "daemon.json")

    /** Path to `daemon.sock` under [crowHome]. */
    public fun socketFile(crowHome: File = defaultCrowHome()): File = File(crowHome, "daemon.sock")

    /**
     * Whether [socket] fits an `AF_UNIX` address: `sun_path` holds 104 bytes on macOS (108 on
     * Linux) including the terminating NUL. A deeper `CROW_HOME` can't bind a socket at all, so the
     * daemon uses loopback TCP there instead (the same token-authenticated transport as Windows).
     */
    internal fun fitsUnixSocketPath(socket: File): Boolean =
        socket.absolutePath.toByteArray(Charsets.UTF_8).size <= MAX_UNIX_SOCKET_PATH_BYTES

    private const val MAX_UNIX_SOCKET_PATH_BYTES = 103

    /** Path to advisory `daemon.lock` under [crowHome]. */
    public fun lockFile(crowHome: File = defaultCrowHome()): File = File(crowHome, "daemon.lock")

    /** Generates a cryptographically random 64-lowercase-hex-character (32-byte) auth token. */
    public fun generateToken(): String {
        val bytes = ByteArray(32)
        secureRandom.nextBytes(bytes)
        return bytes.joinToString("") { b -> "%02x".format(b.toInt() and 0xFF) }
    }

    private const val MAX_INFO_FILE_BYTES: Long = 64 * 1024L

    /** Ensures [dir] exists as a real (non-symlink) directory with `0700` permissions on Unix. */
    internal fun ensureOwnerOnlyDir(dir: File) {
        val path = dir.toPath()
        if (Files.isSymbolicLink(path)) {
            throw IllegalStateException(
                "Refusing to use symlinked CROW_HOME directory: ${dir.absolutePath}"
            )
        }
        dir.mkdirs()
        if (!isWindows) {
            runCatching {
                Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"))
            }
        }
    }

    /** Writes [info] atomically to `<crowHome>/daemon.json` with `0600` permissions on Unix. */
    public fun writeInfo(info: DaemonInfo, crowHome: File = defaultCrowHome()): File {
        ensureOwnerOnlyDir(crowHome)
        val target = infoFile(crowHome)
        val tmp =
            File(crowHome, "daemon.json.tmp-${ProcessHandle.current().pid()}-${System.nanoTime()}")
        val tmpPath = tmp.toPath()
        val content = info.toJson()
        if (!isWindows) {
            val attr =
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
            try {
                Files.createFile(tmpPath, attr)
            } catch (_: UnsupportedOperationException) {
                Files.createFile(tmpPath)
                applyOwnerOnlyPermissions(tmp)
            }
        } else {
            Files.createFile(tmpPath)
        }
        try {
            Files.writeString(tmpPath, content)
            try {
                Files.move(
                    tmpPath,
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmpPath, target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (t: Throwable) {
            runCatching { Files.deleteIfExists(tmpPath) }
            throw t
        }
        return target
    }

    /** Reads `<crowHome>/daemon.json` if present and valid, or returns `null`. */
    public fun readInfoOrNull(crowHome: File = defaultCrowHome()): DaemonInfo? {
        val file = infoFile(crowHome)
        if (!file.isFile || file.length() > MAX_INFO_FILE_BYTES) return null
        return runCatching { DaemonInfo.parse(file.readText()) }.getOrNull()
    }

    /**
     * Deletes `<crowHome>/daemon.json` if it matches [expectedPid] (or unconditionally if `null`).
     */
    public fun removeInfo(crowHome: File = defaultCrowHome(), expectedPid: Long? = null) {
        val file = infoFile(crowHome)
        if (!file.isFile) return
        if (expectedPid != null) {
            val cur = readInfoOrNull(crowHome)
            if (cur != null && cur.pid != expectedPid) return
        }
        file.delete()
    }

    /**
     * Executes [block] while holding an exclusive advisory OS file lock on `<crowHome>/daemon.lock`
     * to serialize lazy daemon auto-spawn races across CLI invocations.
     */
    public fun <T> withAdvisoryLock(crowHome: File = defaultCrowHome(), block: () -> T): T {
        ensureOwnerOnlyDir(crowHome)
        val lf = lockFile(crowHome)
        val lp = lf.toPath()
        if (Files.isSymbolicLink(lp)) {
            throw IllegalStateException("Refusing to lock symlinked file: ${lf.absolutePath}")
        }
        if (!isWindows && !Files.exists(lp, LinkOption.NOFOLLOW_LINKS)) {
            val attr =
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
            runCatching { Files.createFile(lp, attr) }
        }
        applyOwnerOnlyPermissions(lf)
        RandomAccessFile(lf, "rw").use { raf ->
            val lock: FileLock = raf.channel.lock()
            try {
                return block()
            } finally {
                runCatching { lock.release() }
            }
        }
    }

    /** Sets POSIX `0600` (`rw-------`) permissions on [file] on Unix; safe no-op on Windows. */
    public fun applyOwnerOnlyPermissions(file: File) {
        if (isWindows) return
        val path = file.toPath()
        if (Files.isSymbolicLink(path)) return
        runCatching {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"))
        }
    }
}
