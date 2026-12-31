package crow.raven.settings

import crow.lens.Lens
import crow.lens.ListGroup
import crow.lens.ListRow
import crow.lens.SwitchRow
import crow.raven.chrome.GroupedPage
import crow.raven.data.BackendMode
import crow.raven.data.ChatKeys
import crow.raven.data.ChatSettings
import crow.raven.models.ModelCatalog
import crow.raven.models.ModelPicker
import crow.raven.notify.label
import crow.runtime.LocalProcessHost
import crow.runtime.Once
import crow.runtime.Ui
import crow.symbols.Symbols
import crow.symbols.rounded.Image
import crow.symbols.rounded.Info
import crow.symbols.rounded.Key
import crow.symbols.rounded.Notifications
import crow.symbols.rounded.Palette
import crow.symbols.rounded.Psychology
import crow.symbols.rounded.Shield
import crow.symbols.rounded.SmartToy
import crow.ui.Icon
import crow.ui.Symbol
import crow.ui.dp

/** The pages behind Settings' rows. */
public enum class SettingsPage(internal val title: String, internal val symbol: Symbol) {
    /** The accounts replies and pictures run on. */
    Connections("Connections", Symbols.Rounded.Key),
    /** The chat model and how hard it thinks. */
    Replies("Replies", Symbols.Rounded.Psychology),
    /** The picture model, and what turns speech into text. */
    PicturesAndVoice("Pictures and voice", Symbols.Rounded.Image),
    /** Light or dark, the theme color, and glass. */
    Appearance("Appearance", Symbols.Rounded.Palette),
    /** How often ravens may speak up, quiet hours, and exact timers. */
    Notifications("Notifications", Symbols.Rounded.Notifications),
    /** What ravens may do and see. */
    Safety("Permissions and safety", Symbols.Rounded.Shield),
    /** Raven as the phone's assistant. */
    Assistant("Digital assistant", Symbols.Rounded.SmartToy),
    /** The version, where data goes, and the source code. */
    About("About Raven", Symbols.Rounded.Info),
}

/**
 * Settings: one row per topic, each saying what it's set to now, so most questions are answered
 * without opening a page.
 */
@Ui
internal fun SettingsScreen(
    @Once settings: ChatSettings,
    @Once keys: ChatKeys,
    @Once models: ModelCatalog,
    @Once onOpen: (SettingsPage) -> Unit,
    @Once onBack: () -> Unit,
) {
    GroupedPage(title = "Settings", onBack = onBack) {
        ListGroup {
            PageRow(SettingsPage.Connections, connectionsSummary(keys), onOpen)
            PageRow(
                SettingsPage.Replies,
                "${ModelPicker.name(settings.modelId.value, models.models.value)} · " +
                    "${settings.effort.value.label} effort",
                onOpen,
            )
            PageRow(
                SettingsPage.PicturesAndVoice,
                "${settings.imageModel.value.label} · ${settings.dictationEngine.value.label}",
                onOpen,
                divider = false,
            )
        }
        ListGroup {
            PageRow(
                SettingsPage.Appearance,
                "${settings.theme.value.label} · ${settings.accent.value.label}",
                onOpen,
            )
            PageRow(
                SettingsPage.Notifications,
                settings.notificationLevel.value.label() +
                    if (settings.quietHoursEnabled.value) " · Quiet hours on" else "",
                onOpen,
                divider = false,
            )
        }
        ListGroup {
            PageRow(SettingsPage.Safety, "Who can do what, and the vault", onOpen)
            PageRow(
                SettingsPage.Assistant,
                "Open Raven with your phone's assistant gesture",
                onOpen,
                divider = false,
            )
        }
        ListGroup { PageRow(SettingsPage.About, null, onOpen, divider = false) }
        if (LocalProcessHost.current?.isDebug == true) DebugGroup(settings)
    }
}

/** What's connected, in a few words. */
private fun connectionsSummary(keys: ChatKeys): String {
    val connected =
        listOfNotNull(
            "OpenRouter".takeIf { keys.openRouter.hasKey.value },
            "fal".takeIf { keys.fal.hasKey.value },
        )
    return if (connected.isEmpty()) "Connect an account to start" else "${connected.joinToString(" and ")} connected"
}

@Ui
private fun PageRow(
    @Once page: SettingsPage,
    summary: String?,
    @Once onOpen: (SettingsPage) -> Unit,
    @Once divider: Boolean = true,
) {
    ListRow(
        title = page.title,
        subtitle = summary,
        onClick = { onOpen(page) },
        leading = {
            Icon(page.symbol, size = 22.dp, tint = Lens.colors.mutedForeground, contentDescription = null)
        },
        divider = divider,
    )
}

/** Debug builds only: replies without a network or a key, and the words that trigger each case. */
@Ui
private fun DebugGroup(@Once settings: ChatSettings) {
    ListGroup(
        header = "DEBUG BUILD",
        footer =
            "Cues: trigger:long, trigger:image, trigger:card, trigger:auth, trigger:rate, " +
                "trigger:refusal, trigger:think.",
    ) {
        SwitchRow(
            title = "Use FakeBackend",
            subtitle = "Canned replies, offline",
            checked = settings.backend.value == BackendMode.Fake,
            onCheckedChange = { fake ->
                settings.backend.value = if (fake) BackendMode.Fake else BackendMode.OpenRouter
            },
            divider = false,
        )
    }
}
