package crow.showcase.overlays

import crow.guide.InMemoryTipStore
import crow.guide.TipCenter
import crow.guide.TourController
import crow.guide.TourHost
import crow.guide.tour
import crow.guide.tourTarget
import crow.lens.Badge
import crow.lens.BadgeVariant
import crow.lens.Button
import crow.lens.ButtonSize
import crow.lens.ButtonVariant
import crow.lens.Lens
import crow.lens.LensGlass
import crow.lens.Switch
import crow.runtime.Once
import crow.runtime.Ui
import crow.showcase.chrome.FloatingGlassBackPill
import crow.signals.onCleanup
import crow.signals.signal
import crow.ui.Alignment
import crow.ui.AnchorRef
import crow.ui.Arrangement
import crow.ui.BalloonBase
import crow.ui.BalloonState
import crow.ui.Box
import crow.ui.Brush
import crow.ui.Column
import crow.ui.DialogBase
import crow.ui.FontWeight
import crow.ui.HapticType
import crow.ui.Modifier
import crow.ui.PopupBase
import crow.ui.PopupSide
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.SheetBase
import crow.ui.SheetDetent
import crow.ui.SheetState
import crow.ui.Text
import crow.ui.TextStyle
import crow.ui.VerticalScroll
import crow.ui.align
import crow.ui.anchor
import crow.ui.background
import crow.ui.border
import crow.ui.clickable
import crow.ui.clip
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.glass
import crow.ui.hapticFeedback
import crow.ui.height
import crow.ui.navigationBarsPadding
import crow.ui.padding
import crow.ui.size
import crow.ui.statusBarsPadding
import crow.ui.weight

/** Full-bleed **Sheets, Glass Dialogs, Anchored Balloons & Morphing Spotlight Tour Studio**. */
@Ui
internal fun OverlaysTourStudio(@Once onBack: () -> Unit) {
    val haptics = hapticFeedback()
    val sheetState = SheetState(detents = listOf(SheetDetent.Medium, SheetDetent.Large))
    val showDialog = signal(false)
    val showPopup = signal(false)
    val balloonState = BalloonState(false)
    val sheetToggle = signal(true)
    val statusText = signal("Tap any card to trigger a single-window overlay")

    val popupAnchor = AnchorRef()
    val balloonAnchor = AnchorRef()

    val tipCenter = TipCenter(store = InMemoryTipStore())
    val spotlightTour =
        tour("showcase-tour") {
            step(
                id = "tour-sheet",
                title = "1. Multi-Detent Sheet",
                body = "Drag smoothly between Medium and Large detents or fling down to dismiss.",
            )
            step(
                id = "tour-dialog",
                title = "2. Single-Window Dialog",
                body = "Zero WindowManager jank — inherits Owner, Theme & Context natively.",
            )
            step(
                id = "tour-balloon",
                title = "3. Anchored Balloon",
                body = "Tracks live anchor bounds with an arrow pointer and automatic side-flip.",
            )
        }
    val tourController =
        TourController(
            tour = spotlightTour,
            tipCenter = tipCenter,
            onFinish = { statusText.value = "Spotlight tour finished!" },
            onSkip = { statusText.value = "Spotlight tour dismissed" },
        )
    onCleanup { tourController.dispose() }

    Box(Modifier.fillMaxSize().background(Lens.colors.background)) {
        VerticalScroll(Modifier.fillMaxSize()) {
            Column(
                Modifier.fillMaxWidth()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .padding(top = 68.dp, start = 16.dp, end = 16.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Badge(statusText.value, variant = BadgeVariant.Secondary)

                // 1. Multi-Detent Sheet Hero Button
                val shape = RoundedCornerShape(22.dp)
                Column(
                    Modifier.fillMaxWidth()
                        .tourTarget(tourController, "tour-sheet")
                        .background(
                            Brush.linearGradient(listOf(0xFF312E81.toInt(), 0xFF6D28D9.toInt())),
                            shape,
                        )
                        .clip(shape)
                        .clickable {
                            haptics.perform(HapticType.Light)
                            sheetState.show()
                            statusText.value = "Draggable Sheet open"
                        }
                        .padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        "Open Multi-Detent Sheet",
                        style = Lens.typography.title3.copy(fontWeight = FontWeight.Bold),
                        color = 0xFFFFFFFF.toInt(),
                    )
                    Text(
                        "Drag the handle up to Full or fling down to dismiss.",
                        style = Lens.typography.footnote,
                        color = 0xD9FFFFFF.toInt(),
                    )
                }

                // 2. Glass Dialog Card
                Column(
                    Modifier.fillMaxWidth()
                        .tourTarget(tourController, "tour-dialog")
                        .background(
                            Brush.linearGradient(listOf(0xFF0F766E.toInt(), 0xFF0284C7.toInt())),
                            shape,
                        )
                        .clip(shape)
                        .clickable {
                            haptics.perform(HapticType.Light)
                            showDialog.value = true
                        }
                        .padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        "Open Liquid Glass Dialog",
                        style = Lens.typography.title3.copy(fontWeight = FontWeight.Bold),
                        color = 0xFFFFFFFF.toInt(),
                    )
                    Text(
                        "Renders inside Crow's unified OverlayTier with frosted glass.",
                        style = Lens.typography.footnote,
                        color = 0xD9FFFFFF.toInt(),
                    )
                }

                // 3. Anchored Balloon + Anchored Popup Row
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Box(
                        Modifier.weight(1f)
                            .anchor(balloonAnchor)
                            .tourTarget(tourController, "tour-balloon")
                    ) {
                        Button(
                            onClick = {
                                haptics.perform(HapticType.Selection)
                                balloonState.toggle()
                            },
                            variant = ButtonVariant.Secondary,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Balloon Arrow")
                        }
                    }
                    Box(Modifier.weight(1f).anchor(popupAnchor)) {
                        Button(
                            onClick = {
                                haptics.perform(HapticType.Selection)
                                showPopup.value = !showPopup.peek()
                            },
                            variant = ButtonVariant.Outline,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Anchored Popup")
                        }
                    }
                }

                // 4. Spotlight Guided Tour Trigger
                Column(
                    Modifier.fillMaxWidth()
                        .background(
                            Brush.linearGradient(listOf(0xFFBE185D.toInt(), 0xFFEA580C.toInt())),
                            shape,
                        )
                        .clip(shape)
                        .clickable {
                            haptics.perform(HapticType.Medium)
                            statusText.value = "Spotlight tour running..."
                            tourController.start()
                        }
                        .padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        "Launch Morphing Spotlight Tour",
                        style = Lens.typography.title3.copy(fontWeight = FontWeight.Bold),
                        color = 0xFFFFFFFF.toInt(),
                    )
                    Text(
                        "Watch the spotlight cutout smoothly morph across 3 live targets.",
                        style = Lens.typography.footnote,
                        color = 0xD9FFFFFF.toInt(),
                    )
                }
            }
        }

        FloatingGlassBackPill(
            title = "Overlays & Spotlight",
            onBack = onBack,
            modifier =
                Modifier.align(Alignment.TopStart)
                    .statusBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
        )

        // Real Overlays
        SheetBase(
            state = sheetState,
            onDismissRequest = {
                sheetState.hide()
                statusText.value = "Sheet dismissed"
            },
        ) {
            val sheetShape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
            Column(
                Modifier.fillMaxWidth()
                    .background(Lens.colors.card, sheetShape)
                    .border(1.dp, Lens.colors.border, sheetShape)
                    .padding(horizontal = 20.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Box(
                        Modifier.size(42.dp, 5.dp)
                            .background(Lens.colors.border, RoundedCornerShape(999.dp))
                    )
                }
                Text(
                    "Draggable Multi-Detent Sheet",
                    style = Lens.typography.title3.copy(fontWeight = FontWeight.Bold),
                )
                Text(
                    "Pull upward to expand to Large detent, or drag down to dismiss with velocity handoff.",
                    style = Lens.typography.footnote,
                    color = Lens.colors.mutedForeground,
                )
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "Live Haptic Feedback",
                        style = Lens.typography.subheadline,
                        modifier = Modifier.weight(1f),
                    )
                    Switch(
                        checked = sheetToggle.value,
                        onCheckedChange = { sheetToggle.value = it },
                    )
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = {
                            if (sheetState.isExpanded) sheetState.collapse()
                            else sheetState.expand()
                        },
                        variant = ButtonVariant.Secondary,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(if (sheetState.isExpanded) "Collapse" else "Expand Full")
                    }
                    Button(
                        onClick = {
                            sheetState.hide()
                            statusText.value = "Sheet closed"
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Done")
                    }
                }
                Box(Modifier.height(140.dp))
            }
        }

        DialogBase(
            open = showDialog.value,
            onDismissRequest = {
                showDialog.value = false
                statusText.value = "Dialog dismissed"
            },
        ) {
            val dShape = RoundedCornerShape(26.dp)
            val lensColors = Lens.colors
            Column(
                Modifier.size(310.dp, 190.dp)
                    .glass(
                        style = { if (lensColors.dark) LensGlass.PanelDark else LensGlass.Panel },
                        shape = dShape,
                    )
                    .border(1.dp, Lens.colors.border, dShape)
                    .padding(20.dp),
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        "Liquid Glass Dialog",
                        style = Lens.typography.title3.copy(fontWeight = FontWeight.Bold),
                    )
                    Text(
                        "Single-window Overlay — no separate Dialog Window, zero focus or theme desync.",
                        style = Lens.typography.footnote,
                        color = Lens.colors.mutedForeground,
                    )
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = {
                            showDialog.value = false
                            statusText.value = "Dialog cancelled"
                        },
                        variant = ButtonVariant.Outline,
                        size = ButtonSize.Sm,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Cancel")
                    }
                    Button(
                        onClick = {
                            haptics.perform(HapticType.Success)
                            showDialog.value = false
                            statusText.value = "Dialog confirmed!"
                        },
                        size = ButtonSize.Sm,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Confirm")
                    }
                }
            }
        }

        BalloonBase(
            state = balloonState,
            anchor = balloonAnchor,
            side = PopupSide.Above,
            onDismissRequest = { balloonState.dismiss() },
        ) {
            Box(
                Modifier.background(Lens.colors.accent, RoundedCornerShape(14.dp))
                    .padding(horizontal = 14.dp, vertical = 10.dp)
            ) {
                Text(
                    "Anchored BalloonBase with live arrow!",
                    style = TextStyle(fontSizeSp = 13f, fontWeight = FontWeight.SemiBold),
                    color = Lens.colors.onAccent,
                )
            }
        }

        PopupBase(
            open = showPopup.value,
            anchor = popupAnchor,
            onDismissRequest = { showPopup.value = false },
        ) {
            val pShape = RoundedCornerShape(16.dp)
            Column(
                Modifier.background(Lens.colors.card, pShape)
                    .border(1.dp, Lens.colors.border, pShape)
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "Anchored Popup",
                    style = Lens.typography.subheadline.copy(fontWeight = FontWeight.SemiBold),
                )
                Button(
                    onClick = {
                        showPopup.value = false
                        statusText.value = "Popup action executed!"
                    },
                    size = ButtonSize.Sm,
                ) {
                    Text("Run Action")
                }
            }
        }

        TourHost(controller = tourController)
    }
}
