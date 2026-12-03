package crow.build.daemon

import crow.build.resolve.CrowLock
import crow.codegen.manifest.ConfigNode
import crow.codegen.manifest.CrowManifest
import crow.codegen.manifest.toCanonicalJson
import java.security.MessageDigest

/**
 * Runtime-only fingerprinting and change summarization for `crow dev` auto-restart
 * (`DX-TESTING-0.1.1.md §3.2 & §3.4`).
 *
 * Excludes non-dev-APK manifest fields (`$schema`, `testDependencies`, `sourceRoots.test`,
 * `android.proguardFiles`, `android.signing`) and `crow.lock`'s `"android-test"` variant so
 * comments, test-only edits, or running `crow test` in another terminal never disturb a live `crow
 * dev` session.
 */
internal object DevConfigFingerprint {
    private val EXPANDED_SECTIONS = setOf("android", "routes", "symbols", "sourceRoots")

    fun devApkCanonicalNode(manifest: CrowManifest): ConfigNode.ObjectNode {
        val raw = manifest.toCanonicalConfigNode().entries
        val out = LinkedHashMap<String, ConfigNode>(raw.size)
        for ((key, value) in raw) {
            when (key) {
                "\$schema",
                "testDependencies" -> continue
                "android" -> {
                    val obj = value as ConfigNode.ObjectNode
                    val filtered = LinkedHashMap<String, ConfigNode>(obj.entries.size)
                    for ((k, v) in obj.entries) {
                        if (k == "proguardFiles" || k == "signing") continue
                        filtered[k] = v
                    }
                    out[key] = ConfigNode.ObjectNode(filtered)
                }
                "sourceRoots" -> {
                    val obj = value as ConfigNode.ObjectNode
                    val filtered = LinkedHashMap<String, ConfigNode>(1)
                    obj.entries["main"]?.let { filtered["main"] = it }
                    out[key] = ConfigNode.ObjectNode(filtered)
                }
                else -> out[key] = value
            }
        }
        return ConfigNode.ObjectNode(out)
    }

    fun devApkFingerprint(manifest: CrowManifest): String =
        sha256(devApkCanonicalNode(manifest).toCanonicalJson())

    /**
     * Fingerprint of runtime-relevant `crow.lock` state (excluding `"android-test"` variants and
     * `manifestHash`, which changes when `testDependencies` changes).
     */
    fun runtimeLockFingerprint(lock: CrowLock?): String {
        if (lock == null) return ""
        val artifactsObj = LinkedHashMap<String, ConfigNode>()
        for (coord in lock.artifacts.keys.sorted()) {
            val art = lock.artifacts.getValue(coord)
            val runtimeVariants = art.variants.filterKeys { it != "android-test" }
            if (runtimeVariants.isEmpty()) continue
            val variantsObj = LinkedHashMap<String, ConfigNode>(runtimeVariants.size)
            for (vKey in runtimeVariants.keys.sorted()) {
                val v = runtimeVariants.getValue(vKey)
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
        val node =
            ConfigNode.ObjectNode(
                linkedMapOf(
                    "artifacts" to ConfigNode.ObjectNode(artifactsObj),
                    "lockVersion" to ConfigNode.IntNode(lock.lockVersion.toLong()),
                    "repositories" to
                        ConfigNode.ArrayNode(lock.repositories.map(ConfigNode::StringNode)),
                )
            )
        return sha256(node.toCanonicalJson())
    }

    /**
     * Produces a concise reason string naming up to 2 changed runtime keys (plus `"…"` when more
     * changed), e.g. `"dependencies, symbols.keep"` or `"crow.lock"`.
     */
    fun summarizeChanges(
        previous: CrowManifest?,
        current: CrowManifest,
        lockChanged: Boolean,
    ): String {
        val reasons = ArrayList<String>()
        if (previous != null) {
            val oldNode = devApkCanonicalNode(previous).entries
            val newNode = devApkCanonicalNode(current).entries
            val keys = (oldNode.keys + newNode.keys).sorted()
            for (key in keys) {
                val oldVal = oldNode[key]
                val newVal = newNode[key]
                if (oldVal == newVal) continue
                if (
                    key in EXPANDED_SECTIONS &&
                        oldVal is ConfigNode.ObjectNode &&
                        newVal is ConfigNode.ObjectNode
                ) {
                    val subKeys = (oldVal.entries.keys + newVal.entries.keys).sorted()
                    for (sub in subKeys) {
                        if (oldVal.entries[sub] != newVal.entries[sub]) {
                            reasons += "$key.$sub"
                        }
                    }
                } else {
                    reasons += key
                }
            }
        }
        if (reasons.isEmpty() && lockChanged) {
            reasons += CrowLock.FILENAME
        }
        if (reasons.isEmpty()) return "configuration"
        return if (reasons.size <= 2) {
            reasons.joinToString(", ")
        } else {
            "${reasons[0]}, ${reasons[1]}, …"
        }
    }

    private fun sha256(canonical: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(canonical.encodeToByteArray())
        return "sha256:" + digest.joinToString("") { b -> "%02x".format(b.toInt() and 0xFF) }
    }
}
