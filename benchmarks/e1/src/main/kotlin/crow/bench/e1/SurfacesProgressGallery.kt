package crow.bench.e1

import crow.material3.CircularProgressIndicator
import crow.material3.FilledTonalButton
import crow.material3.HorizontalDivider
import crow.material3.LinearProgressIndicator
import crow.material3.ListItem
import crow.material3.MaterialTheme
import crow.material3.OutlinedButton
import crow.material3.Surface
import crow.material3.Switch
import crow.material3.darkColorScheme
import crow.material3.lightColorScheme
import crow.motion.animateFloat
import crow.runtime.Ui
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Column
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.Shape
import crow.ui.Text
import crow.ui.background
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.padding
import crow.ui.size
import crow.ui.weight
import kotlin.math.roundToInt

/**
 * Gallery section for Material 3 surfaces, dividers, list items and linear progress indicators,
 * with a local light/dark toggle that switches the section's [MaterialTheme] live in place.
 */
@Ui
internal fun SurfacesProgressGallery() {
    val scheme = lightColorScheme()
    var dark by signal(false)
    var targetProgress by signal(0.35f)
    val animatedProgress by animateFloat { targetProgress }

    MaterialTheme(colorScheme = scheme) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            tonalElevation = 1.dp,
            shadowElevation = 1.dp,
        ) {
            Column(Modifier.fillMaxWidth().padding(16.dp)) {
                // Local light/dark toggle so both themes can be inspected directly on device.
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Dark theme", style = MaterialTheme.typography.titleMedium)
                    Switch(
                        checked = dark,
                        onCheckedChange = { next ->
                            dark = next
                            scheme.applyFrom(if (next) darkColorScheme() else lightColorScheme())
                        },
                        modifier = Modifier.contentDescription("Dark theme"),
                    )
                }

                // Surfaces: tonal elevation, shadow elevation, and automatic LocalContentColor
                // pairing.
                Text(
                    "Surfaces",
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.padding(top = 12.dp, bottom = 8.dp),
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Surface(
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                        tonalElevation = 0.dp,
                    ) {
                        Box(
                            Modifier.padding(vertical = 12.dp, horizontal = 8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text("0 dp", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                    Surface(
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                        tonalElevation = 3.dp,
                    ) {
                        Box(
                            Modifier.padding(vertical = 12.dp, horizontal = 8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text("3 dp", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                    Surface(
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                        tonalElevation = 8.dp,
                    ) {
                        Box(
                            Modifier.padding(vertical = 12.dp, horizontal = 8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text("8 dp", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
                Row(
                    Modifier.fillMaxWidth().padding(top = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Surface(
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                        tonalElevation = 2.dp,
                        shadowElevation = 4.dp,
                    ) {
                        Box(
                            Modifier.padding(vertical = 12.dp, horizontal = 8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text("Shadow 4 dp", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                    Surface(
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.primaryContainer,
                    ) {
                        Box(
                            Modifier.padding(vertical = 12.dp, horizontal = 8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text("Primary container", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }

                // Dividers: full-width and inset.
                Text(
                    "Dividers",
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.padding(top = 16.dp, bottom = 8.dp),
                )
                HorizontalDivider()
                Box(Modifier.padding(top = 8.dp)) {
                    HorizontalDivider(Modifier.padding(horizontal = 24.dp))
                }

                // List items: one-line (56 dp), two-line (72 dp), three-line (88 dp).
                Text(
                    "List items",
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.padding(top = 16.dp, bottom = 8.dp),
                )
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Column(Modifier.fillMaxWidth()) {
                        ListItem(
                            headlineContent = { Text("One-line item") },
                            leadingContent = {
                                Box(
                                    Modifier.size(28.dp)
                                        .background(
                                            MaterialTheme.colorScheme.primaryContainer,
                                            Shape.Circle,
                                        ),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        "A",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    )
                                }
                            },
                            trailingContent = { Text("56 dp") },
                        )
                        HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                        ListItem(
                            headlineContent = { Text("Two-line item") },
                            supportingContent = { Text("Supporting text below the headline") },
                            leadingContent = {
                                Box(
                                    Modifier.size(28.dp)
                                        .background(
                                            MaterialTheme.colorScheme.secondaryContainer,
                                            Shape.Circle,
                                        ),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        "B",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    )
                                }
                            },
                            trailingContent = { Text("72 dp") },
                        )
                        HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                        ListItem(
                            overlineContent = { Text("OVERLINE") },
                            headlineContent = { Text("Three-line item") },
                            supportingContent = { Text("Overline, headline and supporting slot") },
                            trailingContent = { Text("88 dp") },
                        )
                    }
                }

                // Linear progress indicators: determinate (spring-animated) and indeterminate.
                Text(
                    "Linear progress",
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.padding(top = 16.dp, bottom = 8.dp),
                )
                LinearProgressIndicator(
                    progress = { animatedProgress },
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    Modifier.fillMaxWidth().padding(top = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = { targetProgress = (targetProgress - 0.25f).coerceAtLeast(0f) }
                    ) {
                        Text("-25%")
                    }
                    FilledTonalButton(
                        onClick = { targetProgress = (targetProgress + 0.25f).coerceAtMost(1f) }
                    ) {
                        Text("+25%")
                    }
                    Box(
                        Modifier.weight(1f).padding(vertical = 10.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            "${(targetProgress * 100f).roundToInt()}%",
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }

                Text(
                    "Indeterminate",
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.padding(top = 12.dp, bottom = 6.dp),
                )
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())

                // Circular indicators, drawn with core drawBehind (the determinate one follows the
                // buttons above).
                Text(
                    "Circular progress",
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.padding(top = 16.dp, bottom = 8.dp),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                    CircularProgressIndicator(progress = { animatedProgress })
                    CircularProgressIndicator()
                }
            }
        }
    }
}
