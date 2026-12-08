package crow.codegen.app

import crow.codegen.manifest.AndroidSharesConfig
import crow.codegen.manifest.AndroidShortcutConfig
import crow.codegen.manifest.ConfigNode
import crow.codegen.manifest.CrowManifest
import crow.codegen.manifest.JsoncParser
import crow.codegen.manifest.ManifestFormat
import crow.codegen.manifest.ManifestIssueSeverity
import crow.codegen.manifest.ManifestLoader
import crow.codegen.manifest.ManifestValidator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class CrowSharesManifestTest {
    private fun parse(androidJson: String): CrowManifest =
        ManifestLoader.parseString(
            """
            {
              "name": "demo",
              "package": "com.example.demo",
              "android": $androidJson
            }
            """
                .trimIndent(),
            ManifestFormat.Jsonc,
        )

    private fun decodeAndValidate(androidJson: String) =
        JsoncParser.parseObject(
                """
                {
                  "name": "demo",
                  "package": "com.example.demo",
                  "android": $androidJson
                }
                """
                    .trimIndent(),
                "crow.jsonc",
            )
            .let { ast -> ManifestValidator.validate(ManifestLoader.decode(ast), ast) }

    @Test
    fun emitsCrowShareActivityWithSendOnlyWhenMultipleMimeTypesEmpty() {
        val plan =
            findCrowAppPlan(
                listOf(
                    AppSource(
                        "com/example/App.kt",
                        """
                        package com.example
                        import crow.runtime.CrowApp
                        import crow.runtime.CrowApplication
                        import crow.runtime.Ui
                        @CrowApplication fun boot() {}
                        @CrowApp @Ui fun Root() {}
                        """
                            .trimIndent(),
                    )
                )
            )
        val xml =
            generateCrowAppManifest(
                plan = plan,
                targetPackage = "com.example",
                options =
                    CrowManifestOptions(
                        shares =
                            AndroidSharesConfig(
                                mimeTypes = listOf("text/plain", "image/*"),
                            )
                    ),
            )
        assertTrue("""android:name="crow.system.CrowShareActivity"""" in xml, xml)
        assertTrue("""android:exported="true"""" in xml, xml)
        assertTrue("""android:excludeFromRecents="true"""" in xml, xml)
        assertTrue("""android:noHistory="true"""" in xml, xml)
        assertTrue("""android:taskAffinity=""""" in xml, xml)
        assertTrue("""android:theme="@android:style/Theme.Translucent.NoTitleBar"""" in xml, xml)
        assertTrue("""android:name="android.intent.action.SEND"""" in xml, xml)
        assertTrue("""android:mimeType="text/plain"""" in xml, xml)
        assertTrue("""android:mimeType="image/*"""" in xml, xml)
        assertFalse("ACTION_SEND_MULTIPLE" in xml, xml)
        assertFalse("android.intent.action.SEND_MULTIPLE" in xml, xml)
        assertFalse("android.app.shortcuts" in xml, xml)
    }

    @Test
    fun emitsSendMultipleAndShortcutsMetaDataWhenDirectShareSet() {
        val plan =
            findCrowAppPlan(
                listOf(
                    AppSource(
                        "com/example/App.kt",
                        """
                        package com.example
                        import crow.runtime.CrowApp
                        import crow.runtime.CrowApplication
                        import crow.runtime.Ui
                        @CrowApplication fun boot() {}
                        @CrowApp @Ui fun Root() {}
                        """
                            .trimIndent(),
                    )
                )
            )
        val xml =
            generateCrowAppManifest(
                plan = plan,
                targetPackage = "com.example",
                options =
                    CrowManifestOptions(
                        shares =
                            AndroidSharesConfig(
                                mimeTypes = listOf("text/plain", "image/*"),
                                multipleMimeTypes = listOf("image/*"),
                                directShare = listOf("crow.shortcut.category.TEXT_SHARE_TARGET"),
                            )
                    ),
            )
        assertTrue("""android:name="android.intent.action.SEND"""" in xml, xml)
        assertTrue("""android:name="android.intent.action.SEND_MULTIPLE"""" in xml, xml)
        assertTrue("""android:name="android.app.shortcuts"""" in xml, xml)
        assertTrue("""android:resource="@xml/crow_shortcuts"""" in xml, xml)
    }

    @Test
    fun emitsShareTargetWithSingularCategoryTagInShortcutsXml() {
        val shares =
            AndroidSharesConfig(
                mimeTypes = listOf("text/plain", "image/*"),
                directShare = listOf("crow.shortcut.category.TEXT_SHARE_TARGET"),
            )
        // 1. Direct Share without static shortcuts: emits crow_shortcuts.xml only, no strings file.
        val filesOnlyDirect =
            CrowShortcutsResources.files(
                shortcuts = emptyList(),
                applicationId = "com.example.demo",
                launcherActivityClass = "com.example.demo.CrowMainActivity",
                shares = shares,
            )
        assertEquals(setOf(CrowShortcutsResources.XML_FILE_PATH), filesOnlyDirect.keys)
        val xmlOnlyDirect = filesOnlyDirect.getValue(CrowShortcutsResources.XML_FILE_PATH)
        assertTrue(
            """<share-target android:targetClass="crow.system.CrowShareActivity">""" in xmlOnlyDirect,
            xmlOnlyDirect,
        )
        assertTrue("""<data android:mimeType="text/plain" />""" in xmlOnlyDirect, xmlOnlyDirect)
        assertTrue("""<data android:mimeType="image/*" />""" in xmlOnlyDirect, xmlOnlyDirect)
        assertTrue(
            """<category android:name="crow.shortcut.category.TEXT_SHARE_TARGET" />""" in
                xmlOnlyDirect,
            xmlOnlyDirect,
        )
        assertFalse("<categories" in xmlOnlyDirect, xmlOnlyDirect)

        // 2. Combined static shortcuts + Direct Share: <shortcut> uses <categories>, <share-target>
        // uses singular <category>.
        val combined =
            CrowShortcutsResources.files(
                shortcuts =
                    listOf(
                        AndroidShortcutConfig(
                            id = "glass",
                            shortLabel = "Glass",
                            route = "crow://showcase/glass",
                            categories = listOf("android.shortcut.conversation"),
                        )
                    ),
                applicationId = "com.example.demo",
                launcherActivityClass = "com.example.demo.CrowMainActivity",
                shares = shares,
            )
        val combinedXml = combined.getValue(CrowShortcutsResources.XML_FILE_PATH)
        assertTrue("""<categories android:name="android.shortcut.conversation" />""" in combinedXml)
        assertTrue(
            """<category android:name="crow.shortcut.category.TEXT_SHARE_TARGET" />""" in
                combinedXml
        )
    }

    @Test
    fun preservesLockHashWhenSharesAbsentAndSupportsTomlAndFlavors() {
        val plain = parse("{}")
        val plainAndroid = plain.toCanonicalConfigNode().entries["android"] as ConfigNode.ObjectNode
        assertFalse("shares" in plainAndroid.entries)

        val fromJsonc =
            parse(
                """
                {
                  "shares": {
                    "mimeTypes": ["text/plain", "image/*"],
                    "multipleMimeTypes": ["image/*"],
                    "directShare": ["crow.shortcut.category.TEXT_SHARE_TARGET"]
                  }
                }
                """
                    .trimIndent()
            )
        assertNotEquals(plain.manifestHash(), fromJsonc.manifestHash())
        assertEquals(listOf("text/plain", "image/*"), fromJsonc.android.shares?.mimeTypes)
        assertEquals(listOf("image/*"), fromJsonc.android.shares?.multipleMimeTypes)
        assertEquals(
            listOf("crow.shortcut.category.TEXT_SHARE_TARGET"),
            fromJsonc.android.shares?.directShare,
        )

        val fromToml =
            ManifestLoader.parseString(
                """
                name = "demo"
                package = "com.example.demo"

                [android.shares]
                mimeTypes = ["text/plain", "image/*"]
                multipleMimeTypes = ["image/*"]
                directShare = ["crow.shortcut.category.TEXT_SHARE_TARGET"]
                """
                    .trimIndent(),
                ManifestFormat.Toml,
            )
        assertEquals(fromJsonc.manifestHash(), fromToml.manifestHash())

        val flavored =
            ManifestLoader.parseString(
                """
                {
                  "name": "demo",
                  "package": "com.example.demo",
                  "android": {
                    "shares": { "mimeTypes": ["text/plain"] }
                  },
                  "flavors": {
                    "pro": {
                      "android": {
                        "shares": { "mimeTypes": ["text/plain", "image/*"] }
                      }
                    }
                  }
                }
                """
                    .trimIndent(),
                ManifestFormat.Jsonc,
            )
        assertEquals(
            listOf("text/plain", "image/*"),
            flavored.resolveFlavor("pro").manifest.android.shares?.mimeTypes,
        )
    }

    @Test
    fun validatorEnforcesAllShareRulesAndWarnings() {
        // 1. Empty mimeTypes -> error too_small
        val emptyMimes = decodeAndValidate("""{ "shares": { "mimeTypes": [] } }""")
        assertTrue(
            emptyMimes.any {
                it.pathString == "android.shares.mimeTypes" &&
                    it.code == "too_small" &&
                    it.severity == ManifestIssueSeverity.ERROR
            },
            emptyMimes.toString(),
        )

        // 2. Invalid MIME types (uppercase, wildcard type, parameters, whitespace)
        for (bad in listOf("TEXT/PLAIN", "*/png", "text/plain; charset=utf-8", "image/", "text")) {
            val res = decodeAndValidate("""{ "shares": { "mimeTypes": ["$bad"] } }""")
            assertTrue(
                res.any {
                    it.pathString == "android.shares.mimeTypes[0]" &&
                        it.code == "invalid_regex" &&
                        it.severity == ManifestIssueSeverity.ERROR
                },
                "Expected invalid_regex for '$bad', got: $res",
            )
        }

        // 3. Duplicate mimeTypes and multipleMimeTypes -> error duplicate
        val dupMime =
            decodeAndValidate(
                """{ "shares": { "mimeTypes": ["text/plain", "text/plain"], "multipleMimeTypes": ["image/*", "image/*"] } }"""
            )
        assertTrue(
            dupMime.any {
                it.pathString == "android.shares.mimeTypes[1]" && it.code == "duplicate"
            },
            dupMime.toString(),
        )
        assertTrue(
            dupMime.any {
                it.pathString == "android.shares.multipleMimeTypes[1]" && it.code == "duplicate"
            },
            dupMime.toString(),
        )

        // 4. */* emits broad_mime_type WARNING (still valid)
        val broad = decodeAndValidate("""{ "shares": { "mimeTypes": ["*/*"] } }""")
        assertTrue(broad.none { it.severity == ManifestIssueSeverity.ERROR }, broad.toString())
        assertTrue(
            broad.any {
                it.pathString == "android.shares.mimeTypes[0]" &&
                    it.code == "broad_mime_type" &&
                    it.severity == ManifestIssueSeverity.WARNING
            },
            broad.toString(),
        )

        // 5. multipleMimeTypes not covered by mimeTypes emits uncovered_multiple_mime WARNING
        val uncovered =
            decodeAndValidate(
                """{ "shares": { "mimeTypes": ["text/plain"], "multipleMimeTypes": ["image/*"] } }"""
            )
        assertTrue(
            uncovered.none { it.severity == ManifestIssueSeverity.ERROR },
            uncovered.toString(),
        )
        assertTrue(
            uncovered.any {
                it.pathString == "android.shares.multipleMimeTypes[0]" &&
                    it.code == "uncovered_multiple_mime" &&
                    it.severity == ManifestIssueSeverity.WARNING
            },
            uncovered.toString(),
        )

        // Covered via wildcard (image/* covers image/png): no warning
        val covered =
            decodeAndValidate(
                """{ "shares": { "mimeTypes": ["image/*"], "multipleMimeTypes": ["image/png"] } }"""
            )
        assertTrue(covered.isEmpty(), covered.toString())

        // 6. directShare invalid regex and duplicates
        val badDirect =
            decodeAndValidate(
                """{ "shares": { "mimeTypes": ["text/plain"], "directShare": ["9invalid", "com.ok", "com.ok"] } }"""
            )
        assertTrue(
            badDirect.any {
                it.pathString == "android.shares.directShare[0]" && it.code == "invalid_regex"
            },
            badDirect.toString(),
        )
        assertTrue(
            badDirect.any {
                it.pathString == "android.shares.directShare[2]" && it.code == "duplicate"
            },
            badDirect.toString(),
        )
    }

    @Test
    fun requiresCrowAppCrowApplicationAndCrowSystemDependency() {
        val shares = AndroidSharesConfig(mimeTypes = listOf("text/plain"))
        val tier1Plan =
            findCrowAppPlan(
                listOf(
                    AppSource(
                        "com/example/App.kt",
                        """
                        package com.example
                        import crow.runtime.CrowApp
                        import crow.runtime.Ui
                        @CrowApp @Ui fun Root() {}
                        """
                            .trimIndent(),
                    )
                )
            )
        val tier2Plan =
            findCrowAppPlan(
                listOf(
                    AppSource(
                        "com/example/App.kt",
                        """
                        package com.example
                        import crow.runtime.CrowApp
                        import crow.runtime.CrowApplication
                        import crow.runtime.Ui
                        @CrowApplication fun boot() {}
                        @CrowApp @Ui fun Root() {}
                        """
                            .trimIndent(),
                    )
                )
            )
        val processOnlyPlan =
            findCrowAppPlan(
                listOf(
                    AppSource(
                        "com/example/Boot.kt",
                        """
                        package com.example
                        import crow.runtime.CrowApplication
                        @CrowApplication fun boot() {}
                        """
                            .trimIndent(),
                    )
                )
            )

        // Requires CrowApplication
        val noApp =
            assertFailsWith<CrowAppException> {
                checkSystemRequiresCrowApplication(
                    system = CrowSystemManifestConfig(),
                    plan = tier1Plan,
                    sourceManifestXml = null,
                    shares = shares,
                )
            }
        assertTrue("android.shares" in noApp.message.orEmpty(), noApp.message)
        checkSystemRequiresCrowApplication(
            system = CrowSystemManifestConfig(),
            plan = tier2Plan,
            sourceManifestXml = null,
            shares = shares,
        )

        // Requires crow-system library
        val noLib =
            assertFailsWith<CrowAppException> {
                checkCapabilityLibraries(
                    system = CrowSystemManifestConfig(),
                    media = CrowMediaManifestConfig(),
                    presentLibraries = setOf("crow-ui"),
                    shares = shares,
                )
            }
        assertTrue("crow-system" in noLib.message.orEmpty(), noLib.message)
        checkCapabilityLibraries(
            system = CrowSystemManifestConfig(),
            media = CrowMediaManifestConfig(),
            presentLibraries = setOf("crow-system"),
            shares = shares,
        )

        // Requires @CrowApp
        val noCrowApp =
            assertFailsWith<CrowAppException> {
                buildCrowManifestModel(
                    plan = processOnlyPlan,
                    targetPackage = "com.example",
                    options = CrowManifestOptions(shares = shares),
                )
            }
        assertTrue(CrowSharesManifest.NEEDS_CROW_APP in noCrowApp.errors)

        val overlayErr =
            assertFailsWith<CrowAppException> {
                buildSourceManifestOverlayModel(
                    theme = CrowThemeResources.THEME,
                    permissions = emptyList(),
                    backgroundAudio = false,
                    system = CrowSystemManifestConfig(),
                    existingAppAttrs = emptySet(),
                    shares = shares,
                )
            }
        assertTrue(CrowSharesManifest.NEEDS_CROW_APP in overlayErr.errors)
    }
}
