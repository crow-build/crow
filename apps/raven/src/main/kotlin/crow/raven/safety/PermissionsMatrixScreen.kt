package crow.raven.safety

import crow.agent.AgentProfile
import crow.agent.Capability
import crow.agent.CapabilityGrantState
import crow.agent.VaultItemDescriptor
import crow.lens.Button
import crow.lens.ButtonSize
import crow.lens.ButtonVariant
import crow.lens.Lens
import crow.lens.LensRadius
import crow.lens.ListGroup
import crow.lens.ListRow
import crow.lens.SegmentedControl
import crow.lens.SelectRow
import crow.raven.chrome.GlassIconButton
import crow.raven.chrome.GroupedPage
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
import crow.symbols.Symbols
import crow.symbols.rounded.ChevronRight
import crow.symbols.rounded.History
import crow.system.Permissions
import crow.system.permissions
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.FlowRow
import crow.ui.FontWeight
import crow.ui.Icon
import crow.ui.Modifier
import crow.ui.Role
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.Text
import crow.ui.background
import crow.ui.border
import crow.ui.clickable
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.minimumTouchTarget
import crow.ui.padding
import crow.ui.semantics
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * "Who can do what" (`RAVEN-R7.md` §3): what each raven may use, by raven or by permission.
 *
 * - Every permission offers all of its choices ([CapabilityRow]) and takes effect at once, also for
 *   a raven that is working.
 * - Permissions that Android has to give Raven first say so when it hasn't, and are listed at the
 *   end with a way to turn them on.
 * - All [ReactiveScopeStore] reads and writes run off the UI thread (`Dispatchers.IO`).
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
    val filterTab = signal(0) // 0 = By raven, 1 = By permission
    val selectedRavenId = signal<String?>(initialRavenId)
    // The raven picked, or the main one: also once the one picked is gone.
    val shownRaven by {
        ravens.list.value.run { find { it.id == selectedRavenId.value } ?: find { it.primary } ?: firstOrNull() }
    }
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

    fun change(ravenId: String, capability: Capability, next: CapabilityGrantState) {
        val current = scopesByAgent.peek()
        scopesByAgent.value =
            current + (ravenId to (current[ravenId].orEmpty() + (capability to next)))
        reactiveScopes.setGrantStateAsync(ravenId, capability, next)
        // Turning Vault off also takes this raven off every vault item, on the process scope so
        // pressing Back cannot cancel it (`RAVEN-R7.md` §3).
        if (
            next == CapabilityGrantState.Denied &&
                capability == Capability.Vault &&
                reactiveVault != null
        ) {
            vaultDescriptors.value = vaultDescriptors.peek().map { it.withoutAgent(ravenId) }
            reactiveVault.revokeAgentEverywhereInBackground(ravenId)
        }
    }

    fun revokeVaultItem(itemId: String, ravenId: String) {
        val vault = reactiveVault ?: return
        vaultDescriptors.value =
            vaultDescriptors.peek().map { if (it.id == itemId) it.withoutAgent(ravenId) else it }
        vault.revokeAgentFromItemInBackground(itemId, ravenId)
    }

    GroupedPage(
        title = "Who can do what",
        onBack = onBack,
        action = {
            GlassIconButton(
                symbol = Symbols.Rounded.History,
                contentDescription = "Activity log",
                onClick = { onOpenActivity(null) },
            )
        },
    ) {
        Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
            SegmentedControl(
                items = listOf("By raven", "By permission"),
                selected = filterTab.value,
                onSelect = { filterTab.value = it },
                modifier = Modifier.fillMaxWidth(),
            )
        }

        if (filterTab.value == 0) {
            if (ravens.list.value.size > 1) {
                FlowRow(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    For(ravens.list.value, key = { it.id }) { raven ->
                        RavenChip(
                            raven = raven,
                            selected = shownRaven?.id == raven.id,
                            onClick = { selectedRavenId.value = raven.id },
                        )
                    }
                }
            }
            // One raven at a time, made anew for each, so nothing of the last one shows.
            For(listOfNotNull(shownRaven?.id), key = { it }) { ravenId ->
                RavenPermissions(
                    name = shownRaven?.identity?.name.orEmpty(),
                    scopes = scopesByAgent.value[ravenId].orEmpty(),
                    permissions = permissions,
                    sharedVaultItems =
                        vaultDescriptors.value.filter { ravenId in it.policy.allowedAgents },
                    onChange = { capability, next -> change(ravenId, capability, next) },
                    onRevokeVaultItem = { itemId -> revokeVaultItem(itemId, ravenId) },
                    onOpenActivity = { onOpenActivity(ravenId) },
                )
            }
        } else {
            ListGroup {
                SelectRow(
                    title = "Permission",
                    subtitle = CapabilityMeta.info(selectedCapability.value).description,
                    items = CapabilityMeta.active.map { it.label },
                    selected =
                        CapabilityMeta.active.indexOfFirst {
                            it.capability == selectedCapability.value
                        },
                    onSelect = { selectedCapability.value = CapabilityMeta.active[it].capability },
                    divider = false,
                )
            }
            For(listOf(selectedCapability.value), key = { it }) { capability ->
                ListGroup(header = "Ravens") {
                    For(ravens.list.value, key = { it.id }) { raven ->
                        val ravenId = raven.id
                        val shared by {
                            vaultDescriptors.value.count { ravenId in it.policy.allowedAgents }
                        }
                        CapabilityRow(
                            capability = capability,
                            title = raven.identity.name,
                            subtitle =
                                when {
                                    capability != Capability.Vault || shared == 0 -> null
                                    shared == 1 -> "1 item shared"
                                    else -> "$shared items shared"
                                },
                            state =
                                scopesByAgent.value[ravenId]?.get(capability)
                                    ?: CapabilityGrantState.Ask,
                            onChange = { next -> change(ravenId, capability, next) },
                            leading = { RavenAvatar(identity = raven.identity, sizeDp = 30f) },
                        )
                    }
                    if (capability == Capability.Vault && onOpenVault != null) {
                        ListRow("Manage vault", onClick = onOpenVault, divider = false)
                    }
                }
            }
        }

        if (permissions != null) PhonePermissionsGroup(permissions, appHost)
    }
}

private fun VaultItemDescriptor.withoutAgent(ravenId: String): VaultItemDescriptor =
    if (ravenId in policy.allowedAgents) {
        copy(policy = policy.copy(allowedAgents = policy.allowedAgents - ravenId))
    } else {
        this
    }

@Ui
private fun RavenPermissions(
    name: String,
    scopes: Map<Capability, CapabilityGrantState>,
    @Once permissions: Permissions?,
    sharedVaultItems: List<VaultItemDescriptor>,
    @Once onChange: (Capability, CapabilityGrantState) -> Unit,
    @Once onRevokeVaultItem: (itemId: String) -> Unit,
    @Once onOpenActivity: () -> Unit,
) {
    ListGroup(
        footer =
            "Ask first means it stops and asks you before it does something. Shell commands and " +
                "messages to other people always ask."
    ) {
        for ((index, info) in CapabilityMeta.active.withIndex()) {
            val onPhone by {
                permissions == null ||
                    PhonePermissions.status(info.capability, permissions) == PermissionStatus.Granted
            }
            val state by { scopes[info.capability] ?: CapabilityGrantState.Ask }
            CapabilityRow(
                capability = info.capability,
                state = state,
                subtitle =
                    if (onPhone || state == CapabilityGrantState.Denied) null
                    else "Off in Android",
                onChange = { next -> onChange(info.capability, next) },
                divider = index < CapabilityMeta.active.lastIndex,
            )
        }
    }
    if (sharedVaultItems.isNotEmpty()) {
        ListGroup(header = "Shared vault items") {
            For(sharedVaultItems, key = { it.id }) { item ->
                val itemId = item.id
                ListRow(
                    title = item.label,
                    subtitle = item.maskedHint.ifBlank { null },
                    trailing = {
                        Button(
                            onClick = { onRevokeVaultItem(itemId) },
                            variant = ButtonVariant.Outline,
                            size = ButtonSize.Sm,
                            modifier = Modifier.contentDescription("Revoke ${item.label} from $name"),
                        ) {
                            Text("Revoke")
                        }
                    },
                )
            }
        }
    }
    ListGroup {
        ListRow(
            title = "What $name did",
            onClick = onOpenActivity,
            modifier = Modifier.contentDescription("Activity for $name"),
            leading = {
                Icon(
                    Symbols.Rounded.History,
                    size = 22.dp,
                    tint = Lens.colors.mutedForeground,
                    contentDescription = null,
                )
            },
            divider = false,
        )
    }
}

/** What Android lets Raven itself use (`RAVEN-R8.md` §6.2), and the way to change it. */
@Ui
private fun PhonePermissionsGroup(@Once permissions: Permissions, @Once appHost: AppHost?) {
    ListGroup(
        header = "Phone permissions",
        footer = "What Android lets this app use. No raven can use something that's off here.",
    ) {
        val shown = PhonePermissions.CHIP_CAPABILITIES
        for ((index, capability) in shown.withIndex()) {
            val label = PhonePermissions.chipLabel(capability)
            val status by { PhonePermissions.status(capability, permissions) }
            val special = PhonePermissions.specialAccessFor(capability) != null
            ListRow(
                title = label,
                onClick = { PhonePermissions.onChipClick(capability, permissions, appHost) },
                modifier =
                    Modifier.semantics {
                        role = Role.Button
                        contentDescription = "$label phone permission"
                        stateDescription { phoneStatusLabel(status, special) }
                    },
                leading = { CapabilityIcon(capability) },
                trailing = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            if (status == PermissionStatus.Granted) "On" else "Off",
                            style = Lens.typography.body,
                        )
                        Icon(
                            Symbols.Rounded.ChevronRight,
                            size = 22.dp,
                            tint = Lens.colors.tertiaryLabel,
                            contentDescription = null,
                        )
                    }
                },
                divider = index < shown.lastIndex,
            )
        }
    }
}

/** What a phone permission is, and what tapping it does. */
private fun phoneStatusLabel(status: PermissionStatus, opensSettings: Boolean): String =
    when {
        opensSettings ->
            if (status == PermissionStatus.Granted) "On, opens settings" else "Off, opens settings"
        status == PermissionStatus.Granted -> "On, opens app settings"
        status == PermissionStatus.PermanentlyDenied -> "Off, opens app settings"
        else -> "Off, tap to grant"
    }

@Ui
private fun RavenChip(raven: AgentProfile, selected: Boolean, @Once onClick: () -> Unit) {
    Row(
        Modifier.minimumTouchTarget()
            .background(if (selected) Lens.colors.accent else Lens.colors.card, RavenChipShape)
            .border(1.dp, if (selected) Lens.colors.accent else Lens.colors.border, RavenChipShape)
            .clickable(onClick = onClick)
            .semantics { selected { selected } }
            .padding(start = 7.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RavenAvatar(identity = raven.identity, sizeDp = 24f)
        Text(
            text = raven.identity.name,
            style = Lens.typography.subheadline.copy(fontWeight = FontWeight.Medium),
            color = if (selected) Lens.colors.onAccent else Lens.colors.foreground,
            maxLines = 1,
        )
    }
}

private val RavenChipShape = RoundedCornerShape(LensRadius.md)
