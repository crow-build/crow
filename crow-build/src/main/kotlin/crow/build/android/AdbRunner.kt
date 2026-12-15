package crow.build.android

import java.io.File

/** Result of an `adb` command execution. */
public data class AdbCommandResult(
    public val ok: Boolean,
    public val exitCode: Int,
    public val output: String,
)

/** Detailed device entry parsed from `adb devices -l` (internal preflight helper). */
internal data class AdbDeviceInfo(
    val serial: String,
    val state: String,
    val model: String? = null,
) {
    val isOnline: Boolean
        get() = state == "device"

    fun formatSummary(): String =
        when {
            isOnline && !model.isNullOrBlank() -> "$serial (${model.replace('_', ' ')})"
            isOnline -> serial
            else -> "$serial ($state)"
        }
}

/**
 * What to do about a failed `adb install` whose cause a person can fix in a step, or null. The
 * output names the cause (`INSTALL_FAILED_UPDATE_INCOMPATIBLE`) but not the way out; the most
 * common one in a first app is the same `applicationId` installed with another signing key.
 */
internal fun installFailureHint(output: String, applicationId: String): String? =
    when {
        "INSTALL_FAILED_UPDATE_INCOMPATIBLE" in output ->
            "$applicationId is already installed with a different signing key (another " +
                "machine's debug key, or a release build). Uninstall it with 'adb uninstall " +
                "$applicationId' (this deletes its data), or give this app another " +
                "android.applicationId in crow.jsonc."
        "INSTALL_FAILED_VERSION_DOWNGRADE" in output ->
            "The installed $applicationId has a higher version code. Raise " +
                "android.versionCode in crow.jsonc, or uninstall it with 'adb uninstall " +
                "$applicationId' (this deletes its data)."
        "INSTALL_FAILED_OLDER_SDK" in output ->
            "The device's Android version is older than android.minSdk in crow.jsonc."
        "INSTALL_FAILED_INSUFFICIENT_STORAGE" in output -> "The device is out of storage."
        else -> null
    }

/**
 * Installs and launches APKs on connected Android devices / emulators via `adb` (`BUILD.md §6`).
 */
public class AdbRunner(
    private val adbBin: File,
    private val env: Map<String, String>? = null,
) {
    /** Backward-compatible single-argument constructor. */
    public constructor(adbBin: File) : this(adbBin, null)
    /** Lists currently connected online device serials reported by `adb devices`. */
    public fun listDevices(): List<String> {
        val res = exec(listOf("devices"))
        if (!res.ok) return emptyList()
        return parseAdbDevicesOutput(res.output)
    }

    /** Lists all connected devices (including unauthorized/offline) from `adb devices -l`. */
    internal fun listDetailedDevices(): List<AdbDeviceInfo> {
        val res = exec(listOf("devices", "-l"))
        if (!res.ok) return emptyList()
        return parseAdbDevicesLongOutput(res.output)
    }

    /** Installs [apkFile] with `adb [-s serial] install -r <apk>`. */
    public fun installApk(apkFile: File, serial: String? = null): AdbCommandResult {
        require(apkFile.isFile) { "APK not found: ${apkFile.absolutePath}" }
        return exec(withSerial(serial, listOf("install", "-r", apkFile.absolutePath)))
    }

    /** Launches [activityClass] in [applicationId] with `adb [-s serial] shell am start -n ...`. */
    public fun launchActivity(
        applicationId: String,
        activityClass: String,
        serial: String? = null,
    ): AdbCommandResult {
        validateAdbApplicationId(applicationId)
        validateAdbActivityClass(activityClass)
        val component = "$applicationId/$activityClass"
        val res = exec(withSerial(serial, listOf("shell", "am", "start", "-n", component)))
        if (res.ok && isAmStartFailure(res.output)) {
            return res.copy(ok = false)
        }
        return res
    }

    /**
     * Forwards host `tcp:<hostPort>` to the dev agent of [applicationId] on the device: its
     * abstract socket `crow-dev:<applicationId>` (`devAgentSocketName` in `crow-live-android`),
     * which only adb and the app itself may connect to.
     */
    public fun forwardToDevAgent(
        hostPort: Int,
        applicationId: String,
        serial: String? = null,
    ): AdbCommandResult {
        require(hostPort in 1..65535) { "Invalid host port $hostPort (expected 1..65535)" }
        validateAdbApplicationId(applicationId)
        return exec(withSerial(serial, devAgentForwardArgs(hostPort, applicationId)))
    }

    private fun withSerial(serial: String?, args: List<String>): List<String> =
        if (!serial.isNullOrBlank()) listOf("-s", serial) + args else args

    private fun exec(args: List<String>): AdbCommandResult {
        val pb = ProcessBuilder(listOf(adbBin.absolutePath) + args).redirectErrorStream(true)
        if (!env.isNullOrEmpty()) {
            val pbEnv = pb.environment()
            for (key in AdbDirectSocket.ADB_ENV_KEYS) {
                val value = env[key]
                if (!value.isNullOrBlank()) {
                    pbEnv[key] = value
                }
            }
        }
        return BuildCancellation.runTrackedProcess(pb) { proc ->
            runCatching { proc.outputStream.close() }
            val out = proc.inputStream.bufferedReader().use { it.readText() }
            val rc = proc.waitFor()
            AdbCommandResult(ok = rc == 0, exitCode = rc, output = out.trim())
        }
    }
}

private val VALID_ADB_APP_ID = Regex("""^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+$""")
// Intentionally excludes '$' because `adb shell` evaluates arguments through the device's
// /system/bin/sh.
private val VALID_ADB_ACTIVITY_CLASS =
    Regex("""^\.?[A-Za-z_][A-Za-z0-9_]*(\.[A-Za-z_][A-Za-z0-9_]*)*$""")
private val ADB_WHITESPACE = Regex("""\s+""")

internal fun isAmStartFailure(output: String): Boolean =
    output.lineSequence().any { raw ->
        val line = raw.trim()
        line.startsWith("Error:") ||
            line.startsWith("Error type ") ||
            line.startsWith("Exception occurred while executing") ||
            line.startsWith("java.lang.SecurityException:")
    }

internal fun parseAdbDevicesOutput(output: String): List<String> =
    parseAdbDevicesLongOutput(output).filter { it.isOnline }.map { it.serial }

internal fun parseAdbDevicesLongOutput(output: String): List<AdbDeviceInfo> =
    output
        .lineSequence()
        .map { it.trim() }
        .mapNotNull { line ->
            if (line.isEmpty() || line.startsWith("List of devices") || line.startsWith("*")) {
                return@mapNotNull null
            }
            val parts = line.split(ADB_WHITESPACE)
            if (parts.size < 2) return@mapNotNull null
            val model =
                parts
                    .drop(2)
                    .firstOrNull { it.startsWith("model:") }
                    ?.removePrefix("model:")
                    ?.takeIf { it.isNotBlank() }
            AdbDeviceInfo(serial = parts[0], state = parts[1], model = model)
        }
        .toList()

/** `forward tcp:<hostPort> localabstract:crow-dev:<applicationId>`. */
internal fun devAgentForwardArgs(hostPort: Int, applicationId: String): List<String> =
    listOf("forward", "tcp:$hostPort", "localabstract:crow-dev:$applicationId")

internal fun validateAdbApplicationId(applicationId: String) {
    require(VALID_ADB_APP_ID.matches(applicationId)) {
        "Invalid Android applicationId '$applicationId'"
    }
}

internal fun validateAdbActivityClass(activityClass: String) {
    require(VALID_ADB_ACTIVITY_CLASS.matches(activityClass)) {
        "Invalid Android activity class name '$activityClass'"
    }
}
