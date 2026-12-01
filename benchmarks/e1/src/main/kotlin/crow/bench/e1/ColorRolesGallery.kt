package crow.bench.e1

import crow.material3.MaterialTheme
import crow.material3.Surface
import crow.runtime.Once
import crow.runtime.Ui
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Column
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.Text
import crow.ui.border
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.padding
import crow.ui.weight

/**
 * Gallery section displaying Material 3's color roles: accent roles, the full tonal surface
 * hierarchy (`surfaceContainerLowest`..`Highest`, `surfaceDim`, `surfaceBright`), and the fixed
 * accent roles (`primaryFixed`/`Dim`, `secondaryFixed`, `tertiaryFixed`) whose tones stay constant
 * across light and dark themes while adapting to wallpaper dynamic color.
 */
@Ui
internal fun ColorRolesGallery() {
    val scheme = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth()) {
        // Accent roles
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ColorSwatch("Primary", scheme.primary, scheme.onPrimary, Modifier.weight(1f))
            ColorSwatch("Secondary", scheme.secondary, scheme.onSecondary, Modifier.weight(1f))
            ColorSwatch("Tertiary", scheme.tertiary, scheme.onTertiary, Modifier.weight(1f))
        }

        // Surface container hierarchy
        Text(
            "Surface hierarchy",
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.padding(top = 12.dp, bottom = 6.dp),
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ColorSwatch(
                "Lowest",
                scheme.surfaceContainerLowest,
                scheme.onSurface,
                Modifier.weight(1f),
                bordered = true,
            )
            ColorSwatch(
                "Low",
                scheme.surfaceContainerLow,
                scheme.onSurface,
                Modifier.weight(1f),
                bordered = true,
            )
            ColorSwatch(
                "Default",
                scheme.surfaceContainer,
                scheme.onSurface,
                Modifier.weight(1f),
                bordered = true,
            )
        }
        Row(
            Modifier.fillMaxWidth().padding(top = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            ColorSwatch(
                "High",
                scheme.surfaceContainerHigh,
                scheme.onSurface,
                Modifier.weight(1f),
                bordered = true,
            )
            ColorSwatch(
                "Highest",
                scheme.surfaceContainerHighest,
                scheme.onSurface,
                Modifier.weight(1f),
                bordered = true,
            )
            ColorSwatch(
                "Dim",
                scheme.surfaceDim,
                scheme.onSurface,
                Modifier.weight(1f),
                bordered = true,
            )
            ColorSwatch(
                "Bright",
                scheme.surfaceBright,
                scheme.onSurface,
                Modifier.weight(1f),
                bordered = true,
            )
        }

        // Fixed accent roles (constant across light/dark, dynamic with wallpaper)
        Text(
            "Fixed accent roles",
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.padding(top = 12.dp, bottom = 6.dp),
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ColorSwatch("PriFixed", scheme.primaryFixed, scheme.onPrimaryFixed, Modifier.weight(1f))
            ColorSwatch(
                "PriDim",
                scheme.primaryFixedDim,
                scheme.onPrimaryFixedVariant,
                Modifier.weight(1f),
            )
            ColorSwatch(
                "SecFixed",
                scheme.secondaryFixed,
                scheme.onSecondaryFixed,
                Modifier.weight(1f),
            )
            ColorSwatch(
                "TerFixed",
                scheme.tertiaryFixed,
                scheme.onTertiaryFixed,
                Modifier.weight(1f),
            )
        }
    }
}

@Ui
private fun ColorSwatch(
    @Once label: String,
    color: Int,
    contentColor: Int,
    @Once modifier: Modifier = Modifier,
    @Once bordered: Boolean = false,
) {
    val shape = RoundedCornerShape(10.dp)
    val frame =
        if (bordered) {
            modifier.border(1.dp, MaterialTheme.colorScheme.outlineVariant, shape)
        } else {
            modifier
        }
    Surface(
        modifier = frame,
        shape = shape,
        color = color,
        contentColor = contentColor,
    ) {
        Box(
            Modifier.fillMaxWidth().padding(vertical = 10.dp, horizontal = 4.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(label, style = MaterialTheme.typography.labelMedium)
        }
    }
}
