package crow.symbols

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Verifies the ASM bytecode scanner (`gradle/symbol-fonts.gradle.kts`) over real compiled Kotlin
 * fixture classes: direct uses, aliased imports, `@KeepSymbols` (single, repeatable, file-level,
 * snake_case and Kotlin identifiers), a library `.jar`, a library `.aar` (`classes.jar`),
 * `symbolFonts { keep(...) }`, and exclusion of unused symbols.
 */
class KeepSymbolsTest {
    private fun loadScanned(): Map<String, Set<Int>> {
        val path =
            System.getProperty("crow.symbols.scanResult")
                ?: error("Missing system property crow.symbols.scanResult")
        val file = File(path)
        assertTrue(file.isFile, "Expected scan output at ${file.absolutePath}")
        val result = LinkedHashMap<String, MutableSet<Int>>()
        for (line in file.readLines()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val (style, hex) = trimmed.split(' ')
            result.getOrPut(style) { LinkedHashSet() } += hex.toInt(16)
        }
        return result
    }

    private fun codepoints(): Map<String, Int> {
        val path =
            System.getProperty("crow.symbols.codepoints")
                ?: error("Missing system property crow.symbols.codepoints")
        return File(path)
            .readLines()
            .filter { it.isNotBlank() }
            .associate { line ->
                val (name, hex) = line.trim().split(' ')
                name to hex.toInt(16)
            }
    }

    @Test
    fun scannerFindsDirectAliasedJarAarAndKeptSymbolsAndExcludesUnused() {
        val scanned = loadScanned()
        val cp = codepoints()
        fun hex(name: String): Int = cp[name] ?: error("Unknown codepoint '$name'")

        val expectedRounded =
            setOf(
                hex("home"), // DirectFixture
                hex("10k"), // DirectFixture (digit-prefixed _10k)
                hex("favorite"), // AliasedFixture (as HeartIcon)
                hex("star"), // @KeepSymbols snake_case
                hex("arrow_back_ios_new"), // @KeepSymbols Kotlin identifier
                hex("pets"), // LibraryJarFixture (inside .jar)
                hex("music_note"), // symbolFonts.keep
            )
        val expectedOutlined =
            setOf(
                hex("settings"), // DirectFixture
                hex("dark_mode"), // repeatable @KeepSymbols snake_case
                hex("10k"), // repeatable @KeepSymbols Kotlin identifier
                hex("palette"), // symbolFonts.keep (PascalCase)
            )
        val expectedSharp =
            setOf(
                hex("bolt"), // AliasedFixture (as Lightning)
                hex("cloud"), // LibraryAarFixture (inside .aar -> classes.jar)
                hex("mic"), // @file:KeepSymbols
            )

        assertEquals(expectedRounded, scanned["rounded"], "Rounded symbols mismatch")
        assertEquals(expectedOutlined, scanned["outlined"], "Outlined symbols mismatch")
        assertEquals(expectedSharp, scanned["sharp"], "Sharp symbols mismatch")

        // Unused symbol is explicitly excluded from every style.
        val unused = hex("rocket_launch")
        assertFalse(
            unused in scanned["rounded"].orEmpty(),
            "Unused symbol must not be kept in rounded",
        )
        assertFalse(
            unused in scanned["outlined"].orEmpty(),
            "Unused symbol must not be kept in outlined",
        )
        assertFalse(unused in scanned["sharp"].orEmpty(), "Unused symbol must not be kept in sharp")
    }
}
