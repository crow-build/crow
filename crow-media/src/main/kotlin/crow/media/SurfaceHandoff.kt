package crow.media

import android.view.SurfaceView
import android.view.TextureView
import androidx.media3.common.Player

/**
 * Ref-counted surface ownership stack for a single Media3 [Player] (MEDIA.md §3.3).
 *
 * When a fullscreen `VideoSurface` mounts above an inline `VideoSurface`, acquiring the new
 * [SurfaceOwnerToken] immediately hands the player's output surface to the new view **without**
 * clearing it to `null` first (zero black frame, zero decoder restart). When fullscreen closes and
 * releases its token, the previously active inline token is still on the stack and re-claims the
 * surface seamlessly. Only when the final token is released is the player's video surface cleared.
 */
internal class SurfaceHandoffController(private val player: Player) {
    private var nextId = 0L
    private val stack = ArrayList<Entry>(2)

    internal class SurfaceOwnerToken(val id: Long)

    private sealed class Target {
        class Texture(val view: TextureView) : Target()

        class Surface(val view: SurfaceView) : Target()
    }

    private class Entry(
        val token: SurfaceOwnerToken,
        val target: Target,
    )

    fun acquireTexture(view: TextureView): SurfaceOwnerToken {
        val token = SurfaceOwnerToken(++nextId)
        val entry = Entry(token, Target.Texture(view))
        stack.add(entry)
        attachTarget(entry.target)
        return token
    }

    fun acquireSurface(view: SurfaceView): SurfaceOwnerToken {
        val token = SurfaceOwnerToken(++nextId)
        val entry = Entry(token, Target.Surface(view))
        stack.add(entry)
        attachTarget(entry.target)
        return token
    }

    fun release(token: SurfaceOwnerToken) {
        val idx = stack.indexOfLast { it.token === token }
        if (idx < 0) return
        val wasTop = idx == stack.lastIndex
        val removed = stack.removeAt(idx)
        if (!wasTop) return
        val nextTop = stack.lastOrNull()
        if (nextTop != null) {
            // Seamless handoff back to the previous live surface (e.g. fullscreen -> inline).
            attachTarget(nextTop.target)
        } else {
            // Last active surface detached: clear the player's surface cleanly.
            detachTarget(removed.target)
        }
    }

    val activeTokenCount: Int
        get() = stack.size

    private fun attachTarget(target: Target) {
        when (target) {
            is Target.Texture -> player.setVideoTextureView(target.view)
            is Target.Surface -> player.setVideoSurfaceView(target.view)
        }
    }

    private fun detachTarget(target: Target) {
        when (target) {
            is Target.Texture -> player.clearVideoTextureView(target.view)
            is Target.Surface -> player.clearVideoSurfaceView(target.view)
        }
    }
}
