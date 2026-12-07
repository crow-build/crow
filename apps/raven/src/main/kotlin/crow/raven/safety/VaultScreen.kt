package crow.raven.safety

import crow.agent.VaultAuditEntry
import crow.agent.VaultAuditOutcome
import crow.agent.VaultItemDescriptor
import crow.agent.VaultItemKind
import crow.agent.android.VaultFieldReadResult
import crow.lens.Badge
import crow.lens.BadgeVariant
import crow.lens.Button
import crow.lens.ButtonSize
import crow.lens.ButtonVariant
import crow.lens.Empty
import crow.lens.Lens
import crow.lens.LensRadius
import crow.lens.SegmentedControl
import crow.raven.chrome.GlassActionPill
import crow.raven.chrome.GlassIconButton
import crow.raven.chrome.StatusBarGlass
import crow.raven.ravens.Ravens
import crow.runtime.For
import crow.runtime.LocalProcessHost
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.currentCoroutineScope
import crow.signals.derived
import crow.signals.effect
import crow.signals.getValue
import crow.signals.onCleanup
import crow.signals.provideDelegate
import crow.signals.signal
import crow.store.SecretKeyTier
import crow.symbols.Symbols
import crow.symbols.rounded.Add
import crow.symbols.rounded.ArrowBack
import crow.symbols.rounded.CheckCircle
import crow.symbols.rounded.Delete
import crow.symbols.rounded.Edit
import crow.symbols.rounded.GppMaybe
import crow.symbols.rounded.History
import crow.symbols.rounded.Lock
import crow.symbols.rounded.Shield
import crow.system.BiometricAvailability
import crow.system.BiometricRequest
import crow.system.BiometricResult
import crow.system.biometrics
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Column
import crow.ui.FlowRow
import crow.ui.FontWeight
import crow.ui.Icon
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.ScrollState
import crow.ui.SecureWindow
import crow.ui.Text
import crow.ui.TextOverflow
import crow.ui.align
import crow.ui.appContext
import crow.ui.background
import crow.ui.border
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.navigationBarsPadding
import crow.ui.padding
import crow.ui.statusBarsPadding
import crow.ui.verticalScroll
import crow.ui.weight
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val VaultCardShape = RoundedCornerShape(LensRadius.lg)
private val VaultChipShape = RoundedCornerShape(LensRadius.sm)
private val VaultBannerShape = RoundedCornerShape(LensRadius.md)
private val VaultFieldBoxShape = RoundedCornerShape(LensRadius.md)

internal const val DEFAULT_REVEAL_TIMEOUT_MS: Long = 30_000L

/**
 * Encrypted Vault management screen (`RAVEN-R7.md` §§6, 8):
 * - Mounts [SecureWindow] (`FLAG_SECURE`) to block screenshots and Recents thumbnails.
 * - Lists logins, cards, identities, addresses, and secure notes showing only non-secret masked
 *   hints when locked.
 * - Reveals locked fields behind device biometrics / screen lock (never downgrading under
 *   [BiometricAvailability.NoDeviceLock]), auto-hiding after [revealTimeoutMs] (30 s) or
 *   immediately when the app goes to the background (`ProcessHost.isForeground == false`).
 * - Copies revealed fields via [SensitiveClipboard] (`EXTRA_IS_SENSITIVE` on API 33+, cleared
 *   after 60 s).
 * - Exposes a dedicated **Audit** tab listing `audit.wal` entries newest-first with zero secret
 *   values.
 */
@Ui
internal fun VaultScreen(
    @Once ravens: Ravens,
    @Once reactiveVault: ReactiveVaultStore,
    @Once clipboard: SensitiveClipboard,
    @Once onAddItem: () -> Unit,
    @Once onEditItem: (itemId: String) -> Unit,
    @Once onBack: () -> Unit,
    @Once revealTimeoutMs: Long = DEFAULT_REVEAL_TIMEOUT_MS,
    @Once clock: () -> Long = System::currentTimeMillis,
    @Once zone: () -> ZoneId = { ZoneId.systemDefault() },
) {
    // Block screenshots & Recents thumbnails for the entire lifetime of the Vault screen.
    SecureWindow()

    val process = LocalProcessHost.current
    val ctx = appContext()
    val scope = currentCoroutineScope()

    val selectedTab = signal(0) // 0 = Items, 1 = Audit
    val descriptors = signal<List<VaultItemDescriptor>>(emptyList())
    val auditEntries = signal<List<VaultAuditEntry>>(emptyList())
    val loaded = signal(false)
    val revealedItemId = signal<String?>(null)
    val revealedFields = signal<Map<String, String>>(emptyMap())
    val pendingDeleteId = signal<String?>(null)
    val busyItemId = signal<String?>(null)
    val statusBanner = signal<String?>(null)
    val copiedFeedback = signal<String?>(null)

    var loadJob: Job? = null
    var revealJob: Job? = null
    var autoHideJob: Job? = null
    var copyFeedbackJob: Job? = null

    fun hideRevealed() {
        autoHideJob?.cancel()
        autoHideJob = null
        revealedItemId.value = null
        revealedFields.value = emptyMap()
    }

    // Immediately hide revealed fields when app leaves foreground (`RAVEN-R7.md` §§6, 8).
    if (process != null) {
        effect({ process.isForeground.value }) { fg, _ ->
            if (!fg) hideRevealed()
        }
    }

    // Reload non-secret descriptors and audit entries off the UI thread whenever the vault changes.
    effect({ reactiveVault.version.value }) { _, _ ->
        loadJob?.cancel()
        loadJob =
            scope.launch {
                try {
                    val items = reactiveVault.loadDescriptors()
                    val audit = reactiveVault.loadAuditEntries(limit = 200)
                    descriptors.value = items
                    auditEntries.value = audit
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    // Keep last loaded snapshot rather than crashing the screen.
                } finally {
                    loaded.value = true
                }
            }
    }

    onCleanup {
        loadJob?.cancel()
        revealJob?.cancel()
        autoHideJob?.cancel()
        copyFeedbackJob?.cancel()
        revealedFields.value = emptyMap()
        revealedItemId.value = null
    }

    fun startAutoHideTimer() {
        autoHideJob?.cancel()
        autoHideJob =
            scope.launch {
                delay(revealTimeoutMs)
                hideRevealed()
            }
    }

    fun copyField(fieldName: String) {
        val value = revealedFields.peek()[fieldName] ?: return
        clipboard.copy(ctx, value, label = VaultMeta.fieldLabel(fieldName))
        copiedFeedback.value = "Copied ${VaultMeta.fieldLabel(fieldName)} · clears in 60s"
        copyFeedbackJob?.cancel()
        copyFeedbackJob =
            scope.launch {
                delay(3_000L)
                copiedFeedback.value = null
            }
    }

    fun revealItem(itemId: String) {
        val item = descriptors.peek().firstOrNull { it.id == itemId } ?: return
        if (revealedItemId.peek() == item.id) {
            hideRevealed()
            return
        }
        hideRevealed()
        statusBanner.value = null
        revealJob?.cancel()
        busyItemId.value = item.id
        revealJob =
            scope.launch {
                try {
                    val tier = reactiveVault.keyTierOfAsync(item.id)
                    val needsAuth =
                        item.policy.requireBiometrics ||
                            tier == SecretKeyTier.Biometric ||
                            tier == SecretKeyTier.DeviceCredential
                    val result: VaultFieldReadResult =
                        if (!needsAuth) {
                            reactiveVault.revealFieldsAsync(item.id)
                        } else {
                            val bio = process?.biometrics
                            val avail = bio?.availability?.peek() ?: BiometricAvailability.Unavailable
                            if (bio == null || avail == BiometricAvailability.NoDeviceLock || avail == BiometricAvailability.Unavailable) {
                                statusBanner.value =
                                    if (avail == BiometricAvailability.NoDeviceLock) {
                                        "Set a screen lock in Android Settings to unlock ${item.label}."
                                    } else {
                                        "Biometric confirmation is unavailable on this device."
                                    }
                                return@launch
                            }
                            if (tier == SecretKeyTier.Biometric) {
                                val cipher = reactiveVault.prepareDecryptCipherAsync(item.id)
                                if (cipher == null) {
                                    // Key permanently invalidated or entry missing — avoid a wasted prompt.
                                    reactiveVault.revealFieldsAsync(item.id)
                                } else {
                                    when (
                                        val auth =
                                            bio.authenticate(
                                                BiometricRequest(
                                                    title = "Unlock ${item.label}",
                                                    subtitle = "Confirm to reveal encrypted vault fields",
                                                    allowDeviceCredential = false,
                                                    cryptoCipher = cipher,
                                                )
                                            )
                                    ) {
                                        BiometricResult.Authenticated ->
                                            reactiveVault.revealFieldsAsync(item.id, cipher)
                                        BiometricResult.Cancelled -> {
                                            reactiveVault.recordAuditAsync(
                                                VaultAuditEntry(
                                                    timestampMillis = clock(),
                                                    itemId = item.id,
                                                    fields = item.fieldNames.sorted(),
                                                    agentId = null,
                                                    runId = null,
                                                    callId = null,
                                                    target = "ui",
                                                    outcome = VaultAuditOutcome.BiometricFailed,
                                                )
                                            )
                                            statusBanner.value = "Unlock cancelled."
                                            return@launch
                                        }
                                        is BiometricResult.Unavailable -> {
                                            statusBanner.value = auth.message
                                            return@launch
                                        }
                                        is BiometricResult.Error -> {
                                            reactiveVault.recordAuditAsync(
                                                VaultAuditEntry(
                                                    timestampMillis = clock(),
                                                    itemId = item.id,
                                                    fields = item.fieldNames.sorted(),
                                                    agentId = null,
                                                    runId = null,
                                                    callId = null,
                                                    target = "ui",
                                                    outcome = VaultAuditOutcome.BiometricFailed,
                                                )
                                            )
                                            statusBanner.value = auth.message
                                            return@launch
                                        }
                                    }
                                }
                            } else {
                                when (
                                    val auth =
                                        bio.authenticate(
                                            BiometricRequest(
                                                title = "Unlock ${item.label}",
                                                subtitle = "Confirm with screen lock to reveal fields",
                                                allowDeviceCredential = true,
                                            )
                                        )
                                ) {
                                    BiometricResult.Authenticated ->
                                        reactiveVault.revealFieldsAsync(item.id)
                                    BiometricResult.Cancelled -> {
                                        reactiveVault.recordAuditAsync(
                                            VaultAuditEntry(
                                                timestampMillis = clock(),
                                                itemId = item.id,
                                                fields = item.fieldNames.sorted(),
                                                agentId = null,
                                                runId = null,
                                                callId = null,
                                                target = "ui",
                                                outcome = VaultAuditOutcome.BiometricFailed,
                                            )
                                        )
                                        statusBanner.value = "Unlock cancelled."
                                        return@launch
                                    }
                                    is BiometricResult.Unavailable -> {
                                        statusBanner.value = auth.message
                                        return@launch
                                    }
                                    is BiometricResult.Error -> {
                                        reactiveVault.recordAuditAsync(
                                            VaultAuditEntry(
                                                timestampMillis = clock(),
                                                itemId = item.id,
                                                fields = item.fieldNames.sorted(),
                                                agentId = null,
                                                runId = null,
                                                callId = null,
                                                target = "ui",
                                                outcome = VaultAuditOutcome.BiometricFailed,
                                            )
                                        )
                                        statusBanner.value = auth.message
                                        return@launch
                                    }
                                }
                            }
                        }

                    when (result) {
                        is VaultFieldReadResult.Value -> {
                            // Never expose decrypted plaintext if Raven was backgrounded mid-IO.
                            if (process?.isForeground?.peek() == false) return@launch
                            revealedItemId.value = item.id
                            revealedFields.value = result.fields
                            startAutoHideTimer()
                        }
                        VaultFieldReadResult.KeyInvalidated -> {
                            statusBanner.value =
                                "${item.label}'s security key was reset (for example after adding a new fingerprint). Edit it to re-enter its fields, or delete it."
                        }
                        VaultFieldReadResult.AuthRequired -> {
                            statusBanner.value = "Authentication required to unlock ${item.label}."
                        }
                        VaultFieldReadResult.Missing -> {
                            statusBanner.value = "${item.label} is no longer stored."
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    statusBanner.value = "Couldn't unlock ${item.label}. Try again."
                } finally {
                    if (busyItemId.peek() == item.id) busyItemId.value = null
                }
            }
    }

    fun deleteItem(itemId: String) {
        val item = descriptors.peek().firstOrNull { it.id == itemId } ?: return
        pendingDeleteId.value = null
        if (revealedItemId.peek() == item.id) hideRevealed()
        scope.launch {
            try {
                reactiveVault.deleteAsync(item.id)
                statusBanner.value = "Deleted ${item.label}."
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                statusBanner.value = "Couldn't delete ${item.label}."
            }
        }
    }

    val availability by { process?.biometrics?.availability?.value ?: BiometricAvailability.Unavailable }
    val ravenNames by { ravens.list.value.associate { it.id to it.identity.name } }
    val itemLabels by { descriptors.value.associate { it.id to it.label } }

    Box(Modifier.fillMaxSize().background(Lens.colors.groupedBackground)) {
        Column(
            Modifier.fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .verticalScroll(ScrollState())
                .padding(top = 68.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Segmented tabs: Items | Audit
            Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                SegmentedControl(
                    items = listOf("Items", "Audit"),
                    selected = selectedTab.value,
                    onSelect = { idx ->
                        if (idx != 0) hideRevealed()
                        pendingDeleteId.value = null
                        selectedTab.value = idx
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            // Lockless-device warning banner (Review Decision 6)
            if (availability == BiometricAvailability.NoDeviceLock) {
                Column(
                    Modifier.fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .background(Lens.colors.card, VaultBannerShape)
                        .border(1.dp, Lens.colors.orange, VaultBannerShape)
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "Screen lock required for locked vault items",
                        style = Lens.typography.subheadline,
                        fontWeight = FontWeight.SemiBold,
                        color = Lens.colors.foreground,
                    )
                    Text(
                        text =
                            "Logins, cards, and biometric-locked items stay blocked until your device has a PIN, pattern, password, or fingerprint.",
                        style = Lens.typography.footnote,
                        color = Lens.colors.mutedForeground,
                    )
                    Button(
                        onClick = { process?.biometrics?.openSecuritySettings() },
                        variant = ButtonVariant.Outline,
                        size = ButtonSize.Sm,
                    ) {
                        Text("Open Security Settings")
                    }
                }
            }

            // Status / clipboard feedback banner
            if (statusBanner.value != null || copiedFeedback.value != null) {
                Box(
                    Modifier.fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .background(Lens.colors.secondary, VaultBannerShape)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                ) {
                    Text(
                        text = copiedFeedback.value ?: statusBanner.value.orEmpty(),
                        style = Lens.typography.footnote,
                        color = Lens.colors.foreground,
                    )
                }
            }

            if (selectedTab.value == 0) {
                if (loaded.value && descriptors.value.isEmpty()) {
                    Box(
                        Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 32.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Empty(
                                icon = Symbols.Rounded.Lock,
                                title = "Vault is empty",
                                description =
                                    "Store encrypted logins, payment cards, identities, addresses, and secure notes on this device. Never backed up.",
                            )
                            Button(
                                onClick = {
                                    hideRevealed()
                                    onAddItem()
                                },
                                variant = ButtonVariant.Default,
                                size = ButtonSize.Md,
                            ) {
                                Text("Add vault item")
                            }
                        }
                    }
                } else {
                    For(descriptors.value, key = { it.id }) { item ->
                        val itemId = item.id
                        VaultItemCard(
                            item = item,
                            ravenNames = ravenNames,
                            isRevealed = revealedItemId.value == item.id,
                            isBusy = busyItemId.value == item.id,
                            confirmingDelete = pendingDeleteId.value == item.id,
                            fields =
                                if (revealedItemId.value == item.id) revealedFields.value
                                else emptyMap(),
                            onRevealToggle = { revealItem(itemId) },
                            onCopyField = { name -> copyField(name) },
                            onEdit = {
                                hideRevealed()
                                pendingDeleteId.value = null
                                onEditItem(itemId)
                            },
                            onRequestDelete = { pendingDeleteId.value = itemId },
                            onCancelDelete = {
                                if (pendingDeleteId.peek() == itemId) pendingDeleteId.value = null
                            },
                            onConfirmDelete = { deleteItem(itemId) },
                        )
                    }
                }
            } else {
                // Audit tab
                if (loaded.value && auditEntries.value.isEmpty()) {
                    Box(
                        Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 32.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Empty(
                            icon = Symbols.Rounded.History,
                            title = "No vault activity yet",
                            description =
                                "Creating, unlocking, updating, or deleting vault items is recorded here without storing secret values.",
                        )
                    }
                } else {
                    For(
                        auditEntries.value.withIndex().toList(),
                        key = { (idx, entry) ->
                            "${entry.timestampMillis}:${entry.itemId}:${entry.outcome.name}:${entry.agentId.orEmpty()}:$idx"
                        },
                    ) { (_, entry) ->
                        VaultAuditRowCard(
                            entry = entry,
                            description = VaultMeta.formatAuditDescription(entry, itemLabels, ravenNames),
                            formattedTime =
                                ActivityFormatter.formatTime(
                                    timestampMillis = entry.timestampMillis,
                                    nowMillis = clock(),
                                    zone = zone(),
                                ),
                        )
                    }
                }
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
                title = "Vault",
                onClick = onBack,
            )
            GlassIconButton(
                symbol = Symbols.Rounded.Add,
                contentDescription = "Add vault item",
                onClick = {
                    hideRevealed()
                    onAddItem()
                },
            )
        }
    }
}

@Ui
private fun VaultItemCard(
    item: VaultItemDescriptor,
    ravenNames: Map<String, String>,
    isRevealed: Boolean,
    isBusy: Boolean,
    confirmingDelete: Boolean,
    fields: Map<String, String>,
    @Once onRevealToggle: () -> Unit,
    @Once onCopyField: (fieldName: String) -> Unit,
    @Once onEdit: () -> Unit,
    @Once onRequestDelete: () -> Unit,
    @Once onCancelDelete: () -> Unit,
    @Once onConfirmDelete: () -> Unit,
) {
    Column(
        Modifier.fillMaxWidth()
            .padding(horizontal = 16.dp)
            .background(Lens.colors.card, VaultCardShape)
            .border(1.dp, Lens.colors.border, VaultCardShape)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // Header row: title + kind badge + lock/invalidation badge
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                symbol = if (item.keyInvalidated) Symbols.Rounded.GppMaybe else Symbols.Rounded.Lock,
                size = 18.dp,
                tint = if (item.keyInvalidated) Lens.colors.orange else Lens.colors.accent,
                contentDescription = null,
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = item.label,
                    style = Lens.typography.headline,
                    color = Lens.colors.foreground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (item.maskedHint.isNotBlank()) {
                    Text(
                        text = item.maskedHint,
                        style = Lens.typography.subheadline,
                        color = Lens.colors.mutedForeground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Badge(text = VaultMeta.kindShortLabel(item.kind), variant = BadgeVariant.Secondary)
        }

        if (item.keyInvalidated) {
            Badge(text = "Key reset — re-enter", variant = BadgeVariant.Destructive)
        }

        // Metadata summary chips: bindings + allowed ravens + lock tier
        val sharedNames by {
            item.policy.allowedAgents.map { ravenNames[it] ?: it }.sorted()
        }
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (item.policy.requireBiometrics) {
                MetadataChip("Biometric lock")
            } else {
                MetadataChip("Standard storage")
            }
            if (sharedNames.isEmpty()) {
                MetadataChip("No ravens")
            } else {
                MetadataChip("Ravens: ${sharedNames.joinToString(", ")}")
            }
            For(item.bindings.allowedDomains.sorted(), key = { it }) { domain ->
                MetadataChip(domain)
            }
            For(item.bindings.allowedApps.sorted(), key = { it }) { pkg ->
                MetadataChip(pkg)
            }
        }

        // Revealed plaintext fields (auto-hidden after 30s or on background)
        if (isRevealed && fields.isNotEmpty()) {
            Column(
                Modifier.fillMaxWidth()
                    .background(Lens.colors.secondary, VaultFieldBoxShape)
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val orderedKeys by {
                    val canonical = item.kind.standardFieldNames.filter { it in fields }
                    val extras = fields.keys.filter { it !in canonical }.sorted()
                    canonical + extras
                }
                For(orderedKeys, key = { it }) { fieldName ->
                    val fieldValue by { fields[fieldName].orEmpty() }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = VaultMeta.fieldLabel(fieldName),
                                style = Lens.typography.caption1,
                                color = Lens.colors.mutedForeground,
                            )
                            Text(
                                text = fieldValue,
                                style = Lens.typography.body,
                                color = Lens.colors.foreground,
                            )
                        }
                        Button(
                            onClick = { onCopyField(fieldName) },
                            variant = ButtonVariant.Outline,
                            size = ButtonSize.Sm,
                            modifier = Modifier.contentDescription("Copy ${VaultMeta.fieldLabel(fieldName)}"),
                        ) {
                            Text("Copy")
                        }
                    }
                }
                Text(
                    text = "Hides automatically after 30s or when leaving Raven.",
                    style = Lens.typography.caption1,
                    color = Lens.colors.mutedForeground,
                )
            }
        }

        // Action bar: Reveal/Hide + Edit + two-step Delete confirmation
        if (confirmingDelete) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Button(
                    onClick = onConfirmDelete,
                    variant = ButtonVariant.Destructive,
                    size = ButtonSize.Sm,
                    modifier = Modifier.contentDescription("Confirm delete ${item.label}"),
                ) {
                    Text("Confirm delete")
                }
                Button(
                    onClick = onCancelDelete,
                    variant = ButtonVariant.Outline,
                    size = ButtonSize.Sm,
                    modifier = Modifier.contentDescription("Cancel delete ${item.label}"),
                ) {
                    Text("Cancel")
                }
            }
        } else {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (isRevealed) {
                    Button(
                        onClick = onRevealToggle,
                        variant = ButtonVariant.Outline,
                        size = ButtonSize.Sm,
                        modifier = Modifier.contentDescription("Hide ${item.label}"),
                    ) {
                        Text("Hide")
                    }
                } else {
                    Button(
                        onClick = onRevealToggle,
                        variant = ButtonVariant.Default,
                        size = ButtonSize.Sm,
                        enabled = !isBusy,
                        modifier = Modifier.contentDescription("Reveal ${item.label}"),
                    ) {
                        Text(if (isBusy) "Unlocking…" else "Reveal")
                    }
                }
                Button(
                    onClick = onEdit,
                    variant = ButtonVariant.Outline,
                    size = ButtonSize.Sm,
                    modifier = Modifier.contentDescription("Edit ${item.label}"),
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(symbol = Symbols.Rounded.Edit, size = 14.dp, contentDescription = null)
                        Text("Edit")
                    }
                }
                Button(
                    onClick = onRequestDelete,
                    variant = ButtonVariant.Ghost,
                    size = ButtonSize.Sm,
                    modifier = Modifier.contentDescription("Delete ${item.label}"),
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            symbol = Symbols.Rounded.Delete,
                            size = 14.dp,
                            tint = Lens.colors.destructive,
                            contentDescription = null,
                        )
                        Text("Delete", color = Lens.colors.destructive)
                    }
                }
            }
        }
    }
}

@Ui
private fun MetadataChip(text: String) {
    Box(
        Modifier.background(Lens.colors.secondary, VaultChipShape)
            .padding(horizontal = 8.dp, vertical = 4.dp),
    ) {
        Text(
            text = text,
            style = Lens.typography.caption1,
            color = Lens.colors.mutedForeground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Ui
private fun VaultAuditRowCard(
    entry: VaultAuditEntry,
    description: String,
    formattedTime: String,
) {
    val icon by {
        when (entry.outcome) {
            VaultAuditOutcome.Created,
            VaultAuditOutcome.Updated,
            VaultAuditOutcome.RevealedInUi,
            VaultAuditOutcome.Substituted -> Symbols.Rounded.CheckCircle
            VaultAuditOutcome.Deleted -> Symbols.Rounded.Delete
            VaultAuditOutcome.BiometricFailed,
            VaultAuditOutcome.BlockedPolicy,
            VaultAuditOutcome.BlockedTarget,
            VaultAuditOutcome.BlockedTainted -> Symbols.Rounded.GppMaybe
        }
    }
    val tint by {
        when (entry.outcome) {
            VaultAuditOutcome.Created,
            VaultAuditOutcome.Substituted -> Lens.colors.green
            VaultAuditOutcome.BiometricFailed,
            VaultAuditOutcome.BlockedPolicy,
            VaultAuditOutcome.BlockedTarget,
            VaultAuditOutcome.BlockedTainted -> Lens.colors.orange
            VaultAuditOutcome.Deleted -> Lens.colors.destructive
            VaultAuditOutcome.Updated,
            VaultAuditOutcome.RevealedInUi -> Lens.colors.accent
        }
    }
    Row(
        Modifier.fillMaxWidth()
            .padding(horizontal = 16.dp)
            .background(Lens.colors.card, VaultCardShape)
            .border(1.dp, Lens.colors.border, VaultCardShape)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(symbol = icon, size = 18.dp, tint = tint, contentDescription = null)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = description,
                style = Lens.typography.body,
                color = Lens.colors.foreground,
            )
            Text(
                text = "${entry.itemId} · $formattedTime",
                style = Lens.typography.footnote,
                color = Lens.colors.mutedForeground,
            )
        }
    }
}
