package crow.codegen.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Verifies Item 4 of Crow 0.1.1: unknown `symbols.keep` entries warn with the entry name and the
 * closest real Material Symbol names.
 */
class SymbolKeepCheckerTest {

    @Test
    fun validSnakeCasePascalCaseAndStylePrefixedEntriesProduceNoWarnings() {
        val warnings =
            SymbolKeepChecker.check(
                listOf(
                    "home",
                    "music_note",
                    "10k",
                    "Home",
                    "MusicNote",
                    "_10k",
                    "rounded:home",
                    "outlined:MusicNote",
                    "sharp:10k",
                    "ROUNDED:star",
                )
            )
        assertEquals(emptyList(), warnings, "Valid Material Symbols should produce no warnings")
    }

    @Test
    fun autoAwesomeWarnsNamingEntryAndClosestRealMaterialSymbols() {
        val warnings = SymbolKeepChecker.check(listOf("auto_awesome"))
        assertEquals(1, warnings.size)
        val w = warnings.single()
        assertEquals(0, w.index)
        assertEquals("auto_awesome", w.entry)
        assertTrue(
            "auto_awesome_mosaic" in w.suggestions && "auto_awesome_motion" in w.suggestions,
            "Expected auto_awesome_mosaic and auto_awesome_motion in suggestions, got: ${w.suggestions}",
        )
        assertTrue("auto_awesome" in w.message, "Message must name entry: ${w.message}")
        assertTrue(
            "auto_awesome_mosaic" in w.message && "auto_awesome_motion" in w.message,
            "Message must include closest real names: ${w.message}",
        )
    }

    @Test
    fun typosAndPrefixedUnknownSymbolsSuggestClosestRealNames() {
        val warnings =
            SymbolKeepChecker.check(
                listOf("favroite", "rounded:setings", "round:home", "zzz_nonexistent_glyph_xyz")
            )
        assertEquals(4, warnings.size)

        val fav = warnings[0]
        assertEquals("favroite", fav.entry)
        assertTrue(
            "favorite" in fav.suggestions,
            "Expected 'favorite' for 'favroite', got: ${fav.suggestions}",
        )

        val setings = warnings[1]
        assertEquals("rounded:setings", setings.entry)
        assertTrue(
            "rounded:settings" in setings.suggestions,
            "Expected 'rounded:settings' for 'rounded:setings', got: ${setings.suggestions}",
        )

        val badStyle = warnings[2]
        assertEquals("round:home", badStyle.entry)
        assertTrue(
            "rounded:home" in badStyle.suggestions,
            "Expected 'rounded:home' for 'round:home', got: ${badStyle.suggestions}",
        )

        val bogus = warnings[3]
        assertEquals("zzz_nonexistent_glyph_xyz", bogus.entry)
        assertTrue("zzz_nonexistent_glyph_xyz" in bogus.message)
    }

    @Test
    fun damerauLevenshteinCountsAdjacentTranspositionAsOne() {
        assertEquals(0, SymbolKeepChecker.damerauLevenshtein("favorite", "favorite"))
        assertEquals(1, SymbolKeepChecker.damerauLevenshtein("favroite", "favorite"))
        assertEquals(1, SymbolKeepChecker.damerauLevenshtein("setings", "settings"))
        assertEquals(1, SymbolKeepChecker.damerauLevenshtein("hmoe", "home"))
    }
}
