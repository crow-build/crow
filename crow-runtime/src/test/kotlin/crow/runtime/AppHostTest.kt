package crow.runtime

import crow.signals.Owner
import crow.signals.Reactivity
import crow.signals.Scheduler
import crow.signals.currentOwner
import crow.signals.flush
import crow.signals.getValue
import crow.signals.root
import crow.signals.setValue
import crow.signals.signal
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AppHostTest {
    @BeforeTest
    fun manualScheduler() {
        Reactivity.scheduler = Scheduler.Manual
    }

    @Test
    fun systemBarsRespectOverlayLayersMountOrderAndDormantOwners() = root { dispose ->
        val model = WindowStateModel()
        lateinit var baseOwner: Owner
        lateinit var overlayOwner: Owner

        // Base theme at layer 0 sets dark icons on both bars.
        root {
            baseOwner = currentOwner()!!
            model.registerSystemBars(
                owner = baseOwner,
                layer = 0L,
                statusBar = { SystemBarStyle(darkIcons = true, visible = true) },
                navigationBar = { SystemBarStyle(darkIcons = true, visible = true) },
            )
        }
        assertEquals(SystemBarStyle(darkIcons = true, visible = true), model.state.value.statusBar)
        assertEquals(
            SystemBarStyle(darkIcons = true, visible = true),
            model.state.value.navigationBar,
        )

        // Overlay at layer 1 overrides status bar icons to light, inheriting nav bar icons (null).
        val disposeOverlay = root { d ->
            overlayOwner = currentOwner()!!
            model.registerSystemBars(
                owner = overlayOwner,
                layer = 1L,
                statusBar = { SystemBarStyle(darkIcons = false, visible = true) },
                navigationBar = { SystemBarStyle(darkIcons = null, visible = true) },
            )
            d
        }
        assertEquals(SystemBarStyle(darkIcons = false, visible = true), model.state.value.statusBar)
        assertEquals(
            SystemBarStyle(darkIcons = true, visible = true),
            model.state.value.navigationBar,
        )

        // Making the overlay owner dormant suspends its contribution immediately.
        overlayOwner.setActive(false)
        flush()
        assertEquals(SystemBarStyle(darkIcons = true, visible = true), model.state.value.statusBar)

        // Reactivating restores overlay precedence; disposing removes it cleanly.
        overlayOwner.setActive(true)
        flush()
        assertEquals(SystemBarStyle(darkIcons = false, visible = true), model.state.value.statusBar)

        disposeOverlay()
        assertEquals(SystemBarStyle(darkIcons = true, visible = true), model.state.value.statusBar)
        dispose()
    }

    @Test
    fun keepScreenOnAndSecureWindowRefcountAcrossActiveOwnersAndSignals() = root { dispose ->
        val model = WindowStateModel()
        var playing by signal(false)
        lateinit var screenOwner: Owner
        lateinit var dialogOwner: Owner

        val disposeScreen = root { d ->
            screenOwner = currentOwner()!!
            model.registerKeepScreenOn(screenOwner) { playing }
            model.registerSecure(screenOwner) { true }
            d
        }
        val disposeDialog = root { d ->
            dialogOwner = currentOwner()!!
            model.registerSecure(dialogOwner) { true }
            d
        }

        assertFalse(model.state.value.keepScreenOn)
        assertTrue(model.state.value.secure)

        playing = true
        assertTrue(model.state.value.keepScreenOn)

        // Covered screen suspends its keep-screen-on and secure contributions, but dialog keeps
        // secure true.
        screenOwner.setActive(false)
        flush()
        assertFalse(model.state.value.keepScreenOn)
        assertTrue(model.state.value.secure)

        // Disposing dialog drops secure because screen is dormant.
        disposeDialog()
        assertFalse(model.state.value.secure)

        // Returning to screen restores both keepScreenOn and secure.
        screenOwner.setActive(true)
        flush()
        assertTrue(model.state.value.keepScreenOn)
        assertTrue(model.state.value.secure)

        disposeScreen()
        assertFalse(model.state.value.keepScreenOn)
        assertFalse(model.state.value.secure)
        dispose()
    }

    @Test
    fun orientationLockUsesHighestActiveNonUnspecifiedRegistration() = root { dispose ->
        val model = WindowStateModel()
        var fullscreen by signal(false)
        lateinit var videoOwner: Owner

        root {
            model.registerOrientation(currentOwner(), layer = 0L) { OrientationLock.Portrait }
        }
        root {
            videoOwner = currentOwner()!!
            model.registerOrientation(videoOwner, layer = 1L) {
                if (fullscreen) OrientationLock.Landscape else OrientationLock.Unspecified
            }
        }
        assertEquals(OrientationLock.Portrait, model.state.value.orientation)

        fullscreen = true
        assertEquals(OrientationLock.Landscape, model.state.value.orientation)

        videoOwner.setActive(false)
        flush()
        assertEquals(OrientationLock.Portrait, model.state.value.orientation)
        dispose()
    }

    @Test
    fun pipConfigRespectsOverlayLayersDormancyDisposalAndPipModeSignal() = root { dispose ->
        var enteredWith: PipConfig? = null
        val model =
            WindowStateModel(
                onEnterPictureInPicture = { cfg ->
                    enteredWith = cfg
                    true
                }
            )
        assertFalse(model.isInPictureInPicture.value)
        assertEquals(null, model.pipConfig.value)
        assertFalse(model.enterPictureInPicture())

        var playing by signal(true)
        var actionTriggered = false
        lateinit var inlineOwner: Owner
        lateinit var fullscreenOwner: Owner

        val inlineHandle = root {
            inlineOwner = currentOwner()!!
            model.registerPipConfig(inlineOwner, layer = 0L) {
                PipConfig(
                    enabled = true,
                    aspectRatioNumerator = 16,
                    aspectRatioDenominator = 9,
                    sourceRect = PipRect(10, 20, 330, 200),
                    autoEnterEnabled = playing,
                    actions =
                        listOf(
                            PipAction("toggle", "Pause", iconName = "pause") {
                                actionTriggered = true
                            }
                        ),
                )
            }
        }
        assertEquals(PipRect(10, 20, 330, 200), model.pipConfig.value?.sourceRect)
        assertTrue(model.pipConfig.value?.autoEnterEnabled == true)

        playing = false
        assertFalse(model.pipConfig.value?.autoEnterEnabled == true)

        val disposeFullscreen = root { d ->
            fullscreenOwner = currentOwner()!!
            model.registerPipConfig(fullscreenOwner, layer = 1L) {
                PipConfig(
                    enabled = true,
                    aspectRatioNumerator = 21,
                    aspectRatioDenominator = 9,
                    sourceRect = PipRect(0, 0, 1080, 1920),
                )
            }
            d
        }
        assertEquals(21, model.pipConfig.value?.aspectRatioNumerator)
        assertTrue(model.enterPictureInPicture())
        assertEquals(21, enteredWith?.aspectRatioNumerator)

        fullscreenOwner.setActive(false)
        flush()
        assertEquals(16, model.pipConfig.value?.aspectRatioNumerator)

        model.pipConfig.value?.actions?.first()?.onTrigger?.invoke()
        assertTrue(actionTriggered)

        model.setInPictureInPicture(true)
        assertTrue(model.isInPictureInPicture.value)
        model.setInPictureInPicture(false)
        assertFalse(model.isInPictureInPicture.value)

        disposeFullscreen()
        inlineHandle.dispose()
        assertEquals(null, model.pipConfig.value)
        dispose()
    }
}
