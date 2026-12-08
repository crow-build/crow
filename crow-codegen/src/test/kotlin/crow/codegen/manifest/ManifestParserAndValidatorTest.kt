package crow.codegen.manifest

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class ManifestParserAndValidatorTest {
    @Test
    fun overflowingNumbersAndRunawayNestingAreParseErrorsNotInfinityOrAStackOverflow() {
        // The LSP and MCP servers parse every message with JsoncParser and write nodes back out:
        // Infinity isn't JSON, and a few KB of `[[[` used to overflow the stack.
        val overflow = assertFailsWith<ManifestParseException> {
            JsoncParser.parse("""{"id": 1e400}""", "rpc")
        }
        assertTrue("1e400" in overflow.message.orEmpty(), overflow.message)
        val deep = assertFailsWith<ManifestParseException> {
            JsoncParser.parse("[".repeat(5000) + "]".repeat(5000), "rpc")
        }
        assertTrue("Nesting deeper than" in deep.message.orEmpty(), deep.message)
        // 256 levels still parse.
        JsoncParser.parse("[".repeat(256) + "]".repeat(256), "rpc")
    }

    @Test
    fun jsoncAndTomlParseToIdenticalManifestAndHash() {
        val jsonc =
            """
            {
              // Schema pointer should be excluded from manifestHash
              "${'$'}schema": "https://crow.build/schemas/crow.v1.schema.json",
              "schemaVersion": 1,
              "name": "coffee-journal",
              "version": "1.2.0",
              "package": "com.example.coffeejournal",
              /* Multi-line block comment */
              "crow": "0.1.0",
              "kotlin": "2.5.0",
              "targets": ["android",],
              "android": {
                "applicationId": "com.example.coffeejournal",
                "minSdk": 26,
                "compileSdk": 36,
                "targetSdk": 36,
                "versionCode": 4,
                "permissions": ["android.permission.INTERNET",],
                "media": {
                  "backgroundAudio": true,
                  "pictureInPicture": false,
                },
              },
              "routes": {
                "enabled": true,
              },
              "dependencies": {
                "crow-ui": "bom",
                "build.crow:crow-lens": "bom",
                "org.jetbrains.kotlinx:kotlinx-coroutines-core": {
                  "version": "1.11.0",
                  "excludes": ["org.jetbrains:annotations"],
                },
                "shared-lib": { "path": "../shared" },
              },
            }
            """
                .trimIndent()

        val toml =
            """
            # Equivalent TOML manifest
            schemaVersion = 1
            name = "coffee-journal"
            version = "1.2.0"
            package = "com.example.coffeejournal"
            crow = "0.1.0"
            kotlin = "2.5.0"
            targets = [
              "android",
            ]

            [android]
            applicationId = "com.example.coffeejournal"
            minSdk = 26
            compileSdk = 36
            targetSdk = 36
            versionCode = 4
            permissions = ["android.permission.INTERNET"]

            [android.media]
            backgroundAudio = true
            pictureInPicture = false

            [routes]
            enabled = true

            [dependencies]
            "crow-ui" = "bom"
            "build.crow:crow-lens" = "bom"
            "org.jetbrains.kotlinx:kotlinx-coroutines-core" = { version = "1.11.0", excludes = ["org.jetbrains:annotations"] }
            "shared-lib" = { path = "../shared" }
            """
                .trimIndent()

        val fromJsonc = ManifestLoader.parseString(jsonc, ManifestFormat.Jsonc)
        val fromToml = ManifestLoader.parseString(toml, ManifestFormat.Toml)

        assertEquals("https://crow.build/schemas/crow.v1.schema.json", fromJsonc.schemaRef)
        assertEquals(null, fromToml.schemaRef)
        assertEquals(fromJsonc.copy(schemaRef = null), fromToml)
        assertEquals(fromJsonc.manifestHash(), fromToml.manifestHash())
        assertEquals(DependencySpec.Bom(), fromJsonc.dependencies["build.crow:crow-ui"])
        assertEquals(DependencySpec.LocalPath("../shared"), fromJsonc.dependencies["shared-lib"])
        assertEquals(
            DependencySpec.Version("1.11.0", listOf("org.jetbrains:annotations")),
            fromJsonc.dependencies["org.jetbrains.kotlinx:kotlinx-coroutines-core"],
        )
    }

    @Test
    fun compileSdkAcceptsIntAndMinorStringAndOmitsZeroMinorFromCanonicalHash() {
        val mInt =
            ManifestLoader.parseString(
                """{"name": "demo", "package": "com.example.demo", "android": {"compileSdk": 37}}""",
                ManifestFormat.Jsonc,
            )
        val mZero =
            ManifestLoader.parseString(
                """{"name": "demo", "package": "com.example.demo", "android": {"compileSdk": "37.0"}}""",
                ManifestFormat.Jsonc,
            )
        val mMinor =
            ManifestLoader.parseString(
                """{"name": "demo", "package": "com.example.demo", "android": {"compileSdk": "37.2"}}""",
                ManifestFormat.Jsonc,
            )

        assertEquals(37, mInt.android.compileSdk)
        assertEquals(0, mInt.android.compileSdkMinor)
        assertEquals(mInt, mZero)
        assertEquals(mInt.manifestHash(), mZero.manifestHash())
        val canonicalZero =
            (mInt.toCanonicalConfigNode().entries["android"] as ConfigNode.ObjectNode).entries
        assertTrue(
            "compileSdkMinor" !in canonicalZero,
            "Canonical form must omit compileSdkMinor when 0",
        )

        assertEquals(37, mMinor.android.compileSdk)
        assertEquals(2, mMinor.android.compileSdkMinor)
        val canonicalMinor =
            (mMinor.toCanonicalConfigNode().entries["android"] as ConfigNode.ObjectNode).entries
        assertEquals(ConfigNode.IntNode(2L), canonicalMinor["compileSdkMinor"])
        assertNotEquals(mInt.manifestHash(), mMinor.manifestHash())

        val bad =
            assertFailsWith<ManifestValidationException> {
                ManifestLoader.parseString(
                    """{"name": "demo", "package": "com.example.demo", "android": {"compileSdk": "37.2.1"}}""",
                    ManifestFormat.Jsonc,
                )
            }
        assertTrue("compileSdk" in bad.message.orEmpty(), bad.message)
    }

    @Test
    fun changingSchemaUrlDoesNotChangeManifestHash() {
        val a =
            ManifestLoader.parseString(
                """{"${'$'}schema": "https://crow.build/schemas/crow.v1.schema.json", "name": "demo", "package": "com.example.demo"}""",
                ManifestFormat.Jsonc,
            )
        val b =
            ManifestLoader.parseString(
                """{"${'$'}schema": "./local.schema.json", "name": "demo", "package": "com.example.demo"}""",
                ManifestFormat.Jsonc,
            )
        val c =
            ManifestLoader.parseString(
                """{"name": "demo", "package": "com.example.demo", "version": "2.0.0"}""",
                ManifestFormat.Jsonc,
            )
        assertEquals(a.manifestHash(), b.manifestHash())
        assertNotEquals(a.manifestHash(), c.manifestHash())
    }

    @Test
    fun rejectsUnknownKeysAtEveryLevelWithFilePosition() {
        val cases =
            listOf(
                "crowVersion" to
                    """
                    {
                      "name": "demo",
                      "package": "com.example.demo",
                      "crowVersion": "0.1.0"
                    }
                    """
                        .trimIndent(),
                "crow.inject" to
                    """
                    {
                      "name": "demo",
                      "package": "com.example.demo",
                      "crow": { "version": "0.1.0", "inject": true }
                    }
                    """
                        .trimIndent(),
                "android.unknownOpt" to
                    """
                    {
                      "name": "demo",
                      "package": "com.example.demo",
                      "android": { "unknownOpt": 1 }
                    }
                    """
                        .trimIndent(),
                "android.media.extra" to
                    """
                    {
                      "name": "demo",
                      "package": "com.example.demo",
                      "android": { "media": { "extra": true } }
                    }
                    """
                        .trimIndent(),
                "android.signing.extra" to
                    """
                    {
                      "name": "demo",
                      "package": "com.example.demo",
                      "android": { "signing": { "storeFile": "a.jks", "keyAlias": "k", "extra": "x" } }
                    }
                    """
                        .trimIndent(),
                "routes.bogus" to
                    """
                    {
                      "name": "demo",
                      "package": "com.example.demo",
                      "routes": { "enabled": true, "bogus": 1 }
                    }
                    """
                        .trimIndent(),
                "symbols.bogus" to
                    """
                    {
                      "name": "demo",
                      "package": "com.example.demo",
                      "symbols": { "bogus": true }
                    }
                    """
                        .trimIndent(),
                "sourceRoots.bogus" to
                    """
                    {
                      "name": "demo",
                      "package": "com.example.demo",
                      "sourceRoots": { "bogus": ["src"] }
                    }
                    """
                        .trimIndent(),
                "dependencies.crow-ui.bogus" to
                    """
                    {
                      "name": "demo",
                      "package": "com.example.demo",
                      "dependencies": { "crow-ui": { "bom": true, "bogus": 1 } }
                    }
                    """
                        .trimIndent(),
                "repositories[0].bogus" to
                    """
                    {
                      "name": "demo",
                      "package": "com.example.demo",
                      "repositories": [{ "url": "https://example.com", "bogus": 1 }]
                    }
                    """
                        .trimIndent(),
                "app.bogus" to
                    """
                    {
                      "app": { "name": "demo", "package": "com.example.demo", "bogus": true }
                    }
                    """
                        .trimIndent(),
            )

        for ((expectedKey, jsonc) in cases) {
            val ex =
                assertFailsWith<ManifestValidationException>(
                    "Expected failure for unknown key '$expectedKey'"
                ) {
                    ManifestLoader.parseString(jsonc, ManifestFormat.Jsonc, "crow.jsonc")
                }
            val msg = ex.message.orEmpty()
            assertTrue(expectedKey in msg, "Expected key '$expectedKey' in error: $msg")
            assertTrue(
                Regex("""crow\.jsonc:\d+:\d+""").containsMatchIn(msg),
                "Expected file:line:col span in error: $msg",
            )
        }
    }

    @Test
    fun semanticValidationReportsFilePositionAndKeyPath() {
        val bad =
            """
            {
              "name": "demo",
              "package": "InvalidPkg",
              "android": {
                "minSdk": 34,
                "targetSdk": 28
              }
            }
            """
                .trimIndent()

        val ex =
            assertFailsWith<ManifestValidationException> {
                ManifestLoader.parseString(bad, ManifestFormat.Jsonc, "crow.jsonc")
            }
        val msg = ex.message.orEmpty()
        assertTrue("crow.jsonc:3:" in msg && "package:" in msg, msg)
        assertTrue("crow.jsonc:6:" in msg && "android.targetSdk:" in msg, msg)
        assertTrue(ex.issues.any { it.pathString == "package" && it.code == "invalid_regex" })
        assertTrue(ex.issues.any { it.pathString == "android.targetSdk" && it.code == "sdk_order" })
    }

    @Test
    fun deepLinksParseAndAMalformedOneIsReportedAtItsIndex() {
        fun manifest(links: String) =
            """
            {
              "name": "demo",
              "package": "com.example.demo",
              "android": { "deepLinks": [$links] }
            }
            """
                .trimIndent()

        val ok =
            ManifestLoader.parseString(
                manifest(""""raven://agent", "https://example.com/app""""),
                ManifestFormat.Jsonc,
                "crow.jsonc",
            )
        assertEquals(listOf("raven://agent", "https://example.com/app"), ok.android.deepLinks)

        val ex =
            assertFailsWith<ManifestValidationException> {
                ManifestLoader.parseString(
                    manifest(""""raven://agent", "Raven://agent""""),
                    ManifestFormat.Jsonc,
                    "crow.jsonc",
                )
            }
        assertTrue(
            ex.issues.any { it.pathString == "android.deepLinks[1]" && it.code == "invalid_regex" },
            ex.message,
        )
        assertTrue(ex.issues.none { it.pathString == "android.deepLinks[0]" }, ex.message)
    }

    @Test
    fun queryLauncherAppsParsesAndDefaultsOff() {
        fun parse(android: String) =
            ManifestLoader.parseString(
                """{ "name": "demo", "package": "com.example.demo", "android": { $android } }""",
                ManifestFormat.Jsonc,
                "crow.jsonc",
            )
        assertTrue(parse(""""queryLauncherApps": true""").android.queryLauncherApps)
        assertFalse(parse(""""label": "Demo"""").android.queryLauncherApps)
    }

    @Test
    fun rejectsSimultaneousJsoncAndTomlInSameDirectory() {
        val dir = Files.createTempDirectory("crow-dual-manifest-").toFile()
        try {
            File(dir, "crow.jsonc").writeText("""{"name": "demo", "package": "com.example.demo"}""")
            File(dir, "crow.toml").writeText("name = \"demo\"\npackage = \"com.example.demo\"\n")
            val ex =
                assertFailsWith<ManifestValidationException> {
                    ManifestLoader.load(dir)
                }
            assertTrue(
                "crow.jsonc" in ex.message.orEmpty() && "crow.toml" in ex.message.orEmpty(),
                ex.message,
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun jsoncReportsLineAndColumnOnSyntaxError() {
        val bad = "{\n  \"name\": \"demo\",\n  \"version\": @bad\n}"
        val ex =
            assertFailsWith<ManifestParseException> {
                JsoncParser.parse(bad, "crow.jsonc")
            }
        assertEquals(3, ex.span?.line)
        assertEquals(14, ex.span?.column)
        assertTrue("crow.jsonc:3:14" in ex.message.orEmpty(), ex.message)
    }

    @Test
    fun tomlSupportsAppAndCrowTablesAndDottedKeys() {
        val toml =
            """
            [app]
            name = "my-app"
            version = "0.2.0"
            package = "dev.crow.myapp"

            [crow]
            version = "0.1.0"
            kotlin = "2.5.0"
            routes = true

            [repositories]
            mavenCentral = true
            localRepo = "/tmp/local-m2"

            [android]
            minSdk = 28
            compileSdk = "37.2"
            media.backgroundAudio = true
            """
                .trimIndent()
        val m = ManifestLoader.parseString(toml, ManifestFormat.Toml)
        assertEquals("my-app", m.name)
        assertEquals("dev.crow.myapp", m.packageName)
        assertTrue(m.routes.enabled)
        assertEquals(28, m.android.minSdk)
        assertEquals(37, m.android.compileSdk)
        assertEquals(2, m.android.compileSdkMinor)
        assertTrue(m.android.media.backgroundAudio)
        assertEquals(2, m.repositories.size)
    }

    @Test
    fun canonicalConfigNodeRoundTripsThroughDecodeWithoutUnknownKeys() {
        val full =
            CrowManifest(
                schemaVersion = 1,
                schemaRef = "https://crow.build/schemas/crow.v1.schema.json",
                app =
                    AppMetadata(
                        name = "roundtrip",
                        version = "1.2.3",
                        packageName = "com.example.roundtrip",
                    ),
                crow =
                    CrowToolchainConfig(
                        version = "0.1.0",
                        kotlinVersion = "2.5.0",
                        jvmTarget = 17,
                        routes = true,
                    ),
                targets = listOf(BuildTarget.Android),
                android =
                    AndroidConfig(
                        applicationId = "com.example.roundtrip",
                        minSdk = 26,
                        compileSdk = 37,
                        compileSdkMinor = 2,
                        targetSdk = 36,
                        versionCode = 3,
                        versionName = "1.2.3",
                        label = "RoundTrip",
                        icon = "@mipmap/ic_launcher",
                        roundIcon = "@mipmap/ic_launcher_round",
                        permissions = listOf("android.permission.INTERNET"),
                        media = AndroidMediaConfig(backgroundAudio = true, pictureInPicture = true),
                        proguardFiles = listOf("proguard-rules.pro"),
                        hotReload = false,
                    ),
                routes =
                    RoutesConfig(
                        enabled = true,
                        dir = "src/main/routes",
                        packageName = "com.example.roundtrip.routes",
                    ),
                symbols = SymbolsConfig(subsetFonts = true, keep = listOf("rounded:home")),
                repositories = listOf(RepositorySpec.MAVEN_CENTRAL, RepositorySpec.GOOGLE),
                dependencies =
                    mapOf(
                        "build.crow:crow-ui" to
                            DependencySpec.Bom(listOf("org.jetbrains:annotations")),
                        "org.example:lib" to
                            DependencySpec.Version("2.0.0", listOf("org.example:unused")),
                        "shared" to DependencySpec.LocalPath("../shared"),
                    ),
                testDependencies = mapOf("build.crow:crow-ui-test" to DependencySpec.Bom()),
                overrides = mapOf("org.example:lib" to "2.0.1"),
                sourceRoots =
                    SourceRootsConfig(
                        main = listOf("src/main/kotlin"),
                        test = listOf("src/test/kotlin"),
                    ),
            )

        val canonical = full.toCanonicalConfigNode()
        // Strip android.compileSdkMinor (an internal canonical-hash field, not a wire key).
        val androidObj = canonical.entries["android"] as ConfigNode.ObjectNode
        val wireAndroid =
            ConfigNode.ObjectNode(androidObj.entries.filterKeys { it != "compileSdkMinor" })
        val wireRoot = ConfigNode.ObjectNode(canonical.entries + ("android" to wireAndroid))

        val decoded = ManifestLoader.decode(wireRoot)
        assertTrue(ManifestValidator.validate(decoded).isEmpty())
        assertEquals(
            full.copy(schemaRef = null, android = full.android.copy(compileSdkMinor = 0)),
            decoded,
        )
    }

    @Test
    fun kotlinModuleNameReplacesTheDotsAndDashesNamesMayContain() {
        fun moduleName(name: String) =
            ManifestLoader.parseString(
                    """{"name": "$name", "package": "com.example.demo"}""",
                    ManifestFormat.Jsonc,
                )
                .kotlinModuleName
        assertEquals("crow_showcase", moduleName("crow-showcase"))
        assertEquals("my_app_v2_0", moduleName("my.app-v2.0"))
        assertEquals("Plain_1", moduleName("Plain_1"))
    }

    @Test
    fun androidSystemParsesIdenticallyFromJsoncAndTomlAndValidatesRules() {
        val jsonc =
            """
            {
              "name": "sys-demo",
              "package": "com.example.sysdemo",
              "android": {
                "system": {
                  "exactAlarms": true,
                  "notificationListener": true,
                  "assistant": true,
                  "foreground": {
                    "types": ["dataSync", "specialUse", "mediaProcessing"],
                    "specialUseReason": "Runs user-configured local agent tasks"
                  }
                }
              }
            }
            """
                .trimIndent()
        val toml =
            """
            name = "sys-demo"
            package = "com.example.sysdemo"

            [android.system]
            exactAlarms = true
            notificationListener = true
            assistant = true

            [android.system.foreground]
            types = ["dataSync", "specialUse", "mediaProcessing"]
            specialUseReason = "Runs user-configured local agent tasks"
            """
                .trimIndent()

        val fromJsonc = ManifestLoader.parseString(jsonc, ManifestFormat.Jsonc)
        val fromToml = ManifestLoader.parseString(toml, ManifestFormat.Toml)
        assertEquals(fromJsonc, fromToml)
        assertEquals(fromJsonc.manifestHash(), fromToml.manifestHash())
        assertTrue(fromJsonc.android.system.exactAlarms)
        assertTrue(fromJsonc.android.system.notificationListener)
        assertTrue(fromJsonc.android.system.assistant)
        assertTrue(fromJsonc.android.system.isEnabled)
        assertEquals(
            listOf("dataSync", "specialUse", "mediaProcessing"),
            fromJsonc.android.system.foreground?.types,
        )
        assertEquals(
            "Runs user-configured local agent tasks",
            fromJsonc.android.system.foreground?.specialUseReason,
        )

        // Default manifest omits android.system from canonical form so existing lockfile hashes
        // stay unchanged.
        val plain =
            ManifestLoader.parseString(
                """{"name": "sys-demo", "package": "com.example.sysdemo"}""",
                ManifestFormat.Jsonc,
            )
        val plainAndroid = plain.toCanonicalConfigNode().entries["android"] as ConfigNode.ObjectNode
        assertTrue("system" !in plainAndroid.entries)
        assertFalse(plain.android.system.notificationListener)
        assertFalse(plain.android.system.assistant)
        assertFalse(plain.android.system.isEnabled)

        // Enabling only assistant marks android.system as enabled and includes it in the canonical
        // config node.
        val assistantOnly =
            ManifestLoader.parseString(
                """{"name": "sys-demo", "package": "com.example.sysdemo", "android": {"system": {"assistant": true}}}""",
                ManifestFormat.Jsonc,
            )
        assertTrue(assistantOnly.android.system.assistant)
        assertTrue(assistantOnly.android.system.isEnabled)
        val assistantAndroid =
            assistantOnly.toCanonicalConfigNode().entries["android"] as ConfigNode.ObjectNode
        val assistantSystem = assistantAndroid.entries["system"] as ConfigNode.ObjectNode
        assertEquals(ConfigNode.BoolNode(true), assistantSystem.entries["assistant"])

        // Enabling only notificationListener marks android.system as enabled and includes it in
        // the canonical config node.
        val listenerOnly =
            ManifestLoader.parseString(
                """{"name": "sys-demo", "package": "com.example.sysdemo", "android": {"system": {"notificationListener": true}}}""",
                ManifestFormat.Jsonc,
            )
        assertTrue(listenerOnly.android.system.notificationListener)
        assertTrue(listenerOnly.android.system.isEnabled)
        val listenerAndroid =
            listenerOnly.toCanonicalConfigNode().entries["android"] as ConfigNode.ObjectNode
        val listenerSystem = listenerAndroid.entries["system"] as ConfigNode.ObjectNode
        assertEquals(ConfigNode.BoolNode(true), listenerSystem.entries["notificationListener"])

        // Unknown keys under android.system and android.system.foreground fail with span.
        val unknownSystem =
            assertFailsWith<ManifestValidationException> {
                ManifestLoader.parseString(
                    """{"name": "d", "package": "a.b", "android": {"system": {"bogus": true}}}""",
                    ManifestFormat.Jsonc,
                    "crow.jsonc",
                )
            }
        assertTrue("android.system.bogus" in unknownSystem.message.orEmpty())

        val unknownFg =
            assertFailsWith<ManifestValidationException> {
                ManifestLoader.parseString(
                    """{"name": "d", "package": "a.b", "android": {"system": {"foreground": {"types": ["dataSync"], "extra": 1}}}}""",
                    ManifestFormat.Jsonc,
                    "crow.jsonc",
                )
            }
        assertTrue("android.system.foreground.extra" in unknownFg.message.orEmpty())

        // Validation failures: invalid type, duplicate type, empty types, missing specialUseReason,
        // forbidden specialUseReason.
        val invalidType =
            assertFailsWith<ManifestValidationException> {
                ManifestLoader.parseString(
                    """{"name": "d", "package": "a.b", "android": {"system": {"foreground": {"types": ["shortService"]}}}}""",
                    ManifestFormat.Jsonc,
                )
            }
        assertTrue(
            invalidType.issues.any {
                it.pathString == "android.system.foreground.types[0]" && it.code == "invalid_enum"
            }
        )

        val missingReason =
            assertFailsWith<ManifestValidationException> {
                ManifestLoader.parseString(
                    """{"name": "d", "package": "a.b", "android": {"system": {"foreground": {"types": ["specialUse"]}}}}""",
                    ManifestFormat.Jsonc,
                )
            }
        assertTrue(
            missingReason.issues.any {
                it.pathString == "android.system.foreground.specialUseReason" &&
                    it.code == "required"
            }
        )

        val forbiddenReason =
            assertFailsWith<ManifestValidationException> {
                ManifestLoader.parseString(
                    """{"name": "d", "package": "a.b", "android": {"system": {"foreground": {"types": ["dataSync"], "specialUseReason": "Nope"}}}}""",
                    ManifestFormat.Jsonc,
                )
            }
        assertTrue(
            forbiddenReason.issues.any {
                it.pathString == "android.system.foreground.specialUseReason" &&
                    it.code == "forbidden"
            }
        )
    }

    @Test
    fun defaultRepositoriesUsePublicReposWithoutMavenLocal() {
        val manifest =
            ManifestLoader.parseString(
                """{"name": "hello", "package": "com.example.hello"}""",
                ManifestFormat.Jsonc,
            )
        assertEquals(
            listOf(RepositorySpec.CROW_MAVEN, RepositorySpec.MAVEN_CENTRAL, RepositorySpec.GOOGLE),
            manifest.repositories,
        )
        assertTrue(manifest.repositories.none { it == RepositorySpec.MAVEN_LOCAL })

        val explicitShorthand =
            ManifestLoader.parseString(
                """{"name": "hello", "package": "com.example.hello", "repositories": ["crow", "mavenCentral"]}""",
                ManifestFormat.Jsonc,
            )
        assertEquals(
            listOf(RepositorySpec.CROW_MAVEN, RepositorySpec.MAVEN_CENTRAL),
            explicitShorthand.repositories,
        )
    }

    @Test
    fun decodeErrorsCarryStructuredIssuesWithSourceSpans() {
        val jsonc =
            """
            {
              "name": "demo",
              "package": "com.example.demo",
              "bogusKey": true,
              "repositories": ["https://"]
            }
            """
                .trimIndent()

        val ex =
            assertFailsWith<ManifestValidationException> {
                ManifestLoader.parseString(jsonc, ManifestFormat.Jsonc, "crow.jsonc")
            }
        assertTrue(ex.issues.isNotEmpty(), "Expected structured decode issues: ${ex.errors}")
        val unknownKey = ex.issues.firstOrNull { it.code == "unknown_key" }
        assertTrue(unknownKey != null, "Expected unknown_key issue, got ${ex.issues}")
        assertEquals("crow.jsonc", unknownKey.span?.file)
        assertEquals(4, unknownKey.span?.line)
        assertTrue((unknownKey.span?.column ?: 0) > 0)
    }
}
