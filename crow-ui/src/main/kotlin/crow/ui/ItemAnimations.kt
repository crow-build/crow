package crow.ui

import crow.motion.Animatable
import crow.motion.Motion
import crow.motion.Spring
import crow.runtime.LocalAppHost
import crow.runtime.Once
import crow.runtime.Ui
import crow.runtime.UiScope
import crow.runtime.currentUiScope
import crow.runtime.invokeUi
import crow.signals.Context
import crow.signals.Owner
import crow.signals.contextOf
import crow.signals.currentOwner
import crow.signals.onCleanup
import crow.signals.renderEffect
import crow.signals.root
import crow.signals.runWithOwner
import crow.signals.untrack
import crow.ui.node.LNode

internal class AnimateItemModifier(
    outer: Modifier,
    private val enterSpring: Spring,
    private val placementSpring: Spring,
    private val fadeIn: Boolean,
    private val scaleFrom: Float,
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        // Animate layout placement shifts smoothly on reorder/insertion/removal of siblings.
        Modifier.animateBounds(placementSpring).applyTo(node, env)

        // In a lazy list only a real insertion enters: not the first render, and not an item that
        // is mounted because it scrolled into view. Elsewhere every mount is an appearance.
        if (LocalLazyItemInserted.current == false) return
        val reduced =
            (LocalAppHost.current?.config?.reducedMotion?.peek() == true) ||
                Motion.clock == null ||
                Motion.timeScale <= 0f
        if (reduced || (!fadeIn && scaleFrom == 1f)) return

        val progress = Animatable(0f, threshold = 0.002f)
        renderEffect({ progress.value }) { p, _ ->
            val s = scaleFrom + (1f - scaleFrom) * p
            node.setLayerProperties(
                alpha = if (fadeIn) p else 1f,
                scaleX = s,
                scaleY = s,
            )
        }
        progress.animateTo(1f, enterSpring)

        onCleanup {
            if (progress.isRunning) progress.snapTo(1f)
            node.setLayerProperties(alpha = 1f, scaleX = 1f, scaleY = 1f)
        }
    }
}

/**
 * Whether the lazy-list item being mounted was inserted by the container's latest data update
 * (`true`), or is mounted for its first render or because it scrolled into view (`false`). `null`
 * outside lazy containers.
 */
internal val LocalLazyItemInserted: Context<Boolean?> = contextOf(null)

/**
 * The keys a lazy container's latest data update inserted. They count as inserted until the end of
 * the next layout pass (the pass that mounts the visible ones); an inserted item mounted later
 * scrolled into view. The first update inserts nothing: it is the initial render.
 */
internal class LazyInsertions {
    private var seeded = false
    private val keys = HashSet<Any?>()

    /** Starts a data update; returns whether its new keys are insertions (not the first update). */
    fun beginUpdate(): Boolean {
        keys.clear()
        val record = seeded
        seeded = true
        return record
    }

    fun add(key: Any?) {
        keys.add(key)
    }

    fun isInserted(key: Any?): Boolean = keys.isNotEmpty() && key in keys

    fun endLayout() {
        if (keys.isNotEmpty()) keys.clear()
    }
}

/**
 * Animates a list item's insertion (hardware-layer fade + subtle scale on [enterSpring]) and
 * position changes when siblings are inserted, removed, or reordered (via [Modifier.animateBounds]
 * on [placementSpring]).
 *
 * In `LazyColumn`/`LazyRow`/`LazyVerticalGrid` the enter animation plays only for items a data
 * update inserted: items present on the first render, and items mounted because they scroll into
 * view, appear at once. Outside lazy containers every mount enters.
 *
 * Automatically respects reduced motion (`LocalAppHost.current?.config?.reducedMotion` and
 * `Motion.timeScale <= 0f`) and disposes its animations cleanly with zero leaks on unmount.
 */
public fun Modifier.animateItem(
    enterSpring: Spring = Spring.Default,
    placementSpring: Spring = Spring.Default,
    fadeIn: Boolean = true,
    scaleFrom: Float = 0.94f,
): Modifier = AnimateItemModifier(this, enterSpring, placementSpring, fadeIn, scaleFrom)

/**
 * Keyed reactive list renderer with built-in hardware-layer **enter**, **exit**, and **placement**
 * animations (extending `For` with smooth removal ghosts).
 *
 * - **Initial mount:** items present on the first render snap in cleanly without a noisy stagger.
 * - **Insertions:** newly added keys mount once and animate in on [transition]'s spring.
 * - **Reorders:** existing keys preserve their state and `Owner` without remounting and move
 *   cleanly in the parent container (pair item roots with [Modifier.animateBounds] for spring
 *   placement sliding).
 * - **Removals:** removed keys become inert exit ghosts (`setInert(true)`) while animating out on
 *   [transition]'s spring, then dispose their `Owner` and nodes cleanly with zero subscriber leaks.
 *   Re-adding a key mid-exit cancels its exit and smoothly reverses it back in with velocity.
 *
 * Must be called inside a `@Ui` scope on the UI thread. Duplicate keys in [items] throw
 * [IllegalArgumentException].
 */
@Ui
public fun <T, K : Any> AnimatedFor(
    items: List<T>,
    @Once key: (T) -> K,
    @Once transition: VisibilityTransition = VisibilityTransition.Pop,
    content: @Ui (item: T) -> Unit,
) {
    animatedFor(currentUiScope(), { items }, key, transition) { item, scope ->
        invokeUi({ content(item) }, scope)
    }
}

/**
 * Low-level entry point behind [AnimatedFor] for programmatic construction without the compiler
 * plugin.
 */
public fun <T, K : Any> animatedFor(
    scope: UiScope,
    items: () -> List<T>,
    key: (T) -> K,
    transition: VisibilityTransition = VisibilityTransition.Pop,
    content: (item: T, scope: UiScope) -> Unit,
) {
    val parent: Owner? = currentOwner()
    val container = scope.openRegion() as NodeRegion
    val slidePx = container.env.px(transition.slideUpDp).toFloat()

    class Entry(
        val key: K,
        val region: NodeRegion,
        val progress: Animatable,
        var dispose: (() -> Unit)?,
        var exiting: Boolean = false,
    ) {
        private val nodes = ArrayList<LNode>()

        fun applyProgress(p: Float) {
            nodes.clear()
            region.collectNodes(nodes)
            val scale = transition.scaleFrom + (1f - transition.scaleFrom) * p
            for (i in nodes.indices) {
                nodes[i].setLayerProperties(
                    alpha = if (transition.fade) p else 1f,
                    translationY = (1f - p) * slidePx,
                    scaleX = scale,
                    scaleY = scale,
                )
            }
        }

        fun disposeNow() {
            if (progress.isRunning) progress.snapTo(progress.target)
            dispose?.invoke()
            dispose = null
            container.removeChild(region)
        }
    }

    val live = LinkedHashMap<K, Entry>()
    val exiting = LinkedHashMap<K, Entry>()
    var initialRender = true

    fun reducedMotion(): Boolean =
        (LocalAppHost.current?.config?.reducedMotion?.peek() == true) ||
            Motion.clock == null ||
            Motion.timeScale <= 0f

    renderEffect({ items() }) { list, _ ->
        untrack {
            val nextKeys = LinkedHashSet<K>(list.size)
            val orderedEntries = ArrayList<Entry>(list.size)
            val snap = initialRender || reducedMotion()
            initialRender = false

            for (item in list) {
                val k = key(item)
                require(nextKeys.add(k)) { "AnimatedFor: duplicate key '$k'" }
                val existingLive = live[k]
                if (existingLive != null) {
                    orderedEntries.add(existingLive)
                    continue
                }
                val rescued = exiting.remove(k)
                if (rescued != null) {
                    rescued.exiting = false
                    rescued.region.setInert(false)
                    live[k] = rescued
                    orderedEntries.add(rescued)
                    if (snap) {
                        rescued.progress.snapTo(1f)
                        rescued.applyProgress(1f)
                    } else {
                        rescued.progress.animateTo(1f, transition.spring)
                    }
                    continue
                }

                // Mount a new item region owned by parent.
                val subRegion = container.openChild(before = null) as NodeRegion
                val anim = Animatable(if (snap) 1f else 0f, threshold = 0.002f)
                var disposeFn: (() -> Unit)? = null
                val entry = Entry(k, subRegion, anim, null)
                runWithOwner(parent) {
                    root { d ->
                        disposeFn = d
                        content(item, subRegion.scope)
                        renderEffect({ anim.value }) { p, _ -> entry.applyProgress(p) }
                    }
                }
                entry.dispose = disposeFn
                live[k] = entry
                orderedEntries.add(entry)
                if (snap) {
                    entry.applyProgress(1f)
                } else {
                    anim.animateTo(1f, transition.spring)
                }
            }

            // Reorder live regions in parent container to match `list`.
            var anchor: NodeRegion? = null
            for (i in orderedEntries.lastIndex downTo 0) {
                val r = orderedEntries[i].region
                if (anchor != null) {
                    container.moveChild(r, anchor)
                }
                anchor = r
            }

            // Transition removed keys into inert exit ghosts until their exit spring completes.
            val removedKeys = live.keys.filter { it !in nextKeys }
            for (rk in removedKeys) {
                val entry = live.remove(rk) ?: continue
                if (snap) {
                    entry.disposeNow()
                } else {
                    entry.exiting = true
                    entry.region.setInert(true)
                    exiting[rk] = entry
                    entry.progress.animateTo(0f, transition.spring) { finished ->
                        if (finished && entry.exiting && exiting.remove(rk) === entry) {
                            entry.disposeNow()
                        }
                    }
                }
            }
        }
    }

    onCleanup {
        for (e in live.values.toList()) e.disposeNow()
        live.clear()
        for (e in exiting.values.toList()) e.disposeNow()
        exiting.clear()
        container.clear()
    }
}
