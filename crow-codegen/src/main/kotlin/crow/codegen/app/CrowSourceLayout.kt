package crow.codegen.app

import crow.codegen.manifest.CrowManifest
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitOption
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.EnumSet

/**
 * Shared Kotlin source-root discovery for Crow apps across `crow-build` (`crow build`, `crow test`,
 * `crow lint`, `crow lsp`, `crow mcp`) and `build.crow.app` (`crowLint`).
 *
 * Main sources come from `sourceRoots.main` when declared, otherwise the first existing directory
 * among `src/main/kotlin`, `src/main`, and `src` (excluding `src/test`, `src/androidTest`, and
 * inactive declared flavor directories in flat `src/`). The active flavor's source root
 * (`src/<flavor>/kotlin` or `src/<flavor>`) and the file-routes directory (when routes are enabled)
 * are always included.
 */
public class CrowSourceLayout(
    projectDir: File,
    manifest: CrowManifest,
    flavor: String? = null,
) {
    private val projectRootPath: Path = projectDir.canonicalFile.toPath()

    /** Effective active flavor name, or `null` when the manifest declares no flavors. */
    public val activeFlavor: String?

    /** Main source root directories (including active flavor and routes when present). */
    public val mainRoots: List<File>

    /** Test source root directories. */
    public val testRoots: List<File>

    /** Canonical paths of directories under [mainRoots] that belong to other source sets. */
    public val excludedDirs: Set<String>

    init {
        val resolvedFlavor =
            flavor?.takeIf { it.isNotBlank() }
                ?: manifest.defaultFlavor?.takeIf { it.isNotBlank() }
                ?: manifest.flavors.keys.firstOrNull()
        activeFlavor = resolvedFlavor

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
                    for (fname in manifest.flavors.keys) {
                        if (fname != resolvedFlavor) {
                            excluded += File(srcDir, fname).canonicalPath
                        }
                    }
                }
                listOfNotNull(root)
            }
        val flavorRoot =
            resolvedFlavor?.let { fname ->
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

    /** Collects all `.kt` files under [mainRoots] without following symlinks outside the project. */
    public fun mainSources(): List<File> =
        collectKotlinFiles(projectRootPath, mainRoots, excludedDirs)

    /** Collects all `.kt` files under [testRoots] without following symlinks outside the project. */
    public fun testSources(): List<File> =
        collectKotlinFiles(projectRootPath, testRoots, emptySet())

    public companion object {
        /**
         * Candidate directories for file-based routes, most specific first: `routes.dir` when set,
         * else `src/main/kotlin/<package>/routes`, `src/main/routes`, `src/routes`.
         */
        public fun routesDirCandidates(projectDir: File, manifest: CrowManifest?): List<File> {
            manifest?.routes?.dir?.let { raw ->
                return listOf(resolvePath(projectDir, raw))
            }
            val pkgPath = manifest?.packageName?.replace('.', '/')
            return listOfNotNull(
                pkgPath?.let { File(projectDir, "src/main/kotlin/$it/routes") },
                File(projectDir, "src/main/routes"),
                File(projectDir, "src/routes"),
            )
        }

        /**
         * Walks [roots] without following symlinks and collects `.kt` files confined to
         * [projectRootPath], skipping directories whose canonical path is in [excludedDirPaths].
         */
        public fun collectKotlinFiles(
            projectRootPath: Path,
            roots: List<File>,
            excludedDirPaths: Set<String> = emptySet(),
        ): List<File> {
            val found = LinkedHashMap<Path, File>()
            for (root in roots) {
                if (!root.isDirectory) continue
                val rootPath = root.toPath()
                if (Files.isSymbolicLink(rootPath)) continue
                val canonicalRoot =
                    try {
                        rootPath.toRealPath()
                    } catch (_: IOException) {
                        continue
                    }
                if (!canonicalRoot.startsWith(projectRootPath)) continue

                Files.walkFileTree(
                    canonicalRoot,
                    EnumSet.noneOf(FileVisitOption::class.java),
                    Int.MAX_VALUE,
                    object : SimpleFileVisitor<Path>() {
                        override fun preVisitDirectory(
                            dir: Path,
                            attrs: BasicFileAttributes,
                        ): FileVisitResult {
                            if (attrs.isSymbolicLink || Files.isSymbolicLink(dir)) {
                                return FileVisitResult.SKIP_SUBTREE
                            }
                            if (!dir.startsWith(projectRootPath)) {
                                return FileVisitResult.SKIP_SUBTREE
                            }
                            if (dir.toFile().canonicalPath in excludedDirPaths) {
                                return FileVisitResult.SKIP_SUBTREE
                            }
                            return FileVisitResult.CONTINUE
                        }

                        override fun visitFile(
                            file: Path,
                            attrs: BasicFileAttributes,
                        ): FileVisitResult {
                            if (attrs.isSymbolicLink || Files.isSymbolicLink(file)) {
                                return FileVisitResult.CONTINUE
                            }
                            if (!attrs.isRegularFile || !file.startsWith(projectRootPath)) {
                                return FileVisitResult.CONTINUE
                            }
                            val asFile = file.toFile()
                            if (asFile.extension == "kt") {
                                found.putIfAbsent(file.normalize(), asFile)
                            }
                            return FileVisitResult.CONTINUE
                        }

                        override fun visitFileFailed(
                            file: Path,
                            exc: IOException,
                        ): FileVisitResult = FileVisitResult.CONTINUE
                    },
                )
            }
            return found.values.sortedBy { it.canonicalPath }
        }

        private fun resolvePath(base: File, raw: String): File =
            if (File(raw).isAbsolute) File(raw) else File(base, raw)
    }
}
