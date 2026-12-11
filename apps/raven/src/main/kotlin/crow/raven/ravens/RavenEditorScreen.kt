package crow.raven.ravens

import crow.agent.AgentHome
import crow.agent.AgentIdentity
import crow.agent.AgentProfile
import crow.agent.AgentTimer
import crow.agent.Capability
import crow.agent.CapabilityGrantState
import crow.lens.AlertDialog
import crow.lens.Button
import crow.lens.ButtonSize
import crow.lens.ButtonVariant
import crow.lens.Lens
import crow.lens.ListGroup
import crow.lens.TextArea
import crow.raven.chrome.GlassActionPill
import crow.raven.chrome.StatusBarGlass
import crow.raven.data.ChatSettings
import crow.raven.data.RavenNotificationOverride
import crow.raven.models.ModelCatalog
import crow.raven.models.ModelPicker
import crow.raven.models.SAME_AS_SETTINGS
import crow.raven.notify.RavenNotificationRow
import crow.raven.safety.ReactiveScopeStore
import crow.raven.safety.ScopeConfirmCard
import crow.raven.timers.TimerFormatting
import crow.raven.timers.TimersSheet
import crow.runtime.Once
import crow.runtime.TextState
import crow.runtime.Ui
import crow.signals.Read
import crow.signals.currentCoroutineScope
import crow.signals.getValue
import crow.signals.provideDelegate
import crow.signals.signal
import crow.symbols.Symbols
import crow.symbols.rounded.ArrowBack
import crow.symbols.rounded.ChevronRight
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Column
import crow.ui.Icon
import crow.ui.Modifier
import crow.ui.Row
import crow.ui.ScrollState
import crow.ui.SheetDetent
import crow.ui.SheetState
import crow.ui.Text
import crow.ui.align
import crow.ui.background
import crow.ui.clickable
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.imePadding
import crow.ui.navigationBarsPadding
import crow.ui.padding
import crow.ui.statusBarsPadding
import crow.ui.verticalScroll
import crow.ui.weight
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Makes a raven ([existing] `null`) or edits one: identity, soul (tone and values) and rules (job
 * and limits), as a form over the raven's open files. Saving goes back; [onCreated] opens a new
 * raven's conversation. Every raven but the primary can be deleted, with its memory and
 * conversation ([onDelete]). [model] is the raven's own model, or `""` to follow Settings'
 * ([appModel]); [onPickModel] opens the picker, which sets it.
 */
@Ui
internal fun RavenEditorScreen(
    @Once ravens: Ravens,
    @Once existing: AgentProfile?,
    @Once models: ModelCatalog,
    @Once settings: ChatSettings,
    @Once appModel: Read<String>,
    @Once model: Read<String>,
    @Once timers: Read<List<AgentTimer>>? = null,
    @Once onCancelTimer: (timerId: String) -> Unit = {},
    @Once reactiveScopes: ReactiveScopeStore? = null,
    @Once onOpenPermissions: (ravenId: String) -> Unit = {},
    @Once onPickModel: () -> Unit,
    @Once onBack: () -> Unit,
    @Once onCreated: (AgentProfile) -> Unit,
    @Once onDelete: (AgentProfile) -> Unit,
) {
    val scope = currentCoroutineScope()
    val name = TextState(existing?.identity?.name.orEmpty())
    val avatar = signal(existing?.identity?.avatar ?: AgentHome.DEFAULT_AVATAR)
    val color = signal(existing?.identity?.color ?: Ravens.COLORS[1])
    val soul = TextState(existing?.soul.orEmpty())
    val rules = TextState(existing?.rules.orEmpty())
    val notifOverride =
        signal(existing?.let { settings.ravenNotificationOverride(it.id) } ?: RavenNotificationOverride())
    val nameError = signal<String?>(null)
    val confirmDelete = signal(false)
    val confirmCreate = signal(false)
    val creating = signal(false)
    val proposedScopes =
        signal<Map<Capability, CapabilityGrantState>>(
            RavenScopes.proposedFor(settings.scopeMode.peek(), primary = false)
        )
    val timersSheet = SheetState(detents = listOf(SheetDetent.Medium, SheetDetent.Large))

    fun save() {
        val trimmed = name.text.trim()
        if (trimmed.isEmpty()) {
            nameError.value = "Give it a name."
            return
        }
        nameError.value = null
        val identity = AgentIdentity(trimmed, avatar.peek(), color.peek())
        if (existing == null) {
            proposedScopes.value = RavenScopes.proposedFor(settings.scopeMode.peek(), primary = false)
            confirmCreate.value = true
        } else {
            ravens.update(
                existing.copy(
                    identity = identity,
                    soul = soul.text,
                    rules = rules.text,
                    model = model.peek().ifEmpty { null },
                )
            )
            settings.setRavenNotificationOverride(existing.id, notifOverride.peek())
            onBack()
        }
    }

    fun confirmCreateRaven() {
        if (creating.peek()) return
        val trimmed = name.text.trim()
        if (trimmed.isEmpty()) {
            confirmCreate.value = false
            nameError.value = "Give it a name."
            return
        }
        val identity = AgentIdentity(trimmed, avatar.peek(), color.peek())
        val chosenScopes = LinkedHashMap(proposedScopes.peek())
        val profile =
            AgentProfile(
                id = "",
                identity = identity,
                soul = soul.text,
                rules = rules.text,
                model = model.peek().ifEmpty { null },
            )
        creating.value = true
        scope.launch {
            try {
                val created =
                    ravens.createAsync(
                        profile = profile,
                        io = reactiveScopes?.io ?: Dispatchers.IO,
                        beforePublish = { createdProfile ->
                            // Persist explicit scopes BEFORE ravens.list publishes createdProfile
                            // so RavenReplies' Simple-default seeding never races it.
                            reactiveScopes?.setAgentScopes(createdProfile.id, chosenScopes)
                        },
                    )
                settings.setRavenNotificationOverride(created.id, notifOverride.peek())
                confirmCreate.value = false
                onCreated(created)
            } finally {
                creating.value = false
            }
        }
    }

    Box(Modifier.fillMaxSize().background(Lens.colors.groupedBackground)) {
        Column(
            Modifier.fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding()
                .verticalScroll(ScrollState())
                .padding(top = 64.dp, bottom = PINNED_ACTION_SPACE),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            RavenAvatar(
                identity = AgentIdentity(name.text, avatar.value, color.value),
                sizeDp = 72f,
            )
            IdentityFields(name = name, avatar = avatar, color = color)
            if (nameError.value != null) {
                Text(
                    nameError.value.orEmpty(),
                    style = Lens.typography.footnote,
                    color = Lens.colors.destructive,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 32.dp),
                )
            }
            ListGroup(
                header = "SOUL",
                footer = "Its tone and values. Safety rules always rank above it.",
            ) {
                Box(Modifier.fillMaxWidth().padding(16.dp)) {
                    TextArea(
                        state = soul,
                        placeholder = "Warm and brief; asks before guessing.",
                        modifier = Modifier.contentDescription("Soul"),
                        maxLines = 10,
                    )
                }
            }
            ListGroup(header = "RULES", footer = "Its job and its limits.") {
                Box(Modifier.fillMaxWidth().padding(16.dp)) {
                    TextArea(
                        state = rules,
                        placeholder = "Keep the shopping list and compare prices. Never buy.",
                        modifier = Modifier.contentDescription("Rules"),
                        maxLines = 10,
                    )
                }
            }
            ListGroup(header = "MODEL", footer = "Its replies use this model.") {
                Row(
                    Modifier.fillMaxWidth()
                        .clickable(onClick = onPickModel)
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        val own by { model.value.isNotEmpty() }
                        Text(
                            if (own) ModelPicker.name(model.value, models.models.value) else SAME_AS_SETTINGS,
                            style = Lens.typography.body,
                        )
                        Text(
                            if (own) model.value else ModelPicker.name(appModel.value, models.models.value),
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
            RavenNotificationRow(settings = settings, override = notifOverride)
            if (existing != null) {
                ListGroup(
                    header = "SAFETY",
                    footer = "Review what this raven can use and see its recent activity.",
                ) {
                    Row(
                        Modifier.fillMaxWidth()
                            .clickable { onOpenPermissions(existing.id) }
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("Permissions & activity", style = Lens.typography.body)
                            Text(
                                "Manage capabilities and view activity log",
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
            }
            if (existing != null && timers != null) {
                ListGroup(header = "TIMERS", footer = "Scheduled follow-ups and recurring check-ins.") {
                    Row(
                        Modifier.fillMaxWidth()
                            .clickable { timersSheet.show() }
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("Timers", style = Lens.typography.body)
                            Text(
                                TimerFormatting.countSummary(timers.value),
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
            }
            if (existing != null && !existing.primary) {
                Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                    Button(
                        onClick = { confirmDelete.value = true },
                        variant = ButtonVariant.Outline,
                        size = ButtonSize.Lg,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Delete raven")
                    }
                }
            }
        }

        PinnedAction(
            text = if (existing == null) "Create raven" else "Save",
            onClick = ::save,
            modifier = Modifier.align(Alignment.BottomCenter),
        )
        StatusBarGlass(Modifier.align(Alignment.TopCenter))
        GlassActionPill(
            symbol = Symbols.Rounded.ArrowBack,
            contentDescription = "Back",
            title = if (existing == null) "New raven" else existing.identity.name,
            onClick = onBack,
            modifier =
                Modifier.align(Alignment.TopStart)
                    .statusBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
        )

        AlertDialog(
            open = confirmDelete.value,
            onDismissRequest = { confirmDelete.value = false },
            title = "Delete ${existing?.identity?.name.orEmpty()}?",
            message = "This removes the raven, its memory and its conversation from this device.",
            confirm = "Delete",
            onConfirm = {
                confirmDelete.value = false
                if (existing != null) onDelete(existing)
            },
            dismiss = "Cancel",
            destructive = true,
        )

        if (existing == null) {
            ScopeConfirmCard(
                open = confirmCreate.value,
                ravenName = name.text,
                mode = settings.scopeMode.value,
                scopes = proposedScopes,
                creating = creating.value,
                onDismiss = { confirmCreate.value = false },
                onConfirm = ::confirmCreateRaven,
            )
        }

        if (existing != null && timers != null) {
            TimersSheet(
                ravenName = existing.identity.name,
                timers = timers,
                state = timersSheet,
                onCancel = onCancelTimer,
                onDismiss = { timersSheet.hide() },
            )
        }
    }
}

/** `USER.md` as the person sees it: what every raven knows about them, edited as text. */
@Ui
internal fun AboutYouScreen(
    @Once ravens: Ravens,
    @Once onBack: () -> Unit,
) {
    val notes = TextState(ravens.userNotes())

    Box(Modifier.fillMaxSize().background(Lens.colors.groupedBackground)) {
        Column(
            Modifier.fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding()
                .verticalScroll(ScrollState())
                .padding(top = 64.dp, bottom = PINNED_ACTION_SPACE),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ListGroup(
                header = "WHAT YOUR RAVENS KNOW",
                footer =
                    "Every raven reads this with each message. You and your primary raven keep it " +
                        "up to date. Each raven also has its own memory: notes it keeps for itself, " +
                        "which other ravens don't read. Kept on this phone as USER.md.",
            ) {
                Box(Modifier.fillMaxWidth().padding(16.dp)) {
                    TextArea(
                        state = notes,
                        placeholder = "- Name: Ada\n- Vegetarian\n- Lives in Lisbon",
                        modifier = Modifier.contentDescription("What your ravens know about you"),
                        minLines = 6,
                        maxLines = 16,
                    )
                }
            }
        }

        PinnedAction(
            text = "Save",
            onClick = {
                ravens.saveUserNotes(notes.text)
                onBack()
            },
            modifier = Modifier.align(Alignment.BottomCenter),
        )
        StatusBarGlass(Modifier.align(Alignment.TopCenter))
        GlassActionPill(
            symbol = Symbols.Rounded.ArrowBack,
            contentDescription = "Back",
            title = "About you",
            onClick = onBack,
            modifier =
                Modifier.align(Alignment.TopStart)
                    .statusBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
        )
    }
}
