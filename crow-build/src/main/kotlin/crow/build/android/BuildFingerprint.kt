package crow.build.android

import crow.build.resolve.CrowLock
import crow.build.resolve.MavenResolver
import crow.build.resolve.ResolvedArtifact
import crow.build.resolve.ResolvedGraph
import crow.codegen.CrowVersion
import crow.codegen.manifest.ConfigNode
import crow.codegen.manifest.JsoncParser
import crow.codegen.manifest.ManifestLoader
import crow.codegen.manifest.ResolvedFlavorManifest
import crow.codegen.manifest.toCanonicalJson
import crow.live.CompileDiagnostic
import java.io.File
import java.net.URI
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileVisitOption
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.EnumSet
import java.util.concurrent.atomic.AtomicLong

/**
 * Snapshot of a single file's path, filesystem stat metadata, and SHA-256 content digest.
 *
 * The stat metadata `(size, mtimeSec, mtimeNano)` serves as a cheap prefilter for inputs that are
 * older than the racy-clean window; outputs are always content-hashed on verification.
 */
internal data class FileSnapshot(
    val key: String,
    val path: String,
    val size: Long,
    val mtimeSec: Long,
    val mtimeNano: Int,
    val sha256: String,
) {
    fun toConfigNode(): ConfigNode.ObjectNode =
        ConfigNode.ObjectNode(
            linkedMapOf(
                "key" to ConfigNode.StringNode(key),
                "mtimeNano" to ConfigNode.IntNode(mtimeNano.toLong()),
                "mtimeSec" to ConfigNode.IntNode(mtimeSec),
                "path" to ConfigNode.StringNode(path),
                "sha256" to ConfigNode.StringNode(sha256),
                "size" to ConfigNode.IntNode(size),
            )
        )

    companion object {
        fun fromConfigNode(node: ConfigNode?): FileSnapshot? {
            val obj = node as? ConfigNode.ObjectNode ?: return null
            val key = (obj.entries["key"] as? ConfigNode.StringNode)?.value ?: return null
            val path = (obj.entries["path"] as? ConfigNode.StringNode)?.value ?: return null
            val size = (obj.entries["size"] as? ConfigNode.IntNode)?.value ?: return null
            val mtimeSec = (obj.entries["mtimeSec"] as? ConfigNode.IntNode)?.value ?: return null
            val mtimeNano = (obj.entries["mtimeNano"] as? ConfigNode.IntNode)?.value?.toInt() ?: return null
            val sha256 = (obj.entries["sha256"] as? ConfigNode.StringNode)?.value ?: return null
            return FileSnapshot(key, path, size, mtimeSec, mtimeNano, sha256)
        }
    }
}

/**
 * Recorded identity of one resolved dependency artifact (plus its unpacked AAR marker and any
 * local `file:` repository source so in-place `mavenLocal` republishes invalidate cleanly).
 */
internal data class ArtifactSnapshot(
    val gav: String,
    val packaging: String,
    val url: String,
    val sha256: String,
    val localFile: FileSnapshot,
    val unpackedAarRoot: String?,
    val fileUrlSource: FileSnapshot?,
) {
    fun toConfigNode(): ConfigNode.ObjectNode =
        ConfigNode.ObjectNode(
            linkedMapOf(
                "fileUrlSource" to (fileUrlSource?.toConfigNode() ?: ConfigNode.NullNode()),
                "gav" to ConfigNode.StringNode(gav),
                "localFile" to localFile.toConfigNode(),
                "packaging" to ConfigNode.StringNode(packaging),
                "sha256" to ConfigNode.StringNode(sha256),
                "unpackedAarRoot" to
                    (unpackedAarRoot?.let(ConfigNode::StringNode) ?: ConfigNode.NullNode()),
                "url" to ConfigNode.StringNode(url),
            )
        )

    companion object {
        fun fromConfigNode(node: ConfigNode?): ArtifactSnapshot? {
            val obj = node as? ConfigNode.ObjectNode ?: return null
            val gav = (obj.entries["gav"] as? ConfigNode.StringNode)?.value ?: return null
            val packaging = (obj.entries["packaging"] as? ConfigNode.StringNode)?.value ?: return null
            val url = (obj.entries["url"] as? ConfigNode.StringNode)?.value ?: return null
            val sha256 = (obj.entries["sha256"] as? ConfigNode.StringNode)?.value ?: return null
            val localFile = FileSnapshot.fromConfigNode(obj.entries["localFile"]) ?: return null
            val unpackedAarRoot = (obj.entries["unpackedAarRoot"] as? ConfigNode.StringNode)?.value
            val fileUrlSource =
                when (val raw = obj.entries["fileUrlSource"]) {
                    null,
                    is ConfigNode.NullNode -> null
                    else -> FileSnapshot.fromConfigNode(raw) ?: return null
                }
            return ArtifactSnapshot(
                gav = gav,
                packaging = packaging,
                url = url,
                sha256 = sha256,
                localFile = localFile,
                unpackedAarRoot = unpackedAarRoot,
                fileUrlSource = fileUrlSource,
            )
        }
    }
}

/**
 * Whole-build fingerprint persisted at `<buildRoot>/build-fingerprint.json` after a successful
 * Android build.
 */
internal data class BuildFingerprintRecord(
    val schemaVersion: Int,
    val savedAtEpochMillis: Long,
    val configDigest: String,
    val manifestFile: FileSnapshot,
    val lockFile: FileSnapshot?,
    val artifacts: List<ArtifactSnapshot>,
    val inputFiles: List<FileSnapshot>,
    val outputs: List<FileSnapshot>,
    val applicationId: String,
    val launchActivity: String?,
    val diagnostics: List<CompileDiagnostic>,
) {
    fun toConfigNode(): ConfigNode.ObjectNode =
        ConfigNode.ObjectNode(
            linkedMapOf(
                "applicationId" to ConfigNode.StringNode(applicationId),
                "artifacts" to ConfigNode.ArrayNode(artifacts.map { it.toConfigNode() }),
                "configDigest" to ConfigNode.StringNode(configDigest),
                "diagnostics" to ConfigNode.ArrayNode(diagnostics.map(BuildFingerprint::encodeDiagnostic)),
                "inputFiles" to ConfigNode.ArrayNode(inputFiles.map { it.toConfigNode() }),
                "launchActivity" to
                    (launchActivity?.let(ConfigNode::StringNode) ?: ConfigNode.NullNode()),
                "lockFile" to (lockFile?.toConfigNode() ?: ConfigNode.NullNode()),
                "manifestFile" to manifestFile.toConfigNode(),
                "outputs" to ConfigNode.ArrayNode(outputs.map { it.toConfigNode() }),
                "savedAtEpochMillis" to ConfigNode.IntNode(savedAtEpochMillis),
                "schemaVersion" to ConfigNode.IntNode(schemaVersion.toLong()),
            )
        )

    companion object {
        fun fromConfigNode(node: ConfigNode?): BuildFingerprintRecord? {
            val obj = node as? ConfigNode.ObjectNode ?: return null
            val schemaVersion =
                (obj.entries["schemaVersion"] as? ConfigNode.IntNode)?.value?.toInt() ?: return null
            if (schemaVersion != BuildFingerprint.SCHEMA_VERSION) return null
            val savedAt = (obj.entries["savedAtEpochMillis"] as? ConfigNode.IntNode)?.value ?: return null
            val configDigest =
                (obj.entries["configDigest"] as? ConfigNode.StringNode)?.value ?: return null
            val manifestFile = FileSnapshot.fromConfigNode(obj.entries["manifestFile"]) ?: return null
            val lockFile =
                when (val raw = obj.entries["lockFile"]) {
                    null,
                    is ConfigNode.NullNode -> null
                    else -> FileSnapshot.fromConfigNode(raw) ?: return null
                }
            val artifactsArr = obj.entries["artifacts"] as? ConfigNode.ArrayNode ?: return null
            val artifacts =
                artifactsArr.elements.map { ArtifactSnapshot.fromConfigNode(it) ?: return null }
            val inputArr = obj.entries["inputFiles"] as? ConfigNode.ArrayNode ?: return null
            val inputFiles =
                inputArr.elements.map { FileSnapshot.fromConfigNode(it) ?: return null }
            val outputsArr = obj.entries["outputs"] as? ConfigNode.ArrayNode ?: return null
            val outputs =
                outputsArr.elements.map { FileSnapshot.fromConfigNode(it) ?: return null }
            val applicationId =
                (obj.entries["applicationId"] as? ConfigNode.StringNode)?.value ?: return null
            val launchActivity = (obj.entries["launchActivity"] as? ConfigNode.StringNode)?.value
            val diagArr = obj.entries["diagnostics"] as? ConfigNode.ArrayNode ?: return null
            val diagnostics =
                diagArr.elements.map { BuildFingerprint.decodeDiagnostic(it) ?: return null }
            return BuildFingerprintRecord(
                schemaVersion = schemaVersion,
                savedAtEpochMillis = savedAt,
                configDigest = configDigest,
                manifestFile = manifestFile,
                lockFile = lockFile,
                artifacts = artifacts,
                inputFiles = inputFiles,
                outputs = outputs,
                applicationId = applicationId,
                launchActivity = launchActivity,
                diagnostics = diagnostics,
            )
        }
    }
}

/** Per-stage fingerprint persisted at `<buildRoot>/stages/<stage>.json`. */
internal data class StageStamp(
    val schemaVersion: Int,
    val inputHash: String,
    val savedAtEpochMillis: Long,
    val outputs: List<FileSnapshot>,
    val diagnostics: List<CompileDiagnostic> = emptyList(),
) {
    fun toConfigNode(): ConfigNode.ObjectNode =
        ConfigNode.ObjectNode(
            linkedMapOf(
                "diagnostics" to ConfigNode.ArrayNode(diagnostics.map(BuildFingerprint::encodeDiagnostic)),
                "inputHash" to ConfigNode.StringNode(inputHash),
                "outputs" to ConfigNode.ArrayNode(outputs.map { it.toConfigNode() }),
                "savedAtEpochMillis" to ConfigNode.IntNode(savedAtEpochMillis),
                "schemaVersion" to ConfigNode.IntNode(schemaVersion.toLong()),
            )
        )

    companion object {
        fun fromConfigNode(node: ConfigNode?): StageStamp? {
            val obj = node as? ConfigNode.ObjectNode ?: return null
            val schemaVersion =
                (obj.entries["schemaVersion"] as? ConfigNode.IntNode)?.value?.toInt() ?: return null
            if (schemaVersion != BuildFingerprint.SCHEMA_VERSION) return null
            val inputHash = (obj.entries["inputHash"] as? ConfigNode.StringNode)?.value ?: return null
            val savedAt = (obj.entries["savedAtEpochMillis"] as? ConfigNode.IntNode)?.value ?: return null
            val outputsArr = obj.entries["outputs"] as? ConfigNode.ArrayNode ?: return null
            val outputs =
                outputsArr.elements.map { FileSnapshot.fromConfigNode(it) ?: return null }
            val diagArr = obj.entries["diagnostics"] as? ConfigNode.ArrayNode ?: return null
            val diagnostics =
                diagArr.elements.map { BuildFingerprint.decodeDiagnostic(it) ?: return null }
            return StageStamp(
                schemaVersion = schemaVersion,
                inputHash = inputHash,
                savedAtEpochMillis = savedAt,
                outputs = outputs,
                diagnostics = diagnostics,
            )
        }
    }
}

/**
 * Deterministic fingerprinting and stage-cache helpers for [AndroidBuildPipeline].
 *
 * Uses `(path, size, mtimeSec, mtimeNano)` as a fast prefilter for input files that are strictly
 * older than the racy-clean window ([RACY_CLEAN_WINDOW_MS]), and falls back to SHA-256 content
 * hashing whenever a file is recently modified or its stat metadata changed. Build outputs are
 * always verified by existence, size, and SHA-256 content hash so a modified or truncated output
 * never reports up-to-date.
 */
internal object BuildFingerprint {
    const val SCHEMA_VERSION: Int = 1
    const val BUILD_FINGERPRINT_FILENAME: String = "build-fingerprint.json"
    const val STAGES_DIR_NAME: String = "stages"
    const val RACY_CLEAN_WINDOW_MS: Long = 2_000L

    private val tmpCounter = AtomicLong(0L)

    /** Optional test hook for simulating a `crow-build` / Crow version upgrade. */
    @Volatile internal var toolVersionOverrideForTests: String? = null

    fun fingerprintFile(buildRoot: File): File = File(buildRoot, BUILD_FINGERPRINT_FILENAME)

    fun stageFile(buildRoot: File, stageName: String): File =
        File(File(buildRoot, STAGES_DIR_NAME), "$stageName.json")

    /** Framed SHA-256 hasher whose fields cannot collide via concatenation. */
    class Hasher {
        private val md = MessageDigest.getInstance("SHA-256")

        fun put(key: String, value: String?): Hasher {
            updateLenPrefixed(key)
            if (value == null) {
                md.update(0.toByte())
            } else {
                md.update(1.toByte())
                updateLenPrefixed(value)
            }
            return this
        }

        fun put(key: String, value: Boolean): Hasher = put(key, if (value) "1" else "0")

        fun put(key: String, value: Int): Hasher = put(key, value.toString())

        fun put(key: String, value: Long): Hasher = put(key, value.toString())

        fun putList(key: String, values: List<String>): Hasher {
            updateLenPrefixed(key)
            updateInt(values.size)
            for (v in values) {
                updateLenPrefixed(v)
            }
            return this
        }

        fun digestHex(): String = bytesToHex(md.digest())

        private fun updateLenPrefixed(text: String) {
            val bytes = text.encodeToByteArray()
            updateInt(bytes.size)
            md.update(bytes)
        }

        private fun updateInt(v: Int) {
            md.update(((v ushr 24) and 0xFF).toByte())
            md.update(((v ushr 16) and 0xFF).toByte())
            md.update(((v ushr 8) and 0xFF).toByte())
            md.update((v and 0xFF).toByte())
        }
    }

    /**
     * A [Hasher] seeded with the fingerprint schema and Crow's toolchain identity. Every stage stamp
     * starts from it: a new crow-build can change compiler, aapt2, D8 or signing flags without any
     * input file changing, and those stages must rerun after an upgrade.
     */
    fun stageHasher(): Hasher =
        Hasher()
            .put("schemaVersion", SCHEMA_VERSION)
            .put("crowVersion", toolVersionOverrideForTests ?: CrowVersion.CURRENT)
            .put("crowBuildCodeSource", codeSourceIdentity(AndroidBuildPipeline::class.java))
            .put("crowCodegenCodeSource", codeSourceIdentity(ManifestLoader::class.java))

    fun sha256Hex(text: String): String = sha256Hex(text.encodeToByteArray())

    fun sha256Hex(bytes: ByteArray): String =
        bytesToHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun bytesToHex(bytes: ByteArray): String {
        val hex = CharArray(bytes.size * 2)
        val digits = "0123456789abcdef"
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            hex[i * 2] = digits[v ushr 4]
            hex[i * 2 + 1] = digits[v and 0x0F]
        }
        return String(hex)
    }

    /**
     * Snapshots [file] under [key]. Reuses [previous]'s SHA-256 only when [alwaysHash] is `false`,
     * path and stat metadata match identically, and the file's mtime is strictly older than
     * [referenceEpochMillis] by at least [RACY_CLEAN_WINDOW_MS].
     */
    fun snapshotFile(
        file: File,
        key: String,
        previous: FileSnapshot? = null,
        referenceEpochMillis: Long = 0L,
        alwaysHash: Boolean = false,
    ): FileSnapshot? {
        if (!file.isFile) return null
        val canonicalPath =
            try {
                file.canonicalPath
            } catch (_: Throwable) {
                return null
            }
        val attrs =
            try {
                Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
            } catch (_: Throwable) {
                return null
            }
        if (!attrs.isRegularFile) return null
        val size = attrs.size()
        val mtime = attrs.lastModifiedTime()
        val inst = mtime.toInstant()
        val mtimeSec = inst.epochSecond
        val mtimeNano = inst.nano
        val mtimeMillis = mtime.toMillis()

        val sha =
            if (
                !alwaysHash &&
                    previous != null &&
                    previous.key == key &&
                    previous.path == canonicalPath &&
                    previous.size == size &&
                    previous.mtimeSec == mtimeSec &&
                    previous.mtimeNano == mtimeNano &&
                    referenceEpochMillis > 0L &&
                    (referenceEpochMillis - mtimeMillis) >= RACY_CLEAN_WINDOW_MS
            ) {
                previous.sha256
            } else if (!alwaysHash) {
                MavenResolver.cachedSha256Hex(file)
            } else {
                CrowLock.sha256Hex(file)
            }

        return FileSnapshot(
            key = key,
            path = canonicalPath,
            size = size,
            mtimeSec = mtimeSec,
            mtimeNano = mtimeNano,
            sha256 = sha,
        )
    }

    /**
     * Verifies an output file strictly by existence, size, and SHA-256 content hash (never
     * trusting mtime alone).
     */
    fun verifyOutputFile(expected: FileSnapshot, file: File): Boolean {
        if (!file.isFile) return false
        val canonical =
            try {
                file.canonicalPath
            } catch (_: Throwable) {
                return false
            }
        if (canonical != expected.path) return false
        if (file.length() != expected.size) return false
        val actualSha =
            try {
                CrowLock.sha256Hex(file)
            } catch (_: Throwable) {
                return false
            }
        return actualSha == expected.sha256
    }

    /**
     * Collects all regular files under [rootDir] matching [filter], returning `(relativePosixPath,
     * File)` pairs sorted deterministically by relative path.
     */
    fun collectDirectoryFiles(
        rootDir: File?,
        filter: (File) -> Boolean = { true },
    ): List<Pair<String, File>> {
        if (rootDir == null || !rootDir.isDirectory) return emptyList()
        val canonicalRoot =
            try {
                rootDir.canonicalFile.toPath()
            } catch (_: Throwable) {
                return emptyList()
            }
        val out = ArrayList<Pair<String, File>>()
        Files.walkFileTree(
            canonicalRoot,
            EnumSet.noneOf(FileVisitOption::class.java),
            Int.MAX_VALUE,
            object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (!attrs.isRegularFile) return FileVisitResult.CONTINUE
                    val asFile = file.toFile()
                    if (filter(asFile)) {
                        val rel = canonicalRoot.relativize(file).toString().replace(File.separatorChar, '/')
                        out += rel to asFile
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: java.io.IOException): FileVisitResult =
                    FileVisitResult.CONTINUE
            },
        )
        out.sortBy { it.first }
        return out
    }

    /**
     * Snapshots all regular files matching [filter] under [dir] with key prefix `keyPrefix`.
     */
    fun snapshotDirectory(
        dir: File?,
        keyPrefix: String,
        filter: (File) -> Boolean = { true },
        previousByKey: Map<String, FileSnapshot> = emptyMap(),
        referenceEpochMillis: Long = 0L,
        alwaysHash: Boolean = false,
    ): List<FileSnapshot> {
        val files = collectDirectoryFiles(dir, filter)
        if (files.isEmpty()) return emptyList()
        val out = ArrayList<FileSnapshot>(files.size)
        for ((rel, f) in files) {
            val key = "$keyPrefix:$rel"
            val snap =
                snapshotFile(
                    file = f,
                    key = key,
                    previous = previousByKey[key],
                    referenceEpochMillis = referenceEpochMillis,
                    alwaysHash = alwaysHash,
                ) ?: continue
            out += snap
        }
        return out
    }

    /** Computes a deterministic SHA-256 digest of a file or directory on a classpath. */
    fun classpathEntryDigest(entry: File): String {
        val canonical =
            try {
                entry.canonicalPath
            } catch (_: Throwable) {
                entry.absolutePath
            }
        return when {
            entry.isFile -> "file:$canonical:${MavenResolver.cachedSha256Hex(entry)}"
            entry.isDirectory -> {
                val h = Hasher().put("dir", canonical)
                for ((rel, f) in collectDirectoryFiles(entry)) {
                    h.put(rel, MavenResolver.cachedSha256Hex(f))
                }
                "dir:$canonical:${h.digestHex()}"
            }
            else -> "missing:$canonical"
        }
    }

    /** Computes a deterministic identity string for a JVM tool jar or class directory. */
    fun codeSourceIdentity(cls: Class<*>): String {
        val loc = cls.protectionDomain?.codeSource?.location ?: return "unknown:${cls.name}"
        val file = runCatching { File(loc.toURI()) }.getOrNull() ?: return loc.toString()
        return when {
            file.isFile -> {
                val attrs = runCatching {
                    Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
                }.getOrNull()
                if (attrs != null) {
                    val inst = attrs.lastModifiedTime().toInstant()
                    "jar:${file.canonicalPath}:${attrs.size()}:${inst.epochSecond}:${inst.nano}"
                } else {
                    "jar:${file.canonicalPath}:${file.length()}:${file.lastModified()}"
                }
            }
            file.isDirectory -> "dir:${file.canonicalPath}"
            else -> file.absolutePath
        }
    }

    /** Computes a fast stat-and-version identity string for an SDK binary or tool jar. */
    fun toolFileIdentity(file: File?, alwaysHashIfSmall: Boolean = false): String {
        if (file == null || !file.exists()) return "absent"
        val canonical = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
        val attrs = runCatching {
            Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
        }.getOrNull() ?: return "file:$canonical:${file.length()}:${file.lastModified()}"
        val inst = attrs.lastModifiedTime().toInstant()
        val extra =
            if (alwaysHashIfSmall && file.isFile) {
                ":${MavenResolver.cachedSha256Hex(file)}"
            } else {
                ""
            }
        return "file:$canonical:${attrs.size()}:${inst.epochSecond}:${inst.nano}$extra"
    }

    /**
     * Computes a one-way SHA-256 digest of signing credentials without ever exposing or persisting
     * plaintext passwords or base64 keystore bytes.
     *
     * Returns `null` for debug builds whose keystore does not yet exist on disk (so the build runs
     * and creates it).
     */
    fun computeSigningDigest(
        projectDir: File,
        resolvedFlavor: ResolvedFlavorManifest,
        options: AndroidBuildOptions,
    ): String? {
        if (!options.release) {
            val ks = options.keystoreFile
            if (!ks.isFile) return null
            val ksSha = CrowLock.sha256Hex(ks)
            return Hasher()
                .put("mode", "debug")
                .put("keystorePath", ks.canonicalPath)
                .put("keystoreSha256", ksSha)
                .digestHex()
        }
        return ReleaseSigningResolver.resolve(
                projectDir = projectDir,
                manifest = resolvedFlavor.manifest,
                options = options,
                signingEnvPrefix = resolvedFlavor.signingEnvPrefix,
                flavorName = resolvedFlavor.flavorName,
                materializeBase64 = false,
            )
            .use { resolved ->
                val creds = resolved.credentials
                val ksSourceDigest =
                    if (resolved.keystoreBytesSha256 != null) {
                        "base64:${resolved.keystoreBytesSha256}"
                    } else {
                        "file:${creds.keystoreFile.canonicalPath}:${CrowLock.sha256Hex(creds.keystoreFile)}"
                    }
                Hasher()
                    .put("mode", "release")
                    .put("keystore", ksSourceDigest)
                    .put("keyAliasSha256", sha256Hex(creds.keyAlias))
                    .put("storePasswordSha256", sha256Hex(creds.storePassword))
                    .put("keyPasswordSha256", sha256Hex(creds.keyPassword))
                    .digestHex()
            }
    }

    /**
     * Computes the deterministic digest of all build options, toolchain versions/identities,
     * resolved flavor manifest (including `${env:...}` expansions), signing config, and
     * extra classpath/repository settings.
     */
    fun computeConfigDigest(
        options: AndroidBuildOptions,
        resolvedFlavor: ResolvedFlavorManifest,
        hotReloadBuild: Boolean,
        sdkTools: AndroidSdkTools,
        androidJar: File,
        r8JarForFingerprint: File,
        signingDigest: String,
    ): String {
        val h = Hasher()
        h.put("schemaVersion", SCHEMA_VERSION)
        h.put("crowVersion", toolVersionOverrideForTests ?: CrowVersion.CURRENT)
        h.put("kotlinVersion", CrowVersion.KOTLIN)
        h.put("crowBuildCodeSource", codeSourceIdentity(AndroidBuildPipeline::class.java))
        h.put("crowCodegenCodeSource", codeSourceIdentity(ManifestLoader::class.java))
        h.put("release", options.release)
        h.put("minify", options.minify)
        h.put("locked", options.locked)
        h.put("hotReload", options.hotReload)
        h.put("hotReloadBuild", hotReloadBuild)
        h.put("bundle", options.bundle)
        h.put("apks", options.apks)
        h.put("writeLockfile", options.writeLockfile)
        h.put("cacheDir", options.cacheDir.canonicalPath)
        h.put("requestedFlavor", options.flavor)
        h.put("activeFlavor", resolvedFlavor.flavorName)
        h.put("applicationId", resolvedFlavor.applicationId)
        h.put("signingEnvPrefix", resolvedFlavor.signingEnvPrefix)
        h.put("versionCodeOverride", options.versionCodeOverride?.toString())
        h.put("versionNameOverride", options.versionNameOverride)
        h.put("resolvedVersionCode", resolvedFlavor.versionCode)
        h.put("resolvedVersionName", resolvedFlavor.versionName)
        h.put("resolvedManifestCanonical", resolvedFlavor.manifest.toCanonicalConfigNode().toCanonicalJson())
        h.putList(
            "configValues",
            resolvedFlavor.config.entries.sortedBy { it.key }.map { (k, v) -> "$k=$v" },
        )
        h.putList(
            "extraRepositories",
            options.extraRepositories.map { "${it.name}|${it.url}" },
        )
        h.putList(
            "extraClasspath",
            options.extraClasspath.map(::classpathEntryDigest),
        )
        h.put(
            "crowCompilerPluginJar",
            toolFileIdentity(options.crowCompilerPluginJar, alwaysHashIfSmall = true),
        )
        val autoStdlib = K2BuildCompiler.ensureKotlinStdlibOnClasspath(emptyList())
        h.putList("autoStdlib", autoStdlib.map(::classpathEntryDigest))
        h.put("sdkDir", sdkTools.sdkDir.canonicalPath)
        h.put("buildToolsVersion", sdkTools.buildToolsVersion)
        h.put("aapt2", toolFileIdentity(sdkTools.aapt2))
        h.put("androidJar", toolFileIdentity(androidJar))
        h.put("r8Jar", "${InProcessD8.d8VersionOf(r8JarForFingerprint)}|${toolFileIdentity(r8JarForFingerprint)}")
        h.put("r8ToolchainVersion", R8Toolchain.VERSION)
        h.put("apksignerJar", toolFileIdentity(sdkTools.apksignerJar))
        h.put("apksignerBin", toolFileIdentity(sdkTools.apksignerBin))
        if (options.bundle || options.apks) {
            h.put("bundletoolVersion", BundletoolToolchain.VERSION)
            h.put("bundletoolSha256", BundletoolToolchain.SHA256)
            h.put("javaVersion", System.getProperty("java.version"))
            val jarsigner = runCatching { AabPackager.resolveJdkTool("jarsigner") }.getOrNull()
            h.put("jarsigner", toolFileIdentity(jarsigner))
        }
        h.put("signingDigest", signingDigest)
        return h.digestHex()
    }

    /** Snapshots all resolved dependency artifacts from [resolved]. */
    fun snapshotArtifacts(
        resolved: ResolvedGraph,
        previousByGav: Map<String, ArtifactSnapshot> = emptyMap(),
        referenceEpochMillis: Long = 0L,
    ): List<ArtifactSnapshot> =
        resolved.artifacts.map { art ->
            snapshotArtifact(art, previousByGav[art.gav], referenceEpochMillis)
        }

    private fun snapshotArtifact(
        art: ResolvedArtifact,
        previous: ArtifactSnapshot?,
        referenceEpochMillis: Long,
    ): ArtifactSnapshot {
        val localSnap =
            snapshotFile(
                file = art.localFile,
                key = "artifact:${art.gav}",
                previous = previous?.localFile,
                referenceEpochMillis = referenceEpochMillis,
                alwaysHash = false,
            )
                ?: FileSnapshot(
                    key = "artifact:${art.gav}",
                    path = art.localFile.canonicalPath,
                    size = -1L,
                    mtimeSec = -1L,
                    mtimeNano = -1,
                    sha256 = "",
                )
        val fileUrlSource =
            if (art.url.startsWith("file:")) {
                val srcFile = runCatching { File(URI(art.url)) }.getOrNull()
                if (srcFile != null) {
                    snapshotFile(
                        file = srcFile,
                        key = "fileUrl:${art.gav}",
                        previous = previous?.fileUrlSource,
                        referenceEpochMillis = referenceEpochMillis,
                        alwaysHash = false,
                    )
                } else {
                    null
                }
            } else {
                null
            }
        return ArtifactSnapshot(
            gav = art.gav,
            packaging = art.packaging,
            url = art.url,
            sha256 = art.sha256,
            localFile = localSnap,
            unpackedAarRoot = art.unpackedAar?.rootDir?.canonicalPath,
            fileUrlSource = fileUrlSource,
        )
    }

    /**
     * Verifies that all recorded [artifacts] still exist on disk with matching digests, unpacked
     * AAR markers, and unchanged `file:` source artifacts (catching in-place `mavenLocal` updates).
     */
    fun verifyRecordedArtifacts(
        artifacts: List<ArtifactSnapshot>,
        referenceEpochMillis: Long,
    ): Boolean {
        for (art in artifacts) {
            val localFile = File(art.localFile.path)
            val currentLocal =
                snapshotFile(
                    file = localFile,
                    key = art.localFile.key,
                    previous = art.localFile,
                    referenceEpochMillis = referenceEpochMillis,
                    alwaysHash = false,
                ) ?: return false
            if (currentLocal.sha256 != art.localFile.sha256) return false
            if (art.unpackedAarRoot != null) {
                val marker = File(art.unpackedAarRoot, ".unpacked-ok")
                if (!marker.isFile) return false
            }
            if (art.url.startsWith("file:")) {
                val prevSrc = art.fileUrlSource ?: return false
                val srcFile = File(prevSrc.path)
                val currentSrc =
                    snapshotFile(
                        file = srcFile,
                        key = prevSrc.key,
                        previous = prevSrc,
                        referenceEpochMillis = referenceEpochMillis,
                        alwaysHash = false,
                    ) ?: return false
                if (currentSrc.sha256 != prevSrc.sha256) return false
            }
        }
        return true
    }

    /** Compares two sorted [FileSnapshot] lists by exact key, path, and SHA-256 content hash. */
    fun snapshotsMatchContent(expected: List<FileSnapshot>, actual: List<FileSnapshot>): Boolean {
        if (expected.size != actual.size) return false
        for (i in expected.indices) {
            val e = expected[i]
            val a = actual[i]
            if (e.key != a.key || e.path != a.path || e.sha256 != a.sha256) return false
        }
        return true
    }

    fun readBuildFingerprint(file: File): BuildFingerprintRecord? {
        if (!file.isFile) return null
        return runCatching {
            val node = JsoncParser.parseObject(file.readText(), file.name)
            BuildFingerprintRecord.fromConfigNode(node)
        }
            .getOrNull()
    }

    fun writeBuildFingerprint(file: File, record: BuildFingerprintRecord) {
        writeJsonAtomically(file, record.toConfigNode())
    }

    fun readStageStamp(file: File): StageStamp? {
        if (!file.isFile) return null
        return runCatching {
            val node = JsoncParser.parseObject(file.readText(), file.name)
            StageStamp.fromConfigNode(node)
        }
            .getOrNull()
    }

    fun writeStageStamp(file: File, stamp: StageStamp) {
        writeJsonAtomically(file, stamp.toConfigNode())
    }

    /**
     * Checks whether a stage stamp at [stageFile] matches [expectedInputHash] and all recorded
     * outputs still exist on disk with matching sizes and SHA-256 hashes.
     *
     * When [exactDirScan] is non-null, also verifies that the directory contains no extra files
     * matching [exactDirFilter] beyond those recorded in the stamp.
     */
    fun verifyStageStamp(
        stageFile: File,
        expectedInputHash: String,
        exactDirScan: File? = null,
        exactDirFilter: (File) -> Boolean = { true },
    ): StageStamp? {
        val stamp = readStageStamp(stageFile) ?: return null
        if (stamp.inputHash != expectedInputHash) return null
        for (out in stamp.outputs) {
            if (!verifyOutputFile(out, File(out.path))) return null
        }
        if (exactDirScan != null) {
            val currentPaths =
                collectDirectoryFiles(exactDirScan, exactDirFilter)
                    .map { (_, f) -> f.canonicalPath }
                    .toSet()
            val expectedDirPaths =
                stamp.outputs
                    .map { it.path }
                    .filter { p ->
                        val canonicalDir = exactDirScan.canonicalPath
                        p.startsWith(canonicalDir + File.separator) || p == canonicalDir
                    }
                    .toSet()
            if (currentPaths != expectedDirPaths) return null
        }
        return stamp
    }

    /** Writes [content] to [file] only when missing or different, preserving mtimes when equal. */
    fun writeTextIfChanged(file: File, content: String): Boolean {
        if (file.isFile) {
            val existing = runCatching { file.readText() }.getOrNull()
            if (existing == content) return false
        }
        file.parentFile?.mkdirs()
        file.writeText(content)
        return true
    }

    /** Writes a [ConfigNode] as canonical JSON atomically via temp file + move. */
    fun writeJsonAtomically(file: File, node: ConfigNode) {
        val parent = file.absoluteFile.parentFile
        parent?.mkdirs()
        val tmp =
            File(
                parent ?: File("."),
                "${file.name}.tmp-${ProcessHandle.current().pid()}-${tmpCounter.incrementAndGet()}",
            )
        try {
            tmp.writeText(node.toCanonicalJson() + "\n")
            try {
                Files.move(
                    tmp.toPath(),
                    file.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            if (tmp.exists()) {
                try {
                    tmp.delete()
                } catch (_: Throwable) {}
            }
        }
    }

    fun encodeDiagnostic(d: CompileDiagnostic): ConfigNode.ObjectNode =
        ConfigNode.ObjectNode(
            linkedMapOf(
                "code" to (d.code?.let(ConfigNode::StringNode) ?: ConfigNode.NullNode()),
                "column" to ConfigNode.IntNode(d.column.toLong()),
                "file" to (d.file?.let(ConfigNode::StringNode) ?: ConfigNode.NullNode()),
                "line" to ConfigNode.IntNode(d.line.toLong()),
                "message" to ConfigNode.StringNode(d.message),
                "severity" to ConfigNode.StringNode(d.severity),
            )
        )

    fun decodeDiagnostic(node: ConfigNode?): CompileDiagnostic? {
        val obj = node as? ConfigNode.ObjectNode ?: return null
        val severity = (obj.entries["severity"] as? ConfigNode.StringNode)?.value ?: return null
        val file = (obj.entries["file"] as? ConfigNode.StringNode)?.value
        val line = (obj.entries["line"] as? ConfigNode.IntNode)?.value?.toInt() ?: return null
        val column = (obj.entries["column"] as? ConfigNode.IntNode)?.value?.toInt() ?: return null
        val message = (obj.entries["message"] as? ConfigNode.StringNode)?.value ?: return null
        val code = (obj.entries["code"] as? ConfigNode.StringNode)?.value
        return CompileDiagnostic(
            severity = severity,
            file = file,
            line = line,
            column = column,
            message = message,
            code = code,
        )
    }
}
