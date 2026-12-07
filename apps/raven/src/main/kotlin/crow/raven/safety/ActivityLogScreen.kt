package crow.raven.safety

import crow.agent.PrivacyReceipt
import crow.agent.VaultAuditEntry
import crow.agent.VaultItemDescriptor
import crow.agent.android.AgentActivityEntry
import crow.agent.android.AgentHost
import crow.agent.android.AgentHostEvent
import crow.lens.Empty
import crow.lens.Lens
import crow.lens.LensRadius
import crow.lens.SegmentedControl
import crow.raven.chrome.GlassActionPill
import crow.raven.chrome.StatusBarGlass
import crow.raven.ravens.Ravens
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
import crow.symbols.rounded.ArrowBack
import crow.symbols.rounded.Build
import crow.symbols.rounded.Cancel
import crow.symbols.rounded.CheckCircle
import crow.symbols.rounded.GppMaybe
import crow.symbols.rounded.History
import crow.symbols.rounded.Lock
import crow.symbols.rounded.ReceiptLong
import crow.symbols.rounded.Shield
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Column
import crow.ui.Icon
import crow.ui.LazyColumn
import crow.ui.Modifier
import crow.ui.PaddingValues
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.SheetDetent
import crow.ui.SheetState
import crow.ui.Text
import crow.ui.align
import crow.ui.background
import crow.ui.border
import crow.ui.clickable
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.navigationBarsPadding
import crow.ui.padding
import crow.ui.statusBarsPadding
import crow.ui.weight
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private val ActivityRowShape = RoundedCornerShape(LensRadius.lg)

/**
 * Durable activity log screen (`RAVEN-R7.md` §3): reads tool and approval entries via
 * [AgentHost.readActivity] on `Dispatchers.IO` for one raven ([ravenId]) or across all ravens
 * (`ravenId == null`).
 *
 * Exposes `All` / `Actions` / `Approvals` / `Vault` / `Receipts` filter pills and renders strictly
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

    // Stay live when new activity events land while the log is open; AgentHost.onRunEvent
    // automatically unsubscribes on Owner cleanup.
    host.onRunEvent { agentId, event ->
        if ((ravenId == null || ravenId == agentId) && event is AgentHostEvent.Logged) {
            refreshTick.value = refreshTick.peek() + 1L
        }
    }

    Box(Modifier.fillMaxSize().background(Lens.colors.groupedBackground)) {
        Column(
            Modifier.fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(top = 68.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                SegmentedControl(
                    items = ActivityFilter.entries.map { it.label },
                    selected = ActivityFilter.entries.indexOf(selectedFilter.value).coerceAtLeast(0),
                    onSelect = { idx ->
                        ActivityFilter.entries.getOrNull(idx)?.let { selectedFilter.value = it }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            Box(Modifier.fillMaxWidth().weight(1f)) {
                if (loaded.value && filteredItems.value.isEmpty()) {
                    Box(
                        Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 32.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Empty(
                            icon = Symbols.Rounded.History,
                            title = "No activity yet",
                            description =
                                when (selectedFilter.value) {
                                    ActivityFilter.All ->
                                        "Tool actions and approval decisions will appear here."
                                    ActivityFilter.Actions ->
                                        "Tool calls run by your ravens will appear here."
                                    ActivityFilter.Approvals ->
                                        "Approval requests and capability grants will appear here."
                                    ActivityFilter.Vault ->
                                        "Vault creations, unlocks, updates, and revocations will appear here."
                                    ActivityFilter.Receipts ->
                                        "Outbound model and image requests will appear here."
                                },
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(start = 16.dp, top = 4.dp, end = 16.dp, bottom = 28.dp),
                    ) {
                        items(filteredItems.value, key = { it.id }) { item ->
                            ActivityRowCard(
                                item = item,
                                formattedTime =
                                    ActivityFormatter.formatTime(
                                        timestampMillis = item.timestampMillis,
                                        nowMillis = clock(),
                                        zone = zone(),
                                    ),
                                onOpenReceipt = {
                                    val runId = item.runId
                                    if (runId != null) openReceipt(item.agentId, runId)
                                },
                            )
                        }
                    }
                }
            }
        }

        StatusBarGlass(Modifier.align(Alignment.TopCenter))

        GlassActionPill(
            symbol = Symbols.Rounded.ArrowBack,
            contentDescription = "Back",
            title = title.value,
            onClick = onBack,
            modifier =
                Modifier.align(Alignment.TopStart)
                    .statusBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
        )

        PrivacyReceiptSheet(
            receipts = activeReceipts,
            loading = loadingReceipts,
            state = receiptSheet,
            onDismiss = { receiptSheet.hide() },
        )
    }
}

@Ui
private fun ActivityRowCard(
    @Once item: ActivityItem,
    formattedTime: String,
    @Once onOpenReceipt: () -> Unit,
) {
    val icon by {
        when {
            item.category == ActivityCategory.Vault && item.tone == ActivityTone.Warning ->
                Symbols.Rounded.GppMaybe
            item.category == ActivityCategory.Vault -> Symbols.Rounded.Lock
            item.category == ActivityCategory.Receipt -> Symbols.Rounded.ReceiptLong
            item.category == ActivityCategory.Action && item.tone == ActivityTone.Error ->
                Symbols.Rounded.Cancel
            item.category == ActivityCategory.Action -> Symbols.Rounded.Build
            item.tone == ActivityTone.Positive -> Symbols.Rounded.CheckCircle
            item.tone == ActivityTone.Warning -> Symbols.Rounded.GppMaybe
            else -> Symbols.Rounded.Shield
        }
    }
    val tint by {
        when (item.tone) {
            ActivityTone.Positive -> Lens.colors.green
            ActivityTone.Warning -> Lens.colors.orange
            ActivityTone.Error -> Lens.colors.destructive
            ActivityTone.Neutral -> Lens.colors.mutedForeground
        }
    }
    Box(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
        Row(
            Modifier.fillMaxWidth()
                .background(Lens.colors.card, ActivityRowShape)
                .border(1.dp, Lens.colors.border, ActivityRowShape)
                // A row from a run opens that run's privacy receipt.
                .then(if (item.runId != null) Modifier.clickable(onClick = onOpenReceipt) else Modifier)
                .padding(horizontal = 14.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                symbol = icon,
                size = 20.dp,
                tint = tint,
                contentDescription = null,
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = item.description,
                    style = Lens.typography.body,
                    color = Lens.colors.foreground,
                )
                Text(
                    text = "${item.ravenName} · $formattedTime",
                    style = Lens.typography.footnote,
                    color = Lens.colors.mutedForeground,
                )
            }
        }
    }
}
