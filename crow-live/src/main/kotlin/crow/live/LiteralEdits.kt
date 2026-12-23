package crow.live

import crow.runtime.HotLiteral

/**
 * Turns an edit that only changes literals into new values for the running app, so it needs no
 * compile (`crow.runtime.HotLiterals`).
 *
 * Every step has to be certain, because nothing type-checks the result: the old text has to be the
 * very one the classes were compiled from, a literal qualifies only if they list it at that exact
 * place with that exact value, and its new text has to be a literal of the same type. Anything else is `null`, and the edit goes through the compiler.
 */
internal object LiteralEdits {
    /** A literal the compiler made replaceable: one `HotLiteralTable` entry of component [key]. */
    private class Entry(val key: String, val ordinal: Int, val kind: Char, val value: String)

    /**
     * The literals of [edited] that differ from [compiled], by component key. [tables] are the
     * literal tables of the app's classes for that file. Empty when the code is the same; `null`
     * when the edit needs a compile, or the classes came from another text than [compiled].
     */
    fun plan(
        compiled: String,
        edited: String,
        tables: Map<String, LiteralTable>,
    ): Map<String, List<HotLiteral>>? {
        val source = sha256Hex(compiled.encodeToByteArray())
        if (tables.isEmpty() || tables.values.any { it.source != source }) return null
        val changes = LiteralSource(compiled).changesTo(LiteralSource(edited)) ?: return null
        if (changes.isEmpty()) return emptyMap()
        val entries = HashMap<Int, Entry>()
        for ((key, table) in tables) {
            for (line in table.entries) {
                val (ordinal, offset, kind, value) = line.split(':', limit = 4)
                entries[offset.toInt()] = Entry(key, ordinal.toInt(), kind.single(), value)
            }
        }
        val out = LinkedHashMap<String, MutableList<HotLiteral>>()
        for ((before, after) in changes) {
            val folded = before.offset !in entries
            val entry = entries[if (folded) before.minusOffset else before.offset] ?: return null
            val old = LiteralSource.valueOf(before.text, before.shape, entry.kind, folded)
            val new = LiteralSource.valueOf(after.text, after.shape, entry.kind, folded)
            if (old == null || new == null || recorded(old) != entry.value) return null
            if (entry.kind == 'l' && !LiteralSource.sameNumberType(before.text, after.text)) {
                return null
            }
            // `5` and `0x5`, or an escape written another way: nothing to send.
            if (old == new) continue
            out.getOrPut(entry.key) { ArrayList() } += HotLiteral(entry.ordinal, old, new)
        }
        return out
    }

    /** [value] as the compiler writes it in a `HotLiteralTable` entry. */
    private fun recorded(value: Any): String =
        when (value) {
            is String -> "${value.length}:${value.hashCode()}"
            is Char -> value.code.toString()
            else -> value.toString()
        }
}
