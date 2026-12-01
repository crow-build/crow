package crow.build.manifest

import crow.codegen.manifest.ConfigNode
import crow.codegen.manifest.JsoncParser
import crow.codegen.manifest.toPrettyJson
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every `crow new` project names `https://crow.build/schemas/crow.v1.schema.json` as its `$schema`,
 * which editors fetch for completion and validation. The site serves it from `site/public/schemas/`
 * and generates `site/content/docs/reference/crow-jsonc.mdx` from it, so both must agree with the
 * schema `crow-build` validates with.
 */
class PublishedSchemaTest {
    @Test
    fun theSchemaTheSitePublishesMatchesTheOneCrowBuildUses() {
        val published = File("../site/public/schemas/crow.v1.schema.json")
        assertTrue(published.isFile, "Missing ${published.canonicalPath}")
        // Compare the parsed documents, so the file may be compact or pretty-printed (`crow
        // schema` prints it pretty).
        assertEquals(
            JsoncParser.parseObject(CrowManifestSchema.exportJsonSchema(), "exported").toPrettyJson(),
            JsoncParser.parseObject(published.readText(), "published").toPrettyJson(),
            "site/public/schemas/crow.v1.schema.json is out of date: regenerate it with " +
                "`crow schema -o site/public/schemas/crow.v1.schema.json` (from a crow-build with this change)",
        )
    }

    @Test
    fun referenceCrowJsoncPageDocumentsEverySchemaProperty() {
        val schema =
            JsoncParser.parseObject(
                CrowManifestSchema.exportJsonSchema(),
                "crow.v1.schema.json",
            )
        val docFile = File("../site/content/docs/reference/crow-jsonc.mdx")
        assertTrue(docFile.isFile, "Missing ${docFile.canonicalPath}")
        val docText = docFile.readText()

        val expectedPaths = LinkedHashSet<String>()
        collectPropertyPaths(schema, "", expectedPaths)
        assertTrue(expectedPaths.isNotEmpty(), "Expected schema to declare properties")

        val missing = expectedPaths.filterNot { path -> docText.contains("`$path`") }
        assertEquals(
            emptyList(),
            missing,
            "site/content/docs/reference/crow-jsonc.mdx is missing schema fields: $missing. " +
                "Regenerate it with `cd site && npm run generate:schema-doc`.",
        )
    }

    private fun collectPropertyPaths(
        node: ConfigNode.ObjectNode,
        prefix: String,
        out: MutableSet<String>,
    ) {
        val props = node.entries["properties"] as? ConfigNode.ObjectNode ?: return
        for ((key, value) in props.entries) {
            val path = if (prefix.isEmpty()) key else "$prefix.$key"
            out += path
            val obj = value as? ConfigNode.ObjectNode ?: continue
            findNestedObject(obj)?.let { nested -> collectPropertyPaths(nested, path, out) }
        }
    }

    private fun findNestedObject(node: ConfigNode.ObjectNode): ConfigNode.ObjectNode? {
        if (node.entries["properties"] is ConfigNode.ObjectNode) return node
        for (combinator in listOf("anyOf", "oneOf")) {
            val arr = node.entries[combinator] as? ConfigNode.ArrayNode ?: continue
            for (el in arr.elements) {
                val obj = el as? ConfigNode.ObjectNode ?: continue
                if (obj.entries["properties"] is ConfigNode.ObjectNode) return obj
            }
        }
        return null
    }
}
