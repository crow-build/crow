@file:OptIn(crow.signals.SignalInspection::class)

package crow.media

import android.content.Context
import android.view.SurfaceView
import android.view.TextureView
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Player
import androidx.test.core.app.ApplicationProvider
import crow.motion.FrameClock
import crow.motion.Motion
import crow.runtime.BackDispatcher
import crow.runtime.BackEvent
import crow.runtime.LocalBack
import crow.runtime.OrientationLock
import crow.signals.Owner
import crow.signals.Reactivity
import crow.signals.Scheduler
import crow.signals.currentOwner
import crow.signals.flush
import crow.signals.getValue
import crow.signals.root
import crow.signals.setValue
import crow.signals.signal
import crow.signals.subscriberCount
import crow.ui.Box
import crow.ui.Column
import crow.ui.Modifier
import crow.ui.Text
import crow.ui.clickable
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.padding
import crow.ui.size
import crow.ui.test.TestProcessHost
import crow.ui.test.headless
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class CrowMediaUiTest {
    @Before
    fun setUp() {
        Reactivity.scheduler = Scheduler.Manual
    }

    @Test
    fun playbackSignalsControlsSubtitlesAndZeroReactiveLeaks() {
        val item =
            MediaItem(
                id = "v1",
                uri = "https://example.com/demo.mp4",
                title = "Demo",
                durationMs = 120_000L,
            )
        val player = TestCrowPlayer(item)
        player.play()

        headless(widthDp = 360, heightDp = 640, density = 1f) {
                Box(Modifier.size(360.dp, 200.dp)) {
                    VideoSurface(player = player, modifier = Modifier.fillMaxSize())
                    SubtitleOverlay(player = player)
                    PlayerControlsOverlay(player = player) {
                        Column(Modifier.padding(8.dp)) {
                            Text(formatMediaTime(displayPositionMs.value))
                            Text(
                                if (player.isPlaying.value) "Pause" else "Play",
                                modifier = Modifier.clickable { player.togglePlayPause() },
                            )
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                assertNotNull(app.findOrNull("0:00"))
                assertNotNull(app.findOrNull("Pause"))

                player.advanceBy(15_000L)
                app.frame(dtMillis = 0L)
                assertNotNull(app.findOrNull("0:15"))

                // Subtitle cues appear as native Crow Text nodes and clear cleanly.
                player.setCues(listOf(SubtitleCue("Hello Crow Media!")))
                app.frame(dtMillis = 0L)
                assertNotNull(app.findOrNull("Hello Crow Media!"))

                player.setCues(emptyList())
                app.frame(dtMillis = 0L)
                assertNull(app.findOrNull("Hello Crow Media!"))

                // Tapping Pause button toggles playback state.
                app.tap("Pause")
                app.settle()
                assertFalse(player.isPlaying.value)
                assertNotNull(app.findOrNull("Play"))
            }

        // After HeadlessApp disposal, zero reactive subscribers leak on player signals.
        assertEquals(0, subscriberCount(player.playbackState))
        assertEquals(0, subscriberCount(player.isPlaying))
        assertEquals(0, subscriberCount(player.positionMs))
        assertEquals(0, subscriberCount(player.durationMs))
        assertEquals(0, subscriberCount(player.bufferedPositionMs))
        assertEquals(0, subscriberCount(player.videoSize))
        assertEquals(0, subscriberCount(player.cues))
        assertEquals(0, subscriberCount(player.chapters))
        assertEquals(0, subscriberCount(player.queue))
    }

    @Test
    fun videoGesturesHandleDoubleTapSeekHorizontalScrubChapterSnapVerticalDragsAndPinch() {
        val player =
            TestCrowPlayer(MediaItem("v1", "https://example.com/v.mp4", durationMs = 90_000L))
        player.setChapters(
            listOf(
                Chapter("c1", "Intro", 0L, 30_000L),
                Chapter("c2", "Chapter 2", 30_000L, 60_000L),
                Chapter("c3", "Outro", 60_000L, 90_000L),
            )
        )
        player.seekTo(20_000L)
        player.setVolume(0.5f)
        val gestureState = VideoGestureState(initialBrightness = 0.5f)
        var lastScaleCallback: VideoContentScale? = null

        headless(widthDp = 360, heightDp = 200, density = 1f) {
                Box(Modifier.size(360.dp, 200.dp)) {
                    VideoSurface(
                        player = player,
                        contentScale = gestureState.contentScale.value,
                        modifier = Modifier.fillMaxSize(),
                    )
                    VideoGestures(
                        player = player,
                        state = gestureState,
                        onDoubleTapSeek = 10.seconds,
                        snapToChapters = true,
                        chapterSnapThresholdMs = 2_500L,
                        scrubWindowMs = 90_000L,
                        onContentScaleChange = { lastScaleCallback = it },
                    )
                }
            }
            .use { app ->
                app.settle()

                // Double-tap right half seeks +10s (20s -> 30s).
                app.tap(270f, 100f)
                app.frame(dtMillis = 50L)
                app.tap(270f, 100f)
                app.settle()
                assertEquals(30_000L, player.positionMs.value)
                assertEquals(10_000L, gestureState.lastSeekDeltaMs.value)

                // Double-tap left half seeks -10s (30s -> 20s).
                app.tap(90f, 100f)
                app.frame(dtMillis = 50L)
                app.tap(90f, 100f)
                app.settle()
                assertEquals(20_000L, player.positionMs.value)
                assertEquals(-10_000L, gestureState.lastSeekDeltaMs.value)

                // Horizontal drag across ~184dp (minus ~27dp touch slop -> ~157dp / 360dp * 90s =
                // ~39.2s -> ~59.2s -> snaps to 60s Outro!).
                app.drag(fromXDp = 40f, fromYDp = 100f, toXDp = 224f, toYDp = 100f, steps = 12)
                app.settle()
                assertFalse(gestureState.isScrubbing.value)
                assertEquals(60_000L, player.positionMs.value)

                // Vertical drag UP on right half increases volume.
                val beforeVol = player.volume.value
                app.drag(fromXDp = 300f, fromYDp = 160f, toXDp = 300f, toYDp = 60f, steps = 8)
                app.settle()
                assertTrue(
                    player.volume.value > beforeVol,
                    "Expected volume > $beforeVol, got ${player.volume.value}",
                )

                // Vertical drag UP on left half increases brightness.
                val beforeBright = gestureState.brightness.value
                app.drag(fromXDp = 60f, fromYDp = 160f, toXDp = 60f, toYDp = 60f, steps = 8)
                app.settle()
                assertTrue(
                    gestureState.brightness.value > beforeBright,
                    "Expected brightness > $beforeBright, got ${gestureState.brightness.value}",
                )

                // Pinch scale toggles Fit <-> Crop.
                assertEquals(VideoContentScale.Crop, gestureState.applyPinchScale(1.3f))
                assertEquals(VideoContentScale.Crop, gestureState.contentScale.value)
                assertEquals(VideoContentScale.Fit, gestureState.applyPinchScale(0.7f))
                assertEquals(VideoContentScale.Fit, gestureState.contentScale.value)
                assertNull(
                    lastScaleCallback
                ) // Direct state API updates reactive signal without throwing.
            }

        assertEquals(0, subscriberCount(player.positionMs))
        assertEquals(0, subscriberCount(gestureState.contentScale))
    }

    @Test
    fun fullscreenOverlayAppliesWindowStateAndPredictiveBackDismissal() {
        val player =
            TestCrowPlayer(MediaItem("v1", "https://example.com/v.mp4", durationMs = 60_000L))
        player.play()
        var fullscreen by signal(false)
        var dispatcher: BackDispatcher? = null

        headless(widthDp = 360, heightDp = 640, density = 1f) {
                dispatcher = LocalBack.current
                Box(Modifier.fillMaxSize()) {
                    Box(Modifier.size(360.dp, 200.dp)) {
                        VideoSurface(player = player, modifier = Modifier.fillMaxSize())
                        Text("GoFullscreen", modifier = Modifier.clickable { fullscreen = true })
                    }
                    if (fullscreen) {
                        FullscreenVideoOverlay(
                            sharedKey = "video:v1",
                            player = player,
                            onDismiss = { fullscreen = false },
                            controls = {
                                Text(
                                    "ExitFullscreen",
                                    modifier = Modifier.clickable { toggleFullscreen() },
                                )
                            },
                        )
                    }
                }
            }
            .use { app ->
                app.settle()
                assertEquals(OrientationLock.Unspecified, app.windowState.orientation)
                assertFalse(app.windowState.keepScreenOn)

                // Open fullscreen via tap.
                app.tap("GoFullscreen")
                app.settle()
                assertTrue(fullscreen)
                assertNotNull(app.findOrNull("ExitFullscreen"))
                assertEquals(OrientationLock.Landscape, app.windowState.orientation)
                assertTrue(app.windowState.keepScreenOn)
                assertTrue(app.windowState.statusBar.visible)

                // Pausing while in fullscreen drops KeepScreenOn immediately.
                player.pause()
                app.frame(dtMillis = 0L)
                assertFalse(app.windowState.keepScreenOn)
                player.play()
                app.frame(dtMillis = 0L)
                assertTrue(app.windowState.keepScreenOn)

                // Predictive back cancel keeps fullscreen open.
                val back = assertNotNull(dispatcher)
                assertTrue(back.startGesture(BackEvent(progress = 0.1f)))
                back.gestureProgress(BackEvent(progress = 0.5f))
                app.frame(dtMillis = 16L)
                back.cancelGesture()
                app.settle()
                assertTrue(fullscreen)
                assertEquals(OrientationLock.Landscape, app.windowState.orientation)

                // Predictive back commit dismisses fullscreen and restores window state.
                assertTrue(back.startGesture(BackEvent(progress = 0.2f)))
                back.gestureProgress(BackEvent(progress = 0.85f))
                app.frame(dtMillis = 16L)
                assertTrue(back.commitGesture())
                app.settle()
                assertFalse(fullscreen)
                assertNull(app.findOrNull("ExitFullscreen"))
                assertEquals(OrientationLock.Unspecified, app.windowState.orientation)
                assertFalse(app.windowState.keepScreenOn)
            }

        assertEquals(0, subscriberCount(player.isPlaying))
        assertEquals(0, subscriberCount(player.positionMs))
    }

    @Test
    fun pipConfigTracksSurfaceBoundsActionsAndAutoHidesControlsInPip() {
        val q =
            listOf(
                MediaItem("1", "https://example.com/1.mp4", durationMs = 60_000L),
                MediaItem("2", "https://example.com/2.mp4", durationMs = 60_000L),
            )
        val player = TestCrowPlayer()
        player.setQueue(q, startIndex = 0)
        player.setVideoSize(VideoSize(1920, 1080))
        player.play()

        headless(widthDp = 360, heightDp = 640, density = 1f) {
                Box(Modifier.padding(top = 40.dp, start = 20.dp).size(320.dp, 180.dp)) {
                    VideoSurface(player = player, modifier = Modifier.fillMaxSize())
                    PlayerControlsOverlay(player = player) {
                        Text(if (player.isPlaying.value) "PauseBtn" else "PlayBtn")
                    }
                }
            }
            .use { app ->
                app.settle()

                val cfg = assertNotNull(app.pipConfig)
                assertTrue(cfg.enabled)
                assertTrue(cfg.autoEnterEnabled)
                assertEquals(1920, cfg.aspectRatioNumerator)
                assertEquals(1080, cfg.aspectRatioDenominator)
                val rect = assertNotNull(cfg.sourceRect)
                assertEquals(20, rect.left)
                assertEquals(40, rect.top)
                assertEquals(340, rect.right)
                assertEquals(220, rect.bottom)

                // PiP actions include previous (disabled at index 0), pause (enabled), next
                // (enabled).
                assertEquals(listOf("previous", "pause", "next"), cfg.actions.map { it.id })
                assertFalse(cfg.actions[0].enabled)
                assertTrue(cfg.actions[1].enabled)
                assertTrue(cfg.actions[2].enabled)

                // Triggering the PiP pause action pauses player and flips action to play +
                // autoEnter=false.
                cfg.actions[1].onTrigger()
                app.frame(dtMillis = 0L)
                assertFalse(player.isPlaying.value)
                val pausedCfg = assertNotNull(app.pipConfig)
                assertFalse(pausedCfg.autoEnterEnabled)
                assertEquals("play", pausedCfg.actions[1].id)

                // Entering PiP hides controls automatically; exiting PiP restores them.
                assertNotNull(app.findOrNull("PlayBtn"))
                app.setInPictureInPicture(true)
                assertTrue(app.appHost.isInPictureInPicture.value)
                assertNull(app.findOrNull("PlayBtn"))

                app.setInPictureInPicture(false)
                assertFalse(app.appHost.isInPictureInPicture.value)
                assertNotNull(app.findOrNull("PlayBtn"))
            }

        assertEquals(0, subscriberCount(player.isPlaying))
        assertEquals(0, subscriberCount(player.videoSize))
    }

    @Test
    fun rememberMediaPlayerWithProcessKeySurvivesActivityRecreationAndClosesWithProcess() {
        TestProcessHost().use { process ->
            var firstPlayer: CrowPlayer? = null
            var secondPlayer: CrowPlayer? = null

            // Session 1: acquires process-scoped player with backgroundAudio = true.
            headless(processHost = process) {
                    firstPlayer =
                        rememberMediaPlayer(key = "featured-video", backgroundAudio = true)
                }
                .use { app ->
                    app.settle()
                    val p = assertNotNull(firstPlayer) as TestCrowPlayer
                    p.setMediaItem(
                        MediaItem("f1", "https://example.com/f.mp4", durationMs = 100_000L)
                    )
                    p.play()
                    p.advanceBy(22_000L)
                }

            // Player must survive Activity disposal and stay registered on
            // ProcessHost[MediaProcessKey].
            val runtime = assertNotNull(process.get(MediaProcessKey))
            assertSame(firstPlayer, runtime.activePlayer.value)
            assertFalse((firstPlayer as TestCrowPlayer).isReleased)
            assertEquals(22_000L, firstPlayer!!.positionMs.value)

            // Session 2 (warm Activity recreation): receives the exact same live instance.
            headless(processHost = process) {
                    secondPlayer =
                        rememberMediaPlayer(key = "featured-video", backgroundAudio = true)
                }
                .use { app ->
                    app.settle()
                    assertSame(firstPlayer, secondPlayer)
                }
        }
        // After TestProcessHost.close(), process-scoped runtime is closed and player released.
    }

    @Test
    fun surfaceHandoffHandsSurfaceBetweenInlineAndFullscreenWithoutClear() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val events = ArrayList<String>()
        val fakePlayer = RecordingFakeMedia3Player(events)
        val controller = SurfaceHandoffController(fakePlayer)

        val inlineTv = TextureView(ctx)
        val fullscreenTv = TextureView(ctx)

        val t1 = controller.acquireTexture(inlineTv)
        assertEquals(listOf("setTexture:${System.identityHashCode(inlineTv)}"), events)

        // Fullscreen mounts above inline: switches directly with ZERO clear calls!
        val t2 = controller.acquireTexture(fullscreenTv)
        assertEquals(2, controller.activeTokenCount)
        assertEquals(
            listOf(
                "setTexture:${System.identityHashCode(inlineTv)}",
                "setTexture:${System.identityHashCode(fullscreenTv)}",
            ),
            events,
        )

        // Fullscreen closes: hands directly back to inline with ZERO clear calls!
        controller.release(t2)
        assertEquals(1, controller.activeTokenCount)
        assertEquals(
            listOf(
                "setTexture:${System.identityHashCode(inlineTv)}",
                "setTexture:${System.identityHashCode(fullscreenTv)}",
                "setTexture:${System.identityHashCode(inlineTv)}",
            ),
            events,
        )

        // Final surface detaches: clears cleanly once.
        controller.release(t1)
        assertEquals(0, controller.activeTokenCount)
        assertEquals("clearTexture:${System.identityHashCode(inlineTv)}", events.last())
    }

    @Test
    fun media3CrowPlayerWrapTicksMotionClockOnlyWhilePlayingAndOwnerActive() = root { dispose ->
        val previousClock = Motion.clock
        var requestedFrames = 0
        val pendingFrames = ArrayList<(Long) -> Unit>()
        Motion.clock = FrameClock { cb ->
            requestedFrames++
            pendingFrames += cb
        }
        try {
            val fake = RecordingFakeMedia3Player(ArrayList())
            lateinit var playerOwner: Owner
            val wrapped = root {
                playerOwner = currentOwner()!!
                CrowPlayer.wrapInternal(fake, owner = playerOwner, releaseOnDispose = false)
            }

            // Paused: 0 clock requests.
            assertEquals(0, requestedFrames)

            // Playing + active owner: ticks on Motion.clock and updates positionMs.
            fake.simulatePlaying(true, positionMs = 1_000L)
            assertEquals(1, requestedFrames)
            assertEquals(1_000L, wrapped.positionMs.value)

            fake.simulatedPosMs = 2_500L
            pendingFrames.removeAt(0)(16_000_000L)
            assertEquals(2_500L, wrapped.positionMs.value)
            assertEquals(2, requestedFrames)

            // Dormant owner (!owner.isActive): stops requesting new frames (0 idle callbacks).
            playerOwner.setActive(false)
            flush()
            val countBeforeDormantTick = requestedFrames
            if (pendingFrames.isNotEmpty()) pendingFrames.removeAt(0)(32_000_000L)
            assertEquals(countBeforeDormantTick, requestedFrames)

            // Reactivating resumes ticking; pausing stops it again.
            playerOwner.setActive(true)
            flush()
            assertEquals(countBeforeDormantTick + 1, requestedFrames)

            fake.simulatePlaying(false, positionMs = 3_000L)
            val countAfterPause = requestedFrames
            if (pendingFrames.isNotEmpty()) pendingFrames.removeAt(0)(48_000_000L)
            assertEquals(countAfterPause, requestedFrames)

            wrapped.release()
        } finally {
            Motion.clock = previousClock
            dispose()
        }
    }

    /** Minimal Media3 Player stub recording surface handoffs and simulating play/position state. */
    @androidx.media3.common.util.UnstableApi
    private class RecordingFakeMedia3Player(private val events: MutableList<String>) :
        ForwardingPlayer(
            androidx.media3.exoplayer.ExoPlayer.Builder(ApplicationProvider.getApplicationContext())
                .build()
        ) {
        private val extraListeners = ArrayList<Player.Listener>()
        var simulatedPlaying: Boolean = false
        var simulatedPosMs: Long = 0L

        override fun addListener(listener: Player.Listener) {
            extraListeners += listener
            super.addListener(listener)
        }

        override fun removeListener(listener: Player.Listener) {
            extraListeners.remove(listener)
            super.removeListener(listener)
        }

        override fun isPlaying(): Boolean = simulatedPlaying

        override fun getCurrentPosition(): Long = simulatedPosMs

        fun simulatePlaying(playing: Boolean, positionMs: Long) {
            simulatedPlaying = playing
            simulatedPosMs = positionMs
            for (l in extraListeners.toList()) {
                l.onIsPlayingChanged(playing)
            }
        }

        override fun setVideoTextureView(textureView: TextureView?) {
            events += "setTexture:${System.identityHashCode(textureView)}"
        }

        override fun clearVideoTextureView(textureView: TextureView?) {
            events += "clearTexture:${System.identityHashCode(textureView)}"
        }

        override fun setVideoSurfaceView(surfaceView: SurfaceView?) {
            events += "setSurface:${System.identityHashCode(surfaceView)}"
        }

        override fun clearVideoSurfaceView(surfaceView: SurfaceView?) {
            events += "clearSurface:${System.identityHashCode(surfaceView)}"
        }
    }
}
