# Crow Media Playback (`crow-media`) Reference

Package: `crow.media` (`:crow-media`, Android library encapsulating Media3 `ExoPlayer` and `MediaSessionService` — no `media3-ui` or leaked Media3 types).

## 1. Manifest Configuration (`crow.jsonc`)

```jsonc
{
  "android": {
    "media": {
      "backgroundAudio": true,    // emits FOREGROUND_SERVICE, FOREGROUND_SERVICE_MEDIA_PLAYBACK, CrowMediaSessionService
      "pictureInPicture": true    // sets android:supportsPictureInPicture="true" on CrowMainActivity
    }
  },
  "dependencies": {
    "crow-media": "bom"
  }
}
```

`backgroundAudio` needs `crow-media` on the runtime classpath; without it both build paths fail (Android would crash on the missing `CrowMediaSessionService` only when playback starts).

## 2. `CrowPlayer` & `CrowMediaRuntime` (`ProcessHost` / Media3 Session)

- **`rememberMediaPlayer(key = null, backgroundAudio = false): CrowPlayer`** inside `@Ui`:
  - `key == null`: screen-scoped; released automatically via `onCleanup` when the enclosing `@Ui` owner disposes.
  - `key != null`: process-scoped on `ProcessHost` via `MediaProcessKey` (`CrowMediaRuntime`). Survives Activity recreation and route pops. When `backgroundAudio = true`, marks this player as `CrowMediaRuntime.activePlayer`, which `CrowMediaSessionService` observes reactively for lock-screen, Bluetooth/Auto, and notification media controls (zero static singletons).
- **Direct Android creation (outside `@Ui`):** `CrowPlayer.create(context, owner = null)`.
- **Reactive `Read<T>` properties on `CrowPlayer` (all `Lane.Immediate`):**
  `playbackState: Read<PlaybackState>` (`Idle`, `Buffering`, `Ready`, `Ended`, `Error(error: MediaError)`),
  `isPlaying: Read<Boolean>`, `positionMs: Read<Long>`, `durationMs: Read<Long>`, `bufferedPositionMs: Read<Long>`,
  `videoSize: Read<VideoSize>`, `playbackSpeed: Read<Float>`, `volume: Read<Float>`, `isMuted: Read<Boolean>`,
  `currentItem: Read<MediaItem?>`, `queue: Read<List<MediaItem>>`, `currentQueueIndex: Read<Int>`,
  `chapters: Read<List<Chapter>>`, `cues: Read<List<SubtitleCue>>`, `tracks: Read<List<TrackInfo>>`.
- **Helpers:** `player.currentChapter(): Chapter?`, `snapToChapter(targetMs, chapters, thresholdMs = 2_000L)`, `formatMediaTime(millis)`.

```kotlin
import crow.media.CrowPlayer
import crow.media.MediaItem
import crow.media.PlaybackState
import crow.media.formatMediaTime
import crow.media.rememberMediaPlayer

@Ui fun AudioBar(@Once track: MediaItem) {
    val player: CrowPlayer = rememberMediaPlayer(key = "audio", backgroundAudio = true)
    // Read player.positionMs.value, player.durationMs.value, player.isPlaying.value, player.playbackState.value
    // Control via player.setMediaItem(track), player.setQueue(items, startIndex, startPositionMs),
    // player.play(), player.pause(), player.togglePlayPause(), player.seekTo(ms), player.seekBy(deltaMs),
    // player.skipToNext(), player.skipToPrevious(), player.setSpeed(1.5f), player.setVolume(0.8f),
    // player.setMuted(true), player.selectTrack(trackInfo).
}
```

## 3. Video Surfaces, Subtitles, Gestures, Controls & Fullscreen

- **`VideoSurface(player, modifier, surfaceType = VideoSurfaceType.Texture, contentScale = VideoContentScale.Fit, enablePip = true)`:**
  - `VideoSurfaceType.Texture` (default, `TextureView`): supports rounded clipping, glass overlays, and zero-black-frame `Modifier.sharedElement` flights.
  - `VideoSurfaceType.Surface` (`SurfaceView`): explicit opt-in for Widevine L1 DRM, HDR10+, or 4K60 hardware overlay.
  - When `enablePip = true`, tracks window bounds and registers a stack-aware `PipConfig` (aspect ratio + play/pause/skip actions) on `LocalAppHost.current?.window`.
- **`SubtitleOverlay(player, modifier, style = SubtitleStyle())`:** Renders `player.cues` as native Crow `Text` nodes (no `SubtitleView`).
- **`VideoGestures(player, modifier, state = VideoGestureState(), ...)`:** Horizontal scrub + magnetic chapter snap, left/right double-tap seek (default `10.seconds`), left vertical brightness drag, right vertical volume drag, pinch-to-zoom `Fit` ↔ `Crop`.
- **`rememberPlayerControlsScope(player, ...)` & `PlayerControlsOverlay(...)`:** Provides `LocalPlayerControls: Context<PlayerControlsScope?>`; automatically hides controls whenever `isInPictureInPicture.value == true`. Exposes `displayPositionMs`, `progressFraction`, `bufferedFraction`, `activeChapter`, `beginScrub`/`updateScrub`/`commitScrub`/`cancelScrub`, `toggleControls`, `toggleFullscreen`, `toggleContentScale`, `enterPictureInPicture()`.
- **`FullscreenVideoOverlay(sharedKey, player, onDismiss, open = true, ...)`:** Single-Activity fullscreen overlay in Crow's host `Overlay` layer sharing the exact live `CrowPlayer` with `Modifier.sharedElement(sharedKey)`, `KeepScreenOn`, `ScreenOrientation`, `SystemBars`, and predictive back shrink-to-inline.

## 4. Testing with `TestCrowPlayer`

`TestCrowPlayer(initialItem = null, initialVideoSize = VideoSize(1920, 1080))` is a pure-Kotlin in-memory `CrowPlayer` (no ExoPlayer/codecs). Inject it directly into UI or pre-register it on `TestProcessHost`:

```kotlin
import crow.media.CrowMediaRuntime
import crow.media.MediaItem
import crow.media.MediaProcessKey
import crow.media.TestCrowPlayer

val player = TestCrowPlayer(MediaItem(id = "ep1", uri = "https://example.com/1.mp4", title = "Ep 1", durationMs = 120_000L))
val runtime = CrowMediaRuntime { player }.also { it.put("main", player, makeActive = true) }
testProcessHost.put(MediaProcessKey, runtime)

player.play()
player.advanceBy(15_000L)           // scaled by playbackSpeed; ends cleanly at durationMs
player.emitError(500, "Network")    // transitions to PlaybackState.Error
player.setCues(listOf(...))         // drives SubtitleOverlay
player.setChapters(listOf(...))     // drives currentChapter() & scrub snapping
```

## Exact Entry-Point Signatures (`crow.media`)

Generated from `crow-media/src/main/kotlin/crow/media` (`validate_skills.py` checks for drift; `--fix-signatures` rewrites).

<!-- media-signatures:start -->
```kotlin
fun CrowPlayer.currentChapter(): Chapter?
interface CrowPlayer
    fun setMediaItem(item: MediaItem, startPositionMs: Long = 0L)
    fun setQueue(items: List<MediaItem>, startIndex: Int = 0, startPositionMs: Long = 0L)
    fun play()
    fun pause()
    fun togglePlayPause()
    fun seekTo(positionMs: Long)
    fun seekBy(deltaMs: Long)
    fun skipToNext(): Boolean
    fun skipToPrevious(): Boolean
    fun setSpeed(speed: Float)
    fun setVolume(volume: Float)
    fun setMuted(muted: Boolean)
    fun selectTrack(track: TrackInfo)
    fun release()
fun FullscreenVideoOverlay(sharedKey: Any, player: CrowPlayer, onDismiss: () -> Unit, open: Boolean = true, surfaceType: VideoSurfaceType = VideoSurfaceType.Texture, orientationLock: OrientationLock = OrientationLock.Landscape, gestureState: VideoGestureState = VideoGestureState(), subtitleStyle: SubtitleStyle = SubtitleStyle(), controls: (@Ui PlayerControlsScope.() -> Unit)? = null)
fun snapToChapter(targetMs: Long, chapters: List<Chapter>, thresholdMs: Long = 2_000L): Pair<Long, Chapter?>
fun formatMediaTime(millis: Long): String
data class MediaItem(val id: String, val uri: String, val title: String = "", val subtitle: String = "", val artworkUri: String? = null, val durationMs: Long = 0L, val mimeType: String? = null, val extras: Map<String, String> = emptyMap())
data class Chapter(val id: String, val title: String, val startMs: Long, val endMs: Long)
data class SubtitleCue(val text: String, val startMs: Long = 0L, val endMs: Long = Long.MAX_VALUE, val positionFraction: Float? = null, val lineFraction: Float? = null)
data class TrackInfo(val id: String, val type: TrackType, val label: String, val language: String? = null, val selected: Boolean = false, val bitrate: Int = 0, val width: Int = 0, val height: Int = 0)
data class VideoSize(val width: Int = 0, val height: Int = 0, val pixelWidthHeightRatio: Float = 1f)
fun rememberMediaPlayer(key: String? = null, backgroundAudio: Boolean = false): CrowPlayer
class CrowMediaRuntime(val playerFactory: (key: String) -> CrowPlayer)
    fun getOrCreate(key: String, makeActive: Boolean = true): CrowPlayer
    fun get(key: String): CrowPlayer?
    fun put(key: String, player: CrowPlayer, makeActive: Boolean = true)
    fun setActive(key: String?)
    fun release(key: String)
    fun keys(): Set<String>
fun rememberPlayerControlsScope(player: CrowPlayer, onToggleFullscreen: () -> Unit = {}, initialControlsVisible: Boolean = true, initialContentScale: VideoContentScale = VideoContentScale.Fit, isFullscreen: Boolean = false): PlayerControlsScope
fun PlayerControlsOverlay(player: CrowPlayer, scope: PlayerControlsScope? = null, onToggleFullscreen: () -> Unit = {}, initialVisible: Boolean = true, content: @Ui PlayerControlsScope.() -> Unit)
class PlayerControlsScope(val player: CrowPlayer, val inPipRead: Read<Boolean>, val onToggleFullscreen: () -> Unit = {}, val onEnterPip: () -> Boolean = { false }, initialControlsVisible: Boolean = true, initialContentScale: VideoContentScale = VideoContentScale.Fit, isFullscreenInitial: Boolean = false)
    fun showControls()
    fun hideControls()
    fun toggleControls()
    fun beginScrub(initialMs: Long = player.positionMs.peek())
    fun updateScrub(targetMs: Long, snapToChapters: Boolean = true, chapterSnapThresholdMs: Long = 2_000L)
    fun commitScrub()
    fun cancelScrub()
    fun setContentScale(scale: VideoContentScale)
    fun toggleContentScale()
    fun setFullscreen(fullscreen: Boolean)
    fun toggleFullscreen()
    fun enterPictureInPicture(): Boolean
fun SubtitleOverlay(player: CrowPlayer, modifier: Modifier = Modifier.fillMaxSize(), style: SubtitleStyle = SubtitleStyle())
data class SubtitleStyle(val fontSize: Sp = 16.sp, val textColor: Int = 0xFFFFFFFF.toInt(), val backgroundColor: Int = 0xB3000000.toInt(), val cornerRadius: Dp = 6.dp, val horizontalPadding: Dp = 10.dp, val verticalPadding: Dp = 4.dp, val bottomMargin: Dp = 24.dp, val horizontalMargin: Dp = 16.dp)
class TestCrowPlayer(initialItem: MediaItem? = null, initialVideoSize: VideoSize = VideoSize(1920, 1080))
    fun advanceBy(deltaMs: Long)
    fun emitError(error: MediaError)
    fun emitError(code: Int, message: String, isRecoverable: Boolean = false)
    fun setPlaybackState(state: PlaybackState)
    fun setDurationMs(durationMs: Long)
    fun setBufferedPositionMs(bufferedMs: Long)
    fun setCues(cues: List<SubtitleCue>)
    fun setChapters(chapters: List<Chapter>)
    fun setVideoSize(size: VideoSize)
    fun setTracks(tracks: List<TrackInfo>)
fun VideoGestures(player: CrowPlayer, modifier: Modifier = Modifier.fillMaxSize(), state: VideoGestureState = VideoGestureState(), onDoubleTapSeek: Duration = 10.seconds, onPinchZoom: Boolean = true, snapToChapters: Boolean = true, chapterSnapThresholdMs: Long = 2_000L, scrubWindowMs: Long = 90_000L, onSingleTap: (() -> Unit)? = null, onVolumeChange: ((Float) -> Unit)? = null, onBrightnessChange: ((Float) -> Unit)? = null, onContentScaleChange: ((VideoContentScale) -> Unit)? = null)
class VideoGestureState(initialContentScale: VideoContentScale = VideoContentScale.Fit, initialBrightness: Float = 0.5f)
    fun setBrightness(value: Float)
    fun applyPinchScale(scaleFactor: Float): VideoContentScale
    fun toggleContentScale(): VideoContentScale
fun VideoSurface(player: CrowPlayer, modifier: Modifier = Modifier, surfaceType: VideoSurfaceType = VideoSurfaceType.Texture, contentScale: VideoContentScale = VideoContentScale.Fit, enablePip: Boolean = true)
```
<!-- media-signatures:end -->
