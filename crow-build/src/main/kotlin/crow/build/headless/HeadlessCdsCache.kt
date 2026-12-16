package crow.build.headless

import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Manages AppCDS (Application Class Data Sharing) archives and JAR-only classpaths for forked
 * `crow dev --headless` worker JVMs.
 *
 * HotSpot dynamic CDS refuses to dump archives when `-cp` contains directories, so any directory
 * classpath entries are packed into uncompressed JARs stamped by their content fingerprint:
 * - Stable dependency and worker JARs are placed first.
 * - Project-specific outputs (`main-classes`, `config`, `fallback-config`, `r-classes.jar`) are
 *   placed last and only rewritten when their fingerprint changes, keeping path/size/mtime stable
 *   across checkpoints and restarts.
 *
 * Archive selection is keyed by JDK binary/version, OS/arch, CDS-relevant JVM flags, format
 * version, and only the stable (non-project-dynamic) JAR metadata. App classes are loaded inside
 * Robolectric's `SandboxClassLoader` rather than the JVM's app class loader, so HotSpot never
 * archives classes from the trailing project JARs and validates the shared classpath only up to
 * the last stable JAR that contributed archived classes. Missing, stale, or corrupt archives never
 * fail a session start: HotSpot runs with `-Xshare:auto` and any archive flagged as
 * unreadable/stale on worker stderr is pruned so the next clean worker exit writes a fresh one
 * atomically.
 */
internal object HeadlessCdsCache {
    private const val ARCHIVE_FORMAT_VERSION: String = "v2"
    private const val MAX_ARCHIVES: Int = 4
    private const val MIN_VALID_ARCHIVE_BYTES: Long = 4096L
    private val PACKED_PROJECT_JAR_REGEX: Regex = Regex("""proj-\d+-.*\.jar""")

    private val javaFeatureCache = ConcurrentHashMap<String, Int>()
    private val workerDirJarCache = ConcurrentHashMap<String, File>()

    internal data class PartitionedJarClasspath(
        val stableJars: List<File>,
        val projectJars: List<File>,
    ) {
        val allJars: List<File>
            get() = stableJars + projectJars
    }

    internal data class PreparedCdsPlan(
        val jarClasspath: List<File>,
        val archiveFile: File,
        val stagingArchiveFile: File?,
        val jvmFlags: List<String>,
        val reusingArchive: Boolean,
    )

    internal fun cdsDir(cacheDir: File): File = File(cacheDir, "headless-cds")

    /**
     * Converts [classpath] into a JAR-only classpath (required for HotSpot dynamic CDS) and picks
     * the AppCDS JVM flags for [javaBin] and [baseJvmFlags].
     *
     * When [enabled] is `false`, returns the original classpath with no CDS flags.
     */
    internal fun prepare(
        cacheDir: File,
        sessionBuildDir: File,
        classpath: List<File>,
        projectDirsFingerprint: String,
        javaBin: File,
        baseJvmFlags: List<String>,
        enabled: Boolean = true,
        overrideArchiveFile: File? = null,
    ): PreparedCdsPlan {
        if (!enabled) {
            return PreparedCdsPlan(
                jarClasspath = classpath,
                archiveFile = overrideArchiveFile ?: File(cdsDir(cacheDir), "disabled.jsa"),
                stagingArchiveFile = null,
                jvmFlags = emptyList(),
                reusingArchive = false,
            )
        }

        val dir = cdsDir(cacheDir).apply { mkdirs() }
        val projectJarsDir = File(sessionBuildDir, "jars").apply { mkdirs() }
        val partitioned = partitionJarOnlyClasspath(classpath, projectJarsDir, dir, projectDirsFingerprint)
        val jarClasspath = partitioned.allJars

        val javaFeature = detectJavaFeatureVersion(javaBin)
        val key = computeArchiveKey(javaBin, javaFeature, baseJvmFlags, partitioned.stableJars)
        val archiveFile = overrideArchiveFile ?: File(dir, "worker-$key.jsa")

        val canReuse = hasValidArchiveHeader(archiveFile)
        if (canReuse) {
            // Touch mtime for LRU pruning without altering contents.
            runCatching { archiveFile.setLastModified(System.currentTimeMillis()) }
            return PreparedCdsPlan(
                jarClasspath = jarClasspath,
                archiveFile = archiveFile,
                stagingArchiveFile = null,
                jvmFlags =
                    listOf(
                        "-Xshare:auto",
                        "-XX:SharedArchiveFile=${archiveFile.absolutePath}",
                        "-Xlog:cds=warning",
                    ),
                reusingArchive = true,
            )
        }

        // Remove any truncated/tiny leftover file before scheduling creation.
        if (archiveFile.exists()) {
            runCatching { archiveFile.setWritable(true) }
            runCatching { archiveFile.delete() }
        }

        // Stage creation into a per-process temp path so a forcibly killed worker never leaves a
        // half-written archive at the canonical path; commitStagingArchive promotes it on clean exit.
        val stagingFile =
            File(
                archiveFile.parentFile ?: dir,
                "${archiveFile.name}.tmp-${ProcessHandle.current().pid()}-${System.nanoTime()}",
            )
        val createFlags =
            if (javaFeature >= 19) {
                listOf(
                    "-XX:+AutoCreateSharedArchive",
                    "-XX:SharedArchiveFile=${stagingFile.absolutePath}",
                )
            } else {
                listOf(
                    "-XX:ArchiveClassesAtExit=${stagingFile.absolutePath}",
                )
            }
        return PreparedCdsPlan(
            jarClasspath = jarClasspath,
            archiveFile = archiveFile,
            stagingArchiveFile = stagingFile,
            jvmFlags = createFlags,
            reusingArchive = false,
        )
    }

    /**
     * Promotes a completed staging CDS archive to its canonical path after a clean worker exit and
     * prunes old archives beyond [MAX_ARCHIVES]. Safe to call even if the worker was killed early.
     */
    internal fun commitStagingArchive(stagingFile: File?, canonicalArchiveFile: File) {
        if (stagingFile == null) return
        try {
            if (stagingFile.isFile && stagingFile.length() >= MIN_VALID_ARCHIVE_BYTES) {
                canonicalArchiveFile.parentFile?.mkdirs()
                moveAtomically(stagingFile, canonicalArchiveFile)
                pruneOldArchives(canonicalArchiveFile.parentFile, keep = canonicalArchiveFile)
            } else if (stagingFile.exists()) {
                stagingFile.delete()
            }
        } catch (_: Throwable) {
            runCatching { if (stagingFile.exists()) stagingFile.delete() }
        }
    }

    /**
     * Inspects worker startup output for HotSpot CDS rejection warnings (corrupt/stale/mismatched
     * archive) and deletes [archiveFile] so the next session creates a clean one.
     */
    internal fun invalidateIfRejected(archiveFile: File?, workerOutput: String): Boolean {
        if (archiveFile == null || !archiveFile.isFile) return false
        val rejected =
            workerOutput.contains("Unable to read generic CDS file map header", ignoreCase = true) ||
                workerOutput.contains("bad magic number", ignoreCase = true) ||
                workerOutput.contains("header checksum", ignoreCase = true) ||
                workerOutput.contains("Unable to use shared archive", ignoreCase = true) ||
                workerOutput.contains("Unable to map shared spaces", ignoreCase = true) ||
                workerOutput.contains("Unable to map", ignoreCase = true) && workerOutput.contains("cds", ignoreCase = true) ||
                workerOutput.contains("shared archive file is inconsistent", ignoreCase = true) ||
                workerOutput.contains("The shared archive file was created by a different version", ignoreCase = true) ||
                workerOutput.contains("Shared class paths mismatch", ignoreCase = true) ||
                workerOutput.contains("An error has occurred while processing the shared archive file", ignoreCase = true) ||
                workerOutput.contains("The shared archive file has been truncated", ignoreCase = true) ||
                workerOutput.contains("Cannot handle shared archive file version", ignoreCase = true) ||
                workerOutput.contains("common app classpath prefix", ignoreCase = true) ||
                workerOutput.contains("A jar file is not the one used while building the shared archive file", ignoreCase = true) ||
                workerOutput.contains("The top archive failed to load", ignoreCase = true)
        if (rejected) {
            runCatching { archiveFile.setWritable(true) }
            runCatching { archiveFile.delete() }
        }
        return rejected
    }

    /**
     * Checks that [archiveFile] exists, meets minimum size, and begins with HotSpot's static
     * (`0xF00BABA2`) or dynamic (`0xF00BABA8`) CDS file-map magic in either byte order.
     */
    internal fun hasValidArchiveHeader(archiveFile: File): Boolean {
        if (!archiveFile.isFile || archiveFile.length() < MIN_VALID_ARCHIVE_BYTES) return false
        return runCatching {
            val header = ByteArray(4)
            archiveFile.inputStream().use { inp ->
                if (inp.read(header) != 4) return false
            }
            val le =
                (header[0].toInt() and 0xFF) or
                    ((header[1].toInt() and 0xFF) shl 8) or
                    ((header[2].toInt() and 0xFF) shl 16) or
                    ((header[3].toInt() and 0xFF) shl 24)
            val be =
                ((header[0].toInt() and 0xFF) shl 24) or
                    ((header[1].toInt() and 0xFF) shl 16) or
                    ((header[2].toInt() and 0xFF) shl 8) or
                    (header[3].toInt() and 0xFF)
            le == CDS_DYNAMIC_MAGIC || le == CDS_STATIC_MAGIC ||
                be == CDS_DYNAMIC_MAGIC || be == CDS_STATIC_MAGIC
        }
            .getOrDefault(false)
    }

    private const val CDS_STATIC_MAGIC: Int = 0xF00BABA2.toInt()
    private const val CDS_DYNAMIC_MAGIC: Int = 0xF00BABA8.toInt()

    internal fun toJarOnlyClasspath(
        classpath: List<File>,
        projectJarsDir: File,
        sharedCdsDir: File,
        projectDirsFingerprint: String,
    ): List<File> =
        partitionJarOnlyClasspath(classpath, projectJarsDir, sharedCdsDir, projectDirsFingerprint).allJars

    internal fun partitionJarOnlyClasspath(
        classpath: List<File>,
        projectJarsDir: File,
        sharedCdsDir: File,
        projectDirsFingerprint: String,
    ): PartitionedJarClasspath {
        val stableJars = ArrayList<File>(classpath.size)
        val projectJars = ArrayList<File>(8)
        for ((idx, entry) in classpath.withIndex()) {
            if (!entry.exists()) continue
            val isProjectDynamic = isProjectDynamicEntry(entry)
            if (entry.isFile) {
                if (isProjectDynamic) projectJars += entry else stableJars += entry
            } else if (entry.isDirectory) {
                if (isProjectDynamic) {
                    val jarName = "proj-$idx-${sanitizeName(entry.name)}.jar"
                    val outJar = File(projectJarsDir, jarName)
                    val stampFile = File(projectJarsDir, "$jarName.stamp")
                    val dirSig = "$projectDirsFingerprint:${entry.canonicalPath}:${directoryQuickStamp(entry)}"
                    if (!outJar.isFile || !stampFile.isFile || stampFile.readText().trim() != dirSig) {
                        packDirectoryAsUncompressedJar(entry, outJar)
                        stampFile.writeText(dirSig)
                    }
                    projectJars += outJar
                } else {
                    // Non-project directory (e.g. crow-build/build/classes/kotlin/main in Gradle
                    // tests; in installed CLI crow-build is already a JAR).
                    val dirSig = "${entry.canonicalPath}:${directoryQuickStamp(entry)}"
                    val cached = workerDirJarCache[dirSig]
                    if (cached != null && cached.isFile) {
                        stableJars += cached
                    } else {
                        val hash = sha256Short(dirSig)
                        val outJar = File(sharedCdsDir, "dir-${sanitizeName(entry.name)}-$hash.jar")
                        if (!outJar.isFile) {
                            packDirectoryAsUncompressedJar(entry, outJar)
                        }
                        workerDirJarCache[dirSig] = outJar
                        stableJars += outJar
                    }
                }
            }
        }
        return PartitionedJarClasspath(stableJars = stableJars, projectJars = projectJars)
    }

    internal fun isProjectDynamicEntry(entry: File): Boolean {
        val name = entry.name
        val normPath = entry.absolutePath.replace('\\', '/')
        return name == "main-classes" ||
            name == "config" ||
            name == "fallback-config" ||
            name == "r-classes.jar" ||
            PACKED_PROJECT_JAR_REGEX.matches(name) ||
            normPath.endsWith("/src/test/resources") ||
            normPath.endsWith("/src/main/resources") ||
            "/.crow/build/headless/" in normPath
    }

    private fun packDirectoryAsUncompressedJar(dir: File, outJar: File) {
        outJar.parentFile?.mkdirs()
        val tmp = File(outJar.parentFile, "${outJar.name}.tmp-${ProcessHandle.current().pid()}-${System.nanoTime()}")
        try {
            ZipOutputStream(tmp.outputStream().buffered(64 * 1024)).use { zos ->
                zos.setMethod(ZipOutputStream.STORED)
                val files =
                    dir.walkTopDown().filter { it.isFile }.sortedBy { it.canonicalPath }.toList()
                for (f in files) {
                    val rel = f.relativeTo(dir).path.replace(File.separatorChar, '/')
                    val bytes = f.readBytes()
                    val crc = CRC32().apply { update(bytes) }.value
                    val ze =
                        ZipEntry(rel).apply {
                            method = ZipEntry.STORED
                            size = bytes.size.toLong()
                            compressedSize = bytes.size.toLong()
                            this.crc = crc
                            time = 0L
                        }
                    zos.putNextEntry(ze)
                    zos.write(bytes)
                    zos.closeEntry()
                }
            }
            moveAtomically(tmp, outJar)
        } finally {
            if (tmp.exists()) runCatching { tmp.delete() }
        }
    }

    private fun directoryQuickStamp(dir: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        dir.walkTopDown()
            .filter { it.isFile }
            .sortedBy { it.canonicalPath }
            .forEach { f ->
                val rel = f.relativeTo(dir).path.replace(File.separatorChar, '/')
                md.update("$rel:${f.length()}:${f.lastModified()}\n".encodeToByteArray())
            }
        return md.digest().take(8).joinToString("") { "%02x".format(it) }
    }

    internal fun computeArchiveKey(
        javaBin: File,
        javaFeature: Int,
        baseJvmFlags: List<String>,
        jarClasspath: List<File>,
    ): String {
        val md = MessageDigest.getInstance("SHA-256")
        fun feed(s: String) {
            md.update(s.encodeToByteArray())
            md.update(0)
        }
        feed(ARCHIVE_FORMAT_VERSION)
        feed(javaBin.canonicalPath)
        feed("${javaBin.length()}:${javaBin.lastModified()}")
        feed("jdk:$javaFeature")
        feed(System.getProperty("os.name", ""))
        feed(System.getProperty("os.arch", ""))
        for (flag in baseJvmFlags) {
            if (isCdsRelevantFlag(flag)) feed("flag:$flag")
        }
        for (jar in jarClasspath) {
            if (isProjectDynamicEntry(jar)) continue
            feed("jar:${jar.canonicalPath}:${jar.length()}:${jar.lastModified()}")
        }
        return md.digest().take(12).joinToString("") { "%02x".format(it) }
    }

    private fun isCdsRelevantFlag(flag: String): Boolean =
        flag.startsWith("-XX:") ||
            flag.startsWith("-Xmx") ||
            flag.startsWith("-Xms") ||
            flag.startsWith("--add-")

    internal fun detectJavaFeatureVersion(javaBin: File): Int {
        val currentHome = System.getProperty("java.home").orEmpty()
        if (currentHome.isNotEmpty()) {
            val currentExe = File(currentHome, if (javaBin.name.endsWith(".exe")) "bin/java.exe" else "bin/java")
            if (runCatching { currentExe.canonicalFile == javaBin.canonicalFile }.getOrDefault(false)) {
                return Runtime.version().feature()
            }
        }
        val key = "${javaBin.canonicalPath}:${javaBin.length()}:${javaBin.lastModified()}"
        return javaFeatureCache.computeIfAbsent(key) {
            runCatching {
                val p = ProcessBuilder(javaBin.absolutePath, "-version").redirectErrorStream(true).start()
                val out = p.inputStream.bufferedReader().readText()
                p.waitFor()
                val m = Regex("""version "(\d+)""").find(out)
                m?.groupValues?.get(1)?.toIntOrNull() ?: Runtime.version().feature()
            }
                .getOrDefault(Runtime.version().feature())
        }
    }

    private fun pruneOldArchives(dir: File?, keep: File) {
        if (dir == null || !dir.isDirectory) return
        val keepCanonical = keep.canonicalFile
        val others =
            dir.listFiles { f -> f.isFile && f.name.startsWith("worker-") && f.name.endsWith(".jsa") }
                ?.filter { it.canonicalFile != keepCanonical }
                ?.sortedByDescending { it.lastModified() }
                ?: return
        for (stale in others.drop((MAX_ARCHIVES - 1).coerceAtLeast(0))) {
            runCatching { stale.setWritable(true) }
            runCatching { stale.delete() }
        }
    }

    private fun sanitizeName(name: String): String =
        name.replace(Regex("""[^A-Za-z0-9._-]"""), "_").take(32)

    private fun sha256Short(s: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(s.encodeToByteArray())
            .take(8)
            .joinToString("") { "%02x".format(it) }

    private fun moveAtomically(src: File, dst: File) {
        if (dst.exists()) {
            // HotSpot writes .jsa files read-only (0444); ensure overwrite succeeds on all OSes.
            runCatching { dst.setWritable(true) }
        }
        try {
            Files.move(
                src.toPath(),
                dst.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }
}
