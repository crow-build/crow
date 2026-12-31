package crow.raven.data

import crow.agent.NotificationLevel
import crow.agent.OutboxPolicy
import crow.agent.QuietHours
import crow.agent.ScopeMode
import crow.agent.SensitiveFilterMode
import crow.signals.Signal
import crow.store.ReactiveStore
import crow.store.StoreCodec
import crow.store.StoreCodecs
import crow.store.StoreKeys
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/**
 * Chat's non-secret settings, each a persisted signal: write one and it is saved.
 *
 * Key names are kept from earlier builds so saved choices carry over (model and effort use new keys
 * on purpose: the Anthropic-era choices should not).
 */
public class ChatSettings(
    store: ReactiveStore,
    defaultBackend: BackendMode = BackendMode.OpenRouter,
) {
    /**
     * The OpenRouter model id every reply uses, any model from the picker. Starts from the choice
     * earlier builds kept as one of the suggested models.
     */
    public val modelId: Signal<String> =
        store.state(
            StoreKeys.string(
                "settings.chatModelId",
                store
                    .state(
                        StoreKeys.enum(
                            "settings.openRouterModel",
                            ChatModelOption.entries,
                            ChatModelOption.Default,
                        )
                    )
                    .peek()
                    .id,
            )
        )
    public val imageModel: Signal<ImageModelOption> =
        store.state(
            StoreKeys.enum(
                "settings.imageModel",
                ImageModelOption.entries,
                ImageModelOption.Default,
            )
        )
    public val effort: Signal<ChatEffort> =
        store.state(
            StoreKeys.enum("settings.reasoningEffort", ChatEffort.entries, ChatEffort.Default)
        )
    public val accent: Signal<ChatAccent> =
        store.state(StoreKeys.enum("settings.accent", ChatAccent.entries, ChatAccent.Raven))
    public val glass: Signal<GlassLook> =
        store.state(StoreKeys.enum("settings.glass", GlassLook.entries, GlassLook.Liquid))
    public val theme: Signal<ThemeMode> =
        store.state(StoreKeys.enum("settings.theme", ThemeMode.entries, ThemeMode.System))
    public val backend: Signal<BackendMode> =
        store.state(StoreKeys.enum("settings.backend", BackendMode.entries, defaultBackend))

    /** What the composer's mic uses ([DictationEngine.OnDevice] by default: no key needed). */
    public val dictationEngine: Signal<DictationEngine> =
        store.state(
            StoreKeys.enum(
                "settings.dictationEngine",
                DictationEngine.entries,
                DictationEngine.OnDevice,
            )
        )

    /**
     * App-wide default proactive notification level per raven (`RAVEN-R6.md` §5): Muted (0),
     * Quiet (2), Balanced (6, default), or Chatty (20) alerts per 24 hours.
     */
    public val notificationLevel: Signal<NotificationLevel> =
        store.state(
            StoreKeys.enum(
                "settings.notificationLevel",
                NotificationLevel.entries,
                NotificationLevel.Balanced,
            )
        )

    /** Whether app-wide quiet hours hold proactive alerts (off by default; Android DND covers most phones). */
    public val quietHoursEnabled: Signal<Boolean> =
        store.state(StoreKeys.boolean("settings.quietHoursEnabled", false))

    /** App-wide quiet hours start as minutes after local midnight (default 22:00). */
    public val quietHoursStartMinute: Signal<Int> =
        store.state(StoreKeys.int("settings.quietHoursStartMinute", DEFAULT_QUIET_START_MINUTE))

    /** App-wide quiet hours end as minutes after local midnight (default 07:00). */
    public val quietHoursEndMinute: Signal<Int> =
        store.state(StoreKeys.int("settings.quietHoursEndMinute", DEFAULT_QUIET_END_MINUTE))

    /** Per-raven notification level and quiet-hours overrides keyed by raven id. */
    public val ravenNotifications: Signal<Map<String, RavenNotificationOverride>> =
        store.state(
            StoreKeys.custom(
                "settings.ravenNotifications",
                emptyMap(),
                RavenNotificationOverridesCodec,
            )
        )

    /** Whether Raven has already requested `POST_NOTIFICATIONS` on a raven's first foreground run. */
    public val notificationPermissionPrompted: Signal<Boolean> =
        store.state(StoreKeys.boolean("settings.notificationPermissionPrompted", false))

    /**
     * Default capability scope policy for newly created ravens (`RAVEN-R7.md` §2):
     * [ScopeMode.Simple] (default, starts from role templates) or [ScopeMode.Strict] (every active
     * capability starts at [crow.agent.CapabilityGrantState.Ask]). Existing ravens keep their
     * scopes when this setting changes.
     */
    public val scopeMode: Signal<ScopeMode> =
        store.state(StoreKeys.enum("settings.scopeMode", ScopeMode.entries, ScopeMode.Simple))

    /**
     * Whether 2FA codes, money amounts, card numbers and credentials in outside text (web pages,
     * tool results, events from other apps) are replaced before a model sees them (`RAVEN-R8.md`
     * §2.1). On by default; the person can turn it off to let a raven read such values.
     */
    public val hideSensitive: Signal<Boolean> =
        store.state(StoreKeys.boolean("settings.hideSensitive", true))

    /**
     * Whether invoking Raven as Android's digital assistant attaches visible screen text from the
     * foreground app as a dismissible composer chip (`RAVEN-R8.md` §4.3, decision 10C).
     *
     * Ships **off by default**: while `false`, `ProcessHost.assistant.screenTextEnabled` stays
     * `false`, Android is told not to collect `AssistStructure`, and no screen chip is ever shown.
     */
    public val includeScreenText: Signal<Boolean> =
        store.state(StoreKeys.boolean("settings.includeScreenText", false))

    /** The runner's filter mode for [hideSensitive]. Untracked, so runners may call it from IO. */
    public fun sensitiveFilterMode(): SensitiveFilterMode =
        if (hideSensitive.peek()) SensitiveFilterMode.ExternalOnly else SensitiveFilterMode.Off

    /** Effective app-wide quiet hours, or `null` when disabled or empty. Untracked. */
    public fun defaultQuietHours(): QuietHours? =
        if (!quietHoursEnabled.peek()) null
        else validQuietHours(quietHoursStartMinute.peek(), quietHoursEndMinute.peek())

    /** Stored override for [ravenId], or an empty default-following override if none. Untracked. */
    public fun ravenNotificationOverride(ravenId: String): RavenNotificationOverride =
        ravenNotifications.peek()[ravenId] ?: RavenNotificationOverride()

    /** Persists [override] for [ravenId], removing the entry when it follows Settings on all fields. */
    public fun setRavenNotificationOverride(ravenId: String, override: RavenNotificationOverride) {
        val current = ravenNotifications.peek()
        if (override.isDefault) {
            if (ravenId in current) ravenNotifications.value = current - ravenId
        } else if (current[ravenId] != override) {
            ravenNotifications.value = current + (ravenId to override)
        }
    }

    /** Clears any stored notification override for deleted raven [ravenId]. */
    public fun clearRavenNotificationOverride(ravenId: String) {
        val current = ravenNotifications.peek()
        if (ravenId in current) ravenNotifications.value = current - ravenId
    }
}

/** Default quiet hours start: 22:00 (minutes after local midnight). */
public const val DEFAULT_QUIET_START_MINUTE: Int = 22 * 60

/** Default quiet hours end: 07:00 (minutes after local midnight). */
public const val DEFAULT_QUIET_END_MINUTE: Int = 7 * 60

/**
 * Per-raven overrides for notification pacing and quiet hours (`RAVEN-R6.md` §5).
 *
 * A `null` field inherits the app-wide setting from [ChatSettings].
 */
public data class RavenNotificationOverride(
    /** Per-raven [NotificationLevel], or `null` to follow Settings. */
    public val level: NotificationLevel? = null,
    /**
     * `true` to use this raven's own quiet hours, `false` to disable quiet hours even when
     * Settings enables them, or `null` to follow Settings.
     */
    public val quietHoursEnabled: Boolean? = null,
    /** Start minute after local midnight used when [quietHoursEnabled] is `true`. */
    public val quietHoursStartMinute: Int = DEFAULT_QUIET_START_MINUTE,
    /** End minute after local midnight used when [quietHoursEnabled] is `true`. */
    public val quietHoursEndMinute: Int = DEFAULT_QUIET_END_MINUTE,
) {
    /** `true` when every field follows the app-wide Settings default. */
    public val isDefault: Boolean
        get() = level == null && quietHoursEnabled == null
}

/** Normalizes [startMinute] and [endMinute] into a valid [QuietHours], or `null` if equal. */
public fun validQuietHours(startMinute: Int, endMinute: Int): QuietHours? {
    val start = normalizeMinuteOfDay(startMinute)
    val end = normalizeMinuteOfDay(endMinute)
    return if (start == end) null else QuietHours(start, end)
}

/** Wraps [minute] into `0 until 1440`. */
public fun normalizeMinuteOfDay(minute: Int): Int = ((minute % 1440) + 1440) % 1440

/** Formats [minute] after local midnight in [locale]'s own clock (12- or 24-hour). */
public fun formatMinuteOfDay(minute: Int, locale: Locale = Locale.getDefault()): String {
    val normalized = normalizeMinuteOfDay(minute)
    return DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT)
        .withLocale(locale)
        .format(LocalTime.of(normalized / 60, normalized % 60))
}

/** Computes the effective [OutboxPolicy] from app defaults and an optional per-raven [override]. */
public fun resolveOutboxPolicy(
    defaultLevel: NotificationLevel,
    defaultQuietHours: QuietHours?,
    override: RavenNotificationOverride?,
    minIntervalMillis: Long = OutboxPolicy.DEFAULT_MIN_INTERVAL_MILLIS,
): OutboxPolicy {
    val level = override?.level ?: defaultLevel
    val quiet =
        when (override?.quietHoursEnabled) {
            null -> defaultQuietHours
            false -> null
            true -> validQuietHours(override.quietHoursStartMinute, override.quietHoursEndMinute)
        }
    return OutboxPolicy(
        level = level,
        quietHours = quiet,
        minIntervalMillis = minIntervalMillis,
    )
}

internal object RavenNotificationOverridesCodec : StoreCodec<Map<String, RavenNotificationOverride>> {
    override fun encode(value: Map<String, RavenNotificationOverride>): String {
        if (value.isEmpty()) return ""
        val entries =
            value.entries.sortedBy { it.key }.map { (id, o) ->
                StoreCodecs.packFields(
                    listOf(
                        id,
                        o.level?.name.orEmpty(),
                        o.quietHoursEnabled?.toString().orEmpty(),
                        o.quietHoursStartMinute.toString(),
                        o.quietHoursEndMinute.toString(),
                    )
                )
            }
        return StoreCodecs.packFields(entries)
    }

    override fun decode(raw: String): Map<String, RavenNotificationOverride> {
        if (raw.isEmpty()) return emptyMap()
        val result = LinkedHashMap<String, RavenNotificationOverride>()
        for (entry in StoreCodecs.unpackFields(raw)) {
            val fields = StoreCodecs.unpackFields(entry)
            val id = fields.getOrNull(0)?.takeIf { it.isNotEmpty() } ?: continue
            val level =
                fields.getOrNull(1)?.takeIf { it.isNotEmpty() }?.let { name ->
                    NotificationLevel.entries.firstOrNull { it.name == name }
                }
            val quietEnabled =
                when (fields.getOrNull(2)) {
                    "true" -> true
                    "false" -> false
                    else -> null
                }
            val start = fields.getOrNull(3)?.toIntOrNull()?.let(::normalizeMinuteOfDay) ?: DEFAULT_QUIET_START_MINUTE
            val end = fields.getOrNull(4)?.toIntOrNull()?.let(::normalizeMinuteOfDay) ?: DEFAULT_QUIET_END_MINUTE
            val override = RavenNotificationOverride(level, quietEnabled, start, end)
            if (!override.isDefault) result[id] = override
        }
        return result
    }
}
