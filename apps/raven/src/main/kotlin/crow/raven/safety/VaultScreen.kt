package crow.raven.safety

import android.text.format.DateFormat
import crow.agent.VaultAuditEntry
import crow.agent.VaultAuditOutcome
import crow.agent.VaultItemDescriptor
import crow.agent.VaultItemKind
import crow.agent.android.VaultFieldReadResult
import crow.lens.Badge
import crow.lens.Button
import crow.lens.Empty
import crow.lens.Lens
import crow.lens.ListGroup
import crow.lens.ListRow
import crow.lens.SegmentedControl
import crow.lens.listGroup
import crow.raven.chrome.GlassIconButton
import crow.raven.chrome.GroupedListPage
import crow.raven.ravens.Ravens
import crow.raven.ravens.clockTime
import crow.raven.ravens.dayTitle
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
import crow.symbols.Symbols
import crow.symbols.rounded.Add
import crow.symbols.rounded.Badge
import crow.symbols.rounded.CheckCircle
import crow.symbols.rounded.CreditCard
import crow.symbols.rounded.Delete
import crow.symbols.rounded.Edit
import crow.symbols.rounded.GppMaybe
import crow.symbols.rounded.History
import crow.symbols.rounded.Home
import crow.symbols.rounded.Lock
import crow.symbols.rounded.Password
import crow.symbols.rounded.StickyNote2
import crow.symbols.rounded.Visibility
import crow.system.BiometricAvailability
import crow.system.biometrics
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Column
import crow.ui.Icon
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
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.padding
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal const val DEFAULT_REVEAL_TIMEOUT_MS: Long = 30_000L

/**
 * Encrypted Vault management screen (`RAVEN-R7.md` §§6, 8):
 * - Mounts [SecureWindow] (`FLAG_SECURE`) to block screenshots and Recents thumbnails.
 * - Lists logins, cards, identities, addresses, and secure notes with only a masked hint. Tapping
 *   one opens [VaultItemSheet], where it is revealed, copied, edited and deleted.
 * - Reveals locked fields behind device biometrics / screen lock (never downgrading under
 *   [BiometricAvailability.NoDeviceLock]), auto-hiding after [revealTimeoutMs] (30 s) or
 *   immediately when the app goes to the background (`ProcessHost.isForeground == false`).
 * - Copies revealed fields via [SensitiveClipboard] (`EXTRA_IS_SENSITIVE` on API 33+, cleared
 *   after 60 s).
 * - Its **History** lists `audit.wal`, a card for each day, with zero secret values.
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
    @Once apps: InstalledApps? = null,
) {
    // Block screenshots & Recents thumbnails for the entire lifetime of the Vault screen.
    SecureWindow()

    val process = LocalProcessHost.current
    val ctx = appContext()
    val scope = currentCoroutineScope()

    val selectedTab = signal(0) // 0 = Items, 1 = History
    val descriptors = signal<List<VaultItemDescriptor>>(emptyList())
    val auditEntries = signal<List<VaultAuditEntry>>(emptyList())
    val loaded = signal(false)
    val revealedItemId = signal<String?>(null)
    val revealedFields = signal<Map<String, String>>(emptyMap())
    // The item its sheet shows, kept while the sheet slides away.
    val opened = signal<VaultItemDescriptor?>(null)
    val sheet = SheetState(detents = listOf(SheetDetent.Medium, SheetDetent.Large))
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
                    // A deleted item stays on its sheet until that has slid away.
                    val shown = opened.peek()
                    if (shown != null) items.find { it.id == shown.id }?.let { opened.value = it }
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
        copiedFeedback.value = "Copied ${VaultMeta.fieldLabel(fieldName)} · cleared in a minute"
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
                    val result =
                        when (
                            val unlock =
                                reactiveVault.unlockVaultItem(
                                    item = item,
                                    biometrics = process?.biometrics,
                                    copy =
                                        VaultUnlockCopy(
                                            title = "Unlock ${item.label}",
                                            biometricSubtitle = "Confirm to reveal encrypted vault fields",
                                            credentialSubtitle = "Confirm with screen lock to reveal fields",
                                            noScreenLock =
                                                "Set a screen lock in Android Settings to unlock ${item.label}.",
                                        ),
                                    clock = clock,
                                )
                        ) {
                            is VaultUnlock.Read -> unlock.result
                            is VaultUnlock.Refused -> {
                                statusBanner.value = unlock.message
                                return@launch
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

    fun closeSheet() {
        // An unlock still being confirmed must not open the item behind a closed sheet.
        revealJob?.cancel()
        hideRevealed()
        sheet.hide()
    }

    fun deleteItem(itemId: String) {
        val item = descriptors.peek().firstOrNull { it.id == itemId } ?: return
        closeSheet()
        scope.launch {
            try {
                reactiveVault.deleteAsync(item.id)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                statusBanner.value = "Couldn't delete ${item.label}."
            }
        }
    }

    val appNames = signal<Map<String, String>>(emptyMap())
    val installed = apps ?: InstalledApps.of(ctx)
    scope.launch { appNames.value = installed.load().associate { it.packageName to it.label } }

    val availability by { process?.biometrics?.availability?.value ?: BiometricAvailability.Unavailable }
    val ravenNames by { ravens.list.value.associate { it.id to it.identity.name } }
    val itemLabels by { descriptors.value.associate { it.id to it.label } }
    val use24Hour = DateFormat.is24HourFormat(ctx)
    val days = derived {
        auditEntries.value.withIndex().groupBy { dayTitle(it.value.timestampMillis, clock(), zone()) }.toList()
    }

    Box(Modifier.fillMaxSize()) {
        GroupedListPage(
            title = "Vault",
            onBack = onBack,
            action = {
                GlassIconButton(
                    symbol = Symbols.Rounded.Add,
                    contentDescription = "Add vault item",
                    onClick = {
                        hideRevealed()
                        onAddItem()
                    },
                )
            },
        ) {
            item(key = "tabs") {
                SegmentedControl(
                    items = listOf("Items", "History"),
                    selected = selectedTab.value,
                    onSelect = { selectedTab.value = it },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
            // Locked items can't be opened, or added, on a phone that has no lock itself.
            if (availability == BiometricAvailability.NoDeviceLock) {
                item(key = "no-lock") {
                    ScreenLockNeeded { process?.biometrics?.openSecuritySettings() }
                }
            }
            // While the sheet is up it says these itself.
            val status = statusBanner.value
            if (status != null && !sheet.isVisible) {
                item(key = "status") { VaultNotice(status) }
            }
            if (selectedTab.value == 0) {
                if (loaded.value && descriptors.value.isEmpty()) {
                    item(key = "empty") {
                        VaultEmpty(
                            icon = Symbols.Rounded.Lock,
                            title = "Nothing here yet",
                            description =
                                "Logins, cards, addresses and notes, encrypted on this phone and never backed up. A raven sees only what you share with it.",
                            onAdd = onAddItem,
                        )
                    }
                }
                if (descriptors.value.isNotEmpty()) {
                    listGroup(descriptors.value, key = { it.id }) { item ->
                        VaultRow(item) {
                            statusBanner.value = null
                            opened.value = item
                            sheet.show()
                        }
                    }
                }
            } else {
                if (loaded.value && days.value.isEmpty()) {
                    item(key = "empty") {
                        VaultEmpty(
                            icon = Symbols.Rounded.History,
                            title = "Nothing yet",
                            description =
                                "Every time an item is added, opened, used or changed shows up here, without what's in it.",
                        )
                    }
                }
                for ((day, entries) in days.value) {
                    listGroup(
                        entries,
                        key = { (index, entry) -> "${entry.timestampMillis}:${entry.itemId}:$index" },
                        header = day,
                    ) { (_, entry) ->
                        VaultHistoryRow(
                            entry = entry,
                            description = VaultMeta.formatAuditDescription(entry, itemLabels, ravenNames),
                            time = clockTime(entry.timestampMillis, use24Hour, zone()),
                        )
                    }
                }
            }
        }

        VaultItemSheet(
            state = sheet,
            item = opened.value,
            ravenNames = ravenNames,
            appNames = appNames.value,
            fields = if (revealedItemId.value == opened.value?.id) revealedFields.value else emptyMap(),
            busy = busyItemId.value != null,
            message = copiedFeedback.value ?: statusBanner.value,
            onDismiss = { closeSheet() },
            onReveal = { opened.peek()?.let { revealItem(it.id) } },
            onHide = { hideRevealed() },
            onCopyField = { name -> copyField(name) },
            onEdit = {
                opened.peek()?.let {
                    closeSheet()
                    onEditItem(it.id)
                }
            },
            onDelete = { opened.peek()?.let { deleteItem(it.id) } },
        )
    }
}

@Ui
private fun VaultRow(item: VaultItemDescriptor, @Once onOpen: () -> Unit) {
    ListRow(
        title = item.label,
        subtitle =
            when {
                item.keyInvalidated -> "Enter it again to keep using it"
                item.maskedHint.isNotBlank() -> item.maskedHint
                else -> VaultMeta.kindLabel(item.kind)
            },
        onClick = onOpen,
        leading = {
            Icon(
                if (item.keyInvalidated) Symbols.Rounded.GppMaybe else item.kind.symbol,
                size = 22.dp,
                tint = if (item.keyInvalidated) Lens.colors.orange else Lens.colors.mutedForeground,
                contentDescription = null,
            )
        },
    )
}

/** What a kind of vault item looks like in a list. */
internal val VaultItemKind.symbol: Symbol
    get() =
        when (this) {
            VaultItemKind.Login -> Symbols.Rounded.Password
            VaultItemKind.Card -> Symbols.Rounded.CreditCard
            VaultItemKind.Identity -> Symbols.Rounded.Badge
            VaultItemKind.Address -> Symbols.Rounded.Home
            VaultItemKind.SecureNote -> Symbols.Rounded.StickyNote2
        }

@Ui
private fun VaultHistoryRow(@Once entry: VaultAuditEntry, description: String, time: String) {
    val blocked =
        when (entry.outcome) {
            VaultAuditOutcome.BiometricFailed,
            VaultAuditOutcome.BlockedPolicy,
            VaultAuditOutcome.BlockedTarget,
            VaultAuditOutcome.BlockedTainted -> true
            else -> false
        }
    val symbol =
        when (entry.outcome) {
            VaultAuditOutcome.Created -> Symbols.Rounded.Add
            VaultAuditOutcome.Updated -> Symbols.Rounded.Edit
            VaultAuditOutcome.RevealedInUi -> Symbols.Rounded.Visibility
            VaultAuditOutcome.Substituted -> Symbols.Rounded.CheckCircle
            VaultAuditOutcome.Deleted -> Symbols.Rounded.Delete
            else -> Symbols.Rounded.GppMaybe
        }
    ListRow(
        title = description,
        subtitle = time,
        leading = {
            Icon(
                symbol,
                size = 22.dp,
                tint = if (blocked) Lens.colors.orange else Lens.colors.mutedForeground,
                contentDescription = null,
            )
        },
    )
}

/** Android has no screen lock, so nothing that needs one can be opened or saved. */
@Ui
internal fun ScreenLockNeeded(@Once onOpenSettings: () -> Unit) {
    ListGroup {
        ListRow(
            title = "Set a screen lock first",
            subtitle = "Logins and cards need one to open. Tap to set it up in Android.",
            onClick = onOpenSettings,
            leading = {
                Icon(
                    Symbols.Rounded.GppMaybe,
                    size = 22.dp,
                    tint = Lens.colors.orange,
                    contentDescription = null,
                )
            },
            divider = false,
        )
    }
}

@Ui
internal fun VaultNotice(text: String, @Once modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = Lens.typography.subheadline,
        color = Lens.colors.mutedForeground,
        modifier = modifier.padding(horizontal = 32.dp, vertical = 8.dp),
    )
}

@Ui
private fun VaultEmpty(
    @Once icon: Symbol,
    @Once title: String,
    @Once description: String,
    @Once onAdd: (() -> Unit)? = null,
) {
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 96.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Empty(icon = icon, title = title, description = description)
        if (onAdd != null) Button(onClick = onAdd) { Text("Add an item") }
    }
}
