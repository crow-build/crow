@file:OptIn(crow.signals.SignalInspection::class)

package crow.media

import crow.signals.Reactivity
import crow.signals.Scheduler
import crow.signals.externalSignal
import crow.signals.root
import crow.signals.subscriberCount
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class CrowMediaCoreTest {
    @BeforeTest
    fun setUp() {
        Reactivity.scheduler = Scheduler.Manual
    }

    @Test
    fun testCrowPlayerStateMachineQueueTracksVolumeAndErrors() {
        val ep1 =
            MediaItem(
                id = "ep1",
                uri = "https://example.com/1.mp4",
                title = "Ep 1",
                durationMs = 60_000L,
            )
        val ep2 =
            MediaItem(
                id = "ep2",
                uri = "https://example.com/2.mp4",
                title = "Ep 2",
                durationMs = 90_000L,
            )
        val player = TestCrowPlayer()

        assertEquals(PlaybackState.Idle, player.playbackState.value)
        assertFalse(player.isPlaying.value)
        assertNull(player.currentItem.value)

        player.setQueue(listOf(ep1, ep2), startIndex = 0, startPositionMs = 5_000L)
        assertEquals(PlaybackState.Ready, player.playbackState.value)
        assertEquals(ep1, player.currentItem.value)
        assertEquals(0, player.currentQueueIndex.value)
        assertEquals(5_000L, player.positionMs.value)
        assertEquals(60_000L, player.durationMs.value)

        // Advance does nothing while paused.
        player.advanceBy(10_000L)
        assertEquals(5_000L, player.positionMs.value)

        // Play + playback speed scales advanceBy.
        player.play()
        assertTrue(player.isPlaying.value)
        player.setSpeed(2f)
        player.advanceBy(10_000L)
        assertEquals(25_000L, player.positionMs.value)

        // Advance past duration transitions to Ended and stops playing.
        player.advanceBy(25_000L)
        assertEquals(60_000L, player.positionMs.value)
        assertEquals(PlaybackState.Ended, player.playbackState.value)
        assertFalse(player.isPlaying.value)

        // Playing from Ended restarts at 0.
        player.play()
        assertEquals(0L, player.positionMs.value)
        assertEquals(PlaybackState.Ready, player.playbackState.value)
        assertTrue(player.isPlaying.value)

        // Seek & clamping.
        player.seekBy(12_000L)
        assertEquals(12_000L, player.positionMs.value)
        player.seekBy(-50_000L)
        assertEquals(0L, player.positionMs.value)
        player.seekTo(999_999L)
        assertEquals(60_000L, player.positionMs.value)

        // Queue navigation.
        assertTrue(player.skipToNext())
        assertEquals(ep2, player.currentItem.value)
        assertEquals(1, player.currentQueueIndex.value)
        assertFalse(player.skipToNext())
        assertTrue(player.skipToPrevious())
        assertEquals(ep1, player.currentItem.value)
        assertFalse(player.skipToPrevious())

        // Volume & mute preserve unmuted volume.
        player.setVolume(0.75f)
        assertEquals(0.75f, player.volume.value)
        assertFalse(player.isMuted.value)
        player.setMuted(true)
        assertTrue(player.isMuted.value)
        assertEquals(0f, player.volume.value)
        player.setMuted(false)
        assertFalse(player.isMuted.value)
        assertEquals(0.75f, player.volume.value)

        // Track selection updates only matching TrackType.
        val v720 =
            TrackInfo("v720", TrackType.Video, "720p", selected = true, width = 1280, height = 720)
        val v1080 =
            TrackInfo(
                "v1080",
                TrackType.Video,
                "1080p",
                selected = false,
                width = 1920,
                height = 1080,
            )
        val aEn = TrackInfo("aEn", TrackType.Audio, "English", language = "en", selected = true)
        player.setTracks(listOf(v720, v1080, aEn))
        player.selectTrack(v1080)
        val selectedIds = player.tracks.value.filter { it.selected }.map { it.id }.toSet()
        assertEquals(setOf("v1080", "aEn"), selectedIds)

        // Error state halts playback.
        player.emitError(code = 404, message = "Stream not found", isRecoverable = true)
        assertFalse(player.isPlaying.value)
        val err = player.playbackState.value as PlaybackState.Error
        assertEquals(404, err.error.code)
        assertEquals("Stream not found", err.error.message)
        assertTrue(err.error.isRecoverable)

        // Release is idempotent.
        player.release()
        assertTrue(player.isReleased)
        assertEquals(PlaybackState.Idle, player.playbackState.value)
    }

    @Test
    fun chapterSnappingCurrentChapterAndTimeFormatting() {
        val chapters =
            listOf(
                Chapter("c1", "Intro", 0L, 30_000L),
                Chapter("c2", "Demo", 30_000L, 90_000L),
                Chapter("c3", "Q&A", 90_000L, 120_000L),
            )
        val (snappedMs, snappedChapter) = snapToChapter(31_500L, chapters, thresholdMs = 2_000L)
        assertEquals(30_000L, snappedMs)
        assertEquals("Demo", snappedChapter?.title)

        val (unsnappedMs, unsnappedChapter) = snapToChapter(45_000L, chapters, thresholdMs = 2_000L)
        assertEquals(45_000L, unsnappedMs)
        assertNull(unsnappedChapter)

        val player =
            TestCrowPlayer(MediaItem("m1", "https://example.com/v.mp4", durationMs = 120_000L))
        player.setChapters(chapters)
        player.seekTo(35_000L)
        assertEquals("Demo", player.currentChapter()?.title)

        assertEquals("0:05", formatMediaTime(5_000L))
        assertEquals("1:05", formatMediaTime(65_000L))
        assertEquals("1:02:03", formatMediaTime(3_723_000L))
    }

    @Test
    fun mediaRuntimeTracksActivePlayerAndReleasesOnClose() {
        val created = ArrayList<TestCrowPlayer>()
        val runtime = CrowMediaRuntime {
            TestCrowPlayer().also { created += it }
        }
        val p1 = runtime.getOrCreate("podcast", makeActive = true)
        val p2 = runtime.getOrCreate("trailer", makeActive = false)
        assertSame(p1, runtime.getOrCreate("podcast", makeActive = false))
        assertSame(p1, runtime.activePlayer.value)
        assertEquals("podcast", runtime.activeKey.value)

        runtime.setActive("trailer")
        assertSame(p2, runtime.activePlayer.value)
        assertEquals("trailer", runtime.activeKey.value)

        runtime.release("trailer")
        assertTrue(created[1].isReleased)
        assertFalse(created[0].isReleased)
        assertSame(p1, runtime.activePlayer.value)

        runtime.close()
        assertTrue(created[0].isReleased)
        assertNull(runtime.activePlayer.value)
        assertTrue(runtime.keys().isEmpty())
    }

    @Test
    fun playerControlsScopeScrubsSnapsAndAutoHidesInPip() = root { dispose ->
        val player =
            TestCrowPlayer(MediaItem("m1", "https://example.com/v.mp4", durationMs = 100_000L))
        player.setChapters(
            listOf(Chapter("c1", "Act I", 0L, 50_000L), Chapter("c2", "Act II", 50_000L, 100_000L))
        )
        player.setBufferedPositionMs(60_000L)
        val inPip = externalSignal(false)
        val scope = PlayerControlsScope(player = player, inPipRead = inPip)

        assertTrue(scope.isControlsVisible.value)
        inPip.value = true
        assertFalse(scope.isControlsVisible.value)
        inPip.value = false
        assertTrue(scope.isControlsVisible.value)

        scope.beginScrub(10_000L)
        assertTrue(scope.isScrubbing.value)
        scope.updateScrub(51_000L, snapToChapters = true, chapterSnapThresholdMs = 2_000L)
        assertEquals(50_000L, scope.scrubPositionMs.value)
        assertEquals("Act II", scope.snappedChapter.value?.title)
        assertEquals(0.5f, scope.progressFraction.value)
        assertEquals(0.6f, scope.bufferedFraction.value)

        scope.commitScrub()
        assertFalse(scope.isScrubbing.value)
        assertEquals(50_000L, player.positionMs.value)

        // Pinch gesture hysteresis.
        val gestureState = VideoGestureState()
        assertEquals(VideoContentScale.Fit, gestureState.contentScale.value)
        assertEquals(VideoContentScale.Crop, gestureState.applyPinchScale(1.25f))
        assertEquals(VideoContentScale.Crop, gestureState.applyPinchScale(1.0f))
        assertEquals(VideoContentScale.Fit, gestureState.applyPinchScale(0.8f))

        dispose()
        assertEquals(0, subscriberCount(player.positionMs))
        assertEquals(0, subscriberCount(inPip))
    }
}
