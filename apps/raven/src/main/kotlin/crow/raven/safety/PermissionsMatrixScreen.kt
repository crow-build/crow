package crow.raven.safety

import crow.agent.AgentProfile
import crow.agent.Capability
import crow.agent.CapabilityGrantState
import crow.agent.VaultItemDescriptor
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
import crow.runtime.AppHost
import crow.runtime.For
import crow.runtime.LocalAppHost
import crow.runtime.LocalProcessHost
import crow.runtime.Once
import crow.runtime.PermissionStatus
import crow.runtime.Ui
import crow.signals.currentCoroutineScope
import crow.signals.effect
import crow.signals.getValue
import crow.signals.onCleanup
import crow.signals.provideDelegate
import crow.signals.signal
import crow.system.Permissions
import crow.system.permissions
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
import crow.ui.Role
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
import kotlinx.coroutines.CancellationException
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
    @Once reactiveVault: ReactiveVaultStore? = null,
    @Once initialRavenId: String? = null,
    @Once onOpenActivity: (ravenId: String?) -> Unit,
    @Once onOpenVault: (() -> Unit)? = null,
    @Once onBack: () -> Unit,
) {
    val scope = currentCoroutineScope()
    val processHost = LocalProcessHost.current
    val appHost = LocalAppHost.current
    val permissions = processHost?.permissions
    val scopesByAgent = signal<Map<String, Map<Capability, CapabilityGrantState>>>(emptyMap())
    val vaultDescriptors = signal<List<VaultItemDescriptor>>(emptyList())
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
    var vaultLoadJob: Job? = null
    if (reactiveVault != null) {
        effect({ reactiveVault.version.value }) { _, _ ->
            vaultLoadJob?.cancel()
            vaultLoadJob =
                scope.launch {
                    try {
                        vaultDescriptors.value = reactiveVault.loadDescriptors()
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Exception) {
                        // Keep previous descriptors on transient read error.
                    }
                }
        }
    }
    onCleanup {
        loadJob?.cancel()
        vaultLoadJob?.cancel()
    }

    fun toggle(ravenId: String, capability: Capability, allow: Boolean) {
        val next = if (allow) CapabilityGrantState.Allowed else CapabilityGrantState.Denied
        val current = scopesByAgent.peek()
        val updatedAgent = LinkedHashMap(current[ravenId].orEmpty())
        updatedAgent[capability] = next
        scopesByAgent.value = current + (ravenId to updatedAgent)
        reactiveScopes.setGrantStateAsync(ravenId, capability, next)
        // Turning Vault OFF also removes ravenId from every vault item's allowedAgents on process scope
        // so pressing Back cannot cancel vault revocation (`RAVEN-R7.md` §3).
        if (!allow && capability == Capability.Vault && reactiveVault != null) {
            vaultDescriptors.value =
                vaultDescriptors.peek().map { desc ->
                    if (ravenId in desc.policy.allowedAgents) {
                        desc.copy(policy = desc.policy.copy(allowedAgents = desc.policy.allowedAgents - ravenId))
                    } else {
                        desc
                    }
                }
            reactiveVault.revokeAgentEverywhereInBackground(ravenId)
        }
    }

    fun revokeVaultItem(itemId: String, ravenId: String) {
        val vault = reactiveVault ?: return
        vaultDescriptors.value =
            vaultDescriptors.peek().map { desc ->
                if (desc.id == itemId && ravenId in desc.policy.allowedAgents) {
                    desc.copy(policy = desc.policy.copy(allowedAgents = desc.policy.allowedAgents - ravenId))
                } else {
                    desc
                }
            }
        vault.revokeAgentFromItemInBackground(itemId, ravenId)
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
            // Phone-level OS runtime permissions (`RAVEN-R8.md` §6.2): Location, Contacts, Calendar.
            if (permissions != null) {
                PhonePermissionsCard(
                    permissions = permissions,
                    appHost = appHost,
                )
            }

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
                    val ravenId = raven.id
                    RavenPermissionCard(
                        raven = raven,
                        agentScopes = scopesByAgent.value[raven.id].orEmpty(),
                        sharedVaultItems =
                            vaultDescriptors.value.filter { raven.id in it.policy.allowedAgents },
                        onToggle = { cap, allow -> toggle(ravenId, cap, allow) },
                        onRevokeVaultItem = { itemId -> revokeVaultItem(itemId, ravenId) },
                        onOpenActivity = { onOpenActivity(ravenId) },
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
                    vaultDescriptors =
                        if (selectedCapability.value == Capability.Vault) vaultDescriptors.value
                        else emptyList(),
                    onToggle = { ravenId, allow -> toggle(ravenId, selectedCapability.value, allow) },
                    onOpenVault = onOpenVault,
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
    sharedVaultItems: List<VaultItemDescriptor>,
    @Once onToggle: (Capability, Boolean) -> Unit,
    @Once onRevokeVaultItem: (itemId: String) -> Unit,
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
        if (sharedVaultItems.isNotEmpty()) {
            Box(Modifier.fillMaxWidth().height(0.5f.dp).background(Lens.colors.separator))
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "Shared vault items",
                    style = Lens.typography.caption1,
                    color = Lens.colors.mutedForeground,
                )
                For(sharedVaultItems, key = { it.id }) { item ->
                    val itemId = item.id
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = item.label,
                                style = Lens.typography.subheadline,
                                color = Lens.colors.foreground,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (item.maskedHint.isNotBlank()) {
                                Text(
                                    text = item.maskedHint,
                                    style = Lens.typography.caption1,
                                    color = Lens.colors.mutedForeground,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        Button(
                            onClick = { onRevokeVaultItem(itemId) },
                            variant = ButtonVariant.Outline,
                            size = ButtonSize.Sm,
                            modifier =
                                Modifier.contentDescription(
                                    "Revoke ${item.label} from ${raven.identity.name}"
                                ),
                        ) {
                            Text("Revoke")
                        }
                    }
                }
            }
        }
    }
}

@Ui
private fun CapabilityPermissionCard(
    info: CapabilityInfo,
    ravens: List<AgentProfile>,
    scopesByAgent: Map<String, Map<Capability, CapabilityGrantState>>,
    vaultDescriptors: List<VaultItemDescriptor>,
    @Once onToggle: (ravenId: String, allow: Boolean) -> Unit,
    @Once onOpenVault: (() -> Unit)?,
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
            val sharedCount by {
                vaultDescriptors.count { raven.id in it.policy.allowedAgents }
            }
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
                        text =
                            if (info.capability == Capability.Vault && sharedCount > 0) {
                                "${CapabilityMeta.stateSubtitle(info.capability, state)} · $sharedCount vault ${if (sharedCount == 1) "item" else "items"}"
                            } else {
                                CapabilityMeta.stateSubtitle(info.capability, state)
                            },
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
        if (info.capability == Capability.Vault && onOpenVault != null) {
            Box(Modifier.fillMaxWidth().height(0.5f.dp).background(Lens.colors.separator))
            Box(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp)) {
                Button(
                    onClick = onOpenVault,
                    variant = ButtonVariant.Outline,
                    size = ButtonSize.Sm,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Manage vault")
                }
            }
        }
    }
}

/**
 * "Phone permissions" card above the per-raven matrix (`RAVEN-R8.md` §6.2): shows OS permission
 * chips for Notifications, Location, Contacts, and Calendar (Assistant joins with R8c2).
 */
@Ui
private fun PhonePermissionsCard(
    @Once permissions: Permissions,
    @Once appHost: AppHost?,
) {
    Column(
        Modifier.fillMaxWidth()
            .padding(horizontal = 16.dp)
            .background(Lens.colors.card, MatrixCardShape)
            .border(1.dp, Lens.colors.border, MatrixCardShape)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = "Phone permissions",
                style = Lens.typography.headline,
                color = Lens.colors.foreground,
            )
            Text(
                text = "Allow on this phone before ravens can ask to use them.",
                style = Lens.typography.footnote,
                color = Lens.colors.mutedForeground,
            )
        }
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            for (cap in PhonePermissions.CHIP_CAPABILITIES) {
                val info = CapabilityMeta.info(cap)
                val isSpecial = PhonePermissions.specialAccessFor(cap) != null
                val status by { PhonePermissions.status(cap, permissions) }
                PhonePermissionChip(
                    label = info.shortLabel,
                    status = status,
                    opensSettingsDirect = isSpecial,
                    onClick = { PhonePermissions.onChipClick(cap, permissions, appHost) },
                )
            }
        }
    }
}

/** Rounded-corner OS permission chip with 48 dp touch target and TalkBack state description. */
@Ui
private fun PhonePermissionChip(
    @Once label: String,
    status: PermissionStatus,
    @Once opensSettingsDirect: Boolean,
    @Once onClick: () -> Unit,
) {
    val granted by { status == PermissionStatus.Granted }
    val stateLabel by {
        if (opensSettingsDirect) {
            if (granted) "On, opens settings" else "Off, opens settings"
        } else {
            when (status) {
                PermissionStatus.Granted -> "On, opens app settings"
                PermissionStatus.PermanentlyDenied -> "Off, opens app settings"
                PermissionStatus.Denied -> "Off, tap to grant"
            }
        }
    }
    Row(
        Modifier.minimumTouchTarget()
            .background(
                if (granted) (Lens.colors.accent and 0x00FFFFFF) or 0x24000000
                else Lens.colors.background,
                FilterChipShape,
            )
            .border(
                width = 1.dp,
                color = if (granted) Lens.colors.accent else Lens.colors.border,
                shape = FilterChipShape,
            )
            .clickable(onClick = onClick)
            .semantics {
                role = Role.Button
                contentDescription = "$label phone permission"
                stateDescription { stateLabel }
            }
            .padding(horizontal = 12.dp, vertical = 7.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = Lens.typography.footnote.copy(fontWeight = FontWeight.SemiBold),
            color = Lens.colors.foreground,
        )
        Text(
            text = if (granted) "On" else "Off",
            style = Lens.typography.caption1.copy(fontWeight = FontWeight.SemiBold),
            color = if (granted) Lens.colors.accent else Lens.colors.mutedForeground,
        )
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
