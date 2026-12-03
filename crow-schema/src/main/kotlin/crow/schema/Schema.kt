package crow.schema

/**
 * A single structured validation failure reported by a [Schema].
 *
 * @property path Hierarchical field/element path from the root value (for example `["user",
 *   "email"]` or `["items", "2", "price"]`). Empty for root-level issues.
 * @property code Stable machine-readable error code (`"too_small"`, `"invalid_email"`, etc.) for
 *   localization and programmatic handling.
 * @property message Human-readable default message describing the failure.
 */
public data class ValidationIssue(
    public val path: List<String> = emptyList(),
    public val code: String,
    public val message: String,
) {
    /** Dot/bracket formatted path string (for example `"items[2].price"` or `""` for root). */
    public val pathString: String
        get() = buildString {
            for (seg in path) {
                if (seg.startsWith("[")) {
                    append(seg)
                } else {
                    if (isNotEmpty()) append('.')
                    append(seg)
                }
            }
        }

    /**
     * JSONPath-style formatted path starting with `$` (for example `"$.steps[1].args"`,
     * `"$[0]"`, or `"$"` for root-level issues), useful for surfacing errors back to LLMs.
     */
    public val jsonPath: String
        get() {
            val p = pathString
            return when {
                p.isEmpty() -> "$"
                p.startsWith("[") -> "$$p"
                else -> "$.$p"
            }
        }

    /** Returns a copy with [segment] prepended to [path]. */
    public fun prependPath(segment: String): ValidationIssue = copy(path = listOf(segment) + path)
}

/** Outcome of validating a value against a [Schema]. */
public sealed interface ParseResult<out T> {
    /** Validation succeeded and produced the (possibly normalized/coerced) [value]. */
    public data class Success<out T>(public val value: T) : ParseResult<T>

    /** Validation failed with one or more structured [issues]. */
    public data class Failure(public val issues: List<ValidationIssue>) : ParseResult<Nothing>

    /** `true` when this result is [Success]. */
    public val isSuccess: Boolean
        get() = this is Success

    /** Returns the parsed value or `null` on [Failure]. */
    public fun getOrNull(): T? = (this as? Success)?.value

    /** Returns the parsed value or throws [SchemaValidationException] on [Failure]. */
    public fun getOrThrow(): T =
        when (this) {
            is Success -> value
            is Failure -> throw SchemaValidationException(issues)
        }

    /** First issue message if this is a [Failure], or `null` on [Success]. */
    public val firstError: String?
        get() = (this as? Failure)?.issues?.firstOrNull()?.message

    /** All issues if this is a [Failure], or an empty list on [Success]. */
    public val issuesOrEmpty: List<ValidationIssue>
        get() = (this as? Failure)?.issues ?: emptyList()

    /** Transforms the value when [Success], preserving [Failure] issues unchanged. */
    public fun <R> map(transform: (T) -> R): ParseResult<R> =
        when (this) {
            is Success -> Success(transform(value))
            is Failure -> this
        }

    /**
     * Formats all validation issues as newline-separated `"<jsonPath>: <message>"` lines suitable
     * for returning directly to an LLM or logging, or returns `null` when [isSuccess] is `true`.
     */
    public fun formatErrors(): String? =
        when (this) {
            is Success -> null
            is Failure -> issues.joinToString("\n") { "${it.jsonPath}: ${it.message}" }
        }
}

/** Exception thrown by [Schema.parse] when validation fails. */
public class SchemaValidationException(public val issues: List<ValidationIssue>) :
    IllegalArgumentException(
        issues.joinToString("; ") { issue ->
            val p = issue.pathString
            if (p.isEmpty()) issue.message else "$p: ${issue.message}"
        }
    )

/**
 * A composable, reflection-free validation schema that transforms and checks inputs of type [T]
 * while exporting standard JSON Schema (Draft 2020-12) metadata.
 */
public abstract class Schema<T> {
    internal var descriptionText: String? = null

    /**
     * Validates and normalizes [input], returning either [ParseResult.Success] or
     * [ParseResult.Failure].
     */
    public abstract fun safeParse(input: T): ParseResult<T>

    /**
     * Validates [input] and returns the normalized result, or throws [SchemaValidationException].
     */
    public fun parse(input: T): T = safeParse(input).getOrThrow()

    /**
     * Parses untrusted RFC 8259 [json] text and validates/decodes it against this schema.
     *
     * Never throws on malformed, adversarial, or schema-violating JSON input; every syntax error,
     * depth violation, type mismatch, unknown key, and constraint failure is returned as
     * [ParseResult.Failure] with actionable paths and messages.
     *
     * @throws IllegalStateException if an object schema in the tree does not declare
     *   `construct { ... }`.
     */
    public fun safeParseJson(
        json: String,
        options: JsonParseOptions = JsonParseOptions(),
    ): ParseResult<T> =
        when (val parsed = JsonParser.parse(json, options)) {
            is ParseResult.Failure -> parsed
            is ParseResult.Success -> decodeJson(parsed.value, options)
        }

    /**
     * Parses untrusted RFC 8259 [json] text and validates/decodes it against this schema, throwing
     * [SchemaValidationException] on failure.
     */
    public fun parseJson(
        json: String,
        options: JsonParseOptions = JsonParseOptions(),
    ): T = safeParseJson(json, options).getOrThrow()

    /** Validates and decodes a pre-parsed [JsonValue] against this schema. */
    public fun safeParseJson(
        value: JsonValue,
        options: JsonParseOptions = JsonParseOptions(),
    ): ParseResult<T> = decodeJson(value, options)

    /**
     * Validates and decodes a pre-parsed [JsonValue] against this schema, throwing
     * [SchemaValidationException] on failure.
     */
    public fun parseJson(
        value: JsonValue,
        options: JsonParseOptions = JsonParseOptions(),
    ): T = safeParseJson(value, options).getOrThrow()

    /** Attaches human-readable documentation emitted as `"description"` in [toJsonSchema]. */
    public fun describe(description: String): Schema<T> = DescribedSchema(this, description)

    /** Adds a custom validation rule with stable [code] and [message]. */
    public fun refine(
        code: String = "custom",
        message: String = "Invalid value",
        predicate: (T) -> Boolean,
    ): Schema<T> = RefinedSchema(this, code, message, predicate)

    /**
     * Returns a schema that applies [transform] to validated values (for example canonicalizing
     * text or clamping derived structures).
     */
    public fun transform(transform: (T) -> T): Schema<T> = TransformSchema(this, transform)

    /**
     * Wraps this schema with a [defaultValue] used when an object field is omitted during JSON
     * decoding.
     */
    public fun default(defaultValue: T): Schema<T> = DefaultSchema(this, defaultValue)

    /**
     * Returns a schema accepting `null` (which passes through as `Success(null)`) or a valid [T].
     */
    public fun nullable(): Schema<T?> = NullableSchema(this)

    /** Exports this schema as a JSON Schema Draft 2020-12 document string. */
    public fun toJsonSchema(): String {
        val body = renderJsonSchemaBody()
        return if (body.isEmpty()) {
            """{"${'$'}schema":"https://json-schema.org/draft/2020-12/schema"}"""
        } else {
            """{"${'$'}schema":"https://json-schema.org/draft/2020-12/schema",$body}"""
        }
    }

    internal abstract fun renderJsonSchemaBody(): String

    internal abstract fun decodeJson(
        value: JsonValue,
        options: JsonParseOptions,
        ignoredObjectKey: String? = null,
    ): ParseResult<T>

    internal open fun expectedTypeDescription(): String = "value"

    internal open fun defaultValueOrNull(): DefaultValueBox<T>? = null

    internal open fun acceptsNull(): Boolean = false

    /** Encodes a validated [value] into a `SavedCodec`-compatible payload (no reflection). */
    internal open fun encodeSavable(value: T): Any? = parse(value)

    /** Decodes and validates a `SavedCodec` payload back into [T]. */
    @Suppress("UNCHECKED_CAST") // Callers only restore payloads previously encoded by this schema.
    internal open fun decodeSavable(raw: Any?): T = parse(raw as T)
}

internal class DefaultValueBox<out T>(val value: T)

/**
 * A schema that coerces an input of type [I] (such as a user-typed form `String`) into a validated
 * output of type [O] (such as `Int` or `Double`).
 */
public class CoercingSchema<I, O>(
    private val coerce: (I) -> ParseResult<O>,
    private val target: Schema<O>,
) {
    /** Coerces and validates [input], returning [ParseResult]. */
    public fun safeParse(input: I): ParseResult<O> =
        when (val c = coerce(input)) {
            is ParseResult.Failure -> c
            is ParseResult.Success -> target.safeParse(c.value)
        }

    /** Coerces and validates [input], throwing [SchemaValidationException] on failure. */
    public fun parse(input: I): O = safeParse(input).getOrThrow()

    /** Attaches an additional [target] refinement or rule by transforming the inner schema. */
    public fun then(configure: (Schema<O>) -> Schema<O>): CoercingSchema<I, O> =
        CoercingSchema(coerce, configure(target))

    /** Exports the target output schema as JSON Schema Draft 2020-12. */
    public fun toJsonSchema(): String = target.toJsonSchema()
}

private class DescribedSchema<T>(
    private val inner: Schema<T>,
    private val desc: String,
) : Schema<T>() {
    override fun safeParse(input: T): ParseResult<T> = inner.safeParse(input)

    override fun renderJsonSchemaBody(): String {
        val base = inner.renderJsonSchemaBody()
        return if (base.isEmpty()) "\"description\":${jsonString(desc)}"
        else "$base,\"description\":${jsonString(desc)}"
    }

    override fun decodeJson(
        value: JsonValue,
        options: JsonParseOptions,
        ignoredObjectKey: String?,
    ): ParseResult<T> = inner.decodeJson(value, options, ignoredObjectKey)

    override fun expectedTypeDescription(): String = inner.expectedTypeDescription()

    override fun defaultValueOrNull(): DefaultValueBox<T>? = inner.defaultValueOrNull()

    override fun acceptsNull(): Boolean = inner.acceptsNull()

    override fun encodeSavable(value: T): Any? = inner.encodeSavable(value)

    override fun decodeSavable(raw: Any?): T = inner.decodeSavable(raw)
}

private class RefinedSchema<T>(
    private val inner: Schema<T>,
    private val code: String,
    private val message: String,
    private val predicate: (T) -> Boolean,
) : Schema<T>() {
    override fun safeParse(input: T): ParseResult<T> {
        val res = inner.safeParse(input)
        if (res is ParseResult.Failure) return res
        val v = (res as ParseResult.Success).value
        return if (predicate(v)) res
        else ParseResult.Failure(listOf(ValidationIssue(code = code, message = message)))
    }

    override fun renderJsonSchemaBody(): String = inner.renderJsonSchemaBody()

    override fun decodeJson(
        value: JsonValue,
        options: JsonParseOptions,
        ignoredObjectKey: String?,
    ): ParseResult<T> {
        val res = inner.decodeJson(value, options, ignoredObjectKey)
        if (res is ParseResult.Failure) return res
        val v = (res as ParseResult.Success).value
        return if (predicate(v)) res
        else ParseResult.Failure(listOf(ValidationIssue(code = code, message = message)))
    }

    override fun expectedTypeDescription(): String = inner.expectedTypeDescription()

    override fun defaultValueOrNull(): DefaultValueBox<T>? = inner.defaultValueOrNull()

    override fun acceptsNull(): Boolean = inner.acceptsNull()

    override fun encodeSavable(value: T): Any? = inner.encodeSavable(parse(value))

    override fun decodeSavable(raw: Any?): T = parse(inner.decodeSavable(raw))
}

private class TransformSchema<T>(
    private val inner: Schema<T>,
    private val fn: (T) -> T,
) : Schema<T>() {
    override fun safeParse(input: T): ParseResult<T> = inner.safeParse(input).map(fn)

    override fun renderJsonSchemaBody(): String = inner.renderJsonSchemaBody()

    override fun decodeJson(
        value: JsonValue,
        options: JsonParseOptions,
        ignoredObjectKey: String?,
    ): ParseResult<T> = inner.decodeJson(value, options, ignoredObjectKey).map(fn)

    override fun expectedTypeDescription(): String = inner.expectedTypeDescription()

    override fun defaultValueOrNull(): DefaultValueBox<T>? = inner.defaultValueOrNull()

    override fun acceptsNull(): Boolean = inner.acceptsNull()

    override fun encodeSavable(value: T): Any? = inner.encodeSavable(parse(value))

    override fun decodeSavable(raw: Any?): T = fn(inner.decodeSavable(raw))
}

private class DefaultSchema<T>(
    private val inner: Schema<T>,
    private val defaultValue: T,
) : Schema<T>() {
    override fun safeParse(input: T): ParseResult<T> = inner.safeParse(input)

    override fun renderJsonSchemaBody(): String {
        val base = inner.renderJsonSchemaBody()
        val encodedDefault = encodeJsonDefault(defaultValue) ?: return base
        return if (base.isEmpty()) "\"default\":$encodedDefault"
        else "$base,\"default\":$encodedDefault"
    }

    override fun decodeJson(
        value: JsonValue,
        options: JsonParseOptions,
        ignoredObjectKey: String?,
    ): ParseResult<T> = inner.decodeJson(value, options, ignoredObjectKey)

    override fun expectedTypeDescription(): String = inner.expectedTypeDescription()

    override fun defaultValueOrNull(): DefaultValueBox<T> = DefaultValueBox(defaultValue)

    override fun acceptsNull(): Boolean = inner.acceptsNull()

    override fun encodeSavable(value: T): Any? = inner.encodeSavable(value)

    override fun decodeSavable(raw: Any?): T = inner.decodeSavable(raw)
}

private class NullableSchema<T>(private val inner: Schema<T>) : Schema<T?>() {
    override fun safeParse(input: T?): ParseResult<T?> {
        if (input == null) return ParseResult.Success(null)
        return inner.safeParse(input)
    }

    override fun renderJsonSchemaBody(): String =
        """"anyOf":[{${inner.renderJsonSchemaBody()}},{"type":"null"}]"""

    override fun decodeJson(
        value: JsonValue,
        options: JsonParseOptions,
        ignoredObjectKey: String?,
    ): ParseResult<T?> {
        if (value is JsonValue.Null) return ParseResult.Success(null)
        return inner.decodeJson(value, options, ignoredObjectKey)
    }

    override fun expectedTypeDescription(): String = "${inner.expectedTypeDescription()} or null"

    override fun acceptsNull(): Boolean = true

    override fun encodeSavable(value: T?): Any? =
        if (value == null) null else inner.encodeSavable(value)

    override fun decodeSavable(raw: Any?): T? = if (raw == null) null else inner.decodeSavable(raw)
}

internal class StringRule(
    val code: String,
    val message: String,
    val check: (String) -> Boolean,
)

/**
 * Fluent validation schema for [String] values with normalization (`trim`, `lowercase`) and rich
 * checks.
 */
public class StringSchema
internal constructor(
    private val transforms: List<(String) -> String> = emptyList(),
    private val rules: List<StringRule> = emptyList(),
    private val minLen: Int? = null,
    private val maxLen: Int? = null,
    private val format: String? = null,
    private val pattern: String? = null,
    private val allowedValues: List<String>? = null,
) : Schema<String>() {
    /** Strips leading and trailing whitespace before validating. */
    public fun trim(): StringSchema = copyWith(transform = { it.trim() })

    /** Converts characters to lowercase before validating. */
    public fun lowercase(): StringSchema = copyWith(transform = { it.lowercase() })

    /** Requires at least one non-whitespace character. */
    public fun nonBlank(message: String = "Must not be blank"): StringSchema =
        copyWith(rule = StringRule("required", message) { it.isNotBlank() }, minLen = minLen ?: 1)

    /** Requires length `>= length`. */
    public fun min(
        length: Int,
        message: String = "Must be at least $length characters",
    ): StringSchema =
        copyWith(rule = StringRule("too_small", message) { it.length >= length }, minLen = length)

    /** Requires length `<= length`. */
    public fun max(
        length: Int,
        message: String = "Must be at most $length characters",
    ): StringSchema =
        copyWith(rule = StringRule("too_big", message) { it.length <= length }, maxLen = length)

    /** Requires exact length `== length`. */
    public fun length(
        length: Int,
        message: String = "Must be exactly $length characters",
    ): StringSchema =
        copyWith(
            rule = StringRule("invalid_length", message) { it.length == length },
            minLen = length,
            maxLen = length,
        )

    /** Requires a valid email address (`local@domain.tld`). */
    public fun email(message: String = "Invalid email address"): StringSchema =
        copyWith(
            rule = StringRule("invalid_email", message) { EMAIL_REGEX.matches(it) },
            format = "email",
        )

    /** Requires an HTTP/HTTPS URL. */
    public fun url(message: String = "Invalid URL"): StringSchema =
        copyWith(
            rule = StringRule("invalid_url", message) { URL_REGEX.matches(it) },
            format = "uri",
        )

    /** Requires a canonical hyphenated UUID (RFC 4122). */
    public fun uuid(message: String = "Invalid UUID"): StringSchema =
        copyWith(
            rule = StringRule("invalid_uuid", message) { UUID_REGEX.matches(it) },
            format = "uuid",
        )

    /** Requires matching [regex]. */
    public fun matches(regex: Regex, message: String = "Invalid format"): StringSchema =
        copyWith(
            rule = StringRule("invalid_regex", message) { regex.matches(it) },
            pattern = regex.pattern,
        )

    /** Requires the string to be one of [values]. */
    public fun oneOf(
        vararg values: String,
        message: String = "Must be one of: ${values.joinToString()}",
    ): StringSchema {
        val allowed = values.toList()
        return copyWith(
            rule = StringRule("invalid_enum", message) { it in allowed },
            allowedValues = allowed,
        )
    }

    override fun safeParse(input: String): ParseResult<String> {
        var value = input
        for (t in transforms) value = t(value)
        val issues = ArrayList<ValidationIssue>()
        for (r in rules) {
            if (!r.check(value)) issues += ValidationIssue(code = r.code, message = r.message)
        }
        return if (issues.isEmpty()) ParseResult.Success(value) else ParseResult.Failure(issues)
    }

    override fun renderJsonSchemaBody(): String = buildString {
        append("\"type\":\"string\"")
        if (minLen != null) append(",\"minLength\":$minLen")
        if (maxLen != null) append(",\"maxLength\":$maxLen")
        if (format != null) append(",\"format\":${jsonString(format)}")
        if (pattern != null) append(",\"pattern\":${jsonString(pattern)}")
        if (allowedValues != null) {
            append(",\"enum\":[")
            append(allowedValues.joinToString(",") { jsonString(it) })
            append("]")
        }
    }

    override fun expectedTypeDescription(): String =
        if (allowedValues != null) "string (one of: ${allowedValues.joinToString()})" else "string"

    override fun decodeJson(
        value: JsonValue,
        options: JsonParseOptions,
        ignoredObjectKey: String?,
    ): ParseResult<String> {
        if (value !is JsonValue.Str) {
            return ParseResult.Failure(
                listOf(
                    ValidationIssue(
                        code = "invalid_type",
                        message =
                            "Expected ${expectedTypeDescription()}, got ${describeJsonValue(value)}",
                    )
                )
            )
        }
        return safeParse(value.value)
    }

    private fun copyWith(
        transform: ((String) -> String)? = null,
        rule: StringRule? = null,
        minLen: Int? = this.minLen,
        maxLen: Int? = this.maxLen,
        format: String? = this.format,
        pattern: String? = this.pattern,
        allowedValues: List<String>? = this.allowedValues,
    ): StringSchema =
        StringSchema(
            transforms = if (transform != null) transforms + transform else transforms,
            rules = if (rule != null) rules + rule else rules,
            minLen = minLen,
            maxLen = maxLen,
            format = format,
            pattern = pattern,
            allowedValues = allowedValues,
        )

    private companion object {
        val EMAIL_REGEX = Regex("^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$")
        val URL_REGEX = Regex("^https?://[^\\s/$.?#].[^\\s]*$", RegexOption.IGNORE_CASE)
        val UUID_REGEX =
            Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
    }
}

internal class NumberRule<N>(
    val code: String,
    val message: String,
    val check: (N) -> Boolean,
)

/** Fluent validation schema for [Int] values. */
public class IntSchema
internal constructor(
    private val rules: List<NumberRule<Int>> = emptyList(),
    private val minimum: Int? = null,
    private val maximum: Int? = null,
) : Schema<Int>() {
    /** Requires value `>= min`. */
    public fun min(min: Int, message: String = "Must be at least $min"): IntSchema =
        IntSchema(
            rules + NumberRule("too_small", message) { it >= min },
            minimum = min,
            maximum = maximum,
        )

    /** Requires value `<= max`. */
    public fun max(max: Int, message: String = "Must be at most $max"): IntSchema =
        IntSchema(
            rules + NumberRule("too_big", message) { it <= max },
            minimum = minimum,
            maximum = max,
        )

    /** Requires value within [range] (inclusive). */
    public fun inRange(
        range: IntRange,
        message: String = "Must be between ${range.first} and ${range.last}",
    ): IntSchema =
        IntSchema(
            rules + NumberRule("out_of_range", message) { it in range },
            minimum = range.first,
            maximum = range.last,
        )

    /** Requires value `> 0`. */
    public fun positive(message: String = "Must be greater than 0"): IntSchema =
        IntSchema(
            rules + NumberRule("too_small", message) { it > 0 },
            minimum = 1,
            maximum = maximum,
        )

    /** Requires value `>= 0`. */
    public fun nonNegative(message: String = "Must be 0 or greater"): IntSchema = min(0, message)

    override fun safeParse(input: Int): ParseResult<Int> {
        val issues =
            rules
                .filterNot { it.check(input) }
                .map { ValidationIssue(code = it.code, message = it.message) }
        return if (issues.isEmpty()) ParseResult.Success(input) else ParseResult.Failure(issues)
    }

    override fun renderJsonSchemaBody(): String = buildString {
        append("\"type\":\"integer\"")
        if (minimum != null) append(",\"minimum\":$minimum")
        if (maximum != null) append(",\"maximum\":$maximum")
    }

    override fun expectedTypeDescription(): String =
        when {
            minimum != null && maximum != null -> "integer ($minimum..$maximum)"
            minimum != null -> "integer (>= $minimum)"
            maximum != null -> "integer (<= $maximum)"
            else -> "integer"
        }

    override fun decodeJson(
        value: JsonValue,
        options: JsonParseOptions,
        ignoredObjectKey: String?,
    ): ParseResult<Int> {
        if (value !is JsonValue.Number) {
            return ParseResult.Failure(
                listOf(
                    ValidationIssue(
                        code = "invalid_type",
                        message = "Expected ${expectedTypeDescription()}, got ${describeJsonValue(value)}",
                    )
                )
            )
        }
        if (!value.isExactInteger()) {
            return ParseResult.Failure(
                listOf(
                    ValidationIssue(
                        code = "invalid_type",
                        message =
                            "Expected integer (whole number), got ${describeJsonValue(value)}",
                    )
                )
            )
        }
        val parsed =
            value.asIntOrNull()
                ?: return ParseResult.Failure(
                    listOf(
                        ValidationIssue(
                            code = "out_of_range",
                            message =
                                "Expected 32-bit integer (${Int.MIN_VALUE}..${Int.MAX_VALUE}), got ${value.raw}",
                        )
                    )
                )
        return safeParse(parsed)
    }
}

/** Fluent validation schema for [Long] values. */
public class LongSchema
internal constructor(
    private val rules: List<NumberRule<Long>> = emptyList(),
    private val minimum: Long? = null,
    private val maximum: Long? = null,
) : Schema<Long>() {
    /** Requires value `>= min`. */
    public fun min(min: Long, message: String = "Must be at least $min"): LongSchema =
        LongSchema(
            rules + NumberRule("too_small", message) { it >= min },
            minimum = min,
            maximum = maximum,
        )

    /** Requires value `<= max`. */
    public fun max(max: Long, message: String = "Must be at most $max"): LongSchema =
        LongSchema(
            rules + NumberRule("too_big", message) { it <= max },
            minimum = minimum,
            maximum = max,
        )

    /** Requires value `> 0`. */
    public fun positive(message: String = "Must be greater than 0"): LongSchema =
        LongSchema(
            rules + NumberRule("too_small", message) { it > 0L },
            minimum = 1L,
            maximum = maximum,
        )

    override fun safeParse(input: Long): ParseResult<Long> {
        val issues =
            rules
                .filterNot { it.check(input) }
                .map { ValidationIssue(code = it.code, message = it.message) }
        return if (issues.isEmpty()) ParseResult.Success(input) else ParseResult.Failure(issues)
    }

    override fun renderJsonSchemaBody(): String = buildString {
        append("\"type\":\"integer\"")
        if (minimum != null) append(",\"minimum\":$minimum")
        if (maximum != null) append(",\"maximum\":$maximum")
    }

    override fun expectedTypeDescription(): String =
        when {
            minimum != null && maximum != null -> "integer ($minimum..$maximum)"
            minimum != null -> "integer (>= $minimum)"
            maximum != null -> "integer (<= $maximum)"
            else -> "integer"
        }

    override fun decodeJson(
        value: JsonValue,
        options: JsonParseOptions,
        ignoredObjectKey: String?,
    ): ParseResult<Long> {
        if (value !is JsonValue.Number) {
            return ParseResult.Failure(
                listOf(
                    ValidationIssue(
                        code = "invalid_type",
                        message = "Expected ${expectedTypeDescription()}, got ${describeJsonValue(value)}",
                    )
                )
            )
        }
        if (!value.isExactInteger()) {
            return ParseResult.Failure(
                listOf(
                    ValidationIssue(
                        code = "invalid_type",
                        message =
                            "Expected integer (whole number), got ${describeJsonValue(value)}",
                    )
                )
            )
        }
        val parsed =
            value.asLongOrNull()
                ?: return ParseResult.Failure(
                    listOf(
                        ValidationIssue(
                            code = "out_of_range",
                            message =
                                "Expected 64-bit integer (${Long.MIN_VALUE}..${Long.MAX_VALUE}), got ${value.raw}",
                        )
                    )
                )
        return safeParse(parsed)
    }
}

/** Fluent validation schema for finite [Double] values. */
public class DoubleSchema
internal constructor(
    private val rules: List<NumberRule<Double>> = emptyList(),
    private val minimum: Double? = null,
    private val maximum: Double? = null,
) : Schema<Double>() {
    /** Requires value `>= min`. */
    public fun min(min: Double, message: String = "Must be at least $min"): DoubleSchema =
        DoubleSchema(
            rules + NumberRule("too_small", message) { it >= min },
            minimum = min,
            maximum = maximum,
        )

    /** Requires value `<= max`. */
    public fun max(max: Double, message: String = "Must be at most $max"): DoubleSchema =
        DoubleSchema(
            rules + NumberRule("too_big", message) { it <= max },
            minimum = minimum,
            maximum = max,
        )

    /** Requires value `> 0.0`. */
    public fun positive(message: String = "Must be greater than 0"): DoubleSchema =
        DoubleSchema(
            rules + NumberRule("too_small", message) { it > 0.0 },
            minimum = minimum,
            maximum = maximum,
        )

    override fun safeParse(input: Double): ParseResult<Double> {
        if (!input.isFinite())
            return ParseResult.Failure(
                listOf(
                    ValidationIssue(code = "invalid_number", message = "Must be a finite number")
                )
            )
        val issues =
            rules
                .filterNot { it.check(input) }
                .map { ValidationIssue(code = it.code, message = it.message) }
        return if (issues.isEmpty()) ParseResult.Success(input) else ParseResult.Failure(issues)
    }

    override fun renderJsonSchemaBody(): String = buildString {
        append("\"type\":\"number\"")
        if (minimum != null) append(",\"minimum\":$minimum")
        if (maximum != null) append(",\"maximum\":$maximum")
    }

    override fun expectedTypeDescription(): String =
        when {
            minimum != null && maximum != null -> "number ($minimum..$maximum)"
            minimum != null -> "number (>= $minimum)"
            maximum != null -> "number (<= $maximum)"
            else -> "number"
        }

    override fun decodeJson(
        value: JsonValue,
        options: JsonParseOptions,
        ignoredObjectKey: String?,
    ): ParseResult<Double> {
        if (value !is JsonValue.Number) {
            return ParseResult.Failure(
                listOf(
                    ValidationIssue(
                        code = "invalid_type",
                        message = "Expected ${expectedTypeDescription()}, got ${describeJsonValue(value)}",
                    )
                )
            )
        }
        val parsed =
            value.asDoubleOrNull()
                ?: return ParseResult.Failure(
                    listOf(
                        ValidationIssue(
                            code = "invalid_number",
                            message = "Expected finite number, got ${value.raw}",
                        )
                    )
                )
        return safeParse(parsed)
    }
}

/** Validation schema for [Boolean] values, optionally requiring `true` (e.g. terms acceptance). */
public class BooleanSchema internal constructor(private val requireTrueMessage: String? = null) :
    Schema<Boolean>() {
    /** Requires the boolean to be `true` (for example, accepting terms of service). */
    public fun mustBeTrue(message: String = "Must be accepted"): BooleanSchema =
        BooleanSchema(message)

    override fun safeParse(input: Boolean): ParseResult<Boolean> {
        val msg = requireTrueMessage
        return if (msg != null && !input) {
            ParseResult.Failure(listOf(ValidationIssue(code = "must_be_true", message = msg)))
        } else {
            ParseResult.Success(input)
        }
    }

    override fun renderJsonSchemaBody(): String = "\"type\":\"boolean\""

    override fun expectedTypeDescription(): String = "boolean"

    override fun decodeJson(
        value: JsonValue,
        options: JsonParseOptions,
        ignoredObjectKey: String?,
    ): ParseResult<Boolean> {
        if (value !is JsonValue.Bool) {
            return ParseResult.Failure(
                listOf(
                    ValidationIssue(
                        code = "invalid_type",
                        message = "Expected boolean, got ${describeJsonValue(value)}",
                    )
                )
            )
        }
        return safeParse(value.value)
    }
}

/** Validation schema for enum values backed by [entries]. */
public class EnumSchema<E : Enum<E>> internal constructor(private val entries: List<E>) :
    Schema<E>() {
    override fun safeParse(input: E): ParseResult<E> = ParseResult.Success(input)

    /** Parses an enum constant by [name] (optionally [ignoreCase]). */
    public fun parseName(name: String, ignoreCase: Boolean = false): ParseResult<E> {
        val hit = entries.firstOrNull { it.name.equals(name, ignoreCase = ignoreCase) }
        return if (hit != null) {
            ParseResult.Success(hit)
        } else {
            ParseResult.Failure(
                listOf(
                    ValidationIssue(
                        code = "invalid_enum",
                        message =
                            "Invalid value '$name'; expected one of: ${entries.joinToString { it.name }}",
                    )
                )
            )
        }
    }

    override fun renderJsonSchemaBody(): String =
        "\"type\":\"string\",\"enum\":[${entries.joinToString(",") { jsonString(it.name) }}]"

    override fun expectedTypeDescription(): String =
        "enum string (one of: ${entries.joinToString { it.name }})"

    override fun decodeJson(
        value: JsonValue,
        options: JsonParseOptions,
        ignoredObjectKey: String?,
    ): ParseResult<E> {
        if (value !is JsonValue.Str) {
            return ParseResult.Failure(
                listOf(
                    ValidationIssue(
                        code = "invalid_type",
                        message =
                            "Expected ${expectedTypeDescription()}, got ${describeJsonValue(value)}",
                    )
                )
            )
        }
        return parseName(value.value)
    }

    override fun encodeSavable(value: E): Any = parse(value).name

    override fun decodeSavable(raw: Any?): E {
        val name =
            raw as? String
                ?: throw SchemaValidationException(
                    listOf(
                        ValidationIssue(
                            code = "invalid_type",
                            message = "Expected enum name String",
                        )
                    )
                )
        return parseName(name).getOrThrow()
    }
}

/** Validation schema for typed [List]s with element-level path reporting (`"[2]"`). */
public class ListSchema<E>
internal constructor(
    private val element: Schema<E>,
    private val minItems: Int? = null,
    private val maxItems: Int? = null,
    private val uniqueKey: ((E) -> Any?)? = null,
    private val uniqueMessage: String = "Duplicate item",
) : Schema<List<E>>() {
    /** Requires at least [count] items. */
    public fun min(count: Int): ListSchema<E> =
        ListSchema(
            element,
            minItems = count,
            maxItems = maxItems,
            uniqueKey = uniqueKey,
            uniqueMessage = uniqueMessage,
        )

    /** Requires at most [count] items. */
    public fun max(count: Int): ListSchema<E> =
        ListSchema(
            element,
            minItems = minItems,
            maxItems = count,
            uniqueKey = uniqueKey,
            uniqueMessage = uniqueMessage,
        )

    /** Requires at least 1 item. */
    public fun nonEmpty(): ListSchema<E> = min(1)

    /** Requires every element's [keyOf] to be unique across the list. */
    public fun unique(
        message: String = "Duplicate item",
        keyOf: (E) -> Any? = { it },
    ): ListSchema<E> =
        ListSchema(
            element,
            minItems = minItems,
            maxItems = maxItems,
            uniqueKey = keyOf,
            uniqueMessage = message,
        )

    override fun safeParse(input: List<E>): ParseResult<List<E>> {
        val issues = ArrayList<ValidationIssue>()
        if (minItems != null && input.size < minItems) {
            issues +=
                ValidationIssue(
                    code = "too_small",
                    message = "Must contain at least $minItems item(s)",
                )
        }
        if (maxItems != null && input.size > maxItems) {
            issues +=
                ValidationIssue(
                    code = "too_big",
                    message = "Must contain at most $maxItems item(s)",
                )
        }
        val normalized = ArrayList<E>(input.size)
        val seenKeys = if (uniqueKey != null) HashSet<Any?>() else null
        for ((idx, item) in input.withIndex()) {
            when (val res = element.safeParse(item)) {
                is ParseResult.Success -> {
                    val v = res.value
                    normalized += v
                    if (
                        seenKeys != null && uniqueKey != null && !seenKeys.add(uniqueKey.invoke(v))
                    ) {
                        issues +=
                            ValidationIssue(
                                path = listOf("[$idx]"),
                                code = "duplicate",
                                message = uniqueMessage,
                            )
                    }
                }
                is ParseResult.Failure -> {
                    for (issue in res.issues) issues += issue.prependPath("[$idx]")
                }
            }
        }
        return if (issues.isEmpty()) ParseResult.Success(normalized)
        else ParseResult.Failure(issues)
    }

    override fun renderJsonSchemaBody(): String = buildString {
        append("\"type\":\"array\",\"items\":{")
        append(element.renderJsonSchemaBody())
        append('}')
        if (minItems != null) append(",\"minItems\":$minItems")
        if (maxItems != null) append(",\"maxItems\":$maxItems")
        if (uniqueKey != null) append(",\"uniqueItems\":true")
    }

    override fun expectedTypeDescription(): String = "array of ${element.expectedTypeDescription()}"

    override fun decodeJson(
        value: JsonValue,
        options: JsonParseOptions,
        ignoredObjectKey: String?,
    ): ParseResult<List<E>> {
        if (value !is JsonValue.Arr) {
            return ParseResult.Failure(
                listOf(
                    ValidationIssue(
                        code = "invalid_type",
                        message = "Expected array, got ${describeJsonValue(value)}",
                    )
                )
            )
        }
        val issues = ArrayList<ValidationIssue>()
        if (minItems != null && value.elements.size < minItems) {
            issues +=
                ValidationIssue(
                    code = "too_small",
                    message =
                        "Must contain at least $minItems item(s) (got ${value.elements.size})",
                )
        }
        if (maxItems != null && value.elements.size > maxItems) {
            issues +=
                ValidationIssue(
                    code = "too_big",
                    message = "Must contain at most $maxItems item(s) (got ${value.elements.size})",
                )
        }
        val normalized = ArrayList<E>(value.elements.size)
        val seenKeys = if (uniqueKey != null) HashSet<Any?>() else null
        for ((idx, rawEl) in value.elements.withIndex()) {
            when (val res = element.decodeJson(rawEl, options)) {
                is ParseResult.Success -> {
                    val v = res.value
                    normalized += v
                    if (
                        seenKeys != null && uniqueKey != null && !seenKeys.add(uniqueKey.invoke(v))
                    ) {
                        issues +=
                            ValidationIssue(
                                path = listOf("[$idx]"),
                                code = "duplicate",
                                message = uniqueMessage,
                            )
                    }
                }
                is ParseResult.Failure -> {
                    for (issue in res.issues) issues += issue.prependPath("[$idx]")
                }
            }
        }
        return if (issues.isEmpty()) ParseResult.Success(normalized)
        else ParseResult.Failure(issues)
    }

    override fun encodeSavable(value: List<E>): Any {
        val valid = parse(value)
        return valid.map { element.encodeSavable(it) }
    }

    override fun decodeSavable(raw: Any?): List<E> {
        val rawList =
            raw as? List<*>
                ?: throw SchemaValidationException(
                    listOf(
                        ValidationIssue(code = "invalid_type", message = "Expected List payload")
                    )
                )
        return parse(rawList.map { element.decodeSavable(it) })
    }
}

/**
 * Validation schema for typed [Map]s with [String] keys, reporting key-level and value-level
 * failures with structured paths keyed by entry name.
 */
public class MapSchema<V>
internal constructor(
    private val value: Schema<V>,
    private val key: Schema<String> = Schemas.string(),
    private val minProps: Int? = null,
    private val maxProps: Int? = null,
) : Schema<Map<String, V>>() {
    /** Requires the map to contain at least [count] entries. */
    public fun minProperties(count: Int): MapSchema<V> {
        require(count >= 0) { "minProperties must be non-negative, was $count" }
        return MapSchema(value, key, minProps = count, maxProps = maxProps)
    }

    /** Requires the map to contain at most [count] entries. */
    public fun maxProperties(count: Int): MapSchema<V> {
        require(count >= 0) { "maxProperties must be non-negative, was $count" }
        return MapSchema(value, key, minProps = minProps, maxProps = count)
    }

    /** Requires the map to contain at least 1 entry. */
    public fun nonEmpty(): MapSchema<V> = minProperties(1)

    override fun safeParse(input: Map<String, V>): ParseResult<Map<String, V>> {
        val issues = ArrayList<ValidationIssue>()
        if (minProps != null && input.size < minProps) {
            issues +=
                ValidationIssue(
                    code = "too_small",
                    message = "Must contain at least $minProps property(ies)",
                )
        }
        if (maxProps != null && input.size > maxProps) {
            issues +=
                ValidationIssue(
                    code = "too_big",
                    message = "Must contain at most $maxProps property(ies)",
                )
        }
        val normalized = LinkedHashMap<String, V>(input.size)
        for ((rawKey, rawVal) in input) {
            val keyRes = key.safeParse(rawKey)
            if (keyRes is ParseResult.Failure) {
                for (issue in keyRes.issues) issues += issue.prependPath(rawKey)
            }
            val valRes = value.safeParse(rawVal)
            if (valRes is ParseResult.Failure) {
                for (issue in valRes.issues) issues += issue.prependPath(rawKey)
            }
            if (keyRes is ParseResult.Success && valRes is ParseResult.Success) {
                val normalizedKey = keyRes.value
                if (normalizedKey in normalized) {
                    issues +=
                        ValidationIssue(
                            path = listOf(normalizedKey),
                            code = "duplicate",
                            message = "Duplicate key '$normalizedKey' after normalization",
                        )
                } else {
                    normalized[normalizedKey] = valRes.value
                }
            }
        }
        return if (issues.isEmpty()) ParseResult.Success(normalized)
        else ParseResult.Failure(issues)
    }

    override fun renderJsonSchemaBody(): String = buildString {
        append("\"type\":\"object\",\"additionalProperties\":{")
        append(value.renderJsonSchemaBody())
        append('}')
        val keyBody = key.renderJsonSchemaBody()
        if (keyBody != "\"type\":\"string\"") {
            append(",\"propertyNames\":{")
            append(keyBody)
            append('}')
        }
        if (minProps != null) append(",\"minProperties\":$minProps")
        if (maxProps != null) append(",\"maxProperties\":$maxProps")
    }

    override fun expectedTypeDescription(): String = "object"

    override fun decodeJson(
        value: JsonValue,
        options: JsonParseOptions,
        ignoredObjectKey: String?,
    ): ParseResult<Map<String, V>> {
        if (value !is JsonValue.Obj) {
            return ParseResult.Failure(
                listOf(
                    ValidationIssue(
                        code = "invalid_type",
                        message = "Expected object, got ${describeJsonValue(value)}",
                    )
                )
            )
        }
        val issues = ArrayList<ValidationIssue>()
        if (minProps != null && value.fields.size < minProps) {
            issues +=
                ValidationIssue(
                    code = "too_small",
                    message =
                        "Must contain at least $minProps property(ies) (got ${value.fields.size})",
                )
        }
        if (maxProps != null && value.fields.size > maxProps) {
            issues +=
                ValidationIssue(
                    code = "too_big",
                    message =
                        "Must contain at most $maxProps property(ies) (got ${value.fields.size})",
                )
        }
        val decoded = LinkedHashMap<String, V>(value.fields.size)
        for ((rawKey, rawVal) in value.fields) {
            val keyRes = key.safeParse(rawKey)
            if (keyRes is ParseResult.Failure) {
                for (issue in keyRes.issues) issues += issue.prependPath(rawKey)
            }
            val valRes = this.value.decodeJson(rawVal, options)
            if (valRes is ParseResult.Failure) {
                for (issue in valRes.issues) issues += issue.prependPath(rawKey)
            }
            if (keyRes is ParseResult.Success && valRes is ParseResult.Success) {
                val normalizedKey = keyRes.value
                if (normalizedKey in decoded) {
                    issues +=
                        ValidationIssue(
                            path = listOf(normalizedKey),
                            code = "duplicate",
                            message = "Duplicate key '$normalizedKey' after normalization",
                        )
                } else {
                    decoded[normalizedKey] = valRes.value
                }
            }
        }
        return if (issues.isEmpty()) ParseResult.Success(decoded) else ParseResult.Failure(issues)
    }

    override fun encodeSavable(value: Map<String, V>): Any {
        val valid = parse(value)
        val out = LinkedHashMap<String, Any?>(valid.size)
        for ((k, v) in valid) {
            out[k] = this.value.encodeSavable(v)
        }
        return out
    }

    override fun decodeSavable(raw: Any?): Map<String, V> {
        val rawMap =
            raw as? Map<*, *>
                ?: throw SchemaValidationException(
                    listOf(ValidationIssue(code = "invalid_type", message = "Expected Map payload"))
                )
        val issues = ArrayList<ValidationIssue>()
        if (minProps != null && rawMap.size < minProps) {
            issues +=
                ValidationIssue(
                    code = "too_small",
                    message = "Must contain at least $minProps property(ies)",
                )
        }
        if (maxProps != null && rawMap.size > maxProps) {
            issues +=
                ValidationIssue(
                    code = "too_big",
                    message = "Must contain at most $maxProps property(ies)",
                )
        }
        val decoded = LinkedHashMap<String, V>(rawMap.size)
        for ((rawKey, rawVal) in rawMap) {
            val k = rawKey as? String
            if (k == null) {
                issues +=
                    ValidationIssue(
                        path = listOf(rawKey.toString()),
                        code = "invalid_type",
                        message = "Expected String map key",
                    )
                continue
            }
            val keyRes = key.safeParse(k)
            if (keyRes is ParseResult.Failure) {
                for (issue in keyRes.issues) issues += issue.prependPath(k)
            }
            val decodedVal =
                try {
                    value.decodeSavable(rawVal)
                } catch (e: SchemaValidationException) {
                    for (issue in e.issues) issues += issue.prependPath(k)
                    continue
                }
            if (keyRes is ParseResult.Success) {
                val normalizedKey = keyRes.value
                if (normalizedKey in decoded) {
                    issues +=
                        ValidationIssue(
                            path = listOf(normalizedKey),
                            code = "duplicate",
                            message = "Duplicate key '$normalizedKey' after normalization",
                        )
                } else {
                    decoded[normalizedKey] = decodedVal
                }
            }
        }
        if (issues.isNotEmpty()) throw SchemaValidationException(issues)
        return decoded
    }
}

private class ObjectFieldSpec<T, F>(
    val name: String,
    val getter: (T) -> F,
    val schema: Schema<F>,
    val required: Boolean,
)

private class ObjectRefinement<T>(
    val fieldPath: List<String>,
    val code: String,
    val message: String,
    val check: (T) -> Boolean,
)

/**
 * Builder for strongly-typed object schemas via [Schemas.objectOf] using refactor-safe Kotlin
 * property references (no reflection, no string-based field lookups).
 */
public class ObjectSchemaBuilder<T> internal constructor() {
    private val fields = ArrayList<ObjectFieldSpec<T, *>>()
    private val refinements = ArrayList<ObjectRefinement<T>>()
    private var constructor: ((Map<String, Any?>) -> T)? = null
    private var allowUnknown: Boolean = false

    /** Registers a field named [name] extracted by [getter] and validated by [schema]. */
    public fun <F> field(
        name: String,
        getter: (T) -> F,
        schema: Schema<F>,
        required: Boolean = true,
    ) {
        fields += ObjectFieldSpec(name, getter, schema, required)
    }

    /**
     * Controls whether unrecognized JSON object keys are ignored during JSON decoding for this
     * object schema (default `false`: strict rejection with a list of allowed fields).
     */
    public fun allowUnknownFields(allow: Boolean = true) {
        allowUnknown = allow
    }

    /** Adds a cross-field refinement attached to [field] (or root if `null`). */
    public fun refine(
        field: String? = null,
        code: String = "custom",
        message: String,
        predicate: (T) -> Boolean,
    ) {
        refinements +=
            ObjectRefinement(
                fieldPath = if (field != null) listOf(field) else emptyList(),
                code = code,
                message = message,
                check = predicate,
            )
    }

    /**
     * Registers a reflection-free [factory] that reconstructs [T] from decoded field values keyed
     * by field name, enabling [Schema.toSaver] and [Schema.safeParseJson] without reflection.
     */
    public fun construct(factory: (Map<String, Any?>) -> T) {
        constructor = factory
    }

    internal fun build(): Schema<T> =
        ObjectSchema(fields.toList(), refinements.toList(), constructor, allowUnknown)
}

private class ObjectSchema<T>(
    private val fields: List<ObjectFieldSpec<T, *>>,
    private val refinements: List<ObjectRefinement<T>>,
    private val constructor: ((Map<String, Any?>) -> T)?,
    private val allowUnknown: Boolean = false,
) : Schema<T>() {
    override fun safeParse(input: T): ParseResult<T> {
        val issues = ArrayList<ValidationIssue>()
        for (spec in fields) {
            validateField(spec, input, issues)
        }
        for (ref in refinements) {
            if (!ref.check(input)) {
                issues +=
                    ValidationIssue(path = ref.fieldPath, code = ref.code, message = ref.message)
            }
        }
        return if (issues.isEmpty()) ParseResult.Success(input) else ParseResult.Failure(issues)
    }

    private fun <F> validateField(
        spec: ObjectFieldSpec<T, F>,
        input: T,
        out: MutableList<ValidationIssue>,
    ) {
        val res = spec.schema.safeParse(spec.getter(input))
        if (res is ParseResult.Failure) {
            for (issue in res.issues) out += issue.prependPath(spec.name)
        }
    }

    override fun renderJsonSchemaBody(): String = buildString {
        append("\"type\":\"object\",\"properties\":{")
        append(
            fields.joinToString(",") { f ->
                "${jsonString(f.name)}:{${f.schema.renderJsonSchemaBody()}}"
            }
        )
        append('}')
        val req = fields.filter { it.required && it.schema.defaultValueOrNull() == null }
        if (req.isNotEmpty()) {
            append(",\"required\":[")
            append(req.joinToString(",") { jsonString(it.name) })
            append(']')
        }
    }

    override fun expectedTypeDescription(): String = "object"

    override fun decodeJson(
        value: JsonValue,
        options: JsonParseOptions,
        ignoredObjectKey: String?,
    ): ParseResult<T> {
        if (value !is JsonValue.Obj) {
            return ParseResult.Failure(
                listOf(
                    ValidationIssue(
                        code = "invalid_type",
                        message = "Expected object, got ${describeJsonValue(value)}",
                    )
                )
            )
        }
        val ctor =
            constructor
                ?: throw IllegalStateException(
                    "ObjectSchema requires construct { ... } to decode JSON without reflection"
                )
        val issues = ArrayList<ValidationIssue>()

        if (!options.allowUnknownFields && !allowUnknown) {
            val known = HashSet<String>(fields.size + 1)
            for (spec in fields) known.add(spec.name)
            if (ignoredObjectKey != null) known.add(ignoredObjectKey)
            for (key in value.fields.keys) {
                if (key !in known) {
                    val allowedMsg =
                        if (fields.isEmpty()) "No fields are allowed on this object"
                        else "Allowed fields: ${fields.joinToString { it.name }}"
                    issues +=
                        ValidationIssue(
                            path = listOf(key),
                            code = "unrecognized_key",
                            message = "Unknown field '$key'. $allowedMsg",
                        )
                }
            }
        }

        val decoded = LinkedHashMap<String, Any?>(fields.size)
        for (spec in fields) {
            decodeField(spec, value, options, decoded, issues)
        }
        if (issues.isNotEmpty()) return ParseResult.Failure(issues)

        val instance = ctor(decoded)
        for (ref in refinements) {
            if (!ref.check(instance)) {
                issues +=
                    ValidationIssue(path = ref.fieldPath, code = ref.code, message = ref.message)
            }
        }
        return if (issues.isEmpty()) ParseResult.Success(instance)
        else ParseResult.Failure(issues)
    }

    private fun <F> decodeField(
        spec: ObjectFieldSpec<T, F>,
        obj: JsonValue.Obj,
        options: JsonParseOptions,
        decoded: MutableMap<String, Any?>,
        issues: MutableList<ValidationIssue>,
    ) {
        val rawVal = obj.fields[spec.name]
        if (rawVal != null) {
            when (val res = spec.schema.decodeJson(rawVal, options)) {
                is ParseResult.Success -> decoded[spec.name] = res.value
                is ParseResult.Failure -> {
                    for (issue in res.issues) issues += issue.prependPath(spec.name)
                }
            }
            return
        }
        val defaultBox = spec.schema.defaultValueOrNull()
        if (defaultBox != null) {
            when (val res = spec.schema.safeParse(defaultBox.value)) {
                is ParseResult.Success -> decoded[spec.name] = res.value
                is ParseResult.Failure -> {
                    for (issue in res.issues) issues += issue.prependPath(spec.name)
                }
            }
            return
        }
        if (!spec.required) {
            if (spec.schema.acceptsNull()) {
                decoded[spec.name] = null
            }
            return
        }
        issues +=
            ValidationIssue(
                path = listOf(spec.name),
                code = "required",
                message =
                    "Missing required field '${spec.name}' (expected ${spec.schema.expectedTypeDescription()})",
            )
    }

    override fun encodeSavable(value: T): Any {
        val valid = parse(value)
        val out = LinkedHashMap<String, Any?>(fields.size)
        for (spec in fields) {
            out[spec.name] = encodeField(spec, valid)
        }
        return out
    }

    private fun <F> encodeField(spec: ObjectFieldSpec<T, F>, value: T): Any? =
        spec.schema.encodeSavable(spec.getter(value))

    override fun decodeSavable(raw: Any?): T {
        val ctor =
            constructor
                ?: throw IllegalStateException(
                    "ObjectSchema requires construct { ... } or toSaver(encode, decode) to restore custom objects without reflection"
                )
        val map =
            raw as? Map<*, *>
                ?: throw SchemaValidationException(
                    listOf(
                        ValidationIssue(
                            code = "invalid_type",
                            message = "Expected Map payload for object schema",
                        )
                    )
                )
        val decoded = LinkedHashMap<String, Any?>(fields.size)
        for (spec in fields) {
            decoded[spec.name] = spec.schema.decodeSavable(map[spec.name])
        }
        return parse(ctor(decoded))
    }
}

private class DiscriminatedUnionSchema<T, K>(
    private val discriminatorName: String,
    private val discriminatorOf: (T) -> K,
    private val branches: Map<K, Schema<out T>>,
) : Schema<T>() {
    override fun safeParse(input: T): ParseResult<T> {
        val key = discriminatorOf(input)
        @Suppress(
            "UNCHECKED_CAST"
        ) // Branch map guarantees schema validates the matching subtype of T.
        val branch =
            branches[key] as? Schema<T>
                ?: return ParseResult.Failure(
                    listOf(
                        ValidationIssue(
                            path = listOf(discriminatorName),
                            code = "invalid_union",
                            message = "Unsupported $discriminatorName '$key'",
                        )
                    )
                )
        return branch.safeParse(input)
    }

    override fun renderJsonSchemaBody(): String = buildString {
        append("\"oneOf\":[")
        append(branches.values.joinToString(",") { "{${it.renderJsonSchemaBody()}}" })
        append(']')
    }

    override fun expectedTypeDescription(): String =
        "object with '$discriminatorName' in [${branches.keys.joinToString { formatUnionKey(it) }}]"

    override fun decodeJson(
        value: JsonValue,
        options: JsonParseOptions,
        ignoredObjectKey: String?,
    ): ParseResult<T> {
        if (value !is JsonValue.Obj) {
            return ParseResult.Failure(
                listOf(
                    ValidationIssue(
                        code = "invalid_type",
                        message = "Expected ${expectedTypeDescription()}, got ${describeJsonValue(value)}",
                    )
                )
            )
        }
        val discVal = value.fields[discriminatorName]
        val allowed = branches.keys.joinToString { formatUnionKey(it) }
        if (discVal == null || discVal is JsonValue.Null) {
            return ParseResult.Failure(
                listOf(
                    ValidationIssue(
                        path = listOf(discriminatorName),
                        code = "required",
                        message =
                            "Missing required discriminator field '$discriminatorName'; expected one of: $allowed",
                    )
                )
            )
        }
        val matched =
            branches.entries.firstOrNull { (k, _) -> matchesUnionKey(k, discVal) }
                ?: return ParseResult.Failure(
                    listOf(
                        ValidationIssue(
                            path = listOf(discriminatorName),
                            code = "invalid_union",
                            message =
                                "Unsupported $discriminatorName ${describeJsonValue(discVal)}; expected one of: $allowed",
                        )
                    )
                )
        @Suppress("UNCHECKED_CAST") // Branch schema produces a subtype of T.
        val branch = matched.value as Schema<T>
        return branch.decodeJson(value, options, ignoredObjectKey = discriminatorName)
    }

    override fun encodeSavable(value: T): Any {
        val valid = parse(value)
        val key = discriminatorOf(valid)
        @Suppress(
            "UNCHECKED_CAST"
        ) // Branch map guarantees schema validates the matching subtype of T.
        val branch =
            branches[key] as? Schema<T>
                ?: throw SchemaValidationException(
                    listOf(
                        ValidationIssue(
                            path = listOf(discriminatorName),
                            code = "invalid_union",
                            message = "Unsupported $discriminatorName '$key'",
                        )
                    )
                )
        return linkedMapOf<String, Any?>(
            discriminatorName to key,
            "value" to branch.encodeSavable(valid),
        )
    }

    override fun decodeSavable(raw: Any?): T {
        val map =
            raw as? Map<*, *>
                ?: throw SchemaValidationException(
                    listOf(
                        ValidationIssue(
                            code = "invalid_type",
                            message = "Expected Map payload for union schema",
                        )
                    )
                )
        val key = map[discriminatorName]
        @Suppress("UNCHECKED_CAST") // Branch lookup matches the stored discriminator key.
        val branch =
            branches[key] as? Schema<T>
                ?: throw SchemaValidationException(
                    listOf(
                        ValidationIssue(
                            path = listOf(discriminatorName),
                            code = "invalid_union",
                            message = "Unsupported $discriminatorName '$key'",
                        )
                    )
                )
        return parse(branch.decodeSavable(map["value"]))
    }
}

/**
 * Entry point for building type-safe Crow validation schemas.
 *
 * ```kotlin
 * val signupSchema = Schemas.objectOf<Signup> {
 *     field("email", Signup::email, Schemas.string().trim().email())
 *     field("age", Signup::age, Schemas.int().inRange(13..120))
 *     refine("confirmPassword", message = "Passwords must match") { it.password == it.confirmPassword }
 * }
 * ```
 */
public object Schemas {
    /** Creates a [StringSchema]. */
    public fun string(): StringSchema = StringSchema()

    /** Creates an [IntSchema]. */
    public fun int(): IntSchema = IntSchema()

    /** Creates a [LongSchema]. */
    public fun long(): LongSchema = LongSchema()

    /** Creates a [DoubleSchema]. */
    public fun double(): DoubleSchema = DoubleSchema()

    /** Creates a [BooleanSchema]. */
    public fun boolean(): BooleanSchema = BooleanSchema()

    /** Creates an [EnumSchema] for enum entries [entries]. */
    public fun <E : Enum<E>> enumOf(entries: List<E>): EnumSchema<E> = EnumSchema(entries)

    /** Creates a [ListSchema] whose elements are validated by [element]. */
    public fun <E> list(element: Schema<E>): ListSchema<E> = ListSchema(element)

    /**
     * Creates a [MapSchema] whose values are validated by [valueSchema] and keys by [keySchema].
     */
    public fun <V> map(
        valueSchema: Schema<V>,
        keySchema: Schema<String> = string(),
    ): MapSchema<V> = MapSchema(value = valueSchema, key = keySchema)

    /**
     * Creates a typed object [Schema] validated field-by-field with optional cross-field
     * refinements.
     */
    public fun <T> objectOf(build: ObjectSchemaBuilder<T>.() -> Unit): Schema<T> =
        ObjectSchemaBuilder<T>().apply(build).build()

    /** Creates a discriminated union [Schema] dispatching by [discriminatorOf] into [branches]. */
    public fun <T, K> discriminatedUnion(
        discriminatorName: String,
        discriminatorOf: (T) -> K,
        branches: Map<K, Schema<out T>>,
    ): Schema<T> = DiscriminatedUnionSchema(discriminatorName, discriminatorOf, branches)

    /** Creates a [Schema] that matches only the exact [String] literal [value]. */
    public fun literal(value: String): Schema<String> =
        LiteralSchema(
            expected = value,
            jsonLiteral = jsonString(value),
            matchJson = { (it as? JsonValue.Str)?.value == value },
        )

    /** Creates a [Schema] that matches only the exact [Int] literal [value]. */
    public fun literal(value: Int): Schema<Int> =
        LiteralSchema(
            expected = value,
            jsonLiteral = value.toString(),
            matchJson = { (it as? JsonValue.Number)?.asIntOrNull() == value },
        )

    /** Creates a [Schema] that matches only the exact [Long] literal [value]. */
    public fun literal(value: Long): Schema<Long> =
        LiteralSchema(
            expected = value,
            jsonLiteral = value.toString(),
            matchJson = { (it as? JsonValue.Number)?.asLongOrNull() == value },
        )

    /** Creates a [Schema] that matches only the exact [Boolean] literal [value]. */
    public fun literal(value: Boolean): Schema<Boolean> =
        LiteralSchema(
            expected = value,
            jsonLiteral = if (value) "true" else "false",
            matchJson = { (it as? JsonValue.Bool)?.value == value },
        )

    /** Creates a [Schema] accepting any valid [JsonValue] without restricting its shape. */
    public fun json(): Schema<JsonValue> = JsonValueSchema

    /** Coerces a trimmed numeric [String] into an [Int] validated by [schema]. */
    public fun coerceInt(
        schema: IntSchema = int(),
        invalidMessage: String = "Must be a whole number",
    ): CoercingSchema<String, Int> =
        CoercingSchema(
            coerce = { raw ->
                val parsed = raw.trim().toIntOrNull()
                if (parsed != null) ParseResult.Success(parsed)
                else
                    ParseResult.Failure(
                        listOf(ValidationIssue(code = "invalid_number", message = invalidMessage))
                    )
            },
            target = schema,
        )

    /** Coerces a trimmed decimal [String] into a [Double] validated by [schema]. */
    public fun coerceDouble(
        schema: DoubleSchema = double(),
        invalidMessage: String = "Must be a valid number",
    ): CoercingSchema<String, Double> =
        CoercingSchema(
            coerce = { raw ->
                val parsed = raw.trim().toDoubleOrNull()
                if (parsed != null && parsed.isFinite()) ParseResult.Success(parsed)
                else
                    ParseResult.Failure(
                        listOf(ValidationIssue(code = "invalid_number", message = invalidMessage))
                    )
            },
            target = schema,
        )
}

private class LiteralSchema<T>(
    private val expected: T,
    private val jsonLiteral: String,
    private val matchJson: (JsonValue) -> Boolean,
) : Schema<T>() {
    override fun safeParse(input: T): ParseResult<T> =
        if (input == expected) {
            ParseResult.Success(input)
        } else {
            ParseResult.Failure(
                listOf(
                    ValidationIssue(
                        code = "invalid_literal",
                        message = "Expected exact value $jsonLiteral, got $input",
                    )
                )
            )
        }

    override fun renderJsonSchemaBody(): String = "\"const\":$jsonLiteral"

    override fun expectedTypeDescription(): String = "literal $jsonLiteral"

    override fun decodeJson(
        value: JsonValue,
        options: JsonParseOptions,
        ignoredObjectKey: String?,
    ): ParseResult<T> =
        if (matchJson(value)) {
            ParseResult.Success(expected)
        } else {
            ParseResult.Failure(
                listOf(
                    ValidationIssue(
                        code = "invalid_literal",
                        message =
                            "Expected exact value $jsonLiteral, got ${describeJsonValue(value)}",
                    )
                )
            )
        }
}

private object JsonValueSchema : Schema<JsonValue>() {
    override fun safeParse(input: JsonValue): ParseResult<JsonValue> = ParseResult.Success(input)

    override fun renderJsonSchemaBody(): String = ""

    override fun expectedTypeDescription(): String = "any JSON value"

    override fun decodeJson(
        value: JsonValue,
        options: JsonParseOptions,
        ignoredObjectKey: String?,
    ): ParseResult<JsonValue> = ParseResult.Success(value)

    override fun encodeSavable(value: JsonValue): Any = value.toJsonString()

    override fun decodeSavable(raw: Any?): JsonValue {
        val text =
            raw as? String
                ?: throw SchemaValidationException(
                    listOf(
                        ValidationIssue(
                            code = "invalid_type",
                            message = "Expected JSON String payload",
                        )
                    )
                )
        return JsonParser.parse(text).getOrThrow()
    }
}

private fun formatUnionKey(key: Any?): String =
    when (key) {
        is String -> jsonString(key)
        is Enum<*> -> jsonString(key.name)
        else -> key.toString()
    }

private fun matchesUnionKey(key: Any?, value: JsonValue): Boolean =
    when (key) {
        is String -> value is JsonValue.Str && value.value == key
        is Enum<*> -> value is JsonValue.Str && value.value == key.name
        is Int -> value is JsonValue.Number && value.asIntOrNull() == key
        is Long -> value is JsonValue.Number && value.asLongOrNull() == key
        is Boolean -> value is JsonValue.Bool && value.value == key
        else -> false
    }

private fun encodeJsonDefault(value: Any?): String? =
    when (value) {
        null -> "null"
        is Boolean -> if (value) "true" else "false"
        is Int -> value.toString()
        is Long -> value.toString()
        is Double -> if (value.isFinite()) value.toString() else null
        is String -> jsonString(value)
        is Enum<*> -> jsonString(value.name)
        is JsonValue -> value.toJsonString()
        else -> null
    }

private fun jsonString(value: String): String = escapeJsonString(value)
