package crow.showcase.model

import crow.lens.LensColors
import crow.signals.Context
import crow.signals.Signal
import crow.signals.contextOf
import crow.signals.signal
import crow.store.InMemoryStoreBackend
import crow.store.ReactiveStore
import crow.store.StoreBackend
import crow.store.StoreCodec
import crow.store.StoreKey

/** Controls whether live network demos use real HTTPS or deterministic offline mocks. */
internal enum class DataSourceMode(val label: String) {
    LiveNetwork("Live HTTPS"),
    LocalMock("Offline Mock"),
}

internal data class AccentPreset(val name: String, val color: Int)

internal val AccentPresets: List<AccentPreset> =
    listOf(
        AccentPreset("Zinc", LensColors.Zinc),
        AccentPreset("Blue", LensColors.Blue),
        AccentPreset("Indigo", LensColors.Indigo),
        AccentPreset("Purple", LensColors.Purple),
        AccentPreset("Pink", LensColors.Pink),
        AccentPreset("Teal", LensColors.Teal),
        AccentPreset("Mint", LensColors.Mint),
        AccentPreset("Amber", 0xFFF97316.toInt()),
    )

internal class ShowcaseStore(
    backend: StoreBackend = InMemoryStoreBackend(),
    defaultDataMode: DataSourceMode = DataSourceMode.LiveNetwork,
) : AutoCloseable {
    val reactiveStore: ReactiveStore = ReactiveStore(backend)

    private val noteCodec =
        object : StoreCodec<String> {
            override fun encode(value: String): String = value

            override fun decode(raw: String): String = raw
        }

    val walNoteKey: StoreKey<String> =
        StoreKey("showcase.wal.note", "Zero-recomp 120 Hz Android UI", noteCodec)

    val darkTheme: Signal<Boolean> = signal(true)
    val accentColor: Signal<Int> = signal(LensColors.Blue)
    val selectedTab: Signal<Int> = signal(0) // 0=Explore, 1=3D Stack, 2=Glass, 3=Design
    val dataSourceMode: Signal<DataSourceMode> = signal(defaultDataMode)
    val walNote: Signal<String> = signal(reactiveStore.get(walNoteKey))
    val walWrites: Signal<Int> = signal(0)

    fun saveWalNote(text: String) {
        walNote.value = text
        reactiveStore.set(walNoteKey, text)
        walWrites.value = walWrites.peek() + 1
    }

    override fun close() {
        reactiveStore.close()
    }
}

internal val LocalShowcaseStore: Context<ShowcaseStore> = contextOf(ShowcaseStore())

internal fun parseStudioDeepLink(uri: String?): String? {
    if (uri.isNullOrBlank()) return null
    val trimmed = uri.trim()
    val prefix = "crow://showcase/"
    if (!trimmed.startsWith(prefix)) return null
    return trimmed
        .removePrefix(prefix)
        .substringBefore('?')
        .substringBefore('#')
        .trim('/')
        .lowercase()
}
