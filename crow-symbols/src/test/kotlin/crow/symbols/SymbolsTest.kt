package crow.symbols

import crow.symbols.outlined.ArrowBack as OutlinedArrowBack
import crow.symbols.outlined.FormatAlignLeft as OutlinedFormatAlignLeft
import crow.symbols.outlined.Send as OutlinedSend
import crow.symbols.outlined.Settings
import crow.symbols.rounded.ArrowBack
import crow.symbols.rounded.ArrowForward
import crow.symbols.rounded.Check
import crow.symbols.rounded.ChevronRight
import crow.symbols.rounded.ExitToApp
import crow.symbols.rounded.Favorite
import crow.symbols.rounded.FormatAlignLeft
import crow.symbols.rounded.FormatListBulleted
import crow.symbols.rounded.FormatListNumbered
import crow.symbols.rounded.Home
import crow.symbols.rounded.MenuOpen
import crow.symbols.rounded.Redo
import crow.symbols.rounded.Reply
import crow.symbols.rounded.RotateLeft
import crow.symbols.rounded.Search
import crow.symbols.rounded.Send
import crow.symbols.rounded.Star
import crow.symbols.rounded.TrendingUp
import crow.symbols.rounded.Undo
import crow.symbols.rounded.VolumeUp
import crow.symbols.rounded._10k
import crow.symbols.sharp.ArrowForward as SharpArrowForward
import crow.symbols.sharp.Bolt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class SymbolsTest {

    @Test
    fun materialSymbolsResolveWithValidVectorsAndGlyphsAcrossAllTargets() {
        val home = Symbols.Rounded.Home
        val settings = Symbols.Outlined.Settings
        val bolt = Symbols.Sharp.Bolt
        val tenK = Symbols.Rounded._10k
        val favorite = Symbols.Rounded.Favorite
        val star = Symbols.Rounded.Star

        assertEquals("home", home.name)
        assertEquals("settings", settings.name)
        assertEquals("bolt", bolt.name)
        assertEquals("10k", tenK.name)
        assertEquals("favorite", favorite.name)
        assertEquals("star", star.name)

        for (sym in listOf(home, settings, bolt, tenK, favorite, star)) {
            assertEquals(960f, sym.viewportWidth)
            assertEquals(960f, sym.viewportHeight)
            assertTrue(
                sym.layers.isNotEmpty() && sym.layers.first().pathData.isNotBlank(),
                "Symbol ${sym.name} must have vector path data",
            )
        }

        val homeGlyph = assertNotNull(home.glyph)
        assertEquals("crow-symbols/rounded.ttf", homeGlyph.fontAsset)
        assertTrue(homeGlyph.codepoint > 0)

        val settingsGlyph = assertNotNull(settings.glyph)
        assertEquals("crow-symbols/outlined.ttf", settingsGlyph.fontAsset)
        assertTrue(settingsGlyph.codepoint > 0)

        val boltGlyph = assertNotNull(bolt.glyph)
        assertEquals("crow-symbols/sharp.ttf", boltGlyph.fontAsset)
        assertTrue(boltGlyph.codepoint > 0)

        // Generated getters cache their VectorSymbol instance on first access.
        assertSame(home, Symbols.Rounded.Home)
        assertSame(settings, Symbols.Outlined.Settings)
        assertSame(bolt, Symbols.Sharp.Bolt)
    }

    @Test
    fun directionalSymbolsSetAutoMirroredAndNonDirectionalStayFalse() {
        val mirrored =
            listOf(
                Symbols.Rounded.ArrowBack,
                Symbols.Rounded.ArrowForward,
                Symbols.Rounded.ChevronRight,
                Symbols.Rounded.Send,
                Symbols.Rounded.Reply,
                Symbols.Rounded.Undo,
                Symbols.Rounded.Redo,
                Symbols.Rounded.FormatListBulleted,
                Symbols.Rounded.VolumeUp,
                Symbols.Rounded.ExitToApp,
                Symbols.Rounded.TrendingUp,
                Symbols.Rounded.MenuOpen,
                Symbols.Outlined.OutlinedArrowBack,
                Symbols.Outlined.OutlinedSend,
                Symbols.Sharp.SharpArrowForward,
            )
        for (sym in mirrored) {
            assertTrue(
                sym.autoMirrored,
                "Expected directional symbol '${sym.name}' to have autoMirrored=true",
            )
        }

        val fixed =
            listOf(
                Symbols.Rounded.Home,
                Symbols.Outlined.Settings,
                Symbols.Rounded.Search,
                Symbols.Rounded.Check,
                Symbols.Rounded.FormatAlignLeft,
                Symbols.Outlined.OutlinedFormatAlignLeft,
                Symbols.Rounded.FormatListNumbered,
                Symbols.Rounded.RotateLeft,
                Symbols.Sharp.Bolt,
            )
        for (sym in fixed) {
            assertFalse(
                sym.autoMirrored,
                "Expected non-directional/physical symbol '${sym.name}' to have autoMirrored=false",
            )
        }
    }
}
