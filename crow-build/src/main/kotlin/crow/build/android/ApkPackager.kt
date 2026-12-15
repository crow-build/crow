package crow.build.android

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.LocalDateTime
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** Signing credentials passed to [ApkSigner]. */
public data class KeystoreCredentials(
    public val keystoreFile: File,
    public val keyAlias: String,
    public val storePassword: String,
    public val keyPassword: String,
)

/** Outcome of `apksigner verify`. */
public data class ApkVerifyResult(
    public val ok: Boolean,
    public val output: String,
)

/**
 * Single-pass aligned APK ZIP packager (`BUILD.md §6`):
 * - Merges `aapt2`'s `base.apk` (`AndroidManifest.xml`, `resources.arsc`, `res/...`),
 *   `classes*.dex`, `assets/`, and unpacked AAR native `.so` libraries (`jni/<abi>` ->
 *   `lib/<abi>`).
 * - Aligns uncompressed (`STORED`) native `.so` entries to **16 KB (16384 bytes)** page boundaries
 *   for Android 15+ compliance, and other uncompressed entries (such as `resources.arsc`) to
 *   **4-byte** boundaries, with zero external `zipalign` process.
 */
public object ApkPackager {
    public const val RESOURCE_ALIGNMENT_BYTES: Int = 4
    public const val NATIVE_LIB_ALIGNMENT_BYTES: Int = 16384

    private const val ZIP_ALIGN_EXTRA_TAG_LO: Byte = 0x35
    private const val ZIP_ALIGN_EXTRA_TAG_HI: Byte = 0xD9.toByte()
    // Fixed DOS-compatible timestamp (no 9-byte 0x5455 extended timestamp extra field emitted by
    // ZipOutputStream).
    private val FIXED_ZIP_TIME: LocalDateTime = LocalDateTime.of(2020, 1, 1, 0, 0)

    private class CountingOutputStream(private val delegate: OutputStream) : OutputStream() {
        var bytesWritten: Long = 0L
            private set

        override fun write(b: Int) {
            delegate.write(b)
            bytesWritten += 1L
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            delegate.write(b, off, len)
            bytesWritten += len.toLong()
        }

        override fun flush() {
            delegate.flush()
        }

        override fun close() {
            delegate.close()
        }
    }

    /**
     * Packages [baseApk], [dexFiles], [assetDirs], and [jniDirs] into an aligned unsigned APK at
     * [outputUnsignedApk].
     */
    public fun packageApk(
        baseApk: File,
        dexFiles: List<File>,
        assetDirs: List<File> = emptyList(),
        jniDirs: List<File> = emptyList(),
        outputUnsignedApk: File,
    ): File {
        outputUnsignedApk.parentFile?.mkdirs()
        if (outputUnsignedApk.exists()) outputUnsignedApk.delete()

        val seenEntries = HashSet<String>()
        val counting =
            CountingOutputStream(
                BufferedOutputStream(FileOutputStream(outputUnsignedApk), 64 * 1024)
            )
        ZipOutputStream(counting).use { zos ->
            // 1. Copy entries from aapt2's base.apk (resources.arsc MUST be STORED and 4-byte
            // aligned).
            ZipFile(baseApk).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val srcEntry = entries.nextElement()
                    if (srcEntry.isDirectory) continue
                    val name = srcEntry.name
                    if (!seenEntries.add(name)) continue
                    val data = zip.getInputStream(srcEntry).use { it.readBytes() }
                    val storeUncompressed =
                        srcEntry.method == ZipEntry.STORED || name == "resources.arsc"
                    if (storeUncompressed) {
                        val align =
                            if (name.endsWith(".so")) NATIVE_LIB_ALIGNMENT_BYTES
                            else RESOURCE_ALIGNMENT_BYTES
                        writeStoredAligned(zos, counting, name, data, align)
                    } else {
                        writeDeflated(zos, name, data)
                    }
                }
            }

            // 2. Add classes*.dex in numeric multidex order (classes.dex, classes2.dex, ...,
            // classes10.dex)
            for (dex in
                dexFiles.sortedWith(compareBy({ InProcessD8.dexIndexOf(it.name) }, { it.name }))) {
                val name = dex.name
                if (!seenEntries.add(name)) continue
                writeDeflated(zos, name, dex.readBytes())
            }

            // 3. Add assets/
            for (dir in assetDirs) {
                if (!dir.isDirectory) continue
                dir.walkTopDown()
                    .filter { it.isFile && !it.name.startsWith(".") }
                    .sortedBy { it.canonicalPath }
                    .forEach { file ->
                        val rel = file.relativeTo(dir).path.replace(File.separatorChar, '/')
                        val entryName = "assets/$rel"
                        if (seenEntries.add(entryName)) {
                            writeDeflated(zos, entryName, file.readBytes())
                        }
                    }
            }

            // 4. Add native libraries jni/<abi>/*.so -> lib/<abi>/*.so (STORED, 16 KB aligned!)
            for (dir in jniDirs) {
                if (!dir.isDirectory) continue
                dir.walkTopDown()
                    .filter { it.isFile && it.extension == "so" }
                    .sortedBy { it.canonicalPath }
                    .forEach { file ->
                        val rel = file.relativeTo(dir).path.replace(File.separatorChar, '/')
                        val entryName = "lib/$rel"
                        if (seenEntries.add(entryName)) {
                            writeStoredAligned(
                                zos,
                                counting,
                                entryName,
                                file.readBytes(),
                                NATIVE_LIB_ALIGNMENT_BYTES,
                            )
                        }
                    }
            }
        }
        return outputUnsignedApk
    }

    private fun writeStoredAligned(
        zos: ZipOutputStream,
        counting: CountingOutputStream,
        name: String,
        data: ByteArray,
        alignment: Int,
    ) {
        zos.flush()
        val nameBytes = name.encodeToByteArray()
        val dataStartWithoutExtra = counting.bytesWritten + 30L + nameBytes.size.toLong()
        val rem = (dataStartWithoutExtra % alignment.toLong()).toInt()
        var pad = if (rem == 0) 0 else alignment - rem
        // Per Android zipalign/apksigner spec, 0xD935 extra field is:
        // [u16 0xD935][u16 dataSize>=2][u16 alignment][zero padding] (min 6 bytes total).
        while (pad in 1..5) pad += alignment

        val crc = CRC32().apply { update(data) }.value
        val entry =
            ZipEntry(name).apply {
                method = ZipEntry.STORED
                size = data.size.toLong()
                compressedSize = data.size.toLong()
                this.crc = crc
                timeLocal = FIXED_ZIP_TIME
                if (pad >= 6) {
                    val extraBytes = ByteArray(pad)
                    extraBytes[0] = ZIP_ALIGN_EXTRA_TAG_LO
                    extraBytes[1] = ZIP_ALIGN_EXTRA_TAG_HI
                    val dataSize = pad - 4
                    extraBytes[2] = (dataSize and 0xFF).toByte()
                    extraBytes[3] = ((dataSize ushr 8) and 0xFF).toByte()
                    extraBytes[4] = (alignment and 0xFF).toByte()
                    extraBytes[5] = ((alignment ushr 8) and 0xFF).toByte()
                    extra = extraBytes
                }
            }
        zos.putNextEntry(entry)
        zos.write(data)
        zos.closeEntry()
    }

    private fun writeDeflated(zos: ZipOutputStream, name: String, data: ByteArray) {
        val entry =
            ZipEntry(name).apply {
                method = ZipEntry.DEFLATED
                timeLocal = FIXED_ZIP_TIME
            }
        zos.putNextEntry(entry)
        zos.write(data)
        zos.closeEntry()
    }
}

/**
 * Signs and verifies Android APKs offline using Android SDK `apksigner` (or `lib/apksigner.jar`) in
 * a child process (never calling `ApkSignerTool.main()` in-process, which calls `System.exit`),
 * signing debug builds with Android's standard debug keystore ([defaultDebugKeystore]), created via
 * `keytool` when absent (`BUILD.md §6`).
 */
public object ApkSigner {
    private val keystoreJvmLock = Any()
    private const val DEBUG_KEY_ALIAS = "androiddebugkey"

    /**
     * Android's standard debug keystore, the one AGP and Android Studio sign debug builds with:
     * `$ANDROID_USER_HOME/debug.keystore`, else `~/.android/debug.keystore`. Signing with it lets a
     * `crow run` build replace a Studio-installed debug build (and back) without uninstalling.
     */
    public fun defaultDebugKeystore(): File {
        val userHome =
            System.getenv("ANDROID_USER_HOME")?.takeIf { it.isNotBlank() }?.let(::File)
                ?: File(System.getProperty("user.home"), ".android")
        return File(userHome, "debug.keystore")
    }

    /**
     * Ensures a debug keystore exists at [keystoreFile] (default [defaultDebugKeystore]), creating
     * it as AGP does when absent: alias `androiddebugkey`, store and key password `android`.
     */
    public fun ensureDebugKeystore(
        keystoreFile: File = defaultDebugKeystore()
    ): KeystoreCredentials {
        if (!keystoreFile.isFile) {
            val parent = keystoreFile.absoluteFile.parentFile
            parent?.mkdirs()
            val lockFile = File(parent ?: File("."), "${keystoreFile.name}.lock")
            synchronized(keystoreJvmLock) {
                RandomAccessFile(lockFile, "rw").use { raf ->
                    val lock = raf.channel.lock()
                    try {
                        if (!keystoreFile.isFile) {
                            val tmpFile =
                                File(
                                    parent ?: File("."),
                                    "${keystoreFile.name}.tmp-${ProcessHandle.current().pid()}-${System.nanoTime()}",
                                )
                            try {
                                val keytool = findJavaTool("keytool")
                                val cmd =
                                    listOf(
                                        keytool,
                                        "-genkeypair",
                                        "-v",
                                        "-keystore",
                                        tmpFile.absolutePath,
                                        "-storetype",
                                        "PKCS12",
                                        "-alias",
                                        DEBUG_KEY_ALIAS,
                                        "-keyalg",
                                        "RSA",
                                        "-keysize",
                                        "2048",
                                        "-validity",
                                        "10000",
                                        "-storepass:env",
                                        "CROW_KS_PASS",
                                        "-keypass:env",
                                        "CROW_KEY_PASS",
                                        "-dname",
                                        "CN=Android Debug,O=Android,C=US",
                                    )
                                val pb = ProcessBuilder(cmd).redirectErrorStream(true)
                                pb.environment()["CROW_KS_PASS"] = "android"
                                pb.environment()["CROW_KEY_PASS"] = "android"
                                val (rc, out) =
                                    BuildCancellation.runTrackedProcess(pb) { proc ->
                                        runCatching { proc.outputStream.close() }
                                        val text =
                                            proc.inputStream.bufferedReader().use { it.readText() }
                                        proc.waitFor() to text
                                    }
                                if (rc != 0 || !tmpFile.isFile) {
                                    throw IllegalStateException(
                                        "keytool failed to create debug keystore (exit=$rc):\n$out"
                                    )
                                }
                                try {
                                    Files.move(
                                        tmpFile.toPath(),
                                        keystoreFile.toPath(),
                                        StandardCopyOption.ATOMIC_MOVE,
                                        StandardCopyOption.REPLACE_EXISTING,
                                    )
                                } catch (_: AtomicMoveNotSupportedException) {
                                    Files.move(
                                        tmpFile.toPath(),
                                        keystoreFile.toPath(),
                                        StandardCopyOption.REPLACE_EXISTING,
                                    )
                                }
                            } finally {
                                if (tmpFile.exists()) runCatching { tmpFile.delete() }
                            }
                        }
                    } finally {
                        runCatching { lock.release() }
                    }
                }
            }
        }
        return KeystoreCredentials(
            keystoreFile = keystoreFile,
            keyAlias = DEBUG_KEY_ALIAS,
            storePassword = "android",
            keyPassword = "android",
        )
    }

    /** Signs [unsignedApk] into [signedApk] using v2/v3 APK Signature Scheme. */
    public fun signApk(
        sdkTools: AndroidSdkTools,
        unsignedApk: File,
        signedApk: File,
        credentials: KeystoreCredentials = ensureDebugKeystore(),
        minSdk: Int = 26,
    ): File {
        signedApk.parentFile?.mkdirs()
        if (signedApk.exists()) signedApk.delete()
        val args =
            listOf(
                "sign",
                "--ks",
                credentials.keystoreFile.absolutePath,
                "--ks-key-alias",
                credentials.keyAlias,
                "--ks-pass",
                "env:CROW_KS_PASS",
                "--key-pass",
                "env:CROW_KEY_PASS",
                "--min-sdk-version",
                minSdk.toString(),
                "--v2-signing-enabled",
                "true",
                "--v3-signing-enabled",
                "true",
                "--out",
                signedApk.absolutePath,
                unsignedApk.absolutePath,
            )
        val env =
            mapOf(
                "CROW_KS_PASS" to credentials.storePassword,
                "CROW_KEY_PASS" to credentials.keyPassword,
            )
        val (rc, out) = execApkSigner(sdkTools, args, env)
        if (rc != 0) {
            throw IllegalStateException("apksigner failed (exit=$rc):\n$out")
        }
        return signedApk
    }

    /** Verifies [signedApk] using Android SDK `apksigner verify`. */
    public fun verifyApk(sdkTools: AndroidSdkTools, signedApk: File): ApkVerifyResult {
        return try {
            val (rc, out) =
                execApkSigner(sdkTools, listOf("verify", "--verbose", signedApk.absolutePath))
            ApkVerifyResult(ok = rc == 0, output = out)
        } catch (t: Throwable) {
            ApkVerifyResult(ok = false, output = t.message ?: t.toString())
        }
    }

    private fun execApkSigner(
        sdkTools: AndroidSdkTools,
        args: List<String>,
        extraEnv: Map<String, String> = emptyMap(),
    ): Pair<Int, String> {
        val jar = sdkTools.apksignerJar
        val bin = sdkTools.apksignerBin
        val cmd =
            when {
                jar != null && jar.isFile ->
                    listOf(
                        findJavaTool("java"),
                        "-cp",
                        jar.absolutePath,
                        "com.android.apksigner.ApkSignerTool",
                    ) + args
                bin != null && bin.isFile -> listOf(bin.absolutePath) + args
                else ->
                    throw IllegalStateException(
                        "Neither apksigner nor lib/apksigner.jar found under ${sdkTools.buildToolsDir}"
                    )
            }
        val pb = ProcessBuilder(cmd).redirectErrorStream(true)
        if (extraEnv.isNotEmpty()) {
            pb.environment().putAll(extraEnv)
        }
        return BuildCancellation.runTrackedProcess(pb) { proc ->
            runCatching { proc.outputStream.close() }
            val out = proc.inputStream.bufferedReader().use { it.readText() }
            val rc = proc.waitFor()
            rc to out
        }
    }

    private fun findJavaTool(name: String): String {
        val javaHome = System.getProperty("java.home").orEmpty()
        if (javaHome.isNotEmpty()) {
            val unix = File(javaHome, "bin/$name")
            if (unix.isFile) return unix.absolutePath
            val win = File(javaHome, "bin/$name.exe")
            if (win.isFile) return win.absolutePath
        }
        return name
    }
}
