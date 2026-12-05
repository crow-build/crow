package crow.build.android

import crow.codegen.app.CrowSourceLayout
import crow.codegen.manifest.CrowManifest
import java.io.File

/**
 * Where a project's Kotlin sources live. `crow build`, `crow test`, `crow lint`, `crow lsp`, and
 * `crow mcp` all read it from here (and `build.crow.app`'s `crowLint` uses the same
 * [CrowSourceLayout]), so every tool sees exactly the files the build compiles.
 *
 * Main sources come from `sourceRoots.main` when the manifest names any, otherwise from the first
 * of `src/main/kotlin`, `src/main`, and `src` that exists; a flat `src` skips `src/test`,
 * `src/androidTest`, and inactive flavor folders. The active flavor's root and the routes directory
 * always count as main. Test sources come from `sourceRoots.test`, otherwise from
 * `src/test/kotlin` or `src/test`.
 */
internal class SourceLayout(
    projectDir: File,
    manifest: CrowManifest,
    flavor: String? = null,
) {
    private val shared = CrowSourceLayout(projectDir, manifest, flavor)

    val mainRoots: List<File>
        get() = shared.mainRoots

    val testRoots: List<File>
        get() = shared.testRoots

    /** Canonical paths of directories under [mainRoots] that hold other source sets. */
    val excludedDirs: Set<String>
        get() = shared.excludedDirs

    fun mainSources(): List<File> = shared.mainSources()

    fun testSources(): List<File> = shared.testSources()
}
