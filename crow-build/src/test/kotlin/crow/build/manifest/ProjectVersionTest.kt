package crow.build.manifest

import crow.codegen.manifest.ManifestFormat
import crow.codegen.manifest.ManifestLoader
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ProjectVersionTest {
    private val repo = "https://maven.crow.build"

    private val jsonc =
        """
        {
          // The app.
          "schemaVersion": 1,
          "name": "hello",
          "version": "1.0.0",
          "package": "com.example.hello",
          "crow": "0.1.0", // pinned by crow new
          "targets": ["android"],
          "android": { "applicationId": "com.example.hello", "minSdk": 26, "compileSdk": 36, "targetSdk": 36 },
          "dependencies": {
            "build.crow:crow-ui": "bom",
          },
          "testDependencies": {
            /* tests */
            "org.jetbrains.kotlin:kotlin-test-junit": "2.4.21",
            "org.jetbrains.kotlin:kotlin-test-common": { "version": "2.4.21" },
            "org.jetbrains.kotlin:kotlin-reflect": "2.4.21",
            "junit:junit": "4.13.2",
          },
        }
        """
            .trimIndent()

    private val toml =
        """
        schemaVersion = 1
        name = "hello"
        version = "1.0.0"
        package = "com.example.hello"
        crow = "0.1.0"
        targets = ["android"]

        [android]
        applicationId = "com.example.hello"
        minSdk = 26
        compileSdk = 36
        targetSdk = 36

        [dependencies]
        "build.crow:crow-ui" = "bom"

        [testDependencies]
        # tests
        "org.jetbrains.kotlin:kotlin-test-junit" = "2.4.21"
        "org.jetbrains.kotlin:kotlin-test-common" = { version = "2.4.21" }
        "org.jetbrains.kotlin:kotlin-reflect" = "2.4.21"
        """
            .trimIndent() + "\n"

    @Test
    fun jsoncMovesCrowAndKotlinTestAndKeepsEverythingElse() {
        val (text, changes) = ProjectVersion.align(jsonc, ManifestFormat.Jsonc, "0.2.0", "2.5.0")
        assertEquals(
            listOf(
                ManifestVersionChange("crow", "0.1.0", "0.2.0"),
                ManifestVersionChange("org.jetbrains.kotlin:kotlin-test-junit", "2.4.21", "2.5.0"),
                ManifestVersionChange("org.jetbrains.kotlin:kotlin-test-common", "2.4.21", "2.5.0"),
            ),
            changes,
        )
        val expected =
            jsonc
                .replace("\"crow\": \"0.1.0\"", "\"crow\": \"0.2.0\"")
                .replace("kotlin-test-junit\": \"2.4.21\"", "kotlin-test-junit\": \"2.5.0\"")
                .replace("{ \"version\": \"2.4.21\" }", "{ \"version\": \"2.5.0\" }")
        assertEquals(expected, text)
        val manifest = ManifestLoader.parseString(text, ManifestFormat.Jsonc, "crow.jsonc")
        assertEquals("0.2.0", manifest.crow.version)
    }

    @Test
    fun jsoncCrowTableAndExplicitKotlinMove() {
        val src =
            """{ "name": "a", "package": "a.b", "crow": { "version": "0.1.0", "kotlin": "2.4.21", "routes": true } }"""
        val (text, changes) = ProjectVersion.align(src, ManifestFormat.Jsonc, "0.2.0", "2.5.0")
        assertEquals(
            """{ "name": "a", "package": "a.b", "crow": { "version": "0.2.0", "kotlin": "2.5.0", "routes": true } }""",
            text,
        )
        assertEquals(listOf("crow", "kotlin"), changes.map { it.key })
    }

    @Test
    fun aPreReleaseAddsCrowsRepositoryOnce() {
        val (text, changes) =
            ProjectVersion.align(jsonc, ManifestFormat.Jsonc, "0.2.0-rc.1", "2.5.0")
        assertTrue(
            "\"crow\": \"0.2.0-rc.1\", // pinned by crow new\n  \"repositories\": [\"$repo\", \"mavenCentral\", \"google\"],\n  \"targets\"" in
                text,
            text,
        )
        assertEquals(ManifestVersionChange("repositories", "", repo), changes.last())
        val manifest = ManifestLoader.parseString(text, ManifestFormat.Jsonc, "crow.jsonc")
        assertEquals(repo, manifest.repositories.first().url)
        // Already there (an rc project moving to the next rc): only the version changes.
        val (again, againChanges) =
            ProjectVersion.align(text, ManifestFormat.Jsonc, "0.2.0-rc.2", "2.5.0")
        assertEquals(text.replace("0.2.0-rc.1", "0.2.0-rc.2"), again)
        assertEquals(listOf("crow"), againChanges.map { it.key })
    }

    @Test
    fun aPreReleaseJoinsAnExistingRepositoryList() {
        val src = """{ "name": "a", "package": "a.b", "crow": "0.1.0", "repositories": ["mavenCentral"] }"""
        val (text, _) = ProjectVersion.align(src, ManifestFormat.Jsonc, "0.2.0-rc.1", "2.5.0")
        assertEquals(
            """{ "name": "a", "package": "a.b", "crow": "0.2.0-rc.1", "repositories": ["$repo", "mavenCentral"] }""",
            text,
        )
    }

    @Test
    fun tomlMovesTheSameValues() {
        val (text, changes) = ProjectVersion.align(toml, ManifestFormat.Toml, "0.2.0-rc.1", "2.5.0")
        assertEquals(
            listOf(
                "crow",
                "org.jetbrains.kotlin:kotlin-test-junit",
                "org.jetbrains.kotlin:kotlin-test-common",
                "repositories",
            ),
            changes.map { it.key },
        )
        val expected =
            toml
                .replace("crow = \"0.1.0\"", "crow = \"0.2.0-rc.1\"\nrepositories = [\"$repo\", \"mavenCentral\", \"google\"]")
                .replace("kotlin-test-junit\" = \"2.4.21\"", "kotlin-test-junit\" = \"2.5.0\"")
                .replace("{ version = \"2.4.21\" }", "{ version = \"2.5.0\" }")
        assertEquals(expected, text)
        val manifest = ManifestLoader.parseString(text, ManifestFormat.Toml, "crow.toml")
        assertEquals("0.2.0-rc.1", manifest.crow.version)
        assertEquals(repo, manifest.repositories.first().url)
    }

    @Test
    fun statusComparesVersionsAndUpdateWritesTheFile() {
        val dir = Files.createTempDirectory("crow-version").toFile()
        try {
            val file = File(dir, "crow.jsonc").apply { writeText(jsonc) }
            val older = ProjectVersion.status(dir, toolchainVersion = "0.2.0", kotlinVersion = "2.5.0")
            assertEquals(ProjectVersion.Relation.Older, older.relation)
            assertEquals("0.1.0", older.projectVersion)
            assertEquals(3, older.changes.size)
            assertEquals(jsonc, file.readText(), "status never writes")

            val newer = ProjectVersion.status(dir, toolchainVersion = "0.1.0-rc.7", kotlinVersion = "2.5.0")
            assertEquals(ProjectVersion.Relation.Newer, newer.relation)
            assertEquals(emptyList(), newer.changes)
            val refused = ProjectVersion.update(dir, toolchainVersion = "0.1.0-rc.7", kotlinVersion = "2.5.0")
            assertEquals(newer, refused)
            assertEquals(jsonc, file.readText(), "never a downgrade")
            assertEquals(
                ProjectVersion.Relation.Same,
                ProjectVersion.status(dir, toolchainVersion = "0.1.0").relation,
            )

            val updated = ProjectVersion.update(dir, toolchainVersion = "0.2.0", kotlinVersion = "2.5.0")
            assertEquals(older.changes, updated.changes)
            assertEquals("0.2.0", ManifestLoader.load(dir).manifest.crow.version)
            assertTrue("// pinned by crow new" in file.readText())
            assertEquals(
                ProjectVersion.Relation.Same,
                ProjectVersion.status(dir, toolchainVersion = "0.2.0").relation,
            )
        } finally {
            dir.deleteRecursively()
        }
    }
}
