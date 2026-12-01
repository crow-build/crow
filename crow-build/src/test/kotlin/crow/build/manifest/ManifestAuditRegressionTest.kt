package crow.build.manifest

import crow.codegen.manifest.ConfigNode
import crow.codegen.manifest.DependencySpec
import crow.codegen.manifest.JsoncParser
import crow.codegen.manifest.ManifestLoader
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Regression tests for STEP 2 fixes in `crow.build.manifest` (B15, B16). */
class ManifestAuditRegressionTest {

    @Test
    fun b15_jsoncEditorHandlesShorthandUpdatesMultilineObjectsAndComments() {
        val dir = Files.createTempDirectory("crow-audit-b15-jsonc-").toFile()
        try {
            // 1. Commented-out "dependencies", shorthand "crow-ui", multiline object, inline
            // comment without comma.
            val file =
                File(dir, "crow.jsonc").apply {
                    writeText(
                        """
                        {
                          // Example: "dependencies": { "fake:dep": "1.0.0" }
                          "name": "demo",
                          "package": "com.example.demo",
                          "dependencies": {
                            "crow-ui": "bom",
                            "org.example:multi": {
                              "version": "1.0.0",
                              "excludes": ["org.example:unused"]
                            },
                            "org.example:tail": "1.0.0" // inline comment without trailing comma
                          }
                        }
                        """
                            .trimIndent()
                    )
                }

            // Append after inline comment (no trailing comma) -> must stay valid JSONC.
            CrowManifestEditor.addDependency(
                file,
                "org.example:added",
                DependencySpec.Version("2.0.0"),
            )
            val afterAdd = ManifestLoader.loadFile(file).manifest
            assertEquals(
                DependencySpec.Version("2.0.0"),
                afterAdd.dependencies["org.example:added"],
            )

            // Update shorthand "crow-ui" -> must replace in-place, no duplicate keys.
            CrowManifestEditor.addDependency(file, "crow-ui", DependencySpec.Version("0.2.0"))
            val textAfterShorthand = file.readText()
            assertFalse(
                "\"crow-ui\"" in textAfterShorthand,
                "Shorthand key should be replaced without duplicate:\n$textAfterShorthand",
            )
            val afterShorthand = ManifestLoader.loadFile(file).manifest
            assertEquals(
                DependencySpec.Version("0.2.0"),
                afterShorthand.dependencies["build.crow:crow-ui"],
            )

            // Update multiline object dependency -> must replace entire multiline object cleanly.
            CrowManifestEditor.addDependency(
                file,
                "org.example:multi",
                DependencySpec.Version("3.0.0"),
            )
            val afterMulti = ManifestLoader.loadFile(file).manifest
            assertEquals(
                DependencySpec.Version("3.0.0"),
                afterMulti.dependencies["org.example:multi"],
            )

            // 2. Trailing comment line after an entry with no trailing comma.
            val file2 =
                File(dir, "crow2.jsonc").apply {
                    writeText(
                        """
                        {
                          "name": "demo",
                          "package": "com.example.demo",
                          "dependencies": {
                            "org.example:only": "1.0.0"
                            // trailing comment
                          }
                        }
                        """
                            .trimIndent()
                    )
                }
            CrowManifestEditor.addDependency(
                file2,
                "org.example:second",
                DependencySpec.Version("1.1.0"),
            )
            val m2 = ManifestLoader.loadFile(file2).manifest
            assertEquals(DependencySpec.Version("1.1.0"), m2.dependencies["org.example:second"])

            // 3. No "dependencies" block yet, with inline comment on last top-level field and no
            // trailing comma.
            val file3 =
                File(dir, "crow3.jsonc").apply {
                    writeText(
                        """
                        {
                          "name": "demo",
                          "package": "com.example.demo" // root package
                        }
                        """
                            .trimIndent()
                    )
                }
            CrowManifestEditor.addDependency(file3, "crow-query", DependencySpec.Bom())
            val m3 = ManifestLoader.loadFile(file3).manifest
            assertEquals(DependencySpec.Bom(), m3.dependencies["build.crow:crow-query"])
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun b15_tomlEditorUpdatesBareAndQuotedShorthandKeysWithoutDuplication() {
        val dir = Files.createTempDirectory("crow-audit-b15-toml-").toFile()
        try {
            val file =
                File(dir, "crow.toml").apply {
                    writeText(
                        """
                        name = "demo"
                        package = "com.example.demo"

                        [dependencies]
                        crow-ui = "bom"
                        "crow-router" = "bom"
                        """
                            .trimIndent() + "\n"
                    )
                }
            CrowManifestEditor.addDependency(file, "crow-ui", DependencySpec.Version("0.3.0"))
            CrowManifestEditor.addDependency(file, "crow-router", DependencySpec.Version("0.4.0"))
            val text = file.readText()
            assertFalse(
                Regex("""(?m)^\s*crow-ui\s*=""").containsMatchIn(text),
                "Bare shorthand key duplicated:\n$text",
            )
            assertFalse(
                Regex("""(?m)^\s*"crow-router"\s*=""").containsMatchIn(text),
                "Quoted shorthand key duplicated:\n$text",
            )
            val loaded = ManifestLoader.loadFile(file).manifest
            assertEquals(DependencySpec.Version("0.3.0"), loaded.dependencies["build.crow:crow-ui"])
            assertEquals(
                DependencySpec.Version("0.4.0"),
                loaded.dependencies["build.crow:crow-router"],
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun b16_exportedJsonSchemaAllowsAppTableAlternativeForNameAndPackage() {
        val schemaObj =
            JsoncParser.parseObject(CrowManifestSchema.exportJsonSchema(), "crow.schema.json")
        val rootRequired =
            (schemaObj.entries["required"] as? ConfigNode.ArrayNode)
                ?.elements
                ?.mapNotNull { (it as? ConfigNode.StringNode)?.value }
                .orEmpty()
        assertFalse(
            "name" in rootRequired || "package" in rootRequired,
            "Root 'required' must not unconditionally require top-level name/package when 'app' table is allowed: $rootRequired",
        )
        val allOf =
            assertNotNull(
                schemaObj.entries["allOf"] as? ConfigNode.ArrayNode,
                "Exported JSON Schema must use allOf to require name and package at root or under 'app'",
            )
        assertTrue(allOf.elements.size >= 2, "Expected allOf rules for both name and package")
    }
}
