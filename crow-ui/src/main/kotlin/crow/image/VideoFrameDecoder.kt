package crow.image

import android.graphics.Bitmap
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.os.Build
import java.io.IOException

/**
 * Android video frame [Decoder] backed by the platform SDK's [MediaMetadataRetriever] with zero
 * external dependencies (IMAGE-V2.md §3.2).
 *
 * Register via `ImageLoader.Builder(context).components { add(VideoFrameDecoder.Factory()) }` and
 * optionally specify a target timestamp or seek option in [ImageRequest.extras] using
 * [VIDEO_FRAME_MICROS_KEY] and [VIDEO_FRAME_OPTION_KEY].
 *
 * Reads directly from local file paths when the [ImageSource] is file-backed, or streams in-memory
 * bytes through a [MediaDataSource] with zero temporary files.
 */
public class VideoFrameDecoder(
    private val source: ImageSource,
    private val options: DecodeOptions,
    private val retrieverFactory: () -> MediaMetadataRetriever = { MediaMetadataRetriever() },
) : Decoder {

    override suspend fun decode(): DecodeResult {
        val retriever = retrieverFactory()
        try {
            val filePath = source.filePathOrNull
            if (filePath != null) {
                retriever.setDataSource(filePath)
            } else {
                val bytes = source.readBytes()
                retriever.setDataSource(ByteArrayMediaDataSource(bytes))
            }

            val frameMicros = options.extras[VIDEO_FRAME_MICROS_KEY].coerceAtLeast(0L)
            val option = options.extras[VIDEO_FRAME_OPTION_KEY]

            val rawWidth =
                retriever
                    .extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                    ?.toIntOrNull() ?: 0
            val rawHeight =
                retriever
                    .extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                    ?.toIntOrNull() ?: 0
            val rotation =
                retriever
                    .extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                    ?.toIntOrNull() ?: 0
            val srcW = if (rotation == 90 || rotation == 270) rawHeight else rawWidth
            val srcH = if (rotation == 90 || rotation == 270) rawWidth else rawHeight

            val bitmap: Bitmap? =
                if (Build.VERSION.SDK_INT >= 27 && srcW > 0 && srcH > 0) {
                    val (targetW, targetH) =
                        coverSize(srcW, srcH, options.widthPx, options.heightPx)
                    retriever.getScaledFrameAtTime(frameMicros, option, targetW, targetH)
                } else {
                    retriever.getFrameAtTime(frameMicros, option)
                }

            if (bitmap == null) {
                throw IOException("Failed to decode video frame at ${frameMicros}us")
            }
            return DecodeResult(
                image = bitmap,
                isSampled = Build.VERSION.SDK_INT >= 27 && srcW > 0 && srcH > 0,
            )
        } finally {
            runCatching { retriever.release() }
        }
    }

    /**
     * [Decoder.Factory] matching video MIME types, container magic bytes, or explicit video extras.
     */
    public class Factory(
        private val retrieverFactory: () -> MediaMetadataRetriever = { MediaMetadataRetriever() }
    ) : Decoder.Factory {
        override fun create(
            result: SourceFetchResult,
            options: DecodeOptions,
            context: PipelineContext,
        ): Decoder? {
            if (!isApplicable(result, options)) return null
            return VideoFrameDecoder(result.source, options, retrieverFactory)
        }

        private fun isApplicable(result: SourceFetchResult, options: DecodeOptions): Boolean {
            if (options.extras.getOrNull(VIDEO_FRAME_MICROS_KEY) != null) return true
            val mime = result.mimeType
            if (mime != null && mime.startsWith("video/", ignoreCase = true)) return true
            val filePath = result.source.filePathOrNull
            if (filePath != null && guessMimeTypeFromPath(filePath)?.startsWith("video/") == true)
                return true
            val bytes = (result.source as? ByteArrayImageSource)?.bytes ?: return false
            return hasVideoMagic(bytes)
        }
    }

    public companion object {
        /** [Extras.Key] specifying the frame timestamp in microseconds (defaults to `0L`). */
        public val VIDEO_FRAME_MICROS_KEY: Extras.Key<Long> = Extras.Key(0L)

        /**
         * [Extras.Key] specifying the [MediaMetadataRetriever] seek option (defaults to
         * [MediaMetadataRetriever.OPTION_CLOSEST_SYNC]).
         */
        public val VIDEO_FRAME_OPTION_KEY: Extras.Key<Int> =
            Extras.Key(MediaMetadataRetriever.OPTION_CLOSEST_SYNC)

        internal fun hasVideoMagic(bytes: ByteArray): Boolean {
            if (bytes.size < 12) return false
            // ISO BMFF / MP4 / MOV / 3GP: bytes 4..7 == "ftyp"
            if (
                bytes[4] == 'f'.code.toByte() &&
                    bytes[5] == 't'.code.toByte() &&
                    bytes[6] == 'y'.code.toByte() &&
                    bytes[7] == 'p'.code.toByte()
            ) {
                return true
            }
            // WebM / Matroska EBML header: 0x1A 0x45 0xDF 0xA3
            if (
                bytes[0] == 0x1A.toByte() &&
                    bytes[1] == 0x45.toByte() &&
                    bytes[2] == 0xDF.toByte() &&
                    bytes[3] == 0xA3.toByte()
            ) {
                return true
            }
            // AVI: "RIFF" .... "AVI "
            if (
                bytes[0] == 'R'.code.toByte() &&
                    bytes[1] == 'I'.code.toByte() &&
                    bytes[2] == 'F'.code.toByte() &&
                    bytes[3] == 'F'.code.toByte() &&
                    bytes[8] == 'A'.code.toByte() &&
                    bytes[9] == 'V'.code.toByte() &&
                    bytes[10] == 'I'.code.toByte() &&
                    bytes[11] == ' '.code.toByte()
            ) {
                return true
            }
            return false
        }
    }
}

private class ByteArrayMediaDataSource(private val data: ByteArray) : MediaDataSource() {
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (position < 0L || position >= data.size) return -1
        val pos = position.toInt()
        val count = minOf(size, data.size - pos)
        data.copyInto(buffer, destinationOffset = offset, startIndex = pos, endIndex = pos + count)
        return count
    }

    override fun getSize(): Long = data.size.toLong()

    override fun close() {}
}
