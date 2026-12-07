package crow.raven.safety

import crow.agent.VaultAuditEntry
import crow.agent.VaultAuditOutcome
import crow.agent.VaultBinding
import crow.agent.VaultDomains
import crow.agent.VaultItemDescriptor
import crow.agent.VaultItemKind
import crow.agent.VaultItemPolicy
import crow.agent.android.VaultFieldReadResult
import crow.lens.Badge
import crow.lens.BadgeVariant
import crow.lens.Button
import crow.lens.ButtonSize
import crow.lens.ButtonVariant
import crow.lens.Input
import crow.lens.Lens
import crow.lens.LensRadius
import crow.lens.Switch
import crow.raven.chrome.GlassActionPill
import crow.raven.chrome.StatusBarGlass
import crow.raven.ravens.Ravens
import crow.runtime.For
import crow.runtime.LocalProcessHost
import crow.runtime.Once
import crow.runtime.PasswordTransformation
import crow.runtime.Ui
import crow.signals.currentCoroutineScope
import crow.signals.effect
import crow.signals.getValue
import crow.signals.onCleanup
import crow.signals.provideDelegate
import crow.signals.signal
import crow.store.SecretKeyTier
import crow.symbols.Symbols
import crow.symbols.rounded.ArrowBack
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
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.ScrollState
import crow.ui.SecureWindow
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
import crow.ui.statusBarsPadding
import crow.ui.verticalScroll
import crow.ui.weight
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private val EditorCardShape = RoundedCornerShape(LensRadius.lg)
private val KindChipShape = RoundedCornerShape(LensRadius.sm)

/**
 * Create/edit screen for one encrypted vault item (`RAVEN-R7.md` §§6, 8):
 * - Mounts [SecureWindow] (`FLAG_SECURE`) to block screenshots and Recents thumbnails.
 * - Creates any of the 5 [VaultItemKind]s (`Login`, `Card`, `Identity`, `Address`, `SecureNote`),
 *   enforcing high-value locks on `Login` and `Card` (`requireApproval = true`,
 *   `requireBiometrics = true`, `allowUnbound = false`).
 * - When editing an existing item, updates per-item raven access and domain/app bindings directly
 *   in `meta.json` without prompting for biometrics, and gates secret-field re-entry behind
 *   biometric/screen-lock confirmation.
 * - Refuses saving locked items on lockless devices ([BiometricAvailability.NoDeviceLock]) with a
 *   direct link to Android Security Settings (Review Decision 6).
 */
@Ui
internal fun VaultItemEditorScreen(
    @Once ravens: Ravens,
    @Once reactiveVault: ReactiveVaultStore,
    @Once existingId: String? = null,
    @Once onSaved: () -> Unit,
    @Once onBack: () -> Unit,
    @Once clock: () -> Long = System::currentTimeMillis,
) {
    SecureWindow()

    val process = LocalProcessHost.current
    val scope = currentCoroutineScope()

    val selectedKind = signal(VaultItemKind.Login)
    val labelState = signal("")
    val domainsState = signal("")
    val appsState = signal("")
    val allowUnbound = signal(false)
    val requireApproval = signal(true)
    val requireBiometrics = signal(true)
    val allowedAgents = signal<Set<String>>(emptySet())
    val existingDescriptor = signal<VaultItemDescriptor?>(null)
    val existingTier = signal<SecretKeyTier?>(null)
    val editingFieldsUnlocked = signal(existingId == null)
    val saving = signal(false)
    val errorText = signal<String?>(null)
    val needsScreenLock = signal(false)

    // Pre-create one Signal<String> per canonical field across all kinds so inputs stay stable and leak-free.
    val allCanonicalFields =
        VaultItemKind.entries.flatMap { it.standardFieldNames }.distinct()
    val fieldStates = allCanonicalFields.associateWith { signal("") }

    var loadJob: Job? = null
    var saveJob: Job? = null
    var unlockJob: Job? = null

    fun clearSecretFieldInputs() {
        for (state in fieldStates.values) state.value = ""
    }

    // Clear unlocked secret fields on background when editing an existing item.
    if (process != null && existingId != null) {
        effect({ process.isForeground.value }) { fg, _ ->
            if (!fg && editingFieldsUnlocked.peek()) {
                clearSecretFieldInputs()
                editingFieldsUnlocked.value = false
            }
        }
    }

    if (existingId != null) {
        loadJob =
            scope.launch {
                try {
                    val desc = reactiveVault.loadDescriptor(existingId)
                    val tier = reactiveVault.keyTierOfAsync(existingId)
                    if (desc != null) {
                        existingDescriptor.value = desc
                        existingTier.value = tier
                        selectedKind.value = desc.kind
                        labelState.value = desc.label
                        domainsState.value = desc.bindings.allowedDomains.sorted().joinToString(", ")
                        appsState.value = desc.bindings.allowedApps.sorted().joinToString(", ")
                        allowUnbound.value = desc.bindings.allowUnbound
                        requireApproval.value = desc.policy.requireApproval
                        requireBiometrics.value = desc.policy.requireBiometrics
                        allowedAgents.value = desc.policy.allowedAgents
                        // If key was invalidated, let the person type fresh values immediately.
                        if (desc.keyInvalidated) {
                            editingFieldsUnlocked.value = true
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    errorText.value = "Couldn't load vault item."
                }
            }
    }

    onCleanup {
        loadJob?.cancel()
        saveJob?.cancel()
        unlockJob?.cancel()
        clearSecretFieldInputs()
    }

    fun selectKind(kind: VaultItemKind) {
        if (existingId != null) return
        selectedKind.value = kind
        requireApproval.value = kind.defaultRequireApproval
        requireBiometrics.value = kind.defaultRequireBiometrics
        if (kind.isHighValue) {
            allowUnbound.value = false
        }
        errorText.value = null
    }

    fun parseBindings(kind: VaultItemKind): VaultBinding? {
        val rawDomains = VaultMeta.splitEntries(domainsState.peek())
        val normalizedDomains = LinkedHashSet<String>()
        for (raw in rawDomains) {
            val norm = VaultDomains.normalizeDomain(raw)
            if (norm == null) {
                errorText.value = "Invalid website domain: '$raw'. Enter bare hosts like amazon.com."
                return null
            }
            normalizedDomains += norm
        }
        val rawApps = VaultMeta.splitEntries(appsState.peek())
        val normalizedApps = LinkedHashSet<String>()
        for (raw in rawApps) {
            val norm = VaultDomains.normalizePackageName(raw)
            if (norm == null) {
                errorText.value = "Invalid Android package name: '$raw'."
                return null
            }
            normalizedApps += norm
        }
        return VaultBinding(
            allowedDomains = normalizedDomains,
            allowedApps = normalizedApps,
            allowUnbound = if (kind.isHighValue) false else allowUnbound.peek(),
        ).enforcedFor(kind)
    }

    fun unlockFieldsForEditing() {
        val desc = existingDescriptor.peek() ?: return
        errorText.value = null
        needsScreenLock.value = false
        unlockJob?.cancel()
        unlockJob =
            scope.launch {
                try {
                    val tier = existingTier.peek() ?: reactiveVault.keyTierOfAsync(desc.id)
                    val needsAuth =
                        desc.policy.requireBiometrics ||
                            tier == SecretKeyTier.Biometric ||
                            tier == SecretKeyTier.DeviceCredential
                    val result =
                        if (!needsAuth) {
                            reactiveVault.revealFieldsAsync(desc.id)
                        } else {
                            val bio = process?.biometrics
                            val avail = bio?.availability?.peek() ?: BiometricAvailability.Unavailable
                            if (bio == null || avail == BiometricAvailability.NoDeviceLock || avail == BiometricAvailability.Unavailable) {
                                needsScreenLock.value = avail == BiometricAvailability.NoDeviceLock
                                errorText.value =
                                    if (avail == BiometricAvailability.NoDeviceLock) {
                                        "Set a screen lock in Android Settings to edit locked fields."
                                    } else {
                                        "Biometric confirmation is unavailable on this device."
                                    }
                                return@launch
                            }
                            if (tier == SecretKeyTier.Biometric) {
                                val cipher = reactiveVault.prepareDecryptCipherAsync(desc.id)
                                if (cipher == null) {
                                    reactiveVault.revealFieldsAsync(desc.id)
                                } else {
                                    when (
                                        val auth =
                                            bio.authenticate(
                                                BiometricRequest(
                                                    title = "Edit ${desc.label}",
                                                    subtitle = "Confirm to unlock saved fields",
                                                    allowDeviceCredential = false,
                                                    cryptoCipher = cipher,
                                                )
                                            )
                                    ) {
                                        BiometricResult.Authenticated ->
                                            reactiveVault.revealFieldsAsync(desc.id, cipher)
                                        BiometricResult.Cancelled -> {
                                            reactiveVault.recordAuditAsync(
                                                VaultAuditEntry(
                                                    timestampMillis = clock(),
                                                    itemId = desc.id,
                                                    fields = desc.fieldNames.sorted(),
                                                    agentId = null,
                                                    runId = null,
                                                    callId = null,
                                                    target = "ui",
                                                    outcome = VaultAuditOutcome.BiometricFailed,
                                                )
                                            )
                                            errorText.value = "Unlock cancelled."
                                            return@launch
                                        }
                                        is BiometricResult.Unavailable -> {
                                            needsScreenLock.value =
                                                auth.availability == BiometricAvailability.NoDeviceLock
                                            errorText.value = auth.message
                                            return@launch
                                        }
                                        is BiometricResult.Error -> {
                                            reactiveVault.recordAuditAsync(
                                                VaultAuditEntry(
                                                    timestampMillis = clock(),
                                                    itemId = desc.id,
                                                    fields = desc.fieldNames.sorted(),
                                                    agentId = null,
                                                    runId = null,
                                                    callId = null,
                                                    target = "ui",
                                                    outcome = VaultAuditOutcome.BiometricFailed,
                                                )
                                            )
                                            errorText.value = auth.message
                                            return@launch
                                        }
                                    }
                                }
                            } else {
                                when (
                                    val auth =
                                        bio.authenticate(
                                            BiometricRequest(
                                                title = "Edit ${desc.label}",
                                                subtitle = "Confirm with screen lock to unlock saved fields",
                                                allowDeviceCredential = true,
                                            )
                                        )
                                ) {
                                    BiometricResult.Authenticated ->
                                        reactiveVault.revealFieldsAsync(desc.id)
                                    BiometricResult.Cancelled -> {
                                        reactiveVault.recordAuditAsync(
                                            VaultAuditEntry(
                                                timestampMillis = clock(),
                                                itemId = desc.id,
                                                fields = desc.fieldNames.sorted(),
                                                agentId = null,
                                                runId = null,
                                                callId = null,
                                                target = "ui",
                                                outcome = VaultAuditOutcome.BiometricFailed,
                                            )
                                        )
                                        errorText.value = "Unlock cancelled."
                                        return@launch
                                    }
                                    is BiometricResult.Unavailable -> {
                                        needsScreenLock.value =
                                            auth.availability == BiometricAvailability.NoDeviceLock
                                        errorText.value = auth.message
                                        return@launch
                                    }
                                    is BiometricResult.Error -> {
                                        reactiveVault.recordAuditAsync(
                                            VaultAuditEntry(
                                                timestampMillis = clock(),
                                                itemId = desc.id,
                                                fields = desc.fieldNames.sorted(),
                                                agentId = null,
                                                runId = null,
                                                callId = null,
                                                target = "ui",
                                                outcome = VaultAuditOutcome.BiometricFailed,
                                            )
                                        )
                                        errorText.value = auth.message
                                        return@launch
                                    }
                                }
                            }
                        }

                    when (result) {
                        is VaultFieldReadResult.Value -> {
                            // Never populate unlocked plaintext fields if Raven was backgrounded mid-IO.
                            if (process?.isForeground?.peek() == false) return@launch
                            for ((k, v) in result.fields) {
                                fieldStates[k]?.value = v
                            }
                            editingFieldsUnlocked.value = true
                        }
                        VaultFieldReadResult.KeyInvalidated -> {
                            editingFieldsUnlocked.value = true
                            errorText.value =
                                "Security key was reset. Enter the fields again and save to re-encrypt."
                        }
                        VaultFieldReadResult.AuthRequired -> {
                            errorText.value = "Authentication required to unlock fields."
                        }
                        VaultFieldReadResult.Missing -> {
                            editingFieldsUnlocked.value = true
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    errorText.value = "Couldn't unlock saved fields."
                }
            }
    }

    fun save() {
        if (saving.peek()) return
        errorText.value = null
        needsScreenLock.value = false

        val kind = selectedKind.peek()
        val label = labelState.peek().trim()
        if (label.isEmpty()) {
            errorText.value = "Give this item a name."
            return
        }
        val bindings = parseBindings(kind) ?: return
        val policy =
            VaultItemPolicy(
                allowedAgents = allowedAgents.peek(),
                requireApproval = requireApproval.peek(),
                requireBiometrics = requireBiometrics.peek(),
            ).enforcedFor(kind)

        val currentDesc = existingDescriptor.peek()
        val updatePolicyOnly =
            existingId != null &&
                currentDesc != null &&
                !editingFieldsUnlocked.peek() &&
                label == currentDesc.label

        saveJob?.cancel()
        saving.value = true
        saveJob =
            scope.launch {
                try {
                    if (updatePolicyOnly) {
                        val currentTier = existingTier.peek()
                        if (policy.requireBiometrics && currentTier == SecretKeyTier.Standard) {
                            errorText.value =
                                "Unlock secret fields first to upgrade this item to biometric protection."
                            return@launch
                        }
                        if (!policy.requireBiometrics && currentTier != null && currentTier != SecretKeyTier.Standard) {
                            errorText.value =
                                "Unlock secret fields first to remove biometric protection."
                            return@launch
                        }
                        reactiveVault.updatePolicyAsync(
                            id = existingId,
                            policy = policy,
                            bindings = bindings,
                        )
                        onSaved()
                        return@launch
                    }

                    // Full save (create or re-encrypt fields)
                    if (existingId != null && !editingFieldsUnlocked.peek()) {
                        errorText.value =
                            "Unlock secret fields first to rename or change encrypted values."
                        return@launch
                    }

                    val collected = LinkedHashMap<String, String>()
                    for (fieldName in kind.standardFieldNames) {
                        val v = fieldStates[fieldName]?.peek().orEmpty().trim()
                        if (v.isNotEmpty()) collected[fieldName] = v
                    }
                    if (collected.isEmpty()) {
                        errorText.value = "Enter at least one field value."
                        return@launch
                    }

                    val targetId =
                        existingId
                            ?: VaultMeta.generateSlug(
                                label = label,
                                kind = kind,
                                existingIds = reactiveVault.loadDescriptors().mapTo(HashSet()) { it.id },
                            )
                    val hint = VaultMeta.maskedHint(kind, collected)

                    if (!policy.requireBiometrics) {
                        reactiveVault.saveItemAsync(
                            id = targetId,
                            kind = kind,
                            label = label,
                            fields = collected,
                            maskedHint = hint,
                            bindings = bindings,
                            policy = policy,
                            tier = SecretKeyTier.Standard,
                        )
                        clearSecretFieldInputs()
                        onSaved()
                        return@launch
                    }

                    val bio = process?.biometrics
                    if (bio == null) {
                        needsScreenLock.value = false
                        errorText.value = "Biometric confirmation is unavailable on this device."
                        return@launch
                    }
                    val avail = bio.availability.peek()
                    when (avail) {
                        BiometricAvailability.NoDeviceLock -> {
                            needsScreenLock.value = true
                            errorText.value =
                                "Set a screen lock in Android Settings to save locked vault items."
                            return@launch
                        }
                        BiometricAvailability.Unavailable -> {
                            needsScreenLock.value = false
                            errorText.value =
                                "Biometric confirmation is unavailable on this device."
                            return@launch
                        }
                        BiometricAvailability.StrongBiometric -> {
                            val cipher =
                                reactiveVault.prepareEncryptCipherAsync(SecretKeyTier.Biometric)
                            if (cipher == null) {
                                errorText.value = "Biometric encryption is unavailable on this device."
                                return@launch
                            }
                            when (
                                val auth =
                                    bio.authenticate(
                                        BiometricRequest(
                                            title = "Save $label",
                                            subtitle = "Confirm to encrypt in vault",
                                            allowDeviceCredential = false,
                                            cryptoCipher = cipher,
                                        )
                                    )
                            ) {
                                BiometricResult.Authenticated -> {
                                    reactiveVault.saveItemAsync(
                                        id = targetId,
                                        kind = kind,
                                        label = label,
                                        fields = collected,
                                        maskedHint = hint,
                                        bindings = bindings,
                                        policy = policy,
                                        tier = SecretKeyTier.Biometric,
                                        authenticatedCipher = cipher,
                                    )
                                    clearSecretFieldInputs()
                                    onSaved()
                                }
                                BiometricResult.Cancelled -> {
                                    errorText.value = "Save cancelled."
                                }
                                is BiometricResult.Unavailable -> {
                                    needsScreenLock.value =
                                        auth.availability == BiometricAvailability.NoDeviceLock
                                    errorText.value = auth.message
                                }
                                is BiometricResult.Error -> {
                                    errorText.value = auth.message
                                }
                            }
                        }
                        BiometricAvailability.DeviceCredentialOnly -> {
                            when (
                                val auth =
                                    bio.authenticate(
                                        BiometricRequest(
                                            title = "Save $label",
                                            subtitle = "Confirm with screen lock to encrypt in vault",
                                            allowDeviceCredential = true,
                                        )
                                    )
                            ) {
                                BiometricResult.Authenticated -> {
                                    reactiveVault.saveItemAsync(
                                        id = targetId,
                                        kind = kind,
                                        label = label,
                                        fields = collected,
                                        maskedHint = hint,
                                        bindings = bindings,
                                        policy = policy,
                                        tier = SecretKeyTier.DeviceCredential,
                                    )
                                    clearSecretFieldInputs()
                                    onSaved()
                                }
                                BiometricResult.Cancelled -> {
                                    errorText.value = "Save cancelled."
                                }
                                is BiometricResult.Unavailable -> {
                                    needsScreenLock.value =
                                        auth.availability == BiometricAvailability.NoDeviceLock
                                    errorText.value = auth.message
                                }
                                is BiometricResult.Error -> {
                                    errorText.value = auth.message
                                }
                            }
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: IllegalArgumentException) {
                    errorText.value = e.message ?: "Invalid vault item details."
                } catch (_: Exception) {
                    errorText.value = "Couldn't save vault item."
                } finally {
                    saving.value = false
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
                .padding(top = 68.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Kind selector (only editable when creating a new item)
            if (existingId == null) {
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "TYPE",
                        style = Lens.typography.caption1,
                        color = Lens.colors.mutedForeground,
                    )
                    FlowRow(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        for (kind in VaultItemKind.entries) {
                            KindChip(
                                label = VaultMeta.kindShortLabel(kind),
                                selected = selectedKind.value == kind,
                                onClick = { selectKind(kind) },
                            )
                        }
                    }
                }
            }

            // Label & secret fields card
            Column(
                Modifier.fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .background(Lens.colors.card, EditorCardShape)
                    .border(1.dp, Lens.colors.border, EditorCardShape)
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Item details",
                        style = Lens.typography.headline,
                        color = Lens.colors.foreground,
                    )
                    Badge(
                        text = VaultMeta.kindLabel(selectedKind.value),
                        variant = BadgeVariant.Secondary,
                    )
                }

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "Label",
                        style = Lens.typography.caption1,
                        color = Lens.colors.mutedForeground,
                    )
                    Input(
                        value = labelState,
                        placeholder = "e.g. Visa main or Amazon login",
                        modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Item label" },
                    )
                }

                if (editingFieldsUnlocked.value) {
                    val activeFields by { selectedKind.value.standardFieldNames }
                    For(activeFields, key = { it }) { fieldName ->
                        val state = fieldStates[fieldName] ?: signal("")
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = VaultMeta.fieldLabel(fieldName),
                                style = Lens.typography.caption1,
                                color = Lens.colors.mutedForeground,
                            )
                            if (VaultMeta.isSecretInputField(fieldName)) {
                                Input(
                                    value = state,
                                    placeholder = VaultMeta.fieldLabel(fieldName),
                                    outputTransformation = PasswordTransformation(),
                                    modifier =
                                        Modifier.fillMaxWidth().semantics {
                                            contentDescription = "Field ${VaultMeta.fieldLabel(fieldName)}"
                                        },
                                )
                            } else {
                                Input(
                                    value = state,
                                    placeholder = VaultMeta.fieldLabel(fieldName),
                                    modifier =
                                        Modifier.fillMaxWidth().semantics {
                                            contentDescription = "Field ${VaultMeta.fieldLabel(fieldName)}"
                                        },
                                )
                            }
                        }
                    }
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = "Encrypted fields stay locked while you update ravens or website bindings.",
                            style = Lens.typography.footnote,
                            color = Lens.colors.mutedForeground,
                        )
                        Button(
                            onClick = { unlockFieldsForEditing() },
                            variant = ButtonVariant.Outline,
                            size = ButtonSize.Sm,
                        ) {
                            Text("Unlock & edit secret fields")
                        }
                    }
                }
            }

            // Website & app bindings card
            Column(
                Modifier.fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .background(Lens.colors.card, EditorCardShape)
                    .border(1.dp, Lens.colors.border, EditorCardShape)
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "Allowed websites & apps",
                    style = Lens.typography.headline,
                    color = Lens.colors.foreground,
                )
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "Websites (comma-separated bare domains)",
                        style = Lens.typography.caption1,
                        color = Lens.colors.mutedForeground,
                    )
                    Input(
                        value = domainsState,
                        placeholder = "amazon.com, example.org",
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "Android apps (comma-separated package names)",
                        style = Lens.typography.caption1,
                        color = Lens.colors.mutedForeground,
                    )
                    Input(
                        value = appsState,
                        placeholder = "com.amazon.mShop.android.shopping",
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (selectedKind.value.isHighValue) {
                    Text(
                        text =
                            "${VaultMeta.kindLabel(selectedKind.value)}s always require approval, biometrics/screen lock, and explicit website or app bindings.",
                        style = Lens.typography.footnote,
                        color = Lens.colors.mutedForeground,
                    )
                } else {
                    PolicySwitchRow(
                        label = "Require approval",
                        checked = requireApproval.value,
                        onCheckedChange = { requireApproval.value = it },
                    )
                    PolicySwitchRow(
                        label = "Require biometrics / screen lock",
                        checked = requireBiometrics.value,
                        onCheckedChange = { requireBiometrics.value = it },
                    )
                    PolicySwitchRow(
                        label = "Allow unbound targets",
                        checked = allowUnbound.value,
                        onCheckedChange = { allowUnbound.value = it },
                    )
                }
            }

            // Per-item raven allow-list card (least privilege: default none)
            Column(
                Modifier.fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .background(Lens.colors.card, EditorCardShape)
                    .border(1.dp, Lens.colors.border, EditorCardShape)
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "Ravens that can access this item",
                    style = Lens.typography.headline,
                    color = Lens.colors.foreground,
                )
                Text(
                    text = "Off by default. A raven cannot even see this item exists unless turned on here.",
                    style = Lens.typography.footnote,
                    color = Lens.colors.mutedForeground,
                )
                For(ravens.list.value, key = { it.id }) { raven ->
                    val isAllowed by { raven.id in allowedAgents.value }
                    PolicySwitchRow(
                        label = raven.identity.name,
                        checked = isAllowed,
                        onCheckedChange = { allow ->
                            val cur = allowedAgents.peek()
                            allowedAgents.value = if (allow) cur + raven.id else cur - raven.id
                        },
                    )
                }
            }

            // Error + optional Security Settings CTA
            if (errorText.value != null) {
                Column(
                    Modifier.fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .background(Lens.colors.card, EditorCardShape)
                        .border(1.dp, Lens.colors.destructive, EditorCardShape)
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = errorText.value.orEmpty(),
                        style = Lens.typography.footnote,
                        color = Lens.colors.destructive,
                    )
                    if (needsScreenLock.value) {
                        Button(
                            onClick = { process?.biometrics?.openSecuritySettings() },
                            variant = ButtonVariant.Outline,
                            size = ButtonSize.Sm,
                        ) {
                            Text("Open Security Settings")
                        }
                    }
                }
            }

            // Save button
            Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                Button(
                    onClick = { save() },
                    variant = ButtonVariant.Default,
                    size = ButtonSize.Lg,
                    enabled = !saving.value,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text =
                            when {
                                saving.value -> "Saving…"
                                existingId != null && !editingFieldsUnlocked.value ->
                                    "Save access & bindings"
                                else -> "Save to vault"
                            }
                    )
                }
            }
        }

        StatusBarGlass(Modifier.align(Alignment.TopCenter))

        GlassActionPill(
            symbol = Symbols.Rounded.ArrowBack,
            contentDescription = "Back",
            title = if (existingId == null) "New vault item" else "Edit vault item",
            onClick = onBack,
            modifier =
                Modifier.align(Alignment.TopStart)
                    .statusBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
        )
    }
}

@Ui
private fun KindChip(
    label: String,
    selected: Boolean,
    @Once onClick: () -> Unit,
) {
    val bg by { if (selected) Lens.colors.accent else Lens.colors.card }
    val borderColor by { if (selected) Lens.colors.accent else Lens.colors.border }
    val textColor by { if (selected) Lens.colors.onAccent else Lens.colors.foreground }
    Box(
        Modifier.minimumTouchTarget()
            .background(bg, KindChipShape)
            .border(1.dp, borderColor, KindChipShape)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style =
                if (selected) Lens.typography.subheadline.copy(fontWeight = FontWeight.SemiBold)
                else Lens.typography.subheadline,
            color = textColor,
        )
    }
}

@Ui
private fun PolicySwitchRow(
    label: String,
    checked: Boolean,
    @Once onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().minimumTouchTarget(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = Lens.typography.body,
            color = Lens.colors.foreground,
            modifier = Modifier.weight(1f).padding(end = 12.dp),
        )
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.semantics { contentDescription = label },
        )
    }
}
