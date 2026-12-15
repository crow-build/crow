package crow.build.android

import crow.build.daemon.MemoryProfile
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Packages signed Android App Bundles (`.aab`) and optional universal `.apks` sets using pinned
 * `bundletool` 1.18.3 (`AGENTIC-CLOUD.md §5.6`).
 *
 * All signing credentials are passed exclusively through environment variables (`-storepass:env` /
 * `-keypass:env` for `jarsigner` and `--ks-pass=env:` / `--key-pass=env:` for `bundletool`), never
 * in command-line arguments.
 */
public object AabPackager {
    private const val BUNDLED_PROGUARD_RESOURCE: String =
        "/crow/build/android/proguard-android-optimize.txt"

    /**
     * Extracts Crow's bundled AGP 9.0.1 `proguard-android-optimize.txt` (Apache-2.0) into
     * [targetDir] so `InProcessR8` applies standard Android optimization & keep rules.
     */
    public fun extractBundledProguardRules(targetDir: File): File {
        targetDir.mkdirs()
        val out = File(targetDir, "proguard-android-optimize.txt")
        val stream =
            AabPackager::class.java.getResourceAsStream(BUNDLED_PROGUARD_RESOURCE)
                ?: throw IllegalStateException(
                    "Missing bundled resource $BUNDLED_PROGUARD_RESOURCE in crow-build"
                )
        stream.use { inp -> out.writeBytes(inp.readBytes()) }
        return out
    }

    /**
     * Builds the `base.zip` module archive expected by `bundletool build-bundle`:
     * - `manifest/AndroidManifest.xml` (proto XML from `aapt2 link --proto-format`)
     * - `resources.pb`, `res/`, `assets/`
     * - `dex/classes.dex` (and multidex siblings)
     * - `lib/<abi>/` native shared libraries
     * - `root/` library Java resources (`META-INF/services/`, `kotlin/` builtins, `.version`,
     *   `DebugProbesKt.bin`, with service provider files merged line-by-line)
     */
    public fun buildBaseModuleZip(
        protoApk: File,
        dexFiles: List<File>,
        nativeLibDirs: List<File>,
        libraryJars: List<File>,
        outputZip: File,
    ): File {
        require(protoApk.isFile) { "Proto resource archive not found: ${protoApk.absolutePath}" }
        require(dexFiles.isNotEmpty()) { "At least one classes.dex is required to build an AAB" }
        outputZip.parentFile?.mkdirs()
        if (outputZip.exists()) outputZip.delete()

        val writtenPaths = HashSet<String>()
        val mergedServices = LinkedHashMap<String, LinkedHashSet<String>>()

        ZipOutputStream(outputZip.outputStream().buffered()).use { zos ->
            // 1. Copy proto manifest, resources.pb, res/**, and assets/** from aapt2 --proto-format.
            ZipFile(protoApk).use { zf ->
                val entries = zf.entries()
                while (entries.hasMoreElements()) {
                    val e = entries.nextElement()
                    if (e.isDirectory) continue
                    val targetPath =
                        when {
                            e.name == "AndroidManifest.xml" -> "manifest/AndroidManifest.xml"
                            e.name == "resources.pb" -> "resources.pb"
                            e.name.startsWith("res/") -> e.name
                            e.name.startsWith("assets/") -> e.name
                            else -> continue
                        }
                    if (writtenPaths.add(targetPath)) {
                        zos.putNextEntry(ZipEntry(targetPath))
                        zf.getInputStream(e).use { it.copyTo(zos) }
                        zos.closeEntry()
                    }
                }
            }

            // 2. Package DEX files under dex/.
            for (dex in dexFiles.sortedBy { it.name }) {
                if (!dex.isFile) continue
                val targetPath = "dex/${dex.name}"
                if (writtenPaths.add(targetPath)) {
                    zos.putNextEntry(ZipEntry(targetPath))
                    dex.inputStream().use { it.copyTo(zos) }
                    zos.closeEntry()
                }
            }

            // 3. Package native libraries under lib/<abi>/*.so.
            for (libRoot in nativeLibDirs) {
                if (!libRoot.isDirectory) continue
                libRoot
                    .walkTopDown()
                    .filter { it.isFile && it.extension == "so" }
                    .sortedBy { it.canonicalPath }
                    .forEach { soFile ->
                        val rel = soFile.relativeTo(libRoot).path.replace(File.separatorChar, '/')
                        val targetPath = if (rel.startsWith("lib/")) rel else "lib/$rel"
                        if (writtenPaths.add(targetPath)) {
                            zos.putNextEntry(ZipEntry(targetPath))
                            soFile.inputStream().use { it.copyTo(zos) }
                            zos.closeEntry()
                        }
                    }
            }

            // 4. Package library Java resources under root/** (merging META-INF/services/*).
            for (jar in libraryJars) {
                if (!jar.isFile || !jar.name.endsWith(".jar", ignoreCase = true)) continue
                runCatching {
                    ZipFile(jar).use { zf ->
                        val entries = zf.entries()
                        while (entries.hasMoreElements()) {
                            val e = entries.nextElement()
                            if (e.isDirectory) continue
                            val name = e.name
                            if (!isPackageableJavaResource(name)) continue
                            if (name.startsWith("META-INF/services/")) {
                                val lines =
                                    zf.getInputStream(e).bufferedReader().use { it.readLines() }
                                val bucket =
                                    mergedServices.computeIfAbsent(name) { LinkedHashSet() }
                                for (line in lines) {
                                    val trimmed = line.trim()
                                    if (trimmed.isNotEmpty() && !trimmed.startsWith("#")) {
                                        bucket.add(trimmed)
                                    }
                                }
                                continue
                            }
                            val targetPath = "root/$name"
                            if (writtenPaths.add(targetPath)) {
                                zos.putNextEntry(ZipEntry(targetPath))
                                zf.getInputStream(e).use { it.copyTo(zos) }
                                zos.closeEntry()
                            }
                        }
                    }
                }
            }

            for ((servicePath, impls) in mergedServices) {
                if (impls.isEmpty()) continue
                val targetPath = "root/$servicePath"
                if (writtenPaths.add(targetPath)) {
                    zos.putNextEntry(ZipEntry(targetPath))
                    zos.write((impls.joinToString("\n") + "\n").encodeToByteArray())
                    zos.closeEntry()
                }
            }
        }
        return outputZip
    }

    /** Writes `BundleConfig.json` enforcing uncompressed 16 KB page-aligned native libraries. */
    public fun writeBundleConfig(outputFile: File): File {
        outputFile.parentFile?.mkdirs()
        outputFile.writeText(
            """
            {
              "bundletool": {
                "version": "${BundletoolToolchain.VERSION}"
              },
              "optimizations": {
                "splitsConfig": {
                  "splitDimension": [
                    { "value": "ABI", "negate": false },
                    { "value": "SCREEN_DENSITY", "negate": false },
                    { "value": "LANGUAGE", "negate": false }
                  ]
                },
                "uncompressNativeLibraries": {
                  "enabled": true,
                  "alignment": "PAGE_ALIGNMENT_16K"
                },
                "uncompressDexFiles": {
                  "enabled": true
                }
              },
              "compression": {
                "uncompressedGlob": [
                  "**/*.so",
                  "assets/crow-symbols/*.ttf"
                ]
              }
            }
            """.trimIndent() + "\n"
        )
        return outputFile
    }

    /** Runs pinned `bundletool build-bundle` and signs the resulting `.aab` with `jarsigner`. */
    public fun buildSignedAab(
        baseModuleZip: File,
        bundleConfigJson: File,
        outputAab: File,
        signing: KeystoreCredentials,
        cacheDir: File,
        locked: Boolean = false,
        onProgress: (String) -> Unit = {},
    ): File {
        val bundletoolJar =
            BundletoolToolchain.ensureJar(
                cacheDir = cacheDir,
                locked = locked,
                onProgress = onProgress,
            )
        outputAab.parentFile?.mkdirs()
        val unsignedAab = File(outputAab.parentFile, "${outputAab.name}.unsigned.aab")
        if (unsignedAab.exists()) unsignedAab.delete()
        if (outputAab.exists()) outputAab.delete()

        try {
            runBundletool(
                bundletoolJar = bundletoolJar,
                args =
                    listOf(
                        "build-bundle",
                        "--modules=${baseModuleZip.absolutePath}",
                        "--output=${unsignedAab.absolutePath}",
                        "--config=${bundleConfigJson.absolutePath}",
                    ),
            )
            signBundleWithJarsigner(unsignedAab, outputAab, signing)
            return outputAab
        } finally {
            if (unsignedAab.exists()) runCatching { unsignedAab.delete() }
        }
    }

    /** Runs pinned `bundletool build-apks --mode=universal` to produce a sideloadable `.apks` set. */
    public fun buildUniversalApks(
        aabFile: File,
        outputApks: File,
        signing: KeystoreCredentials,
        cacheDir: File,
        locked: Boolean = false,
    ): File {
        val bundletoolJar = BundletoolToolchain.ensureJar(cacheDir = cacheDir, locked = locked)
        outputApks.parentFile?.mkdirs()
        if (outputApks.exists()) outputApks.delete()
        // bundletool 1.18.3 accepts only `pass:` or `file:` (not `env:`); use `0600` temp files
        // inside a `0700` directory deleted in finally so passwords never appear in argv.
        val passDir = java.nio.file.Files.createTempDirectory("crow-bt-pass-").toFile()
        runCatching {
            java.nio.file.Files.setPosixFilePermissions(
                passDir.toPath(),
                setOf(
                    java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                    java.nio.file.attribute.PosixFilePermission.OWNER_WRITE,
                    java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE,
                ),
            )
        }
        val ksPassFile = File(passDir, "ks.pass")
        val keyPassFile = File(passDir, "key.pass")
        try {
            ksPassFile.writeText(signing.storePassword)
            keyPassFile.writeText(signing.keyPassword)
            val filePerms =
                setOf(
                    java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                    java.nio.file.attribute.PosixFilePermission.OWNER_WRITE,
                )
            runCatching { java.nio.file.Files.setPosixFilePermissions(ksPassFile.toPath(), filePerms) }
            runCatching { java.nio.file.Files.setPosixFilePermissions(keyPassFile.toPath(), filePerms) }
            runBundletool(
                bundletoolJar = bundletoolJar,
                args =
                    listOf(
                        "build-apks",
                        "--bundle=${aabFile.absolutePath}",
                        "--output=${outputApks.absolutePath}",
                        "--mode=universal",
                        "--overwrite",
                        "--ks=${signing.keystoreFile.absolutePath}",
                        "--ks-pass=file:${ksPassFile.absolutePath}",
                        "--ks-key-alias=${signing.keyAlias}",
                        "--key-pass=file:${keyPassFile.absolutePath}",
                    ),
            )
            return outputApks
        } finally {
            runCatching { ksPassFile.delete() }
            runCatching { keyPassFile.delete() }
            runCatching { passDir.deleteRecursively() }
        }
    }

    /** Runs `bundletool dump <target> --bundle=<aab>` and returns stdout text. */
    public fun dumpBundle(
        aabFile: File,
        target: String,
        cacheDir: File,
        extraArgs: List<String> = emptyList(),
    ): String {
        val bundletoolJar = BundletoolToolchain.ensureJar(cacheDir = cacheDir)
        return runBundletool(
            bundletoolJar = bundletoolJar,
            args = listOf("dump", target, "--bundle=${aabFile.absolutePath}") + extraArgs,
        )
    }

    internal fun isPackageableJavaResource(name: String): Boolean {
        if (name.endsWith(".class") || name.endsWith("/")) return false
        if (name == "META-INF/MANIFEST.MF") return false
        if (name.startsWith("META-INF/")) {
            val upper = name.uppercase()
            if (
                upper.endsWith(".SF") ||
                    upper.endsWith(".RSA") ||
                    upper.endsWith(".DSA") ||
                    upper.endsWith(".EC") ||
                    upper.endsWith(".MF") ||
                    upper.startsWith("META-INF/MAVEN/") ||
                    upper.startsWith("META-INF/PROGUARD/") ||
                    upper.startsWith("META-INF/COM.ANDROID.TOOLS/") ||
                    upper == "META-INF/LICENSE" ||
                    upper == "META-INF/LICENSE.TXT" ||
                    upper == "META-INF/NOTICE" ||
                    upper == "META-INF/NOTICE.TXT" ||
                    upper == "META-INF/AL2.0" ||
                    upper == "META-INF/LGPL2.1" ||
                    upper.endsWith(".KOTLIN_MODULE")
            ) {
                return false
            }
        }
        return true
    }

    private fun signBundleWithJarsigner(
        unsignedAab: File,
        signedAab: File,
        signing: KeystoreCredentials,
    ) {
        val jarsigner = resolveJdkTool("jarsigner")
        val cmd =
            listOf(
                jarsigner.absolutePath,
                "-sigalg",
                "SHA256withRSA",
                "-digestalg",
                "SHA-256",
                "-keystore",
                signing.keystoreFile.absolutePath,
                "-storepass:env",
                "CROW_KS_PASS",
                "-keypass:env",
                "CROW_KEY_PASS",
                "-signedjar",
                signedAab.absolutePath,
                unsignedAab.absolutePath,
                signing.keyAlias,
            )
        val pb = ProcessBuilder(cmd).redirectErrorStream(true)
        pb.environment()["CROW_KS_PASS"] = signing.storePassword
        pb.environment()["CROW_KEY_PASS"] = signing.keyPassword
        val (rc, out) =
            BuildCancellation.runTrackedProcess(pb) { proc ->
                runCatching { proc.outputStream.close() }
                val text = proc.inputStream.bufferedReader().use { it.readText() }
                proc.waitFor() to text
            }
        if (rc != 0 || !signedAab.isFile) {
            throw IllegalStateException("jarsigner failed (exit=$rc):\n$out")
        }
    }

    private fun runBundletool(
        bundletoolJar: File,
        args: List<String>,
        extraEnv: Map<String, String> = emptyMap(),
    ): String {
        val javaBin = resolveJdkTool("java")
        val memFlags = MemoryProfile.workerJvmFlags(MemoryProfile.current(), shortLived = true)
        val cmd = buildList {
            add(javaBin.absolutePath)
            addAll(memFlags)
            add("-Djava.awt.headless=true")
            add("-jar")
            add(bundletoolJar.absolutePath)
            addAll(args)
        }
        val pb = ProcessBuilder(cmd).redirectErrorStream(true)
        for ((k, v) in extraEnv) {
            pb.environment()[k] = v
        }
        val (rc, out) =
            BuildCancellation.runTrackedProcess(pb) { proc ->
                runCatching { proc.outputStream.close() }
                val text = proc.inputStream.bufferedReader().use { it.readText() }
                proc.waitFor() to text
            }
        if (rc != 0) {
            throw IllegalStateException("bundletool failed (exit=$rc):\n$out")
        }
        return out
    }

    internal fun resolveJdkTool(toolName: String): File {
        val javaHome = System.getProperty("java.home")
        val isWin = System.getProperty("os.name").orEmpty().lowercase().contains("win")
        val suffix = if (isWin) ".exe" else ""
        val direct = File(javaHome, "bin/$toolName$suffix")
        if (direct.isFile) return direct
        val parentBin = File(File(javaHome).parentFile ?: File(javaHome), "bin/$toolName$suffix")
        if (parentBin.isFile) return parentBin
        val onPath =
            System.getenv("PATH").orEmpty().split(File.pathSeparatorChar).asSequence()
                .filter { it.isNotBlank() }
                .map { File(it, "$toolName$suffix") }
                .firstOrNull { it.isFile && it.canExecute() }
        return onPath
            ?: throw IllegalStateException(
                "'$toolName' was not found next to the running Java ($javaHome) or on PATH. " +
                    "Install a full JDK 17+ (a JRE has no jarsigner), or run 'crow setup'."
            )
    }
}
