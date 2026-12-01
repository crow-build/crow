package crow.showcase.studios

import crow.inject.App
import crow.inject.AppGraph
import crow.inject.Inject
import crow.inject.InjectHost
import crow.inject.KeyedScope
import crow.inject.ScopeHost
import crow.inject.ScopeKey
import crow.inject.Scoped
import crow.inject.StateHolder
import crow.inject.createGraph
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
import crow.runtime.Once
import crow.runtime.Ui
import crow.runtime.rememberPermissionState
import crow.schema.FormState
import crow.schema.Schemas
import crow.showcase.model.DataSourceMode
import crow.showcase.model.LocalShowcaseStore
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
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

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

/** Reactive lifecycle counters injected into [DataStudioGraph] to observe [LiveScopedService]. */
class StudioScopeCounters {
    val created = signal(0)
    val closed = signal(0)
}

/** Keyed scope for the live DI demo in [DataDeviceStudio]. */
@KeyedScope(parent = App::class) object StudioScope

/** Supplies the scope key for [StudioScope]. */
@ScopeKey(StudioScope::class) fun studioScopeKey(): Int = 0

/** Scoped state holder created when [ScopeHost] mounts and cleared automatically on unmount. */
@Inject
@Scoped(StudioScope::class)
class LiveScopedService(private val counters: StudioScopeCounters) : StateHolder() {
    val id: Int = (counters.created.peek() + 1).also { counters.created.value = it }

    override fun onCleared() {
        counters.closed.value = counters.closed.peek() + 1
    }
}

/** Compiler-generated DI graph powering the live `crow-inject` scope demo in [DataDeviceStudio]. */
@AppGraph(inputs = [StudioScopeCounters::class]) interface DataStudioGraph

/** Full-bleed **Live Weather (crow-query), WAL Store, State/Form, DI Scope & Haptics Studio**. */
@Ui
internal fun DataDeviceStudio(@Once onBack: () -> Unit) {
    val store = LocalShowcaseStore.current
    val haptics = hapticFeedback()
    val online = isNetworkConnected()
    val cameraPerm = rememberPermissionState("android.permission.CAMERA")

    // Live Open-Meteo Weather (dual-mode: Live HTTPS or Offline Mock)
    val tempDisplay = signal("21.4°C")
    val weatherNote = signal("Tap refresh to fetch Open-Meteo HTTPS")
    val fetching = signal(false)

    fun fetchWeather() {
        val mode = store.dataSourceMode.peek()
        haptics.perform(HapticType.Light)
        if (mode == DataSourceMode.LocalMock) {
            tempDisplay.value = "21.4°C"
            weatherNote.value = "Offline Mock · San Francisco · Instant 0 ms"
            return
        }
        fetching.value = true
        weatherNote.value = "Fetching api.open-meteo.com..."
        thread(isDaemon = true, name = "crow-weather") {
            val res = runCatching {
                val conn =
                    URL(
                            "https://api.open-meteo.com/v1/forecast?latitude=37.77&longitude=-122.42&current=temperature_2m,wind_speed_10m"
                        )
                        .openConnection() as HttpURLConnection
                conn.connectTimeout = 4500
                conn.readTimeout = 4500
                try {
                    val code = conn.responseCode
                    val body = conn.inputStream.bufferedReader().readText()
                    val t =
                        Regex("\"temperature_2m\":([0-9.-]+)").find(body)?.groupValues?.get(1)
                            ?: "?"
                    val w =
                        Regex("\"wind_speed_10m\":([0-9.-]+)").find(body)?.groupValues?.get(1)
                            ?: "?"
                    "${t}°C" to "Live HTTP $code · SF · Wind ${w} km/h"
                } finally {
                    conn.disconnect()
                }
            }
                .getOrElse { "--°C" to "Offline (${it.javaClass.simpleName})" }
            tempDisplay.value = res.first
            weatherNote.value = res.second
            fetching.value = false
        }
    }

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

    // Scoped DI service (compiler-generated @AppGraph + @KeyedScope + StateHolder)
    val scopeOpen = signal(true)
    val scopeCounters = StudioScopeCounters()
    val graph = createGraph<DataStudioGraph>(scopeCounters)

    onCleanup {
        fsm.dispose()
        form.dispose()
        graph.close()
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
                // 1. Live Weather Card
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
                                .clickable { fetchWeather() },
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
                    Text(
                        tempDisplay.value,
                        style = TextStyle(fontSizeSp = 44f, fontWeight = FontWeight.Bold),
                        color = 0xFFFFFFFF.toInt(),
                    )
                    Text(
                        if (fetching.value) "Loading..." else weatherNote.value,
                        style = Lens.typography.caption1,
                        color = 0xE6FFFFFF.toInt(),
                    )
                }

                SegmentedControl(
                    options = DataSourceMode.entries.map { it.label },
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
                            value = handleField.value,
                            placeholder = "Handle (min 3 chars)",
                            modifier = Modifier.fillMaxWidth(),
                        )
                        if (handleField.error.value != null) {
                            Text(
                                handleField.error.value.orEmpty(),
                                style = Lens.typography.caption2,
                                color = Lens.colors.red,
                            )
                        }
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Button(
                                onClick = {
                                    haptics.perform(HapticType.Success)
                                    undo.record("Inc")
                                    counter.value = counter.peek() + 1
                                    store.saveWalNote(
                                        "${handleField.value.peek()} #${counter.peek()}"
                                    )
                                    fsm.send(SyncEvent.Begin)
                                    fsm.send(SyncEvent.Finish)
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

                // 3. Tactile Haptics Pad + Permissions + DI Scope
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

                        InjectHost(graph) {
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        "crow-inject ScopeHost",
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
                            if (scopeOpen.value) {
                                ScopeHost(StudioScope::class) {
                                    val svc = inject<LiveScopedService>()
                                    Badge(
                                        "Active LiveScopedService #${svc.id}",
                                        variant = BadgeVariant.Secondary,
                                    )
                                }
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
