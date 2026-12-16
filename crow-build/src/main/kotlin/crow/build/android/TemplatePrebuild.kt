package crow.build.android

import java.io.File

/**
 * Builds a freshly scaffolded template app once, debug, with the options `crow build` uses, so the
 * first build of any new app from that template finds its per-library DEX, merged library DEX and
 * Kotlin classpath snapshots already cached: all three are keyed by jar contents, not by project.
 *
 * `crow setup --headless` runs it for each `crow new` template. Without it, the first `crow build`
 * a coding agent ran on a 1 vCPU cloud machine spent 89 s dexing a Lens app's 16 library jars
 * (`docs/benchmarks/AGENTIC-CLOUD.md`, real agent run).
 */
internal fun prebuildTemplate(
    pipeline: AndroidBuildPipeline,
    projectDir: File,
    cacheDir: File,
    locked: Boolean = false,
    androidSdkDir: File? = null,
    crowCompilerPluginJar: File? = K2BuildCompiler.findCrowCompilerPluginJar(),
): AndroidBuildResult =
    pipeline.build(
        projectDir = projectDir,
        // Debug with hot-reload shells, as `crow build` does: the extra dev-agent dependency is
        // part of the library set, so building without it would leave those jars uncached.
        options =
            AndroidBuildOptions(
                locked = locked,
                cacheDir = cacheDir,
                androidSdkDir = androidSdkDir,
                crowCompilerPluginJar = crowCompilerPluginJar,
            ),
    )
