package crow.codegen.manifest

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Paths a crow.jsonc names for code or build rules (source roots, routes, ProGuard files) must stay
 * inside the project, so a manifest can't pull code from elsewhere on disk into a build. Both build
 * paths load manifests through [ManifestLoader], so this one check covers `crow build` and Gradle.
 */
class ManifestPathConfinementTest {
    private lateinit var workspace: File
    private lateinit var project: File

    @BeforeTest
    fun setUp() {
        workspace = Files.createTempDirectory("crow-manifest-paths-").toFile().canonicalFile
        project = File(workspace, "app").apply { mkdirs() }
        File(workspace, "elsewhere").mkdirs()
    }

    @AfterTest
    fun tearDown() {
        workspace.deleteRecursively()
    }

    private fun load(body: String): LoadedManifest {
        val file = File(project, "crow.jsonc")
        file.writeText("""{ "name": "app", "package": "com.example.app", $body }""")
        return ManifestLoader.loadFile(file)
    }

    private fun assertRejected(body: String, field: String) {
        val e =
            assertFailsWith<ManifestValidationException>("$body must be rejected") { load(body) }
        val text = e.errors.joinToString("\n")
        assertTrue(
            field in text && ManifestValidator.PATH_OUTSIDE_PROJECT_MESSAGE in text,
            "expected an error naming $field; got: $text",
        )
    }

    @Test
    fun absoluteAndParentEscapesAreRejectedForEveryCodePath() {
        val abs = File(workspace, "elsewhere").absolutePath.replace("\\", "\\\\")
        for (escape in listOf(abs, "../elsewhere", "src/../../elsewhere")) {
            assertRejected(""""sourceRoots": { "main": ["$escape"] }""", "sourceRoots.main")
            assertRejected(""""sourceRoots": { "test": ["$escape"] }""", "sourceRoots.test")
            assertRejected(""""routes": { "enabled": true, "dir": "$escape" }""", "routes.dir")
            assertRejected(
                """"android": { "proguardFiles": ["$escape/rules.pro"] }""",
                "android.proguardFiles",
            )
        }
    }

    @Test
    fun aSymlinkThatLeavesTheProjectIsRejectedEvenWhenTheTargetDoesNotExistYet() {
        Files.createSymbolicLink(
            File(project, "linked").toPath(),
            File(workspace, "elsewhere").toPath(),
        )
        assertRejected(""""sourceRoots": { "main": ["linked"] }""", "sourceRoots.main")
        assertRejected(
            """"sourceRoots": { "main": ["linked/not-created-yet"] }""",
            "sourceRoots.main",
        )
    }

    @Test
    fun pathsInsideTheProjectAreAccepted() {
        val loaded =
            load(
                """"sourceRoots": { "main": ["src/main/kotlin", "./gen/../gen"] }, "routes": { "enabled": true, "dir": "src/routes" }, "android": { "proguardFiles": ["rules.pro"] }"""
            )
        assertEquals(listOf("src/main/kotlin", "./gen/../gen"), loaded.manifest.sourceRoots.main)
    }

    @Test
    fun theReleaseKeystoreMayLiveOutsideTheProject() {
        val keystore = File(workspace, "elsewhere/release.jks").absolutePath.replace("\\", "\\\\")
        val loaded =
            load(
                """"android": { "signing": { "storeFile": "$keystore", "keyAlias": "release" } }"""
            )
        assertEquals("release", loaded.manifest.android.signing?.keyAlias)
    }
}
