@file:OptIn(crow.signals.SignalInspection::class, crow.ui.node.InternalUiTestApi::class)

package crow.ui.test

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.view.accessibility.AccessibilityNodeProvider
import crow.runtime.onBack
import crow.signals.signal
import crow.signals.subscriberCount
import crow.ui.Box
import crow.ui.CircleShape
import crow.ui.Modifier
import crow.ui.SplashHold
import crow.ui.SystemBars
import crow.ui.Text
import crow.ui.background
import crow.ui.clickable
import crow.ui.clip
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.padding
import crow.ui.size
import crow.ui.splashTarget
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SplashOverlayHeadlessTest {

    private fun renderBitmap(app: HeadlessApp): Bitmap {
        val bmp = Bitmap.createBitmap(app.widthPx, app.heightPx, Bitmap.Config.ARGB_8888)
        app.host.draw(Canvas(bmp))
        return bmp
    }

    @Test
    fun heldSplashBlocksTouchesBackAndTalkBackThenPassesTouchesOnceExitBeginsWithZeroLeaks() {
        val ready = signal(false)
        var clicks = 0
        var backs = 0

        headless(
                widthDp = 360,
                heightDp = 640,
                density = 1f,
                splash =
                    HeadlessSplash(
                        backgroundColor = 0xFF101010.toInt(),
                        icon = ColorDrawable(0xFFFF0000.toInt()),
                    ),
            ) {
                SplashHold(until = { ready.value }, timeout = 3.seconds)
                onBack { backs++ }
                Box(Modifier.fillMaxSize().background(0xFFFFFFFF.toInt())) {
                    Box(Modifier.size(160.dp).clickable { clicks++ }) {
                        Text("Action")
                    }
                }
            }
            .use { app ->
                assertTrue(app.host.isSplashOverlayActive)
                assertTrue(app.appHost.window.isSplashHeld.value)

                // Frame 0 held: splash background + centered 192dp visible circle (radius 96dp)
                // clipped cleanly from the 288dp icon canvas.
                val heldBmp = renderBitmap(app)
                try {
                    // Center (180, 320): inside 192dp visible circle -> pure red icon.
                    assertEquals(0xFFFF0000.toInt(), heldBmp.getPixel(180, 320))
                    // 105px right of center (285, 320): inside 288dp canvas (radius 144) but
                    // OUTSIDE
                    // 192dp circle (radius 96) -> must be clipped to splash background!
                    assertEquals(0xFF101010.toInt(), heldBmp.getPixel(285, 320))
                    // Corner (10, 10): splash background covers the white screen beneath.
                    assertEquals(0xFF101010.toInt(), heldBmp.getPixel(10, 10))
                } finally {
                    heldBmp.recycle()
                }

                // While held: touches, back, and TalkBack focus are all blocked.
                app.tap(40f, 40f)
                assertEquals(0, clicks, "Touches must not reach content while splash is held")

                assertTrue(app.back(), "Back press must be swallowed while splash is held")
                assertEquals(0, backs, "Screen onBack must not fire while splash is held")

                val provider = app.host.accessibilityNodeProvider
                val hostInfo =
                    provider.createAccessibilityNodeInfo(AccessibilityNodeProvider.HOST_VIEW_ID)!!
                assertEquals(
                    0,
                    hostInfo.childCount,
                    "TalkBack must see zero content nodes while held",
                )
                assertTrue(
                    provider
                        .findAccessibilityNodeInfosByText(
                            "Action",
                            AccessibilityNodeProvider.HOST_VIEW_ID,
                        )
                        .orEmpty()
                        .isEmpty(),
                    "TalkBack search must find nothing beneath held splash",
                )

                // Release hold -> exit begins immediately and touches/back/TalkBack pass through!
                ready.value = true
                app.frame(dtMillis = 0L)
                assertFalse(app.appHost.window.isSplashHeld.value)
                assertTrue(
                    app.host.isSplashOverlayActive,
                    "Overlay should now be animating its exit",
                )

                // Step 2 frames into exit: touches pass through while overlay is still fading!
                app.frames(2)
                assertTrue(app.host.isSplashOverlayActive)
                app.tap(40f, 40f)
                assertEquals(1, clicks, "Touches must pass through once splash exit begins")

                assertTrue(app.back())
                assertEquals(1, backs, "Back must reach screen once splash exit begins")

                val afterReleaseInfo =
                    provider.createAccessibilityNodeInfo(AccessibilityNodeProvider.HOST_VIEW_ID)!!
                assertTrue(
                    afterReleaseInfo.childCount > 0,
                    "TalkBack tree must resume once exit begins",
                )

                // Settle exit completely -> overlay gone, zero reactive leaks!
                val settledFrames = app.settle()
                assertTrue(settledFrames > 0, "Exit should animate over multiple frames")
                assertFalse(app.host.isSplashOverlayActive)
                assertEquals(
                    0,
                    subscriberCount(ready),
                    "SplashHold signal must have zero subscribers",
                )
                assertEquals(
                    0,
                    subscriberCount(app.appHost.window.isSplashHeld),
                    "SplashOverlayController must detach its hold observer after exit",
                )
            }
    }

    @Test
    fun defaultSpringExitScalesAndFadesIconWhileDissolvingBackground() {
        headless(
                widthDp = 360,
                heightDp = 640,
                density = 1f,
                splash =
                    HeadlessSplash(
                        backgroundColor = 0xFF000000.toInt(),
                        icon = ColorDrawable(0xFFFF0000.toInt()),
                    ),
            ) {
                Box(Modifier.fillMaxSize().background(0xFFFFFFFF.toInt()))
            }
            .use { app ->
                assertTrue(app.host.isSplashOverlayActive)

                // Frame 0: black splash, 96px radius red circle at center (180, 320).
                val f0 = renderBitmap(app)
                try {
                    assertEquals(0xFF000000.toInt(), f0.getPixel(10, 10))
                    assertEquals(0xFFFF0000.toInt(), f0.getPixel(180, 320))
                    assertEquals(0xFF000000.toInt(), f0.getPixel(180 + 100, 320))
                } finally {
                    f0.recycle()
                }

                // Step into mid-exit: background is dissolving (gray blend) AND icon has scaled
                // past
                // 96px radius while fading (so x=180+100 now shows red tint > green/blue!).
                app.frames(8)
                assertTrue(app.host.isSplashOverlayActive)
                val mid = renderBitmap(app)
                try {
                    val corner = mid.getPixel(10, 10)
                    val cornerR = Color.red(corner)
                    assertTrue(
                        cornerR in 20..235,
                        "Background must dissolve mid-exit, got corner R=$cornerR",
                    )

                    val scaledEdge = mid.getPixel(180 + 100, 320)
                    assertTrue(
                        Color.red(scaledEdge) > Color.green(scaledEdge) + 5,
                        "Icon must scale outward beyond initial 96px radius during default exit, got ${Integer.toHexString(scaledEdge)}",
                    )
                } finally {
                    mid.recycle()
                }

                app.settle()
                assertFalse(app.host.isSplashOverlayActive)
                val done = renderBitmap(app)
                try {
                    assertEquals(0xFFFFFFFF.toInt(), done.getPixel(10, 10))
                    assertEquals(0xFFFFFFFF.toInt(), done.getPixel(180, 320))
                } finally {
                    done.recycle()
                }
            }
    }

    @Test
    fun solidColorSplashFadesBackgroundOnlyAndNeverDrawsAnIcon() {
        headless(
                widthDp = 360,
                heightDp = 640,
                density = 1f,
                splash =
                    HeadlessSplash(
                        backgroundColor = 0xFF0000FF.toInt(),
                        icon = null,
                    ),
            ) {
                Box(Modifier.fillMaxSize().background(0xFFFFFFFF.toInt()))
            }
            .use { app ->
                assertTrue(app.host.isSplashOverlayActive)
                val f0 = renderBitmap(app)
                try {
                    assertEquals(0xFF0000FF.toInt(), f0.getPixel(10, 10))
                    assertEquals(0xFF0000FF.toInt(), f0.getPixel(180, 320))
                } finally {
                    f0.recycle()
                }

                app.frames(5)
                assertTrue(app.host.isSplashOverlayActive)
                val mid = renderBitmap(app)
                try {
                    val corner = mid.getPixel(10, 10)
                    val center = mid.getPixel(180, 320)
                    assertEquals(
                        corner,
                        center,
                        "Solid-color splash must draw uniform background with no icon",
                    )
                    assertTrue(Color.red(corner) in 10..245, "Background must be fading mid-exit")
                } finally {
                    mid.recycle()
                }

                app.settle()
                assertFalse(app.host.isSplashOverlayActive)
            }
    }

    @Test
    fun sharedElementExitFliesFromVisibleCircleWithTrueCrossfadeAndRestoresTarget() {
        headless(
                widthDp = 360,
                heightDp = 640,
                density = 1f,
                splash =
                    HeadlessSplash(
                        backgroundColor = 0xFF000000.toInt(),
                        icon = ColorDrawable(0xFFFF0000.toInt()),
                        iconBackgroundColor = 0xFF222222.toInt(),
                    ),
            ) {
                Box(Modifier.fillMaxSize().background(0xFFFFFFFF.toInt())) {
                    Box(
                        Modifier.padding(start = 16.dp, top = 24.dp)
                            .size(48.dp)
                            .clip(CircleShape)
                            .background(0xFF0000FF.toInt(), CircleShape)
                            .splashTarget()
                    )
                }
            }
            .use { app ->
                assertTrue(app.host.isSplashOverlayActive)

                // Frame 0 with iconBackgroundColor uses 240dp canvas / 160dp visible circle (radius
                // 80dp).
                val f0 = renderBitmap(app)
                try {
                    // Inside 80dp circle: red icon.
                    assertEquals(0xFFFF0000.toInt(), f0.getPixel(180, 320))
                    // Outside 80dp circle (85px from center): splash background black (proving
                    // 160dp clip!).
                    assertEquals(0xFF000000.toInt(), f0.getPixel(180 + 85, 320))
                } finally {
                    f0.recycle()
                }

                // Advance to mid-flight (~t ≈ 0.44, crossfadeT ≈ 0.43).
                app.frames(6)
                assertTrue(app.host.isSplashOverlayActive)
                val mid = renderBitmap(app)
                try {
                    // Target node's real place (40, 48) must NOT be showing pure blue yet (hidden
                    // during flight).
                    val atDest = mid.getPixel(40, 48)
                    val atCorner = mid.getPixel(350, 630)
                    assertEquals(
                        atCorner,
                        atDest,
                        "Destination target node must stay hidden during shared-element flight (no double icon)",
                    )

                    // Find the flying rect somewhere along the segment from center (180, 320) to
                    // dest (40, 48).
                    var foundCrossfade = false
                    for (step in 1..19) {
                        val f = step / 20f
                        val px = (180f + (40f - 180f) * f).toInt()
                        val py = (320f + (48f - 320f) * f).toInt()
                        val c = mid.getPixel(px, py)
                        val r = Color.red(c)
                        val g = Color.green(c)
                        val b = Color.blue(c)
                        // True crossfade: source fades OUT (1 - crossfadeT) while target fades IN
                        // (crossfadeT), so both red and blue contribute visibly AND the underlying
                        // gray background shines through in green (g >= 15; an opaque source would
                        // overwrite green to 0).
                        if (r > g + 25 && b > g + 25 && r < 245 && b < 245 && g >= 15) {
                            foundCrossfade = true
                            break
                        }
                    }
                    assertTrue(
                        foundCrossfade,
                        "Shared-element flight must render true crossfade (red->blue) along flight path",
                    )
                } finally {
                    mid.recycle()
                }

                app.settle()
                assertFalse(app.host.isSplashOverlayActive)

                // After landing: target is restored and painted at full opacity at (40, 48).
                val done = renderBitmap(app)
                try {
                    assertEquals(0xFF0000FF.toInt(), done.getPixel(40, 48))
                    assertEquals(0xFFFFFFFF.toInt(), done.getPixel(180, 320))
                } finally {
                    done.recycle()
                }
            }
    }

    @Test
    fun zeroSizeSplashTargetFallsBackToDefaultSpringExit() {
        headless(
                widthDp = 360,
                heightDp = 640,
                density = 1f,
                splash =
                    HeadlessSplash(
                        backgroundColor = 0xFF000000.toInt(),
                        icon = ColorDrawable(0xFFFF0000.toInt()),
                    ),
            ) {
                Box(Modifier.fillMaxSize().background(0xFFFFFFFF.toInt())) {
                    Box(Modifier.size(0.dp).splashTarget())
                }
            }
            .use { app ->
                assertTrue(app.host.isSplashOverlayActive)
                app.frames(8)
                assertTrue(app.host.isSplashOverlayActive)
                val mid = renderBitmap(app)
                try {
                    // Default exit scales outward past initial 96px radius from center (never flies
                    // to (0,0)).
                    val scaledEdge = mid.getPixel(180 + 100, 320)
                    assertTrue(
                        Color.red(scaledEdge) > Color.green(scaledEdge) + 5,
                        "Zero-size target must fall back to default scaling exit, got ${Integer.toHexString(scaledEdge)}",
                    )
                } finally {
                    mid.recycle()
                }
                app.settle()
                assertFalse(app.host.isSplashOverlayActive)
            }
    }

    @Test
    fun systemBarsMatchSplashLuminanceDuringOverlayAndReleaseWhenExitEnds() {
        // Dark splash (#09090B -> darkIcons = false) over a light screen (SystemBars(darkIcons =
        // true)).
        headless(
                widthDp = 360,
                heightDp = 640,
                density = 1f,
                splash =
                    HeadlessSplash(
                        backgroundColor = 0xFF09090B.toInt(),
                        icon = ColorDrawable(0xFFFFFFFF.toInt()),
                    ),
            ) {
                SystemBars(darkIcons = true)
                Box(Modifier.fillMaxSize().background(0xFFFFFFFF.toInt()))
            }
            .use { app ->
                assertTrue(app.host.isSplashOverlayActive)
                assertEquals(false, app.windowState.statusBar.darkIcons)
                assertEquals(false, app.windowState.navigationBar.darkIcons)

                // Still light icons mid-exit until the exit finishes.
                app.frames(4)
                assertTrue(app.host.isSplashOverlayActive)
                assertEquals(false, app.windowState.statusBar.darkIcons)

                app.settle()
                assertFalse(app.host.isSplashOverlayActive)
                assertEquals(true, app.windowState.statusBar.darkIcons)
                assertEquals(true, app.windowState.navigationBar.darkIcons)
            }

        // Light splash (#FFFFFF -> darkIcons = true) over a dark screen (SystemBars(darkIcons =
        // false)).
        headless(
                widthDp = 360,
                heightDp = 640,
                density = 1f,
                splash =
                    HeadlessSplash(
                        backgroundColor = 0xFFFFFFFF.toInt(),
                        icon = ColorDrawable(0xFF000000.toInt()),
                    ),
            ) {
                SystemBars(darkIcons = false)
                Box(Modifier.fillMaxSize().background(0xFF000000.toInt()))
            }
            .use { app ->
                assertEquals(true, app.windowState.statusBar.darkIcons)
                assertEquals(true, app.windowState.navigationBar.darkIcons)
                app.settle()
                assertEquals(false, app.windowState.statusBar.darkIcons)
                assertEquals(false, app.windowState.navigationBar.darkIcons)
            }
    }

    @Test
    fun reducedMotionRunsShortStationaryCrossfadeWithoutFlyingOrScaling() {
        var normalFrames = 0
        headless(
                widthDp = 360,
                heightDp = 640,
                density = 1f,
                reducedMotion = false,
                splash =
                    HeadlessSplash(
                        backgroundColor = 0xFF000000.toInt(),
                        icon = ColorDrawable(0xFFFF0000.toInt()),
                    ),
            ) {
                Box(Modifier.fillMaxSize().background(0xFFFFFFFF.toInt())) {
                    Box(
                        Modifier.padding(start = 16.dp, top = 24.dp)
                            .size(48.dp)
                            .background(0xFF0000FF.toInt())
                            .splashTarget()
                    )
                }
            }
            .use { app ->
                normalFrames = app.settle()
            }

        headless(
                widthDp = 360,
                heightDp = 640,
                density = 1f,
                reducedMotion = true,
                splash =
                    HeadlessSplash(
                        backgroundColor = 0xFF000000.toInt(),
                        icon = ColorDrawable(0xFFFF0000.toInt()),
                    ),
            ) {
                Box(Modifier.fillMaxSize().background(0xFFFFFFFF.toInt())) {
                    Box(
                        Modifier.padding(start = 16.dp, top = 24.dp)
                            .size(48.dp)
                            .background(0xFF0000FF.toInt())
                            .splashTarget()
                    )
                }
            }
            .use { app ->
                assertTrue(app.host.isSplashOverlayActive)
                app.frames(4)
                assertTrue(app.host.isSplashOverlayActive)
                val mid = renderBitmap(app)
                try {
                    // Stationary: pixel outside 96px radius (180+100, 320) stays equal to
                    // background corner (no scale!).
                    assertEquals(
                        mid.getPixel(10, 10),
                        mid.getPixel(180 + 100, 320),
                        "Reduced motion must not scale the icon outward",
                    )
                    // Center is still red-tinted (crossfading in place, not flying away).
                    val center = mid.getPixel(180, 320)
                    assertTrue(Color.red(center) > Color.green(center) + 10)
                } finally {
                    mid.recycle()
                }

                val reducedFrames = 4 + app.settle()
                assertFalse(app.host.isSplashOverlayActive)
                assertTrue(
                    reducedFrames < normalFrames,
                    "Reduced motion crossfade ($reducedFrames frames) must be shorter than normal exit ($normalFrames frames)",
                )
            }
    }

    @Test
    fun resizeMidExitFinishesExitImmediatelyAndRestoresTargetAndBars() {
        headless(
                widthDp = 360,
                heightDp = 640,
                density = 1f,
                splash =
                    HeadlessSplash(
                        backgroundColor = 0xFF09090B.toInt(),
                        icon = ColorDrawable(0xFFFF0000.toInt()),
                    ),
            ) {
                SystemBars(darkIcons = true)
                Box(Modifier.fillMaxSize().background(0xFFFFFFFF.toInt())) {
                    Box(
                        Modifier.padding(start = 16.dp, top = 24.dp)
                            .size(48.dp)
                            .background(0xFF0000FF.toInt())
                            .splashTarget()
                    )
                }
            }
            .use { app ->
                app.frames(3)
                assertTrue(app.host.isSplashOverlayActive)
                assertEquals(false, app.windowState.statusBar.darkIcons)

                // Rotation / resize mid-exit finishes the exit immediately!
                app.resize(640, 360)
                assertFalse(
                    app.host.isSplashOverlayActive,
                    "Resize mid-exit must finish the splash at once",
                )
                assertFalse(
                    app.host.hasPendingFrame,
                    "No splash draw frames should remain pending after resize",
                )
                assertEquals(
                    true,
                    app.windowState.statusBar.darkIcons,
                    "Screen SystemBars must take over immediately",
                )

                val afterRotate = renderBitmap(app)
                try {
                    // Target node is visible at full opacity immediately.
                    assertEquals(0xFF0000FF.toInt(), afterRotate.getPixel(40, 48))
                } finally {
                    afterRotate.recycle()
                }
            }
    }

    @Test
    fun iconVisiblePxMatchesApi31IconViewPlacement() {
        // SplashScreenView.iconView is the visible icon: a 120x120 circle centered at (150, 190).
        val explicitBounds = Rect(90, 130, 210, 250)
        headless(
                widthDp = 360,
                heightDp = 640,
                density = 1f,
                splash =
                    HeadlessSplash(
                        backgroundColor = 0xFF000000.toInt(),
                        icon = ColorDrawable(0xFF00FF00.toInt()),
                        iconVisiblePx = explicitBounds,
                    ),
            ) {
                Box(Modifier.fillMaxSize().background(0xFFFFFFFF.toInt()))
            }
            .use { app ->
                val f0 = renderBitmap(app)
                try {
                    // Center of explicit bounds (150, 190) -> green icon.
                    assertEquals(0xFF00FF00.toInt(), f0.getPixel(150, 190))
                    // Inside the 60 px visible circle near its edge: the icon is drawn as big as
                    // the platform showed it, not at two thirds of that.
                    assertEquals(0xFF00FF00.toInt(), f0.getPixel(150 + 50, 190))
                    // Outside 60px visible circle (150 + 65, 190) -> black background.
                    assertEquals(0xFF000000.toInt(), f0.getPixel(150 + 65, 190))
                    // Screen center (180, 320) -> black background (icon is at explicit bounds, not
                    // screen center).
                    assertEquals(0xFF000000.toInt(), f0.getPixel(180, 320))
                } finally {
                    f0.recycle()
                }
                app.settle()
                assertFalse(app.host.isSplashOverlayActive)
            }
    }
}
