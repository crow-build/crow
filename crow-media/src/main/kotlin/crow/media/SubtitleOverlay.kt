package crow.media

import crow.runtime.For
import crow.runtime.Once
import crow.runtime.Ui
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Column
import crow.ui.Dp
import crow.ui.FontWeight
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.Sp
import crow.ui.Text
import crow.ui.TextAlign
import crow.ui.TextStyle
import crow.ui.background
import crow.ui.clip
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.padding
import crow.ui.sp

/**
 * Visual appearance for [SubtitleOverlay] cues rendered as native Crow `Text` nodes (MEDIA.md
 * §3.7).
 *
 * @param fontSize Text size in scale-independent pixels.
 * @param textColor ARGB color for subtitle text.
 * @param backgroundColor ARGB translucent backdrop behind each cue line.
 * @param cornerRadius Corner radius for cue background pills.
 * @param horizontalPadding Horizontal padding inside each cue pill.
 * @param verticalPadding Vertical padding inside each cue pill.
 * @param bottomMargin Distance from the bottom of the video surface to the caption stack.
 * @param horizontalMargin Minimum horizontal inset from the video surface edges.
 */
public data class SubtitleStyle(
    val fontSize: Sp = 16.sp,
    val textColor: Int = 0xFFFFFFFF.toInt(),
    val backgroundColor: Int = 0xB3000000.toInt(),
    val cornerRadius: Dp = 6.dp,
    val horizontalPadding: Dp = 10.dp,
    val verticalPadding: Dp = 4.dp,
    val bottomMargin: Dp = 24.dp,
    val horizontalMargin: Dp = 16.dp,
)

/**
 * Renders [CrowPlayer.cues] directly as native Crow [Text] nodes with zero Android `SubtitleView`
 * or `media3-ui` dependency (MEDIA.md §3.7).
 *
 * Subscribes only to [CrowPlayer.cues] (`Lane.Immediate`), updating caption lines in place with
 * zero recomposition of surrounding video chrome.
 */
@Ui
public fun SubtitleOverlay(
    @Once player: CrowPlayer,
    @Once modifier: Modifier = Modifier.fillMaxSize(),
    @Once style: SubtitleStyle = SubtitleStyle(),
) {
    val textStyle =
        TextStyle(
            fontSize = style.fontSize,
            color = style.textColor,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.Center,
        )
    Box(
        modifier =
            modifier.padding(
                start = style.horizontalMargin,
                end = style.horizontalMargin,
                bottom = style.bottomMargin,
            ),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            For(
                each = player.cues.value,
                key = { cue -> "${cue.startMs}:${cue.endMs}:${cue.text}" },
            ) { cue ->
                if (cue.text.isNotEmpty()) {
                    Box(
                        Modifier.clip(RoundedCornerShape(style.cornerRadius))
                            .background(style.backgroundColor)
                            .padding(
                                horizontal = style.horizontalPadding,
                                vertical = style.verticalPadding,
                            )
                    ) {
                        Text(cue.text, style = textStyle)
                    }
                }
            }
        }
    }
}
