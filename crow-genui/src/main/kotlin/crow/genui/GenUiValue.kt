package crow.genui

import crow.schema.JsonValue
import java.math.BigDecimal

/**
 * A value a generated card keeps in its local state: what a `state` line sets, what an input
 * writes, and what `{{/path}}` text and [GenUiExpr] read.
 *
 * Only flat values are allowed (no objects, no nested lists), so a card's state stays small, easy
 * to persist, and easy to show back to the person in a confirmation sheet.
 */
public sealed interface GenUiValue {
    /** The missing value: what an unset path reads as. */
    public data object Null : GenUiValue

    /** A switch, checkbox or other yes/no value. */
    public data class Bool(public val value: Boolean) : GenUiValue

    /** A number, always finite. Whole numbers print without a decimal point. */
    public data class Num(public val value: Double) : GenUiValue {
        init {
            require(value.isFinite()) { "GenUiValue.Num must be finite (got $value)" }
        }
    }

    /** Text, such as a text input's content or a selected option's value. */
    public data class Str(public val value: String) : GenUiValue

    /** The selected values of a multiple-choice group. */
    public data class StrList(public val values: List<String>) : GenUiValue

    /** Whether conditions treat this value as true: set, non-zero and non-empty. */
    public val isTruthy: Boolean
        get() =
            when (this) {
                Null -> false
                is Bool -> value
                is Num -> value != 0.0
                is Str -> value.isNotEmpty()
                is StrList -> values.isNotEmpty()
            }

    /**
     * The text `{{/path}}` shows for this value: numbers without a trailing `.0`, lists joined by
     * `", "`, and nothing for [Null].
     */
    public fun displayText(): String =
        when (this) {
            Null -> ""
            is Bool -> value.toString()
            is Num -> formatNumber(value)
            is Str -> value
            is StrList -> values.joinToString(", ")
        }

    /** This value as JSON, as a snapshot or an action's arguments carry it. */
    public fun toJson(): JsonValue =
        when (this) {
            Null -> JsonValue.Null
            is Bool -> JsonValue.Bool(value)
            is Num -> JsonValue.Number.of(value)
            is Str -> JsonValue.Str(value)
            is StrList -> JsonValue.Arr(values.map { JsonValue.Str(it) })
        }

    public companion object {
        /**
         * Reads a state value from JSON, or returns `null` for a shape state can't hold (an object,
         * a list with a non-string element, or a number too large to be finite).
         */
        public fun fromJson(json: JsonValue): GenUiValue? =
            when (json) {
                JsonValue.Null -> Null
                is JsonValue.Bool -> Bool(json.value)
                is JsonValue.Number -> json.asDoubleOrNull()?.let(::Num)
                is JsonValue.Str -> Str(json.value)
                is JsonValue.Arr -> {
                    val strings = json.elements.map { (it as? JsonValue.Str)?.value ?: return null }
                    StrList(strings)
                }
                is JsonValue.Obj -> null
            }

        private fun formatNumber(value: Double): String {
            if (value == Math.rint(value) && kotlin.math.abs(value) < 1e15) {
                return value.toLong().toString()
            }
            return BigDecimal(value.toString()).stripTrailingZeros().toPlainString()
        }
    }
}
