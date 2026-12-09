package crow.genui

import crow.schema.JsonValue

/**
 * Writes the system-prompt section that teaches a model to answer with a card: when to use one, the
 * line format, the actions, and one line per catalog component generated from its props schema. The
 * same catalog always gives the same text, so a provider's prompt cache keeps it.
 *
 * The section for [GenUiStandard] stays under [GenUiPromptBuilder.MAX_CHARS] (a test holds it
 * there); an app that adds components pays for each extra line.
 */
public object GenUiPromptBuilder {
    /** The budget for the standard catalog's section, in characters (about 950 tokens). */
    public const val MAX_CHARS: Int = 3_600

    /** The prompt section describing [catalog]. */
    public fun build(catalog: GenUiCatalog): String = buildString {
        append(RULES)
        append("Components (x? optional, a|b one of):\n")
        for (component in catalog.components) {
            append(component.type).append('(').append(signature(component)).append(')')
            if (component.acceptsChildren) append(" [children]")
            if (component.events.isNotEmpty())
                append(" on:").append(component.events.joinToString(","))
            append(" ").append(component.description).append('\n')
        }
        append(EXAMPLE)
    }

    private fun signature(component: GenUiComponent<*>): String =
        component.propertySchemas.entries.joinToString(", ") { (name, schema) ->
            describe(name, schema, required = name in component.requiredProps)
        }

    private fun describe(name: String, schema: JsonValue.Obj, required: Boolean): String {
        val label = if (required) name else "$name?"
        val type = typeOf(unwrapNullable(schema))
        return if (type == null) label else "$label: $type"
    }

    // Strings are the default and print bare; everything else says what it is.
    private fun typeOf(schema: JsonValue.Obj): String? {
        val enum = (schema["enum"] as? JsonValue.Arr)?.elements
        if (enum != null)
            return enum.joinToString("|") { (it as? JsonValue.Str)?.value ?: it.toJsonString() }
        return when ((schema["type"] as? JsonValue.Str)?.value) {
            "number" -> "number"
            "integer" -> "int"
            "boolean" -> "bool"
            "array" -> {
                val items = (schema["items"] as? JsonValue.Obj)?.let(::unwrapNullable)
                val properties = (items?.get("properties") as? JsonValue.Obj)?.fields
                val element =
                    if (items != null && properties != null) {
                        val required =
                            (items["required"] as? JsonValue.Arr)
                                ?.elements
                                .orEmpty()
                                .mapNotNull { (it as? JsonValue.Str)?.value }
                                .toSet()
                        properties.entries.joinToString(", ", "{", "}") { (field, fieldSchema) ->
                            describe(
                                field,
                                fieldSchema as? JsonValue.Obj ?: JsonValue.Obj(emptyMap()),
                                field in required,
                            )
                        }
                    } else {
                        items?.let(::typeOf) ?: "text"
                    }
                "[$element]"
            }
            else -> null
        }
    }

    private fun unwrapNullable(schema: JsonValue.Obj): JsonValue.Obj {
        val anyOf = (schema["anyOf"] as? JsonValue.Arr)?.elements ?: return schema
        return anyOf.firstOrNull {
            ((it as? JsonValue.Obj)?.get("type") as? JsonValue.Str)?.value != "null"
        } as? JsonValue.Obj ?: schema
    }

    private val RULES =
        """
        |## Cards
        |When a form, chart, numbers or steps beat prose, add a ```crow-ui block to your Markdown reply (at most 3); otherwise use Markdown only.
        |Inside, one JSON object per line:
        |{"v":1,"op":"meta","title":"…","fallback":"…"} first; fallback is the card as plain text
        |{"op":"state","path":"/x","value":…} initial state (text, number, bool, list of text)
        |{"op":"node","id":"root","type":"Card","props":{…},"children":["a"]} the root is "root"; each child id gets its own node line
        |{"op":"patch","id":"a","props":{…},"appendChildren":["b"]}
        |A node may add "visible":{"${'$'}eq":["/x","v"]} (also ${'$'}neq, ${'$'}truthy, ${'$'}not, ${'$'}and, ${'$'}or) and "on":{"click":ACTION}.
        |ACTION is {"action":"set_state","path":"/x","value":…}, {"action":"send_message","text":"…","includeState":["/x"]} (sends as the person), {"action":"call_tool","tool":"…","args":{"k":{"${'$'}bind":"/x"}}} (one of your tools), or {"action":"open_url","url":"https://…"}.
        |Text props show state with {{/x}}; inputs write their "bind" path. Limits: 80 nodes, 10 levels, 40 children each.
        |"""
            .trimMargin()

    private val EXAMPLE =
        """
        |Example:
        |```crow-ui
        |{"v":1,"op":"meta","title":"Budget","fallback":"Daily budget: 150 USD"}
        |{"op":"state","path":"/budget","value":150}
        |{"op":"node","id":"root","type":"Card","props":{"title":"Trip budget"},"children":["s","t","b"]}
        |{"op":"node","id":"s","type":"Slider","props":{"bind":"/budget","label":"Per day","min":50,"max":400,"step":10,"unit":"USD"}}
        |{"op":"node","id":"t","type":"Text","props":{"text":"{{/budget}} USD a day","tone":"muted"}}
        |{"op":"node","id":"b","type":"Button","props":{"label":"Use this"},"on":{"click":{"action":"send_message","text":"Plan with this budget","includeState":["/budget"]}}}
        |```
        |"""
            .trimMargin()
}
