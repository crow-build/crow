package crow.raven.safety

import crow.agent.AgentProfile
import crow.agent.Capability
import crow.agent.CapabilityGrantState
import crow.lens.Badge
import crow.lens.BadgeVariant
import crow.lens.Button
import crow.lens.ButtonSize
import crow.lens.ButtonVariant
import crow.lens.Lens
import crow.lens.LensRadius
import crow.lens.SegmentedControl
import crow.lens.Switch
import crow.raven.chrome.GlassActionPill
import crow.raven.chrome.GlassIconButton
import crow.raven.chrome.StatusBarGlass
import crow.raven.ravens.RavenAvatar
import crow.raven.ravens.Ravens
import crow.runtime.For
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.currentCoroutineScope
import crow.signals.effect
import crow.signals.getValue
import crow.signals.onCleanup
import crow.signals.provideDelegate
import crow.signals.signal
import crow.symbols.Symbols
import crow.symbols.rounded.ArrowBack
import crow.symbols.rounded.History
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Column
import crow.ui.FlowRow
import crow.ui.FontWeight
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.ScrollState
import crow.ui.Text
import crow.ui.TextOverflow
import crow.ui.align
import crow.ui.background
import crow.ui.border
import crow.ui.clickable
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.minimumTouchTarget
import crow.ui.navigationBarsPadding
import crow.ui.padding
import crow.ui.semantics
import crow.ui.statusBarsPadding
import crow.ui.verticalScroll
import crow.ui.weight
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private val MatrixCardShape = RoundedCornerShape(LensRadius.lg)
private val FilterChipShape = RoundedCornerShape(LensRadius.sm)

/**
 * "Who can do what" matrix screen (`RAVEN-R7.md` §3): ravens × the six active R7 capabilities
 * (`WorkspaceRead`, `WorkspaceWrite`, `WorkspaceShell`, `Timers`, `ImageGeneration`, `Vault`;
 * reserved R8/R9 capabilities stay hidden).
 *
 * - Filterable **By raven** (all ravens or one specific raven) or **By capability** (answering
 *   "who has Vault / Timers access?").
 * - Every switch is immediately revocable (`OFF = Denied`, `ON = Allowed`) with TalkBack labels
 *   such as `"Allow Shopping to use Timers"`, and `Shell` displays an `"Always asks"` badge.
 * - All [ReactiveScopeStore] reads and writes run strictly off the UI thread (`Dispatchers.IO`).
 * - One tap opens either the combined activity log (top bar) or a specific raven's log (card
 *   header).
 */
@Ui
internal fun PermissionsMatrixScreen(
    @Once ravens: Ravens,
    @Once reactiveScopes: ReactiveScopeStore,
    @Once initialRavenId: String? = null,
    @Once onOpenActivity: (ravenId: String?) -> Unit,
    @Once onBack: () -> Unit,
) {
    val scope = currentCoroutineScope()
    val scopesByAgent = signal<Map<String, Map<Capability, CapabilityGrantState>>>(emptyMap())
    val filterTab = signal(0) // 0 = By raven, 1 = By capability
    val selectedRavenId = signal<String?>(initialRavenId)
    val selectedCapability = signal<Capability>(Capability.WorkspaceRead)

    var loadJob: Job? = null
    effect({ ravens.list.value to reactiveScopes.version.value }) { (profiles, _), _ ->
        loadJob?.cancel()
        val ids = profiles.map { it.id }
        loadJob =
            scope.launch {
                scopesByAgent.value = reactiveScopes.loadAll(ids)
            }
    }
    onCleanup { loadJob?.cancel() }

    fun toggle(ravenId: String, capability: Capability, allow: Boolean) {
        val next = if (allow) CapabilityGrantState.Allowed else CapabilityGrantState.Denied
        val current = scopesByAgent.peek()
        val updatedAgent = LinkedHashMap(current[ravenId].orEmpty())
        updatedAgent[capability] = next
        scopesByAgent.value = current + (ravenId to updatedAgent)
        reactiveScopes.setGrantStateAsync(ravenId, capability, next)
    }

    Box(Modifier.fillMaxSize().background(Lens.colors.groupedBackground)) {
        Column(
            Modifier.fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .verticalScroll(ScrollState())
                .padding(top = 68.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Primary view toggle: By raven vs By capability
            Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                SegmentedControl(
                    items = listOf("By raven", "By capability"),
                    selected = filterTab.value,
                    onSelect = { filterTab.value = it },
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            if (filterTab.value == 0) {
                // Raven filter chips (shown when multiple ravens exist or opened focused on one)
                if (ravens.list.value.size > 1 || selectedRavenId.value != null) {
                    FlowRow(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FilterChip(
                            label = "All ravens",
                            selected = selectedRavenId.value == null,
                            onClick = { selectedRavenId.value = null },
                        )
                        For(ravens.list.value, key = { it.id }) { raven ->
                            FilterChip(
                                label = raven.identity.name,
                                selected = selectedRavenId.value == raven.id,
                                onClick = { selectedRavenId.value = raven.id },
                            )
                        }
                    }
                }

                // Raven cards
                val visibleRavens by {
                    selectedRavenId.value?.let { target ->
                        ravens.list.value.filter { it.id == target }
                    } ?: ravens.list.value
                }

                For(visibleRavens, key = { it.id }) { raven ->
                    RavenPermissionCard(
                        raven = raven,
                        agentScopes = scopesByAgent.value[raven.id].orEmpty(),
                        onToggle = { cap, allow -> toggle(raven.id, cap, allow) },
                        onOpenActivity = { onOpenActivity(raven.id) },
                    )
                }
            } else {
                // Capability filter chips (active 6 R7 capabilities only)
                FlowRow(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    for (info in CapabilityMeta.active) {
                        FilterChip(
                            label = info.shortLabel,
                            selected = selectedCapability.value == info.capability,
                            onClick = { selectedCapability.value = info.capability },
                        )
                    }
                }

                // Capability card listing every raven
                CapabilityPermissionCard(
                    info = CapabilityMeta.info(selectedCapability.value),
                    ravens = ravens.list.value,
                    scopesByAgent = scopesByAgent.value,
                    onToggle = { ravenId, allow -> toggle(ravenId, selectedCapability.value, allow) },
                    onOpenActivity = onOpenActivity,
                )
            }
        }

        StatusBarGlass(Modifier.align(Alignment.TopCenter))

        Row(
            Modifier.fillMaxWidth()
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GlassActionPill(
                symbol = Symbols.Rounded.ArrowBack,
                contentDescription = "Back",
                title = "Who can do what",
                onClick = onBack,
            )
            GlassIconButton(
                symbol = Symbols.Rounded.History,
                contentDescription = "Activity log",
                onClick = { onOpenActivity(null) },
            )
        }
    }
}

@Ui
private fun RavenPermissionCard(
    raven: AgentProfile,
    agentScopes: Map<Capability, CapabilityGrantState>,
    @Once onToggle: (Capability, Boolean) -> Unit,
    @Once onOpenActivity: () -> Unit,
) {
    Column(
        Modifier.fillMaxWidth()
            .padding(horizontal = 16.dp)
            .background(Lens.colors.card, MatrixCardShape)
            .border(1.dp, Lens.colors.border, MatrixCardShape),
    ) {
        // Card header: avatar, name, Primary badge, one-tap Activity button
        Row(
            Modifier.fillMaxWidth().padding(start = 14.dp, end = 8.dp, top = 12.dp, bottom = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RavenAvatar(identity = raven.identity, sizeDp = 36f)
            Row(
                Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = raven.identity.name,
                    style = Lens.typography.headline,
                    color = Lens.colors.foreground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (raven.primary) {
                    Badge(text = "Primary", variant = BadgeVariant.Secondary)
                }
            }
            Button(
                onClick = onOpenActivity,
                variant = ButtonVariant.Ghost,
                size = ButtonSize.Sm,
                modifier = Modifier.contentDescription("Activity for ${raven.identity.name}"),
            ) {
                Text("Activity")
            }
        }

        Box(Modifier.fillMaxWidth().height(0.5f.dp).background(Lens.colors.separator))

        for ((index, info) in CapabilityMeta.active.withIndex()) {
            val state by { agentScopes[info.capability] ?: CapabilityGrantState.Ask }
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = info.label,
                            style = Lens.typography.body,
                            color = Lens.colors.foreground,
                        )
                        if (info.isAlwaysAsk) {
                            Badge(text = "Always asks", variant = BadgeVariant.Secondary)
                        }
                    }
                    Text(
                        text = CapabilityMeta.stateSubtitle(info.capability, state),
                        style = Lens.typography.footnote,
                        color = Lens.colors.mutedForeground,
                    )
                }
                Switch(
                    checked = state == CapabilityGrantState.Allowed,
                    onCheckedChange = { allow -> onToggle(info.capability, allow) },
                    modifier =
                        Modifier.contentDescription(
                            CapabilityMeta.switchLabel(raven.identity.name, info.capability)
                        ),
                )
            }
            if (index < CapabilityMeta.active.lastIndex) {
                Box(
                    Modifier.fillMaxWidth()
                        .padding(start = 14.dp)
                        .height(0.5f.dp)
                        .background(Lens.colors.separator)
                )
            }
        }
    }
}

@Ui
private fun CapabilityPermissionCard(
    info: CapabilityInfo,
    ravens: List<AgentProfile>,
    scopesByAgent: Map<String, Map<Capability, CapabilityGrantState>>,
    @Once onToggle: (ravenId: String, allow: Boolean) -> Unit,
    @Once onOpenActivity: (ravenId: String) -> Unit,
) {
    Column(
        Modifier.fillMaxWidth()
            .padding(horizontal = 16.dp)
            .background(Lens.colors.card, MatrixCardShape)
            .border(1.dp, Lens.colors.border, MatrixCardShape),
    ) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = info.label,
                    style = Lens.typography.headline,
                    color = Lens.colors.foreground,
                )
                if (info.isAlwaysAsk) {
                    Badge(text = "Always asks", variant = BadgeVariant.Secondary)
                }
            }
            Text(
                text = info.description,
                style = Lens.typography.footnote,
                color = Lens.colors.mutedForeground,
            )
        }

        Box(Modifier.fillMaxWidth().height(0.5f.dp).background(Lens.colors.separator))

        For(ravens, key = { it.id }) { raven ->
            val state by { scopesByAgent[raven.id]?.get(info.capability) ?: CapabilityGrantState.Ask }
            Row(
                Modifier.fillMaxWidth()
                    .clickable { onOpenActivity(raven.id) }
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RavenAvatar(identity = raven.identity, sizeDp = 32f)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = raven.identity.name,
                        style = Lens.typography.body,
                        color = Lens.colors.foreground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = CapabilityMeta.stateSubtitle(info.capability, state),
                        style = Lens.typography.footnote,
                        color = Lens.colors.mutedForeground,
                    )
                }
                Switch(
                    checked = state == CapabilityGrantState.Allowed,
                    onCheckedChange = { allow -> onToggle(raven.id, allow) },
                    modifier =
                        Modifier.contentDescription(
                            CapabilityMeta.switchLabel(raven.identity.name, info.capability)
                        ),
                )
            }
        }
    }
}

/** Rounded-corner filter chip (never pill/semicircle ends, per Lens shape standard). */
@Ui
private fun FilterChip(
    label: String,
    selected: Boolean,
    @Once onClick: () -> Unit,
) {
    Box(
        Modifier.minimumTouchTarget()
            .background(
                if (selected) Lens.colors.accent else Lens.colors.card,
                FilterChipShape,
            )
            .border(
                width = 1.dp,
                color = if (selected) Lens.colors.accent else Lens.colors.border,
                shape = FilterChipShape,
            )
            .clickable(onClick = onClick)
            .semantics { this.selected = selected }
            .padding(horizontal = 12.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = Lens.typography.footnote.copy(fontWeight = FontWeight.SemiBold),
            color = if (selected) Lens.colors.onAccent else Lens.colors.foreground,
        )
    }
}
