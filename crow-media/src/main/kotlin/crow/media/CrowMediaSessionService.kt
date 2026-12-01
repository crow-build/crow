package crow.media

import androidx.media3.common.Player
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import crow.signals.Owner
import crow.signals.currentOwner
import crow.signals.detachedRoot
import crow.signals.effect
import crow.ui.node.crowProcessHost

/**
 * Process-native Android `MediaSessionService` connecting [CrowMediaRuntime] (registered on
 * `ProcessHost` via [MediaProcessKey]) to system media notifications, lock-screen controls,
 * Bluetooth/Auto media buttons, and foreground playback (MEDIA.md §3.5).
 *
 * Retrieves `applicationContext.crowProcessHost?.get(MediaProcessKey)` directly — zero static
 * singletons, zero Activity references, and resilient to Activity destruction or notification cold
 * launches. Declared automatically in the manifest when `crowMedia { backgroundAudio = true }` is
 * enabled in `build.crow.app`.
 */
internal open class CrowMediaSessionService : MediaSessionService() {
    private var mediaSession: MediaSession? = null
    private var sessionObserver: Owner? = null

    override fun onCreate() {
        super.onCreate()
        val runtime = applicationContext.crowProcessHost?.get(MediaProcessKey) ?: return
        syncSession(runtime.activePlayer.peek())
        sessionObserver = detachedRoot {
            effect({ runtime.activePlayer.value }) { active, _ ->
                syncSession(active)
            }
            currentOwner()!!
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? {
        if (mediaSession == null) {
            val runtime = applicationContext.crowProcessHost?.get(MediaProcessKey)
            syncSession(runtime?.activePlayer?.peek())
        }
        return mediaSession
    }

    override fun onDestroy() {
        sessionObserver?.dispose()
        sessionObserver = null
        mediaSession?.release()
        mediaSession = null
        super.onDestroy()
    }

    private fun syncSession(player: CrowPlayer?) {
        val m3Player: Player? = (player as? Media3CrowPlayer)?.media3Player
        val existing = mediaSession
        if (m3Player == null) {
            existing?.release()
            mediaSession = null
            return
        }
        if (existing != null) {
            if (existing.player !== m3Player) {
                existing.player = m3Player
            }
            return
        }
        mediaSession = MediaSession.Builder(this, m3Player).build()
    }
}
