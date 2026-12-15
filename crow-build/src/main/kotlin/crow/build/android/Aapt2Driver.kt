package crow.build.android

import crow.build.resolve.UnpackedAar
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicLong

/**
 * Output of `aapt2 link` (`base.apk` containing compiled resources + binary manifest, `R.txt`, and
 * optional keep rules).
 */
public data class Aapt2LinkResult(
    public val baseApk: File,
    public val rTxt: File,
    public val proguardRules: File? = null,
)

/**
 * Drives the local Android SDK `aapt2` binary for resource compilation and linking (`BUILD.md §6`).
 */
public class Aapt2Driver(
    private val aapt2Bin: File,
    private val cacheDir: File,
) {
    /**
     * Compiles [resDir] into a `.zip` of `.flat` compiled resources under [outputFile]. Returns
     * `null` if [resDir] is absent or contains no files.
     */
    public fun compileResDir(resDir: File, outputFile: File): File? {
        if (!resDir.isDirectory) return null
        val hasFiles = resDir.walkTopDown().any { it.isFile && !it.name.startsWith(".") }
        if (!hasFiles) return null
        outputFile.parentFile?.mkdirs()
        if (outputFile.exists()) outputFile.delete()
        runAapt2(listOf("compile", "--dir", resDir.absolutePath, "-o", outputFile.absolutePath))
        return outputFile
    }

    /**
     * Compiles an unpacked AAR's `res/` once per SHA-256 and `aapt2` version into Crow's global
     * cache (`<cacheDir>/aapt2/<aapt2Version>/<sha256>.zip`).
     */
    public fun compileCachedAarRes(aar: UnpackedAar): File? {
        val resDir = aar.resDir ?: return null
        val toolKey = aapt2CacheKey()
        val normalizedSha = aar.sha256.lowercase()
        val cached = File(cacheDir, "aapt2/$toolKey/$normalizedSha.zip")
        if (cached.isFile && cached.length() > 0L) return cached
        val tmp =
            File(
                cacheDir,
                "aapt2/$toolKey/$normalizedSha.tmp-${ProcessHandle.current().pid()}-${tmpCounter.incrementAndGet()}.zip",
            )
        try {
            val built = compileResDir(resDir, tmp) ?: return null
            cached.parentFile?.mkdirs()
            try {
                Files.move(
                    built.toPath(),
                    cached.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(built.toPath(), cached.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            return cached
        } finally {
            if (tmp.exists()) runCatching { tmp.delete() }
        }
    }

    private fun aapt2CacheKey(): String {
        val parentName = aapt2Bin.parentFile?.name.orEmpty()
        val versionPart = if (SAFE_KEY.matches(parentName)) parentName else "bin"
        return "$versionPart-${aapt2Bin.length()}-${aapt2Bin.lastModified()}"
    }

    /**
     * Links [mergedManifest] and [compiledResourceArchives] against [androidJar], producing
     * [outputApk] (`resources.ap_` / `base.apk`), [rTxtOut] (`R.txt`), and optionally
     * [proguardRulesOut] (`--proguard` keep rules for `InProcessR8`).
     *
     * [compiledResourceArchives] are in priority order, lowest first (libraries in
     * [resourcePriorityOrder], then the app): each is an overlay (`-R`), so when two define the
     * same resource the later one wins, as in AGP's resource merge, instead of failing the link.
     */
    public fun link(
        androidJar: File,
        mergedManifest: File,
        compiledResourceArchives: List<File>,
        outputApk: File,
        rTxtOut: File,
        minSdk: Int,
        targetSdk: Int,
        versionCode: Int,
        versionName: String,
        extraPackages: List<String> = emptyList(),
        proguardRulesOut: File? = null,
        assetsDirs: List<File> = emptyList(),
    ): Aapt2LinkResult =
        link(
            androidJar = androidJar,
            mergedManifest = mergedManifest,
            compiledResourceArchives = compiledResourceArchives,
            outputApk = outputApk,
            rTxtOut = rTxtOut,
            minSdk = minSdk,
            targetSdk = targetSdk,
            versionCode = versionCode,
            versionName = versionName,
            extraPackages = extraPackages,
            proguardRulesOut = proguardRulesOut,
            assetsDirs = assetsDirs,
            protoFormat = false,
        )

    /** Links compiled resources into binary APK or protobuf-format (`--proto-format`) AAB input. */
    public fun link(
        androidJar: File,
        mergedManifest: File,
        compiledResourceArchives: List<File>,
        outputApk: File,
        rTxtOut: File,
        minSdk: Int,
        targetSdk: Int,
        versionCode: Int,
        versionName: String,
        extraPackages: List<String> = emptyList(),
        proguardRulesOut: File? = null,
        assetsDirs: List<File> = emptyList(),
        protoFormat: Boolean,
    ): Aapt2LinkResult {
        outputApk.parentFile?.mkdirs()
        rTxtOut.parentFile?.mkdirs()
        proguardRulesOut?.parentFile?.mkdirs()
        if (outputApk.exists()) outputApk.delete()
        if (rTxtOut.exists()) rTxtOut.delete()
        if (proguardRulesOut != null && proguardRulesOut.exists()) proguardRulesOut.delete()

        val cmd =
            ArrayList<String>().apply {
                add("link")
                if (protoFormat) {
                    add("--proto-format")
                }
                add("-I")
                add(androidJar.absolutePath)
                add("--manifest")
                add(mergedManifest.absolutePath)
                add("--min-sdk-version")
                add(minSdk.toString())
                add("--target-sdk-version")
                add(targetSdk.toString())
                add("--version-code")
                add(versionCode.toString())
                add("--version-name")
                add(versionName)
                add("--output-text-symbols")
                add(rTxtOut.absolutePath)
                if (proguardRulesOut != null) {
                    add("--proguard")
                    add(proguardRulesOut.absolutePath)
                }
                add("--auto-add-overlay")
                for (pkg in extraPackages.distinct()) {
                    if (pkg.isNotBlank()) {
                        add("--extra-packages")
                        add(pkg)
                    }
                }
                for (assetsDir in assetsDirs) {
                    if (assetsDir.isDirectory) {
                        add("-A")
                        add(assetsDir.absolutePath)
                    }
                }
                add("-o")
                add(outputApk.absolutePath)
                for (archive in compiledResourceArchives) {
                    if (archive.isFile) {
                        add("-R")
                        add(archive.absolutePath)
                    }
                }
            }
        runAapt2(cmd)
        if (!rTxtOut.isFile) {
            // aapt2 may omit R.txt if there are zero resources; create an empty file for downstream
            // stages.
            rTxtOut.writeText("")
        }
        return Aapt2LinkResult(
            baseApk = outputApk,
            rTxt = rTxtOut,
            proguardRules = proguardRulesOut?.takeIf { it.isFile },
        )
    }

    private fun runAapt2(args: List<String>) {
        val full = listOf(aapt2Bin.absolutePath) + args
        val pb = ProcessBuilder(full).redirectErrorStream(true)
        val (rc, output) =
            BuildCancellation.runTrackedProcess(pb) { proc ->
                runCatching { proc.outputStream.close() }
                val text = proc.inputStream.bufferedReader().use { it.readText() }
                proc.waitFor() to text
            }
        if (rc != 0) {
            throw IllegalStateException(
                "aapt2 failed (exit=$rc):\nCommand: ${full.joinToString(" ")}\n$output"
            )
        }
    }

    private companion object {
        private val tmpCounter = AtomicLong(0L)
        private val SAFE_KEY = Regex("""[A-Za-z0-9._-]+""")
    }
}
