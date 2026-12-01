package crow.ui.node

import android.graphics.Typeface
import androidx.test.core.app.ApplicationProvider
import crow.ui.SymbolGlyph
import java.io.File
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * `symbol-fonts/outlined-subset.ttf` (not under `fonts/`: Robolectric loads system fonts from that
 * classpath folder) is the Outlined Material Symbols font as Crow's build subsets it for
 * benchmarks/e1 (six symbols kept, home among them; every other glyph id kept but emptied).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SymbolSubsetTest {

    @Test
    fun aSymbolTheSubsetterEmptiedHasNoOutlineSoItsVectorIsDrawn() {
        val bytes =
            requireNotNull(
                    javaClass.classLoader?.getResourceAsStream("symbol-fonts/outlined-subset.ttf")
                ) {
                    "missing test font"
                }
                .use { it.readBytes() }
        val file =
            File.createTempFile("outlined-subset", ".ttf").apply {
                writeBytes(bytes)
                deleteOnExit()
            }
        val face = Typeface.createFromFile(file)
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        assertTrue(
            SymbolFonts.hasOutline(context, face, SymbolGlyph("test/outlined.ttf", 0xe9b2), "home"),
            "kept",
        )
        assertFalse(
            SymbolFonts.hasOutline(
                context,
                face,
                SymbolGlyph("test/outlined.ttf", 0xe781),
                "zoom_in",
            ),
            "emptied by the subsetter",
        )
    }
}
