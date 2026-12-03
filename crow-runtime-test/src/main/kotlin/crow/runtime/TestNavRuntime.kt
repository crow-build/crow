package crow.runtime

import crow.signals.Reactivity
import crow.signals.Read
import crow.signals.Scheduler
import crow.signals.Signal
import crow.signals.flush
import crow.signals.root
import crow.signals.signal
import kotlin.time.Duration

/**
 * Zero-UI, pure-JVM headless navigation flow testing harness (`:crow-runtime-test`,
 * NAVIGATION-MOTION.md §6.5).
 *
 * Drives [BackStack], [PanelState], [TabSet], `Router`, [BackDispatcher] predictive-back
 * [BackEvent] sequences, [DisplayCorners], and full [simulateProcessDeath] save/dispose/restore
 * cycles in plain unit tests without Robolectric, Android views, or GPU hosts.
 *
 * ```kotlin
 * TestNavRuntime().use { rt ->
 *     val stack = BackStack("Home")
 *     rt.mountNavHost(stack) { entry, _ -> ... }
 *     stack.push("Detail")
 *     rt.flush()
 *     rt.scrubBack(BackEvent(0.4f), BackEvent(0.9f), commit = true)
 *     assertEquals("Home", stack.top.route)
 * }
 * ```
 */
public class TestNavRuntime(initialDisplayCorners: DisplayCorners = DisplayCorners.Zero) :
    AutoCloseable {
    private val previousScheduler = Reactivity.scheduler
    private var rootDispose: (() -> Unit)? = null

    /** Back dispatcher provided via [LocalBack] to every mounted navigation host. */
    public val backDispatcher: BackDispatcher = BackDispatcher()

    /**
     * Active saved-state registry provided via [LocalSavedState] (swapped on
     * [simulateProcessDeath]).
     */
    public var savedState: SavedStateRegistry = SavedStateRegistry()
        private set

    /** Reactive physical display corner radii exposed for testing bezel-aware motion. */
    public val displayCorners: Signal<DisplayCorners> = signal(initialDisplayCorners)

    private val testAppHost: AppHost =
        object : AppHost {
            private val lifecycleSignal = signal(HostLifecycle.Active)
            private val darkSignal = signal(false)
            private val fontScaleSignal = signal(1f)
            private val densitySignal = signal(1f)
            private val dirSignal = signal(LayoutDirection.Ltr)
            private val reducedMotionSignal = signal(false)
            private val localeSignal = signal("en-US")

            override val lifecycle: Read<HostLifecycle>
                get() = lifecycleSignal

            override val window: WindowController = WindowStateModel()
            override val config: SystemConfig =
                object : SystemConfig {
                    override val isDarkTheme: Read<Boolean>
                        get() = darkSignal

                    override val fontScale: Read<Float>
                        get() = fontScaleSignal

                    override val density: Read<Float>
                        get() = densitySignal

                    override val layoutDirection: Read<LayoutDirection>
                        get() = dirSignal

                    override val reducedMotion: Read<Boolean>
                        get() = reducedMotionSignal

                    override val localeTag: Read<String>
                        get() = localeSignal

                    override val displayCorners: Read<DisplayCorners>
                        get() = this@TestNavRuntime.displayCorners
                }

            override fun onDeepLink(handler: (uri: String) -> Unit): () -> Unit = {}

            override fun onMemoryPressure(handler: (MemoryPressure) -> Unit): () -> Unit = {}
        }

    /** Headless [UiScope] tree recording mounted regions, visibility, dormancy, and inertness. */
    public var stage: TestStage = TestStage()
        private set

    init {
        Reactivity.scheduler = Scheduler.Manual
    }

    /** Flushes pending reactive updates on the manual scheduler. */
    public fun flush() {
        crow.signals.flush()
    }

    /**
     * Mounts [block] under a fresh root [crow.signals.Owner] with [LocalAppHost], [LocalBack], and
     * [LocalSavedState] bound, then flushes synchronously. Disposes any previously mounted root
     * first.
     */
    public fun mount(block: (UiScope) -> Unit) {
        rootDispose?.invoke()
        stage = TestStage()
        rootDispose = root { dispose ->
            LocalAppHost(testAppHost) {
                LocalBack(backDispatcher) {
                    LocalSavedState(savedState) {
                        block(stage)
                    }
                }
            }
            dispose
        }
        flush()
    }

    /** Convenience helper mounting a [navHost] into this runtime and flushing. */
    public fun <R : Any> mountNavHost(
        stack: BackStack<R>,
        keepAlive: Int = 2,
        hold: Duration = Duration.ZERO,
        transition: NavTransition? = null,
        transitionFor: ((from: R?, to: R) -> NavTransition?)? = null,
        mount: (entry: NavEntry<R>, scope: UiScope) -> Unit,
    ) {
        mount { scope ->
            navHost(scope, stack, keepAlive, hold, transition, transitionFor, mount)
        }
    }

    /** Convenience helper mounting a [panelsHost] into this runtime and flushing. */
    public fun <M : Any, D : Any, E : Any> mountPanelsHost(
        state: PanelState<M, D, E>,
        transition: NavTransition? = null,
        mountMain: (entry: PanelEntry<M>, scope: UiScope) -> Unit,
        mountDetail: (entry: PanelEntry<D>, scope: UiScope) -> Unit,
        mountExtra: (entry: PanelEntry<E>, scope: UiScope) -> Unit,
    ) {
        mount { scope ->
            panelsHost(scope, state, transition, mountMain, mountDetail, mountExtra)
        }
    }

    /** Convenience helper mounting a [tabSetHost] into this runtime and flushing. */
    public fun <K : Any, R : Any> mountTabSetHost(
        tabSet: TabSet<K, R>,
        mount: (entry: TabEntry<K, R>, scope: UiScope) -> Unit,
    ) {
        mount { scope ->
            tabSetHost(scope, tabSet, mount)
        }
    }

    /** Dispatches a single back press and flushes. */
    public fun back(): Boolean {
        val handled = backDispatcher.dispatch()
        flush()
        return handled
    }

    /**
     * Runs a complete predictive-back gesture sequence ([BackDispatcher.startGesture], each
     * [BackEvent] in [events], then [BackDispatcher.commitGesture] or
     * [BackDispatcher.cancelGesture]) and flushes. Returns `false` if no back handler accepted the
     * gesture.
     */
    public fun scrubBack(vararg events: BackEvent, commit: Boolean = true): Boolean {
        if (!backDispatcher.startGesture()) return false
        flush()
        for (event in events) {
            backDispatcher.gestureProgress(event)
            flush()
        }
        if (commit) backDispatcher.commitGesture() else backDispatcher.cancelGesture()
        flush()
        return true
    }

    /**
     * Simulates OS process death:
     * 1. Encodes all live values in [savedState] (including `savedState()` / `savedBackStack()`).
     * 2. Disposes the entire mounted reactive tree (`onCleanup` runs everywhere).
     * 3. Creates a fresh [SavedStateRegistry] initialized solely from the serialized bytes.
     * 4. Invokes [remount] so the caller can rebuild navigation state and mount again.
     */
    public fun simulateProcessDeath(remount: (TestNavRuntime) -> Unit) {
        val snapshot = savedState.save()
        val priority = savedState.priorityKeys
        rootDispose?.invoke()
        rootDispose = null
        flush()
        savedState = SavedStateRegistry(restored = snapshot, restoredPriority = priority)
        remount(this)
        flush()
    }

    /** Disposes the mounted tree and restores the previous [Reactivity.scheduler]. */
    override fun close() {
        rootDispose?.invoke()
        rootDispose = null
        Reactivity.scheduler = previousScheduler
    }

    /** Headless [UiScope] / [UiRegion] node recording region hierarchy and visibility states. */
    public class TestStage : UiScope, UiRegion {
        /** Optional human-readable tag assigned by test screens for snapshot assertions. */
        public var label: String = ""
        private var _revealed: Boolean = true
        private var _dormant: Boolean = false
        private var _inert: Boolean = false

        public val isRevealed: Boolean
            get() = _revealed

        public val isDormant: Boolean
            get() = _dormant

        public val isInert: Boolean
            get() = _inert

        private val _children = ArrayList<TestStage>()

        /** Child regions in stack/display order. */
        public val children: List<TestStage>
            get() = _children

        override val scope: UiScope
            get() = this

        override fun openRegion(): UiRegion = TestStage().also { _children += it }

        override fun clear() {
            _children.clear()
        }

        override fun setRevealed(revealed: Boolean) {
            _revealed = revealed
        }

        override fun setDormant(dormant: Boolean) {
            _dormant = dormant
        }

        override fun setInert(inert: Boolean) {
            _inert = inert
        }

        override fun openChild(before: UiRegion?): UiRegion {
            val child = TestStage()
            val idx =
                if (before == null) _children.size
                else _children.indexOf(before).let { if (it < 0) _children.size else it }
            _children.add(idx, child)
            return child
        }

        override fun moveChild(child: UiRegion, before: UiRegion?) {
            val c = child as TestStage
            _children.remove(c)
            val idx =
                if (before == null) _children.size
                else _children.indexOf(before).let { if (it < 0) _children.size else it }
            _children.add(idx, c)
        }

        override fun removeChild(child: UiRegion) {
            _children.remove(child)
        }

        /**
         * Returns labels of all currently visible (revealed and non-dormant) leaf regions, wrapping
         * inert ones in `[...]`.
         */
        public fun visibleLabels(): List<String> {
            val out = ArrayList<String>()
            collectVisible(out)
            return out
        }

        private fun collectVisible(out: MutableList<String>) {
            if (!isRevealed || isDormant) return
            if (label.isNotEmpty()) out += if (isInert) "[$label]" else label
            for (c in _children) c.collectVisible(out)
        }
    }
}
