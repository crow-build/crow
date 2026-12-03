package crow.showcase.studios

import crow.color.ColorContrast
import crow.color.DynamicPalette
import crow.color.OklchColor
import crow.color.PaletteStyle
import crow.lens.Badge
import crow.lens.BadgeVariant
import crow.lens.Button
import crow.lens.ButtonVariant
import crow.lens.Card
import crow.lens.Lens
import crow.lens.Menu
import crow.lens.MenuDivider
import crow.lens.MenuItem
import crow.lens.ProgressBar
import crow.lens.SegmentedControl
import crow.lens.Skeleton
import crow.lens.Slider
import crow.lens.Switch
import crow.lens.Toaster
import crow.lens.ToasterState
import crow.material3.MaterialTheme
import crow.material3.darkColorScheme
import crow.material3.lightColorScheme
import crow.runtime.Once
import crow.runtime.Ui
import crow.showcase.model.AccentPresets
import crow.showcase.model.LocalShowcaseStore
import crow.showcase.owned.OwnedButton
import crow.showcase.owned.OwnedCard
import crow.showcase.owned.OwnedSwitchRow
import crow.signals.getValue
import crow.signals.onCleanup
import crow.signals.provideDelegate
import crow.signals.signal
import crow.symbols.Symbols
import crow.symbols.rounded.Delete
import crow.symbols.rounded.Favorite
import crow.symbols.rounded.Notifications
import crow.symbols.rounded.Share
import crow.symbols.rounded.Star
import crow.ui.Alignment
import crow.ui.AnchorRef
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Brush
import crow.ui.Column
import crow.ui.FlowRow
import crow.ui.FontWeight
import crow.ui.HapticType
import crow.ui.Icon
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.Spacer
import crow.ui.SymbolEffect
import crow.ui.SymbolStyle
import crow.ui.Text
import crow.ui.TextStyle
import crow.ui.VerticalScroll
import crow.ui.anchor
import crow.ui.background
import crow.ui.border
import crow.ui.clickable
import crow.ui.clip
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.hapticFeedback
import crow.ui.height
import crow.ui.padding
import crow.ui.shimmer
import crow.ui.size
import crow.ui.statusBarsPadding
import crow.ui.weight

/** Full-bleed **OKLCH Color, Material Symbols & Design Systems Studio** (Tab 4: `Design`). */
@Ui
internal fun DesignStudio() {
    val store = LocalShowcaseStore.current
    val haptics = hapticFeedback()

    val hueDeg = signal(255f)
    val lightness = signal(0.58f)
    val designSystemIdx = signal(1) // 0=Owned, 1=Lens, 2=Material 3
    val demoAlerts = signal(true)
    val demoClicks = signal(0)
    val demoLoops = signal(false)
    val lensMenuOpen = signal(false)
    val lensMenuAnchor = AnchorRef()
    val toasterState = ToasterState()
    onCleanup { toasterState.close() }

    val symFilled = signal(false)
    val symWeight = signal(400f)
    val symEffectIdx = signal(0)
    val symTrigger = signal(0)

    val seedArgb by { OklchColor(l = lightness.value, c = 0.20f, h = hueDeg.value).toArgb() }
    val onSeed by { ColorContrast.bestOnColor(seedArgb) }
    val wcag by { ColorContrast.wcagRatio(onSeed, seedArgb) }
    val apca by { ColorContrast.apcaContrast(onSeed, seedArgb) }
    val palette by {
        DynamicPalette.fromSeed(
            seedArgb,
            dark = store.darkTheme.value,
            style = PaletteStyle.Expressive,
        )
    }

    val m3Colors by {
        val p = DynamicPalette.fromSeed(store.accentColor.value, dark = store.darkTheme.value)
        if (store.darkTheme.value) {
            darkColorScheme(primary = p.primary, secondary = p.secondary, tertiary = p.tertiary)
        } else {
            lightColorScheme(primary = p.primary, secondary = p.secondary, tertiary = p.tertiary)
        }
    }

    val symStyle by {
        SymbolStyle(weight = symWeight.value, fill = if (symFilled.value) 1f else 0f)
    }
    val symEffect by {
        when (symEffectIdx.value) {
            0 -> SymbolEffect.Bounce
            1 -> SymbolEffect.Wiggle
            else -> SymbolEffect.Spin
        }
    }

    VerticalScroll(Modifier.fillMaxSize().background(Lens.colors.background).statusBarsPadding()) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // Live Theme & Accent Header
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "Design & Color",
                        style = Lens.typography.title1.copy(fontWeight = FontWeight.Bold),
                        color = Lens.colors.foreground,
                    )
                    Text(
                        "Recolor every screen live with zero remounts",
                        style = Lens.typography.footnote,
                        color = Lens.colors.mutedForeground,
                    )
                }
                Switch(
                    checked = store.darkTheme.value,
                    onCheckedChange = {
                        haptics.perform(HapticType.Selection)
                        store.darkTheme.value = it
                    },
                )
            }

            // Accent swatch pills
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (preset in AccentPresets) {
                    val active by { store.accentColor.value == preset.color }
                    val shape = RoundedCornerShape(999.dp)
                    Row(
                        Modifier.background(
                                if (active) Lens.colors.secondaryBackground else Lens.colors.card,
                                shape,
                            )
                            // The active ring uses Lens's adapted accent: a raw near-black preset
                            // (Zinc) is invisible on dark chips.
                            .border(
                                if (active) 2.dp else 1.dp,
                                if (active) Lens.colors.accent else Lens.colors.border,
                                shape,
                            )
                            .clip(shape)
                            .clickable {
                                haptics.perform(HapticType.Selection)
                                store.accentColor.value = preset.color
                            }
                            .padding(horizontal = 12.dp, vertical = 7.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            Modifier.size(12.dp)
                                .background(preset.color, shape)
                                .border(1.dp, Lens.colors.secondaryLabel, shape)
                        )
                        Text(
                            preset.name,
                            style = Lens.typography.caption1.copy(fontWeight = FontWeight.Medium),
                        )
                    }
                }
            }

            // Full-bleed OKLCH Color & DynamicPalette Mixer
            val heroShape = RoundedCornerShape(24.dp)
            Column(
                Modifier.fillMaxWidth()
                    .background(Brush.linearGradient(listOf(seedArgb, palette.tertiary)), heroShape)
                    .clip(heroShape)
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column {
                        Text(
                            "OKLCH Studio",
                            style = TextStyle(fontSizeSp = 22f, fontWeight = FontWeight.Bold),
                            color = onSeed,
                        )
                        Text(
                            "WCAG ${"%.1f".format(wcag)}:1  ·  APCA Lc ${apca.toInt()}",
                            style = Lens.typography.caption1,
                            color = onSeed,
                        )
                    }
                    Box(
                        Modifier.background(0x33000000, RoundedCornerShape(999.dp))
                            .clip(RoundedCornerShape(999.dp))
                            .clickable {
                                haptics.perform(HapticType.Success)
                                store.accentColor.value = seedArgb
                            }
                            .padding(horizontal = 14.dp, vertical = 8.dp)
                    ) {
                        Text(
                            "Use as Accent",
                            style = Lens.typography.caption1.copy(fontWeight = FontWeight.SemiBold),
                            color = 0xFFFFFFFF.toInt(),
                        )
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PaletteSwatch("Primary", palette.primary, Modifier.weight(1f))
                    PaletteSwatch("Secondary", palette.secondary, Modifier.weight(1f))
                    PaletteSwatch("Tertiary", palette.tertiary, Modifier.weight(1f))
                }
            }

            Card(Modifier.fillMaxWidth()) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Hue ${hueDeg.value.toInt()}°  ·  Lightness ${"%.2f".format(lightness.value)}",
                        style = Lens.typography.caption1,
                        color = Lens.colors.mutedForeground,
                    )
                    Slider(
                        value = hueDeg.value,
                        onValueChange = { hueDeg.value = it },
                        valueRange = 0f..360f,
                    )
                    Slider(
                        value = lightness.value,
                        onValueChange = { lightness.value = it },
                        valueRange = 0.28f..0.82f,
                    )
                }
            }

            // Live design systems comparison: your own (on core's unstyled bases) vs crow-lens vs
            // Material 3
            Text(
                "Design Systems (Same Core)",
                style = Lens.typography.headline,
                color = Lens.colors.foreground,
            )
            SegmentedControl(
                items = listOf("Your Own", "crow-lens", "Material 3"),
                selected = designSystemIdx.value,
                onSelect = {
                    haptics.perform(HapticType.Selection)
                    designSystemIdx.value = it
                },
            )
            when {
                designSystemIdx.value == 0 ->
                    OwnedCard(dark = store.darkTheme.value) {
                        Text("Your Own, on Core's Bases", style = Lens.typography.headline)
                        OwnedSwitchRow(
                            label = "Instant Alerts",
                            checked = demoAlerts.value,
                            accent = store.accentColor.value,
                            dark = store.darkTheme.value,
                            onCheckedChange = { demoAlerts.value = it },
                        )
                        OwnedButton(
                            label = "Tap Action (${demoClicks.value})",
                            accent = store.accentColor.value,
                            dark = store.darkTheme.value,
                            onClick = {
                                haptics.perform(HapticType.Light)
                                demoClicks.value += 1
                            },
                        )
                    }
                designSystemIdx.value == 1 ->
                    Card(Modifier.fillMaxWidth()) {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text(
                                "crow-lens (shadcn × Liquid Glass)",
                                style = Lens.typography.headline,
                            )
                            Text(
                                "Adaptive OKLCH accent & AA status tokens",
                                style = Lens.typography.footnote,
                                color = Lens.colors.secondaryLabel,
                            )
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text("Instant Alerts", style = Lens.typography.subheadline)
                                Switch(
                                    checked = demoAlerts.value,
                                    onCheckedChange = { demoAlerts.value = it },
                                )
                            }
                            Button(
                                onClick = {
                                    haptics.perform(HapticType.Light)
                                    demoClicks.value += 1
                                },
                                variant = ButtonVariant.GlassProminent,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Icon(Symbols.Rounded.Star, size = 18.dp, contentDescription = null)
                                Text("Action (${demoClicks.value})")
                            }
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Box(Modifier.weight(1f).anchor(lensMenuAnchor)) {
                                    Button(
                                        onClick = {
                                            haptics.perform(HapticType.Selection)
                                            lensMenuOpen.value = true
                                        },
                                        variant = ButtonVariant.Secondary,
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Text("Lens Menu")
                                    }
                                }
                                Button(
                                    onClick = {
                                        haptics.perform(HapticType.Success)
                                        toasterState.success(
                                            "Contrast AA verified",
                                            description = "Adaptive accent active",
                                        )
                                    },
                                    variant = ButtonVariant.Outline,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text("Toast")
                                }
                            }
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    "Looping Progress, Skeleton & Shimmer",
                                    style = Lens.typography.subheadline,
                                )
                                Switch(
                                    checked = demoLoops.value,
                                    onCheckedChange = { demoLoops.value = it },
                                )
                            }
                            Text(
                                if (demoLoops.value) "Thinking · Shimmering glyphs"
                                else "Toggle to preview text shimmer",
                                style =
                                    Lens.typography.subheadline.copy(
                                        fontWeight = FontWeight.Medium
                                    ),
                                color = Lens.colors.mutedForeground,
                                modifier = Modifier.shimmer(demoLoops.value),
                            )
                            if (demoLoops.value) {
                                ProgressBar(Modifier.fillMaxWidth())
                                Skeleton(Modifier.fillMaxWidth().height(12.dp))
                            }
                        }
                    }
                else ->
                    MaterialTheme(colorScheme = m3Colors) {
                        Column(
                            Modifier.fillMaxWidth()
                                .background(
                                    MaterialTheme.colorScheme.surfaceContainer,
                                    RoundedCornerShape(20.dp),
                                )
                                .padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text("crow-material3", style = Lens.typography.headline)
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text("Instant Alerts", style = Lens.typography.subheadline)
                                crow.material3.Switch(
                                    checked = demoAlerts.value,
                                    onCheckedChange = { demoAlerts.value = it },
                                )
                            }
                            crow.material3.Button(
                                onClick = {
                                    haptics.perform(HapticType.Light)
                                    demoClicks.value += 1
                                }
                            ) {
                                Icon(Symbols.Rounded.Star, size = 18.dp, contentDescription = null)
                                Text("Material Action (${demoClicks.value})")
                            }
                        }
                    }
            }

            // Kinetic Material Symbols Variable Font Stage
            Card(Modifier.fillMaxWidth()) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Material Symbols Axes", style = Lens.typography.headline)
                        Badge("w${symWeight.value.toInt()}", variant = BadgeVariant.Secondary)
                    }
                    Row(
                        Modifier.fillMaxWidth()
                            .background(Lens.colors.secondaryBackground, RoundedCornerShape(16.dp))
                            .clickable {
                                haptics.perform(HapticType.Light)
                                symTrigger.value += 1
                            }
                            .padding(vertical = 18.dp),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            Symbols.Rounded.Favorite,
                            size = 44.dp,
                            tint = Lens.colors.red,
                            style = symStyle,
                            effect = symEffect,
                            trigger = symTrigger.value,
                        )
                        Icon(
                            Symbols.Rounded.Star,
                            size = 44.dp,
                            tint = Lens.colors.orange,
                            style = symStyle,
                            effect = symEffect,
                            trigger = symTrigger.value,
                        )
                        Icon(
                            Symbols.Rounded.Notifications,
                            size = 44.dp,
                            tint = Lens.colors.accent,
                            style = symStyle,
                            effect = symEffect,
                            trigger = symTrigger.value,
                        )
                    }
                    SegmentedControl(
                        items = listOf("Bounce", "Wiggle", "Spin"),
                        selected = symEffectIdx.value,
                        onSelect = {
                            symEffectIdx.value = it
                            symTrigger.value += 1
                        },
                    )
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "Filled Axis",
                            style = Lens.typography.subheadline,
                            modifier = Modifier.weight(1f),
                        )
                        Switch(
                            checked = symFilled.value,
                            onCheckedChange = {
                                symFilled.value = it
                                symTrigger.value += 1
                            },
                        )
                    }
                    Slider(
                        value = symWeight.value,
                        onValueChange = { symWeight.value = it },
                        valueRange = 200f..700f,
                    )
                }
            }

            Spacer(Modifier.height(104.dp))
        }
    }

    Menu(
        open = lensMenuOpen.value,
        anchor = lensMenuAnchor,
        onDismissRequest = { lensMenuOpen.value = false },
    ) {
        MenuItem(
            label = "Share Palette",
            onClick = {
                lensMenuOpen.value = false
                toasterState.toast("Palette shared")
            },
            icon = Symbols.Rounded.Share,
        )
        MenuDivider()
        MenuItem(
            label = "Reset Default (Locked)",
            onClick = {},
            icon = Symbols.Rounded.Delete,
            destructive = true,
            enabled = false,
        )
    }

    Toaster(toasterState)
}

@Ui
private fun PaletteSwatch(@Once label: String, color: Int, @Once modifier: Modifier = Modifier) {
    val fg by { ColorContrast.bestOnColor(color) }
    Box(
        modifier.height(38.dp).background(color, RoundedCornerShape(12.dp)),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color = fg,
            style = Lens.typography.caption2.copy(fontWeight = FontWeight.SemiBold),
        )
    }
}
