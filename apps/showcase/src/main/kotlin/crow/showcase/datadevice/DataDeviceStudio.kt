package crow.showcase.datadevice

import crow.inject.ScopeHost
import crow.inject.inject
import crow.lens.Badge
import crow.lens.BadgeVariant
import crow.lens.Button
import crow.lens.ButtonSize
import crow.lens.ButtonVariant
import crow.lens.Card
import crow.lens.Input
import crow.lens.Lens
import crow.lens.LensGlass
import crow.lens.SegmentedControl
import crow.lens.Switch
import crow.runtime.Errored
import crow.runtime.Loading
import crow.runtime.Once
import crow.runtime.TextState
import crow.runtime.Ui
import crow.runtime.rememberPermissionState
import crow.schema.FormState
import crow.schema.Schemas
import crow.showcase.chrome.FloatingGlassBackPill
import crow.showcase.data.DataSourceMode
import crow.showcase.data.LiveScopedService
import crow.showcase.data.ShowcaseStore
import crow.showcase.data.StudioScope
import crow.showcase.data.StudioScopeCounters
import crow.showcase.data.WeatherQuery
import crow.showcase.data.WeatherQueryKey
import crow.showcase.data.WeatherRepository
import crow.signals.effect
import crow.signals.onCleanup
import crow.signals.signal
import crow.state.StateMachine
import crow.state.UndoHistory
import crow.state.stateMachine
import crow.symbols.Symbols
import crow.symbols.rounded.Cloud
import crow.symbols.rounded.Refresh
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Brush
import crow.ui.CircleShape
import crow.ui.Column
import crow.ui.FlowRow
import crow.ui.FontWeight
import crow.ui.HapticType
import crow.ui.Icon
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.Spacer
import crow.ui.Text
import crow.ui.TextStyle
import crow.ui.VerticalScroll
import crow.ui.align
import crow.ui.background
import crow.ui.clickable
import crow.ui.clip
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.glass
import crow.ui.hapticFeedback
import crow.ui.height
import crow.ui.isNetworkConnected
import crow.ui.navigationBarsPadding
import crow.ui.padding
import crow.ui.semantics
import crow.ui.size
import crow.ui.statusBarsPadding
import crow.ui.weight

private sealed interface SyncState {
    data object Idle : SyncState

    data object Syncing : SyncState

    data object Synced : SyncState
}

private sealed interface SyncEvent {
    data object Begin : SyncEvent

    data object Finish : SyncEvent

    data object Reset : SyncEvent
}

/**
 * Full-bleed **Live Weather (`crow-query`), WAL Store, State/Form, DI Scope & Haptics Studio**.
 *
 * Uses the root `@AppGraph` via `inject<>()` (never `createGraph` inside `@Ui`), runs weather
 * fetches through [WeatherQuery] under [Loading]/[Errored] boundaries, validates edits through
 * `FormState.submit`, and demonstrates `ScopeHost(StudioScope::class)` with a live rotatable key.
 */
@Ui
internal fun DataDeviceStudio(@Once onBack: () -> Unit) {
    val store = inject<ShowcaseStore>()
    val weatherRepo = inject<WeatherRepository>()
    val scopeCounters = inject<StudioScopeCounters>()
    val haptics = hapticFeedback()
    val online = isNetworkConnected()
    val cameraPerm = rememberPermissionState("android.permission.CAMERA")

    // Live Open-Meteo Weather via crow-query (cache + dedupe + cancellation on unmount)
    val weather = WeatherQuery { WeatherQueryKey(weatherRepo, store.dataSourceMode.value) }

    // UndoHistory + StateMachine + FormState + WAL
    val counter = signal(1)
    val undo =
        UndoHistory(capacity = 20, snapshot = { counter.peek() }, restore = { counter.value = it })
    val fsm: StateMachine<SyncState, SyncEvent> =
        stateMachine(SyncState.Idle) {
            state<SyncState.Idle> { on<SyncEvent.Begin> { transitionTo(SyncState.Syncing) } }
            state<SyncState.Syncing> {
                on<SyncEvent.Finish> { transitionTo(SyncState.Synced) }
                on<SyncEvent.Reset> { transitionTo(SyncState.Idle) }
            }
            state<SyncState.Synced> { on<SyncEvent.Reset> { transitionTo(SyncState.Idle) } }
        }
    val form = FormState()
    val handleField = form.field("handle", "crow", Schemas.string().min(3, "Min 3 characters"))
    val handleText = TextState(handleField.value.peek())
    effect({ handleText.text }) { next, prev ->
        if (prev != null && next != handleField.value.peek()) {
            handleField.setValue(next)
        }
    }

    val scopeOpen = signal(true)

    onCleanup {
        fsm.dispose()
        form.dispose()
    }

    Box(Modifier.fillMaxSize().background(Lens.colors.background)) {
        VerticalScroll(Modifier.fillMaxSize()) {
            Column(
                Modifier.fillMaxWidth()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .padding(top = 68.dp, start = 16.dp, end = 16.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                // 1. Live Weather Card powered by crow-query
                val wShape = RoundedCornerShape(24.dp)
                Column(
                    Modifier.fillMaxWidth()
                        .background(
                            Brush.linearGradient(
                                listOf(0xFF0C4A6E.toInt(), 0xFF0284C7.toInt(), 0xFF38BDF8.toInt())
                            ),
                            wShape,
                        )
                        .clip(wShape)
                        .padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Symbols.Rounded.Cloud, size = 24.dp, tint = 0xFFFFFFFF.toInt())
                            Text(
                                "San Francisco",
                                style = Lens.typography.headline,
                                color = 0xFFFFFFFF.toInt(),
                            )
                        }
                        Box(
                            Modifier.size(38.dp)
                                .glass(style = { LensGlass.Control }, shape = CircleShape)
                                .clickable {
                                    haptics.perform(HapticType.Light)
                                    weather.reload()
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                Symbols.Rounded.Refresh,
                                size = 18.dp,
                                tint = 0xFFFFFFFF.toInt(),
                                contentDescription = "Refresh weather",
                            )
                        }
                    }
                    Errored(
                        fallback = { err, retry ->
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    "--°C",
                                    style = TextStyle(fontSizeSp = 44f, fontWeight = FontWeight.Bold),
                                    color = 0xFFFFFFFF.toInt(),
                                )
                                Text(
                                    "Offline (${err.javaClass.simpleName})",
                                    style = Lens.typography.caption1,
                                    color = 0xE6FFFFFF.toInt(),
                                )
                                Button(
                                    onClick = { retry() },
                                    variant = ButtonVariant.Secondary,
                                    size = ButtonSize.Sm,
                                ) {
                                    Text("Retry")
                                }
                            }
                        }
                    ) {
                        Loading(
                            fallback = {
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(
                                        "…",
                                        style = TextStyle(fontSizeSp = 44f, fontWeight = FontWeight.Bold),
                                        color = 0xFFFFFFFF.toInt(),
                                    )
                                    Text(
                                        "Fetching weather via crow-query...",
                                        style = Lens.typography.caption1,
                                        color = 0xE6FFFFFF.toInt(),
                                    )
                                }
                            }
                        ) {
                            Text(
                                weather.value.temperatureC,
                                style = TextStyle(fontSizeSp = 44f, fontWeight = FontWeight.Bold),
                                color = 0xFFFFFFFF.toInt(),
                            )
                            Text(
                                if (weather.isFetching) "Refreshing..." else weather.value.summary,
                                style = Lens.typography.caption1,
                                color = 0xE6FFFFFF.toInt(),
                            )
                        }
                    }
                }

                SegmentedControl(
                    items = DataSourceMode.entries.map { it.label },
                    selected = DataSourceMode.entries.indexOf(store.dataSourceMode.value),
                    onSelect = { store.dataSourceMode.value = DataSourceMode.entries[it] },
                )

                // 2. WAL Persistence + Undo + StateMachine + Schema Form
                Card(Modifier.fillMaxWidth()) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("WAL Store & State", style = Lens.typography.headline)
                            Badge(
                                "FSM: ${fsm.value::class.simpleName}",
                                variant = BadgeVariant.Secondary,
                            )
                        }
                        Text(
                            "Persisted: ${store.walNote.value}",
                            style = Lens.typography.caption1,
                            color = Lens.colors.accent,
                        )
                        Input(
                            state = handleText,
                            placeholder = "Handle (min 3 chars)",
                            error = handleField.error.value,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Button(
                                onClick = {
                                    val submitted =
                                        form.submit {
                                            haptics.perform(HapticType.Success)
                                            undo.record("Inc")
                                            counter.value = counter.peek() + 1
                                            store.saveWalNote(
                                                "${handleField.value.peek()} #${counter.peek()}"
                                            )
                                            fsm.send(SyncEvent.Begin)
                                            fsm.send(SyncEvent.Finish)
                                        }
                                    if (!submitted) {
                                        haptics.perform(HapticType.Error)
                                    }
                                },
                                size = ButtonSize.Sm,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("Commit WAL (#${counter.value})")
                            }
                            Button(
                                onClick = { undo.undo() },
                                variant = ButtonVariant.Outline,
                                size = ButtonSize.Sm,
                                enabled = undo.canUndo.value,
                            ) {
                                Text("Undo")
                            }
                            Button(
                                onClick = { undo.redo() },
                                variant = ButtonVariant.Outline,
                                size = ButtonSize.Sm,
                                enabled = undo.canRedo.value,
                            ) {
                                Text("Redo")
                            }
                        }
                    }
                }

                // 3. Tactile Haptics Pad + Permissions + Keyed DI Scope under Root @AppGraph
                Card(Modifier.fillMaxWidth()) {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                "Native Haptics Pad",
                                style = Lens.typography.headline,
                                modifier = Modifier.semantics { heading() },
                            )
                            Badge(
                                if (online.value) "Online" else "Offline",
                                variant = BadgeVariant.Outline,
                            )
                        }
                        FlowRow(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            for (type in HapticType.entries) {
                                Button(
                                    onClick = { haptics.perform(type) },
                                    variant = ButtonVariant.Secondary,
                                    size = ButtonSize.Sm,
                                ) {
                                    Text(type.name)
                                }
                            }
                        }

                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                "Camera: ${cameraPerm.status.value}",
                                style = Lens.typography.caption1,
                                color = Lens.colors.mutedForeground,
                            )
                            Button(
                                onClick = { cameraPerm.request() },
                                variant = ButtonVariant.Outline,
                                size = ButtonSize.Sm,
                            ) {
                                Text("Request Permission")
                            }
                        }

                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    "crow-inject ScopeHost (key=${scopeCounters.scopeKey.value})",
                                    style = Lens.typography.subheadline,
                                )
                                Text(
                                    "created=${scopeCounters.created.value} · auto-closed=${scopeCounters.closed.value}",
                                    style = Lens.typography.caption1,
                                    color = Lens.colors.mutedForeground,
                                )
                            }
                            Switch(
                                checked = scopeOpen.value,
                                onCheckedChange = { scopeOpen.value = it },
                                modifier =
                                    Modifier.semantics {
                                        contentDescription = "Toggle StudioScope"
                                    },
                            )
                        }
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (scopeOpen.value) {
                                ScopeHost(StudioScope::class) {
                                    val svc = inject<LiveScopedService>()
                                    Badge(
                                        "Active LiveScopedService #${svc.id} (key=${svc.key})",
                                        variant = BadgeVariant.Secondary,
                                    )
                                }
                            }
                            Button(
                                onClick = { scopeCounters.rotateKey() },
                                variant = ButtonVariant.Outline,
                                size = ButtonSize.Sm,
                                enabled = scopeOpen.value,
                            ) {
                                Text("Rotate Scope Key")
                            }
                        }
                    }
                }

                Spacer(Modifier.height(24.dp))
            }
        }

        FloatingGlassBackPill(
            title = "Live Data & Device",
            onBack = onBack,
            modifier =
                Modifier.align(Alignment.TopStart)
                    .statusBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
        )
    }
}
