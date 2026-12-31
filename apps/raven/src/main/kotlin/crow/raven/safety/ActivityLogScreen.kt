package crow.raven.safety

import android.text.format.DateFormat
import crow.agent.PrivacyReceipt
import crow.agent.VaultAuditEntry
import crow.agent.VaultItemDescriptor
import crow.agent.android.AgentActivityEntry
import crow.agent.android.AgentHost
import crow.agent.android.AgentHostEvent
import crow.lens.Empty
import crow.lens.Lens
import crow.lens.ListRow
import crow.lens.SegmentedControl
import crow.lens.listGroup
import crow.raven.chrome.GroupedListPage
import crow.raven.ravens.Ravens
import crow.raven.ravens.clockTime
import crow.raven.ravens.dayTitle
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
import crow.symbols.rounded.Build
import crow.symbols.rounded.Cancel
import crow.symbols.rounded.CheckCircle
import crow.symbols.rounded.GppMaybe
import crow.symbols.rounded.History
import crow.symbols.rounded.Lock
import crow.symbols.rounded.ReceiptLong
import crow.symbols.rounded.Shield
import crow.ui.Alignment
import crow.ui.Box
import crow.ui.Icon
import crow.ui.Modifier
import crow.ui.SheetDetent
import crow.ui.SheetState
import crow.ui.Symbol
import crow.ui.appContext
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.padding
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Durable activity log screen (`RAVEN-R7.md` §3): reads tool and approval entries via
 * [AgentHost.readActivity] on `Dispatchers.IO` for one raven ([ravenId]) or across all ravens
 * (`ravenId == null`).
 *
 * Exposes `All` / `Actions` / `Approvals` / `Vault` / `Receipts` filters, a card for each day, and strictly
 * human-readable descriptions with zero raw JSON or secrets.
 */
@Ui
internal fun ActivityLogScreen(
    @Once ravens: Ravens,
    @Once host: AgentHost,
    @Once reactiveVault: ReactiveVaultStore? = null,
    @Once ravenId: String? = null,
    @Once onBack: () -> Unit,
    @Once clock: () -> Long = System::currentTimeMillis,
    @Once zone: () -> ZoneId = { ZoneId.systemDefault() },
) {
    val scope = currentCoroutineScope()
    val rawEntries = signal<List<AgentActivityEntry>>(emptyList())
    val vaultAuditEntries = signal<List<VaultAuditEntry>>(emptyList())
    val vaultDescriptors = signal<List<VaultItemDescriptor>>(emptyList())
    val loaded = signal(false)
    val refreshTick = signal(0L)
    val selectedFilter = signal(ActivityFilter.All)
    val receiptSheet = SheetState(detents = listOf(SheetDetent.Medium, SheetDetent.Large))
    val activeReceipts = signal<List<PrivacyReceipt>>(emptyList())
    val loadingReceipts = signal(false)
    var receiptLoadJob: Job? = null

    fun openReceipt(targetAgentId: String, targetRunId: String) {
        receiptLoadJob?.cancel()
        activeReceipts.value = emptyList()
        loadingReceipts.value = true
        receiptSheet.show()
        receiptLoadJob =
            scope.launch {
                try {
                    val loadedReceipts = host.readReceipts(targetAgentId, targetRunId)
                    activeReceipts.value = loadedReceipts
                    loadingReceipts.value = false
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    activeReceipts.value = emptyList()
                    loadingReceipts.value = false
                }
            }
    }

    val title = derived {
        if (ravenId == null) {
            "Activity log"
        } else {
            val name = ravens.byId(ravenId)?.identity?.name ?: ravenId
            "$name activity"
        }
    }

    val formattedItems = derived {
        val names = ravens.list.value.associate { it.id to it.identity.name }
        val itemLabels = vaultDescriptors.value.associate { it.id to it.label }
        val agentItems = ActivityFormatter.format(rawEntries.value, names)
        val filteredVault =
            if (ravenId == null) {
                vaultAuditEntries.value
            } else {
                vaultAuditEntries.value.filter { it.agentId == ravenId }
            }
        val vaultItems = ActivityFormatter.formatVaultAudit(filteredVault, names, itemLabels)
        (agentItems + vaultItems).sortedByDescending { it.timestampMillis }
    }

    val filteredItems = derived {
        ActivityFormatter.filter(formattedItems.value, selectedFilter.value)
    }

    var loadJob: Job? = null
    effect({ refreshTick.value to (reactiveVault?.version?.value ?: 0L) }) { _, _ ->
        loadJob?.cancel()
        loadJob =
            scope.launch {
                try {
                    val entries = host.readActivity(agentId = ravenId)
                    val vaultAudit = reactiveVault?.loadAuditEntries(limit = 200).orEmpty()
                    val descriptors = reactiveVault?.loadDescriptors().orEmpty()
                    rawEntries.value = entries
                    vaultAuditEntries.value = vaultAudit
                    vaultDescriptors.value = descriptors
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    // Keep last snapshot rather than crashing the screen.
                } finally {
                    loaded.value = true
                }
            }
    }
    onCleanup {
        loadJob?.cancel()
        receiptLoadJob?.cancel()
    }

    val use24Hour = DateFormat.is24HourFormat(appContext())
    // One card for each day, newest first.
    val days = derived {
        filteredItems.value.groupBy { dayTitle(it.timestampMillis, clock(), zone()) }.toList()
    }

    // Stay live when new activity events land while the log is open; AgentHost.onRunEvent
    // automatically unsubscribes on Owner cleanup.
    host.onRunEvent { agentId, event ->
        if ((ravenId == null || ravenId == agentId) && event is AgentHostEvent.Logged) {
            refreshTick.value = refreshTick.peek() + 1L
        }
    }

    Box(Modifier.fillMaxSize()) {
        GroupedListPage(title = title.value, onBack = onBack) {
            item(key = "filter") {
                SegmentedControl(
                    items = ActivityFilter.entries.map { it.label },
                    selected = ActivityFilter.entries.indexOf(selectedFilter.value).coerceAtLeast(0),
                    onSelect = { idx ->
                        ActivityFilter.entries.getOrNull(idx)?.let { selectedFilter.value = it }
                    },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
            if (loaded.value && days.value.isEmpty()) {
                item(key = "none") {
                    Box(
                        Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 120.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Empty(
                            icon = Symbols.Rounded.History,
                            title = "Nothing yet",
                            description = selectedFilter.value.empty,
                        )
                    }
                }
            }
            for ((day, items) in days.value) {
                listGroup(items, key = { it.id }, header = day) { item ->
                    ActivityRow(
                        item = item,
                        time = clockTime(item.timestampMillis, use24Hour, zone()),
                        showRaven = ravenId == null,
                        onOpenReceipt = { runId -> openReceipt(item.agentId, runId) },
                    )
                }
            }
        }

        PrivacyReceiptSheet(
            receipts = activeReceipts,
            loading = loadingReceipts,
            state = receiptSheet,
            onDismiss = { receiptSheet.hide() },
        )
    }
}

/** What to expect under a filter that has nothing yet. */
private val ActivityFilter.empty: String
    get() =
        when (this) {
            ActivityFilter.All -> "What your ravens do, and what you allow, shows up here."
            ActivityFilter.Actions -> "What your ravens do shows up here."
            ActivityFilter.Approvals -> "What ravens ask for, and what you answer, shows up here."
            ActivityFilter.Vault -> "Every time the vault is opened, used or changed shows up here."
            ActivityFilter.Receipts -> "What was sent to models and image services shows up here."
        }

@Ui
private fun ActivityRow(
    @Once item: ActivityItem,
    time: String,
    @Once showRaven: Boolean,
    @Once onOpenReceipt: (runId: String) -> Unit,
) {
    val tint by {
        when (item.tone) {
            ActivityTone.Positive -> Lens.colors.green
            ActivityTone.Warning -> Lens.colors.orange
            ActivityTone.Error -> Lens.colors.destructive
            ActivityTone.Neutral -> Lens.colors.mutedForeground
        }
    }
    val runId = item.runId
    ListRow(
        title = item.description,
        subtitle = if (showRaven) "${item.ravenName} · $time" else time,
        // A row from a run opens that run's privacy receipt.
        onClick = if (runId != null) ({ onOpenReceipt(runId) }) else null,
        leading = { Icon(item.symbol, size = 22.dp, tint = tint, contentDescription = null) },
    )
}

private val ActivityItem.symbol: Symbol
    get() =
        when (category) {
            ActivityCategory.Vault ->
                if (tone == ActivityTone.Warning) Symbols.Rounded.GppMaybe else Symbols.Rounded.Lock
            ActivityCategory.Receipt -> Symbols.Rounded.ReceiptLong
            ActivityCategory.Action ->
                if (tone == ActivityTone.Error) Symbols.Rounded.Cancel else Symbols.Rounded.Build
            ActivityCategory.Approval ->
                when (tone) {
                    ActivityTone.Positive -> Symbols.Rounded.CheckCircle
                    ActivityTone.Warning -> Symbols.Rounded.GppMaybe
                    else -> Symbols.Rounded.Shield
                }
        }
