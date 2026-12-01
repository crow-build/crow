package crow.bench.glasslab

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader

/**
 * Shared 400-row scene data for all five Glass Lab flavors (`crow`, `hooshone`, `kyant`, `haze`,
 * `cloudy`). Generates 16 high-contrast procedural artwork bitmaps once so every flavor scrolls the
 * exact same image-and-text scene with zero network variance.
 */
object SceneData {
    const val ROW_COUNT = 400

    data class LabRow(
        val index: Int,
        val title: String,
        val subtitle: String,
        val badge: String,
        val accent: Int,
        val cardTint: Int,
        val artwork: Bitmap,
    )

    private val palette =
        intArrayOf(
            0xFFE63946.toInt(),
            0xFF457B9D.toInt(),
            0xFF2A9D8F.toInt(),
            0xFFE9C46A.toInt(),
            0xFFF4A261.toInt(),
            0xFF8338EC.toInt(),
            0xFF3A86FF.toInt(),
            0xFFFF006E.toInt(),
            0xFF06D6A0.toInt(),
            0xFF118AB2.toInt(),
            0xFFEF476F.toInt(),
            0xFF073B4C.toInt(),
            0xFF9B5DE5.toInt(),
            0xFF00BBF9.toInt(),
            0xFF00F5D4.toInt(),
            0xFFFB5607.toInt(),
        )

    private val titles =
        arrayOf(
            "Pacific Coast Highway",
            "Kyoto Cedar Trail",
            "Reykjavik Harbor",
            "Dolomites Ridge",
            "Big Sur Fog",
            "Lisbon Tramway",
            "Banff Glacier Lake",
            "Santorini Caldera",
        )

    private val bitmaps: Array<Bitmap> by lazy {
        Array(palette.size) { i -> createArtwork(i) }
    }

    val rows: List<LabRow> by lazy {
        List(ROW_COUNT) { i ->
            val accent = palette[i % palette.size]
            val title = "${titles[i % titles.size]} #${i + 1}"
            val subtitle = "High-contrast artwork · row ${i + 1} of $ROW_COUNT"
            val badge = "${(i % 9) + 1}.${(i * 3) % 10}k"
            LabRow(
                index = i,
                title = title,
                subtitle = subtitle,
                badge = badge,
                accent = accent,
                cardTint = if (i % 2 == 0) 0xFFFFFFFF.toInt() else 0xFFF2F4F8.toInt(),
                artwork = bitmaps[i % bitmaps.size],
            )
        }
    }

    private fun createArtwork(seed: Int): Bitmap {
        val size = 128
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        val c1 = palette[seed % palette.size]
        val c2 = palette[(seed + 5) % palette.size]
        val c3 = palette[(seed + 11) % palette.size]
        p.shader =
            LinearGradient(0f, 0f, size.toFloat(), size.toFloat(), c1, c2, Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, size.toFloat(), size.toFloat(), p)
        p.shader = null
        // High-contrast geometric shapes so refraction and blur differences are easy to inspect.
        p.color = c3
        c.drawCircle(size * 0.72f, size * 0.30f, size * 0.28f, p)
        p.color = 0xD9FFFFFF.toInt()
        c.drawCircle(size * 0.28f, size * 0.70f, size * 0.20f, p)
        p.color = 0xCC111318.toInt()
        c.drawRect(size * 0.14f, size * 0.44f, size * 0.86f, size * 0.56f, p)
        return bmp
    }
}
