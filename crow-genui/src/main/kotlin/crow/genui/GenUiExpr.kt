package crow.genui

import crow.schema.JsonValue
import crow.schema.ParseResult
import crow.schema.ValidationIssue

/**
 * A condition over a card's state, used for a node's `visible` and a button's `disabled`.
 *
 * Deliberately tiny and declarative: no code runs, no functions are called, and an expression is at
 * most [MAX_DEPTH] operators deep with at most [MAX_CLAUSES] state checks, so evaluating one is
 * always cheap. The JSON forms are `true`/`false`, `{"$truthy":"/path"}`,
 * `{"$eq":["/path",value]}`, `{"$neq":["/path",value]}`, `{"$not":expr}`, `{"$and":[...]}` and
 * `{"$or":[...]}`.
 */
public sealed interface GenUiExpr {
    /** A fixed answer. */
    public data class Const(public val value: Boolean) : GenUiExpr

    /** True when the value at [path] is set, non-zero and non-empty ([GenUiValue.isTruthy]). */
    public data class Truthy(public val path: String) : GenUiExpr

    /** True when the value at [path] equals [value] (no type coercion: `"1"` is not `1`). */
    public data class Eq(public val path: String, public val value: GenUiValue) : GenUiExpr

    /** True when the value at [path] differs from [value]. */
    public data class Neq(public val path: String, public val value: GenUiValue) : GenUiExpr

    /** True when [expr] is false. */
    public data class Not(public val expr: GenUiExpr) : GenUiExpr

    /** True when every one of [all] is true. */
    public data class And(public val all: List<GenUiExpr>) : GenUiExpr

    /** True when any one of [any] is true. */
    public data class Or(public val any: List<GenUiExpr>) : GenUiExpr

    /**
     * Evaluates this expression, reading state through [read]. Inside a reactive scope, [read] is
     * what makes the result track exactly the paths it checked.
     */
    public fun evaluate(read: (path: String) -> GenUiValue): Boolean =
        when (this) {
            is Const -> value
            is Truthy -> read(path).isTruthy
            is Eq -> read(path) == value
            is Neq -> read(path) != value
            is Not -> !expr.evaluate(read)
            is And -> all.all { it.evaluate(read) }
            is Or -> any.any { it.evaluate(read) }
        }

    /** This expression in its JSON form. */
    public fun toJson(): JsonValue =
        when (this) {
            is Const -> JsonValue.Bool(value)
            is Truthy -> obj("\$truthy" to JsonValue.Str(path))
            is Eq -> obj("\$eq" to JsonValue.Arr(listOf(JsonValue.Str(path), value.toJson())))
            is Neq -> obj("\$neq" to JsonValue.Arr(listOf(JsonValue.Str(path), value.toJson())))
            is Not -> obj("\$not" to expr.toJson())
            is And -> obj("\$and" to JsonValue.Arr(all.map { it.toJson() }))
            is Or -> obj("\$or" to JsonValue.Arr(any.map { it.toJson() }))
        }

    public companion object {
        /** The most operators one expression may nest (`$and` → `$not` → `$eq` is 3). */
        public const val MAX_DEPTH: Int = 3

        /** The most state checks (`$truthy`, `$eq`, `$neq`) one expression may make. */
        public const val MAX_CLAUSES: Int = 8

        /** Reads an expression from its JSON form, rejecting anything outside the closed set. */
        public fun fromJson(json: JsonValue): ParseResult<GenUiExpr> {
            val counter = intArrayOf(0)
            return try {
                ParseResult.Success(read(json, depth = 1, clauses = counter))
            } catch (e: ExprException) {
                ParseResult.Failure(
                    listOf(ValidationIssue(code = "invalid_expr", message = e.message.orEmpty()))
                )
            }
        }

        private class ExprException(message: String) : Exception(message)

        private fun read(json: JsonValue, depth: Int, clauses: IntArray): GenUiExpr {
            if (json is JsonValue.Bool) return Const(json.value)
            if (depth > MAX_DEPTH) throw ExprException("Conditions nest at most $MAX_DEPTH deep")
            val fields = (json as? JsonValue.Obj)?.fields
            if (fields == null || fields.size != 1) {
                throw ExprException("A condition is true, false, or an object with one operator")
            }
            val (op, arg) = fields.entries.first()
            return when (op) {
                "\$truthy" -> Truthy(clause(clauses, statePath(arg)))
                "\$eq",
                "\$neq" -> {
                    val pair = (arg as? JsonValue.Arr)?.elements
                    if (pair == null || pair.size != 2)
                        throw ExprException("$op takes [\"/path\", value]")
                    val path = clause(clauses, statePath(pair[0]))
                    val value =
                        GenUiValue.fromJson(pair[1])
                            ?: throw ExprException("$op compares with a flat value")
                    if (op == "\$eq") Eq(path, value) else Neq(path, value)
                }
                "\$not" -> Not(read(arg, depth + 1, clauses))
                "\$and",
                "\$or" -> {
                    val items = (arg as? JsonValue.Arr)?.elements
                    if (items.isNullOrEmpty()) throw ExprException("$op takes a non-empty list")
                    val parts = items.map { read(it, depth + 1, clauses) }
                    if (op == "\$and") And(parts) else Or(parts)
                }
                else -> throw ExprException("Unknown condition operator '$op'")
            }
        }

        private fun statePath(json: JsonValue): String {
            val path = (json as? JsonValue.Str)?.value
            if (path == null || !GenUiPaths.isValid(path)) {
                throw ExprException("Expected a state path like \"/budget\"")
            }
            return path
        }

        private fun clause(counter: IntArray, path: String): String {
            counter[0]++
            if (counter[0] > MAX_CLAUSES)
                throw ExprException("A condition checks at most $MAX_CLAUSES values")
            return path
        }

        private fun obj(vararg fields: Pair<String, JsonValue>): JsonValue.Obj =
            JsonValue.Obj(linkedMapOf(*fields))
    }
}

/** The shape of a state path: `/` then one to three `[a-zA-Z0-9_-]` segments, like `/trip/day`. */
public object GenUiPaths {
    private val PATH = Regex("^/[a-zA-Z0-9_-]{1,40}(/[a-zA-Z0-9_-]{1,40}){0,2}$")

    /** Whether [path] is a valid state path. */
    public fun isValid(path: String): Boolean = path.length <= 124 && PATH.matches(path)
}
