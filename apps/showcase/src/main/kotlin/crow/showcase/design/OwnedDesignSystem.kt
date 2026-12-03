package crow.showcase.design

import crow.color.ColorContrast
import crow.runtime.Once
import crow.runtime.Ui
import crow.style.Interaction
import crow.style.style
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.ButtonBase
import crow.ui.Column
import crow.ui.FontWeight
import crow.ui.GlassStyle
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.SwitchBase
import crow.ui.Text
import crow.ui.TextStyle
import crow.ui.background
import crow.ui.border
import crow.ui.clip
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.glass
import crow.ui.padding
import crow.ui.size

/**
 * A small design system of your own, built only on core's unstyled bases (`ButtonBase`,
 * `SwitchBase`), `crow-style`, and `crow-color`, with no `crow-lens` or `crow-material3` imports:
 * what any app can build. Shown beside Lens and Material 3 on the Design tab.
 */
@Ui
internal fun OwnedCard(
    dark: Boolean,
    @Once modifier: Modifier = Modifier,
    content: @Ui () -> Unit,
) {
    val shape = RoundedCornerShape(14.dp)
    Column(
        modifier
            .fillMaxWidth()
            .background(if (dark) 0xFF18181B.toInt() else 0xFFFFFFFF.toInt(), shape)
            .border(1.dp, if (dark) 0xFF27272A.toInt() else 0xFFE4E4E7.toInt(), shape)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        content()
    }
}

@Ui
internal fun OwnedButton(
    label: String,
    accent: Int,
    @Once onClick: () -> Unit,
    @Once modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(10.dp)
    val btnStyle = style {
        shape(shape)
        padding(horizontal = 14.dp, vertical = 9.dp)
        background { accent }
        contentColor { ColorContrast.bestOnColor(accent) }
        textStyle(TextStyle(fontSizeSp = 13f, fontWeight = FontWeight.SemiBold))
        pressed { scale(0.96f) }
    }
    ButtonBase(
        onClick = onClick,
        modifier = modifier.clip(shape),
        style = btnStyle,
        interaction = Interaction(),
    ) {
        Text(label)
    }
}

@Ui
internal fun OwnedSwitchRow(
    @Once label: String,
    checked: Boolean,
    accent: Int,
    dark: Boolean,
    @Once onCheckedChange: (Boolean) -> Unit,
) {
    val trackShape = RoundedCornerShape(999.dp)
    val thumbShape = RoundedCornerShape(999.dp)
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            style = TextStyle(fontSizeSp = 13f, fontWeight = FontWeight.Medium),
            color = if (dark) 0xFFFAFAFA.toInt() else 0xFF09090B.toInt(),
        )
        SwitchBase(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier =
                Modifier.size(46.dp, 26.dp)
                    .background(
                        if (checked) accent
                        else if (dark) 0xFF3F3F46.toInt() else 0xFFD4D4D8.toInt(),
                        trackShape,
                    )
                    .padding(3.dp),
            interaction = Interaction(),
        ) {
            Box(
                Modifier.fillMaxWidth(),
                contentAlignment = if (checked) Alignment.CenterEnd else Alignment.CenterStart,
            ) {
                Box(
                    Modifier.size(20.dp)
                        .glass(GlassStyle.Lens, thumbShape)
                        .background(0xFFFFFFFF.toInt(), thumbShape)
                )
            }
        }
    }
}
