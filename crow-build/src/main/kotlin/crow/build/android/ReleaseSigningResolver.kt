package crow.build.android

import crow.codegen.manifest.AndroidSigningConfig
import crow.codegen.manifest.CrowManifest
import crow.codegen.manifest.ManifestEnvExpander
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.Base64
import java.util.Properties

/**
 * Resolved signing credentials plus an optional temporary directory holding a base64-decoded
 * keystore that is wiped on [close].
 */
internal class ResolvedKeystore(
    val credentials: KeystoreCredentials,
    private val cleanupDir: File? = null,
    val keystoreBytesSha256: String? = null,
) : AutoCloseable {
    override fun close() {
        val dir = cleanupDir ?: return
        try {
            if (credentials.keystoreFile.isFile) {
                credentials.keystoreFile.delete()
            }
        } catch (_: Throwable) {
            // Best-effort cleanup of temp keystore file.
        }
        try {
            dir.deleteRecursively()
        } catch (_: Throwable) {
            // Best-effort cleanup of temp keystore directory.
        }
    }
}

/**
 * Resolves release signing credentials with the same rules as `build-logic`'s Gradle plugin:
 *
 * 1. Environment variables (`<PREFIX>_STORE_FILE` or `<PREFIX>_STORE_BASE64`,
 *    `<PREFIX>_STORE_PASSWORD`, `<PREFIX>_KEY_ALIAS`, `<PREFIX>_KEY_PASSWORD`, where `<PREFIX>`
 *    defaults to `CROW_RELEASE` or the flavor's `signingEnvPrefix`).
 * 2. Properties file (`keystore.<flavor>.properties` for a flavor with its own signing override or
 *    when present, else `keystore.properties`) with `storeFile`, `storePassword`, `keyAlias`,
 *    `keyPassword`.
 * 3. Legacy `android.signing` block in `crow.jsonc` (`storeFile`, `keyAlias`, `storePasswordEnv`,
 *    optional `keyPasswordEnv`).
 *
 * Missing credentials on a release build always fail with an actionable error and **never** fall
 * back to the debug keystore. When `<PREFIX>_STORE_BASE64` is used, the keystore is decoded into a
 * `0600` file inside a `0700` temporary directory and deleted when [ResolvedKeystore.close] runs.
 */
internal object ReleaseSigningResolver {
    private const val DEFAULT_ENV_PREFIX: String = "CROW_RELEASE"
    private const val DEFAULT_PROPS_FILE: String = "keystore.properties"

    private val DIR_0700: Set<PosixFilePermission> = PosixFilePermissions.fromString("rwx------")
    private val FILE_0600: Set<PosixFilePermission> = PosixFilePermissions.fromString("rw-------")

    fun resolve(
        projectDir: File,
        manifest: CrowManifest,
        options: AndroidBuildOptions,
        signingEnvPrefix: String? = null,
        flavorName: String = "",
        materializeBase64: Boolean = true,
    ): ResolvedKeystore {
        if (!options.release) {
            return ResolvedKeystore(ApkSigner.ensureDebugKeystore(options.keystoreFile))
        }
        return resolveRelease(
            projectDir = projectDir,
            manifestSigning = manifest.android.signing,
            envLookup = options.envLookup(),
            signingEnvPrefix = signingEnvPrefix,
            flavorName = flavorName,
            materializeBase64 = materializeBase64,
        )
    }

    fun resolveRelease(
        projectDir: File,
        manifestSigning: AndroidSigningConfig?,
        envLookup: (String) -> String?,
        signingEnvPrefix: String? = null,
        flavorName: String = "",
        materializeBase64: Boolean = true,
    ): ResolvedKeystore {
        val envPrefix = signingEnvPrefix?.takeIf { it.isNotBlank() } ?: DEFAULT_ENV_PREFIX
        val (propsFileName, propsFile, props) = loadProperties(projectDir, signingEnvPrefix, flavorName)

        fun envVar(suffix: String): String = "${envPrefix}_$suffix"

        fun expandSigningRef(raw: String?): String? {
            val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            if (!ManifestEnvExpander.containsEnvRef(trimmed)) return trimmed
            return runCatching { ManifestEnvExpander.expand(trimmed, envLookup) }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
        }

        val expandedManifestStoreFile = expandSigningRef(manifestSigning?.storeFile)
        val expandedManifestKeyAlias = expandSigningRef(manifestSigning?.keyAlias)
        val expandedStorePassEnvName = expandSigningRef(manifestSigning?.storePasswordEnv)
        val expandedKeyPassEnvName = expandSigningRef(manifestSigning?.keyPasswordEnv)

        val manifestStorePass =
            expandedStorePassEnvName?.let { envLookup(it)?.takeIf { v -> v.isNotBlank() } }
        val manifestKeyPass =
            when {
                expandedKeyPassEnvName != null ->
                    envLookup(expandedKeyPassEnvName)?.takeIf { it.isNotBlank() }
                manifestStorePass != null -> manifestStorePass
                else -> null
            }

        val envStoreFile = envLookup(envVar("STORE_FILE"))?.trim()?.takeIf { it.isNotEmpty() }
        val envStoreBase64 = envLookup(envVar("STORE_BASE64"))?.trim()?.takeIf { it.isNotEmpty() }
        val propsStoreFile = props.getProperty("storeFile")?.trim()?.takeIf { it.isNotEmpty() }

        val envStorePass = envLookup(envVar("STORE_PASSWORD"))?.takeIf { it.isNotBlank() }
        val propsStorePass = props.getProperty("storePassword")?.takeIf { it.isNotBlank() }
        val storePassword = envStorePass ?: propsStorePass ?: manifestStorePass

        val envKeyAlias = envLookup(envVar("KEY_ALIAS"))?.trim()?.takeIf { it.isNotEmpty() }
        val propsKeyAlias = props.getProperty("keyAlias")?.trim()?.takeIf { it.isNotEmpty() }
        val keyAlias = envKeyAlias ?: propsKeyAlias ?: expandedManifestKeyAlias

        val envKeyPass = envLookup(envVar("KEY_PASSWORD"))?.takeIf { it.isNotBlank() }
        val propsKeyPass = props.getProperty("keyPassword")?.takeIf { it.isNotBlank() }
        val keyPassword = envKeyPass ?: propsKeyPass ?: manifestKeyPass

        val storeSourceFile: String? = envStoreFile ?: if (envStoreBase64 == null) {
            propsStoreFile ?: expandedManifestStoreFile
        } else {
            null
        }
        val usingBase64 = envStoreFile == null && envStoreBase64 != null

        // Preserve clear error messages when android.signing is explicitly configured in crow.jsonc
        // with a missing passwordEnv/storePasswordEnv reference and no env/properties overrides.
        if (
            !usingBase64 &&
                envStoreFile == null &&
                propsStoreFile == null &&
                manifestSigning != null &&
                expandedManifestStoreFile != null
        ) {
            if (storePassword == null) {
                if (expandedStorePassEnvName == null) {
                    throw IllegalStateException(
                        "Release signing requires 'android.signing.storePasswordEnv' (or 'passwordEnv') in crow.jsonc, or ${envVar("STORE_PASSWORD")} / $propsFileName"
                    )
                }
                throw IllegalStateException(
                    "Release signing requires environment variable '$expandedStorePassEnvName' (or ${envVar("STORE_PASSWORD")}) to be set"
                )
            }
            if (keyPassword == null && expandedKeyPassEnvName != null) {
                throw IllegalStateException(
                    "Release signing requires environment variable '$expandedKeyPassEnvName' (or ${envVar("KEY_PASSWORD")}) to be set"
                )
            }
        }

        val missing = buildList {
            if (storeSourceFile == null && !usingBase64) {
                add(
                    "storeFile: set env ${envVar("STORE_FILE")} (or ${envVar("STORE_BASE64")}) or 'storeFile' in $propsFileName"
                )
            }
            if (storePassword == null) {
                add(
                    "storePassword: set env ${envVar("STORE_PASSWORD")} or 'storePassword' in $propsFileName"
                )
            }
            if (keyAlias == null) {
                add("keyAlias: set env ${envVar("KEY_ALIAS")} or 'keyAlias' in $propsFileName")
            }
            if (keyPassword == null) {
                add(
                    "keyPassword: set env ${envVar("KEY_PASSWORD")} or 'keyPassword' in $propsFileName"
                )
            }
        }
        if (missing.isNotEmpty()) {
            throw IllegalStateException(
                formatMissingMessage(
                    projectDir = projectDir,
                    propsFile = propsFile,
                    propsFileName = propsFileName,
                    flavorName = flavorName,
                    missing = missing,
                )
            )
        }

        val resolvedStorePass = requireNotNull(storePassword)
        val resolvedKeyAlias = requireNotNull(keyAlias)
        val resolvedKeyPass = requireNotNull(keyPassword)

        if (usingBase64) {
            val rawBase64 = requireNotNull(envStoreBase64)
            val decoded = decodeKeystoreBase64(rawBase64, envVar("STORE_BASE64"))
            val decodedSha256 =
                MessageDigest.getInstance("SHA-256").digest(decoded).joinToString("") { b ->
                    "%02x".format(b.toInt() and 0xFF)
                }
            if (!materializeBase64) {
                return ResolvedKeystore(
                    credentials =
                        KeystoreCredentials(
                            keystoreFile = File(projectDir, "<base64-keystore>"),
                            keyAlias = resolvedKeyAlias,
                            storePassword = resolvedStorePass,
                            keyPassword = resolvedKeyPass,
                        ),
                    cleanupDir = null,
                    keystoreBytesSha256 = decodedSha256,
                )
            }
            val (tempDir, tempKeystore) = writePrivateTempKeystore(decoded)
            return ResolvedKeystore(
                credentials =
                    KeystoreCredentials(
                        keystoreFile = tempKeystore,
                        keyAlias = resolvedKeyAlias,
                        storePassword = resolvedStorePass,
                        keyPassword = resolvedKeyPass,
                    ),
                cleanupDir = tempDir,
                keystoreBytesSha256 = decodedSha256,
            )
        }

        val rawPath = requireNotNull(storeSourceFile)
        val resolvedFile =
            if (File(rawPath).isAbsolute) {
                File(rawPath).normalize()
            } else {
                File(projectDir, rawPath).absoluteFile.normalize()
            }
        if (!resolvedFile.isFile) {
            throw IllegalStateException(
                "Release keystore file does not exist at ${resolvedFile.absolutePath}.\n" +
                    "Provide an existing PKCS12/JKS keystore before building a signed release APK or AAB."
            )
        }
        return ResolvedKeystore(
            credentials =
                KeystoreCredentials(
                    keystoreFile = resolvedFile,
                    keyAlias = resolvedKeyAlias,
                    storePassword = resolvedStorePass,
                    keyPassword = resolvedKeyPass,
                ),
            cleanupDir = null,
        )
    }

    private fun loadProperties(
        projectDir: File,
        signingEnvPrefix: String?,
        flavorName: String,
    ): Triple<String, File, Properties> {
        val flavorPropsName =
            if (flavorName.isNotEmpty()) "keystore.$flavorName.properties" else null
        val flavorPropsFile = flavorPropsName?.let { File(projectDir, it) }
        val chosenName: String
        val chosenFile: File
        if (flavorPropsFile != null && (flavorPropsFile.isFile || !signingEnvPrefix.isNullOrBlank())) {
            chosenName = flavorPropsName
            chosenFile = flavorPropsFile
        } else {
            chosenName = DEFAULT_PROPS_FILE
            chosenFile = File(projectDir, DEFAULT_PROPS_FILE)
        }
        val props = Properties()
        if (chosenFile.isFile) {
            try {
                chosenFile.inputStream().use(props::load)
            } catch (e: IllegalArgumentException) {
                throw IllegalStateException("Failed to parse ${chosenFile.absolutePath}: ${e.message}", e)
            }
        }
        return Triple(chosenName, chosenFile, props)
    }

    private fun decodeKeystoreBase64(rawBase64: String, envVarName: String): ByteArray {
        val compact = rawBase64.filterNot { it.isWhitespace() }
        val decoded =
            try {
                Base64.getDecoder().decode(compact)
            } catch (_: IllegalArgumentException) {
                throw IllegalStateException(
                    "Invalid base64 keystore payload in environment variable $envVarName."
                )
            }
        if (decoded.isEmpty()) {
            throw IllegalStateException(
                "Decoded keystore from environment variable $envVarName is empty."
            )
        }
        return decoded
    }

    private fun writePrivateTempKeystore(bytes: ByteArray): Pair<File, File> {
        val tempDirPath: Path = createPrivateTempDir("crow-release-ks-")
        try {
            val filePath: Path = tempDirPath.resolve("release.keystore")
            try {
                Files.createFile(filePath, PosixFilePermissions.asFileAttribute(FILE_0600))
                Files.setPosixFilePermissions(filePath, FILE_0600)
            } catch (_: UnsupportedOperationException) {
                Files.createFile(filePath)
                filePath.toFile().setReadable(false, false)
                filePath.toFile().setWritable(false, false)
                filePath.toFile().setReadable(true, true)
                filePath.toFile().setWritable(true, true)
            }
            Files.write(filePath, bytes)
            return tempDirPath.toFile() to filePath.toFile()
        } catch (t: Throwable) {
            try {
                tempDirPath.toFile().deleteRecursively()
            } catch (_: Throwable) {
                // Best-effort cleanup on failure.
            }
            throw t
        }
    }

    private fun createPrivateTempDir(prefix: String): Path {
        return try {
            val dir = Files.createTempDirectory(prefix, PosixFilePermissions.asFileAttribute(DIR_0700))
            Files.setPosixFilePermissions(dir, DIR_0700)
            dir
        } catch (_: UnsupportedOperationException) {
            val dir = Files.createTempDirectory(prefix)
            val f = dir.toFile()
            f.setReadable(false, false)
            f.setWritable(false, false)
            f.setExecutable(false, false)
            f.setReadable(true, true)
            f.setWritable(true, true)
            f.setExecutable(true, true)
            dir
        }
    }

    private fun formatMissingMessage(
        projectDir: File,
        propsFile: File,
        propsFileName: String,
        flavorName: String,
        missing: List<String>,
    ): String = buildString {
        append("Release signing is not configured for ")
        append(projectDir.name)
        if (flavorName.isNotEmpty()) {
            append(" (flavor '")
            append(flavorName)
            append("')")
        }
        append(" (release builds never fall back to the debug keystore).\n")
        append("Missing signing credential(s):\n")
        for (line in missing) {
            append("  - ")
            append(line)
            append('\n')
        }
        if (propsFile.isFile) {
            append("Found ")
            append(propsFile.absolutePath)
            append(", but the key(s) above were missing or blank.\n")
        } else {
            append("Set the environment variable(s) above or create gitignored ")
            append(propsFile.absolutePath)
            append(":\n")
            append("  storeFile=/path/to/release.keystore\n")
            append("  storePassword=<keystore-password>\n")
            append("  keyAlias=<key-alias>\n")
            append("  keyPassword=<key-password>\n")
            append("Or run `crow keys new` to create an upload key and this file.\n")
        }
    }
}
