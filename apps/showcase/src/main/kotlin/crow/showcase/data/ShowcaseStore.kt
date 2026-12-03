package crow.showcase.data

import crow.signals.Signal
import crow.signals.signal
import crow.store.ReactiveStore
import crow.store.StoreKey
import crow.store.StoreKeys

/** Controls whether live network demos use real HTTPS or deterministic offline mocks. */
public enum class DataSourceMode(public val label: String) {
    LiveNetwork("Live HTTPS"),
    LocalMock("Offline Mock"),
}

/** Named ARGB accent swatch shown on the Design tab (plain color tokens — no design-system imports). */
public data class AccentPreset(public val name: String, public val color: Int)

/** Default showcase accent color (blue). */
public const val DefaultAccentColor: Int = 0xFF2563EB.toInt()

/** Plain ARGB accent presets available in the Design studio. */
public val AccentPresets: List<AccentPreset> =
    listOf(
        AccentPreset("Zinc", 0xFF18181B.toInt()),
        AccentPreset("Blue", DefaultAccentColor),
        AccentPreset("Indigo", 0xFF4F46E5.toInt()),
        AccentPreset("Purple", 0xFF7C3AED.toInt()),
        AccentPreset("Pink", 0xFFE11D48.toInt()),
        AccentPreset("Teal", 0xFF0D9488.toInt()),
        AccentPreset("Mint", 0xFF10B981.toInt()),
        AccentPreset("Amber", 0xFFF97316.toInt()),
    )

/**
 * Process-scoped showcase state backed by [ReactiveStore].
 *
 * Uses [StoreKeys.string] + [ReactiveStore.state] directly so the persisted WAL note is a single
 * source of truth with zero hand-synced mirror signals (`APP-STRUCTURE.md` §4).
 */
public class ShowcaseStore(
    public val reactiveStore: ReactiveStore,
    defaultDataMode: DataSourceMode = DataSourceMode.LiveNetwork,
) {
    public val walNoteKey: StoreKey<String> =
        StoreKeys.string("showcase.wal.note", "Zero-recomp 120 Hz Android UI")

    public val darkTheme: Signal<Boolean> = signal(true)
    public val accentColor: Signal<Int> = signal(DefaultAccentColor)
    public val selectedTab: Signal<Int> = signal(0) // 0=Explore, 1=3D Stack, 2=Glass, 3=Design
    public val dataSourceMode: Signal<DataSourceMode> = signal(defaultDataMode)
    public val walNote: Signal<String> = reactiveStore.state(walNoteKey)
    public val walWrites: Signal<Int> = signal(0)

    /** Persists [text] straight to the WAL-backed [walNote] signal and bumps [walWrites]. */
    public fun saveWalNote(text: String) {
        walNote.value = text
        walWrites.value = walWrites.peek() + 1
    }
}

/** Parses `crow://showcase/<target>` deep links into normalized studio target names. */
public fun parseStudioDeepLink(uri: String?): String? {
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
