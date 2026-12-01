# Proposal: `crow-media` — Declarative Audio/Video Playback, Seamless Fullscreen & PiP

Status: proposal (ready for maintainer review) · Module: `:crow-media` (reactive `CrowPlayer` contract + encapsulated Media3/ExoPlayer engine for Android) · Extends: [ROADMAP.md](../ROADMAP.md) ("Media, done like iOS")

---

## 1. Prior art, stated fairly

Android media apps commonly coordinate three separate concerns: bridging `Media3`/`ExoPlayer` listeners into UI state, keeping surfaces attached across Activity or orientation switches for fullscreen, and wiring `MediaSessionService` + PiP controls.

| Capability | Typical Android setup (Media3 `PlayerView` + Compose) | Crow's approach |
|---|---|---|
| **Reactive playback UI** | Manual `Player.Listener` + polling `LaunchedEffect` loop writing `MutableState` → recomposes scrubber/controls 60×/s | Playback position, buffered fraction, playing state, tracks, and chapters are `Lane.Immediate` external signals; scrubbing updates only the scrubber node's draw/layer phase with **zero recomposition**. |
| **Inline ↔ Fullscreen** | Often launches a second `Activity` or swaps `AndroidView`, risking a black frame or decoder re-init | Single `CrowPlayer` instance bound across routes/overlays via `Modifier.sharedElement(key)` + `WindowController` orientation/system-bars/keep-screen-on: **zero rebuffer, predictive back out of fullscreen**. |
| **Background audio & MediaSession** | Boilerplate `MediaSessionService` + `MediaController` async bind + ViewModel coupling | Attached to `ProcessHost` via `ProcessKey<MediaRuntime>` (`crow-runtime`): survives Activity recreation, exposes reactive `nowPlaying` signals directly to both in-app mini-players and Android notification/lock-screen controls. |
| **PiP & Glass controls** | Manual `setPictureInPictureParams` source-rect math + opaque Material overlays | Auto-computes `sourceRectHint` from `VideoSurface`'s `onGloballyPositioned` bounds; ships optional Lens Liquid Glass transport controls (`crow-media-lens` or composable slots). |

---

## 2. What it looks like

```kotlin
// 1. Acquire a process-scoped or screen-scoped player
val player = rememberMediaPlayer(
    key = "featured-video",           // optional: survives screen pop / feeds mini-player
    backgroundAudio = true,           // binds to ProcessHost MediaSessionService
)

// 2. Inline player that morphs seamlessly into fullscreen & PiP
@Ui fun VideoCard(media: MediaItem, player: CrowPlayer) {
    var fullscreen by saved(false)

    Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).sharedElement("video:${media.id}")) {
        VideoSurface(
            player = player,
            surfaceType = VideoSurfaceType.Texture, // TextureView: clips, glass overlays, sharedElement flights
            modifier = Modifier.fillMaxSize(),
        )
        VideoGestures(
            player = player,
            onDoubleTapSeek = 10.seconds,
            onPinchZoom = true,
        )
        PlayerControlsOverlay(
            player = player,
            onToggleFullscreen = { fullscreen = !fullscreen },
        )
    }

    if (fullscreen) {
        FullscreenVideoOverlay(
            sharedKey = "video:${media.id}",
            player = player,
            onDismiss = { fullscreen = false },
        )
    }
}
```

---

## 3. Architecture & Semantics

### 3.1 Module split & Core Independence
- `:crow-media` depends on `:crow-signals`, `:crow-runtime`, `:crow-motion`, `:crow-ui`, and `androidx.media3:media3-exoplayer` + `media3-session` (optional codec extensions like `media3-exoplayer-hls` / `dash` declared by the app).
- Core modules (`crow-signals`, `crow-runtime`, `crow-ui`) **never** depend on `crow-media` (`checkCoreIndependence` remains green).
- Default player chrome is headless (`PlayerControlsScope` + unstyled primitives); Lens glass controls or Material 3 controls are thin optional wrappers.

### 3.2 Reactive `CrowPlayer` State Surface
Every observable property is a fine-grained signal on `Lane.Immediate` (never held by route transitions):
- `playbackState: Read<PlaybackState>` (`Idle`, `Buffering`, `Ready`, `Ended`, `Error(MediaError)`)
- `isPlaying: Read<Boolean>`
- `positionMs: Read<Long>` (driven by `Motion.clock` / Choreographer while playing and `Owner.isActive`, paused automatically while dormant or paused — zero idle timers)
- `durationMs: Read<Long>`, `bufferedPositionMs: Read<Long>`
- `videoSize: Read<VideoSize>`, `playbackSpeed: Read<Float>`, `volume: Read<Float>`, `isMuted: Read<Boolean>`
- `currentItem: Read<MediaItem?>`, `queue: Read<List<MediaItem>>`, `chapters: Read<List<Chapter>>`, `cues: Read<List<SubtitleCue>>`
- Commands: `setMediaItem`, `setQueue`, `play`, `pause`, `togglePlayPause`, `seekTo(ms)`, `seekBy(deltaMs)`, `setSpeed`, `selectTrack`, `release`.

### 3.3 `SurfaceView` vs `TextureView` & `sharedElement` Strategy
A key constraint verified in `crow-ui`: `NativeViewNode` draws via `host.drawNativeChildInTree(view, canvas, left, top)` and `sharedElement` flights draw via `node.platformDrawSelf(canvas, 0f, 0f)` into `hostOverlays`.
- **`VideoSurfaceType.Texture` (default for inline cards, rounded corners, glass overlays, and `sharedElement` transitions):** backed by Android `TextureView`. Renders into the display list / Canvas cleanly, so rounded clipping, Liquid Glass controls above the video, and `sharedElement` flights between inline ↔ fullscreen ↔ mini-player work with **zero black frame and zero decoder restart** (the `CrowPlayer` hands its `Surface` smoothly between the two `VideoSurface` nodes via a ref-counted `SurfaceOwner` token).
- **`VideoSurfaceType.Surface` (explicit opt-in for DRM / Widevine L1 / HDR10+ / 4K60 power-critical fullscreen):** backed by `SurfaceView`. Disables canvas `platformDrawSelf` snapshotting during flights and instead animates a host-synchronized bounds/reparent frame, documenting the hardware-overlay trade-off honestly.

### 3.4 Fullscreen, Window Controls & Predictive Back
`FullscreenVideoOverlay` mounts in Crow's `Overlay` layer (no Activity switch!) and composes existing `crow-runtime` / `crow-ui` window APIs:
- `KeepScreenOn(enabled = player.isPlaying.value)` (`WindowController.registerKeepScreenOn`)
- `ScreenOrientation(OrientationLock.Landscape)` (`WindowController.registerOrientation`, auto-restored on exit)
- `SystemBars(visible = controlsVisible)` (immersive bars synced to controls HUD)
- `onBack(preview = ...)` predictive back: swiping back shrinks and tracks the fullscreen surface back toward the inline card's rect, cancelling smoothly or committing back to inline playback without dropping a frame.

### 3.5 Process-Lifetime Background Audio & MediaSession (`ProcessHost`)
- `val MediaProcessKey = ProcessKey<CrowMediaRuntime>("crow.media.runtime")` attached to `ProcessHost` (`crow-runtime`).
- On Android, `CrowMediaSessionService` (a `MediaSessionService` subclass) retrieves `applicationContext.crowProcessHost?.get(MediaProcessKey)` directly — zero static singletons, zero Activity leaks, works even when the UI process restarts from a notification tap.
- `CrowManifestModel` (in `build-logic` `crow.app`) gets a clean contributor hook (`crowMedia { backgroundAudio = true; pictureInPicture = true }`) that appends the `FOREGROUND_SERVICE_MEDIA_PLAYBACK` permission, `<service android:foregroundServiceType="mediaPlayback">` + `MEDIA_SESSION` intent-filter, and `android:supportsPictureInPicture="true"` on the generated Activity.

### 3.6 Picture-in-Picture (PiP)
- Extend `CrowActivity` (in `crow-ui`) with a small, zero-Media3 PiP seam on `AppHost` / `WindowController`:
  - `isInPictureInPicture: Read<Boolean>`
  - `registerPipConfig(owner, PipConfig(enabled, aspectRatio, sourceRect, actions))`
- `crow-media` feeds `VideoSurface`'s live `onGloballyPositioned` rect, `videoSize` aspect ratio, and play/pause/skip `RemoteAction`s into `registerPipConfig`. Swiping home while playing enters PiP smoothly with zero jump (`setAutoEnterEnabled(true)` on API 31+), and `VideoSurface` hides full chrome automatically while `isInPictureInPicture.value` is `true`.

### 3.7 Gestures, Captions, Chapters & Scrubber Thumbnails
- `VideoGestures`: horizontal drag to scrub (with preview timestamp + chapter snap + optional storyboard thumbnail strip via `crow-image`), double-tap left/right to seek ±10s with animated ripple/icon feedback, vertical right/left edge drag for volume/brightness, pinch to toggle `ContentScale.Fit` ↔ `Crop`.
- `SubtitleOverlay`: renders `player.cues` as native Crow `Text` nodes with user captioning-style preferences (no `SubtitleView` View overhead).

---

## 4. What Crow adds that the others can't express

- **Single-Activity, zero-rebuffer fullscreen & mini-player:** Shared-element transitions morph the live playing `TextureView` between feed, detail, mini-player bar, and fullscreen overlay with predictive back.
- **Process-native media state without `MediaController` boilerplate:** `ProcessKey` lets UI screens read `player.positionMs` and `player.isPlaying` directly as reactive signals while `MediaSessionService` shares the exact same `CrowMediaRuntime`.
- **Zero-recomposition scrubbers & glass HUDs:** Position ticks at 60–120 Hz touch only the scrubber's `drawBehind` reaction and timestamp `TextNode`, leaving the rest of the screen completely untouched.

---

## 5. Performance and build targets

| Metric | Target |
|---|---|
| Inline ↔ Fullscreen transition frame drops (SD 695, 120 Hz) | **0 dropped video frames**, **0 decoder re-inits** |
| Scrubber + timestamp update cost per frame during playback | **0 component mounts**, **0 layout passes** (draw/layer phase only) |
| Idle frame callbacks while paused or covered (`!owner.isActive`) | **0 callbacks/sec** |
| Core dependency check (`gradle checkCoreIndependence`) | **Pass** (Media3 isolated strictly inside `:crow-media`) |

---

## 6. Interop and migration

- Apps can wrap an existing `ExoPlayer` instance (`CrowPlayer.wrap(exoPlayer)`) for gradual migration without rewriting custom `DataSource.Factory`, DRM, or analytics pipelines.
- `TestCrowPlayer` implements `CrowPlayer` in pure Kotlin with deterministic time stepping so player UIs, gesture overlays, chapter markers, and fullscreen transitions are 100% testable in `crow-ui-test` headless tests with zero Android device needed.

---

## 7. v1 scope and plan

- **Phase M1 (Core player + Android Media3 + Seamless Fullscreen):** `CrowPlayer` API + `TestCrowPlayer`, Media3 `ExoPlayer` backend, `VideoSurface` (`Texture` + `Surface`), `VideoGestures`, `SubtitleOverlay`, `FullscreenVideoOverlay` with `sharedElement` + predictive back + `KeepScreenOn`/`ScreenOrientation`.
- **Phase M2 (Background audio & PiP):** `ProcessKey<CrowMediaRuntime>`, `CrowMediaSessionService`, `CrowActivity` PiP seam (`isInPictureInPicture`, `registerPipConfig`), and `crow.app` manifest contributor hook.
- **Phase M3 (Polish):** Storyboard scrubber thumbnail strip via `crow-image` and optional Lens glass controls preset.
- **Later:** Cast / AirPlay routing, spatial audio metadata, offline download manager integration with `crow-store`.
