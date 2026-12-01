package crow.bench.e1

import crow.motion.Spring
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Alignment
import crow.ui.AnimatedContent
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Column
import crow.ui.Crossfade
import crow.ui.FontWeight
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.SizeTransform
import crow.ui.Text
import crow.ui.TextStyle
import crow.ui.VerticalScroll
import crow.ui.WindowInsetsType
import crow.ui.background
import crow.ui.border
import crow.ui.clickable
import crow.ui.clip
import crow.ui.dp
import crow.ui.fadeIn
import crow.ui.fadeOut
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.padding
import crow.ui.scaleIn
import crow.ui.scaleOut
import crow.ui.slideInHorizontally
import crow.ui.slideInVertically
import crow.ui.slideOutHorizontally
import crow.ui.slideOutVertically
import crow.ui.togetherWith
import crow.ui.using
import crow.ui.weight
import crow.ui.windowInsetsPadding

private val DemoTitle =
    TextStyle(fontSizeSp = 22f, fontWeight = FontWeight.SemiBold, color = 0xFF1B1B1F.toInt())
private val SectionHeading =
    TextStyle(fontSizeSp = 17f, fontWeight = FontWeight.SemiBold, color = 0xFF1B1B1F.toInt())
private val CounterDigit =
    TextStyle(fontSizeSp = 40f, fontWeight = FontWeight.Bold, color = 0xFF4F378B.toInt())
private val TabText = TextStyle(fontSizeSp = 14f, fontWeight = FontWeight.Medium)
private val CardTitle =
    TextStyle(fontSizeSp = 16f, fontWeight = FontWeight.SemiBold, color = 0xFF1D192B.toInt())
private val CardBody = TextStyle(fontSizeSp = 14f, color = 0xFF49454F.toInt())
private val ButtonLabel =
    TextStyle(fontSizeSp = 16f, fontWeight = FontWeight.SemiBold, color = 0xFFFFFFFF.toInt())

private val TabTitles = listOf("Overview", "Specs", "Notes")
private val StatusLabels = listOf("Idle", "Syncing", "Done")

/**
 * Demonstrates [AnimatedContent], [SizeTransform], directional transitions, and [Crossfade]: an
 * animated directional counter, a multi-tab body that resizes smoothly between tabs of different
 * heights, and a Crossfade status pill.
 */
@Ui
fun AnimatedContentDemo(@Once onBack: () -> Unit) {
    var count by signal(0)
    var tabIndex by signal(0)
    var statusIndex by signal(0)

    Column(
        Modifier.fillMaxSize()
            .background(0xFFFEF7FF.toInt())
            .windowInsetsPadding(WindowInsetsType.SystemBars)
    ) {
        Row(Modifier.fillMaxWidth().padding(16.dp)) {
            Text(
                "← AnimatedContent",
                style = DemoTitle,
                modifier = Modifier.weight(1f).clickable { onBack() },
            )
        }

        VerticalScroll(Modifier.fillMaxWidth().weight(1f)) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp)) {
                // 1. Directional animated counter (slide up on increment, down on decrement).
                Text(
                    "Animated Counter",
                    style = SectionHeading,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
                Row(
                    Modifier.fillMaxWidth()
                        .background(0xFFF3EDF7.toInt(), RoundedCornerShape(16.dp))
                        .padding(16.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Box(
                        Modifier.background(0xFF6750A4.toInt(), RoundedCornerShape(12.dp))
                            .clickable { count-- }
                            .padding(horizontal = 20.dp, vertical = 12.dp)
                    ) {
                        Text("−", style = ButtonLabel)
                    }

                    AnimatedContent(
                        targetState = count,
                        contentAlignment = Alignment.Center,
                        transitionSpec = {
                            if (targetState > initialState) {
                                (fadeIn(Spring.Snappy) +
                                    slideInVertically(Spring.Snappy) { it }) togetherWith
                                    (fadeOut(Spring.Snappy) +
                                        slideOutVertically(Spring.Snappy) { -it }) using
                                    SizeTransform(clip = false)
                            } else {
                                (fadeIn(Spring.Snappy) +
                                    slideInVertically(Spring.Snappy) { -it }) togetherWith
                                    (fadeOut(Spring.Snappy) +
                                        slideOutVertically(Spring.Snappy) { it }) using
                                    SizeTransform(clip = false)
                            }
                        },
                    ) { value ->
                        Text("$value", style = CounterDigit)
                    }

                    Box(
                        Modifier.background(0xFF6750A4.toInt(), RoundedCornerShape(12.dp))
                            .clickable { count++ }
                            .padding(horizontal = 20.dp, vertical = 12.dp)
                    ) {
                        Text("+", style = ButtonLabel)
                    }
                }

                // 2. Animated tab body with SizeTransform resizing between short and tall tabs.
                Text(
                    "Animated Tab Body",
                    style = SectionHeading,
                    modifier = Modifier.padding(top = 24.dp, bottom = 8.dp),
                )
                Row(
                    Modifier.fillMaxWidth().padding(bottom = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    for (i in TabTitles.indices) {
                        val label = TabTitles[i]
                        Box(
                            Modifier.background(
                                    if (tabIndex == i) 0xFF6750A4.toInt() else 0xFFE8DEF8.toInt(),
                                    RoundedCornerShape(16.dp),
                                )
                                .clickable { tabIndex = i }
                                .padding(horizontal = 16.dp, vertical = 8.dp)
                        ) {
                            Text(
                                label,
                                style = TabText,
                                color =
                                    if (tabIndex == i) 0xFFFFFFFF.toInt() else 0xFF1D192B.toInt(),
                            )
                        }
                    }
                }

                val cardShape = RoundedCornerShape(16.dp)
                AnimatedContent(
                    targetState = tabIndex,
                    modifier =
                        Modifier.fillMaxWidth()
                            .clip(cardShape)
                            .background(0xFFF3EDF7.toInt(), cardShape)
                            .border(1.dp, 0xFFCAC4D0.toInt(), cardShape),
                    transitionSpec = {
                        val forward = targetState > initialState
                        val enter =
                            fadeIn(Spring.Default) +
                                slideInHorizontally(Spring.Default) {
                                    if (forward) it / 3 else -it / 3
                                } +
                                scaleIn(Spring.Default, initialScale = 0.96f)
                        val exit =
                            fadeOut(Spring.Snappy) +
                                slideOutHorizontally(Spring.Snappy) {
                                    if (forward) -it / 3 else it / 3
                                } +
                                scaleOut(Spring.Snappy, targetScale = 0.96f)
                        enter togetherWith exit using SizeTransform(clip = true)
                    },
                ) { tab ->
                    when (tab) {
                        0 ->
                            Column(Modifier.fillMaxWidth().padding(16.dp)) {
                                Text("Overview", style = CardTitle)
                                Text(
                                    "Compact tab body. Switching to Specs expands this card smoothly via SizeTransform.",
                                    style = CardBody,
                                    modifier = Modifier.padding(top = 6.dp),
                                )
                            }
                        1 ->
                            Column(Modifier.fillMaxWidth().padding(16.dp)) {
                                Text("Technical Specs", style = CardTitle)
                                Text(
                                    "• Layer-phase fade, slide, and scale",
                                    style = CardBody,
                                    modifier = Modifier.padding(top = 8.dp),
                                )
                                Text(
                                    "• Interruptible spring retargeting",
                                    style = CardBody,
                                    modifier = Modifier.padding(top = 4.dp),
                                )
                                Text(
                                    "• Inert exit ghosts keep state until gone",
                                    style = CardBody,
                                    modifier = Modifier.padding(top = 4.dp),
                                )
                                Text(
                                    "• Z-order via child region ordering",
                                    style = CardBody,
                                    modifier = Modifier.padding(top = 4.dp),
                                )
                                Text(
                                    "• Zero duplicate live copies on rapid taps",
                                    style = CardBody,
                                    modifier = Modifier.padding(top = 4.dp),
                                )
                            }
                        else ->
                            Column(Modifier.fillMaxWidth().padding(16.dp)) {
                                Text("Notes", style = CardTitle)
                                Text(
                                    "Tap tabs rapidly mid-flight to see the card retarget its size and revive leaving ghosts cleanly.",
                                    style = CardBody,
                                    modifier = Modifier.padding(top = 6.dp),
                                )
                                Text(
                                    "Each tab mounts once and disposes only after its exit animation settles.",
                                    style = CardBody,
                                    modifier = Modifier.padding(top = 6.dp),
                                )
                            }
                    }
                }

                // 3. Crossfade status pill.
                Text(
                    "Crossfade",
                    style = SectionHeading,
                    modifier = Modifier.padding(top = 24.dp, bottom = 8.dp),
                )
                Row(
                    Modifier.fillMaxWidth()
                        .background(0xFFF3EDF7.toInt(), RoundedCornerShape(16.dp))
                        .clickable { statusIndex = (statusIndex + 1) % StatusLabels.size }
                        .padding(16.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("Tap to cycle status:", style = CardBody)
                    Crossfade(targetState = statusIndex) { idx ->
                        val bg =
                            when (idx) {
                                0 -> 0xFFE8DEF8.toInt()
                                1 -> 0xFFFFE082.toInt()
                                else -> 0xFFC8E6C9.toInt()
                            }
                        Box(
                            Modifier.background(bg, RoundedCornerShape(12.dp))
                                .padding(horizontal = 12.dp, vertical = 4.dp)
                        ) {
                            Text(StatusLabels[idx], style = TabText, color = 0xFF1D192B.toInt())
                        }
                    }
                }
            }
        }
    }
}
