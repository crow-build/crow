package crow.raven

import crow.raven.data.ImageSize
import crow.raven.data.MediaItem
import crow.raven.data.aspectRatio
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Image sizes come from the file's header: a provider's numbers can be missing or wrong. */
class ImageSizeTest {
    private val dir: File = Files.createTempDirectory("image-size").toFile()

    @AfterTest
    fun cleanUp() {
        dir.deleteRecursively()
    }

    private fun file(name: String, vararg bytes: Int) =
        File(dir, name).apply { writeBytes(ByteArray(bytes.size) { bytes[it].toByte() }) }

    private fun be32(v: Int) =
        intArrayOf(v ushr 24 and 0xFF, v ushr 16 and 0xFF, v ushr 8 and 0xFF, v and 0xFF)

    private fun le16(v: Int) = intArrayOf(v and 0xFF, v ushr 8 and 0xFF)

    private fun le24(v: Int) = intArrayOf(v and 0xFF, v ushr 8 and 0xFF, v ushr 16 and 0xFF)

    /** A PNG start: signature, IHDR length and type, width, height. */
    private fun png(w: Int, h: Int) =
        intArrayOf(
            0x89,
            0x50,
            0x4E,
            0x47,
            0x0D,
            0x0A,
            0x1A,
            0x0A,
            0,
            0,
            0,
            13,
            0x49,
            0x48,
            0x44,
            0x52,
        ) + be32(w) + be32(h) + intArrayOf(8, 6, 0, 0, 0)

    private fun riff(chunk: String, vararg payload: Int) =
        intArrayOf(0x52, 0x49, 0x46, 0x46, 0, 0, 0, 0, 0x57, 0x45, 0x42, 0x50) +
            chunk.map { it.code }.toIntArray() +
            intArrayOf(0, 0, 0, 0) +
            payload

    @Test
    fun pngJpegAndWebpHeadersGiveTheRealSize() {
        assertEquals(1024 to 1536, ImageSize.of(file("a.png", *png(1024, 1536))))

        // JPEG: an APP0 segment to skip, then a baseline frame (precision, height, width).
        val jpeg =
            intArrayOf(0xFF, 0xD8, 0xFF, 0xE0, 0, 16) +
                IntArray(14) +
                intArrayOf(0xFF, 0xC0, 0, 17, 8, 0x06, 0x00, 0x04, 0x00) +
                IntArray(12)
        assertEquals(1024 to 1536, ImageSize.of(file("a.jpg", *jpeg)))

        // WebP lossy: frame tag and start code, then 14-bit width and height.
        val lossy = riff("VP8 ", 0, 0, 0, 0x9D, 0x01, 0x2A, *le16(800), *le16(1200), 0, 0)
        assertEquals(800 to 1200, ImageSize.of(file("lossy.webp", *lossy)))
        // WebP lossless: a signature byte, then width-1 and height-1 packed in 14 bits each.
        val bits = (640 - 1) or ((960 - 1) shl 14)
        val lossless =
            riff(
                "VP8L",
                0x2F,
                bits and 0xFF,
                bits ushr 8 and 0xFF,
                bits ushr 16 and 0xFF,
                bits ushr 24 and 0xFF,
                0,
                0,
                0,
                0,
            )
        assertEquals(640 to 960, ImageSize.of(file("lossless.webp", *lossless)))
        // WebP extended: flags, then 24-bit width-1 and height-1.
        val extended = riff("VP8X", 0, 0, 0, 0, *le24(1023), *le24(1535), 0, 0)
        assertEquals(1024 to 1536, ImageSize.of(file("extended.webp", *extended)))
    }

    @Test
    fun anythingElseHasNoSize() {
        assertNull(ImageSize.of(file("bytes.bin", 1, 2, 3)))
        assertNull(
            ImageSize.of(
                file("text.txt", *"hello, this is not an image".map { it.code }.toIntArray())
            )
        )
        assertNull(ImageSize.of(File(dir, "missing.png")))
    }

    @Test
    fun theShownShapeTrustsTheFileOverStoredNumbers() {
        fun item(path: String, w: Int, h: Int) =
            MediaItem("m", "t", "msg", "p", "model", w, h, path, 0L)
        val portrait = file("portrait.png", *png(1024, 1536))
        // Saved before sizes came from the file: no size, or fal's wrong one.
        assertEquals(1024f / 1536f, item(portrait.path, 0, 0).aspectRatio(), 0.0001f)
        assertEquals(1024f / 1536f, item(portrait.path, 1024, 1024).aspectRatio(), 0.0001f)
        // No readable file: the stored size, else square.
        assertEquals(2f, item(File(dir, "gone.png").path, 200, 100).aspectRatio(), 0.0001f)
        assertEquals(1f, item(File(dir, "gone.png").path, 0, 0).aspectRatio(), 0.0001f)
    }
}
