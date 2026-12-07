package crow.raven.conversation

import crow.lens.Lens
import crow.lens.LensGlass
import crow.raven.chrome.ComposerGlassShape
import crow.runtime.Once
import crow.runtime.TextState
import crow.runtime.Ui
import crow.signals.derived
import crow.style.style
import crow.symbols.Symbols
import crow.symbols.rounded.Send
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.ButtonBase
import crow.ui.Capitalization
import crow.ui.CircleShape
import crow.ui.Column
import crow.ui.Icon
import crow.ui.KeyboardOptions
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.Text
import crow.ui.TextField
import crow.ui.VerticalScroll
import crow.ui.background
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.glass
import crow.ui.heightIn
import crow.ui.minimumTouchTarget
import crow.ui.padding
import crow.ui.size
import crow.ui.weight

@Ui
internal fun ChatComposerBar(
    @Once composer: TextState,
    isStreaming: Boolean,
    /**
     * When `true` (raven conversations), Stop stays visible AND Send stays enabled for non-blank
     * text while a run is active so the person can steer mid-run (`RAVEN-R6.md` §2). Legacy chats
     * keep the single Stop/Send button.
     */
    canSteer: Boolean = false,
    @Once onSend: () -> Unit,
    @Once onStop: () -> Unit,
) {
    val canSend = derived { composer.text.trim().isNotEmpty() }

    Column(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            Modifier.fillMaxWidth()
                .glass(
                    style = { Lens.glass.chrome },
                    shape = ComposerGlassShape,
                )
                .padding(start = 16.dp, top = 8.dp, end = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            VerticalScroll(
                Modifier.weight(1f).heightIn(min = 36.dp, max = 120.dp).padding(vertical = 6.dp)
            ) {
                TextField(
                    state = composer,
                    modifier = Modifier.fillMaxWidth(),
                    style = Lens.typography.body,
                    keyboardOptions = KeyboardOptions(capitalization = Capitalization.Sentences),
                    singleLine = false,
                    placeholder = {
                        Text(
                            text = "Message…",
                            style = Lens.typography.body,
                            color = Lens.colors.mutedForeground,
                        )
                    },
                )
            }

            if (isStreaming) {
                ButtonBase(
                    onClick = onStop,
                    modifier =
                        Modifier.size(40.dp)
                            .minimumTouchTarget()
                            .contentDescription("Stop")
                            .glass(
                                style = { LensGlass.prominent(Lens.colors.destructive) },
                                shape = CircleShape,
                            ),
                    style = style { shape(CircleShape) },
                ) {
                    Box(
                        Modifier.size(12.dp)
                            .background(0xFFFFFFFF.toInt(), RoundedCornerShape(3.dp))
                    )
                }
            }
            if (!isStreaming || canSteer) {
                ButtonBase(
                    onClick = onSend,
                    modifier =
                        Modifier.size(40.dp)
                            .minimumTouchTarget()
                            .contentDescription("Send")
                            .glass(
                                style = {
                                    if (canSend.value) {
                                        LensGlass.prominent(Lens.colors.accent)
                                    } else {
                                        Lens.glass.control.copy(interactive = false)
                                    }
                                },
                                shape = CircleShape,
                            ),
                    style =
                        style {
                            shape(CircleShape)
                            disabled { alpha(0.45f) }
                        },
                    enabled = canSend.value,
                ) {
                    Icon(
                        symbol = Symbols.Rounded.Send,
                        size = 18.dp,
                        tint =
                            if (canSend.value) Lens.colors.onAccent else Lens.colors.tertiaryLabel,
                        contentDescription = null,
                    )
                }
            }
        }
    }
}
