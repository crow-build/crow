package crow.build.daemon

import crow.build.android.AndroidBuildOptions
import crow.build.android.BuildCancelledException
import crow.build.android.BuildProgressEvent
import crow.build.android.ManifestDiagnostics
import crow.build.android.plural
import crow.build.format.KotlinFormatter
import crow.build.manifest.CrowManifestEditor
import crow.build.manifest.CrowManifestSchema
import crow.build.manifest.ProjectVersion
import crow.build.resolve.CrowLock
import crow.build.resolve.MavenResolver
import crow.build.resolve.ResolutionQuery
import crow.codegen.lint.CrowLinter
import crow.codegen.lint.LintFinding
import crow.codegen.lint.LintOptions
import crow.codegen.lint.LintSeverity
import crow.codegen.manifest.ConfigNode
import crow.codegen.manifest.DependencySpec
import crow.codegen.manifest.JsoncParser
import crow.codegen.manifest.ManifestLoader
import crow.codegen.manifest.toPrettyJson
import crow.live.CompileDiagnostic
import java.io.File

/** Calls about the project itself: its manifest, versions, dependencies, formatting and lint. */
internal class ProjectHandlers(private val services: DaemonServices) {
    /** `build/schema`: the `crow.jsonc` JSON Schema. */
    fun schema(params: ConfigNode.ObjectNode): ConfigNode {
        // People read it, so pretty-print; with --json the schema goes in once,
        // as an object (not also as an escaped string).
        val schemaNode =
            JsoncParser.parseObject(
                CrowManifestSchema.exportJsonSchema(),
                "crow.v1.schema.json",
            )
        val pretty = schemaNode.toPrettyJson() + "\n"
        val json = boolParam(params, "json") ?: false
        val cwd =
            strParam(params, "cwd")?.let(::File)
                ?: strParam(params, "projectDir")?.let(::File)
                ?: File(".")
        val outPath = strParam(params, "out")
        val entries =
            linkedMapOf<String, ConfigNode>(
                "exitCode" to ConfigNode.IntNode(0L),
                "ok" to ConfigNode.BoolNode(true),
            )
        if (!outPath.isNullOrBlank()) {
            val outFile = resolvePath(cwd, outPath)
            outFile.parentFile?.mkdirs()
            outFile.writeText(pretty)
            entries["out"] = ConfigNode.StringNode(outFile.absolutePath)
            entries["output"] =
                ConfigNode.StringNode("Wrote the crow.jsonc JSON Schema to ${outFile.absolutePath}")
        } else if (json) {
            entries["schema"] = schemaNode
        } else {
            entries["output"] = ConfigNode.StringNode(pretty.trimEnd())
        }
        return ConfigNode.ObjectNode(entries)
    }

    /** `project/version`: the project's Crow version against this toolchain. */
    fun version(params: ConfigNode.ObjectNode): ConfigNode {
        val projectDir = File(strParam(params, "projectDir") ?: ".")
        return projectVersionNode(ProjectVersion.status(projectDir))
    }

    /** `project/update-version`: moves the project to this toolchain's version. */
    fun updateVersion(params: ConfigNode.ObjectNode, client: ClientStream): ConfigNode {
        val projectDir = File(strParam(params, "projectDir") ?: ".")
        val status = services.withProjectLock(projectDir) { ProjectVersion.update(projectDir) }
        client.emitDaemonLog(
            "daemon pid=${ProcessHandle.current().pid()} project/update-version " +
                "project=${projectDir.absolutePath} changes=${status.changes.size}"
        )
        return projectVersionNode(status)
    }

    /** `project/model`: what the manifest resolves to. */
    fun model(params: ConfigNode.ObjectNode): ConfigNode {
        val projectDir = File(strParam(params, "projectDir") ?: ".")
        val loaded = ManifestLoader.load(projectDir)
        val m = loaded.manifest
        return ConfigNode.ObjectNode(
            linkedMapOf(
                "applicationId" to ConfigNode.StringNode(m.resolvedApplicationId),
                "crowVersion" to ConfigNode.StringNode(m.crow.version),
                "kotlinVersion" to ConfigNode.StringNode(m.crow.kotlinVersion),
                "manifestFile" to ConfigNode.StringNode(loaded.file.absolutePath),
                "manifestHash" to ConfigNode.StringNode(m.manifestHash()),
                "name" to ConfigNode.StringNode(m.name),
                "ok" to ConfigNode.BoolNode(true),
                "package" to ConfigNode.StringNode(m.packageName),
                "routesEnabled" to ConfigNode.BoolNode(m.routes.enabled || m.crow.routes),
                "targets" to ConfigNode.ArrayNode(m.targets.map { ConfigNode.StringNode(it.id) }),
                "version" to ConfigNode.StringNode(m.version),
            )
        )
    }

    /** `build/add`: adds a dependency, or changes nothing if it can't be found. */
    fun add(params: ConfigNode.ObjectNode, client: ClientStream): ConfigNode {
        val projectDir = File(strParam(params, "projectDir") ?: ".")
        val dep =
            strParam(params, "dependency")
                ?: strParam(params, "coordinate")
                ?: throw RpcException(-32602, "Missing 'dependency' parameter")
        val ver = strParam(params, "version")
        val test = boolParam(params, "test") ?: false
        client.emitDaemonLog(
            "daemon pid=${ProcessHandle.current().pid()} build/add project=${projectDir.absolutePath} dep=$dep"
        )
        val addStartNs = System.nanoTime()
        var lockNote: String? = null
        val (manifestFile, added) =
            try {
                services.withProjectLock(projectDir) {
                    val mf =
                        ManifestLoader.findManifestFile(projectDir)
                            ?: throw IllegalStateException(
                                "No crow.jsonc or crow.toml in ${projectDir.canonicalPath}"
                            )
                    client.emitProgress(
                        BuildProgressEvent(
                            phase = "add",
                            message = "Adding $dep",
                            percent = 50,
                            status = BuildProgressEvent.STATUS_RUNNING,
                        )
                    )
                    val spec =
                        if (ver.isNullOrBlank() || ver.equals("bom", ignoreCase = true)) {
                            DependencySpec.Bom()
                        } else {
                            DependencySpec.Version(ver)
                        }
                    val before = mf.readText()
                    val added =
                        CrowManifestEditor.addDependency(
                            mf,
                            dep,
                            spec,
                            test = test,
                        )
                    // 1. The new dependency alone (with what it pulls in): if
                    // it
                    //    can't be found, nothing changes. This needs only the
                    // new
                    //    artifact's repositories, not the whole app graph.
                    val canonicalDir = projectDir.canonicalFile
                    val resolver = MavenResolver(cacheDir = File(services.config.crowHome, "cache"))
                    val manifest =
                        try {
                            val m = ManifestLoader.loadFile(mf).manifest
                            val addedSpec =
                                (if (test) m.testDependencies else m.dependencies).getValue(added)
                            val checkStartNs = System.nanoTime()
                            client.emitProgress(
                                BuildProgressEvent(
                                    phase = "resolve",
                                    message = "Resolving $added",
                                    percent = 70,
                                    status = BuildProgressEvent.STATUS_RUNNING,
                                )
                            )
                            val alone =
                                resolver.resolve(
                                    projectDir = canonicalDir,
                                    manifest =
                                        m.copy(
                                            dependencies = emptyMap(),
                                            testDependencies = emptyMap(),
                                        ),
                                    query = ResolutionQuery.AndroidRuntime,
                                    extraDependencies = mapOf(added to addedSpec),
                                    onResolveProgress = { prog ->
                                        client.emitProgress(
                                            prog.toBuildProgressEvent(
                                                "resolve",
                                                75,
                                            )
                                        )
                                    },
                                )
                            val n = alone.artifacts.size
                            client.emitProgress(
                                BuildProgressEvent(
                                    phase = "resolve",
                                    message =
                                        "Resolved $added ($n ${if (n == 1) "artifact" else "artifacts"})",
                                    percent = 85,
                                    status = BuildProgressEvent.STATUS_DONE,
                                    durationMs = (System.nanoTime() - checkStartNs) / 1_000_000L,
                                    count = n,
                                )
                            )
                            m
                        } catch (t: Throwable) {
                            CrowManifestEditor.writeTextAtomically(mf, before)
                            if (t is BuildCancelledException) throw t
                            throw IllegalStateException(
                                "Could not add $added: ${t.message ?: t::class.simpleName}. " +
                                    "${mf.name} is unchanged.",
                                t,
                            )
                        }
                    // 2. crow.lock pins both runtime and test graphs, so
                    //    refresh the affected variant from the whole graph. If
                    //    that can't resolve right now (offline, a repository
                    //    down), the add stands and the next build or test
                    //    updates the lock.
                    run {
                        val lockFile = File(canonicalDir, CrowLock.FILENAME)
                        val query =
                            if (test) ResolutionQuery.AndroidTest
                            else ResolutionQuery.AndroidRuntime
                        val extra = if (test) manifest.testDependencies else emptyMap()
                        lockNote =
                            try {
                                resolver
                                    .resolve(
                                        projectDir = canonicalDir,
                                        manifest = manifest,
                                        query = query,
                                        extraDependencies = extra,
                                        existingLock = CrowLock.readOrNull(lockFile),
                                    )
                                    .lock
                                    .writeTo(lockFile)
                                "updated ${CrowLock.FILENAME}"
                            } catch (e: BuildCancelledException) {
                                throw e
                            } catch (e: Exception) {
                                "${CrowLock.FILENAME} updates on the next ${if (test) "test" else "build"} " +
                                    "(couldn't resolve the whole graph now: ${e.message})"
                            }
                    }
                    mf to added
                }
            } catch (t: Throwable) {
                val elapsedMs = (System.nanoTime() - addStartNs) / 1_000_000L
                val manifestDiags = ManifestDiagnostics.fromThrowable(t, projectDir)
                if (manifestDiags.isNotEmpty()) {
                    client.emitProgress(
                        BuildProgressEvent(
                            phase = "add",
                            message = "Adding $dep",
                            percent = 50,
                            status = BuildProgressEvent.STATUS_FAILED,
                            durationMs = elapsedMs,
                        )
                    )
                    return manifestFailureResult(t, manifestDiags, elapsedMs)
                }
                throw t
            }
        val addMs = (System.nanoTime() - addStartNs) / 1_000_000L
        client.emitProgress(
            BuildProgressEvent(
                phase = "add",
                message = "Updated ${manifestFile.name}",
                percent = 100,
                status = BuildProgressEvent.STATUS_DONE,
                durationMs = addMs,
                count = 1,
            )
        )
        val targetDesc = if (test) "testDependencies in ${manifestFile.name}" else manifestFile.name
        return ConfigNode.ObjectNode(
            linkedMapOf(
                "coordinate" to ConfigNode.StringNode(added),
                "durationMs" to ConfigNode.IntNode(addMs),
                "exitCode" to ConfigNode.IntNode(0L),
                "manifestFile" to ConfigNode.StringNode(manifestFile.absolutePath),
                "ok" to ConfigNode.BoolNode(true),
                "lock" to (lockNote?.let(ConfigNode::StringNode) ?: ConfigNode.NullNode()),
                "output" to
                    ConfigNode.StringNode(
                        "Added $added to $targetDesc" + (lockNote?.let { "; $it" } ?: "")
                    ),
                "test" to ConfigNode.BoolNode(test),
            )
        )
    }

    /** `build/new`: scaffolds a project. */
    fun new(params: ConfigNode.ObjectNode, client: ClientStream): ConfigNode {
        val scaffolder =
            services.config.projectScaffolder
                ?: throw RpcException(
                    -32601,
                    "Project scaffolder not registered in this daemon instance",
                )
        val projName = strParam(params, "name")?.trim().orEmpty()
        client.emitDaemonLog("daemon pid=${ProcessHandle.current().pid()} build/new name=$projName")
        val newStartNs = System.nanoTime()
        client.emitProgress(
            BuildProgressEvent(
                phase = "scaffold",
                message =
                    if (projName.isNotEmpty()) "Creating project '$projName'"
                    else "Creating project",
                percent = 50,
                status = BuildProgressEvent.STATUS_RUNNING,
            )
        )
        val scaffoldResult =
            try {
                scaffolder(params)
            } catch (e: IllegalArgumentException) {
                val elapsedMs = (System.nanoTime() - newStartNs) / 1_000_000L
                client.emitProgress(
                    BuildProgressEvent(
                        phase = "scaffold",
                        message = "Creating project",
                        percent = 50,
                        status = BuildProgressEvent.STATUS_FAILED,
                        durationMs = elapsedMs,
                    )
                )
                throw InvalidParamsException(e.message ?: "Invalid 'build/new' parameters")
            }
        val newMs = (System.nanoTime() - newStartNs) / 1_000_000L
        val fileCount =
            (scaffoldResult.entries["createdFiles"] as? ConfigNode.ArrayNode)?.elements?.size
        val settledMsg =
            if (fileCount != null) {
                "Created $fileCount ${plural(fileCount, "file", "files")}"
            } else {
                "Created project"
            }
        client.emitProgress(
            BuildProgressEvent(
                phase = "scaffold",
                message = settledMsg,
                percent = 100,
                status = BuildProgressEvent.STATUS_DONE,
                durationMs = newMs,
                count = fileCount,
            )
        )
        return scaffoldResult
    }

    /** `build/format`: formats Kotlin files, or checks them with `check`. */
    fun format(params: ConfigNode.ObjectNode, client: ClientStream): ConfigNode {
        val fmtStartNs = System.nanoTime()
        val projectDir = File(strParam(params, "projectDir") ?: ".").canonicalFile
        val cwd = strParam(params, "cwd")?.let(::File) ?: projectDir
        val check = boolParam(params, "check") ?: false
        val paths =
            (params.entries["paths"] as? ConfigNode.ArrayNode)
                ?.elements
                ?.mapNotNull { (it as? ConfigNode.StringNode)?.value }
                .orEmpty()
        client.emitDaemonLog(
            "daemon pid=${ProcessHandle.current().pid()} build/format project=${projectDir.absolutePath} check=$check"
        )
        val manifest =
            try {
                ManifestLoader.findManifestFile(projectDir)?.let {
                    ManifestLoader.load(projectDir).manifest
                }
            } catch (t: Throwable) {
                val elapsedMs = (System.nanoTime() - fmtStartNs) / 1_000_000L
                val manifestDiags = ManifestDiagnostics.fromThrowable(t, projectDir)
                if (manifestDiags.isNotEmpty()) {
                    return manifestFailureResult(t, manifestDiags, elapsedMs)
                }
                throw t
            }
        // With no paths, `crow format` formats the project, so it needs one.
        if (paths.isEmpty() && manifest == null) {
            throw IllegalStateException(
                "No crow.jsonc or crow.toml in ${projectDir.path}: crow format formats a Crow project"
            )
        }
        val discoverStartNs = System.nanoTime()
        val files =
            try {
                KotlinFormatter.targets(projectDir, cwd, paths, manifest)
            } catch (e: IllegalArgumentException) {
                throw InvalidParamsException(e.message ?: "Invalid paths")
            }
        if (files.isEmpty()) {
            throw IllegalStateException(
                if (paths.isEmpty()) "No Kotlin files to format in ${projectDir.path}"
                else "No Kotlin files in ${paths.joinToString(", ")}"
            )
        }
        val discoverMs = (System.nanoTime() - discoverStartNs) / 1_000_000L
        client.emitProgress(
            BuildProgressEvent(
                phase = "discover",
                message = "Found ${files.size} Kotlin ${plural(files.size, "file", "files")}",
                percent = 20,
                status = BuildProgressEvent.STATUS_DONE,
                durationMs = discoverMs,
                count = files.size,
                subStep = true,
            )
        )
        val stepStartNs = System.nanoTime()
        val fileNoun = plural(files.size, "file", "files")
        client.emitProgress(
            BuildProgressEvent(
                phase = "format",
                message =
                    if (check) "Checking ${files.size} Kotlin $fileNoun"
                    else "Formatting ${files.size} Kotlin $fileNoun",
                percent = 50,
                status = BuildProgressEvent.STATUS_RUNNING,
                count = files.size,
            )
        )
        val res = KotlinFormatter().format(files, check)
        val stepMs = (System.nanoTime() - stepStartNs) / 1_000_000L
        val failed = res.failures.isNotEmpty() || (check && res.changed.isNotEmpty())
        client.emitProgress(
            BuildProgressEvent(
                phase = "format",
                message =
                    if (check) "Checked ${files.size} Kotlin $fileNoun"
                    else "Formatted ${files.size} Kotlin $fileNoun",
                percent = 100,
                status =
                    if (failed) BuildProgressEvent.STATUS_FAILED
                    else BuildProgressEvent.STATUS_DONE,
                durationMs = stepMs,
                count = files.size,
            )
        )
        fun shown(f: File): String = f.relativeToOrNull(projectDir)?.path ?: f.path
        val output = buildString {
            when {
                res.changed.isEmpty() -> append("All ${files.size} file(s) are formatted.")
                check -> append("Would reformat ${res.changed.size} of ${files.size} file(s):")
                else -> append("Reformatted ${res.changed.size} of ${files.size} file(s):")
            }
            for (f in res.changed) append("\n  ").append(shown(f))
            if (res.failures.isNotEmpty()) {
                append("\nktfmt couldn't read:")
                for (line in res.failures) append("\n  ").append(line)
            }
        }
        val totalFmtMs = (System.nanoTime() - fmtStartNs) / 1_000_000L
        val formatEntries =
            linkedMapOf<String, ConfigNode>(
                "changedFiles" to
                    ConfigNode.ArrayNode(res.changed.map { ConfigNode.StringNode(shown(it)) }),
                "check" to ConfigNode.BoolNode(check),
                "durationMs" to ConfigNode.IntNode(totalFmtMs),
                "exitCode" to ConfigNode.IntNode(if (failed) 1L else 0L),
                "failures" to ConfigNode.ArrayNode(res.failures.map(ConfigNode::StringNode)),
                "files" to ConfigNode.IntNode(files.size.toLong()),
                "ok" to ConfigNode.BoolNode(!failed),
                "output" to ConfigNode.StringNode(output),
            )
        if (failed) {
            val kind = if (res.failures.isNotEmpty()) "format_error" else "format_check_failed"
            val help =
                if (check && res.changed.isNotEmpty()) {
                    "Run 'crow format' to reformat these files."
                } else {
                    null
                }
            formatEntries["error"] = DaemonErrorEnvelope.errorNode(kind, output, help)
        }
        return ConfigNode.ObjectNode(formatEntries)
    }

    /** `project/lint`: architecture rules, then the compiler's correctness checks. */
    fun lint(params: ConfigNode.ObjectNode, client: ClientStream): ConfigNode {
        val lintStartNs = System.nanoTime()
        val projectDir = File(strParam(params, "projectDir") ?: ".").canonicalFile
        val strict = boolParam(params, "strict") ?: false
        val maxLines = optionalPositiveIntParam(params, "maxLines") ?: LintOptions.DEFAULT_MAX_LINES
        val flavor = strParam(params, "flavor")?.takeIf { it.isNotBlank() }
        val clientEnv = envParam(params)
        val skipCompiler = boolParam(params, "skipCompiler") ?: false
        client.emitDaemonLog(
            "daemon pid=${ProcessHandle.current().pid()} project/lint project=${projectDir.absolutePath} strict=$strict"
        )
        val manifest =
            try {
                ManifestLoader.findManifestFile(projectDir)?.let {
                    ManifestLoader.load(projectDir).manifest
                }
            } catch (t: Throwable) {
                val elapsedMs = (System.nanoTime() - lintStartNs) / 1_000_000L
                val manifestDiags = ManifestDiagnostics.fromThrowable(t, projectDir)
                if (manifestDiags.isNotEmpty()) {
                    return manifestFailureResult(t, manifestDiags, elapsedMs)
                }
                throw t
            }
                ?: throw IllegalStateException(
                    "No crow.jsonc or crow.toml in ${projectDir.path}: crow lint requires a Crow project"
                )

        client.emitProgress(
            BuildProgressEvent(
                phase = "lint",
                message = "Checking architecture & code health rules",
                percent = 25,
                status = BuildProgressEvent.STATUS_RUNNING,
            )
        )
        val archResult =
            try {
                CrowLinter.lintProject(
                    projectDir = projectDir,
                    manifest = manifest,
                    flavor = flavor,
                    options =
                        LintOptions(
                            maxLines = maxLines,
                            rootPackage = manifest.packageName,
                        ),
                )
            } catch (t: Throwable) {
                val elapsedMs = (System.nanoTime() - lintStartNs) / 1_000_000L
                val manifestDiags = ManifestDiagnostics.fromThrowable(t, projectDir)
                if (manifestDiags.isNotEmpty()) {
                    return manifestFailureResult(t, manifestDiags, elapsedMs)
                }
                throw t
            }
        client.emitProgress(
            BuildProgressEvent(
                phase = "lint",
                message =
                    "Scanned ${archResult.filesScanned} Kotlin ${plural(archResult.filesScanned, "file", "files")}",
                percent = 55,
                status = BuildProgressEvent.STATUS_DONE,
                count = archResult.filesScanned,
                subStep = true,
            )
        )

        val compilerDiags = ArrayList<CompileDiagnostic>()
        val compilerFindings = ArrayList<LintFinding>()
        var compilerError: String? = null
        if (!skipCompiler) {
            client.emitProgress(
                BuildProgressEvent(
                    phase = "compiler",
                    message = "Running K2 + Crow correctness checks (CR30xx)",
                    percent = 70,
                    status = BuildProgressEvent.STATUS_RUNNING,
                )
            )
            val diagRes =
                services.withProjectLock(projectDir) {
                    services.androidPipeline.checkDiagnostics(
                        projectDir = projectDir,
                        options =
                            AndroidBuildOptions(
                                cacheDir = File(services.config.crowHome, "cache"),
                                flavor = flavor,
                                env = clientEnv,
                            ),
                    )
                }
            compilerDiags += diagRes.diagnostics
            if (!diagRes.ok && diagRes.errorMessage != null) {
                compilerError = diagRes.errorMessage
            }
            for (d in diagRes.diagnostics) {
                val code = d.code
                val isError =
                    d.severity.equals("error", ignoreCase = true) ||
                        d.severity.equals("exception", ignoreCase = true)
                if (isError || (code != null && code.startsWith("CR"))) {
                    val relFile =
                        d.file?.let { raw ->
                            runCatching {
                                    File(raw).canonicalFile.relativeTo(projectDir).path
                                }
                                .getOrElse { raw }
                                .replace(File.separatorChar, '/')
                        } ?: ""
                    compilerFindings +=
                        LintFinding(
                            rule = code ?: if (isError) "KOTLIN_ERROR" else "KOTLIN_WARNING",
                            severity = if (isError) LintSeverity.ERROR else LintSeverity.WARNING,
                            file = relFile,
                            line = d.line.coerceAtLeast(1),
                            column = d.column.coerceAtLeast(1),
                            message = d.message,
                        )
                }
            }
            client.emitProgress(
                BuildProgressEvent(
                    phase = "compiler",
                    message = "Finished K2 correctness checks",
                    percent = 95,
                    status = BuildProgressEvent.STATUS_DONE,
                    subStep = true,
                )
            )
        }

        val allFindings = archResult.findings + compilerFindings
        val errorCount = allFindings.count { it.severity == LintSeverity.ERROR }
        val warningCount = allFindings.count { it.severity == LintSeverity.WARNING }
        val failed = errorCount > 0 || compilerError != null || (strict && warningCount > 0)
        val elapsedMs = (System.nanoTime() - lintStartNs) / 1_000_000L
        client.emitProgress(
            BuildProgressEvent(
                phase = "lint",
                message =
                    if (failed) {
                        "Lint failed ($errorCount ${plural(errorCount, "error", "errors")}, $warningCount ${plural(warningCount, "warning", "warnings")})"
                    } else {
                        "Lint passed ($warningCount ${plural(warningCount, "warning", "warnings")})"
                    },
                percent = 100,
                status =
                    if (failed) BuildProgressEvent.STATUS_FAILED
                    else BuildProgressEvent.STATUS_DONE,
                durationMs = elapsedMs,
            )
        )

        val output = buildString {
            if (allFindings.isEmpty() && compilerError == null) {
                append(
                    "No lint issues in ${archResult.filesScanned} ${plural(archResult.filesScanned, "file", "files")}."
                )
            } else {
                for (f in allFindings) {
                    appendLine(f.format())
                }
                if (compilerError != null && errorCount == 0) {
                    appendLine(compilerError)
                }
                append(
                    "Found $errorCount ${plural(errorCount, "error", "errors")} and $warningCount ${plural(warningCount, "warning", "warnings")} across ${archResult.filesScanned} ${plural(archResult.filesScanned, "file", "files")}."
                )
            }
        }
        val findingsNode =
            ConfigNode.ArrayNode(
                allFindings.map { f ->
                    ConfigNode.ObjectNode(
                        linkedMapOf(
                            "column" to ConfigNode.IntNode(f.column.toLong()),
                            "file" to ConfigNode.StringNode(f.file),
                            "line" to ConfigNode.IntNode(f.line.toLong()),
                            "message" to ConfigNode.StringNode(f.message),
                            "rule" to ConfigNode.StringNode(f.rule),
                            "severity" to
                                ConfigNode.StringNode(
                                    if (f.severity == LintSeverity.ERROR) "error" else "warning"
                                ),
                        )
                    )
                }
            )
        val lintEntries =
            linkedMapOf<String, ConfigNode>(
                "diagnostics" to diagnosticsArrayNode(compilerDiags),
                "durationMs" to ConfigNode.IntNode(elapsedMs),
                "errorCount" to ConfigNode.IntNode(errorCount.toLong()),
                "exitCode" to ConfigNode.IntNode(if (failed) 1L else 0L),
                "filesScanned" to ConfigNode.IntNode(archResult.filesScanned.toLong()),
                "findings" to findingsNode,
                "ok" to ConfigNode.BoolNode(!failed),
                "output" to ConfigNode.StringNode(output),
                "strict" to ConfigNode.BoolNode(strict),
                "warningCount" to ConfigNode.IntNode(warningCount.toLong()),
            )
        if (failed) {
            val help =
                if (strict && errorCount == 0 && warningCount > 0) {
                    "Re-run without --strict, fix the warnings, or suppress with @Suppress(\"CR30xx\") / // crow-lint:disable CL1004."
                } else {
                    "Fix the reported architecture/correctness violations (see docs/APP-STRUCTURE.md)."
                }
            lintEntries["error"] = DaemonErrorEnvelope.errorNode("lint_failed", output, help)
        }
        return ConfigNode.ObjectNode(lintEntries)
    }

    /** `project/version` and `project/update-version` replies (see [ProjectVersion]). */
    private fun projectVersionNode(status: ProjectVersion.Status): ConfigNode =
        ConfigNode.ObjectNode(
            linkedMapOf(
                "ok" to ConfigNode.BoolNode(true),
                "manifestFile" to ConfigNode.StringNode(status.manifestFile.absolutePath),
                "projectVersion" to ConfigNode.StringNode(status.projectVersion),
                "toolchainVersion" to ConfigNode.StringNode(status.toolchainVersion),
                "relation" to ConfigNode.StringNode(status.relation.name.lowercase()),
                "changes" to
                    ConfigNode.ArrayNode(
                        status.changes.map { c ->
                            ConfigNode.ObjectNode(
                                linkedMapOf(
                                    "key" to ConfigNode.StringNode(c.key),
                                    "from" to ConfigNode.StringNode(c.from),
                                    "to" to ConfigNode.StringNode(c.to),
                                )
                            )
                        }
                    ),
            )
        )
}
