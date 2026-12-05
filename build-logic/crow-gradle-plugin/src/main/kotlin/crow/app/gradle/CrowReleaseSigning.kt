package crow.app.gradle

import crow.codegen.manifest.AndroidSigningConfig
import crow.codegen.manifest.ManifestEnvExpander
import java.io.File
import java.io.StringReader
import java.util.Properties
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.TaskAction

private const val RELEASE_STORE_FILE_ENV: String = "CROW_RELEASE_STORE_FILE"
private const val RELEASE_STORE_PASSWORD_ENV: String = "CROW_RELEASE_STORE_PASSWORD"
private const val RELEASE_KEY_ALIAS_ENV: String = "CROW_RELEASE_KEY_ALIAS"
private const val RELEASE_KEY_PASSWORD_ENV: String = "CROW_RELEASE_KEY_PASSWORD"

private const val STORE_FILE_PROPERTY: String = "storeFile"
private const val STORE_PASSWORD_PROPERTY: String = "storePassword"
private const val KEY_ALIAS_PROPERTY: String = "keyAlias"
private const val KEY_PASSWORD_PROPERTY: String = "keyPassword"

internal const val KEYSTORE_PROPERTIES_FILE: String = "keystore.properties"
internal const val CROW_RELEASE_SIGNING_CONFIG_NAME: String = "crowRelease"
internal const val VERIFY_RELEASE_SIGNING_TASK_NAME: String = "verifyCrowReleaseSigning"

/**
 * Execution-time guard wired before release packaging/bundling tasks (`bundleRelease`,
 * `assembleRelease`, `signReleaseBundle`, `packageRelease`, etc.).
 *
 * Fails with an actionable message when release signing credentials are missing or when the
 * configured keystore file does not exist on disk, without breaking debug builds, unit tests, or
 * Gradle sync when release secrets are absent.
 */
public abstract class VerifyCrowReleaseSigningTask : DefaultTask() {
    /** Non-secret diagnostic message populated when one or more signing credentials are missing. */
    @get:Input @get:Optional public abstract val failureMessage: Property<String>

    /**
     * Resolved absolute path to the configured keystore file, verified to exist at execution time.
     */
    @get:Input @get:Optional public abstract val keystoreFilePath: Property<String>

    @TaskAction
    public fun verify() {
        val message = failureMessage.orNull
        if (!message.isNullOrBlank()) {
            throw GradleException(message)
        }
        val path = keystoreFilePath.orNull
        if (!path.isNullOrBlank()) {
            val keystore = File(path)
            if (!keystore.isFile) {
                throw GradleException(
                    "Release keystore file does not exist at ${keystore.absolutePath}.\n" +
                        "Provide an existing PKCS12/JKS keystore before building a signed release APK or AAB."
                )
            }
        }
    }
}

internal enum class ReleaseSigningField(
    val envVar: String,
    val propertyKey: String,
) {
    StoreFile(RELEASE_STORE_FILE_ENV, STORE_FILE_PROPERTY),
    StorePassword(RELEASE_STORE_PASSWORD_ENV, STORE_PASSWORD_PROPERTY),
    KeyAlias(RELEASE_KEY_ALIAS_ENV, KEY_ALIAS_PROPERTY),
    KeyPassword(RELEASE_KEY_PASSWORD_ENV, KEY_PASSWORD_PROPERTY),
}

internal sealed interface ReleaseSigningResolution {
    data class Configured(
        val storeFile: File,
        val storePassword: String,
        val keyAlias: String,
        val keyPassword: String,
    ) : ReleaseSigningResolution

    data class Missing(
        val missingFields: List<ReleaseSigningField>,
        val errorMessage: String,
    ) : ReleaseSigningResolution
}

/**
 * Resolves release signing credentials from `CROW_RELEASE_*` environment variables (winning per
 * field) and optional `keystore.properties` text in [projectDir].
 *
 * A relative `storeFile` always resolves against [projectDir]. Never falls back to a debug keystore
 * and never prints secret values in error messages.
 */
internal fun resolveReleaseSigning(
    projectPath: String,
    projectDir: File,
    envLookup: (String) -> String?,
    propertiesText: String?,
    envPrefix: String = "CROW_RELEASE",
    propertiesFileName: String = KEYSTORE_PROPERTIES_FILE,
    manifestSigning: AndroidSigningConfig? = null,
): ReleaseSigningResolution {
    val propsFile = File(projectDir, propertiesFileName)
    val props = Properties()
    if (propertiesText != null) {
        try {
            props.load(StringReader(propertiesText))
        } catch (e: IllegalArgumentException) {
            throw GradleException("Failed to parse $propsFile: ${e.message}", e)
        }
    }

    fun envName(field: ReleaseSigningField): String =
        when (field) {
            ReleaseSigningField.StoreFile -> "${envPrefix}_STORE_FILE"
            ReleaseSigningField.StorePassword -> "${envPrefix}_STORE_PASSWORD"
            ReleaseSigningField.KeyAlias -> "${envPrefix}_KEY_ALIAS"
            ReleaseSigningField.KeyPassword -> "${envPrefix}_KEY_PASSWORD"
        }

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
    val manifestStorePass = expandedStorePassEnvName?.let { envLookup(it)?.takeIf { v -> v.isNotBlank() } }
    val manifestKeyPass =
        when {
            expandedKeyPassEnvName != null ->
                envLookup(expandedKeyPassEnvName)?.takeIf { it.isNotBlank() }
            manifestStorePass != null -> manifestStorePass
            else -> null
        }

    fun read(field: ReleaseSigningField): String? {
        val fromEnv = envLookup(envName(field))?.takeIf { it.isNotBlank() }
        if (fromEnv != null) return fromEnv
        val fromProps = props.getProperty(field.propertyKey)?.takeIf { it.isNotBlank() }
        if (fromProps != null) return fromProps
        return when (field) {
            ReleaseSigningField.StoreFile -> expandedManifestStoreFile
            ReleaseSigningField.StorePassword -> manifestStorePass
            ReleaseSigningField.KeyAlias -> expandedManifestKeyAlias
            ReleaseSigningField.KeyPassword -> manifestKeyPass
        }
    }

    val storeFileValue = read(ReleaseSigningField.StoreFile)
    val storePassword = read(ReleaseSigningField.StorePassword)
    val keyAlias = read(ReleaseSigningField.KeyAlias)
    val keyPassword = read(ReleaseSigningField.KeyPassword)

    if (
        storeFileValue == null || storePassword == null || keyAlias == null || keyPassword == null
    ) {
        val missing = buildList {
            if (storeFileValue == null) add(ReleaseSigningField.StoreFile)
            if (storePassword == null) add(ReleaseSigningField.StorePassword)
            if (keyAlias == null) add(ReleaseSigningField.KeyAlias)
            if (keyPassword == null) add(ReleaseSigningField.KeyPassword)
        }
        return ReleaseSigningResolution.Missing(
            missingFields = missing,
            errorMessage =
                formatMissingReleaseSigningMessage(
                    projectPath = projectPath,
                    propsFile = propsFile,
                    propertiesFileName = propertiesFileName,
                    envNameFor = ::envName,
                    missing = missing,
                    propertiesFileExists = propertiesText != null,
                ),
        )
    }

    val rawPath = storeFileValue.trim()
    val candidate = File(rawPath)
    val resolvedStoreFile =
        if (candidate.isAbsolute) {
            candidate.normalize()
        } else {
            File(projectDir, rawPath).absoluteFile.normalize()
        }
    return ReleaseSigningResolution.Configured(
        storeFile = resolvedStoreFile,
        storePassword = storePassword,
        keyAlias = keyAlias.trim(),
        keyPassword = keyPassword,
    )
}

/**
 * Release packaging and bundling task names guarded by [VerifyCrowReleaseSigningTask].
 *
 * AGP's public `ApplicationVariant` API (`LifecycleTasks` / `Artifacts`) does not expose a
 * pre-packaging hook: `LifecycleTasks.registerPreBuild` runs before compilation, lint, and unit
 * tests (which must still succeed without signing secrets), `registerPreInstallation` only covers
 * `install<Variant>` (which AGP omits when no signing config is set), and `Artifacts.use` only
 * transforms already-produced outputs. Matching AGP's release packaging/bundling task names lets
 * debug builds, compilation, lint, and sync run without credentials while blocking unsigned release
 * packaging or bundling.
 *
 * Only tasks AGP registers even without a `signingConfig` are listed; `validateSigning<Variant>`
 * and `install<Variant>` are omitted because AGP only creates them once a signing config is set
 * (and their callers depend on `package<Variant>` / `sign<Variant>Bundle`).
 */
internal fun releaseSigningGuardedTaskNames(variantCap: String): Set<String> =
    setOf(
        "bundle$variantCap",
        "package${variantCap}Bundle",
        "sign${variantCap}Bundle",
        "assemble$variantCap",
        "package$variantCap",
        "package${variantCap}UniversalApk",
        "makeApkFromBundleFor$variantCap",
    )

private fun formatMissingReleaseSigningMessage(
    projectPath: String,
    propsFile: File,
    propertiesFileName: String,
    envNameFor: (ReleaseSigningField) -> String,
    missing: List<ReleaseSigningField>,
    propertiesFileExists: Boolean,
): String = buildString {
    append("Release signing is not configured for ")
    append(projectPath)
    append(" (release builds never fall back to the debug keystore).\n")
    append("Missing signing credential(s):\n")
    for (field in missing) {
        append("  - ")
        append(field.propertyKey)
        append(": set env ")
        append(envNameFor(field))
        append(" or '")
        append(field.propertyKey)
        append("' in ")
        append(propertiesFileName)
        append('\n')
    }
    if (propertiesFileExists) {
        append("Found ")
        append(propsFile.absolutePath)
        append(", but the key(s) above were missing or blank.\n")
    } else {
        append("Set the environment variable(s) above or create gitignored ")
        append(propsFile.absolutePath)
        append(":\n")
        append("  ")
        append(STORE_FILE_PROPERTY)
        append("=/path/to/release.keystore\n")
        append("  ")
        append(STORE_PASSWORD_PROPERTY)
        append("=<keystore-password>\n")
        append("  ")
        append(KEY_ALIAS_PROPERTY)
        append("=<key-alias>\n")
        append("  ")
        append(KEY_PASSWORD_PROPERTY)
        append("=<key-password>\n")
    }
}
