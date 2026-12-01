package crow.codegen.manifest

/**
 * Source location of a parsed [ConfigNode] inside a `crow.jsonc` or `crow.toml` document.
 *
 * @property file Logical file path or label reported in diagnostics.
 * @property line 1-based line number.
 * @property column 1-based column number.
 */
public data class SourceSpan(
    public val file: String,
    public val line: Int,
    public val column: Int,
) {
    override fun toString(): String = "$file:$line:$column"
}

/** Thrown when `crow.jsonc` or `crow.toml` syntax is invalid. */
public class ManifestParseException(
    message: String,
    public val span: SourceSpan? = null,
) : IllegalArgumentException(if (span != null) "$span: $message" else message)

/**
 * Thrown when a parsed manifest fails structural or semantic validation (including simultaneous
 * `crow.jsonc` and `crow.toml` files in the same project directory or unknown keys).
 */
public class ManifestValidationException(
    public val errors: List<String>,
    public val issues: List<ManifestValidationIssue> = emptyList(),
) : IllegalArgumentException(errors.joinToString("\n"))

/** Format-agnostic configuration AST produced identically by [JsoncParser] and [TomlParser]. */
public sealed interface ConfigNode {
    /** Source location where this node begins, or `null` for programmatically constructed nodes. */
    public val span: SourceSpan?

    /** Key-value mapping node (JSON object or TOML table). */
    public data class ObjectNode(
        public val entries: Map<String, ConfigNode>,
        override val span: SourceSpan? = null,
    ) : ConfigNode

    /** Ordered list node (JSON or TOML array). */
    public data class ArrayNode(
        public val elements: List<ConfigNode>,
        override val span: SourceSpan? = null,
    ) : ConfigNode

    /** UTF-8 string scalar. */
    public data class StringNode(
        public val value: String,
        override val span: SourceSpan? = null,
    ) : ConfigNode

    /** 64-bit signed integer scalar. */
    public data class IntNode(
        public val value: Long,
        override val span: SourceSpan? = null,
    ) : ConfigNode

    /** 64-bit floating-point scalar. */
    public data class DoubleNode(
        public val value: Double,
        override val span: SourceSpan? = null,
    ) : ConfigNode

    /** Boolean scalar. */
    public data class BoolNode(
        public val value: Boolean,
        override val span: SourceSpan? = null,
    ) : ConfigNode

    /** Explicit JSON `null` literal. */
    public data class NullNode(override val span: SourceSpan? = null) : ConfigNode
}

/**
 * Renders this [ConfigNode] into deterministic, sorted compact JSON (optionally omitting top-level
 * keys in [excludeTopLevelKeys], such as `"$schema"` for lockfile hashing).
 */
public fun ConfigNode.toCanonicalJson(excludeTopLevelKeys: Set<String> = emptySet()): String =
    buildString {
        appendCanonicalJson(this@toCanonicalJson, this, excludeTopLevelKeys, isRoot = true)
    }

/** Renders this [ConfigNode] into deterministically sorted, human-readable pretty JSON. */
public fun ConfigNode.toPrettyJson(indentSpaces: Int = 2): String = buildString {
    appendPrettyJson(this@toPrettyJson, this, indent = 0, indentSpaces = indentSpaces)
}

private fun appendCanonicalJson(
    node: ConfigNode,
    out: StringBuilder,
    excludeTopLevelKeys: Set<String>,
    isRoot: Boolean,
) {
    when (node) {
        is ConfigNode.ObjectNode -> {
            out.append('{')
            val keys = node.entries.keys.filter { !isRoot || it !in excludeTopLevelKeys }.sorted()
            keys.forEachIndexed { idx, key ->
                if (idx > 0) out.append(',')
                appendJsonQuoted(key, out)
                out.append(':')
                appendCanonicalJson(node.entries.getValue(key), out, emptySet(), isRoot = false)
            }
            out.append('}')
        }
        is ConfigNode.ArrayNode -> {
            out.append('[')
            node.elements.forEachIndexed { idx, el ->
                if (idx > 0) out.append(',')
                appendCanonicalJson(el, out, emptySet(), isRoot = false)
            }
            out.append(']')
        }
        is ConfigNode.StringNode -> appendJsonQuoted(node.value, out)
        is ConfigNode.IntNode -> out.append(node.value)
        is ConfigNode.DoubleNode -> out.append(node.value)
        is ConfigNode.BoolNode -> out.append(node.value)
        is ConfigNode.NullNode -> out.append("null")
    }
}

private fun appendPrettyJson(
    node: ConfigNode,
    out: StringBuilder,
    indent: Int,
    indentSpaces: Int,
) {
    when (node) {
        is ConfigNode.ObjectNode -> {
            if (node.entries.isEmpty()) {
                out.append("{}")
                return
            }
            out.append("{\n")
            val keys = node.entries.keys.sorted()
            val childPad = " ".repeat(indent + indentSpaces)
            keys.forEachIndexed { idx, key ->
                out.append(childPad)
                appendJsonQuoted(key, out)
                out.append(": ")
                appendPrettyJson(
                    node.entries.getValue(key),
                    out,
                    indent + indentSpaces,
                    indentSpaces,
                )
                if (idx < keys.lastIndex) out.append(',')
                out.append('\n')
            }
            out.append(" ".repeat(indent)).append('}')
        }
        is ConfigNode.ArrayNode -> {
            if (node.elements.isEmpty()) {
                out.append("[]")
                return
            }
            out.append("[\n")
            val childPad = " ".repeat(indent + indentSpaces)
            node.elements.forEachIndexed { idx, el ->
                out.append(childPad)
                appendPrettyJson(el, out, indent + indentSpaces, indentSpaces)
                if (idx < node.elements.lastIndex) out.append(',')
                out.append('\n')
            }
            out.append(" ".repeat(indent)).append(']')
        }
        is ConfigNode.StringNode -> appendJsonQuoted(node.value, out)
        is ConfigNode.IntNode -> out.append(node.value)
        is ConfigNode.DoubleNode -> out.append(node.value)
        is ConfigNode.BoolNode -> out.append(node.value)
        is ConfigNode.NullNode -> out.append("null")
    }
}

internal fun appendJsonQuoted(text: String, out: StringBuilder) {
    out.append('"')
    for (ch in text) {
        when (ch) {
            '"' -> out.append("\\\"")
            '\\' -> out.append("\\\\")
            '\b' -> out.append("\\b")
            '\u000C' -> out.append("\\f")
            '\n' -> out.append("\\n")
            '\r' -> out.append("\\r")
            '\t' -> out.append("\\t")
            else ->
                if (ch.code < 0x20) {
                    out.append("\\u").append(ch.code.toString(16).padStart(4, '0'))
                } else {
                    out.append(ch)
                }
        }
    }
    out.append('"')
}

internal fun quoteJson(text: String): String =
    buildString(text.length + 2) {
        appendJsonQuoted(text, this)
    }
