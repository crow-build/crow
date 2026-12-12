package crow.showcase.gestures

import crow.lens.Button
import crow.lens.ButtonSize
import crow.lens.ButtonVariant
import crow.lens.Lens
import crow.lens.LensGlass
import crow.lens.SegmentedControl
import crow.runtime.For
import crow.runtime.Once
import crow.runtime.TextState
import crow.runtime.Ui
import crow.showcase.chrome.FloatingGlassBackPill
import crow.signals.getValue
import crow.signals.provideDelegate
import crow.signals.signal
import crow.symbols.Symbols
import crow.symbols.rounded.Send
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Brush
import crow.ui.CircleShape
import crow.ui.Column
import crow.ui.Draggable2DState
import crow.ui.FontWeight
import crow.ui.HapticType
import crow.ui.Icon
import crow.ui.LazyColumn
import crow.ui.LazyListState
import crow.ui.Modifier
import crow.ui.Orientation
import crow.ui.ReorderableState
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.SelectableText
import crow.ui.SpanStyle
import crow.ui.SwipeToDismissBase
import crow.ui.SwipeToDismissState
import crow.ui.SwipeToDismissValue
import crow.ui.Text
import crow.ui.TextField
import crow.ui.TextSelectionState
import crow.ui.TransformableState
import crow.ui.align
import crow.ui.background
import crow.ui.border
import crow.ui.buildAnnotatedText
import crow.ui.clickable
import crow.ui.clip
import crow.ui.dp
import crow.ui.draggable2D
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.glass
import crow.ui.graphicsLayer
import crow.ui.hapticFeedback
import crow.ui.height
import crow.ui.imePadding
import crow.ui.navigationBarsPadding
import crow.ui.padding
import crow.ui.reorderableItem
import crow.ui.semantics
import crow.ui.size
import crow.ui.statusBarsPadding
import crow.ui.transformable
import crow.ui.weight

private data class ChatMsg(val id: Long, val text: String)

/**
 * Full-bleed **Tactile Gestures & 1:1 IME Chat Studio**: Reorderable deck · Swipe-to-Dismiss ·
 * Pinch/Rotate 3D Canvas · reverseLayout Chat + IME.
 */
@Ui
internal fun GesturesChatStudio(@Once onBack: () -> Unit) {
    val haptics = hapticFeedback()
    val mode = signal(0) // 0=Reorder, 1=Swipe, 2=Pinch 3D, 3=Chat + IME

    // Reorder state
    val tracks =
        signal(
            listOf(
                "01 · Midnight Synthwave",
                "02 · Liquid Glass Resonance",
                "03 · 120 Hz Zero-Recomp",
                "04 · RenderNode Skyline",
                "05 · Spatial Depth Echo",
            )
        )
    val reorderState =
        ReorderableState<String>(
            orientation = Orientation.Vertical,
            onMove = { from, to ->
                val list = tracks.peek().toMutableList()
                val fi = list.indexOf(from)
                val ti = list.indexOf(to)
                if (fi >= 0 && ti >= 0 && fi != ti) {
                    haptics.perform(HapticType.Selection)
                    val moved = list.removeAt(fi)
                    list.add(ti, moved)
                    tracks.value = list
                }
            },
        )

    // Swipe state
    val swipeState = SwipeToDismissState()
    val archivedCount = signal(0)

    // Pinch/Rotate 3D canvas state
    val zoom = signal(1f)
    val angle = signal(0f)
    val panX = signal(0f)
    val panY = signal(0f)
    val transformState = TransformableState { z, pan, rot ->
        zoom.value = (zoom.peek() * z).coerceIn(0.6f, 2.6f)
        angle.value = angle.peek() + rot
        panX.value = (panX.peek() + pan.x).coerceIn(-300f, 300f)
        panY.value = (panY.peek() + pan.y).coerceIn(-300f, 300f)
    }
    val cardPan2D = Draggable2DState { delta ->
        panX.value = (panX.peek() + delta.x).coerceIn(-300f, 300f)
        panY.value = (panY.peek() + delta.y).coerceIn(-300f, 300f)
    }

    // Live reverseLayout Chat + AnnotatedText + 1:1 IME (monotonic IDs avoid duplicate-key crashes)
    var nextMsgId = 4L
    val messages =
        signal(
            listOf(
                ChatMsg(
                    1L,
                    "Welcome to Crow Chat — try typing below to feel 1:1 IME keyboard motion!",
                ),
                ChatMsg(2L, "Messages anchor to the bottom via LazyColumn(reverseLayout = true)."),
                ChatMsg(3L, "Tap links in AnnotatedText or long-press SelectableText."),
            )
        )
    val listState = LazyListState()
    val composer = TextState("")
    val selState = TextSelectionState()
    val clickedLink = signal("")

    Box(Modifier.fillMaxSize().background(Lens.colors.background)) {
        Column(
            Modifier.fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding()
                .padding(top = 64.dp)
        ) {
            Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
                SegmentedControl(
                    items = listOf("Reorder", "Swipe", "Pinch 3D", "Chat"),
                    selected = mode.value,
                    onSelect = {
                        haptics.perform(HapticType.Selection)
                        mode.value = it
                    },
                )
            }

            Box(Modifier.fillMaxWidth().weight(1f).padding(16.dp)) {
                when {
                    mode.value == 0 ->
                        Column(
                            Modifier.fillMaxSize(),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Text(
                                "Drag any row up or down with 1 finger (spring reorder + haptic detents)",
                                style = Lens.typography.caption1,
                                color = Lens.colors.mutedForeground,
                            )
                            For(tracks.value, key = { it }) { item ->
                                val active by { reorderState.isDragging(item) }
                                val s = RoundedCornerShape(16.dp)
                                Row(
                                    Modifier.fillMaxWidth()
                                        .height(58.dp)
                                        .reorderableItem(item, reorderState)
                                        .background(
                                            if (active) Lens.colors.accent else Lens.colors.card,
                                            s,
                                        )
                                        .border(
                                            1.dp,
                                            if (active) Lens.colors.accent else Lens.colors.border,
                                            s,
                                        )
                                        .padding(horizontal = 16.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        item,
                                        style =
                                            Lens.typography.subheadline.copy(
                                                fontWeight = FontWeight.Medium
                                            ),
                                        color =
                                            if (active) 0xFFFFFFFF.toInt()
                                            else Lens.colors.foreground,
                                    )
                                    Text(
                                        "⋮⋮",
                                        style = Lens.typography.headline,
                                        color =
                                            if (active) 0xFFFFFFFF.toInt()
                                            else Lens.colors.mutedForeground,
                                    )
                                }
                            }
                        }

                    mode.value == 1 ->
                        Column(
                            Modifier.fillMaxSize(),
                            verticalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            Text(
                                "Swipe the card left to archive (${archivedCount.value} archived)",
                                style = Lens.typography.caption1,
                                color = Lens.colors.mutedForeground,
                            )
                            SwipeToDismissBase(
                                state = swipeState,
                                modifier = Modifier.fillMaxWidth(),
                                dismissLabel = "Archive",
                                onDismissed = {
                                    haptics.perform(HapticType.Success)
                                    archivedCount.value += 1
                                },
                                backgroundContent = {
                                    Box(
                                        Modifier.fillMaxSize()
                                            .background(Lens.colors.red, RoundedCornerShape(20.dp))
                                            .padding(horizontal = 24.dp),
                                        contentAlignment = Alignment.CenterEnd,
                                    ) {
                                        Text(
                                            "Archive",
                                            color = 0xFFFFFFFF.toInt(),
                                            style = Lens.typography.headline,
                                        )
                                    }
                                },
                            ) {
                                val s = RoundedCornerShape(20.dp)
                                Column(
                                    Modifier.fillMaxWidth()
                                        .background(
                                            Brush.linearGradient(
                                                listOf(0xFF1E293B.toInt(), 0xFF334155.toInt())
                                            ),
                                            s,
                                        )
                                        .border(1.dp, 0x33FFFFFF, s)
                                        .padding(20.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        "Swipe Me Left ←",
                                        style =
                                            Lens.typography.title3.copy(
                                                fontWeight = FontWeight.Bold
                                            ),
                                        color = 0xFFFFFFFF.toInt(),
                                    )
                                    Text(
                                        "Velocity-driven SwipeToDismissBase with spring settle.",
                                        style = Lens.typography.footnote,
                                        color = 0xCCFFFFFF.toInt(),
                                    )
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Button(
                                    onClick = { swipeState.reset() },
                                    variant = ButtonVariant.Secondary,
                                    size = ButtonSize.Sm,
                                ) {
                                    Text("Restore Card")
                                }
                                Button(
                                    onClick = {
                                        swipeState.dismiss(SwipeToDismissValue.EndToStart)
                                    },
                                    variant = ButtonVariant.Outline,
                                    size = ButtonSize.Sm,
                                ) {
                                    Text("Trigger Dismiss")
                                }
                            }
                        }

                    mode.value == 2 ->
                        Box(
                            Modifier.fillMaxSize()
                                .background(Lens.colors.card, RoundedCornerShape(24.dp))
                                .border(1.dp, Lens.colors.border, RoundedCornerShape(24.dp))
                                .clip(RoundedCornerShape(24.dp)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                Modifier.size(210.dp, 150.dp)
                                    .draggable2D(cardPan2D)
                                    .transformable(transformState)
                                    .graphicsLayer {
                                        translationX = panX.value
                                        translationY = panY.value
                                        scaleX = zoom.value
                                        scaleY = zoom.value
                                        rotation = angle.value
                                        rotationY = (panX.value * 0.08f).coerceIn(-30f, 30f)
                                        rotationX = (-panY.value * 0.08f).coerceIn(-30f, 30f)
                                    }
                                    .background(
                                        Brush.linearGradient(
                                            listOf(
                                                0xFF6366F1.toInt(),
                                                0xFFEC4899.toInt(),
                                                0xFFF59E0B.toInt(),
                                            )
                                        ),
                                        RoundedCornerShape(24.dp),
                                    )
                                    .border(1.dp, 0x44FFFFFF, RoundedCornerShape(24.dp)),
                                contentAlignment = Alignment.Center,
                            ) {
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Text(
                                        "Pinch · Drag · Twist",
                                        style = Lens.typography.headline,
                                        color = 0xFFFFFFFF.toInt(),
                                    )
                                    Text(
                                        "${"%.2f".format(zoom.value)}x · ${angle.value.toInt()}°",
                                        style = Lens.typography.caption1,
                                        color = 0xE6FFFFFF.toInt(),
                                    )
                                }
                            }
                            Box(Modifier.align(Alignment.BottomCenter).padding(14.dp)) {
                                Button(
                                    onClick = {
                                        zoom.value = 1f
                                        angle.value = 0f
                                        panX.value = 0f
                                        panY.value = 0f
                                    },
                                    variant = ButtonVariant.Glass,
                                    size = ButtonSize.Sm,
                                ) {
                                    Text("Reset Transform")
                                }
                            }
                        }

                    else ->
                        Column(
                            Modifier.fillMaxSize(),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            val rich by {
                                buildAnnotatedText {
                                    append("Built on ")
                                    withLink(
                                        "crow://signals",
                                        SpanStyle(
                                            color = Lens.colors.accent,
                                            underline = true,
                                            fontWeight = FontWeight.SemiBold,
                                        ),
                                    ) {
                                        append("Crow Signals")
                                    }
                                    append(" + ")
                                    withLink(
                                        "crow://ui",
                                        SpanStyle(
                                            color = Lens.colors.accent,
                                            underline = true,
                                            fontWeight = FontWeight.SemiBold,
                                        ),
                                    ) {
                                        append("Crow UI 1:1 IME")
                                    }
                                    if (clickedLink.value.isNotEmpty())
                                        append(" · tapped ${clickedLink.value}")
                                }
                            }
                            Text(
                                text = rich,
                                style = Lens.typography.caption1,
                                onLinkClick = { url, _ -> clickedLink.value = url },
                            )
                            SelectableText(
                                text = "Long-press here to test native SelectableText handles.",
                                state = selState,
                                style = Lens.typography.caption2,
                                color = Lens.colors.mutedForeground,
                            )

                            // Each send publishes a new list, so a reversed view stays stable
                            // for the lifetime of this snapshot without copying its messages.
                            LazyColumn(
                                items = messages.value.asReversed(),
                                key = { it.id },
                                modifier = Modifier.fillMaxWidth().weight(1f),
                                state = listState,
                                reverseLayout = true,
                            ) { msg ->
                                val bShape = RoundedCornerShape(18.dp)
                                Box(
                                    Modifier.fillMaxWidth()
                                        .padding(bottom = 8.dp)
                                        .background(Lens.colors.card, bShape)
                                        .border(1.dp, Lens.colors.border, bShape)
                                        .padding(horizontal = 14.dp, vertical = 10.dp)
                                ) {
                                    Text(msg.text, style = Lens.typography.subheadline)
                                }
                            }

                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                val fieldShape = RoundedCornerShape(999.dp)
                                TextField(
                                    state = composer,
                                    placeholder = {
                                        Text(
                                            "Message Crow Chat...",
                                            style = Lens.typography.subheadline,
                                            color = Lens.colors.mutedForeground,
                                        )
                                    },
                                    modifier =
                                        Modifier.weight(1f)
                                            .height(46.dp)
                                            .background(Lens.colors.card, fieldShape)
                                            .border(1.dp, Lens.colors.border, fieldShape)
                                            .padding(horizontal = 16.dp, vertical = 12.dp)
                                            .semantics { contentDescription = "Message Crow Chat" },
                                )
                                Box(
                                    Modifier.size(46.dp)
                                        .glass(
                                            style = { LensGlass.prominent(Lens.colors.accent) },
                                            shape = CircleShape,
                                        )
                                        .clickable {
                                            val txt = composer.text.trim()
                                            if (txt.isNotEmpty()) {
                                                haptics.perform(HapticType.Light)
                                                messages.value =
                                                    messages.peek() + ChatMsg(nextMsgId++, txt)
                                                composer.edit { replace(0, length, "") }
                                                // Index 0 is the newest message at the bottom.
                                                listState.animateScrollToItem(0)
                                            }
                                        },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        Symbols.Rounded.Send,
                                        size = 18.dp,
                                        tint = 0xFFFFFFFF.toInt(),
                                        contentDescription = "Send",
                                    )
                                }
                            }
                        }
                }
            }
        }

        FloatingGlassBackPill(
            title = "Gestures & Live Chat",
            onBack = onBack,
            modifier =
                Modifier.align(Alignment.TopStart)
                    .statusBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
        )
    }
}
