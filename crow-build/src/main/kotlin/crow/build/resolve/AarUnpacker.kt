package crow.build.resolve

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipFile

/**
 * Result of unpacking an Android `.aar` library into Crow's content-addressed cache
 * (`~/.crow/cache/unpacked/<sha256>/`, `BUILD.md §5.2`).
 */
public data class UnpackedAar(
    public val coordinate: String,
    public val sha256: String,
    public val rootDir: File,
    public val jars: List<File>,
    public val resDir: File?,
    public val manifestFile: File?,
    public val rTxtFile: File?,
    public val proguardFiles: List<File>,
    public val jniDir: File?,
    public val assetsDir: File?,
)

/** Unpacks Android `.aar` archives once per SHA-256 into a content-addressed directory cache. */
public object AarUnpacker {
    private const val MARKER_FILE = ".unpacked-ok"
    private val SHA256_REGEX = Regex("""^[0-9a-fA-F]{64}$""")
    private val unpackLocks = ConcurrentHashMap<String, Any>()
    private val tmpCounter = AtomicLong(0L)

    /**
     * Unpacks [aarFile] keyed by [sha256] under `<cacheDir>/unpacked/<sha256>/`, reusing any
     * previously unpacked contents atomically.
     */
    public fun unpack(
        coordinate: String,
        aarFile: File,
        sha256: String,
        cacheDir: File,
    ): UnpackedAar {
        require(SHA256_REGEX.matches(sha256)) {
            "Invalid SHA-256 digest '$sha256' for AAR $coordinate (expected 64 hex characters)"
        }
        val normalizedSha = sha256.lowercase()
        val targetDir = File(cacheDir, "unpacked/$normalizedSha")
        val marker = File(targetDir, MARKER_FILE)
        if (!marker.isFile) {
            val lockKey = targetDir.canonicalPath
            val lock = unpackLocks.computeIfAbsent(lockKey) { Any() }
            synchronized(lock) {
                if (!marker.isFile) {
                    val tmpDir =
                        File(
                            cacheDir,
                            "unpacked/$normalizedSha.tmp-${ProcessHandle.current().pid()}-${tmpCounter.incrementAndGet()}",
                        )
                    tmpDir.mkdirs()
                    try {
                        ZipFile(aarFile).use { zip ->
                            val entries = zip.entries()
                            val canonicalRoot = tmpDir.canonicalFile.toPath()
                            while (entries.hasMoreElements()) {
                                val entry = entries.nextElement()
                                if (entry.isDirectory) continue
                                val outFile = File(tmpDir, entry.name)
                                // Guard against Zip Slip traversal in untrusted archives.
                                require(outFile.canonicalFile.toPath().startsWith(canonicalRoot)) {
                                    "Blocked unsafe AAR zip entry '${entry.name}' in ${aarFile.name}"
                                }
                                outFile.parentFile?.mkdirs()
                                zip.getInputStream(entry).use { inp ->
                                    outFile.outputStream().use { out -> inp.copyTo(out) }
                                }
                            }
                        }
                        targetDir.parentFile?.mkdirs()
                        if (targetDir.exists() && !marker.isFile) {
                            // Remove stale/incomplete unpack from an earlier crashed run before
                            // moving.
                            targetDir.deleteRecursively()
                        }
                        val tmpMarker = File(tmpDir, MARKER_FILE).apply { writeText("ok\n") }
                        val moved =
                            try {
                                Files.move(
                                    tmpDir.toPath(),
                                    targetDir.toPath(),
                                    StandardCopyOption.ATOMIC_MOVE,
                                )
                                true
                            } catch (_: Exception) {
                                false
                            }
                        if (!moved && !marker.isFile) {
                            // Non-atomic fallback: NEVER copy MARKER_FILE until all payloads are in
                            // place.
                            tmpMarker.delete()
                            if (targetDir.exists()) targetDir.deleteRecursively()
                            tmpDir.copyRecursively(targetDir, overwrite = true)
                            File(targetDir, MARKER_FILE).writeText("ok\n")
                        }
                    } finally {
                        if (tmpDir.exists()) runCatching { tmpDir.deleteRecursively() }
                    }
                }
            }
        }

        val jars = ArrayList<File>()
        File(targetDir, "classes.jar").takeIf { it.isFile }?.let { jars += it }
        File(targetDir, "libs")
            .takeIf { it.isDirectory }
            ?.listFiles()
            ?.filter { it.isFile && it.extension.equals("jar", ignoreCase = true) }
            ?.sortedBy { it.name }
            ?.let { jars.addAll(it) }

        val proguardFiles = ArrayList<File>()
        File(targetDir, "proguard.txt").takeIf { it.isFile }?.let { proguardFiles += it }
        File(targetDir, "META-INF/proguard")
            .takeIf { it.isDirectory }
            ?.listFiles()
            ?.filter { it.isFile && !it.name.startsWith(".") }
            ?.sortedBy { it.name }
            ?.let { proguardFiles.addAll(it) }

        val resDir = File(targetDir, "res").takeIf { it.isDirectory && !it.list().isNullOrEmpty() }
        val manifestFile = File(targetDir, "AndroidManifest.xml").takeIf { it.isFile }
        val rTxtFile = File(targetDir, "R.txt").takeIf { it.isFile }
        val jniDir = File(targetDir, "jni").takeIf { it.isDirectory && !it.list().isNullOrEmpty() }
        val assetsDir =
            File(targetDir, "assets").takeIf { it.isDirectory && !it.list().isNullOrEmpty() }

        return UnpackedAar(
            coordinate = coordinate,
            sha256 = normalizedSha,
            rootDir = targetDir,
            jars = jars,
            resDir = resDir,
            manifestFile = manifestFile,
            rTxtFile = rTxtFile,
            proguardFiles = proguardFiles,
            jniDir = jniDir,
            assetsDir = assetsDir,
        )
    }
}
