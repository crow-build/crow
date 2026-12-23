package crow.live

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class LiteralEditsTest {
    private val dir = Files.createTempDirectory("crow-literals-").toFile()
    private val compiler = WarmK2Compiler.fromCurrentProcess()

    @AfterTest
    fun tearDown() {
        dir.deleteRecursively()
    }

    /** The literal tables of [text] compiled as `App.kt`, or `null` if it doesn't compile. */
    private fun tablesOf(text: String): Map<String, LiteralTable>? {
        val file = File(dir, "App.kt").apply { writeText(text) }
        val res = compiler.compile("literals", listOf(file), hotReload = true)
        if (res !is CompileResult.Success) return null
        return res.classes.values
            .map { BytecodeDiffer.inspect(it).literalTables }
            .fold(emptyMap()) { all, more -> all + more }
    }

    private fun home(body: String) =
        "package demo\nimport crow.runtime.*\n\nval out = ArrayList<Any?>()\n" +
            "fun number(n: Long) = n\n@Ui\nfun Home() {\n    val x = 7\n    $body\n}\n"

    private fun recorded(value: Any): String =
        when (value) {
            is String -> "${value.length}:${value.hashCode()}"
            is Char -> value.code.toString()
            else -> value.toString()
        }

    private val q = "\"\"\""

    /** Edits that only change a literal's value: planned, and to what the compiler makes of it. */
    private val valueEdits =
        listOf(
            "out += 1" to "out += 2",
            "out += 0xFF" to "out += 0b1010_1010",
            "out += -8" to "out += -12",
            "out += - 8" to "out += - 9",
            "out += x - 8" to "out += x - 9",
            "out += x - -8" to "out += x - -9",
            "out += 1_000" to "out += 2_000_000",
            "out += 2147483647" to "out += 0",
            "out += 5L" to "out += 6L",
            "out += -5L" to "out += -6000000000L",
            "out += number(5)" to "out += number(6)",
            "out += 0xFF112233" to "out += 0xCC445566",
            "out += 1.5f" to "out += 2f",
            "out += -1.5f" to "out += -.25F",
            "out += 1e3f" to "out += 1e-3f",
            "out += .5" to "out += 12.75e2",
            "out += 0.0" to "out += 1_0.5",
            "out += true" to "out += false",
            "out += !true" to "out += !false",
            "out += 'a'" to "out += '\\n'",
            "out += '\\u0041'" to "out += '\\''",
            "out += \"a\"" to "out += \"longer text\"",
            "out += \"\"" to "out += \"x\"",
            "out += \"x\"" to "out += \"\"",
            "out += \"a\\tb\"" to "out += \"\\\"quoted\\\" \\\\ \\\$x \\u00e9\"",
            "out += \"n: \$x!\"" to "out += \"count: \$x\\n?\"",
            "out += \"\${x + 1} a \${\"in \$x\"} b\"" to "out += \"\${x + 2} c \${\"out \$x\"} d\"",
            "out += $q raw \\n $q" to "out += $q\n  other \"text\" \\t\n$q",
            "out += $q raw \$x end$q" to "out += $q two\n lines \$x fin$q",
            "out += if (x > 3) \"big\" else \"small\"" to "out += if (x > 4) \"huge\" else \"tiny\"",
            "out += when (x) { 1 -> 'a'; else -> 'b' }" to
                "out += when (x) { 2 -> 'c'; else -> 'd' }",
            "out.addAll(listOf(1, 1, 1))" to "out.addAll(listOf(1, 2, 1))",
        )

    @Test
    fun plannedValuesAreTheOnesTheCompilerWouldCompileIn() {
        for ((before, after) in valueEdits) {
            val old = home(before)
            val new = home(after)
            val oldTables = assertNotNull(tablesOf(old), before)
            val newTables = assertNotNull(tablesOf(new), after)
            val plan = assertNotNull(LiteralEdits.plan(old, new, oldTables), "$before -> $after")

            // The old table with the planned values put in has to read like the new one.
            val key = oldTables.keys.single()
            fun byOrdinal(table: LiteralTable) =
                table.entries.associate { line ->
                    val (ordinal, _, kind, value) = line.split(':', limit = 4)
                    ordinal.toInt() to "$kind:$value"
                }
            val planned = byOrdinal(oldTables.getValue(key)).toMutableMap()
            for (literal in plan.getValue(key)) {
                val kind = planned.getValue(literal.ordinal).first()
                assertEquals("$kind:${recorded(literal.compiled)}", planned[literal.ordinal], before)
                planned[literal.ordinal] = "$kind:${recorded(literal.value)}"
            }
            assertEquals(byOrdinal(newTables.getValue(key)), planned, "$before -> $after")
        }
    }

    /** Edits that change more than a value, or a value the compiler reads itself. */
    private val otherEdits =
        listOf(
            "out += 1" to "out += 1L",
            "out += 1" to "out += 1.0",
            "out += 1" to "out += -1",
            "out += 1" to "out += 5000000000",
            "out += 5000000000" to "out += 5",
            "out += 1.5" to "out += 1.5f",
            "out += 1f" to "out += 1e99f",
            "out += 1" to "out += 01",
            "out += 1u" to "out += 2u",
            "val b: Byte = 1" to "val b: Byte = 2",
            "out += 1" to "out += x",
            "out += 1" to "out += 1 + 1",
            "out += \"a\"" to "out += $q" + "a$q",
            "out += \"a\"" to "out += \"a\$x\"",
            "out += \"a\$x\"" to "out += \"\$x\"",
            "out += \"a\"" to "out += \"\\q\"",
            "out += \"a\"" to "out += \"b",
            "out += \"a\" + \"b\"" to "out += \"a\" + \"c\"",
            "out += \"a\" + \"b\"" to "out += \"c\" + \"b\"",
            "out += 'a'" to "out += 'ab'",
            "while (true) break" to "while (false) break",
            "out += x\n    -1" to "out += x -1",
            "out += 1" to "out += 1; out += 2",
        )

    @Test
    fun everythingElseIsLeftToTheCompiler() {
        for ((before, after) in otherEdits) {
            val old = home(before)
            val tables = assertNotNull(tablesOf(old), before)
            assertNull(LiteralEdits.plan(old, home(after), tables), "$before -> $after")
        }
    }

    @Test
    fun literalsOutsideComponentsAreLeftToTheCompiler() {
        fun source(default: Int, limit: Int, plain: Int) =
            "package demo\nimport crow.runtime.*\nconst val LIMIT = $limit\nfun plain() = $plain\n" +
                "@Ui\nfun Home(n: Int = $default) { val a = 1 }\n"
        val old = source(1, 2, 3)
        val tables = assertNotNull(tablesOf(old))
        assertNull(LiteralEdits.plan(old, source(9, 2, 3), tables))
        assertNull(LiteralEdits.plan(old, source(1, 9, 3), tables))
        assertNull(LiteralEdits.plan(old, source(1, 2, 9), tables))
    }

    @Test
    fun commentsWhitespaceAndLineEndsDontCount() {
        val old = home("out += 1")
        val tables = assertNotNull(tablesOf(old))
        val moved = "// New header\n\n" + old.replace("out += 1", "out  +=  /* one */ 1 // end")
        assertEquals(emptyMap(), LiteralEdits.plan(old, moved, tables))
        val plan = LiteralEdits.plan(old, moved.replace(" 1 //", " 2 //"), tables)
        assertEquals(2, plan?.values?.single()?.single()?.value)

        // Windows line ends and a byte order mark: the compiler's offsets don't count them.
        val windows = "\uFEFF" + old.replace("\n", "\r\n")
        val windowsTables = assertNotNull(tablesOf(windows))
        val edited = LiteralEdits.plan(windows, windows.replace("+= 1", "+= 3"), windowsTables)
        assertEquals(3, edited?.values?.single()?.single()?.value)
    }

    @Test
    fun movedLiteralsLeaveAClassUnchanged() {
        fun inspect(text: String): ClassBytecodeInfo {
            val file = File(dir, "App.kt").apply { writeText(text) }
            val res = compiler.compile("moved", listOf(file), hotReload = true)
            return BytecodeDiffer.inspect((res as CompileResult.Success).classes.getValue("demo.AppKt"))
        }
        val before = inspect(home("out += 1"))
        val after = inspect("// Header\n" + home("out += 1"))
        assertNotEquals(before.literalTables, after.literalTables)
        assertEquals(before.normalizedHash, after.normalizedHash)
        assertEquals(before.methodHashes, after.methodHashes)
    }

    @Test
    fun aTextTheClassesWerentCompiledFromIsNeverTrusted() {
        val built = home("out += 1")
        val tables = assertNotNull(tablesOf(built))
        // Edited after the build, below the literal, so every offset still looks right.
        val stale = built + "fun added() = 2\n"
        assertNull(LiteralEdits.plan(stale, stale.replace("+= 1", "+= 3"), tables))
        assertNull(LiteralEdits.plan(stale, stale, tables))
    }
}
