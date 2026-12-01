package crow.bench.e1

import crow.material3.HorizontalDivider
import crow.material3.MaterialTheme
import crow.material3.Surface
import crow.material3.Switch
import crow.material3.Typography
import crow.runtime.Ui
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Arrangement
import crow.ui.Column
import crow.ui.FontWeight
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.Text
import crow.ui.TextStyle
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.padding

/**
 * Gallery section displaying Material 3's full 15-role type scale (display, headline, title, body,
 * label × large, medium, small) with a local toggle that switches the scale live in place via
 * [Typography.applyFrom].
 */
@Ui
internal fun TypographyGallery() {
    val defaultType = Typography()
    val compactType =
        Typography(
            displayLarge = TextStyle(fontSizeSp = 44f, fontWeight = FontWeight.Normal),
            displayMedium = TextStyle(fontSizeSp = 36f, fontWeight = FontWeight.Normal),
            displaySmall = TextStyle(fontSizeSp = 30f, fontWeight = FontWeight.Normal),
            headlineLarge = TextStyle(fontSizeSp = 28f, fontWeight = FontWeight.Normal),
            headlineMedium = TextStyle(fontSizeSp = 24f, fontWeight = FontWeight.Normal),
            headlineSmall = TextStyle(fontSizeSp = 20f, fontWeight = FontWeight.Normal),
            titleLarge = TextStyle(fontSizeSp = 20f, fontWeight = FontWeight.Normal),
            titleMedium = TextStyle(fontSizeSp = 15f, fontWeight = FontWeight.Medium),
            titleSmall = TextStyle(fontSizeSp = 13f, fontWeight = FontWeight.Medium),
            bodyLarge = TextStyle(fontSizeSp = 15f, fontWeight = FontWeight.Normal),
            bodyMedium = TextStyle(fontSizeSp = 13f, fontWeight = FontWeight.Normal),
            bodySmall = TextStyle(fontSizeSp = 11f, fontWeight = FontWeight.Normal),
            labelLarge = TextStyle(fontSizeSp = 13f, fontWeight = FontWeight.Medium),
            labelMedium = TextStyle(fontSizeSp = 11f, fontWeight = FontWeight.Medium),
            labelSmall = TextStyle(fontSizeSp = 10f, fontWeight = FontWeight.Medium),
        )
    var compact by signal(false)
    // Capture the outer ColorScheme reference in a local val so the nested MaterialTheme shares
    // it directly and follows the gallery header's light/dark/dynamic switches live.
    val outerScheme = MaterialTheme.colorScheme

    MaterialTheme(
        colorScheme = outerScheme,
        typography = if (compact) compactType else defaultType,
    ) {
        val type = MaterialTheme.typography
        val scheme = MaterialTheme.colorScheme
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            color = scheme.surfaceContainerLow,
        ) {
            Column(Modifier.fillMaxWidth().padding(16.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Compact scale", style = type.titleMedium)
                    Switch(
                        checked = compact,
                        onCheckedChange = { compact = it },
                        modifier = Modifier.contentDescription("Compact typography scale"),
                    )
                }
                HorizontalDivider(Modifier.padding(vertical = 8.dp))

                Text("Display Large", style = type.displayLarge)
                Text("Display Medium", style = type.displayMedium)
                Text("Display Small", style = type.displaySmall)
                HorizontalDivider(Modifier.padding(vertical = 8.dp))

                Text("Headline Large", style = type.headlineLarge)
                Text("Headline Medium", style = type.headlineMedium)
                Text("Headline Small", style = type.headlineSmall)
                HorizontalDivider(Modifier.padding(vertical = 8.dp))

                Text("Title Large", style = type.titleLarge)
                Text("Title Medium", style = type.titleMedium)
                Text("Title Small", style = type.titleSmall)
                HorizontalDivider(Modifier.padding(vertical = 8.dp))

                Text("Body Large — 16 sp Regular", style = type.bodyLarge)
                Text("Body Medium — 14 sp Regular", style = type.bodyMedium)
                Text("Body Small — 12 sp Regular", style = type.bodySmall)
                HorizontalDivider(Modifier.padding(vertical = 8.dp))

                Text("Label Large — 14 sp Medium", style = type.labelLarge)
                Text("Label Medium — 12 sp Medium", style = type.labelMedium)
                Text("Label Small — 11 sp Medium", style = type.labelSmall)
            }
        }
    }
}
