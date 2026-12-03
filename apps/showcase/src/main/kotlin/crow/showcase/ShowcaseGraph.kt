package crow.showcase

import crow.inject.App
import crow.inject.AppGraph
import crow.inject.Provides
import crow.inject.createGraph
import crow.query.QueryClient
import crow.runtime.CrowApplication
import crow.runtime.ProcessHost
import crow.showcase.data.DataSourceMode
import crow.showcase.data.MockWeatherRepository
import crow.showcase.data.OpenMeteoWeatherRepository
import crow.showcase.data.ShowcaseStore
import crow.showcase.data.StudioScopeCounters
import crow.showcase.data.SwitchingWeatherRepository
import crow.showcase.data.WeatherRepository
import crow.signals.effect
import crow.signals.onCleanup
import crow.signals.runWithOwner
import crow.store.InMemoryStoreBackend
import crow.store.ReactiveStore
import crow.store.openFileStore
import java.io.File

/**
 * Process-scoped root DI graph for Crow Showcase (`APP-STRUCTURE.md` §3, §7).
 *
 * Tests and previews build the same graph with fakes:
 * `createGraph<ShowcaseGraph>(TestProcessHost()) { replace<WeatherRepository>(MockWeatherRepository()) }`.
 */
@AppGraph(inputs = [ProcessHost::class])
public interface ShowcaseGraph {
    public val reactiveStore: ReactiveStore
    public val store: ShowcaseStore
    public val queryClient: QueryClient
    public val weatherRepository: WeatherRepository
    public val scopeCounters: StudioScopeCounters
}

/**
 * Builds [ShowcaseGraph] once per OS process so theme, accent, tab, WAL state, and query cache
 * survive Activity recreation. Flushes async WAL writes when backgrounded and revalidates stale
 * queries on foreground return.
 */
@CrowApplication
public fun createShowcaseGraph(process: ProcessHost): ShowcaseGraph {
    val graph = createGraph<ShowcaseGraph>(process)
    runWithOwner(process.owner) {
        effect({ process.isForeground.value }) { foreground, previous ->
            if (!foreground && previous == true) graph.reactiveStore.flushDisk()
            if (foreground && previous == false) graph.queryClient.onForeground()
        }
        onCleanup {
            graph.queryClient.close()
            graph.close()
        }
    }
    return graph
}

@Provides(App::class)
public fun showcaseReactiveStore(process: ProcessHost): ReactiveStore {
    val dir = process.dataDir
    return if (dir != null) {
        openFileStore(File(dir, "showcase.wal"), schemaVersion = 1)
    } else {
        ReactiveStore(InMemoryStoreBackend())
    }
}

@Provides(App::class)
public fun showcaseStore(reactiveStore: ReactiveStore): ShowcaseStore =
    ShowcaseStore(reactiveStore = reactiveStore, defaultDataMode = DataSourceMode.LiveNetwork)

@Provides(App::class)
public fun showcaseQueryClient(): QueryClient = QueryClient()

@Provides(App::class)
public fun showcaseWeatherRepository(store: ShowcaseStore): WeatherRepository =
    SwitchingWeatherRepository(
        live = OpenMeteoWeatherRepository(),
        mock = MockWeatherRepository(),
        mode = { store.dataSourceMode.peek() },
    )

@Provides(App::class)
public fun studioScopeCounters(): StudioScopeCounters = StudioScopeCounters()
