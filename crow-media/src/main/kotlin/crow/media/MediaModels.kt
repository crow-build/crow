package crow.media

import kotlin.math.abs

/**
 * Structured playback error reported via [PlaybackState.Error] (MEDIA.md §3.2).
 *
 * @param code Platform or engine-specific error code.
 * @param message Human-readable error diagnostic.
 * @param isRecoverable Whether retrying or seeking may recover playback.
 * @param cause Optional underlying exception.
 */
public data class MediaError(
    val code: Int,
    val message: String,
    val isRecoverable: Boolean = false,
    val cause: Throwable? = null,
)

/** Coarse playback lifecycle state exposed by [CrowPlayer.playbackState] (MEDIA.md §3.2). */
public sealed class PlaybackState {
    /** No media loaded or player released. */
    public data object Idle : PlaybackState()

    /** Media is buffering before playback can start or resume. */
    public data object Buffering : PlaybackState()

    /** Media is prepared and ready to play (see [CrowPlayer.isPlaying] for play/pause status). */
    public data object Ready : PlaybackState()

    /** Playback reached the end of the current item/queue. */
    public data object Ended : PlaybackState()

    /** Playback stopped due to [error]. */
    public data class Error(public val error: MediaError) : PlaybackState()
}

/**
 * Media item descriptor passed to [CrowPlayer.setMediaItem] and [CrowPlayer.setQueue].
 *
 * @param id Stable application-defined identifier (used for shared-element keys and queue diffing).
 * @param uri Media source URI (HTTP/HTTPS, HLS, DASH, content://, file://, or asset URI).
 * @param title Display title shown in transport controls and OS media notifications.
 * @param subtitle Secondary metadata (artist, channel, or episode subtitle).
 * @param artworkUri Optional artwork image URI for media notifications and mini-players.
 * @param durationMs Optional known duration in milliseconds (`0L` if unknown until prepared).
 * @param mimeType Optional explicit MIME type hint (for example `"application/x-mpegURL"`).
 * @param extras Arbitrary string metadata forwarded to platform media items.
 */
public data class MediaItem(
    val id: String,
    val uri: String,
    val title: String = "",
    val subtitle: String = "",
    val artworkUri: String? = null,
    val durationMs: Long = 0L,
    val mimeType: String? = null,
    val extras: Map<String, String> = emptyMap(),
)

/**
 * Named chapter marker within a media item (MEDIA.md §3.2 & §3.7).
 *
 * Used by scrubbers and [VideoGestures] for magnetic chapter snapping and chapter titles.
 *
 * @param id Stable chapter identifier.
 * @param title User-visible chapter title.
 * @param startMs Chapter start timestamp in milliseconds (inclusive).
 * @param endMs Chapter end timestamp in milliseconds (exclusive).
 */
public data class Chapter(
    val id: String,
    val title: String,
    val startMs: Long,
    val endMs: Long,
)

/**
 * Active timed subtitle/caption cue rendered by [SubtitleOverlay] as pure Crow `Text` nodes.
 *
 * @param text Plain subtitle text to display.
 * @param startMs Cue start timestamp in milliseconds.
 * @param endMs Cue end timestamp in milliseconds.
 * @param positionFraction Optional normalized horizontal placement (`0f..1f`), or `null` for
 *   center.
 * @param lineFraction Optional normalized vertical placement (`0f..1f`), or `null` for bottom.
 */
public data class SubtitleCue(
    val text: String,
    val startMs: Long = 0L,
    val endMs: Long = Long.MAX_VALUE,
    val positionFraction: Float? = null,
    val lineFraction: Float? = null,
)

/** Kind of selectable media track exposed via [TrackInfo]. */
public enum class TrackType {
    /** Video rendition (resolution / bitrate). */
    Video,

    /** Audio language / channel track. */
    Audio,

    /** Closed-caption or subtitle track. */
    Text,
}

/**
 * Selectable video, audio, or subtitle track reported by [CrowPlayer.tracks].
 *
 * @param id Stable track identifier accepted by [CrowPlayer.selectTrack].
 * @param type Kind of track ([TrackType.Video], [TrackType.Audio], or [TrackType.Text]).
 * @param label Display label (for example `"1080p"`, `"English"`, `"Spanish CC"`).
 * @param language Optional BCP-47 language code.
 * @param selected Whether this track is currently selected.
 * @param bitrate Optional bitrate in bits per second (`0` if unknown).
 * @param width Optional video frame width in pixels (`0` for non-video tracks).
 * @param height Optional video frame height in pixels (`0` for non-video tracks).
 */
public data class TrackInfo(
    val id: String,
    val type: TrackType,
    val label: String,
    val language: String? = null,
    val selected: Boolean = false,
    val bitrate: Int = 0,
    val width: Int = 0,
    val height: Int = 0,
)

/**
 * Decoded video frame dimensions reported by [CrowPlayer.videoSize].
 *
 * @param width Unapplied frame width in pixels.
 * @param height Unapplied frame height in pixels.
 * @param pixelWidthHeightRatio Pixel aspect ratio (`1f` for square pixels).
 */
public data class VideoSize(
    val width: Int = 0,
    val height: Int = 0,
    val pixelWidthHeightRatio: Float = 1f,
) {
    /** `true` when both [width] and [height] are strictly positive. */
    public val isValid: Boolean
        get() = width > 0 && height > 0

    /** Display aspect ratio (`width * pixelWidthHeightRatio / height`), defaulting to `16 / 9`. */
    public val aspectRatio: Float
        get() =
            if (width > 0 && height > 0) (width * pixelWidthHeightRatio) / height.toFloat()
            else 16f / 9f

    /** Companion constants for [VideoSize]. */
    public companion object {
        /** Unknown / uninitialized video dimensions. */
        public val Zero: VideoSize = VideoSize(0, 0, 1f)
    }
}

/** Platform video surface backing strategy for [VideoSurface] (MEDIA.md §3.3). */
public enum class VideoSurfaceType {
    /**
     * Display-list composited surface (Android `TextureView`). Supports rounded clipping, glass
     * overlays, and zero-black-frame `sharedElement` flights between inline, fullscreen, and
     * mini-player surfaces.
     */
    Texture,

    /**
     * Hardware-overlay surface (Android `SurfaceView`). Recommended explicitly for Widevine L1 DRM,
     * HDR10+, or power-critical 4K60 fullscreen playback where hardware overlay composition is
     * required.
     */
    Surface,
}

/**
 * How decoded video frames scale within [VideoSurface]'s bounds (toggled by pinch-to-zoom in
 * [VideoGestures]).
 */
public enum class VideoContentScale {
    /** Letterbox/pillarbox so the entire video frame stays visible without cropping. */
    Fit,

    /** Center-crop to fill the entire surface bounds with no letterbox bars. */
    Crop,
}

/**
 * Snaps [targetMs] to the nearest [Chapter.startMs] in [chapters] when within [thresholdMs],
 * returning the snapped chapter alongside the snapped position (or `null` chapter if unsnapped).
 */
public fun snapToChapter(
    targetMs: Long,
    chapters: List<Chapter>,
    thresholdMs: Long = 2_000L,
): Pair<Long, Chapter?> {
    if (chapters.isEmpty() || thresholdMs <= 0L) return targetMs to null
    var bestChapter: Chapter? = null
    var bestDistance = Long.MAX_VALUE
    for (chapter in chapters) {
        val dist = abs(targetMs - chapter.startMs)
        if (dist <= thresholdMs && dist < bestDistance) {
            bestDistance = dist
            bestChapter = chapter
        }
    }
    return if (bestChapter != null) bestChapter.startMs to bestChapter else targetMs to null
}

/**
 * Formats a media timestamp in milliseconds as `M:SS` or `H:MM:SS` without platform
 * `String.format`.
 */
public fun formatMediaTime(millis: Long): String {
    val totalSeconds = (millis.coerceAtLeast(0L)) / 1_000L
    val hours = totalSeconds / 3_600L
    val minutes = (totalSeconds % 3_600L) / 60L
    val seconds = totalSeconds % 60L
    val secStr = if (seconds < 10L) "0$seconds" else seconds.toString()
    return if (hours > 0L) {
        val minStr = if (minutes < 10L) "0$minutes" else minutes.toString()
        "$hours:$minStr:$secStr"
    } else {
        "$minutes:$secStr"
    }
}
