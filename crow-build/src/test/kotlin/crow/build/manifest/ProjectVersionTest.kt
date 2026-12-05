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
    fun defaultRepositoriesAutomaticallyIncludeCrowMavenOnUpgrade() {
        val (text, changes) =
            ProjectVersion.align(jsonc, ManifestFormat.Jsonc, "0.2.0-rc.1", "2.5.0")
        assertEquals(
            listOf(
                "crow",
                "org.jetbrains.kotlin:kotlin-test-junit",
                "org.jetbrains.kotlin:kotlin-test-common",
            ),
            changes.map { it.key },
        )
        val manifest = ManifestLoader.parseString(text, ManifestFormat.Jsonc, "crow.jsonc")
        assertEquals(repo, manifest.repositories.first().url)
        val (again, againChanges) =
            ProjectVersion.align(text, ManifestFormat.Jsonc, "0.2.0-rc.2", "2.5.0")
        assertEquals(text.replace("0.2.0-rc.1", "0.2.0-rc.2"), again)
        assertEquals(listOf("crow"), againChanges.map { it.key })
    }

    @Test
    fun explicitRepositoryListGetsCrowMavenPrependedOnUpgrade() {
        val src = """{ "name": "a", "package": "a.b", "crow": "0.1.0", "repositories": ["mavenCentral"] }"""
        val (text, changes) = ProjectVersion.align(src, ManifestFormat.Jsonc, "0.2.0", "2.5.0")
        assertEquals(
            """{ "name": "a", "package": "a.b", "crow": "0.2.0", "repositories": ["$repo", "mavenCentral"] }""",
            text,
        )
        assertEquals(listOf("crow", "repositories"), changes.map { it.key })
    }

    @Test
    fun tomlMovesTheSameValues() {
        val (text, changes) = ProjectVersion.align(toml, ManifestFormat.Toml, "0.2.0-rc.1", "2.5.0")
        assertEquals(
            listOf(
                "crow",
                "org.jetbrains.kotlin:kotlin-test-junit",
                "org.jetbrains.kotlin:kotlin-test-common",
            ),
            changes.map { it.key },
        )
        val expected =
            toml
                .replace("crow = \"0.1.0\"", "crow = \"0.2.0-rc.1\"")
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

    @Test
    fun settingsTightenBareCrowMavenAndLeaveTheUsersOwnFormAlone() {
        val entry = crow.build.templates.ProjectScaffolder.CROW_MAVEN_GRADLE_ENTRY
        // An earlier crow new wrote unfiltered entries: both get the build.crow content filter.
        val bare =
            """
            pluginManagement {
                repositories {
                    maven("https://maven.crow.build")
                    gradlePluginPortal()
                }
            }
            dependencyResolutionManagement {
                repositories {
                  maven( "https://maven.crow.build/" )
                    mavenCentral()
                }
            }
            """
                .trimIndent()
        val (tightened, changes) = ProjectVersion.alignGradleSettings(bare, "0.2.0")
        assertEquals(2, Regex(Regex.escape(entry)).findAll(tightened).count(), tightened)
        assertTrue("    maven(\"https://maven.crow.build\") {" in tightened, tightened)
        assertTrue("  maven(\"https://maven.crow.build\") {" in tightened, "indent kept:\n$tightened")
        assertEquals(
            listOf(ManifestVersionChange("settings.gradle.kts (maven.crow.build)", "all groups", "build.crow groups only")),
            changes,
        )
        // Idempotent.
        assertEquals(tightened to emptyList(), ProjectVersion.alignGradleSettings(tightened, "0.2.1"))

        // The user's own filter (or any other form) is theirs: no edit, no duplicate.
        val custom =
            """
            dependencyResolutionManagement {
                repositories {
                    maven("https://maven.crow.build") { content { includeGroup("build.crow") } }
                    mavenCentral()
                }
            }
            """
                .trimIndent()
        assertEquals(custom to emptyList(), ProjectVersion.alignGradleSettings(custom, "0.2.0"))
    }

    @Test
    fun updateAlignsBuildGradlePluginVersionAndAddsRcRepoToSettingsGradle() {
        val dir = Files.createTempDirectory("crow-version-gradle").toFile()
        try {
            File(dir, "crow.jsonc").writeText(jsonc)
            val buildGradle =
                File(dir, "build.gradle.kts").apply {
                    writeText(
                        """
                        plugins {
                            // id("build.crow.app") version "0.0.1"
                            id("com.android.application") version "9.5.3"
                            id("build.crow.app") version "0.1.0"
                        }
                        """
                            .trimIndent() + "\n"
                    )
                }
            val settingsGradle =
                File(dir, "settings.gradle.kts").apply {
                    writeText(
                        """
                        pluginManagement {
                            repositories {
                                google()
                                mavenCentral()
                                gradlePluginPortal()
                            }
                        }

                        dependencyResolutionManagement {
                            repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
                            repositories {
                                google()
                                mavenCentral()
                            }
                        }

                        rootProject.name = "hello"
                        """
                            .trimIndent() + "\n"
                    )
                }

            // 1. Upgrading to a stable release updates crow.jsonc, build.gradle.kts, and adds maven.crow.build to settings.gradle.kts.
            val rcStatus = ProjectVersion.status(dir, toolchainVersion = "0.2.0", kotlinVersion = "2.5.0")
            assertEquals(ProjectVersion.Relation.Older, rcStatus.relation)
            assertTrue(
                rcStatus.changes.any { it.key == "build.gradle.kts (build.crow.app)" && it.from == "0.1.0" && it.to == "0.2.0" },
                rcStatus.changes.toString(),
            )
            assertTrue(
                rcStatus.changes.any { it.key == "settings.gradle.kts (repositories)" && it.to == repo },
                rcStatus.changes.toString(),
            )

            val updated = ProjectVersion.update(dir, toolchainVersion = "0.2.0", kotlinVersion = "2.5.0")
            assertEquals(rcStatus.changes, updated.changes)

            val buildAfterRc = buildGradle.readText()
            assertTrue("""// id("build.crow.app") version "0.0.1"""" in buildAfterRc, "Comment must stay intact:\n$buildAfterRc")
            assertTrue("""id("com.android.application") version "9.5.3"""" in buildAfterRc, buildAfterRc)
            assertTrue("""id("build.crow.app") version "0.2.0"""" in buildAfterRc, buildAfterRc)

            val settingsAfterRc = settingsGradle.readText()
            assertEquals(
                2,
                Regex(Regex.escape(crow.build.templates.ProjectScaffolder.CROW_MAVEN_GRADLE_ENTRY)).findAll(settingsAfterRc).count(),
                settingsAfterRc,
            )

            // 2. Upgrading further bumps build.gradle.kts without duplicating maven.crow.build in settings.gradle.kts.
            val rc2 = ProjectVersion.update(dir, toolchainVersion = "0.2.1", kotlinVersion = "2.5.0")
            assertTrue(
                rc2.changes.none { it.key == "settings.gradle.kts (repositories)" },
                "Must not duplicate maven.crow.build:\n${rc2.changes}",
            )
            assertTrue("""id("build.crow.app") version "0.2.1"""" in buildGradle.readText())
            assertEquals(
                2,
                Regex(Regex.escape(crow.build.templates.ProjectScaffolder.CROW_MAVEN_GRADLE_ENTRY)).findAll(settingsGradle.readText()).count(),
            )

            // 3. Never downgrades build.gradle.kts when toolchain is older.
            val downgrade = ProjectVersion.update(dir, toolchainVersion = "0.1.1", kotlinVersion = "2.5.0")
            assertEquals(ProjectVersion.Relation.Newer, downgrade.relation)
            assertTrue("""id("build.crow.app") version "0.2.1"""" in buildGradle.readText())
        } finally {
            dir.deleteRecursively()
        }
    }
}
