package crow.raven.settings

import crow.lens.Badge
import crow.lens.BadgeVariant
import crow.lens.Button
import crow.lens.ButtonSize
import crow.lens.ButtonVariant
import crow.lens.Input
import crow.lens.Lens
import crow.lens.ListGroup
import crow.lens.ListRow
import crow.lens.RadioGroup
import crow.lens.RadioItem
import crow.lens.SegmentedControl
import crow.lens.Switch
import crow.raven.chrome.GlassActionPill
import crow.raven.chrome.StatusBarGlass
import crow.raven.chrome.resolveAccent
import crow.raven.data.ApiKeyStore
import crow.raven.data.BackendMode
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
import crow.runtime.PasswordTransformation
import crow.runtime.TextState
import crow.runtime.Ui
import crow.signals.signal
import crow.symbols.Symbols
import crow.symbols.rounded.ArrowBack
import crow.symbols.rounded.ChevronRight
import crow.symbols.rounded.PhotoLibrary
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.CircleShape
import crow.ui.Column
import crow.ui.Icon
import crow.ui.ImeAction
import crow.ui.KeyboardOptions
import crow.ui.KeyboardType
import crow.ui.Modifier
import crow.ui.Row
import crow.ui.ScrollState
import crow.ui.Text
import crow.ui.align
import crow.ui.background
import crow.ui.border
import crow.ui.clickable
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.imePadding
import crow.ui.minimumTouchTarget
import crow.ui.navigationBarsPadding
import crow.ui.padding
import crow.ui.semantics
import crow.ui.size
import crow.ui.statusBarsPadding
import crow.ui.verticalScroll
import crow.ui.wallpaperColor
import crow.ui.weight

/**
 * Settings screen: BYOK OpenRouter API key (encrypted on the device), the model (any OpenRouter
 * model, on its own page; default `openai/gpt-6-luna`), reasoning effort (Low / Medium / High,
 * default High), Light/Dark appearance, and a debug switch for `FakeBackend`.
 */
@Ui
internal fun SettingsScreen(
    @Once settings: ChatSettings,
    @Once keys: ChatKeys,
    @Once models: ModelCatalog,
    @Once ravens: Ravens,
    @Once reactiveScopes: ReactiveScopeStore,
    @Once onOpenModels: () -> Unit,
    @Once onOpenPermissions: () -> Unit,
    @Once onOpenVault: () -> Unit = {},
    @Once onOpenNotificationAccess: () -> Unit = {},
    @Once onBack: () -> Unit,
) {
    val scrollState = ScrollState()
    val wallpaper = wallpaperColor()
    Box(Modifier.fillMaxSize().background(Lens.colors.groupedBackground)) {
        Column(
            Modifier.fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding()
                .verticalScroll(scrollState)
                .padding(top = 64.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // 1. Bring-your-own keys, encrypted on the device
            ApiKeyGroup(
                header = "OPENROUTER API KEY",
                placeholder = "sk-or-…",
                store = keys.openRouter,
                footer =
                    "Chat replies. Encrypted on this device with the Android Keystore. Never backed up, never logged.",
            )
            ApiKeyGroup(
                header = "FAL API KEY",
                placeholder = "fal key…",
                store = keys.fal,
                footer = "Image generation with fal.ai. Stored the same way.",
            )

            // 2. Model: any OpenRouter model, picked on its own page
            ListGroup(
                header = "MODEL",
                footer = "Models run through OpenRouter and bill to your OpenRouter account.",
            ) {
                // Not a ListRow: its subtitle is read once, and both lines follow the pick.
                Row(
                    Modifier.fillMaxWidth()
                        .clickable(onClick = onOpenModels)
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            ModelPicker.name(settings.modelId.value, models.models.value),
                            style = Lens.typography.body,
                        )
                        Text(
                            settings.modelId.value,
                            style = Lens.typography.subheadline,
                            color = Lens.colors.mutedForeground,
                        )
                    }
                    Icon(
                        symbol = Symbols.Rounded.ChevronRight,
                        size = 20.dp,
                        tint = Lens.colors.mutedForeground,
                        contentDescription = null,
                    )
                }
            }

            // 3. Image model (fal.ai; the chat model decides when to draw)
            ListGroup(
                header = "IMAGE MODEL",
                footer = "Images run through fal.ai and bill to your fal account.",
            ) {
                Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                    RadioGroup(Modifier.fillMaxWidth()) {
                        for (option in ImageModelOption.entries) {
                            Column(
                                Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                RadioItem(
                                    selected = settings.imageModel.value == option,
                                    onClick = { settings.imageModel.value = option },
                                    label = option.label,
                                )
                                Text(
                                    text = option.description,
                                    style = Lens.typography.caption1,
                                    color = Lens.colors.mutedForeground,
                                    modifier = Modifier.padding(start = 28.dp, bottom = 4.dp),
                                )
                            }
                        }
                    }
                }
            }

            // Dictation: the composer's mic (on this phone by default; Whisper with the fal key)
            ListGroup(
                header = "DICTATION",
                footer =
                    "The mic in the composer types what you say. Nothing is sent until you send it.",
            ) {
                Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                    RadioGroup(Modifier.fillMaxWidth()) {
                        for (option in DictationEngine.entries) {
                            Column(
                                Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                RadioItem(
                                    selected = settings.dictationEngine.value == option,
                                    onClick = { settings.dictationEngine.value = option },
                                    label = option.label,
                                )
                                Text(
                                    text = option.description,
                                    style = Lens.typography.caption1,
                                    color = Lens.colors.mutedForeground,
                                    modifier = Modifier.padding(start = 28.dp, bottom = 4.dp),
                                )
                            }
                        }
                    }
                }
            }

            // 4. Reasoning effort (Low / Medium / High, default High)
            ListGroup(
                header = "REASONING EFFORT",
                footer =
                    "Sent as reasoning.effort on every request. Higher effort thinks longer and costs more.",
            ) {
                Box(Modifier.fillMaxWidth().padding(16.dp)) {
                    SegmentedControl(
                        items = ChatEffort.entries.map { it.label },
                        selected =
                            ChatEffort.entries.indexOf(settings.effort.value).coerceAtLeast(0),
                        onSelect = { idx ->
                            ChatEffort.entries.getOrNull(idx)?.let { settings.effort.value = it }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            // 5. Appearance: light/dark, theme color, glass
            ListGroup(header = "APPEARANCE") {
                Column(
                    Modifier.fillMaxWidth().padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    SegmentedControl(
                        items = ThemeMode.entries.map { it.label },
                        selected = ThemeMode.entries.indexOf(settings.theme.value).coerceAtLeast(0),
                        onSelect = { idx ->
                            ThemeMode.entries.getOrNull(idx)?.let { settings.theme.value = it }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text("Theme color", style = Lens.typography.subheadline)
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        for (accent in ChatAccent.entries) {
                            // Only offer the wallpaper when the device reports its colors.
                            if (accent != ChatAccent.Wallpaper || wallpaper.value != null) {
                                AccentSwatch(
                                    accent = accent,
                                    color = resolveAccent(accent, wallpaper.value),
                                    selected = settings.accent.value == accent,
                                    onSelect = { settings.accent.value = accent },
                                )
                            }
                        }
                    }
                    Text("Glass", style = Lens.typography.subheadline)
                    SegmentedControl(
                        items = GlassLook.entries.map { it.name },
                        selected = GlassLook.entries.indexOf(settings.glass.value).coerceAtLeast(0),
                        onSelect = { idx ->
                            GlassLook.entries.getOrNull(idx)?.let { settings.glass.value = it }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            // 6. Notifications: default daily budget, quiet hours, and permission banner
            NotificationSettingsSection(settings = settings)

            // 7. Safety & permissions: "Who can do what", Vault, Simple/Strict default, reset specialists
            SafetySettingsSection(
                settings = settings,
                ravens = ravens,
                reactiveScopes = reactiveScopes,
                onOpenPermissions = onOpenPermissions,
                onOpenVault = onOpenVault,
                onOpenNotificationAccess = onOpenNotificationAccess,
            )

            // 8. Assistant: Digital assistant role and default-off screen-text toggle
            AssistantSettingsSection(settings = settings)

            // 9. Timers: shown only when the OS requires user permission for exact alarms
            ExactAlarmsSettingsGroup()

            // 10. Debug backend switcher (selects FakeBackend for offline testing / emulator checks)
            ListGroup(
                header = "DEBUG",
                footer =
                    "FakeBackend streams canned replies offline. Cues: trigger:long, trigger:image, trigger:card, trigger:auth, trigger:rate, trigger:refusal, trigger:think.",
            ) {
                ListRow(
                    title = "Use FakeBackend (offline)",
                    subtitle = "Stream canned responses without an API key",
                    divider = false,
                    trailing = {
                        Switch(
                            // TalkBack read it as an unnamed switch: it takes the row's title.
                            modifier = Modifier.contentDescription("Use FakeBackend (offline)"),
                            checked = settings.backend.value == BackendMode.Fake,
                            onCheckedChange = { enabled ->
                                settings.backend.value =
                                    if (enabled) BackendMode.Fake else BackendMode.OpenRouter
                            },
                        )
                    },
                )
            }
        }

        StatusBarGlass(Modifier.align(Alignment.TopCenter))

        // Floating glass back pill
        GlassActionPill(
            symbol = Symbols.Rounded.ArrowBack,
            contentDescription = "Back",
            title = "Settings",
            onClick = onBack,
            modifier =
                Modifier.align(Alignment.TopStart)
                    .statusBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
        )
    }
}

/** [id]'s name: from OpenRouter's list, else a suggested model's label, else the id itself. */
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
            .background(color, CircleShape)
            // A hairline keeps a dark accent (Zinc) visible on the dark card.
            .border(1.dp, Lens.colors.border, CircleShape)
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

/** One bring-your-own key: status, a masked field, Save and Clear, and what happened. */
@Ui
private fun ApiKeyGroup(
    @Once header: String,
    @Once placeholder: String,
    @Once store: ApiKeyStore,
    @Once footer: String,
) {
    val input = TextState("")
    val feedback = signal<String?>(null)

    fun save() {
        val raw = input.text.trim()
        if (raw.isEmpty()) {
            feedback.value = "Enter a key first."
            return
        }
        try {
            store.setKey(raw)
        } catch (_: IllegalStateException) {
            feedback.value = "Couldn't save the key on this device. Please try again."
            return
        }
        input.setText("")
        feedback.value = if (store.isPersistent) "Key saved." else "Key saved for this session."
    }

    ListGroup(header = header, footer = footer) {
        Column(
            Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Status", style = Lens.typography.subheadline)
                if (store.hasKey.value) {
                    Badge(text = "Saved", variant = BadgeVariant.Default)
                } else {
                    Badge(text = "Not set", variant = BadgeVariant.Secondary)
                }
            }
            Input(
                state = input,
                placeholder = placeholder,
                keyboardOptions =
                    KeyboardOptions(
                        type = KeyboardType.Password,
                        imeAction = ImeAction.Done,
                        autoCorrect = false,
                    ),
                onImeAction = {
                    save()
                    true
                },
                outputTransformation = PasswordTransformation(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = ::save, variant = ButtonVariant.Default, size = ButtonSize.Sm) {
                    Text("Save key")
                }
                if (store.hasKey.value) {
                    Button(
                        onClick = {
                            feedback.value =
                                try {
                                    store.clearKey()
                                    "Key cleared."
                                } catch (_: IllegalStateException) {
                                    "Couldn't remove the key. Please try again."
                                }
                        },
                        variant = ButtonVariant.Outline,
                        size = ButtonSize.Sm,
                    ) {
                        Text("Clear")
                    }
                }
            }
            if (feedback.value != null) {
                Text(
                    text = feedback.value.orEmpty(),
                    style = Lens.typography.footnote,
                    color = Lens.colors.mutedForeground,
                )
            }
        }
    }
}
