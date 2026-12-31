package crow.raven.safety

import crow.agent.VaultBinding
import crow.agent.VaultDomains
import crow.agent.VaultItemDescriptor
import crow.agent.VaultItemKind
import crow.agent.VaultItemPolicy
import crow.agent.android.VaultFieldReadResult
import crow.lens.Button
import crow.lens.ButtonSize
import crow.lens.ButtonVariant
import crow.lens.Lens
import crow.lens.ListGroup
import crow.lens.ListRow
import crow.lens.ListTextArea
import crow.lens.ListTextField
import crow.lens.SelectRow
import crow.lens.SwitchRow
import crow.raven.chrome.GroupedPage
import crow.raven.ravens.RavenAvatar
import crow.raven.ravens.Ravens
import crow.runtime.For
import crow.runtime.LocalProcessHost
import crow.runtime.Once
import crow.runtime.PasswordTransformation
import crow.runtime.TextState
import crow.runtime.Ui
import crow.runtime.bindTo
import crow.signals.Signal
import crow.signals.currentCoroutineScope
import crow.signals.effect
import crow.signals.getValue
import crow.signals.onCleanup
import crow.signals.provideDelegate
import crow.signals.signal
import crow.store.SecretKeyTier
import crow.symbols.Symbols
import crow.symbols.rounded.Apps
import crow.symbols.rounded.Close
import crow.symbols.rounded.Edit
import crow.symbols.rounded.Fingerprint
import crow.symbols.rounded.Lock
import crow.symbols.rounded.Public
import crow.symbols.rounded.Raven
import crow.system.BiometricAvailability
import crow.system.BiometricRequest
import crow.system.BiometricResult
import crow.system.biometrics
import crow.ui.Capitalization
import crow.ui.Icon
import crow.ui.ImeAction
import crow.ui.KeyboardOptions
import crow.ui.KeyboardType
import crow.ui.LiveRegion
import crow.ui.Modifier
import crow.ui.SecureWindow
import crow.ui.SheetDetent
import crow.ui.SheetState
import crow.ui.Symbol
import crow.ui.Text
import crow.ui.appContext
import crow.ui.background
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.padding
import crow.ui.semantics
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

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
 *   direct link to Android's security settings (Review Decision 6).
 * - Tells the keyboard not to remember any of it.
 */
@Ui
internal fun VaultItemEditorScreen(
    @Once ravens: Ravens,
    @Once reactiveVault: ReactiveVaultStore,
    @Once existingId: String? = null,
    @Once onSaved: () -> Unit,
    @Once onBack: () -> Unit,
    @Once clock: () -> Long = System::currentTimeMillis,
    @Once apps: InstalledApps? = null,
) {
    SecureWindow()

    val process = LocalProcessHost.current
    val scope = currentCoroutineScope()

    val selectedKind = signal(VaultItemKind.Login)
    val labelState = signal("")
    val domains = signal<List<String>>(emptyList())
    // A website typed but not added yet; saving adds it too.
    val newDomain = signal("")
    val allowedApps = signal<Set<String>>(emptySet())
    val installed = apps ?: InstalledApps.of(appContext())
    val phoneApps = signal<List<NotificationAppInfo>>(emptyList())
    val appPicker = SheetState(detents = listOf(SheetDetent.Large))
    scope.launch { phoneApps.value = installed.load() }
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
                        domains.value = desc.bindings.allowedDomains.sorted()
                        allowedApps.value = desc.bindings.allowedApps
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

    /** Moves the websites typed into the field to the list, or says what is wrong with one. */
    fun addTypedDomains(): Boolean {
        val added = domains.peek().toMutableList()
        for (raw in VaultMeta.splitEntries(newDomain.peek())) {
            val domain = VaultDomains.normalizeDomain(raw)
            if (domain == null) {
                errorText.value = "“$raw” isn't a website. Write it like amazon.com."
                return false
            }
            if (domain !in added) added += domain
        }
        errorText.value = null
        domains.value = added
        newDomain.value = ""
        return true
    }

    fun bindingsFor(kind: VaultItemKind): VaultBinding? {
        if (!addTypedDomains()) return null
        return VaultBinding(
                allowedDomains = domains.peek().toSet(),
                allowedApps = allowedApps.peek(),
                allowUnbound = if (kind.isHighValue) false else allowUnbound.peek(),
            )
            .enforcedFor(kind)
    }

    fun unlockFieldsForEditing() {
        val desc = existingDescriptor.peek() ?: return
        errorText.value = null
        needsScreenLock.value = false
        unlockJob?.cancel()
        unlockJob =
            scope.launch {
                try {
                    val result =
                        when (
                            val unlock =
                                reactiveVault.unlockVaultItem(
                                    item = desc,
                                    biometrics = process?.biometrics,
                                    copy =
                                        VaultUnlockCopy(
                                            title = "Edit ${desc.label}",
                                            biometricSubtitle = "Confirm to unlock saved fields",
                                            credentialSubtitle = "Confirm with screen lock to unlock saved fields",
                                            noScreenLock = "Set a screen lock in Android Settings to edit locked fields.",
                                        ),
                                    clock = clock,
                                    knownTier = existingTier.peek(),
                                )
                        ) {
                            is VaultUnlock.Read -> unlock.result
                            is VaultUnlock.Refused -> {
                                needsScreenLock.value = unlock.needsScreenLock
                                errorText.value = unlock.message
                                return@launch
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
        val bindings = bindingsFor(kind) ?: return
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
                                "Unlock what's inside first, then lock it."
                            return@launch
                        }
                        if (!policy.requireBiometrics && currentTier != null && currentTier != SecretKeyTier.Standard) {
                            errorText.value =
                                "Unlock what's inside first to turn off its lock."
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
                            "Unlock what's inside first to change it."
                        return@launch
                    }

                    val collected = LinkedHashMap<String, String>()
                    for (fieldName in kind.standardFieldNames) {
                        val v = fieldStates[fieldName]?.peek().orEmpty().trim()
                        if (v.isNotEmpty()) collected[fieldName] = v
                    }
                    if (collected.isEmpty()) {
                        errorText.value = "Fill in at least one field."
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

    GroupedPage(
        title = if (existingId == null) "New item" else "Edit item",
        onBack = onBack,
    ) {
        ListGroup {
            if (existingId == null) {
                SelectRow(
                    title = "Type",
                    items = VaultItemKind.entries.map(VaultMeta::kindLabel),
                    selected = selectedKind.value.ordinal,
                    onSelect = { selectKind(VaultItemKind.entries[it]) },
                )
            }
            ListTextField(
                label = "Name",
                value = labelState,
                placeholder = "What you call it",
                labelWidth = FIELD_LABEL,
                // Its name is sealed with what's inside.
                enabled = editingFieldsUnlocked.value,
                keyboardOptions =
                    KeyboardOptions(imeAction = ImeAction.Next, capitalization = Capitalization.Words),
                divider = false,
            )
        }

        if (editingFieldsUnlocked.value) {
            For(listOf(selectedKind.value), key = { it }) { kind ->
                ListGroup(
                    header = VaultMeta.kindLabel(kind),
                    footer = "Encrypted on this phone. Your keyboard is asked not to remember it.",
                ) {
                    val names = kind.standardFieldNames
                    for ((index, name) in names.withIndex()) {
                        VaultField(name, fieldStates[name] ?: signal(""), last = index == names.lastIndex)
                    }
                }
            }
        } else {
            ListGroup(footer = "The name and what's inside stay locked while you change the rest.") {
                ListRow(
                    title = "Unlock to edit what's inside",
                    onClick = { unlockFieldsForEditing() },
                    leading = { EditorIcon(Symbols.Rounded.Lock) },
                    divider = false,
                )
            }
        }

        ListGroup(
            header = "Where it works",
            footer = "Ravens can fill it in on these websites and in these apps only.",
        ) {
            For(domains.value, key = { it }) { domain ->
                PlaceRow(
                    title = domain,
                    onRemove = { domains.value = domains.peek() - domain },
                    leading = { EditorIcon(Symbols.Rounded.Public) },
                )
            }
            ListTextField(
                label = "Add website",
                value = newDomain,
                placeholder = "amazon.com",
                labelWidth = FIELD_LABEL,
                keyboardOptions =
                    KeyboardOptions(
                        type = KeyboardType.Uri,
                        imeAction = ImeAction.Done,
                        autoCorrect = false,
                    ),
                // Stays in the field for the next one.
                onImeAction = {
                    val more = newDomain.peek().isNotBlank()
                    if (more) addTypedDomains()
                    more
                },
            )
            For(allowedApps.value.sorted(), key = { it }) { app ->
                PlaceRow(
                    title = phoneApps.value.find { it.packageName == app }?.label ?: app,
                    onRemove = { allowedApps.value = allowedApps.peek() - app },
                    leading = { AppIcon(app, installed.icon) },
                )
            }
            ListRow(
                title = "Choose apps",
                onClick = { appPicker.show() },
                leading = { EditorIcon(Symbols.Rounded.Apps) },
                divider = false,
            )
        }

        ListGroup(header = "Protection") {
            if (selectedKind.value.isHighValue) {
                ListRow(
                    title = "Asks you every time",
                    subtitle = "Logins and cards always need your fingerprint, face or screen lock",
                    leading = { EditorIcon(Symbols.Rounded.Fingerprint) },
                    divider = false,
                )
            } else {
                SwitchRow(
                    title = "Ask me before each use",
                    checked = requireApproval.value,
                    onCheckedChange = { requireApproval.value = it },
                )
                SwitchRow(
                    title = "Lock it",
                    subtitle = "Opens with your fingerprint, face or screen lock",
                    checked = requireBiometrics.value,
                    onCheckedChange = { requireBiometrics.value = it },
                )
                SwitchRow(
                    title = "Works anywhere",
                    subtitle = "Not only on the websites and apps above",
                    checked = allowUnbound.value,
                    onCheckedChange = { allowUnbound.value = it },
                    divider = false,
                )
            }
        }

        ListGroup(
            header = "Ravens that can use it",
            footer = "The others don't even know it exists.",
        ) {
            For(ravens.list.value, key = { it.id }) { raven ->
                val ravenId = raven.id
                SwitchRow(
                    title = raven.identity.name,
                    checked = ravenId in allowedAgents.value,
                    onCheckedChange = { allow ->
                        val now = allowedAgents.peek()
                        allowedAgents.value = if (allow) now + ravenId else now - ravenId
                    },
                    leading = { RavenAvatar(identity = raven.identity, sizeDp = 30f) },
                )
            }
        }

        if (needsScreenLock.value) {
            ScreenLockNeeded { process?.biometrics?.openSecuritySettings() }
        } else if (errorText.value != null) {
            Text(
                errorText.value.orEmpty(),
                style = Lens.typography.subheadline,
                color = Lens.colors.destructive,
                modifier =
                    Modifier.padding(horizontal = 32.dp, vertical = 4.dp).semantics {
                        liveRegion = LiveRegion.Polite
                    },
            )
        }
        Button(
            onClick = { save() },
            size = ButtonSize.Lg,
            enabled = !saving.value,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        ) {
            Text(if (saving.value) "Saving…" else "Save")
        }
    }
    AppPickerSheet(
        state = appPicker,
        apps = phoneApps.value,
        selected = allowedApps.value,
        loadIcon = installed.icon,
        onChange = { app, on ->
            allowedApps.value = if (on) allowedApps.peek() + app else allowedApps.peek() - app
        },
    )
}

/** A website or app an item works in, with a button that takes it off. */
@Ui
private fun PlaceRow(title: String, @Once onRemove: () -> Unit, @Once leading: @Ui () -> Unit) {
    ListRow(
        title = title,
        leading = leading,
        trailing = {
            Button(
                onClick = onRemove,
                variant = ButtonVariant.Ghost,
                size = ButtonSize.Icon,
                modifier = Modifier.contentDescription("Remove $title"),
            ) {
                Icon(
                    Symbols.Rounded.Close,
                    size = 20.dp,
                    tint = Lens.colors.mutedForeground,
                    contentDescription = null,
                )
            }
        },
    )
}

/** One part of an item: masked when it is a secret, with the keyboard that suits it. */
@Ui
private fun VaultField(@Once name: String, @Once value: Signal<String>, @Once last: Boolean) {
    val label = VaultMeta.fieldLabel(name)
    if (name == "body") {
        val text = TextState(value.peek())
        text.bindTo(value)
        ListTextArea(
            label = label,
            state = text,
            placeholder = "Anything you want to keep safe",
            divider = !last,
            keyboardOptions = keyboardFor(name),
        )
    } else {
        ListTextField(
            label = label,
            value = value,
            labelWidth = FIELD_LABEL,
            divider = !last,
            keyboardOptions = keyboardFor(name),
            outputTransformation =
                if (VaultMeta.isSecretInputField(name)) PasswordTransformation() else null,
        )
    }
}

private fun keyboardFor(field: String): KeyboardOptions {
    val type =
        when (field) {
            "number",
            "exp_month",
            "exp_year",
            "cvv" -> KeyboardType.Number
            "password" -> KeyboardType.Password
            "phone" -> KeyboardType.Phone
            "email" -> KeyboardType.Email
            else -> KeyboardType.Text
        }
    val names = setOf("holder_name", "full_name", "recipient", "line1", "line2", "city", "region", "country")
    return KeyboardOptions(
        type = type,
        imeAction = if (field == "body" || field == "notes") ImeAction.Default else ImeAction.Next,
        capitalization =
            when (field) {
                in names -> Capitalization.Words
                "body", "notes" -> Capitalization.Sentences
                else -> Capitalization.None
            },
        autoCorrect = false,
        learning = false,
    )
}

@Ui
private fun EditorIcon(@Once symbol: Symbol) {
    Icon(symbol, size = 22.dp, tint = Lens.colors.mutedForeground, contentDescription = null)
}

/** Room for the longest label, "Cardholder name". */
private val FIELD_LABEL = 136.dp
