package crow.build.resolve

import crow.codegen.manifest.CrowManifest
import crow.codegen.manifest.DependencySpec
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * In-process warm dependency-graph cache shared by `AndroidBuildPipeline` and `TestRunner` inside
 * `crow-daemon`.
 *
 * Avoids re-parsing `crow.lock`, re-walking the dependency graph, and re-checking unpacked AAR
 * directories on every warm `crow build` or `crow test` while `crow.jsonc`, `crow.lock`, and cached
 * artifacts on disk are unchanged. Graphs containing local `file:` artifacts are never served from
 * memory so `mavenLocal` republishes are always observed immediately.
 */
internal class ResolvedGraphCache {
    private data class CacheKey(
        val projectPath: String,
        val variantKey: String,
        val manifestHash: String,
        val extraDepsKey: String,
        val cacheDirPath: String,
        val locked: Boolean,
    )

    private data class LockFileStamp(
        val exists: Boolean,
        val length: Long,
        val lastModified: Long,
    )

    private data class Entry(
        val lockStamp: LockFileStamp,
        val graph: ResolvedGraph,
    )

    private val entries = ConcurrentHashMap<CacheKey, Entry>()

    /**
     * Returns the cached [ResolvedGraph] if [manifest], [lockFile], [extraDependencies], and all
     * resolved files on disk still match; otherwise `null`.
     */
    fun get(
        projectDir: File,
        manifest: CrowManifest,
        query: ResolutionQuery,
        extraDependencies: Map<String, DependencySpec>,
        cacheDir: File,
        lockFile: File,
        locked: Boolean,
    ): ResolvedGraph? {
        val key = buildKey(projectDir, manifest, query, extraDependencies, cacheDir, locked)
        val entry = entries[key] ?: return null
        if (entry.lockStamp != stampOf(lockFile)) {
            entries.remove(key, entry)
            return null
        }
        val graph = entry.graph
        val allPresent =
            graph.artifacts.all { art ->
                art.localFile.isFile && (art.unpackedAar?.rootDir?.isDirectory ?: true)
            } && graph.localProjects.all { it.exists() }
        if (!allPresent) {
            entries.remove(key, entry)
            return null
        }
        return graph
    }

    /**
     * Records [graph] as warm for [projectDir] and [query] unless it references local `file:` URLs.
     */
    fun put(
        projectDir: File,
        manifest: CrowManifest,
        query: ResolutionQuery,
        extraDependencies: Map<String, DependencySpec>,
        cacheDir: File,
        lockFile: File,
        locked: Boolean,
        graph: ResolvedGraph,
    ) {
        // Local `file:` artifacts (e.g. mavenLocal) can change in place without changing
        // crow.jsonc or crow.lock; always let MavenResolver re-check their bytes.
        if (graph.artifacts.any { it.url.startsWith("file:") }) return
        val key = buildKey(projectDir, manifest, query, extraDependencies, cacheDir, locked)
        entries[key] = Entry(stampOf(lockFile), graph)
    }

    /** Clears all cached graphs (used by tests). */
    fun clear() {
        entries.clear()
    }

    private fun buildKey(
        projectDir: File,
        manifest: CrowManifest,
        query: ResolutionQuery,
        extraDependencies: Map<String, DependencySpec>,
        cacheDir: File,
        locked: Boolean,
    ): CacheKey {
        val extraKey =
            extraDependencies.entries.sortedBy { it.key }.joinToString(";") { (k, v) -> "$k=$v" }
        return CacheKey(
            projectPath = projectDir.canonicalPath,
            variantKey = query.variantKey,
            manifestHash = manifest.manifestHash(),
            extraDepsKey = extraKey,
            cacheDirPath = cacheDir.canonicalPath,
            locked = locked,
        )
    }

    private fun stampOf(file: File): LockFileStamp =
        if (file.isFile) {
            LockFileStamp(exists = true, length = file.length(), lastModified = file.lastModified())
        } else {
            LockFileStamp(exists = false, length = -1L, lastModified = -1L)
        }
}
