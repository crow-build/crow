package crow.build.android

import crow.build.resolve.MavenResolver
import java.io.File
import java.util.Properties

/** Resolved Android SDK tool paths required for zero-AGP Android builds (`BUILD.md §6`). */
public data class AndroidSdkTools(
    public val sdkDir: File,
    public val buildToolsVersion: String,
    public val buildToolsDir: File,
    public val aapt2: File,
    public val d8Jar: File,
    public val apksignerBin: File?,
    public val apksignerJar: File?,
    public val adb: File?,
) {
    /**
     * Locates the exact Android platform JAR:
     * - When [compileSdkMinor] > 0: `platforms/android-<compileSdk>.<compileSdkMinor>/android.jar`.
     * - When [compileSdkMinor] == 0: `platforms/android-<compileSdk>/android.jar`, or
     *   `platforms/android-<compileSdk>.0/android.jar` when the integer folder is absent.
     */
    public fun androidJar(compileSdk: Int, compileSdkMinor: Int = 0): File {
        val platformsDir = File(sdkDir, "platforms")
        val targetName =
            if (compileSdkMinor > 0) "android-$compileSdk.$compileSdkMinor"
            else "android-$compileSdk"
        val exact = File(platformsDir, "$targetName/android.jar")
        if (exact.isFile) return exact

        if (compileSdkMinor == 0) {
            val zeroMinor = File(platformsDir, "android-$compileSdk.0/android.jar")
            if (zeroMinor.isFile) return zeroMinor
        }

        val installed =
            platformsDir
                .listFiles()
                ?.filter { it.isDirectory && File(it, "android.jar").isFile }
                ?.map { it.name }
                ?.sorted()
                .orEmpty()
        throw IllegalStateException(
            "Android platform $targetName not found under ${platformsDir.absolutePath}. " +
                "Installed platforms: ${if (installed.isEmpty()) "<none>" else installed.joinToString()}"
        )
    }
}

/**
 * Discovers the local Android SDK (`ANDROID_HOME`, `ANDROID_SDK_ROOT`, `local.properties`, or OS
 * default locations) and selects the highest installed Build-Tools version.
 */
public object AndroidSdkLocator {
    private val isWindows: Boolean =
        System.getProperty("os.name").orEmpty().lowercase().contains("win")

    /**
     * Resolves [AndroidSdkTools] or throws [IllegalStateException] with actionable remediation
     * hints.
     */
    public fun locate(
        projectDir: File? = null,
        explicitSdkDir: File? = null,
        env: Map<String, String> = System.getenv(),
        userHome: String = System.getProperty("user.home").orEmpty(),
    ): AndroidSdkTools {
        val sdkDir =
            if (explicitSdkDir != null) {
                if (!explicitSdkDir.isDirectory) {
                    throw IllegalStateException(
                        "Explicit Android SDK directory not found: ${explicitSdkDir.absolutePath}"
                    )
                }
                explicitSdkDir
            } else {
                findSdkDir(projectDir, env, userHome)
                    ?: throw IllegalStateException(
                        "Android SDK not found. Set ANDROID_HOME or ANDROID_SDK_ROOT to a valid Android SDK directory."
                    )
            }

        val buildToolsRoot = File(sdkDir, "build-tools")
        val candidates =
            buildToolsRoot
                .takeIf { it.isDirectory }
                ?.listFiles()
                ?.filter { it.isDirectory }
                ?.sortedWith { a, b -> MavenResolver.compareVersions(b.name, a.name) }
                .orEmpty()

        val (selectedDir, aapt2) =
            candidates.firstNotNullOfOrNull { dir ->
                val exe = findExe(dir, "aapt2")
                if (exe != null && File(dir, "lib/d8.jar").isFile) dir to exe else null
            }
                ?: throw IllegalStateException(
                    "No usable Android Build-Tools (with aapt2 and lib/d8.jar) found under ${buildToolsRoot.absolutePath}. " +
                        "Install Android SDK Build-Tools (e.g. 36.0.0) via sdkmanager."
                )

        val d8Jar = File(selectedDir, "lib/d8.jar")
        val apksignerBin = findExe(selectedDir, "apksigner")
        val apksignerJar = File(selectedDir, "lib/apksigner.jar").takeIf { it.isFile }
        val adb = findExe(File(sdkDir, "platform-tools"), "adb")

        return AndroidSdkTools(
            sdkDir = sdkDir,
            buildToolsVersion = selectedDir.name,
            buildToolsDir = selectedDir,
            aapt2 = aapt2,
            d8Jar = d8Jar,
            apksignerBin = apksignerBin,
            apksignerJar = apksignerJar,
            adb = adb,
        )
    }

    /** Finds the Android SDK directory without throwing, or returns `null` if unavailable. */
    public fun findSdkDir(
        projectDir: File? = null,
        env: Map<String, String> = System.getenv(),
        userHome: String = System.getProperty("user.home").orEmpty(),
    ): File? {
        if (projectDir != null) {
            val localProps = File(projectDir, "local.properties")
            if (localProps.isFile) {
                val props = Properties()
                runCatching { localProps.inputStream().use(props::load) }
                val raw = props.getProperty("sdk.dir")?.trim()
                if (!raw.isNullOrEmpty()) {
                    val f = File(raw)
                    if (f.isDirectory) return f
                }
            }
        }
        for (key in listOf("ANDROID_HOME", "ANDROID_SDK_ROOT")) {
            val p = env[key]?.trim()
            if (!p.isNullOrEmpty()) {
                val f = File(p)
                if (f.isDirectory) return f
            }
        }
        if (userHome.isNotBlank()) {
            for (rel in listOf("Library/Android/sdk", "Android/Sdk", "AppData/Local/Android/Sdk")) {
                val f = File(userHome, rel)
                if (f.isDirectory) return f
            }
        }
        return null
    }

    private fun findExe(dir: File, baseName: String): File? {
        if (!dir.isDirectory) return null
        val names =
            if (isWindows) listOf("$baseName.exe", "$baseName.bat", baseName) else listOf(baseName)
        return names.map { File(dir, it) }.firstOrNull { it.isFile }
    }
}
