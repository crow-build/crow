package crow.raven.settings

import crow.color.ColorContrast
import crow.lens.Lens
import crow.lens.ListGroup
import crow.lens.ListRow
import crow.lens.RadioGroup
import crow.lens.RadioItem
import crow.lens.SegmentedControl
import crow.lens.SwitchRow
import crow.raven.chrome.GroupedPage
import crow.raven.chrome.resolveAccent
import crow.raven.connect.OpenRouterConnector
import crow.raven.data.ChatAccent
import crow.raven.data.ChatEffort
import crow.raven.data.ChatKeys
import crow.raven.data.ChatSettings
import crow.raven.data.DictationEngine
import crow.raven.data.GlassLook
import crow.raven.data.ImageModelOption
import crow.raven.data.ThemeMode
import crow.raven.models.ModelCatalog
import crow.raven.models.ModelPicker
import crow.raven.notify.NotificationSettingsSection
import crow.raven.ravens.Ravens
import crow.raven.safety.AssistantSettingsSection
import crow.raven.safety.ReactiveScopeStore
import crow.raven.safety.SafetySettingsSection
import crow.raven.timers.ExactAlarmsSettingsGroup
import crow.runtime.Once
import crow.runtime.Ui
import crow.symbols.Symbols
import crow.symbols.rounded.PhotoLibrary
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.CircleShape
import crow.ui.Column
import crow.ui.Icon
import crow.ui.Modifier
import crow.ui.Row
import crow.ui.Text
import crow.ui.appContext
import crow.ui.background
import crow.ui.border
import crow.ui.clickable
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.minimumTouchTarget
import crow.ui.openUrl
import crow.ui.padding
import crow.ui.semantics
import crow.ui.size
import crow.ui.wallpaperColor

/** One of Settings' pages. */
@Ui
internal fun SettingsPageScreen(
    @Once page: SettingsPage,
    @Once settings: ChatSettings,
    @Once keys: ChatKeys,
    @Once connector: OpenRouterConnector,
    @Once models: ModelCatalog,
    @Once ravens: Ravens,
    @Once reactiveScopes: ReactiveScopeStore,
    @Once onOpenModels: () -> Unit = {},
    @Once onOpenPermissions: () -> Unit = {},
    @Once onOpenVault: () -> Unit = {},
    @Once onOpenNotificationAccess: () -> Unit = {},
    @Once onBack: () -> Unit,
) {
    GroupedPage(title = page.title, onBack = onBack) {
        when (page) {
            SettingsPage.Connections -> ConnectionsPage(keys, connector)
            SettingsPage.Replies -> RepliesPage(settings, models, onOpenModels)
            SettingsPage.PicturesAndVoice -> PicturesAndVoicePage(settings)
            SettingsPage.Appearance -> AppearancePage(settings)
            SettingsPage.Notifications -> {
                NotificationSettingsSection(settings = settings)
                ExactAlarmsSettingsGroup()
            }
            SettingsPage.Safety ->
                SafetySettingsSection(
                    settings = settings,
                    ravens = ravens,
                    reactiveScopes = reactiveScopes,
                    onOpenPermissions = onOpenPermissions,
                    onOpenVault = onOpenVault,
                    onOpenNotificationAccess = onOpenNotificationAccess,
                )
            SettingsPage.Assistant -> AssistantSettingsSection(settings = settings)
            SettingsPage.About -> AboutPage()
        }
    }
}

@Ui
private fun RepliesPage(
    @Once settings: ChatSettings,
    @Once models: ModelCatalog,
    @Once onOpenModels: () -> Unit,
) {
    ListGroup(header = "Model", footer = "A raven can have its own model: set it on the raven's page.") {
        ListRow(
            title = ModelPicker.name(settings.modelId.value, models.models.value),
            subtitle = settings.modelId.value,
            onClick = onOpenModels,
            divider = false,
        )
    }
    ListGroup(header = "Thinking", footer = "Higher effort thinks longer and costs more.") {
        SegmentedControl(
            items = ChatEffort.entries.map { it.label },
            selected = ChatEffort.entries.indexOf(settings.effort.value),
            onSelect = { idx -> settings.effort.value = ChatEffort.entries[idx] },
            modifier = Modifier.fillMaxWidth().padding(16.dp),
        )
    }
}

@Ui
private fun PicturesAndVoicePage(@Once settings: ChatSettings) {
    ListGroup(header = "Pictures", footer = "Pictures run through fal and bill to your fal account.") {
        RadioGroup(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
            for (option in ImageModelOption.entries) {
                RadioItem(
                    selected = settings.imageModel.value == option,
                    onClick = { settings.imageModel.value = option },
                    label = option.label,
                    description = option.description,
                )
            }
        }
    }
    ListGroup(
        header = "Dictation",
        footer = "The mic in the composer types what you say. Nothing is sent until you send it.",
    ) {
        RadioGroup(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
            for (option in DictationEngine.entries) {
                RadioItem(
                    selected = settings.dictationEngine.value == option,
                    onClick = { settings.dictationEngine.value = option },
                    label = option.label,
                    description = option.description,
                )
            }
        }
    }
}

@Ui
private fun AppearancePage(@Once settings: ChatSettings) {
    val wallpaper = wallpaperColor()
    ListGroup(header = "Theme") {
        SegmentedControl(
            items = ThemeMode.entries.map { it.label },
            selected = ThemeMode.entries.indexOf(settings.theme.value),
            onSelect = { idx -> settings.theme.value = ThemeMode.entries[idx] },
            modifier = Modifier.fillMaxWidth().padding(16.dp),
        )
    }
    ListGroup(header = "Color") {
        SwitchRow(
            title = "Match each raven",
            subtitle = "Every conversation takes its raven's color",
            checked = settings.accent.value == ChatAccent.Raven,
            onCheckedChange = { on ->
                settings.accent.value = if (on) ChatAccent.Raven else ChatAccent.Blue
            },
        )
        Row(
            Modifier.fillMaxWidth().padding(16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            for (accent in ChatAccent.entries) {
                // Only offer the wallpaper when the device reports its colors.
                if (
                    accent != ChatAccent.Raven &&
                        (accent != ChatAccent.Wallpaper || wallpaper.value != null)
                ) {
                    AccentSwatch(
                        accent = accent,
                        color = resolveAccent(accent, wallpaper.value),
                        selected = settings.accent.value == accent,
                        onSelect = { settings.accent.value = accent },
                    )
                }
            }
        }
    }
    ListGroup(header = "Glass", footer = "The look of the bars and buttons that float over a chat.") {
        SegmentedControl(
            items = GlassLook.entries.map { it.label },
            selected = GlassLook.entries.indexOf(settings.glass.value),
            onSelect = { idx -> settings.glass.value = GlassLook.entries[idx] },
            modifier = Modifier.fillMaxWidth().padding(16.dp),
        )
    }
}

/**
 * One theme-color choice: a filled circle, ringed when selected; the wallpaper one carries a glyph.
 */
@Ui
private fun AccentSwatch(
    @Once accent: ChatAccent,
    color: Int,
    selected: Boolean,
    @Once onSelect: () -> Unit,
) {
    Box(
        Modifier.size(36.dp)
            .minimumTouchTarget()
            .border(2.dp, if (selected) Lens.colors.foreground else 0x00000000, CircleShape)
            .padding(4.dp)
            // As it will look: the theme lightens a dark accent (Zinc) for the dark theme.
            .background(
                ColorContrast.ensureContrast(color, Lens.colors.card, ColorContrast.WCAG_AA),
                CircleShape,
            )
            .clickable(onClick = onSelect)
            .semantics { this.selected = selected }
            .contentDescription("${accent.label} theme color"),
        contentAlignment = Alignment.Center,
    ) {
        if (accent == ChatAccent.Wallpaper) {
            Icon(
                symbol = Symbols.Rounded.PhotoLibrary,
                size = 14.dp,
                tint = 0xFFFFFFFF.toInt(),
                contentDescription = null,
            )
        }
    }
}

private const val SOURCE_URL = "https://github.com/crow-build/crow/tree/main/apps/raven"
private const val LICENSE_URL = "https://github.com/crow-build/crow/blob/main/LICENSE"
private const val ACKNOWLEDGMENTS_URL = "https://github.com/crow-build/crow/blob/main/ACKNOWLEDGMENTS.md"

@Ui
private fun AboutPage() {
    val context = appContext()
    val version =
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }
            .getOrNull()
            ?: "Unknown"
    ListGroup {
        ListRow(title = "Version", trailing = { Text(version, style = Lens.typography.body) }, divider = false)
    }
    ListGroup(header = "Your data") {
        Column(
            Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                "Raven has no server and no tracking. Your ravens, their files and your chats live on " +
                    "this phone, and in your phone's own backup if you have one.",
                style = Lens.typography.subheadline,
            )
            Text(
                "To answer, a raven sends the conversation and what it needs from its files to " +
                    "OpenRouter and the model you picked. Pictures and Whisper dictation go to fal. " +
                    "The receipt under each reply shows exactly what was sent.",
                style = Lens.typography.subheadline,
            )
        }
    }
    ListGroup {
        ListRow(title = "Source code", subtitle = "Raven is open source", onClick = { context.openUrl(SOURCE_URL) })
        ListRow(title = "License", subtitle = "Apache 2.0", onClick = { context.openUrl(LICENSE_URL) })
        ListRow(
            title = "Acknowledgments",
            subtitle = "The work Raven builds on",
            onClick = { context.openUrl(ACKNOWLEDGMENTS_URL) },
            divider = false,
        )
    }
}
