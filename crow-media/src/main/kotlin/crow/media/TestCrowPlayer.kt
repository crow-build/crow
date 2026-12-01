package crow.media

import crow.signals.Equality
import crow.signals.Lane
import crow.signals.Read
import crow.signals.externalSignal
import kotlin.math.roundToLong

/**
 * Deterministic, pure-Kotlin in-memory [CrowPlayer] for headless UI tests (MEDIA.md §6).
 *
 * Every observable property is backed by a `Lane.Immediate` external signal matching production
 * behavior. Drive playback time deterministically with [advanceBy], inject faults with [emitError],
 * and configure captions/chapters/video geometry with [setCues], [setChapters], and [setVideoSize].
 */
public class TestCrowPlayer(
    initialItem: MediaItem? = null,
    initialVideoSize: VideoSize = VideoSize(1920, 1080),
) : CrowPlayer {
    private val playbackStateSignal =
        externalSignal<PlaybackState>(
            if (initialItem != null) PlaybackState.Ready else PlaybackState.Idle,
            Equality.Structural,
            Lane.Immediate,
        )
    private val isPlayingSignal = externalSignal(false, Equality.Structural, Lane.Immediate)
    private val positionMsSignal = externalSignal(0L, Equality.Structural, Lane.Immediate)
    private val durationMsSignal =
        externalSignal(initialItem?.durationMs ?: 0L, Equality.Structural, Lane.Immediate)
    private val bufferedPositionMsSignal = externalSignal(0L, Equality.Structural, Lane.Immediate)
    private val videoSizeSignal =
        externalSignal(initialVideoSize, Equality.Structural, Lane.Immediate)
    private val playbackSpeedSignal = externalSignal(1f, Equality.Structural, Lane.Immediate)
    private val volumeSignal = externalSignal(1f, Equality.Structural, Lane.Immediate)
    private val isMutedSignal = externalSignal(false, Equality.Structural, Lane.Immediate)
    private val currentItemSignal =
        externalSignal<MediaItem?>(initialItem, Equality.Structural, Lane.Immediate)
    private val queueSignal =
        externalSignal<List<MediaItem>>(
            if (initialItem != null) listOf(initialItem) else emptyList(),
            Equality.Structural,
            Lane.Immediate,
        )
    private val currentQueueIndexSignal =
        externalSignal(
            if (initialItem != null) 0 else -1,
            Equality.Structural,
            Lane.Immediate,
        )
    private val chaptersSignal =
        externalSignal<List<Chapter>>(emptyList(), Equality.Structural, Lane.Immediate)
    private val cuesSignal =
        externalSignal<List<SubtitleCue>>(emptyList(), Equality.Structural, Lane.Immediate)
    private val tracksSignal =
        externalSignal<List<TrackInfo>>(emptyList(), Equality.Structural, Lane.Immediate)

    private var savedUnmutedVolume: Float = 1f

    /** `true` once [release] has been called. */
    public var isReleased: Boolean = false
        private set

    override val playbackState: Read<PlaybackState>
        get() = playbackStateSignal

    override val isPlaying: Read<Boolean>
        get() = isPlayingSignal

    override val positionMs: Read<Long>
        get() = positionMsSignal

    override val durationMs: Read<Long>
        get() = durationMsSignal

    override val bufferedPositionMs: Read<Long>
        get() = bufferedPositionMsSignal

    override val videoSize: Read<VideoSize>
        get() = videoSizeSignal

    override val playbackSpeed: Read<Float>
        get() = playbackSpeedSignal

    override val volume: Read<Float>
        get() = volumeSignal

    override val isMuted: Read<Boolean>
        get() = isMutedSignal

    override val currentItem: Read<MediaItem?>
        get() = currentItemSignal

    override val queue: Read<List<MediaItem>>
        get() = queueSignal

    override val currentQueueIndex: Read<Int>
        get() = currentQueueIndexSignal

    override val chapters: Read<List<Chapter>>
        get() = chaptersSignal

    override val cues: Read<List<SubtitleCue>>
        get() = cuesSignal

    override val tracks: Read<List<TrackInfo>>
        get() = tracksSignal

    override fun setMediaItem(item: MediaItem, startPositionMs: Long) {
        setQueue(listOf(item), startIndex = 0, startPositionMs = startPositionMs)
    }

    override fun setQueue(items: List<MediaItem>, startIndex: Int, startPositionMs: Long) {
        if (isReleased) return
        if (items.isEmpty()) {
            queueSignal.value = emptyList()
            currentQueueIndexSignal.value = -1
            currentItemSignal.value = null
            durationMsSignal.value = 0L
            positionMsSignal.value = 0L
            bufferedPositionMsSignal.value = 0L
            isPlayingSignal.value = false
            playbackStateSignal.value = PlaybackState.Idle
            return
        }
        val idx = startIndex.coerceIn(0, items.lastIndex)
        val item = items[idx]
        queueSignal.value = items.toList()
        currentQueueIndexSignal.value = idx
        currentItemSignal.value = item
        durationMsSignal.value = item.durationMs.coerceAtLeast(0L)
        positionMsSignal.value = clampPosition(startPositionMs)
        bufferedPositionMsSignal.value = clampPosition(startPositionMs)
        playbackStateSignal.value = PlaybackState.Ready
    }

    override fun play() {
        if (isReleased) return
        if (currentItemSignal.peek() == null) return
        if (playbackStateSignal.peek() == PlaybackState.Ended) {
            positionMsSignal.value = 0L
        }
        if (playbackStateSignal.peek() !is PlaybackState.Error) {
            playbackStateSignal.value = PlaybackState.Ready
            isPlayingSignal.value = true
        }
    }

    override fun pause() {
        if (isReleased) return
        isPlayingSignal.value = false
    }

    override fun togglePlayPause() {
        if (isPlayingSignal.peek()) pause() else play()
    }

    override fun seekTo(positionMs: Long) {
        if (isReleased) return
        val clamped = clampPosition(positionMs)
        positionMsSignal.value = clamped
        val dur = durationMsSignal.peek()
        if (playbackStateSignal.peek() == PlaybackState.Ended && (dur <= 0L || clamped < dur)) {
            playbackStateSignal.value = PlaybackState.Ready
        }
    }

    override fun seekBy(deltaMs: Long) {
        seekTo(positionMsSignal.peek() + deltaMs)
    }

    override fun skipToNext(): Boolean {
        if (isReleased) return false
        val q = queueSignal.peek()
        val next = currentQueueIndexSignal.peek() + 1
        if (next !in q.indices) return false
        selectQueueIndex(q, next)
        return true
    }

    override fun skipToPrevious(): Boolean {
        if (isReleased) return false
        val q = queueSignal.peek()
        val prev = currentQueueIndexSignal.peek() - 1
        if (prev !in q.indices) return false
        selectQueueIndex(q, prev)
        return true
    }

    override fun setSpeed(speed: Float) {
        if (isReleased) return
        playbackSpeedSignal.value = speed.coerceIn(0.25f, 4f)
    }

    override fun setVolume(volume: Float) {
        if (isReleased) return
        val clamped = volume.coerceIn(0f, 1f)
        if (clamped > 0f) savedUnmutedVolume = clamped
        volumeSignal.value = clamped
        isMutedSignal.value = clamped == 0f
    }

    override fun setMuted(muted: Boolean) {
        if (isReleased) return
        isMutedSignal.value = muted
        if (muted) {
            val cur = volumeSignal.peek()
            if (cur > 0f) savedUnmutedVolume = cur
            volumeSignal.value = 0f
        } else {
            volumeSignal.value = savedUnmutedVolume.coerceIn(0.01f, 1f)
        }
    }

    override fun selectTrack(track: TrackInfo) {
        if (isReleased) return
        val current = tracksSignal.peek()
        if (current.none { it.id == track.id && it.type == track.type }) return
        tracksSignal.value = current.map { candidate ->
            if (candidate.type == track.type) {
                candidate.copy(selected = candidate.id == track.id)
            } else {
                candidate
            }
        }
    }

    override fun release() {
        if (isReleased) return
        isReleased = true
        isPlayingSignal.value = false
        playbackStateSignal.value = PlaybackState.Idle
    }

    // --- Test control helpers ---------------------------------------------------------------

    /**
     * Advances simulated playback by [deltaMs] milliseconds (scaled by [playbackSpeed]) if the
     * player is currently playing. Transitions cleanly to [PlaybackState.Ended] upon reaching
     * [durationMs] (when positive).
     */
    public fun advanceBy(deltaMs: Long) {
        if (isReleased || deltaMs <= 0L || !isPlayingSignal.peek()) return
        val scaled = (deltaMs * playbackSpeedSignal.peek().toDouble()).roundToLong()
        val next = positionMsSignal.peek() + scaled
        val dur = durationMsSignal.peek()
        if (dur > 0L && next >= dur) {
            positionMsSignal.value = dur
            isPlayingSignal.value = false
            playbackStateSignal.value = PlaybackState.Ended
        } else {
            positionMsSignal.value = next.coerceAtLeast(0L)
        }
    }

    /** Transitions the player into [PlaybackState.Error] and halts playback. */
    public fun emitError(error: MediaError) {
        if (isReleased) return
        isPlayingSignal.value = false
        playbackStateSignal.value = PlaybackState.Error(error)
    }

    /** Convenience overload creating a [MediaError] and transitioning to [PlaybackState.Error]. */
    public fun emitError(code: Int, message: String, isRecoverable: Boolean = false) {
        emitError(MediaError(code = code, message = message, isRecoverable = isRecoverable))
    }

    /** Explicitly overrides [playbackState] (e.g. to simulate [PlaybackState.Buffering]). */
    public fun setPlaybackState(state: PlaybackState) {
        if (isReleased) return
        playbackStateSignal.value = state
        if (state !is PlaybackState.Ready) {
            isPlayingSignal.value = false
        }
    }

    /** Explicitly updates [durationMs]. */
    public fun setDurationMs(durationMs: Long) {
        if (isReleased) return
        durationMsSignal.value = durationMs.coerceAtLeast(0L)
        positionMsSignal.value = clampPosition(positionMsSignal.peek())
    }

    /** Explicitly updates [bufferedPositionMs]. */
    public fun setBufferedPositionMs(bufferedMs: Long) {
        if (isReleased) return
        bufferedPositionMsSignal.value = clampPosition(bufferedMs)
    }

    /** Updates active subtitle cues emitted by [cues]. */
    public fun setCues(cues: List<SubtitleCue>) {
        if (isReleased) return
        cuesSignal.value = cues.toList()
    }

    /** Updates chapter markers emitted by [chapters]. */
    public fun setChapters(chapters: List<Chapter>) {
        if (isReleased) return
        chaptersSignal.value = chapters.toList()
    }

    /** Updates reported decoded [videoSize]. */
    public fun setVideoSize(size: VideoSize) {
        if (isReleased) return
        videoSizeSignal.value = size
    }

    /** Updates selectable [tracks]. */
    public fun setTracks(tracks: List<TrackInfo>) {
        if (isReleased) return
        tracksSignal.value = tracks.toList()
    }

    private fun selectQueueIndex(q: List<MediaItem>, index: Int) {
        val item = q[index]
        currentQueueIndexSignal.value = index
        currentItemSignal.value = item
        durationMsSignal.value = item.durationMs.coerceAtLeast(0L)
        positionMsSignal.value = 0L
        bufferedPositionMsSignal.value = 0L
        playbackStateSignal.value = PlaybackState.Ready
    }

    private fun clampPosition(ms: Long): Long {
        val dur = durationMsSignal.peek()
        return if (dur > 0L) ms.coerceIn(0L, dur) else ms.coerceAtLeast(0L)
    }
}
