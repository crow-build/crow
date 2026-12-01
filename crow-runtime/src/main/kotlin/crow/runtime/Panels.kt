package crow.runtime

import crow.signals.Equality
import crow.signals.Owner
import crow.signals.Signal
import crow.signals.currentOwner
import crow.signals.externalSignal
import crow.signals.onCleanup
import crow.signals.renderEffect
import crow.signals.root
import crow.signals.runWithOwner
import crow.signals.signal
import crow.signals.untrack

/**
 * Adaptive display mode for [PanelState] and [panelsHost] (NAVIGATION-MOTION.md §6.1).
 *
 * Switching modes on window resize or device fold/unfold changes which panels are visible and laid
 * out side by side **without** destroying or remounting any mounted panel's [Owner] or
 * `StateHolder`.
 */
public enum class PanelMode {
    /**
     * Compact width: shows only the deepest active panel (`Extra` > `Detail` > `Main`) with stack
     * transitions.
     */
    Single,
    /**
     * Medium width (tablet/foldable): shows two panels side by side (`Main + Detail`, or `Detail +
     * Extra`).
     */
    Dual,
    /**
     * Expanded width (large tablet / wide Android window): shows `Main + Detail + Extra`
     * simultaneously.
     */
    Triple,
}

/** Identifies one of the three adaptive panel slots managed by [PanelState]. */
public enum class PanelSlot {
    /** Primary navigation/list pane (always present). */
    Main,
    /** Secondary detail pane (optional). */
    Detail,
    /** Tertiary inspector/context pane (optional). */
    Extra,
}

/**
 * One mounted entry inside a [PanelState] slot, pairing its [route] with a stable monotonic [id] so
 * saved state survives process death and mode changes without collisions.
 */
public class PanelEntry<R : Any>
internal constructor(
    public val route: R,
    public val id: Long,
) {
    override fun toString(): String = "PanelEntry($id, $route)"
}

private var nextAnonymousPanels = 1

/**
 * Reactive state holder for adaptive 1-, 2-, and 3-pane navigation (Decompose `ChildPanels`
 * synthesis, NAVIGATION-MOTION.md §6.1).
 *
 * Holds a required [main] destination plus optional [detail] and [extra] destinations, alongside a
 * reactive [mode] ([PanelMode.Single], [PanelMode.Dual], [PanelMode.Triple]) and [focusedSlot].
 * Mutating [mode] never recreates entries or tears down mounted `Owner`s.
 *
 * @param M Main pane route type.
 * @param D Detail pane route type.
 * @param E Extra/inspector pane route type.
 * @param main Initial main pane route.
 * @param detail Initial optional detail pane route.
 * @param extra Initial optional extra pane route.
 * @param mode Initial adaptive layout mode.
 * @param popDetailInDualMode When `true`, [pop] dismisses [detail] even while displayed side by
 *   side in [PanelMode.Dual]; when `false` (default), [pop] only dismisses [detail] in
 *   [PanelMode.Single].
 * @param popExtraInTripleMode When `true`, [pop] dismisses [extra] even in [PanelMode.Triple].
 */
public class PanelState<M : Any, D : Any, E : Any>(
    main: M,
    detail: D? = null,
    extra: E? = null,
    mode: PanelMode = PanelMode.Single,
    public val popDetailInDualMode: Boolean = false,
    public val popExtraInTripleMode: Boolean = false,
) {
    private var nextId = 1L
    private val mainSignal = signal(PanelEntry(main, nextId++), Equality.Referential)
    private val detailSignal =
        signal<PanelEntry<D>?>(detail?.let { PanelEntry(it, nextId++) }, Equality.Referential)
    private val extraSignal =
        signal<PanelEntry<E>?>(extra?.let { PanelEntry(it, nextId++) }, Equality.Referential)
    private val modeSignal = signal(mode)
    private val focusSignal =
        signal(
            when {
                extra != null -> PanelSlot.Extra
                detail != null -> PanelSlot.Detail
                else -> PanelSlot.Main
            }
        )

    internal var savedPrefix: String = "panels#${nextAnonymousPanels++}"
    internal var savedRegistry: SavedStateRegistry? = null

    /** Current main panel entry. Tracked. */
    public val mainEntry: PanelEntry<M>
        get() = mainSignal.value

    /** Current detail panel entry, or `null` when closed. Tracked. */
    public val detailEntry: PanelEntry<D>?
        get() = detailSignal.value

    /** Current extra panel entry, or `null` when closed. Tracked. */
    public val extraEntry: PanelEntry<E>?
        get() = extraSignal.value

    /** Current main route value. Tracked. */
    public val main: M
        get() = mainSignal.value.route

    /** Current detail route value, or `null`. Tracked. */
    public val detail: D?
        get() = detailSignal.value?.route

    /** Current extra route value, or `null`. Tracked. */
    public val extra: E?
        get() = extraSignal.value?.route

    /**
     * Active adaptive layout mode. Updating this from a window-size observer switches between
     * single-, dual-, and triple-pane layouts without disposing any mounted panel. Tracked.
     */
    public var mode: PanelMode
        get() = modeSignal.value
        set(value) {
            modeSignal.value = value
        }

    /** Currently focused panel slot (used to drive [RouteVisibility.Focused]). Tracked. */
    public val focusedSlot: PanelSlot
        get() = focusSignal.value

    /** Mode-aware flag indicating whether [pop] (and system Back) can dismiss a panel. Tracked. */
    public val canPop: Boolean
        get() =
            when (modeSignal.value) {
                PanelMode.Single -> extraSignal.value != null || detailSignal.value != null
                PanelMode.Dual ->
                    extraSignal.value != null || (popDetailInDualMode && detailSignal.value != null)
                PanelMode.Triple -> popExtraInTripleMode && extraSignal.value != null
            }

    /** Replaces the main route (preserving its existing entry if `route == main`). */
    public fun setMain(route: M): PanelEntry<M> {
        val current = mainSignal.peek()
        if (current.route == route) {
            if (detailSignal.peek() == null && extraSignal.peek() == null)
                focusSignal.value = PanelSlot.Main
            return current
        }
        val next = PanelEntry(route, nextId++)
        mainSignal.value = next
        savedRegistry?.dropUnclaimed(savedPrefixOf(current) + "/")
        if (detailSignal.peek() == null && extraSignal.peek() == null)
            focusSignal.value = PanelSlot.Main
        return next
    }

    /** Opens or replaces the detail pane and focuses it. */
    public fun setDetail(route: D): PanelEntry<D> {
        val current = detailSignal.peek()
        if (current != null && current.route == route) {
            focusSignal.value = PanelSlot.Detail
            return current
        }
        val next = PanelEntry(route, nextId++)
        detailSignal.value = next
        if (current != null) savedRegistry?.dropUnclaimed(savedPrefixOf(current) + "/")
        focusSignal.value = PanelSlot.Detail
        return next
    }

    /** Opens or replaces the extra/inspector pane and focuses it. */
    public fun setExtra(route: E): PanelEntry<E> {
        val current = extraSignal.peek()
        if (current != null && current.route == route) {
            focusSignal.value = PanelSlot.Extra
            return current
        }
        val next = PanelEntry(route, nextId++)
        extraSignal.value = next
        if (current != null) savedRegistry?.dropUnclaimed(savedPrefixOf(current) + "/")
        focusSignal.value = PanelSlot.Extra
        return next
    }

    /**
     * Closes the detail pane (and optionally [alsoCloseExtra] when true). Returns `true` if closed.
     */
    public fun clearDetail(alsoCloseExtra: Boolean = false): Boolean {
        val current = detailSignal.peek() ?: return false
        detailSignal.value = null
        savedRegistry?.dropUnclaimed(savedPrefixOf(current) + "/")
        if (alsoCloseExtra) clearExtra()
        if (focusSignal.peek() == PanelSlot.Detail) {
            focusSignal.value = if (extraSignal.peek() != null) PanelSlot.Extra else PanelSlot.Main
        }
        return true
    }

    /** Closes the extra pane. Returns `true` if closed. */
    public fun clearExtra(): Boolean {
        val current = extraSignal.peek() ?: return false
        extraSignal.value = null
        savedRegistry?.dropUnclaimed(savedPrefixOf(current) + "/")
        if (focusSignal.peek() == PanelSlot.Extra) {
            focusSignal.value =
                if (detailSignal.peek() != null) PanelSlot.Detail else PanelSlot.Main
        }
        return true
    }

    /** Sets keyboard/visibility focus to [slot] if that slot currently holds an entry. */
    public fun focus(slot: PanelSlot) {
        val valid =
            when (slot) {
                PanelSlot.Main -> true
                PanelSlot.Detail -> detailSignal.peek() != null
                PanelSlot.Extra -> extraSignal.peek() != null
            }
        if (valid) focusSignal.value = slot
    }

    /**
     * Mode-aware back pop: dismisses `Extra` first, then `Detail` (respecting [mode],
     * [popDetailInDualMode], and [popExtraInTripleMode]). Returns `true` if a panel was dismissed.
     */
    public fun pop(): Boolean =
        when (modeSignal.peek()) {
            PanelMode.Single ->
                when {
                    extraSignal.peek() != null -> clearExtra()
                    detailSignal.peek() != null -> clearDetail()
                    else -> false
                }
            PanelMode.Dual ->
                when {
                    extraSignal.peek() != null -> clearExtra()
                    popDetailInDualMode && detailSignal.peek() != null -> clearDetail()
                    else -> false
                }
            PanelMode.Triple ->
                when {
                    popExtraInTripleMode && extraSignal.peek() != null -> clearExtra()
                    else -> false
                }
        }

    /** Scopes saved state of mounted panel screens under [key] in [registry]. */
    public fun keepSavedValuesUnder(key: String, registry: SavedStateRegistry?) {
        savedPrefix = key
        savedRegistry = registry
    }

    internal fun savedPrefixOf(entry: PanelEntry<*>): String = "$savedPrefix/panel:${entry.id}"

    /** Encodes current panel entries and IDs for process-death restoration via [restoreState]. */
    public fun saveState(
        mainSaver: Saver<M>,
        detailSaver: Saver<D>,
        extraSaver: Saver<E>,
    ): Any {
        val m = mainSignal.peek()
        val d = detailSignal.peek()
        val e = extraSignal.peek()
        return listOf(
            nextId,
            m.id,
            mainSaver.save(m.route),
            d?.id ?: 0L,
            d?.let { detailSaver.save(it.route) },
            e?.id ?: 0L,
            e?.let { extraSaver.save(it.route) },
            focusSignal.peek().name,
        )
    }

    /**
     * Restores [saveState] output defensively: corrupt detail/extra payloads are dropped and
     * reported to [onRestoreError] instead of crashing startup. Returns `true` if state changed.
     */
    public fun restoreState(
        saved: Any?,
        mainSaver: Saver<M>,
        detailSaver: Saver<D>,
        extraSaver: Saver<E>,
        onRestoreError: ((Throwable) -> Unit)? = null,
    ): Boolean {
        val parts = saved as? List<*> ?: return false
        if (parts.size < 7) return false
        val savedNextId = (parts[0] as? Number)?.toLong() ?: return false
        val mainId = (parts[1] as? Number)?.toLong()
        if (mainId == null || mainId <= 0L) {
            onRestoreError?.invoke(
                IllegalArgumentException("Invalid saved main panel id: ${parts[1]}")
            )
            return false
        }
        val restoredMain =
            try {
                mainSaver.restore(parts[2])
            } catch (t: Throwable) {
                onRestoreError?.invoke(t)
                return false
            }
        var maxId = mainId
        val seenIds = HashSet<Long>(3).apply { add(mainId) }
        val detailId = (parts[3] as? Number)?.toLong() ?: 0L
        val restoredDetail: PanelEntry<D>? =
            if (detailId > 0L && parts[4] != null) {
                if (!seenIds.add(detailId)) {
                    onRestoreError?.invoke(
                        IllegalArgumentException("Duplicate saved detail panel id: $detailId")
                    )
                    null
                } else {
                    try {
                        val r = detailSaver.restore(parts[4])
                        if (detailId > maxId) maxId = detailId
                        PanelEntry(r, detailId)
                    } catch (t: Throwable) {
                        onRestoreError?.invoke(t)
                        null
                    }
                }
            } else {
                null
            }
        val extraId = (parts[5] as? Number)?.toLong() ?: 0L
        val restoredExtra: PanelEntry<E>? =
            if (extraId > 0L && parts[6] != null) {
                if (!seenIds.add(extraId)) {
                    onRestoreError?.invoke(
                        IllegalArgumentException("Duplicate saved extra panel id: $extraId")
                    )
                    null
                } else {
                    try {
                        val r = extraSaver.restore(parts[6])
                        if (extraId > maxId) maxId = extraId
                        PanelEntry(r, extraId)
                    } catch (t: Throwable) {
                        onRestoreError?.invoke(t)
                        null
                    }
                }
            } else {
                null
            }
        nextId = maxOf(savedNextId, maxId + 1L)
        mainSignal.value = PanelEntry(restoredMain, mainId)
        detailSignal.value = restoredDetail
        extraSignal.value = restoredExtra
        val focusName = parts.getOrNull(7) as? String
        val desiredFocus = PanelSlot.entries.firstOrNull { it.name == focusName }
        focusSignal.value =
            when {
                desiredFocus == PanelSlot.Extra && restoredExtra != null -> PanelSlot.Extra
                desiredFocus == PanelSlot.Detail && restoredDetail != null -> PanelSlot.Detail
                desiredFocus == PanelSlot.Main -> PanelSlot.Main
                restoredExtra != null -> PanelSlot.Extra
                restoredDetail != null -> PanelSlot.Detail
                else -> PanelSlot.Main
            }
        return true
    }

    /** Returns which slots should currently be visible for [mode] and current entries. */
    public fun visibleSlots(): Set<PanelSlot> {
        val hasD = detailSignal.value != null
        val hasE = extraSignal.value != null
        return when (modeSignal.value) {
            PanelMode.Single ->
                when {
                    hasE -> setOf(PanelSlot.Extra)
                    hasD -> setOf(PanelSlot.Detail)
                    else -> setOf(PanelSlot.Main)
                }
            PanelMode.Dual ->
                when {
                    hasE && hasD -> setOf(PanelSlot.Detail, PanelSlot.Extra)
                    hasE -> setOf(PanelSlot.Main, PanelSlot.Extra)
                    hasD -> setOf(PanelSlot.Main, PanelSlot.Detail)
                    else -> setOf(PanelSlot.Main)
                }
            PanelMode.Triple ->
                buildSet {
                    add(PanelSlot.Main)
                    if (hasD) add(PanelSlot.Detail)
                    if (hasE) add(PanelSlot.Extra)
                }
        }
    }
}

private class MountedPanel(
    val entryId: Long,
    val region: UiRegion,
    val owner: Owner,
    val dispose: () -> Unit,
    val depthSignal: Signal<Float>,
    val visibilitySignal: Signal<RouteVisibility>,
)

/**
 * Pure-JVM runtime engine for adaptive 1-, 2-, and 3-pane navigation (NAVIGATION-MOTION.md §6.1).
 *
 * Mounts each active panel entry (`Main`, `Detail`, `Extra`) in its own persistent [UiRegion] and
 * [Owner] with [LocalSavedKeyPrefix], [LocalRouteVisibility], and [LocalNavDepth]. Switching
 * [PanelState.mode] between [PanelMode.Single], [PanelMode.Dual], and [PanelMode.Triple] **never**
 * disposes or remounts any mounted panel — only visibility, dormancy, and inert flags update.
 *
 * In [PanelMode.Single], [transition] animates panel pushes/pops and integrates with [LocalBack]
 * for interactive predictive-back gestures (`Extra → Detail → Main`).
 */
public fun <M : Any, D : Any, E : Any> panelsHost(
    mainScope: UiScope,
    detailScope: UiScope,
    extraScope: UiScope,
    state: PanelState<M, D, E>,
    transition: NavTransition? = null,
    mountMain: (entry: PanelEntry<M>, scope: UiScope) -> Unit,
    mountDetail: (entry: PanelEntry<D>, scope: UiScope) -> Unit,
    mountExtra: (entry: PanelEntry<E>, scope: UiScope) -> Unit,
) {
    val parent: Owner? = currentOwner()
    val regions =
        mapOf(
            PanelSlot.Main to mainScope.openRegion(),
            PanelSlot.Detail to detailScope.openRegion(),
            PanelSlot.Extra to extraScope.openRegion(),
        )
    val mounted = HashMap<PanelSlot, MountedPanel>(3)
    val ghosts = ArrayList<MountedPanel>(2)
    val coverAnimating = HashSet<PanelSlot>()
    var peekingSlot: PanelSlot? = null
    var lastSingleTop: PanelSlot? = null
    var lastMode: PanelMode? = null

    fun <R : Any> mountSlot(
        slot: PanelSlot,
        entry: PanelEntry<R>,
        mount: (PanelEntry<R>, UiScope) -> Unit,
    ): MountedPanel {
        val hostRegion = regions.getValue(slot)
        val childRegion = hostRegion.openChild(before = null)
        val depthSignal = externalSignal(0f)
        val visibilitySignal = signal(RouteVisibility.Hidden)
        lateinit var mp: MountedPanel
        runWithOwner(parent) {
            root { dispose ->
                val owner = currentOwner()!!
                LocalSavedKeyPrefix(state.savedPrefixOf(entry)) {
                    LocalNavDepth(depthSignal) {
                        LocalRouteVisibility(visibilitySignal) {
                            mp =
                                MountedPanel(
                                    entry.id,
                                    childRegion,
                                    owner,
                                    dispose,
                                    depthSignal,
                                    visibilitySignal,
                                )
                            mount(entry, childRegion.scope)
                        }
                    }
                }
            }
        }
        return mp
    }

    fun slotRank(slot: PanelSlot): Int =
        when (slot) {
            PanelSlot.Main -> 0
            PanelSlot.Detail -> 1
            PanelSlot.Extra -> 2
        }

    fun reconcile() {
        val mode = state.mode
        val mEntry = state.mainEntry
        val dEntry = state.detailEntry
        val eEntry = state.extraEntry
        val focused = state.focusedSlot

        val desired =
            mapOf<PanelSlot, PanelEntry<*>?>(
                PanelSlot.Main to mEntry,
                PanelSlot.Detail to dEntry,
                PanelSlot.Extra to eEntry,
            )

        val singleTop =
            when {
                eEntry != null -> PanelSlot.Extra
                dEntry != null -> PanelSlot.Detail
                else -> PanelSlot.Main
            }
        val prevTop = lastSingleTop
        val animateSingle =
            transition != null &&
                mode == PanelMode.Single &&
                lastMode == PanelMode.Single &&
                prevTop != null &&
                prevTop != singleTop
        val forward = prevTop != null && slotRank(singleTop) > slotRank(prevTop)

        // Synchronize mounted entries per slot (keep mounted if entry.id is unchanged!).
        for (slot in PanelSlot.entries) {
            val target = desired[slot]
            val existing = mounted[slot]
            if (existing != null && existing.entryId == target?.id) continue

            if (existing != null) {
                mounted.remove(slot)
                coverAnimating.remove(slot)
                if (animateSingle && !forward && slot == prevTop) {
                    ghosts += existing
                    existing.region.setInert(true)
                    existing.visibilitySignal.value = RouteVisibility.Visible
                    existing.owner.setActive(false)
                    transition.bindDepth(existing.region) { d -> existing.depthSignal.value = d }
                    transition.animate(existing.region, ScreenChange.Exit, modal = false) {
                        if (ghosts.remove(existing)) {
                            existing.dispose()
                            regions.getValue(slot).removeChild(existing.region)
                        }
                    }
                } else {
                    existing.dispose()
                    regions.getValue(slot).removeChild(existing.region)
                }
            }

            if (target != null) {
                mounted[slot] =
                    when (slot) {
                        PanelSlot.Main -> mountSlot(PanelSlot.Main, mEntry, mountMain)
                        PanelSlot.Detail ->
                            mountSlot(PanelSlot.Detail, checkNotNull(dEntry), mountDetail)
                        PanelSlot.Extra ->
                            mountSlot(PanelSlot.Extra, checkNotNull(eEntry), mountExtra)
                    }
            }
        }

        // Single-mode enter/cover/reveal transitions.
        if (animateSingle) {
            if (forward) {
                mounted[prevTop]?.let { covered ->
                    coverAnimating += prevTop
                    transition.bindDepth(covered.region) { d -> covered.depthSignal.value = d }
                    transition.animate(covered.region, ScreenChange.Cover, modal = false) {
                        if (coverAnimating.remove(prevTop)) reconcile()
                    }
                }
                mounted[singleTop]?.let { entering ->
                    transition.bindDepth(entering.region) { d -> entering.depthSignal.value = d }
                    transition.animate(entering.region, ScreenChange.Enter, modal = false) {}
                }
            } else {
                mounted[singleTop]?.let { revealed ->
                    transition.bindDepth(revealed.region) { d -> revealed.depthSignal.value = d }
                    transition.animate(revealed.region, ScreenChange.Reveal, modal = false) {}
                }
            }
        } else if (mode != PanelMode.Single) {
            // Leaving Single mode (or operating in Dual/Triple): clear any active peek/cover state
            // and reset transition layer transforms so previously covered panes appear
            // untransformed.
            peekingSlot = null
            coverAnimating.clear()
            for (mp in mounted.values) {
                transition?.reset(mp.region)
                mp.depthSignal.value = 0f
            }
        }

        lastSingleTop = singleTop
        lastMode = mode

        // Compute visible slots & update states without ever remounting.
        val visibleSet = state.visibleSlots()
        for (slot in PanelSlot.entries) {
            val mp = mounted[slot] ?: continue
            val animatingAway = slot in coverAnimating
            val isVisible = slot in visibleSet || animatingAway || slot == peekingSlot
            val isInert = animatingAway || slot == peekingSlot
            mp.region.setRevealed(true)
            mp.region.setDormant(!isVisible)
            mp.region.setInert(isInert)
            mp.owner.setActive(isVisible)
            mp.visibilitySignal.value =
                when {
                    !isVisible -> RouteVisibility.Hidden
                    isInert -> RouteVisibility.Visible
                    mode == PanelMode.Single ->
                        if (slot == singleTop) RouteVisibility.Focused else RouteVisibility.Visible
                    slot == focused -> RouteVisibility.Focused
                    else -> RouteVisibility.Visible
                }
        }
    }

    fun previewPop(): BackPreview? {
        if (state.mode != PanelMode.Single || transition == null) return null
        val topSlot =
            when {
                state.extraEntry != null -> PanelSlot.Extra
                state.detailEntry != null -> PanelSlot.Detail
                else -> return null
            }
        val belowSlot =
            when (topSlot) {
                PanelSlot.Extra ->
                    if (state.detailEntry != null) PanelSlot.Detail else PanelSlot.Main
                PanelSlot.Detail -> PanelSlot.Main
                PanelSlot.Main -> return null
            }
        peekingSlot = belowSlot
        reconcile()
        val topMp = mounted[topSlot] ?: return null
        val belowMp = mounted[belowSlot] ?: return null
        transition.bindDepth(topMp.region) { d -> topMp.depthSignal.value = d }
        transition.bindDepth(belowMp.region) { d -> belowMp.depthSignal.value = d }
        return object : BackPreview {
            override fun progress(event: BackEvent) {
                transition.seek(topMp.region, ScreenChange.Exit, modal = false, event)
                transition.seek(belowMp.region, ScreenChange.Reveal, modal = false, event)
            }

            override fun cancel() {
                peekingSlot = null
                if (state.mode == PanelMode.Single) {
                    transition.animate(topMp.region, ScreenChange.Enter, modal = false) {}
                    coverAnimating += belowSlot
                    transition.animate(belowMp.region, ScreenChange.Cover, modal = false) {
                        if (coverAnimating.remove(belowSlot)) reconcile()
                    }
                } else {
                    transition.reset(topMp.region)
                    transition.reset(belowMp.region)
                }
                reconcile()
            }

            override fun commit() {
                peekingSlot = null
            }
        }
    }

    LocalBack.current?.let {
        onBack(enabled = { state.canPop }, preview = { previewPop() }) { state.pop() }
    }

    renderEffect({
        listOf(state.mode, state.mainEntry, state.detailEntry, state.extraEntry, state.focusedSlot)
    }) { _, _ ->
        untrack { reconcile() }
    }

    onCleanup {
        for (mp in mounted.values) mp.dispose()
        mounted.clear()
        for (mp in ghosts) mp.dispose()
        ghosts.clear()
    }
}

/**
 * Convenience single-scope overload of [panelsHost] for headless runtimes and single-container
 * hosts.
 */
public fun <M : Any, D : Any, E : Any> panelsHost(
    scope: UiScope,
    state: PanelState<M, D, E>,
    transition: NavTransition? = null,
    mountMain: (entry: PanelEntry<M>, scope: UiScope) -> Unit,
    mountDetail: (entry: PanelEntry<D>, scope: UiScope) -> Unit,
    mountExtra: (entry: PanelEntry<E>, scope: UiScope) -> Unit,
): Unit =
    panelsHost(
        mainScope = scope,
        detailScope = scope,
        extraScope = scope,
        state = state,
        transition = transition,
        mountMain = mountMain,
        mountDetail = mountDetail,
        mountExtra = mountExtra,
    )
