package crow.build.resolve

import crow.codegen.manifest.ConfigNode
import crow.codegen.manifest.CrowManifest
import crow.codegen.manifest.JsoncParser
import crow.codegen.manifest.toPrettyJson
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/** Locked variant artifact entry inside [CrowLock]. */
public data class LockedVariant(
    public val url: String,
    public val sha256: String,
    public val packaging: String,
    public val dependencies: List<String> = emptyList(),
)

/** Locked Maven coordinate entry inside [CrowLock]. */
public data class LockedArtifact(
    public val metadata: String,
    public val variants: Map<String, LockedVariant>,
)

/**
 * Deterministic `crow.lock` file model (`BUILD.md §3.3`).
 *
 * Keys and dependency lists are emitted in canonical lexicographical order so identical
 * `crow.jsonc` and `crow.toml` manifests produce byte-identical `crow.lock` files.
 */
public data class CrowLock(
    public val lockVersion: Int = 1,
    public val manifestHash: String,
    public val repositories: List<String>,
    public val artifacts: Map<String, LockedArtifact>,
) {
    /** Serializes this lockfile to canonical, deterministically sorted JSON. */
    public fun toJson(): String {
        val artifactsObj = LinkedHashMap<String, ConfigNode>(artifacts.size)
        for (coord in artifacts.keys.sorted()) {
            val art = artifacts.getValue(coord)
            val variantsObj = LinkedHashMap<String, ConfigNode>(art.variants.size)
            for (vKey in art.variants.keys.sorted()) {
                val v = art.variants.getValue(vKey)
                variantsObj[vKey] =
                    ConfigNode.ObjectNode(
                        linkedMapOf(
                            "dependencies" to
                                ConfigNode.ArrayNode(
                                    v.dependencies.distinct().sorted().map(ConfigNode::StringNode)
                                ),
                            "packaging" to ConfigNode.StringNode(v.packaging),
                            "sha256" to ConfigNode.StringNode(v.sha256),
                            "url" to ConfigNode.StringNode(v.url),
                        )
                    )
            }
            artifactsObj[coord] =
                ConfigNode.ObjectNode(
                    linkedMapOf(
                        "metadata" to ConfigNode.StringNode(art.metadata),
                        "variants" to ConfigNode.ObjectNode(variantsObj),
                    )
                )
        }
        val root =
            ConfigNode.ObjectNode(
                linkedMapOf(
                    "artifacts" to ConfigNode.ObjectNode(artifactsObj),
                    "lockVersion" to ConfigNode.IntNode(lockVersion.toLong()),
                    "manifestHash" to ConfigNode.StringNode(manifestHash),
                    "repositories" to
                        ConfigNode.ArrayNode(repositories.map(ConfigNode::StringNode)),
                )
            )
        return root.toPrettyJson(indentSpaces = 2) + "\n"
    }

    /** Writes this lockfile atomically to [file]. */
    public fun writeTo(file: File) {
        val parent = file.absoluteFile.parentFile
        parent?.mkdirs()
        val tmp =
            File(
                parent ?: File("."),
                "${file.name}.tmp-${ProcessHandle.current().pid()}-${System.nanoTime()}",
            )
        try {
            tmp.writeText(toJson())
            try {
                Files.move(
                    tmp.toPath(),
                    file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            if (tmp.exists()) runCatching { tmp.delete() }
        }
    }

    /**
     * Verifies that this lockfile matches [manifest]'s `manifestHash` (excluding `"$schema"`).
     * Throws [IllegalStateException] in `--locked` mode when out of date.
     */
    public fun verifyMatches(manifest: CrowManifest) {
        val expected = manifest.manifestHash()
        if (manifestHash != expected) {
            throw IllegalStateException(
                "crow.lock is out of date with manifest (--locked mode). " +
                    "Lock manifestHash=$manifestHash, current=$expected. Re-run without --locked to update crow.lock."
            )
        }
    }

    public companion object {
        public const val FILENAME: String = "crow.lock"

        /** Parses a `crow.lock` JSON string into a [CrowLock]. */
        public fun parse(json: String, fileName: String = FILENAME): CrowLock {
            val root = JsoncParser.parseObject(json, fileName)
            val lockVersionNode = root.entries["lockVersion"]
            val lockVersion =
                when (lockVersionNode) {
                    null -> 1
                    is ConfigNode.IntNode -> lockVersionNode.value.toInt()
                    else ->
                        throw IllegalArgumentException(
                            "Invalid 'lockVersion' in $fileName (expected integer 1)"
                        )
                }
            require(lockVersion == 1) {
                "Unsupported lockVersion=$lockVersion in $fileName (only lockVersion=1 is supported)"
            }
            val manifestHash =
                (root.entries["manifestHash"] as? ConfigNode.StringNode)?.value
                    ?: error("Missing 'manifestHash' in $fileName")
            val repos =
                (root.entries["repositories"] as? ConfigNode.ArrayNode)
                    ?.elements
                    ?.mapNotNull { (it as? ConfigNode.StringNode)?.value }
                    .orEmpty()
            val rawArtifacts = root.entries["artifacts"]
            val artifactsNode =
                when (rawArtifacts) {
                    null -> null
                    is ConfigNode.ObjectNode -> rawArtifacts
                    else ->
                        throw IllegalArgumentException(
                            "Invalid 'artifacts' section in $fileName (expected object)"
                        )
                }
            val artifacts = LinkedHashMap<String, LockedArtifact>()
            if (artifactsNode != null) {
                for ((coord, artNode) in artifactsNode.entries) {
                    val obj =
                        artNode as? ConfigNode.ObjectNode
                            ?: throw IllegalArgumentException(
                                "Invalid artifact entry for '$coord' in $fileName (expected object)"
                            )
                    val meta = (obj.entries["metadata"] as? ConfigNode.StringNode)?.value ?: "pom"
                    val rawVariants = obj.entries["variants"]
                    val variantsNode =
                        when (rawVariants) {
                            null -> null
                            is ConfigNode.ObjectNode -> rawVariants
                            else ->
                                throw IllegalArgumentException(
                                    "Invalid 'variants' for '$coord' in $fileName (expected object)"
                                )
                        }
                    val variants = LinkedHashMap<String, LockedVariant>()
                    if (variantsNode != null) {
                        for ((vName, vNode) in variantsNode.entries) {
                            val vObj =
                                vNode as? ConfigNode.ObjectNode
                                    ?: throw IllegalArgumentException(
                                        "Invalid variant '$vName' for '$coord' in $fileName (expected object)"
                                    )
                            val url =
                                (vObj.entries["url"] as? ConfigNode.StringNode)?.value.orEmpty()
                            val sha256 =
                                (vObj.entries["sha256"] as? ConfigNode.StringNode)?.value.orEmpty()
                            val packaging =
                                (vObj.entries["packaging"] as? ConfigNode.StringNode)?.value
                                    ?: "jar"
                            val deps =
                                (vObj.entries["dependencies"] as? ConfigNode.ArrayNode)
                                    ?.elements
                                    ?.mapNotNull { (it as? ConfigNode.StringNode)?.value }
                                    .orEmpty()
                            variants[vName] =
                                LockedVariant(
                                    url = url,
                                    sha256 = sha256,
                                    packaging = packaging,
                                    dependencies = deps,
                                )
                        }
                    }
                    artifacts[coord] = LockedArtifact(metadata = meta, variants = variants)
                }
            }
            return CrowLock(
                lockVersion = lockVersion,
                manifestHash = manifestHash,
                repositories = repos,
                artifacts = artifacts,
            )
        }

        /** Reads [file] into a [CrowLock], or returns `null` if [file] does not exist. */
        public fun readOrNull(file: File): CrowLock? =
            if (file.isFile) parse(file.readText(), file.name) else null

        private val HEX_CHARS: CharArray = "0123456789abcdef".toCharArray()

        private fun bytesToHex(digest: ByteArray): String {
            val out = CharArray(digest.size * 2)
            for (i in digest.indices) {
                val v = digest[i].toInt() and 0xFF
                out[i * 2] = HEX_CHARS[v ushr 4]
                out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
            }
            return String(out)
        }

        /** Computes lowercase hex SHA-256 of [bytes]. */
        public fun sha256Hex(bytes: ByteArray): String =
            bytesToHex(MessageDigest.getInstance("SHA-256").digest(bytes))

        /** Computes lowercase hex SHA-256 of [file]. */
        public fun sha256Hex(file: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { inp ->
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = inp.read(buf)
                    if (n < 0) break
                    md.update(buf, 0, n)
                }
            }
            return bytesToHex(md.digest())
        }
    }
}
