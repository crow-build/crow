package crow.build.android

import crow.codegen.manifest.CrowManifest
import java.io.File

/**
 * Where a project's Kotlin sources live. `crow build`, `crow test`, and `crow lsp` all read it
 * from here, so the editor analyzes exactly the files the build compiles.
 *
 * Main sources come from `sourceRoots.main` when the manifest names any, otherwise from the first
 * of `src/main/kotlin`, `src/main`, and `src` that exists; a flat `src` skips `src/test` and
 * `src/androidTest`. The routes directory always counts as main. Test sources come from
 * `sourceRoots.test`, otherwise from `src/test/kotlin` or `src/test`.
 */
internal class SourceLayout(
    projectDir: File,
    manifest: CrowManifest,
    flavor: String? = null,
) {
    val mainRoots: List<File>
    val testRoots: List<File>

    /** Canonical paths of directories under [mainRoots] that hold other source sets. */
    val excludedDirs: Set<String>

    init {
        val activeFlavor =
            flavor?.takeIf { it.isNotBlank() }
                ?: manifest.defaultFlavor?.takeIf { it.isNotBlank() }
                ?: manifest.flavors.keys.firstOrNull()
        val excluded = HashSet<String>()
        val srcDir = File(projectDir, "src")
        val roots =
            if (manifest.sourceRoots.main.isNotEmpty()) {
                manifest.sourceRoots.main.map { resolvePath(projectDir, it) }
            } else {
                val root =
                    listOf("src/main/kotlin", "src/main", "src")
                        .map { File(projectDir, it) }
                        .firstOrNull { it.isDirectory }
                if (root == srcDir) {
                    excluded += File(srcDir, "test").canonicalPath
                    excluded += File(srcDir, "androidTest").canonicalPath
                    // In flat src/ layout, keep declared flavor folders out of base roots so only
                    // the active flavor's folder is compiled.
                    for (fname in manifest.flavors.keys) {
                        if (fname != activeFlavor) {
                            excluded += File(srcDir, fname).canonicalPath
                        }
                    }
                }
                listOfNotNull(root)
            }
        val flavorRoot =
            activeFlavor?.let { fname ->
                val flavorKt = File(projectDir, "src/$fname/kotlin")
                val flavorDir = File(projectDir, "src/$fname")
                when {
                    flavorKt.isDirectory -> flavorKt
                    flavorDir.isDirectory -> {
                        excluded += File(flavorDir, "res").canonicalPath
                        excluded += File(flavorDir, "assets").canonicalPath
                        excluded += File(flavorDir, "jniLibs").canonicalPath
                        flavorDir
                    }
                    else -> null
                }
            }
        val routesDir =
            if (manifest.routes.enabled || manifest.crow.routes) {
                routesDirCandidates(projectDir, manifest).firstOrNull { it.isDirectory }
            } else {
                null
            }
        mainRoots = (roots + listOfNotNull(flavorRoot, routesDir)).distinctBy { it.canonicalPath }
        excludedDirs = excluded
        testRoots =
            if (manifest.sourceRoots.test.isNotEmpty()) {
                manifest.sourceRoots.test.map { resolvePath(projectDir, it) }
            } else {
                listOf(File(projectDir, "src/test/kotlin"), File(projectDir, "src/test"))
                    .filter { it.isDirectory }
                    .take(1)
            }
    }

    fun mainSources(): List<File> = collectKt(mainRoots, excludedDirs)

    fun testSources(): List<File> = collectKt(testRoots, emptySet())

    private fun collectKt(roots: List<File>, excludedDirPaths: Set<String>): List<File> =
        roots
            .filter { it.isDirectory }
            .flatMap { root ->
                root
                    .walkTopDown()
                    .onEnter { dir -> dir.canonicalPath !in excludedDirPaths }
                    .filter { it.isFile && it.extension == "kt" }
                    .toList()
            }
            .distinctBy { it.canonicalPath }
            .sortedBy { it.canonicalPath }

    private fun resolvePath(base: File, raw: String): File =
        if (File(raw).isAbsolute) File(raw) else File(base, raw)
}
