package crow.runtime

/**
 * Where each replaceable literal of a `$hotBody` function sits in its source file, written by the
 * compiler plugin in dev mode (`hotReload=true`) for the dev daemon. One entry per literal,
 * `<ordinal>:<source offset>:<kind>:<value>`, with the kinds `i` (Int), `l` (Long), `f` (Float),
 * `d` (Double), `b` (Boolean), `c` (Char, as its code) and `s` (String, as `<length>:<hashCode>`).
 *
 * Kept in class files only: the app never reads it, and the daemon ignores it when it compares two
 * versions of a class, since every edit moves the offsets behind it.
 *
 * @property source SHA-256 of the source file's text (UTF-8, in hex): the only text the offsets are
 *   good for.
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.BINARY)
public annotation class HotLiteralTable(
    public val source: String,
    public val entries: Array<String>,
)

/**
 * A new value for one literal of a running component.
 *
 * @property ordinal The literal's number in the component's [HotLiteralTable].
 * @property compiled The value the running code was compiled with. A literal takes [value] only when
 *   it really was compiled with this one, so an app running other code than the daemon thinks (say,
 *   one relaunched from its installed build) never puts a value in the wrong place.
 * @property value The value to use instead, of the same type.
 */
public data class HotLiteral(
    public val ordinal: Int,
    public val compiled: Any,
    public val value: Any,
)

/**
 * The literals of hot-reloadable components, replaceable while the app runs.
 *
 * In dev mode the compiler plugin turns each literal in a `@Ui` component's body into a call here,
 * passing the literal itself as `compiled`. Until [HotRegistry.applyLiterals] replaces it, that is
 * what comes back. An edit that only changes literals therefore needs no compile and no new code on
 * the device: the daemon sends the new values and the component remounts with its state kept.
 *
 * Release builds never call this. The idea is Jetpack Compose's Live Literals.
 */
public object HotLiterals {
    /**
     * Replaced literals by component key; an immutable map swapped whole, because a literal in a
     * background lambda reads it off the main thread. `null` when nothing is replaced, which keeps
     * the usual read to one field load.
     */
    @Volatile private var overrides: Map<String, Map<Int, HotLiteral>>? = null

    /** Set when a literal wasn't compiled with the value its override was made for. */
    @Volatile internal var mismatch: String? = null

    /** The Int literal [ordinal] of component [key], compiled as [compiled]. */
    @JvmStatic
    public fun int(key: String, ordinal: Int, compiled: Int): Int =
        if (overrides == null) compiled else replaced(key, ordinal, compiled) as Int

    /** The Long literal [ordinal] of component [key], compiled as [compiled]. */
    @JvmStatic
    public fun long(key: String, ordinal: Int, compiled: Long): Long =
        if (overrides == null) compiled else replaced(key, ordinal, compiled) as Long

    /** The Float literal [ordinal] of component [key], compiled as [compiled]. */
    @JvmStatic
    public fun float(key: String, ordinal: Int, compiled: Float): Float =
        if (overrides == null) compiled else replaced(key, ordinal, compiled) as Float

    /** The Double literal [ordinal] of component [key], compiled as [compiled]. */
    @JvmStatic
    public fun double(key: String, ordinal: Int, compiled: Double): Double =
        if (overrides == null) compiled else replaced(key, ordinal, compiled) as Double

    /** The Boolean literal [ordinal] of component [key], compiled as [compiled]. */
    @JvmStatic
    public fun boolean(key: String, ordinal: Int, compiled: Boolean): Boolean =
        if (overrides == null) compiled else replaced(key, ordinal, compiled) as Boolean

    /** The Char literal [ordinal] of component [key], compiled as [compiled]. */
    @JvmStatic
    public fun char(key: String, ordinal: Int, compiled: Char): Char =
        if (overrides == null) compiled else replaced(key, ordinal, compiled) as Char

    /** The String literal [ordinal] of component [key], compiled as [compiled]. */
    @JvmStatic
    public fun string(key: String, ordinal: Int, compiled: String): String =
        if (overrides == null) compiled else replaced(key, ordinal, compiled) as String

    /** The replacement for a literal, always of [compiled]'s own type (see [replace]). */
    private fun replaced(key: String, ordinal: Int, compiled: Any): Any {
        val literal = overrides?.get(key)?.get(ordinal) ?: return compiled
        if (literal.compiled != compiled) {
            mismatch = "$key#$ordinal was compiled as $compiled, not ${literal.compiled}"
            return compiled
        }
        return literal.value
    }

    /** The replaced literals of [key]; empty when it runs as compiled. */
    internal fun of(key: String): Map<Int, HotLiteral> = overrides?.get(key).orEmpty()

    /** Makes [literals] all the replaced literals of their components (none, for an empty list). */
    internal fun replace(literals: Map<String, Map<Int, HotLiteral>>) {
        for (replacement in literals.values) {
            for (literal in replacement.values) {
                // What lets the typed readers above cast: equal `compiled` values share a class.
                require(literal.value.javaClass == literal.compiled.javaClass) {
                    "Literal ${literal.ordinal} is a ${literal.compiled.javaClass.simpleName}, " +
                        "not a ${literal.value.javaClass.simpleName}"
                }
            }
        }
        val next = overrides.orEmpty() + literals
        overrides = next.filterValues { it.isNotEmpty() }.ifEmpty { null }
    }

    internal fun reset() {
        overrides = null
        mismatch = null
    }
}
