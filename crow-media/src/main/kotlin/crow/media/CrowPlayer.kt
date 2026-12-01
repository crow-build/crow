package crow.media

import crow.signals.Read

/**
 * Reactive media player contract (MEDIA.md §3.2).
 *
 * Every observable property is a fine-grained [Read] backed by a `Lane.Immediate` external signal
 * so playback ticks, buffering progress, and caption updates never trigger component recomposition
 * and are never stalled by held route transitions.
 *
 * On Android, backed by Media3 `ExoPlayer` (`Media3CrowPlayer` / `CrowPlayer.wrap(exoPlayer)`). In
 * headless JVM tests, backed deterministically by [TestCrowPlayer].
 */
public interface CrowPlayer {
    /** Coarse playback lifecycle state (`Idle`, `Buffering`, `Ready`, `Ended`, `Error`). */
    public val playbackState: Read<PlaybackState>

    /** `true` while media is actively advancing. */
    public val isPlaying: Read<Boolean>

    /** Current playback position in milliseconds. */
    public val positionMs: Read<Long>

    /** Total duration of the current item in milliseconds (`0L` when unknown or live). */
    public val durationMs: Read<Long>

    /** Buffered playback position in milliseconds. */
    public val bufferedPositionMs: Read<Long>

    /** Decoded video frame dimensions (or [VideoSize.Zero] for audio-only / unprepared media). */
    public val videoSize: Read<VideoSize>

    /** Current playback speed multiplier (`1.0f` is normal speed). */
    public val playbackSpeed: Read<Float>

    /** Linear audio volume in `0f..1f`. */
    public val volume: Read<Float>

    /** `true` when audio output is muted. */
    public val isMuted: Read<Boolean>

    /** Currently active [MediaItem], or `null` when idle. */
    public val currentItem: Read<MediaItem?>

    /** Current playback queue in order. */
    public val queue: Read<List<MediaItem>>

    /** Zero-based index of [currentItem] in [queue], or `-1` when empty. */
    public val currentQueueIndex: Read<Int>

    /** Chapter markers for [currentItem]. */
    public val chapters: Read<List<Chapter>>

    /** Currently active subtitle/caption cues. */
    public val cues: Read<List<SubtitleCue>>

    /** Available selectable video, audio, and subtitle tracks. */
    public val tracks: Read<List<TrackInfo>>

    /** Replaces the queue with a single [item] and prepares playback at [startPositionMs]. */
    public fun setMediaItem(item: MediaItem, startPositionMs: Long = 0L)

    /** Replaces the playback queue with [items], starting at [startIndex] and [startPositionMs]. */
    public fun setQueue(items: List<MediaItem>, startIndex: Int = 0, startPositionMs: Long = 0L)

    /** Starts or resumes playback. */
    public fun play()

    /** Pauses playback without releasing media resources. */
    public fun pause()

    /** Toggles between playing and paused states. */
    public fun togglePlayPause()

    /** Seeks to an absolute timestamp [positionMs] (clamped to valid media bounds). */
    public fun seekTo(positionMs: Long)

    /** Seeks relative to the current position by [deltaMs] milliseconds (positive or negative). */
    public fun seekBy(deltaMs: Long)

    /** Advances to the next item in [queue]; returns `true` if a next item existed. */
    public fun skipToNext(): Boolean

    /** Moves to the previous item in [queue]; returns `true` if a previous item existed. */
    public fun skipToPrevious(): Boolean

    /** Sets playback speed multiplier (for example `0.5f`, `1.0f`, `1.5f`, `2.0f`). */
    public fun setSpeed(speed: Float)

    /** Sets linear audio volume in `0f..1f`. */
    public fun setVolume(volume: Float)

    /** Mutes or unmutes audio output while preserving the user's non-muted [volume]. */
    public fun setMuted(muted: Boolean)

    /** Selects [track] among [tracks] for its [TrackType]. */
    public fun selectTrack(track: TrackInfo)

    /** Releases underlying decoder/platform resources. Idempotent. */
    public fun release()

    /** Companion factories for creating Android [CrowPlayer] instances. */
    public companion object {
        /**
         * Creates a native Android [CrowPlayer] using `context.applicationContext`.
         *
         * @param context Android context (application context is retained).
         * @param owner Optional lifecycle [crow.signals.Owner] controlling when position ticks run.
         */
        public fun create(
            context: android.content.Context,
            owner: crow.signals.Owner? = null,
        ): CrowPlayer = Media3CrowPlayer(context = context, owner = owner)
    }
}

/**
 * Returns the [Chapter] containing the player's current [CrowPlayer.positionMs], or `null` if no
 * chapter covers the current timestamp. Tracked against [CrowPlayer.chapters] and
 * [CrowPlayer.positionMs].
 */
public fun CrowPlayer.currentChapter(): Chapter? {
    val list = chapters.value
    if (list.isEmpty()) return null
    val pos = positionMs.value
    return list.firstOrNull { pos >= it.startMs && pos < it.endMs }
}
