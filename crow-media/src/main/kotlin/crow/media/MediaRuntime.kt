package crow.media

import crow.runtime.LocalProcessHost
import crow.runtime.Once
import crow.runtime.ProcessHost
import crow.runtime.ProcessKey
import crow.runtime.Ui
import crow.signals.Equality
import crow.signals.Lane
import crow.signals.Owner
import crow.signals.Read
import crow.signals.currentOwner
import crow.signals.externalSignal
import crow.signals.onCleanup

/**
 * Process-lifetime registry of named [CrowPlayer] instances attached to [ProcessHost] via
 * [MediaProcessKey] (MEDIA.md §3.5).
 *
 * Survives Activity recreation and route pops, shares reactive playback signals directly with
 * mini-players and OS media controls (`CrowMediaSessionService` on Android) with zero static
 * singletons, and releases all managed players cleanly when [close] runs on `ProcessHost.owner`
 * disposal.
 */
public class CrowMediaRuntime(private val playerFactory: (key: String) -> CrowPlayer) :
    AutoCloseable {
    private val players = LinkedHashMap<String, CrowPlayer>()
    private val activeKeySignal = externalSignal<String?>(null, Equality.Structural, Lane.Immediate)
    private val activePlayerSignal =
        externalSignal<CrowPlayer?>(null, Equality.Referential, Lane.Immediate)
    private var closed: Boolean = false

    /**
     * The player currently designated for background audio, mini-player, and OS media session
     * controls.
     */
    public val activePlayer: Read<CrowPlayer?>
        get() = activePlayerSignal

    /** Registry key of [activePlayer], or `null` when none is active. */
    public val activeKey: Read<String?>
        get() = activeKeySignal

    /**
     * Returns the player registered under [key], creating and registering a new one via
     * [playerFactory] if absent. When [makeActive] is `true`, designates this player as
     * [activePlayer].
     */
    public fun getOrCreate(key: String, makeActive: Boolean = true): CrowPlayer {
        check(!closed) { "CrowMediaRuntime has been closed" }
        val player = players.getOrPut(key) { playerFactory(key) }
        if (makeActive || activePlayerSignal.peek() == null) {
            activeKeySignal.value = key
            activePlayerSignal.value = player
        }
        return player
    }

    /** Returns the player currently registered under [key], or `null` if none exists. */
    public fun get(key: String): CrowPlayer? = players[key]

    /**
     * Registers an externally constructed [player] under [key] (useful for wrapping an existing
     * `ExoPlayer` or injecting a [TestCrowPlayer] into a [ProcessHost] in tests).
     */
    public fun put(key: String, player: CrowPlayer, makeActive: Boolean = true) {
        check(!closed) { "CrowMediaRuntime has been closed" }
        players[key] = player
        if (makeActive || activePlayerSignal.peek() == null) {
            activeKeySignal.value = key
            activePlayerSignal.value = player
        }
    }

    /** Designates the player under [key] as [activePlayer], or clears [activePlayer] if `null`. */
    public fun setActive(key: String?) {
        if (key == null) {
            activeKeySignal.value = null
            activePlayerSignal.value = null
            return
        }
        val player = players[key] ?: return
        activeKeySignal.value = key
        activePlayerSignal.value = player
    }

    /** Releases and removes the player registered under [key]. */
    public fun release(key: String) {
        val removed = players.remove(key) ?: return
        if (activeKeySignal.peek() == key) {
            val fallback = players.entries.lastOrNull()
            activeKeySignal.value = fallback?.key
            activePlayerSignal.value = fallback?.value
        }
        removed.release()
    }

    /** Snapshot of all currently registered player keys. */
    public fun keys(): Set<String> = players.keys.toSet()

    /** Releases every managed player and clears the registry. Idempotent. */
    override fun close() {
        if (closed) return
        closed = true
        activeKeySignal.value = null
        activePlayerSignal.value = null
        val snapshot = players.values.toList()
        players.clear()
        for (player in snapshot) {
            player.release()
        }
    }
}

/**
 * Typed [ProcessKey] attaching [CrowMediaRuntime] to `ProcessHost` (`crow-runtime`, MEDIA.md §3.5).
 *
 * On Android, `CrowMediaSessionService` retrieves
 * `applicationContext.crowProcessHost?.get(MediaProcessKey)` directly with zero static singletons
 * and zero Activity leaks.
 */
public val MediaProcessKey: ProcessKey<CrowMediaRuntime> = ProcessKey("crow.media.runtime")

/**
 * Acquires a [CrowPlayer] scoped either to the enclosing `@Ui` [Owner] (when [key] is `null`) or to
 * the application's [ProcessHost] via [MediaProcessKey] (when [key] is non-null and a [ProcessHost]
 * is available via [LocalProcessHost]).
 *
 * - **Screen-scoped (`key == null`):** released automatically when the calling `@Ui` owner
 *   disposes.
 * - **Process-scoped (`key != null`):** survives route pops and Activity recreation; when
 *   [backgroundAudio] is `true`, designates the player as [CrowMediaRuntime.activePlayer] so
 *   `CrowMediaSessionService` and in-app mini-players share the exact same live instance.
 *
 * @param key Optional process-lifetime key for shared/background players.
 * @param backgroundAudio Whether to designate this player as active for background audio /
 *   MediaSession.
 */
@Ui
public fun rememberMediaPlayer(
    @Once key: String? = null,
    @Once backgroundAudio: Boolean = false,
): CrowPlayer {
    val owner = currentOwner()
    val processHost = LocalProcessHost.current
    if (key != null && processHost != null) {
        val runtime =
            processHost.getOrPut(MediaProcessKey) {
                createPlatformMediaRuntime(processHost)
            }
        return runtime.getOrCreate(key = key, makeActive = backgroundAudio)
    }
    val player = createPlatformPlayer(owner = owner, processHost = processHost)
    if (owner != null) {
        onCleanup { player.release() }
    }
    return player
}
