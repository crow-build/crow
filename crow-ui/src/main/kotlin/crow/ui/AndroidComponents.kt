@file:kotlin.jvm.JvmMultifileClass
@file:kotlin.jvm.JvmName("ComponentsKt")

package crow.ui

import crow.runtime.BackDispatcher
import crow.runtime.LocalBack
import crow.runtime.LocalNavTransition
import crow.runtime.Ui
import crow.runtime.currentUiScope
import crow.runtime.invokeUi
import crow.signals.Owner
import crow.signals.currentOwner
import crow.signals.detachedRoot
import crow.signals.flush
import crow.signals.renderEffect
import crow.ui.node.CrowView
import crow.ui.node.LNode

/**
 * The application's `Context`, for platform services UI code needs (resources, system colors,
 * starting work): the host's application context, so it never leaks a screen.
 */
@Ui public fun appContext(): android.content.Context = (currentUiScope() as UiNodeScope).env.context

/**
 * Mounts [content] in this host on the UI thread (RFC §8.1).
 *
 * Returns the root [Owner] of the mounted UI tree; call `owner.dispose()` when tearing down the
 * host to cancel all bindings, render effects, and cleanup callbacks.
 */
public fun CrowView.setContent(content: @Ui () -> Unit): Owner = setContent(null, content)

/**
 * Mounts [content] on the UI thread, restoring any state previously saved in [savedInstanceState]
 * (pass the `Bundle` from `Activity.onCreate`; RFC §14.2).
 *
 * `savedState` values and saved navigation back stacks rehydrate from the `Bundle` and, when
 * spilled, from the encrypted vault. Pair with [saveInstanceState] in
 * `Activity.onSaveInstanceState`. Returns the root [Owner]; disposing it cleans up all bindings,
 * effects, and pending vault hooks.
 */
public fun CrowView.setContent(
    savedInstanceState: android.os.Bundle?,
    content: @Ui () -> Unit,
): Owner = setContent(savedInstanceState, appHost = null, content = content)

/**
 * Mounts [content] on the UI thread with an explicit [appHost] (provided via
 * [crow.runtime.LocalAppHost]; when `null`, installs a lightweight embedded fallback host) and
 * restores state from [savedInstanceState].
 */
public fun CrowView.setContent(
    savedInstanceState: android.os.Bundle?,
    appHost: crow.runtime.AppHost?,
    content: @Ui () -> Unit,
): Owner {
    val restored = SavedBundle.read(savedInstanceState, context, this)
    Vault.gc(context)
    val registry = crow.runtime.SavedStateRegistry(restored.values, restored.priority)
    savedStateRegistry = registry
    // Logout or an account switch clears the registry: what this host spilled to disk goes too.
    registry.addClearListener { Vault.deleteHostVault(this) }
    val env = UiEnv(resources.displayMetrics, context.applicationContext)
    env.host = this
    uiEnv = env
    val resolvedHost = appHost ?: crow.ui.node.EmbeddedAppHost(env)
    env.appHost = resolvedHost
    // Seed systemDark from the supplied AppHost (e.g. headless(darkTheme = true)) or the host
    // view's own configuration so systemDarkTheme() matches frame 0 even when the view uses a
    // configuration context whose uiMode differs from applicationContext.
    env.systemDark.value =
        appHost?.config?.isDarkTheme?.peek()
            ?: (resources.configuration.uiMode and
                android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
                android.content.res.Configuration.UI_MODE_NIGHT_YES)
    // Seed the host layout direction before mounting content so both layoutDirection() and
    // effectiveRtl() observe the true host direction on frame 0.
    val initialDirection =
        when {
            layoutDirection == android.view.View.LAYOUT_DIRECTION_RTL ->
                crow.runtime.LayoutDirection.Rtl
            appHost != null -> appHost.config.layoutDirection.peek()
            resources.configuration.layoutDirection == android.view.View.LAYOUT_DIRECTION_RTL ->
                crow.runtime.LayoutDirection.Rtl
            else -> crow.runtime.LayoutDirection.Ltr
        }
    syncHostLayoutDirection(initialDirection)
    insetsListener = { insets ->
        env.insets.update(insets)
        when (resolvedHost) {
            is crow.ui.node.AndroidAppHost -> resolvedHost.updateDisplayCorners(insets)
            is crow.ui.node.EmbeddedAppHost -> resolvedHost.updateDisplayCorners(insets)
        }
    }
    imeAnimationListener = { animating, progress ->
        env.insets.updateImeAnimation(animating, progress)
    }
    configurationListener = env::configurationChanged
    sizeListener = env::updateWindowSize
    val rootNode =
        LNode(LNode.BOX).apply {
            width = LNode.FILL
            height = LNode.FILL
            host = this@setContent
        }
    val back = BackDispatcher()
    backDispatcher = back
    backHandler = {
        val handled = back.dispatch()
        flush() // input handlers flush synchronously (RFC §5.5)
        handled
    }
    env.overlays = OverlayHost(this, rootNode, env)
    val owner = detachedRoot {
        crow.signals.onCleanup {
            restored.cleanup()
            splashController?.finishExit()
            if (uiEnv === env) uiEnv = null
        }
        renderEffect({ back.hasHandler }) { wants, _ -> setWantsBack(wants) }
        if (appHost != null) {
            renderEffect({ resolvedHost.config.layoutDirection.value }) { dir, prev ->
                if (prev != null) syncHostLayoutDirection(dir)
            }
        }
        resolvedHost.onMemoryPressure { pressure ->
            // Trim the default image cache automatically when the host reports memory pressure.
            crow.image.ImageLoader.trimIfInitialized(
                if (pressure == crow.runtime.MemoryPressure.Critical) 0.0 else 0.5
            )
        }
        crow.runtime.LocalAppHost(resolvedHost) {
            LocalBack(back) {
                crow.runtime.LocalSavedState(registry) {
                    LocalNavTransition(SlideNavTransition()) {
                        invokeUi(content, UiNodeScope(rootNode, env, null, null, 0))
                    }
                }
            }
        }
        currentOwner()!!
    }
    rootNode.captureNodeOwner(owner)
    root = rootNode
    return owner
}

/**
 * Saves this host's `savedState` values and saved back stacks into [outState]; call it from the
 * activity's `onSaveInstanceState`. Small state (≤ 64 KB) goes into the `Bundle` only (no disk);
 * larger state keeps back stacks and small values in the `Bundle` and spills the rest atomically
 * into an AES-256-GCM encrypted vault file under `noBackupFilesDir/crow-vault/`.
 */
public fun CrowView.saveInstanceState(outState: android.os.Bundle) {
    val registry = savedStateRegistry ?: return
    SavedBundle.write(outState, registry.save(), context, this, registry.priorityKeys)
}

/**
 * The `Bundle` + encrypted vault form of a host's saved values (`docs/proposal/SAVED-STATE.md`).
 *
 * State up to [BUNDLE_BUDGET] (64 KB) stays entirely in the `Bundle` (zero disk I/O). Above
 * [BUNDLE_BUDGET], back stacks and the smallest values stay in the `Bundle` while larger values
 * spill atomically to [Vault]; if disk I/O or Keystore fails (`ENOSPC`, etc.), [write] falls back
 * to Bundle-only up to [MAX_BYTES] and never crashes `onSaveInstanceState`.
 */
internal object SavedBundle {
    private const val KEY = "crow.saved"
    private const val KEY_VERSION = "version"
    private const val KEY_KEYS = "keys"
    private const val KEY_VAULT_ID = "vaultId"
    private const val KEY_VAULT_GEN = "vaultGen"
    private const val KEY_PRIORITY = "priority"
    private const val TAG = "CrowSavedState"

    /** Bundle budget before spilling large values to the encrypted vault (64 KB). */
    internal const val BUNDLE_BUDGET = 64 * 1024

    /**
     * Android's binder buffer is 1 MB for the whole task: never put more than this in one host's
     * Bundle.
     */
    internal const val MAX_BYTES = 512 * 1024

    internal class ReadResult(
        val values: Map<String, ByteArray>,
        val cleanup: () -> Unit = {},
        /** The restored keys that were the registry's priority keys (back stacks). */
        val priority: Set<String> = emptySet(),
    )

    fun write(
        outState: android.os.Bundle,
        values: Map<String, ByteArray>,
        context: android.content.Context,
        host: CrowView? = null,
        priority: Set<String> = emptySet(),
    ) {
        val session = host?.let { Vault.sessionFor(it) }
        val total = values.entries.sumOf { entryCost(it.key, it.value) }
        var kept: Map<String, ByteArray> = values
        var spilledVaultId: String? = null
        var spilledVaultGen = 0

        if (total > BUNDLE_BUDGET) {
            val (inBundle, inVault) = partitionForSpill(values, priority)
            if (inVault.isNotEmpty()) {
                val vaultId = session?.vaultId ?: java.util.UUID.randomUUID().toString()
                val nextGen = (session?.generation ?: 0) + 1
                try {
                    Vault.writeSnapshot(context, vaultId, nextGen, inVault)
                    if (session != null) {
                        session.generation = nextGen
                        session.restoredGeneration = 0
                    }
                    kept = inBundle
                    spilledVaultId = vaultId
                    spilledVaultGen = nextGen
                } catch (e: Exception) {
                    // ENOSPC, I/O error, or Keystore failure: fall back to Bundle-only, never
                    // crash.
                    android.util.Log.w(
                        TAG,
                        "Vault spill failed for $total bytes; falling back to Bundle-only",
                        e,
                    )
                    kept = fitInMaxBundle(inBundle, inVault)
                }
            } else {
                // Only back stacks exceeded BUNDLE_BUDGET: keep them in Bundle up to MAX_BYTES.
                kept = fitInMaxBundle(inBundle, emptyMap())
            }
        } else if (session != null && (session.generation > 0 || session.restoredGeneration > 0)) {
            // State shrunk back below budget (or was cleared): remove any previous vault file.
            Vault.deleteVault(context, session.vaultId)
            session.generation = 0
            session.restoredGeneration = 0
        }

        val bundle = android.os.Bundle()
        bundle.putLong(KEY_VERSION, Vault.env.appVersion(context))
        bundle.putStringArray(KEY_KEYS, kept.keys.toTypedArray())
        val keptPriority = priority.filter { it in kept }
        if (keptPriority.isNotEmpty())
            bundle.putStringArray(KEY_PRIORITY, keptPriority.toTypedArray())
        var i = 0
        for (v in kept.values) bundle.putByteArray("v${i++}", v)
        if (spilledVaultId != null) {
            bundle.putString(KEY_VAULT_ID, spilledVaultId)
            bundle.putInt(KEY_VAULT_GEN, spilledVaultGen)
        }
        outState.putBundle(KEY, bundle)
    }

    fun read(
        savedInstanceState: android.os.Bundle?,
        context: android.content.Context,
        host: CrowView? = null,
    ): ReadResult {
        val session = host?.let { Vault.sessionFor(it) }
        val bundle = savedInstanceState?.getBundle(KEY) ?: return ReadResult(emptyMap())
        val vaultId = bundle.getString(KEY_VAULT_ID)
        val vaultGen = bundle.getInt(KEY_VAULT_GEN, 0)
        // State saved by another build of the app (an update while the task sat in Recents) may
        // not decode the same way: start fresh rather than restore it.
        if (bundle.getLong(KEY_VERSION, -1L) != Vault.env.appVersion(context)) {
            if (vaultId != null) Vault.deleteVault(context, vaultId)
            return ReadResult(emptyMap())
        }
        val keys = bundle.getStringArray(KEY_KEYS) ?: return ReadResult(emptyMap())
        val out = HashMap<String, ByteArray>(keys.size)
        for ((i, k) in keys.withIndex()) bundle.getByteArray("v$i")?.let { out[k] = it }

        var cleanup: () -> Unit = {}
        if (vaultId != null && vaultGen > 0) {
            if (session != null) {
                session.vaultId = vaultId
                session.generation = vaultGen
            }
            val vaulted = Vault.readSnapshot(context, vaultId, vaultGen)
            if (vaulted != null) {
                for ((k, v) in vaulted) {
                    if (k !in out) out[k] = v
                }
                if (host != null && session != null) {
                    cleanup = Vault.deleteOnResume(host, session, vaultGen)
                }
            }
        }
        return ReadResult(out, cleanup, bundle.getStringArray(KEY_PRIORITY)?.toSet() ?: emptySet())
    }

    /** Clears [host]'s saved state and deletes its vault files from disk. */
    fun clear(host: CrowView) = Vault.clearHost(host)

    /**
     * Partitions [values] into `(inBundle, inVault)`: [priority] keys (back stacks, which the
     * registry tags) always stay in the Bundle, followed by the smallest remaining values up to
     * [BUNDLE_BUDGET].
     */
    internal fun partitionForSpill(
        values: Map<String, ByteArray>,
        priority: Set<String> = emptySet(),
    ): Pair<Map<String, ByteArray>, Map<String, ByteArray>> {
        val inBundle = LinkedHashMap<String, ByteArray>()
        val others = ArrayList<Map.Entry<String, ByteArray>>(values.size)
        var bundleSize = 0
        for (entry in values.entries) {
            if (entry.key in priority) {
                inBundle[entry.key] = entry.value
                bundleSize += entryCost(entry.key, entry.value)
            } else {
                others += entry
            }
        }
        others.sortBy { it.value.size }
        val inVault = LinkedHashMap<String, ByteArray>()
        for (entry in others) {
            val cost = entryCost(entry.key, entry.value)
            if (bundleSize + cost <= BUNDLE_BUDGET) {
                inBundle[entry.key] = entry.value
                bundleSize += cost
            } else {
                inVault[entry.key] = entry.value
            }
        }
        return inBundle to inVault
    }

    private fun fitInMaxBundle(
        priority: Map<String, ByteArray>,
        overflow: Map<String, ByteArray>,
    ): Map<String, ByteArray> {
        val fits = LinkedHashMap<String, ByteArray>()
        var size = 0
        for ((k, v) in priority) {
            val cost = entryCost(k, v)
            if (size + cost > MAX_BYTES) continue
            fits[k] = v
            size += cost
        }
        val sortedOverflow = overflow.entries.sortedBy { it.value.size }
        for ((k, v) in sortedOverflow) {
            val cost = entryCost(k, v)
            if (size + cost > MAX_BYTES) break
            fits[k] = v
            size += cost
        }
        val dropped = (priority.size + overflow.size) - fits.size
        if (dropped > 0) {
            android.util.Log.e(
                TAG,
                "Bundle-only fallback exceeded $MAX_BYTES B: dropped $dropped largest values",
            )
        }
        return fits
    }

    private fun entryCost(key: String, value: ByteArray): Int = key.length + value.size + 16
}
