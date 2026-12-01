package crow.raven.data

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * An image file's pixel size, read from its header (PNG, JPEG or WebP) without decoding it. The
 * file is the truth: a provider's reported size can be missing or wrong (fal sends none for
 * `image_size: "auto"`), and an image shown at the wrong shape is cropped.
 */
public object ImageSize {
    /** ([width], [height]) of [file], or `null` when it isn't a PNG, JPEG or WebP this can read. */
    public fun of(file: File): Pair<Int, Int>? =
        try {
            RandomAccessFile(file, "r").use { read(it) }?.takeIf { (w, h) -> w > 0 && h > 0 }
        } catch (_: IOException) {
            null
        }

    private fun read(f: RandomAccessFile): Pair<Int, Int>? {
        val head = ByteArray(30)
        val n = f.read(head)
        if (n < 12) return null
        return when {
            // PNG: the signature, then IHDR holds width and height (big-endian) at bytes 16 and 20.
            head.startsWith(0x89, 0x50, 0x4E, 0x47) && n >= 24 -> be32(head, 16) to be32(head, 20)
            head.startsWith(0xFF, 0xD8) -> jpeg(f)
            head.startsWith(0x52, 0x49, 0x46, 0x46) && head.ascii(8, 4) == "WEBP" && n >= 16 ->
                webp(head, n)
            else -> null
        }
    }

    /** JPEG: walk the segments to the first start-of-frame, which holds height then width. */
    private fun jpeg(f: RandomAccessFile): Pair<Int, Int>? {
        var pos = 2L
        val seg = ByteArray(9)
        while (pos + 4 <= f.length()) {
            f.seek(pos)
            if (f.read(seg, 0, 4) < 4 || seg[0].u() != 0xFF) return null
            val marker = seg[1].u()
            val length = be16(seg, 2)
            val isFrame = marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC
            if (isFrame) {
                if (f.read(seg, 4, 5) < 5) return null
                return be16(seg, 7) to be16(seg, 5)
            }
            if (length < 2) return null
            pos += 2 + length
        }
        return null
    }

    /**
     * WebP: the size sits in the first chunk, coded differently by lossy, lossless and extended.
     */
    private fun webp(h: ByteArray, n: Int): Pair<Int, Int>? =
        when (h.ascii(12, 4)) {
            "VP8 " -> if (n < 30) null else (le16(h, 26) and 0x3FFF) to (le16(h, 28) and 0x3FFF)
            "VP8L" ->
                if (n < 25) {
                    null
                } else {
                    val bits = le32(h, 21)
                    ((bits and 0x3FFF) + 1) to (((bits ushr 14) and 0x3FFF) + 1)
                }
            "VP8X" -> if (n < 30) null else (le24(h, 24) + 1) to (le24(h, 27) + 1)
            else -> null
        }

    private fun Byte.u(): Int = toInt() and 0xFF

    private fun ByteArray.startsWith(vararg b: Int): Boolean =
        b.indices.all { this[it].u() == b[it] }

    private fun ByteArray.ascii(at: Int, len: Int): String =
        String(this, at, len, Charsets.US_ASCII)

    private fun be16(b: ByteArray, at: Int): Int = (b[at].u() shl 8) or b[at + 1].u()

    private fun be32(b: ByteArray, at: Int): Int = (be16(b, at) shl 16) or be16(b, at + 2)

    private fun le16(b: ByteArray, at: Int): Int = b[at].u() or (b[at + 1].u() shl 8)

    private fun le24(b: ByteArray, at: Int): Int = le16(b, at) or (b[at + 2].u() shl 16)

    private fun le32(b: ByteArray, at: Int): Int = le24(b, at) or (b[at + 3].u() shl 24)
}

/**
 * Width over height for showing [this] image: from the file when it can be read, else the stored
 * size, else square. Images saved before the size came from the file show at their real shape too.
 */
public fun MediaItem.aspectRatio(): Float {
    val (w, h) = ImageSize.of(File(path)) ?: (width to height)
    return if (w > 0 && h > 0) w.toFloat() / h else 1f
}
