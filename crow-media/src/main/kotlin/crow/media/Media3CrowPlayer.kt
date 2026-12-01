package crow.media

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MediaItem as Media3Item
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize as Media3VideoSize
import androidx.media3.common.text.CueGroup
import androidx.media3.exoplayer.ExoPlayer
import crow.motion.FrameClock
import crow.motion.Motion
import crow.signals.Equality
import crow.signals.Lane
import crow.signals.Owner
import crow.signals.Read
import crow.signals.externalSignal
import crow.signals.flush
import crow.signals.onCleanup
import crow.signals.renderEffect
import crow.signals.runWithOwner

/**
 * Internal Android Media3 / ExoPlayer implementation of [CrowPlayer].
 *
 * Bridges imperative `Player.Listener` callbacks into `Lane.Immediate` external signals and drives
 * [positionMs] / [bufferedPositionMs] from [Motion.clock] **only** while [isPlaying] is `true` and
 * the associated [Owner] is active (0 idle callbacks while paused, dormant, or backgrounded).
 *
 * ExoPlayer is strictly an implementation detail of `:crow-media`; app code interacts solely with
 * [CrowPlayer] (via [CrowPlayer.create] or [rememberMediaPlayer]).
 */
internal class Media3CrowPlayer
internal constructor(
    internal val media3Player: Player,
    private val owner: Owner?,
    private val releaseUnderlyingOnRelease: Boolean,
) : CrowPlayer {

    /** Creates a new ExoPlayer-backed [Media3CrowPlayer] using `context.applicationContext`. */
    internal constructor(
        context: Context,
        owner: Owner? = null,
    ) : this(
        media3Player = ExoPlayer.Builder(context.applicationContext).build(),
        owner = owner,
        releaseUnderlyingOnRelease = true,
    )

    internal val surfaceHandoff: SurfaceHandoffController = SurfaceHandoffController(media3Player)

    private val playbackStateSignal =
        externalSignal<PlaybackState>(
            mapPlaybackState(media3Player.playbackState, media3Player.playerError),
            Equality.Structural,
            Lane.Immediate,
        )
    private val isPlayingSignal =
        externalSignal(media3Player.isPlaying, Equality.Structural, Lane.Immediate)
    private val positionMsSignal =
        externalSignal(
            media3Player.currentPosition.coerceAtLeast(0L),
            Equality.Structural,
            Lane.Immediate,
        )
    private val durationMsSignal =
        externalSignal(
            normalizeDuration(media3Player.duration),
            Equality.Structural,
            Lane.Immediate,
        )
    private val bufferedPositionMsSignal =
        externalSignal(
            media3Player.bufferedPosition.coerceAtLeast(0L),
            Equality.Structural,
            Lane.Immediate,
        )
    private val videoSizeSignal =
        externalSignal(
            mapVideoSize(media3Player.videoSize),
            Equality.Structural,
            Lane.Immediate,
        )
    private val playbackSpeedSignal =
        externalSignal(
            media3Player.playbackParameters.speed,
            Equality.Structural,
            Lane.Immediate,
        )
    private val volumeSignal =
        externalSignal(
            media3Player.volume.coerceIn(0f, 1f),
            Equality.Structural,
            Lane.Immediate,
        )
    private val isMutedSignal =
        externalSignal(
            media3Player.volume <= 0f,
            Equality.Structural,
            Lane.Immediate,
        )
    private val currentItemSignal =
        externalSignal<MediaItem?>(null, Equality.Structural, Lane.Immediate)
    private val queueSignal =
        externalSignal<List<MediaItem>>(emptyList(), Equality.Structural, Lane.Immediate)
    private val currentQueueIndexSignal = externalSignal(-1, Equality.Structural, Lane.Immediate)
    private val chaptersSignal =
        externalSignal<List<Chapter>>(emptyList(), Equality.Structural, Lane.Immediate)
    private val cuesSignal =
        externalSignal<List<SubtitleCue>>(emptyList(), Equality.Structural, Lane.Immediate)
    private val tracksSignal =
        externalSignal<List<TrackInfo>>(emptyList(), Equality.Structural, Lane.Immediate)

    private var savedUnmutedVolume: Float = media3Player.volume.takeIf { it > 0f } ?: 1f
    private var released: Boolean = false
    private var requestedClock: FrameClock? = null
    private var ownerActive: Boolean = owner?.isActive ?: true

    private val onFrame: (Long) -> Unit = { _ ->
        requestedClock = null
        if (!released && isPlayingSignal.peek() && ownerActive) {
            syncPositionFromPlayer()
            flush()
            scheduleTickIfNeeded()
        }
    }

    private val listener: Player.Listener =
        object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (released) return
                playbackStateSignal.value =
                    mapPlaybackState(playbackState, media3Player.playerError)
                durationMsSignal.value = normalizeDuration(media3Player.duration)
                syncPositionFromPlayer()
                flush()
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (released) return
                isPlayingSignal.value = isPlaying
                syncPositionFromPlayer()
                if (isPlaying) {
                    scheduleTickIfNeeded()
                } else {
                    requestedClock = null
                }
                flush()
            }

            override fun onPlayerError(error: PlaybackException) {
                if (released) return
                isPlayingSignal.value = false
                requestedClock = null
                playbackStateSignal.value =
                    PlaybackState.Error(
                        MediaError(
                            code = error.errorCode,
                            message = error.message ?: error.errorCodeName,
                            isRecoverable = false,
                            cause = error,
                        )
                    )
                flush()
            }

            override fun onVideoSizeChanged(videoSize: Media3VideoSize) {
                if (released) return
                videoSizeSignal.value = mapVideoSize(videoSize)
                flush()
            }

            override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
                if (released) return
                playbackSpeedSignal.value = playbackParameters.speed
                flush()
            }

            override fun onVolumeChanged(volume: Float) {
                if (released) return
                val clamped = volume.coerceIn(0f, 1f)
                if (clamped > 0f) savedUnmutedVolume = clamped
                volumeSignal.value = clamped
                isMutedSignal.value = clamped <= 0f
                flush()
            }

            override fun onMediaItemTransition(mediaItem: Media3Item?, reason: Int) {
                if (released) return
                val idx = media3Player.currentMediaItemIndex
                val q = queueSignal.peek()
                currentQueueIndexSignal.value = if (idx in q.indices) idx else -1
                currentItemSignal.value = q.getOrNull(idx) ?: mediaItem?.let(::fromMedia3Item)
                durationMsSignal.value = normalizeDuration(media3Player.duration)
                syncPositionFromPlayer()
                flush()
            }

            override fun onCues(cueGroup: CueGroup) {
                if (released) return
                cuesSignal.value =
                    cueGroup.cues.mapNotNull { cue ->
                        val text =
                            cue.text?.toString()?.takeIf { it.isNotEmpty() }
                                ?: return@mapNotNull null
                        SubtitleCue(
                            text = text,
                            positionFraction =
                                if (cue.position != androidx.media3.common.text.Cue.DIMEN_UNSET)
                                    cue.position
                                else null,
                            lineFraction =
                                if (cue.line != androidx.media3.common.text.Cue.DIMEN_UNSET)
                                    cue.line
                                else null,
                        )
                    }
                flush()
            }

            override fun onTracksChanged(tracks: Tracks) {
                if (released) return
                tracksSignal.value = mapTracks(tracks)
                flush()
            }
        }

    init {
        media3Player.addListener(listener)
        if (media3Player.mediaItemCount > 0) {
            val existing =
                List(media3Player.mediaItemCount) { idx ->
                    fromMedia3Item(media3Player.getMediaItemAt(idx))
                }
            queueSignal.value = existing
            val curIdx = media3Player.currentMediaItemIndex.takeIf { it in existing.indices } ?: 0
            currentQueueIndexSignal.value = curIdx
            currentItemSignal.value = existing.getOrNull(curIdx)
        }
        tracksSignal.value = mapTracks(media3Player.currentTracks)

        if (owner != null && !owner.isDisposed) {
            runWithOwner(owner) {
                renderEffect({ owner.active.value }) { active, _ ->
                    ownerActive = active
                    if (active) {
                        scheduleTickIfNeeded()
                    } else {
                        requestedClock = null
                    }
                }
                onCleanup {
                    ownerActive = false
                    requestedClock = null
                }
            }
        }
        if (isPlayingSignal.peek()) {
            scheduleTickIfNeeded()
        }
    }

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

    /** Updates chapter markers associated with the currently loaded media item. */
    public fun setChapters(chapters: List<Chapter>) {
        if (released) return
        chaptersSignal.value = chapters.toList()
    }

    override fun setMediaItem(item: MediaItem, startPositionMs: Long) {
        setQueue(listOf(item), startIndex = 0, startPositionMs = startPositionMs)
    }

    override fun setQueue(items: List<MediaItem>, startIndex: Int, startPositionMs: Long) {
        if (released) return
        queueSignal.value = items.toList()
        if (items.isEmpty()) {
            currentQueueIndexSignal.value = -1
            currentItemSignal.value = null
            durationMsSignal.value = 0L
            positionMsSignal.value = 0L
            bufferedPositionMsSignal.value = 0L
            media3Player.clearMediaItems()
            return
        }
        val idx = startIndex.coerceIn(0, items.lastIndex)
        currentQueueIndexSignal.value = idx
        currentItemSignal.value = items[idx]
        if (items[idx].durationMs > 0L) durationMsSignal.value = items[idx].durationMs
        val m3Items = items.map(::toMedia3Item)
        media3Player.setMediaItems(m3Items, idx, startPositionMs.coerceAtLeast(0L))
        media3Player.prepare()
    }

    override fun play() {
        if (released) return
        media3Player.play()
    }

    override fun pause() {
        if (released) return
        media3Player.pause()
    }

    override fun togglePlayPause() {
        if (released) return
        if (media3Player.isPlaying) media3Player.pause() else media3Player.play()
    }

    override fun seekTo(positionMs: Long) {
        if (released) return
        val dur = durationMsSignal.peek()
        val clamped = if (dur > 0L) positionMs.coerceIn(0L, dur) else positionMs.coerceAtLeast(0L)
        media3Player.seekTo(clamped)
        positionMsSignal.value = clamped
    }

    override fun seekBy(deltaMs: Long) {
        seekTo(positionMsSignal.peek() + deltaMs)
    }

    override fun skipToNext(): Boolean {
        if (released || !media3Player.hasNextMediaItem()) return false
        media3Player.seekToNextMediaItem()
        return true
    }

    override fun skipToPrevious(): Boolean {
        if (released || !media3Player.hasPreviousMediaItem()) return false
        media3Player.seekToPreviousMediaItem()
        return true
    }

    override fun setSpeed(speed: Float) {
        if (released) return
        val clamped = speed.coerceIn(0.25f, 4f)
        media3Player.setPlaybackSpeed(clamped)
        playbackSpeedSignal.value = clamped
    }

    override fun setVolume(volume: Float) {
        if (released) return
        val clamped = volume.coerceIn(0f, 1f)
        if (clamped > 0f) savedUnmutedVolume = clamped
        media3Player.volume = clamped
        volumeSignal.value = clamped
        isMutedSignal.value = clamped <= 0f
    }

    override fun setMuted(muted: Boolean) {
        if (released) return
        isMutedSignal.value = muted
        if (muted) {
            val cur = media3Player.volume
            if (cur > 0f) savedUnmutedVolume = cur
            media3Player.volume = 0f
            volumeSignal.value = 0f
        } else {
            val restored = savedUnmutedVolume.coerceIn(0.01f, 1f)
            media3Player.volume = restored
            volumeSignal.value = restored
        }
    }

    override fun selectTrack(track: TrackInfo) {
        if (released) return
        val groups = media3Player.currentTracks.groups
        for (groupIdx in groups.indices) {
            val group = groups[groupIdx]
            for (trackIdx in 0 until group.length) {
                if (trackId(groupIdx, trackIdx) == track.id) {
                    val updatedParams =
                        media3Player.trackSelectionParameters
                            .buildUpon()
                            .setOverrideForType(
                                TrackSelectionOverride(group.mediaTrackGroup, trackIdx)
                            )
                            .build()
                    media3Player.trackSelectionParameters = updatedParams
                    return
                }
            }
        }
    }

    override fun release() {
        if (released) return
        released = true
        requestedClock = null
        media3Player.removeListener(listener)
        isPlayingSignal.value = false
        playbackStateSignal.value = PlaybackState.Idle
        if (releaseUnderlyingOnRelease) {
            media3Player.release()
        }
    }

    private fun syncPositionFromPlayer() {
        positionMsSignal.value = media3Player.currentPosition.coerceAtLeast(0L)
        bufferedPositionMsSignal.value = media3Player.bufferedPosition.coerceAtLeast(0L)
    }

    private fun scheduleTickIfNeeded() {
        if (released || !isPlayingSignal.peek() || !ownerActive) return
        val clock = Motion.clock ?: return
        if (requestedClock === clock) return
        requestedClock = clock
        clock.requestFrame(onFrame)
    }

    private companion object {
        fun normalizeDuration(durationMs: Long): Long =
            if (durationMs == C.TIME_UNSET || durationMs < 0L) 0L else durationMs

        fun mapVideoSize(size: Media3VideoSize): VideoSize =
            VideoSize(size.width, size.height, size.pixelWidthHeightRatio)

        fun mapPlaybackState(state: Int, error: PlaybackException?): PlaybackState {
            if (error != null) {
                return PlaybackState.Error(
                    MediaError(
                        code = error.errorCode,
                        message = error.message ?: error.errorCodeName,
                        isRecoverable = false,
                        cause = error,
                    )
                )
            }
            return when (state) {
                Player.STATE_BUFFERING -> PlaybackState.Buffering
                Player.STATE_READY -> PlaybackState.Ready
                Player.STATE_ENDED -> PlaybackState.Ended
                else -> PlaybackState.Idle
            }
        }

        fun toMedia3Item(item: MediaItem): Media3Item {
            val metaBuilder =
                MediaMetadata.Builder().setTitle(item.title).setSubtitle(item.subtitle)
            item.artworkUri?.let { metaBuilder.setArtworkUri(Uri.parse(it)) }
            val builder =
                Media3Item.Builder()
                    .setMediaId(item.id)
                    .setUri(item.uri)
                    .setMediaMetadata(metaBuilder.build())
            item.mimeType?.let { builder.setMimeType(it) }
            return builder.build()
        }

        fun fromMedia3Item(item: Media3Item): MediaItem =
            MediaItem(
                id = item.mediaId,
                uri = item.localConfiguration?.uri?.toString().orEmpty(),
                title = item.mediaMetadata.title?.toString().orEmpty(),
                subtitle = item.mediaMetadata.subtitle?.toString().orEmpty(),
                artworkUri = item.mediaMetadata.artworkUri?.toString(),
                mimeType = item.localConfiguration?.mimeType,
            )

        fun trackId(groupIdx: Int, trackIdx: Int): String = "$groupIdx:$trackIdx"

        fun mapTracks(tracks: Tracks): List<TrackInfo> {
            val out = ArrayList<TrackInfo>()
            for (groupIdx in tracks.groups.indices) {
                val group = tracks.groups[groupIdx]
                val type =
                    when (group.type) {
                        C.TRACK_TYPE_VIDEO -> TrackType.Video
                        C.TRACK_TYPE_AUDIO -> TrackType.Audio
                        C.TRACK_TYPE_TEXT -> TrackType.Text
                        else -> continue
                    }
                for (trackIdx in 0 until group.length) {
                    val format = group.getTrackFormat(trackIdx)
                    val label =
                        format.label
                            ?: if (type == TrackType.Video && format.height > 0) "${format.height}p"
                            else format.language ?: "${type.name} ${trackIdx + 1}"
                    out +=
                        TrackInfo(
                            id = trackId(groupIdx, trackIdx),
                            type = type,
                            label = label,
                            language = format.language,
                            selected = group.isTrackSelected(trackIdx),
                            bitrate = format.bitrate.coerceAtLeast(0),
                            width = format.width.coerceAtLeast(0),
                            height = format.height.coerceAtLeast(0),
                        )
                }
            }
            return out
        }
    }
}

/** Internal test helper wrapping a custom ExoPlayer/Player instance for unit testing. */
internal fun CrowPlayer.Companion.wrapInternal(
    player: Player,
    owner: Owner? = null,
    releaseOnDispose: Boolean = false,
): CrowPlayer =
    Media3CrowPlayer(
        media3Player = player,
        owner = owner,
        releaseUnderlyingOnRelease = releaseOnDispose,
    )
