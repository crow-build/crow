package crow.agent.android

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.media.ExifInterface
import crow.agent.AgentHome
import crow.agent.AgentImage
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.UUID
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Turns a photo the person picked or shared into one an agent can be sent.
 *
 * A camera photo is 5 to 20 MB, may be lying on its side, and says where it was taken. A model needs
 * none of that and scales large pictures down anyway, so [add] writes a new JPEG: upright, at most
 * [MAX_SIDE] pixels a side, and with nothing in it but the pixels.
 */
public object AgentPhotos {
    /** The longest side of a prepared photo, in pixels: what vision models read at full detail. */
    public const val MAX_SIDE: Int = 1568

    /** The workspace folder prepared photos go in. */
    public const val FOLDER: String = "shared"

    private const val JPEG_QUALITY = 88

    /**
     * Prepares the photo [open] reads and saves it in [home]'s workspace, marked as outside content.
     * Returns `null` when it isn't a picture Android can decode or can't be written. [open] is called
     * more than once, each time for the photo from its start; it may return `null` or throw.
     */
    public suspend fun add(home: AgentHome, open: () -> InputStream?): AgentImage? =
        withContext(Dispatchers.IO) {
            val bitmap = runCatching { decode(open) }.getOrNull() ?: return@withContext null
            val folder = File(home.workspace, FOLDER)
            val file = File(folder, "photo-${UUID.randomUUID()}.jpg")
            val written =
                try {
                    folder.mkdirs()
                    FileOutputStream(file).use { bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, it) }
                } catch (_: Exception) {
                    false
                } finally {
                    bitmap.recycle()
                }
            if (!written) {
                file.delete()
                return@withContext null
            }
            home.trust.distrust(file)
            AgentImage(path = "$FOLDER/${file.name}", mimeType = "image/jpeg")
        }

    private fun decode(open: () -> InputStream?): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        open()?.use { BitmapFactory.decodeStream(it, null, bounds) }
        val longest = max(bounds.outWidth, bounds.outHeight)
        if (longest <= 0) return null
        // Halving while reading keeps a 200-megapixel photo out of memory; the rest is scaled exactly.
        var sample = 1
        while (longest / (sample * 2) >= MAX_SIDE) sample *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        val decoded = open()?.use { BitmapFactory.decodeStream(it, null, options) } ?: return null
        val orientation =
            runCatching {
                    open()?.use {
                        ExifInterface(it)
                            .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
                    }
                }
                .getOrNull() ?: ExifInterface.ORIENTATION_NORMAL
        return upright(decoded, orientation)
    }

    /** [source] turned the way [orientation] says, scaled to [MAX_SIDE], on white where see-through. */
    private fun upright(source: Bitmap, orientation: Int): Bitmap {
        val scale = minOf(1f, MAX_SIDE.toFloat() / max(source.width, source.height))
        val turn = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> turn.setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> turn.setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> turn.setScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                turn.setRotate(90f)
                turn.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> turn.setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                turn.setRotate(-90f)
                turn.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_270 -> turn.setRotate(-90f)
        }
        val sideways = orientation >= ExifInterface.ORIENTATION_TRANSPOSE
        val width = max(1, (source.width * scale).roundToInt())
        val height = max(1, (source.height * scale).roundToInt())
        val outWidth = if (sideways) height else width
        val outHeight = if (sideways) width else height
        val out = Bitmap.createBitmap(outWidth, outHeight, Bitmap.Config.ARGB_8888)
        val matrix = Matrix()
        matrix.postTranslate(-source.width / 2f, -source.height / 2f)
        matrix.postConcat(turn)
        matrix.postScale(scale, scale)
        matrix.postTranslate(outWidth / 2f, outHeight / 2f)
        Canvas(out).apply {
            drawColor(Color.WHITE)
            drawBitmap(source, matrix, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        }
        source.recycle()
        return out
    }
}
