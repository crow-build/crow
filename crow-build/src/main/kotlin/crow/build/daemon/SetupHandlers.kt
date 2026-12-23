package crow.build.daemon

import crow.build.android.BuildCancellation
import crow.build.android.BuildCancelledException
import crow.build.android.BuildProgressEvent
import crow.build.android.BundletoolToolchain
import crow.build.android.R8Toolchain
import crow.build.android.prebuildTemplate
import crow.build.headless.RobolectricToolchain
import crow.build.resolve.MavenResolver
import crow.build.resolve.ResolutionQuery
import crow.build.templates.ProjectScaffolder
import crow.codegen.manifest.ConfigNode
import crow.codegen.manifest.ManifestLoader
import java.io.File
import java.nio.file.Files

/** Downloads and pre-builds what a machine needs, so the first build is warm. */
internal class SetupHandlers(private val services: DaemonServices) {
    fun warmHeadless(params: ConfigNode.ObjectNode, client: ClientStream): ConfigNode.ObjectNode {
        val cacheDir = File(services.config.crowHome, "cache")
        val warmed = ArrayList<String>()
        val warnings = ArrayList<String>()
        val warmScaffolds = boolParam(params, "warmScaffolds") ?: true
        val locked = boolParam(params, "locked") ?: false
        val startNs = System.nanoTime()

        client.emitProgress(
            BuildProgressEvent(
                phase = "setup",
                message =
                    "Pre-fetching Android 15 headless runtime (SDK ${RobolectricToolchain.DEFAULT_SDK})",
                percent = 15,
                status = BuildProgressEvent.STATUS_RUNNING,
            )
        )
        RobolectricToolchain.ensureOfflineSdkDir(
            cacheDir = cacheDir,
            locked = locked,
            onProgress = { msg ->
                client.emitProgress(
                    BuildProgressEvent(
                        phase = "setup",
                        message = msg,
                        percent = 30,
                        status = BuildProgressEvent.STATUS_RUNNING,
                    )
                )
            },
        )
        warmed += "robolectric-sdk-${RobolectricToolchain.DEFAULT_SDK}"

        client.emitProgress(
            BuildProgressEvent(
                phase = "setup",
                message = "Pre-fetching R8 ${R8Toolchain.VERSION}",
                percent = 45,
                status = BuildProgressEvent.STATUS_RUNNING,
            )
        )
        if (!locked || R8Toolchain.isCached(cacheDir)) {
            R8Toolchain.jar(
                cacheDir = cacheDir,
                fallback = File(cacheDir, "r8-missing.jar"),
                onFallback = { msg -> warnings += msg },
            )
            warmed += "r8-${R8Toolchain.VERSION}"
        }

        client.emitProgress(
            BuildProgressEvent(
                phase = "setup",
                message = "Pre-fetching bundletool ${BundletoolToolchain.VERSION}",
                percent = 60,
                status = BuildProgressEvent.STATUS_RUNNING,
            )
        )
        BundletoolToolchain.ensureJar(cacheDir = cacheDir, locked = locked)
        warmed += "bundletool-${BundletoolToolchain.VERSION}"

        if (warmScaffolds) {
            val resolver = MavenResolver(cacheDir = cacheDir)
            val tmpRoot = Files.createTempDirectory("crow-warm-scaffolds-").toFile()
            try {
                val systems =
                    listOf(
                        ProjectScaffolder.DesignSystem.None,
                        ProjectScaffolder.DesignSystem.Material3,
                        ProjectScaffolder.DesignSystem.Lens,
                    )
                systems.forEachIndexed { idx, ds ->
                    BuildCancellation.checkCancelled()
                    val dsName = ds.name.lowercase()
                    client.emitProgress(
                        BuildProgressEvent(
                            phase = "setup",
                            message = "Warming dependency cache for '$dsName' template",
                            percent = 65 + (idx * 10),
                            status = BuildProgressEvent.STATUS_RUNNING,
                        )
                    )
                    val res =
                        ProjectScaffolder.scaffold(
                            ProjectScaffolder.Request(
                                name = "warm-$dsName",
                                designSystem = ds,
                                cwd = tmpRoot,
                            ),
                            crowVersion = services.config.crowVersion,
                        )
                    val loaded = ManifestLoader.load(res.projectDir)
                    val resolved = runCatching {
                        resolver.resolve(
                            projectDir = res.projectDir,
                            manifest = loaded.manifest,
                            query = ResolutionQuery.AndroidTest,
                            locked = locked,
                            onResolveProgress = { prog ->
                                client.emitProgress(
                                    prog.toBuildProgressEvent("setup", 65 + (idx * 10))
                                )
                            },
                        )
                        warmed += "scaffold-$dsName"
                    }
                        .onFailure { err ->
                            warnings += "Could not warm '$dsName' scaffold deps: ${err.message}"
                        }
                    // A template whose libraries didn't resolve can't build either: one warning.
                    if (resolved.isFailure) return@forEachIndexed
                    BuildCancellation.checkCancelled()
                    client.emitProgress(
                        BuildProgressEvent(
                            phase = "setup",
                            message = "Pre-building '$dsName' template (library DEX cache)",
                            percent = 70 + (idx * 10),
                            status = BuildProgressEvent.STATUS_RUNNING,
                        )
                    )
                    val built = runCatching {
                        services.withHeavyJob(forksJvm = false) {
                            services.withProjectLock(res.projectDir) {
                                prebuildTemplate(
                                    pipeline = services.androidPipeline,
                                    projectDir = res.projectDir,
                                    cacheDir = cacheDir,
                                    locked = locked,
                                )
                            }
                        }
                    }
                    (built.exceptionOrNull() as? BuildCancelledException)?.let { throw it }
                    val result = built.getOrNull()
                    if (result?.ok == true) {
                        warmed += "build-$dsName"
                    } else {
                        val why =
                            result?.errorMessage
                                ?: built.exceptionOrNull()?.message
                                ?: "build failed"
                        warnings += "Could not pre-build '$dsName' template: $why"
                    }
                }
            } finally {
                try {
                    tmpRoot.deleteRecursively()
                } catch (_: Throwable) {}
            }
        }

        client.emitProgress(
            BuildProgressEvent(
                phase = "setup",
                message = "Headless runtimes ready",
                percent = 100,
                status = BuildProgressEvent.STATUS_DONE,
            )
        )
        val durationMs = (System.nanoTime() - startNs) / 1_000_000L
        return ConfigNode.ObjectNode(
            linkedMapOf(
                "durationMs" to ConfigNode.IntNode(durationMs),
                "ok" to ConfigNode.BoolNode(true),
                "warmed" to ConfigNode.ArrayNode(warmed.map(ConfigNode::StringNode)),
                "warnings" to ConfigNode.ArrayNode(warnings.map(ConfigNode::StringNode)),
            )
        )
    }
}
