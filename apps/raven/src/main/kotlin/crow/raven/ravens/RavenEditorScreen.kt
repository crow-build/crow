package crow.raven.ravens

import crow.agent.AgentIdentity
import crow.agent.AgentProfile
import crow.agent.AgentTimer
import crow.agent.Capability
import crow.agent.CapabilityGrantState
import crow.lens.AlertDialog
import crow.lens.Button
import crow.lens.ButtonVariant
import crow.lens.Lens
import crow.lens.ListGroup
import crow.lens.ListRow
import crow.lens.ListTextArea
import crow.lens.Sheet
import crow.raven.chrome.GlassActionPill
import crow.raven.chrome.GlassIconButton
import crow.raven.chrome.GroupedPage
import crow.raven.chrome.TopEdge
import crow.raven.chrome.pageMargins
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
import crow.signals.derived
import crow.signals.getValue
import crow.signals.onCleanup
import crow.signals.provideDelegate
import crow.signals.renderEffect
import crow.signals.signal
import crow.symbols.Symbols
import crow.symbols.rounded.ArrowBack
import crow.symbols.rounded.Edit
import crow.symbols.rounded.RestartAlt
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.CircleShape
import crow.ui.Column
import crow.ui.HapticType
import crow.ui.Icon
import crow.ui.Modifier
import crow.ui.Row
import crow.ui.ScrollState
import crow.ui.SheetDetent
import crow.ui.SheetState
import crow.ui.SymbolStyle
import crow.ui.Text
import crow.ui.align
import crow.ui.background
import crow.ui.clickable
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.focusController
import crow.ui.hapticFeedback
import crow.ui.imePadding
import crow.ui.navigationBarsPadding
import crow.ui.padding
import crow.ui.size
import crow.ui.statusBarsPadding
import crow.ui.verticalScroll
import crow.ui.widthIn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Makes a raven ([existing] `null`) or edits one: identity, rules (job and limits) and soul (tone
 * and values), as a form over the raven's open files. An existing raven has no Save button: changes
 * are written as they're made, and going back in any way keeps them. A new raven is written in
 * [draft] until it's created, which opens its conversation ([onCreated]). Every raven but the
 * primary can be deleted, with its memory and conversation ([onDelete]). [model] is the raven's own
 * model, or `""` to follow Settings' ([appModel]); [onPickModel] opens the picker, which sets it.
 */
@Ui
internal fun RavenEditorScreen(
    @Once ravens: Ravens,
    @Once existing: AgentProfile?,
    @Once models: ModelCatalog,
    @Once settings: ChatSettings,
    @Once appModel: Read<String>,
    @Once model: Read<String>,
    @Once draft: RavenDraft = RavenDraft(existing),
    @Once timers: Read<List<AgentTimer>>? = null,
    @Once onCancelTimer: (timerId: String) -> Unit = {},
    @Once onResumeTimer: suspend (timerId: String) -> Unit = {},
    @Once reactiveScopes: ReactiveScopeStore? = null,
    @Once onOpenPermissions: (ravenId: String) -> Unit = {},
    @Once onPickModel: () -> Unit,
    @Once onBack: () -> Unit,
    @Once onCreated: (AgentProfile) -> Unit,
    @Once onDelete: (AgentProfile) -> Unit,
) {
    val scope = currentCoroutineScope()
    val focus = focusController()
    val haptics = hapticFeedback()
    val notifOverride =
        signal(existing?.let { settings.ravenNotificationOverride(it.id) } ?: RavenNotificationOverride())
    val confirmDelete = signal(false)
    val confirmCreate = signal(false)
    val creating = signal(false)
    val proposedScopes =
        signal<Map<Capability, CapabilityGrantState>>(
            RavenScopes.proposedFor(settings.scopeMode.peek(), primary = false)
        )
    val timersSheet = SheetState(detents = listOf(SheetDetent.Medium, SheetDetent.Large))
    val lookSheet = SheetState(detents = listOf(SheetDetent.Medium, SheetDetent.Large))
    val named = derived { draft.name.text.isNotBlank() }

    if (existing != null) {
        saveAsEdited(ravens, settings, existing, draft, model, notifOverride)
    }

    fun identity() =
        AgentIdentity(draft.name.text.trim(), draft.avatar.peek(), draft.color.peek())

    fun askToCreate() {
        if (!named.peek()) return
        focus.clearFocus()
        proposedScopes.value = RavenScopes.proposedFor(settings.scopeMode.peek(), primary = false)
        confirmCreate.value = true
    }

    fun create() {
        if (creating.peek() || !named.peek()) return
        val chosenScopes = LinkedHashMap(proposedScopes.peek())
        val profile =
            AgentProfile(
                id = "",
                identity = identity(),
                soul = draft.soul.text,
                rules = draft.rules.text,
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
                draft.clear()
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
                .padding(pageMargins())
                .padding(top = 84.dp, bottom = if (existing == null) PINNED_ACTION_SPACE else 32.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            PortraitButton(
                draft = draft,
                onClick = {
                    haptics.perform(HapticType.Light)
                    focus.clearFocus()
                    lookSheet.show()
                },
            )
            NameField(
                state = draft.name,
                placeholder = "Name",
                label = "Name",
                modifier =
                    Modifier.widthIn(max = FORM_WIDTH)
                        .padding(start = 24.dp, end = 24.dp, top = 12.dp),
                onDone = { focus.clearFocus() },
            )
            if (existing == null && draft.isEmpty()) {
                Starters(
                    onPick = { starter ->
                        haptics.perform(HapticType.Selection)
                        draft.fill(starter)
                    }
                )
            }
            ListGroup(header = "What it does", footer = "Its job, and where it stops.") {
                ListTextArea(
                    label = "What it does",
                    state = draft.rules,
                    placeholder = "Keep the shopping list and compare prices. Never buy.",
                    minLines = 3,
                )
            }
            ListGroup(
                header = "How it talks",
                footer = "Its tone and values. Safety rules always rank above it.",
            ) {
                ListTextArea(
                    label = "How it talks",
                    state = draft.soul,
                    placeholder = "Warm and brief; asks before guessing.",
                )
            }
            val ownModel by { model.value.isNotEmpty() }
            ListGroup(header = "Model") {
                ListRow(
                    title =
                        if (ownModel) ModelPicker.name(model.value, models.models.value)
                        else SAME_AS_SETTINGS,
                    subtitle =
                        if (ownModel) model.value
                        else ModelPicker.name(appModel.value, models.models.value),
                    onClick = onPickModel,
                    divider = false,
                )
            }
            RavenNotificationRow(settings = settings, override = notifOverride)
            if (existing != null) {
                ListGroup(header = "Activity") {
                    if (timers != null) {
                        ListRow(
                            title = "Timers",
                            subtitle = TimerFormatting.countSummary(timers.value),
                            onClick = { timersSheet.show() },
                        )
                    }
                    ListRow(
                        title = "Permissions and activity",
                        subtitle = "What it can use, and what it did",
                        onClick = { onOpenPermissions(existing.id) },
                        divider = false,
                    )
                }
                if (!existing.primary) {
                    Button(
                        onClick = { confirmDelete.value = true },
                        variant = ButtonVariant.Ghost,
                        modifier = Modifier.padding(top = 8.dp),
                    ) {
                        Text("Delete raven", color = Lens.colors.destructive)
                    }
                }
            }
        }

        if (existing == null) {
            PinnedAction(
                text = "Create raven",
                onClick = ::askToCreate,
                enabled = named.value,
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }
        TopEdge(Modifier.align(Alignment.TopCenter))
        Row(
            Modifier.fillMaxWidth()
                .align(Alignment.TopStart)
                .statusBarsPadding()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GlassActionPill(
                symbol = Symbols.Rounded.ArrowBack,
                contentDescription = "Back",
                title = if (existing == null) "New raven" else "Edit raven",
                onClick = onBack,
            )
            if (existing == null && !draft.isEmpty()) {
                GlassIconButton(
                    symbol = Symbols.Rounded.RestartAlt,
                    contentDescription = "Start over",
                    onClick = {
                        haptics.perform(HapticType.Light)
                        draft.clear()
                    },
                )
            }
        }

        Sheet(state = lookSheet) {
            Column(
                Modifier.fillMaxWidth()
                    .verticalScroll(ScrollState())
                    .padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 28.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                RavenAvatar(
                    identity = AgentIdentity("", draft.avatar.value, draft.color.value),
                    sizeDp = 72f,
                )
                LookPicker(
                    avatar = draft.avatar,
                    color = draft.color,
                    modifier = Modifier.widthIn(max = FORM_WIDTH).padding(top = 24.dp),
                )
            }
        }

        AlertDialog(
            open = confirmDelete.value,
            onDismissRequest = { confirmDelete.value = false },
            title = "Delete ${existing?.identity?.name.orEmpty()}?",
            message = "This removes the raven, its memory and its conversation from this device.",
            confirm = "Delete",
            onConfirm = { if (existing != null) onDelete(existing) },
            dismiss = "Cancel",
            destructive = true,
        )

        if (existing == null) {
            ScopeConfirmCard(
                open = confirmCreate.value,
                ravenName = draft.name.text,
                mode = settings.scopeMode.value,
                scopes = proposedScopes,
                creating = creating.value,
                onDismiss = { confirmCreate.value = false },
                onConfirm = ::create,
            )
        }

        if (existing != null && timers != null) {
            TimersSheet(
                ravenName = existing.identity.name,
                timers = timers,
                state = timersSheet,
                onCancel = onCancelTimer,
                onResume = onResumeTimer,
                onDismiss = { timersSheet.hide() },
            )
        }
    }
}

/**
 * Writes [draft] over [existing] a moment after each change, and at once when the editor closes. A
 * name can't be empty: until there's one, the raven keeps the last it had. Nothing is written once
 * the raven is gone, so deleting it doesn't bring its files back.
 */
private fun saveAsEdited(
    ravens: Ravens,
    settings: ChatSettings,
    existing: AgentProfile,
    draft: RavenDraft,
    model: Read<String>,
    notifOverride: Read<RavenNotificationOverride>,
) {
    val scope = currentCoroutineScope()
    var saved = existing
    var savedOverride = notifOverride.peek()
    val edited = derived {
        existing.copy(
            identity =
                AgentIdentity(
                    draft.name.text.trim().ifEmpty { existing.identity.name },
                    draft.avatar.value,
                    draft.color.value,
                ),
            soul = draft.soul.text,
            rules = draft.rules.text,
            model = model.value.ifEmpty { null },
        )
    }
    fun save() {
        if (ravens.list.peek().none { it.id == existing.id }) return
        val now = edited.peek()
        if (now != saved) {
            ravens.update(now)
            saved = now
        }
        val override = notifOverride.peek()
        if (override != savedOverride) {
            settings.setRavenNotificationOverride(existing.id, override)
            savedOverride = override
        }
    }
    var pending: Job? = null
    renderEffect({ edited.value to notifOverride.value }) { _, previous ->
        if (previous == null) return@renderEffect
        pending?.cancel()
        pending =
            scope.launch {
                delay(SAVE_AFTER_MS)
                save()
            }
    }
    onCleanup {
        pending?.cancel()
        save()
    }
}

/** Long enough not to write a file for every letter. */
private const val SAVE_AFTER_MS = 400L

/** The raven's portrait; tapping it opens the look sheet, as the pencil on it says. */
@Ui
private fun PortraitButton(@Once draft: RavenDraft, @Once onClick: () -> Unit) {
    Box(
        Modifier.size(96.dp).clickable(onClick = onClick).contentDescription("Change its look")
    ) {
        RavenPortrait(identity = AgentIdentity("", draft.avatar.value, draft.color.value), sizeDp = 96f)
        Box(
            Modifier.align(Alignment.BottomEnd)
                .size(32.dp)
                .background(Lens.colors.groupedBackground, CircleShape)
                .padding(3.dp)
                .background(Lens.colors.foreground, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                symbol = Symbols.Rounded.Edit,
                size = 14.dp,
                tint = Lens.colors.groupedBackground,
                style = SymbolStyle.Filled,
                contentDescription = null,
            )
        }
    }
}

/**
 * `USER.md` as the person sees it: what every raven knows about them, edited as text and saved as
 * it's written.
 */
@Ui
internal fun AboutYouScreen(
    @Once ravens: Ravens,
    @Once onBack: () -> Unit,
) {
    val scope = currentCoroutineScope()
    var saved = ravens.userNotes()
    val notes = TextState(saved)
    fun save() {
        val now = notes.text
        if (now == saved) return
        ravens.saveUserNotes(now)
        saved = now
    }
    var pending: Job? = null
    renderEffect({ notes.text }) { _, previous ->
        if (previous == null) return@renderEffect
        pending?.cancel()
        pending =
            scope.launch {
                delay(SAVE_AFTER_MS)
                save()
            }
    }
    onCleanup {
        pending?.cancel()
        save()
    }

    GroupedPage(title = "About you", onBack = onBack) {
        ListGroup(
            header = "What your ravens know",
            footer =
                "Every raven reads this with each message. You and your primary raven keep it up " +
                    "to date. Each raven also has a memory of its own, which the others don't read.",
        ) {
            ListTextArea(
                label = "What your ravens know about you",
                state = notes,
                placeholder = "- Name: Ada\n- Vegetarian\n- Lives in Lisbon",
                minLines = 8,
                maxLines = 18,
            )
        }
    }
}
