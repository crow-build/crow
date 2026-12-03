package crow.build.daemon

import crow.codegen.manifest.ManifestLoader
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

/** Which directories `crow dev` watches for Kotlin edits. */
class DevSourceRootsTest {
    @Test
    fun routesDirectoryOutsideTheMainRootsIsWatchedToo() {
        val project = Files.createTempDirectory("crow-dev-roots-").toFile()
        try {
            val main = File(project, "src/main/kotlin").apply { mkdirs() }
            val routes = File(project, "src/routes").apply { mkdirs() }
            File(project, "crow.jsonc")
                .writeText(
                    """
                    {
                      "schemaVersion": 1,
                      "name": "dev-app",
                      "version": "1.0.0",
                      "package": "com.example.dev",
                      "crow": "0.1.0",
                      "android": { "applicationId": "com.example.dev", "minSdk": 26, "compileSdk": 36, "targetSdk": 36 },
                      "dependencies": { "build.crow:crow-ui": "bom" },
                      "routes": { "enabled": true, "dir": "src/routes" },
                      "sourceRoots": { "main": ["src/main/kotlin"] }
                    }
                    """
                        .trimIndent()
                )
            val manifest = ManifestLoader.load(project).manifest
            CrowDaemonServer(CrowDaemonConfig(crowHome = File(project, "home"), forceTcp = true))
                .use { server ->
                    assertEquals(
                        listOf(main.canonicalFile, routes.canonicalFile),
                        server.discoverAndroidDevSourceRoots(project, manifest).map {
                            it.canonicalFile
                        },
                    )
                }
        } finally {
            project.deleteRecursively()
        }
    }
}
