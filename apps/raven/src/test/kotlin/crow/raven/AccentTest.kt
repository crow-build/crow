package crow.raven

import crow.lens.LensColors
import crow.raven.chrome.resolveAccent
import crow.raven.data.ChatAccent
import kotlin.test.assertEquals
import org.junit.Test

/**
 * The theme color: a picked accent as is, the wallpaper through Lens, Blue when there's no
 * wallpaper color.
 */
class AccentTest {
    @Test
    fun wallpaperFollowsTheSeedAndFallsBackToBlue() {
        val seed = 0xFFFF7A00.toInt()
        assertEquals(LensColors.fromSeed(seed), resolveAccent(ChatAccent.Wallpaper, seed))
        assertEquals(ChatAccent.Blue.color, resolveAccent(ChatAccent.Wallpaper, null))
        assertEquals(
            ChatAccent.Teal.color,
            resolveAccent(ChatAccent.Teal, seed),
            "a picked color ignores the wallpaper",
        )
    }

    @Test
    fun byDefaultEachRavenBringsItsColor() {
        val emerald = 0xFF10B981.toInt()
        assertEquals(emerald, resolveAccent(ChatAccent.Raven, wallpaper = null, raven = emerald))
        assertEquals(ChatAccent.Blue.color, resolveAccent(ChatAccent.Blue, wallpaper = null, raven = emerald))
    }
}
