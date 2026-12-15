package crow.build.android

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.security.SecureRandom
import java.util.Base64

/**
 * Result of generating a new upload keystore via `crow keys new` (`AGENTIC-CLOUD.md §5.6`).
 *
 * [password] is for in-process callers only. Nothing a command prints carries it or the keystore:
 * on an agent's machine, stdout is the model transcript.
 */
public data class GeneratedUploadKeystore(
    public val keystoreFile: File,
    public val alias: String,
    public val password: String,
    /** `0600` properties file next to the keystore holding its signing credentials. */
    public val credentialsFile: File,
    public val certPem: String,
    /**
     * A `fly secrets set` command that reads the keystore and passwords from [keystoreFile] and
     * [credentialsFile] when run, so the secrets never appear in output or shell history.
     */
    public val flySecretsCommand: String,
) {
    override fun toString(): String =
        "GeneratedUploadKeystore(keystoreFile=$keystoreFile, alias=$alias, password=<redacted>, " +
            "credentialsFile=$credentialsFile)"
}

/**
 * Generates and inspects Android Play upload keystores (`crow keys new` and `crow keys export-cert`,
 * `AGENTIC-CLOUD.md §5.6`). Passwords always flow to `keytool` via `-storepass:env` / `-keypass:env`
 * and never appear on process command lines.
 */
public object KeystoreManager {
    public const val DEFAULT_ALIAS: String = "upload"
    private val rng = SecureRandom()

    /**
     * Generates a 2048-bit RSA upload keystore (valid 10,000 days) at
     * `<crowHome>/keys/<applicationId>.jks` (or [outputFile] if explicitly given) with `0700` dir
     * and `0600` file permissions.
     */
    public fun createUploadKeystore(
        applicationId: String,
        crowHome: File,
        alias: String = DEFAULT_ALIAS,
        dname: String = "CN=$applicationId, O=Crow App",
        password: String? = null,
        outputFile: File? = null,
        overwrite: Boolean = false,
    ): GeneratedUploadKeystore {
        validateAdbApplicationId(applicationId)
        val keysDir = File(crowHome, "keys")
        keysDir.mkdirs()
        setPosixPermsBestEffort(keysDir, dir = true)

        val dest = outputFile ?: File(keysDir, "$applicationId.jks")
        if (dest.exists() && !overwrite) {
            throw IllegalStateException(
                "Upload keystore already exists at ${dest.absolutePath}. Pass --overwrite to replace it (never overwrite a key already registered with Google Play!)."
            )
        }
        dest.parentFile?.mkdirs()
        val credentials = File(dest.parentFile, dest.name.substringBeforeLast('.') + ".properties")
        if (dest.exists()) dest.delete()
        // Only reachable with overwrite: the old credentials describe the replaced key.
        if (credentials.exists()) credentials.delete()

        val actualPass = password?.takeIf { it.length >= 6 } ?: generateStrongPassword()
        val keytool = AabPackager.resolveJdkTool("keytool")
        val cmd =
            listOf(
                keytool.absolutePath,
                "-genkeypair",
                "-v",
                "-keystore",
                dest.absolutePath,
                "-storetype",
                "PKCS12",
                "-storepass:env",
                "CROW_KS_PASS",
                "-keypass:env",
                "CROW_KEY_PASS",
                "-alias",
                alias,
                "-keyalg",
                "RSA",
                "-keysize",
                "2048",
                "-validity",
                "10000",
                "-dname",
                dname,
            )
        val pb = ProcessBuilder(cmd).redirectErrorStream(true)
        pb.environment()["CROW_KS_PASS"] = actualPass
        pb.environment()["CROW_KEY_PASS"] = actualPass
        val (rc, out) =
            BuildCancellation.runTrackedProcess(pb) { proc ->
                runCatching { proc.outputStream.close() }
                val text = proc.inputStream.bufferedReader().use { it.readText() }
                proc.waitFor() to text
            }
        if (rc != 0 || !dest.isFile) {
            throw IllegalStateException("keytool -genkeypair failed (exit=$rc):\n$out")
        }
        setPosixPermsBestEffort(dest, dir = false)

        val certPem =
            exportUploadCertificate(
                keystoreFile = dest,
                alias = alias,
                storePassword = actualPass,
            )
        writeSigningProperties(credentials, dest, alias, actualPass)
        val ks = shellQuote(dest.absolutePath)
        val props = shellQuote(credentials.absolutePath)
        val flyCmd =
            "fly secrets set " +
                "CROW_RELEASE_STORE_BASE64=\"\$(base64 < $ks | tr -d '\\n')\" " +
                "CROW_RELEASE_STORE_PASSWORD=\"\$(sed -n 's/^storePassword=//p' $props)\" " +
                "CROW_RELEASE_KEY_ALIAS=${shellQuote(alias)} " +
                "CROW_RELEASE_KEY_PASSWORD=\"\$(sed -n 's/^keyPassword=//p' $props)\""
        return GeneratedUploadKeystore(
            keystoreFile = dest,
            alias = alias,
            password = actualPass,
            credentialsFile = credentials,
            certPem = certPem,
            flySecretsCommand = flyCmd,
        )
    }

    /**
     * Writes `storeFile`, `storePassword`, `keyAlias` and `keyPassword` for [keystoreFile] to
     * [target] with `0600` permissions: the format `keystore.properties` uses, which both the
     * zero-Gradle release lane and `build-logic` read. Refuses to replace an existing [target].
     */
    public fun writeSigningProperties(
        target: File,
        keystoreFile: File,
        alias: String,
        password: String,
    ) {
        check(!target.exists()) { "Refusing to overwrite ${target.absolutePath}" }
        target.parentFile?.mkdirs()
        // Create it empty with 0600 before any secret is written into it.
        Files.createFile(target.toPath())
        setPosixPermsBestEffort(target, dir = false)
        val props = java.util.Properties()
        props["storeFile"] = keystoreFile.absolutePath
        props["storePassword"] = password
        props["keyAlias"] = alias
        props["keyPassword"] = password
        target.outputStream().use { props.store(it, "Release signing for ${keystoreFile.name}. Never commit this file.") }
    }

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    /** Exports the RFC 7468 PEM upload certificate from [keystoreFile] via `keytool -exportcert -rfc`. */
    public fun exportUploadCertificate(
        keystoreFile: File,
        alias: String,
        storePassword: String,
        outFile: File? = null,
    ): String {
        require(keystoreFile.isFile) { "Keystore not found: ${keystoreFile.absolutePath}" }
        val keytool = AabPackager.resolveJdkTool("keytool")
        val cmd =
            listOf(
                keytool.absolutePath,
                "-exportcert",
                "-rfc",
                "-keystore",
                keystoreFile.absolutePath,
                "-storepass:env",
                "CROW_KS_PASS",
                "-alias",
                alias,
            )
        val pb = ProcessBuilder(cmd).redirectErrorStream(true)
        pb.environment()["CROW_KS_PASS"] = storePassword
        val (rc, out) =
            BuildCancellation.runTrackedProcess(pb) { proc ->
                runCatching { proc.outputStream.close() }
                val text = proc.inputStream.bufferedReader().use { it.readText() }
                proc.waitFor() to text
            }
        if (rc != 0 || "BEGIN CERTIFICATE" !in out) {
            throw IllegalStateException("keytool -exportcert failed (exit=$rc):\n$out")
        }
        val start = out.indexOf("-----BEGIN CERTIFICATE-----")
        val end = out.indexOf("-----END CERTIFICATE-----") + "-----END CERTIFICATE-----".length
        val pem = out.substring(start, end) + "\n"
        if (outFile != null) {
            outFile.parentFile?.mkdirs()
            outFile.writeText(pem)
        }
        return pem
    }

    private fun generateStrongPassword(): String {
        val bytes = ByteArray(24)
        rng.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    private fun setPosixPermsBestEffort(file: File, dir: Boolean) {
        runCatching {
            val perms =
                if (dir) {
                    setOf(
                        PosixFilePermission.OWNER_READ,
                        PosixFilePermission.OWNER_WRITE,
                        PosixFilePermission.OWNER_EXECUTE,
                    )
                } else {
                    setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)
                }
            Files.setPosixFilePermissions(file.toPath(), perms)
        }
    }
}
