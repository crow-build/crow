package crow.build.daemon

import crow.build.android.AndroidBuildOptions
import crow.build.android.KeystoreManager
import crow.build.android.PlayBuildArtifact
import crow.build.android.PlayPublishOptions
import crow.build.android.PlayPublisher
import crow.build.android.PlayReleaseNote
import crow.build.android.PlayServiceAccount
import crow.build.android.ReleasePreflight
import crow.build.android.ReleaseSigningResolver
import crow.build.android.clientEnvLookup
import crow.codegen.manifest.ConfigNode
import crow.codegen.manifest.ManifestLoader
import java.io.File

/** Signing keys and publishing to Google Play. */
internal class ReleaseHandlers(private val services: DaemonServices) {
    fun newKey(params: ConfigNode.ObjectNode): ConfigNode.ObjectNode {
        val projectDir = File(strParam(params, "projectDir") ?: ".").canonicalFile
        val appId =
            strParam(params, "applicationId")?.takeIf { it.isNotBlank() }
                ?: ManifestLoader.load(projectDir).manifest.resolvedApplicationId
        val alias =
            strParam(params, "alias")?.takeIf { it.isNotBlank() } ?: KeystoreManager.DEFAULT_ALIAS
        val dname = strParam(params, "dname")?.takeIf { it.isNotBlank() } ?: "CN=$appId, O=Crow App"
        val outFile =
            strParam(params, "out")?.takeIf { it.isNotBlank() }?.let { resolvePath(projectDir, it) }
        val overwrite = boolParam(params, "overwrite") == true
        val generated =
            KeystoreManager.createUploadKeystore(
                applicationId = appId,
                crowHome = services.config.crowHome,
                alias = alias,
                dname = dname,
                outputFile = outFile,
                overwrite = overwrite,
            )
        // Point the project's gitignored keystore.properties at the new key, unless it already
        // configures signing (never silently repoint a release lane at a different key).
        val projectProps = File(projectDir, "keystore.properties")
        val configuredProject =
            if (projectProps.exists()) {
                false
            } else {
                KeystoreManager.writeSigningProperties(
                    target = projectProps,
                    keystoreFile = generated.keystoreFile,
                    alias = generated.alias,
                    password = generated.password,
                )
                true
            }
        // Paths only: on an agent's machine stdout is the model transcript, so neither the
        // password nor the keystore bytes are ever printed or returned.
        val outputText = buildString {
            appendLine("Generated upload keystore: ${generated.keystoreFile.absolutePath}")
            appendLine("Key alias: ${generated.alias}")
            appendLine(
                "Credentials (0600, password inside): ${generated.credentialsFile.absolutePath}"
            )
            if (configuredProject) {
                appendLine("Release signing configured: ${projectProps.absolutePath} (gitignored)")
            } else {
                appendLine(
                    "${projectProps.absolutePath} already exists and was left unchanged; point it at the new keystore to use it."
                )
            }
            appendLine()
            appendLine(
                "IMPORTANT: back up both files off this machine (a password manager) before the first Play upload. Cloud machines are disposable, and a lost upload key means a Play upload-key reset."
            )
            appendLine()
            appendLine("To set CI / Fly secrets (reads the files; nothing secret is printed):")
            appendLine("  ${generated.flySecretsCommand}")
        }
        return ConfigNode.ObjectNode(
            linkedMapOf(
                "alias" to ConfigNode.StringNode(generated.alias),
                "applicationId" to ConfigNode.StringNode(appId),
                "certPem" to ConfigNode.StringNode(generated.certPem),
                "credentialsPath" to ConfigNode.StringNode(generated.credentialsFile.absolutePath),
                "exitCode" to ConfigNode.IntNode(0L),
                "flySecretsCommand" to ConfigNode.StringNode(generated.flySecretsCommand),
                "projectSigningConfigured" to ConfigNode.BoolNode(configuredProject),
                "keystorePath" to ConfigNode.StringNode(generated.keystoreFile.absolutePath),
                "ok" to ConfigNode.BoolNode(true),
                "output" to ConfigNode.StringNode(outputText.trimEnd()),
            )
        )
    }

    fun exportCert(params: ConfigNode.ObjectNode): ConfigNode.ObjectNode {
        val projectDir = File(strParam(params, "projectDir") ?: ".").canonicalFile
        val clientEnv = envParam(params)
        val loaded = ManifestLoader.load(projectDir)
        val resolvedFlavor =
            loaded.manifest.resolveFlavor(
                flavorName = strParam(params, "flavor"),
                envLookup = clientEnvLookup(clientEnv),
                includeReleaseSigning = true,
            )
        val outFile =
            strParam(params, "out")?.takeIf { it.isNotBlank() }?.let { resolvePath(projectDir, it) }
        val pem =
            ReleaseSigningResolver.resolve(
                    projectDir = projectDir,
                    manifest = resolvedFlavor.manifest,
                    options = AndroidBuildOptions(release = true, env = clientEnv),
                    signingEnvPrefix = resolvedFlavor.signingEnvPrefix,
                    flavorName = resolvedFlavor.flavorName,
                    materializeBase64 = true,
                )
                .use { resolved ->
                    KeystoreManager.exportUploadCertificate(
                        keystoreFile = resolved.credentials.keystoreFile,
                        alias = resolved.credentials.keyAlias,
                        storePassword = resolved.credentials.storePassword,
                        outFile = outFile,
                    )
                }
        val msg =
            if (outFile != null) "Exported upload certificate PEM to ${outFile.absolutePath}"
            else pem.trimEnd()
        return ConfigNode.ObjectNode(
            linkedMapOf(
                "certPem" to ConfigNode.StringNode(pem),
                "exitCode" to ConfigNode.IntNode(0L),
                "ok" to ConfigNode.BoolNode(true),
                "out" to
                    (outFile?.absolutePath?.let(ConfigNode::StringNode) ?: ConfigNode.NullNode()),
                "output" to ConfigNode.StringNode(msg),
            )
        )
    }

    fun publishPlay(params: ConfigNode.ObjectNode, client: ClientStream): ConfigNode.ObjectNode {
        val projectDir = File(strParam(params, "projectDir") ?: ".").canonicalFile
        val clientEnv = envParam(params)
        val track = strParam(params, "track")?.takeIf { it.isNotBlank() } ?: "internal"
        val draft = boolParam(params, "draft") == true
        val rollout = doubleParam(params, "rollout")
        val dryRun = boolParam(params, "dryRun") == true
        val confirmProduction = boolParam(params, "confirmProduction") == true
        val changesNotSentForReview = boolParam(params, "changesNotSentForReview") == true
        val noMinify = boolParam(params, "noMinify") == true
        val flavor = strParam(params, "flavor")?.takeIf { it.isNotBlank() }
        val versionCodeRaw = strParam(params, "versionCode")?.trim()
        val autoVersionCode = versionCodeRaw.equals("auto", ignoreCase = true)
        val explicitVersionCode =
            if (autoVersionCode) null else optionalPositiveIntParam(params, "versionCode")
        val versionNameOverride = strParam(params, "versionName")?.takeIf { it.isNotBlank() }
        val allowExampleAppId = boolParam(params, "allowExampleAppId") == true
        val existingAab =
            strParam(params, "aab")?.takeIf { it.isNotBlank() }?.let { resolvePath(projectDir, it) }

        val notes = buildList {
            val rawNotes = params.entries["notes"] as? ConfigNode.ArrayNode
            rawNotes?.elements?.forEach { elem ->
                val obj = elem as? ConfigNode.ObjectNode ?: return@forEach
                val lang = (obj.entries["language"] as? ConfigNode.StringNode)?.value.orEmpty()
                val text = (obj.entries["text"] as? ConfigNode.StringNode)?.value.orEmpty()
                if (lang.isNotBlank()) add(PlayReleaseNote(lang, text))
            }
        }

        val loaded = ManifestLoader.load(projectDir)
        val appId = loaded.manifest.resolvedApplicationId
        val cacheDir = File(services.config.crowHome, "cache")
        val publisher = PlayPublisher()
        val publishOptions =
            PlayPublishOptions(
                applicationId = appId,
                track = track,
                draft = draft,
                rollout = rollout,
                notes = notes,
                changesNotSentForReview = changesNotSentForReview,
                confirmProduction = confirmProduction,
                dryRun = dryRun,
                autoVersionCode = autoVersionCode,
                noMinify = noMinify,
                apiBaseUrl =
                    strParam(params, "apiBaseUrl")?.takeIf { it.isNotBlank() }
                        ?: PlayPublishOptions.DEFAULT_API_BASE_URL,
                uploadBaseUrl =
                    strParam(params, "uploadBaseUrl")?.takeIf { it.isNotBlank() }
                        ?: PlayPublishOptions.DEFAULT_UPLOAD_BASE_URL,
                tokenUriOverride = strParam(params, "tokenUri")?.takeIf { it.isNotBlank() },
            )
        // Validate local options BEFORE building or hitting Google Play.
        publisher.validateOptions(publishOptions)
        val serviceAccount = PlayServiceAccount.resolveFromEnv(clientEnv)

        val result =
            publisher.publish(serviceAccount, publishOptions) { resolvedVc ->
                val artifact =
                    if (existingAab != null && resolvedVc == null) {
                        PlayBuildArtifact(aabFile = existingAab, mappingFile = null)
                    } else {
                        val buildRes =
                            services.withHeavyJob(forksJvm = true) {
                                services.withProjectLock(projectDir) {
                                    services.androidPipeline.build(
                                        projectDir = projectDir,
                                        options =
                                            AndroidBuildOptions(
                                                release = true,
                                                minify = !noMinify,
                                                cacheDir = cacheDir,
                                                flavor = flavor,
                                                versionCodeOverride =
                                                    resolvedVc ?: explicitVersionCode,
                                                versionNameOverride = versionNameOverride,
                                                env = clientEnv,
                                                bundle = true,
                                            ),
                                        onProgress = client::emitProgress,
                                    )
                                }
                            }
                        if (!buildRes.ok || buildRes.aabFile == null) {
                            throw IllegalStateException(
                                buildRes.errorMessage
                                    ?: "Release bundle build failed before publish"
                            )
                        }
                        PlayBuildArtifact(
                            aabFile = buildRes.aabFile,
                            mappingFile = buildRes.mappingFile,
                            versionCode = resolvedVc ?: explicitVersionCode,
                        )
                    }
                val preflight =
                    ReleasePreflight.checkBundle(
                        aabFile = artifact.aabFile,
                        cacheDir = cacheDir,
                        allowExampleAppId = allowExampleAppId,
                    )
                if (!preflight.ok) {
                    throw IllegalStateException(
                        "Offline release preflight failed:\n${preflight.summary()}"
                    )
                }
                artifact
            }

        return ConfigNode.ObjectNode(
            linkedMapOf(
                "applicationId" to ConfigNode.StringNode(result.applicationId),
                "committed" to ConfigNode.BoolNode(result.committed),
                "dryRun" to ConfigNode.BoolNode(result.dryRun),
                "editId" to ConfigNode.StringNode(result.editId),
                "exitCode" to ConfigNode.IntNode(0L),
                "mappingUploaded" to ConfigNode.BoolNode(result.mappingUploaded),
                "ok" to ConfigNode.BoolNode(result.ok),
                "output" to ConfigNode.StringNode(result.message),
                "status" to ConfigNode.StringNode(result.status),
                "track" to ConfigNode.StringNode(result.track),
                "versionCode" to ConfigNode.IntNode(result.versionCode.toLong()),
            )
        )
    }
}
