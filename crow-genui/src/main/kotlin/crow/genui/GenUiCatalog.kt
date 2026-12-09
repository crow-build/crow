package crow.genui

import crow.schema.JsonParser
import crow.schema.JsonValue
import crow.schema.ParseResult
import crow.schema.Schema

/**
 * One component a model may place on a card: its [type] name, the one-line [description] the model
 * reads, the [props] schema every node of this type is checked against, whether it holds children,
 * and which [events] (such as `"click"`) it fires.
 *
 * Created by [GenUiCatalogBuilder.component].
 */
public class GenUiComponent<P>
internal constructor(
    public val type: String,
    public val description: String,
    public val props: Schema<P>,
    public val acceptsChildren: Boolean,
    public val events: Set<String>,
) {
    /**
     * The props this component declares, read once from [props]' JSON Schema. Unknown props a model
     * adds are dropped before checking, so a small drift never loses a whole node.
     */
    public val propNames: Set<String> by lazy { propertySchemas.keys }

    private val jsonSchema: JsonValue.Obj? by lazy {
        JsonParser.parse(props.toJsonSchema()).getOrNull() as? JsonValue.Obj
    }

    internal val propertySchemas: Map<String, JsonValue.Obj> by lazy {
        val properties = jsonSchema?.get("properties") as? JsonValue.Obj
        properties
            ?.fields
            .orEmpty()
            .mapNotNull { (name, value) -> (value as? JsonValue.Obj)?.let { name to it } }
            .toMap()
    }

    internal val requiredProps: Set<String> by lazy {
        (jsonSchema?.get("required") as? JsonValue.Arr)
            ?.elements
            .orEmpty()
            .mapNotNull { (it as? JsonValue.Str)?.value }
            .toSet()
    }

    /** Checks and decodes a node's [json] props into [P]. */
    public fun decode(json: JsonValue.Obj): ParseResult<P> = props.safeParseJson(json)
}

/**
 * The set of components an app lets a model use, checked by [GenUiStreamParser] and described to
 * the model by [GenUiPromptBuilder]. Build one with [genUiCatalog].
 *
 * Every design system can supply its own catalog over the same component names and props, so a
 * model's spec looks native in whichever app renders it.
 */
public class GenUiCatalog
internal constructor(
    public val version: Int,
    public val components: List<GenUiComponent<*>>,
    private val aliases: Map<String, String>,
) {
    private val byType: Map<String, GenUiComponent<*>> = components.associateBy { it.type }

    /** The component named [type], or the one it is an alias of, or `null`. */
    public fun component(type: String): GenUiComponent<*>? =
        byType[type] ?: aliases[type]?.let(byType::get)
}

/** Registers components for [genUiCatalog]. */
public class GenUiCatalogBuilder internal constructor() {
    private val components = LinkedHashMap<String, GenUiComponent<*>>()
    private val aliases = LinkedHashMap<String, String>()

    /**
     * Adds a component. [description] (at most [MAX_DESCRIPTION] characters) is all the model
     * learns about it besides its props, so say what it is for.
     */
    public fun <P> component(
        type: String,
        description: String,
        props: Schema<P>,
        acceptsChildren: Boolean = false,
        events: Set<String> = emptySet(),
    ) {
        require(TYPE_NAME.matches(type)) { "Component type '$type' must be a PascalCase name" }
        require(type !in components && type !in aliases) {
            "Component type '$type' is already registered"
        }
        require(description.isNotBlank() && description.length <= MAX_DESCRIPTION) {
            "Component '$type' needs a description of 1..$MAX_DESCRIPTION characters"
        }
        for (event in events) require(EVENT_NAME.matches(event)) {
            "Event '$event' must be a lowercase name"
        }
        components[type] = GenUiComponent(type, description, props, acceptsChildren, events.toSet())
    }

    /**
     * Accepts [legacyType] as another name for [targetType], so specs written against an older
     * catalog keep rendering. Aliases are never shown to the model.
     */
    public fun alias(legacyType: String, targetType: String) {
        require(TYPE_NAME.matches(legacyType)) { "Alias '$legacyType' must be a PascalCase name" }
        require(legacyType !in components && legacyType !in aliases) {
            "Type '$legacyType' is already registered"
        }
        aliases[legacyType] = targetType
    }

    internal fun build(version: Int): GenUiCatalog {
        for ((alias, target) in aliases) {
            require(target in components) { "Alias '$alias' points to unknown component '$target'" }
        }
        return GenUiCatalog(version, components.values.toList(), aliases.toMap())
    }

    public companion object {
        /** The longest component description, in characters. */
        public const val MAX_DESCRIPTION: Int = 100

        private val TYPE_NAME = Regex("^[A-Z][A-Za-z0-9]{0,39}$")
        private val EVENT_NAME = Regex("^[a-z][a-z_]{0,19}$")
    }
}

/**
 * Builds a [GenUiCatalog]. Bump [version] when a component's props change in a way old specs can't
 * satisfy.
 */
public fun genUiCatalog(version: Int = 1, build: GenUiCatalogBuilder.() -> Unit): GenUiCatalog =
    GenUiCatalogBuilder().apply(build).build(version)
