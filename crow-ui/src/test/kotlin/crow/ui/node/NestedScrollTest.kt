package crow.ui.node

import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Box
import crow.ui.Column
import crow.ui.HorizontalScroll
import crow.ui.LazyColumn
import crow.ui.Modifier
import crow.ui.NestedScrollConnection
import crow.ui.NestedScrollSource
import crow.ui.Offset
import crow.ui.Text
import crow.ui.TextStyle
import crow.ui.Velocity
import crow.ui.VerticalScroll
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.graphicsLayer
import crow.ui.height
import crow.ui.nestedScroll
import crow.ui.padding
import crow.ui.size
import crow.ui.test.headless
import crow.ui.weight
import crow.ui.width
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Robolectric tests on the headless harness for [NestedScrollConnection], [Modifier.nestedScroll],
 * fling hand-off, same-axis nested scroll containers, and overscroll deferral.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [OverscrollTest.StretchEdgeEffectShadow::class])
class NestedScrollTest {
    private val Body = TextStyle(fontSizeSp = 15f, color = 0xFF1B1B1F.toInt())

    @Test
    fun aFlingStopsWhenItsParentGoesDormant() {
        headless(widthDp = 300, heightDp = 400, density = 1f) {
                Box(Modifier.fillMaxSize()) {
                    VerticalScroll(Modifier.fillMaxSize()) {
                        Box(Modifier.fillMaxWidth().height(5000.dp))
                    }
                }
            }
            .use { app ->
                val scroll = findFirst(app.root) { it.kind == LNode.SCROLL }
                app.fling(150f, 320f, 150f, 120f)
                val atRest = scroll.scrollY
                checkNotNull(scroll.parent).isDormant = true
                app.frames(12)
                assertEquals(atRest, scroll.scrollY)
            }
    }

    @Test
    fun offsetAndVelocityPackUnpackAndNormalizeNegativeZero() {
        val o = Offset(12.5f, -34.25f)
        assertEquals(12.5f, o.x)
        assertEquals(-34.25f, o.y)
        assertEquals(Offset(-12.5f, 34.25f), -o)
        assertEquals(Offset(10f, -30f), o + Offset(-2.5f, 4.25f))
        assertEquals(Offset(12.5f, 0f), o.copy(y = 0f))
        assertEquals(Offset.Zero, Offset(-0f, -0f))

        val v = Velocity(-800f, 1250.5f)
        assertEquals(-800f, v.x)
        assertEquals(1250.5f, v.y)
        assertEquals(Velocity(800f, -1250.5f), -v)
        assertEquals(Velocity(-200f, 250.5f), v - Velocity(-600f, 1000f))
        assertEquals(Velocity.Zero, Velocity(-0f, 0f))
    }

    @Test
    fun preScrollRunsOutermostFirstAndConsumesBeforeChildScrolls() {
        val order = ArrayList<String>()
        var remainingHeaderBudget = 60f
        var consumedByOuter = 0f

        val outer =
            object : NestedScrollConnection {
                override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                    assertEquals(NestedScrollSource.Drag, source)
                    order += "outer"
                    if (available.y < 0f && remainingHeaderBudget > 0f) {
                        val take = minOf(-available.y, remainingHeaderBudget)
                        remainingHeaderBudget -= take
                        consumedByOuter += take
                        return Offset(0f, -take)
                    }
                    return Offset.Zero
                }
            }
        val inner =
            object : NestedScrollConnection {
                override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                    order += "inner"
                    return Offset.Zero
                }
            }
        val chainedOuter =
            object : NestedScrollConnection {
                override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                    order += "chainedOuter"
                    return Offset.Zero
                }
            }
        val chainedInner =
            object : NestedScrollConnection {
                override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                    order += "chainedInner"
                    return Offset.Zero
                }
            }

        headless(widthDp = 300, heightDp = 400, density = 1f) {
                Box(Modifier.fillMaxSize().nestedScroll(outer)) {
                    Box(Modifier.fillMaxSize().nestedScroll(inner)) {
                        VerticalScroll(
                            Modifier.fillMaxSize()
                                .nestedScroll(chainedOuter)
                                .nestedScroll(chainedInner)
                        ) {
                            Box(Modifier.fillMaxWidth().height(1200.dp))
                        }
                    }
                }
            }
            .use { app ->
                val scroll = findFirst(app.root) { it.kind == LNode.SCROLL }
                assertEquals(0, scroll.scrollY)

                // Drag up by 150px (well past touchSlop): outer pre-consumes 60px, child scrolls
                // the rest.
                app.drag(fromXDp = 150f, fromYDp = 300f, toXDp = 150f, toYDp = 150f)

                assertTrue(order.size >= 4, "Expected preScroll calls, got $order")
                assertEquals(
                    listOf("outer", "inner", "chainedOuter", "chainedInner"),
                    order.take(4),
                )
                assertEquals(60f, consumedByOuter, 0.01f)
                assertTrue(
                    scroll.scrollY in 40..100,
                    "Child should scroll only the unconsumed remainder, got ${scroll.scrollY}",
                )
            }
    }

    @Test
    fun postScrollRunsInnermostFirstWithLeftoverAfterChildHitsEnd() {
        val order = ArrayList<String>()
        var innerPostAvailY = 0f
        var outerPostAvailY = 0f
        var sawMiddleScrollConsumed = false

        val outer =
            object : NestedScrollConnection {
                override fun onPostScroll(
                    consumed: Offset,
                    available: Offset,
                    source: NestedScrollSource,
                ): Offset {
                    order += "outer"
                    outerPostAvailY += available.y
                    return Offset.Zero
                }
            }
        val inner =
            object : NestedScrollConnection {
                override fun onPostScroll(
                    consumed: Offset,
                    available: Offset,
                    source: NestedScrollSource,
                ): Offset {
                    order += "inner"
                    if (consumed.y < 0f && available.y == 0f) sawMiddleScrollConsumed = true
                    innerPostAvailY += available.y
                    // Consume half of any leftover past an end so outer sees the other half.
                    return if (available.y != 0f) Offset(0f, available.y * 0.5f) else Offset.Zero
                }
            }

        headless(widthDp = 300, heightDp = 400, density = 1f) {
                Box(Modifier.fillMaxSize().nestedScroll(outer)) {
                    Box(Modifier.fillMaxSize().nestedScroll(inner)) {
                        VerticalScroll(Modifier.fillMaxSize()) {
                            Box(Modifier.fillMaxWidth().height(600.dp))
                        }
                    }
                }
            }
            .use { app ->
                val scroll = findFirst(app.root) { it.kind == LNode.SCROLL }
                assertEquals(200, scroll.maxScrollY)

                // Drag up 100px: child scrolls in the middle of its range; onPostScroll sees
                // consumed < 0, available == 0.
                app.drag(fromXDp = 150f, fromYDp = 300f, toXDp = 150f, toYDp = 200f)
                assertTrue(
                    sawMiddleScrollConsumed,
                    "onPostScroll should observe child consumption even when available is zero",
                )
                assertEquals(listOf("inner", "outer"), order.take(2))

                // Drag down 250px: child returns to 0 and leaves positive available.y for
                // postScroll.
                order.clear()
                innerPostAvailY = 0f
                outerPostAvailY = 0f
                app.drag(fromXDp = 150f, fromYDp = 100f, toXDp = 150f, toYDp = 350f)

                assertEquals(0, scroll.scrollY)
                assertEquals(listOf("inner", "outer"), order.take(2))
                assertTrue(
                    innerPostAvailY > 40f,
                    "Expected positive downward leftover at inner, got $innerPostAvailY",
                )
                assertEquals(innerPostAvailY * 0.5f, outerPostAvailY, 1f)
            }
    }

    @Test
    fun overscrollTriggersOnlyAfterAncestorsDeclineDrag() {
        var ancestorBudget = 1000f
        var consumedByAncestor = 0f
        val conn =
            object : NestedScrollConnection {
                override fun onPostScroll(
                    consumed: Offset,
                    available: Offset,
                    source: NestedScrollSource,
                ): Offset {
                    if (available.y > 0f && ancestorBudget > 0f) {
                        val take = minOf(available.y, ancestorBudget)
                        ancestorBudget -= take
                        consumedByAncestor += take
                        return Offset(0f, take)
                    }
                    return Offset.Zero
                }
            }

        headless(widthDp = 300, heightDp = 400, density = 1f) {
                Box(Modifier.fillMaxSize().nestedScroll(conn)) {
                    VerticalScroll(Modifier.fillMaxSize()) {
                        Box(Modifier.fillMaxWidth().height(1200.dp))
                    }
                }
            }
            .use { app ->
                val scroll = findFirst(app.root) { it.kind == LNode.SCROLL }

                // 1. Ancestor consumes all downward pull past top -> no overscroll on child.
                app.drag(fromXDp = 150f, fromYDp = 100f, toXDp = 150f, toYDp = 280f)
                assertTrue(consumedByAncestor > 100f, "Ancestor should have consumed the pull")
                assertNull(
                    scroll.overscroll,
                    "Child must not overscroll while ancestor consumes the delta",
                )

                // 2. Restrict ancestor budget to 30px -> dragging 180px leaves ~150px declined ->
                // child stretches.
                ancestorBudget = 30f
                consumedByAncestor = 0f
                val t0 = android.os.SystemClock.uptimeMillis()
                app.host.dispatchTouchEvent(
                    android.view.MotionEvent.obtain(
                        t0,
                        t0,
                        android.view.MotionEvent.ACTION_DOWN,
                        150f,
                        100f,
                        0,
                    )
                )
                app.host.dispatchTouchEvent(
                    android.view.MotionEvent.obtain(
                        t0,
                        t0 + 16,
                        android.view.MotionEvent.ACTION_MOVE,
                        150f,
                        140f,
                        0,
                    )
                )
                app.host.dispatchTouchEvent(
                    android.view.MotionEvent.obtain(
                        t0,
                        t0 + 32,
                        android.view.MotionEvent.ACTION_MOVE,
                        150f,
                        280f,
                        0,
                    )
                )
                assertEquals(30f, consumedByAncestor, 0.01f)
                val os =
                    assertNotNull(
                        scroll.overscroll,
                        "Child should overscroll once ancestor declines",
                    )
                assertTrue(
                    scroll.isOverscrollStretched,
                    "Start edge should hold stretch mid-drag after ancestor declined",
                )
                assertFalse(
                    os.startEdge.isFinished,
                    "Start edge should be active after ancestor declined",
                )
                app.host.dispatchTouchEvent(
                    android.view.MotionEvent.obtain(
                        t0,
                        t0 + 48,
                        android.view.MotionEvent.ACTION_UP,
                        150f,
                        280f,
                        0,
                    )
                )
            }
    }

    @Test
    fun preFlingConsumesVelocityOutermostFirstAndPairsWithPostFling() {
        val flingOrder = ArrayList<String>()
        var preFlingConsumeAll = true
        var lastPostConsumed = Velocity.Zero
        var lastPostAvailable = Velocity.Zero
        var flingDeltaSourceCount = 0

        val outer =
            object : NestedScrollConnection {
                override fun onPreFling(available: Velocity): Velocity {
                    flingOrder += "outer:pre"
                    return if (preFlingConsumeAll) available else Velocity(0f, available.y * 0.5f)
                }

                override fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                    flingOrder += "outer:post"
                    lastPostConsumed = consumed
                    lastPostAvailable = available
                    return Velocity.Zero
                }
            }
        val inner =
            object : NestedScrollConnection {
                override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                    if (source == NestedScrollSource.Fling) flingDeltaSourceCount++
                    return Offset.Zero
                }

                override fun onPreFling(available: Velocity): Velocity {
                    flingOrder += "inner:pre"
                    return Velocity.Zero
                }

                override fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                    flingOrder += "inner:post"
                    return Velocity.Zero
                }
            }

        headless(widthDp = 300, heightDp = 400, density = 1f) {
                Box(Modifier.fillMaxSize().nestedScroll(outer)) {
                    Box(Modifier.fillMaxSize().nestedScroll(inner)) {
                        VerticalScroll(Modifier.fillMaxSize()) {
                            Box(Modifier.fillMaxWidth().height(5000.dp))
                        }
                    }
                }
            }
            .use { app ->
                val scroll = findFirst(app.root) { it.kind == LNode.SCROLL }

                // 1. Pre-fling consumes 100% of velocity: no OverScroller fling runs, onPostFling
                // still fires.
                app.fling(fromXDp = 150f, fromYDp = 320f, toXDp = 150f, toYDp = 120f)
                val yAfterUp = scroll.scrollY
                app.settle()
                assertEquals(
                    yAfterUp,
                    scroll.scrollY,
                    "Child should not fling when onPreFling consumed all velocity",
                )
                assertEquals(
                    listOf("outer:pre", "inner:pre", "inner:post", "outer:post"),
                    flingOrder,
                )
                assertEquals(Velocity.Zero, lastPostConsumed)
                assertEquals(Velocity.Zero, lastPostAvailable)

                // 2. Pre-fling consumes half: child flings with the other half, dispatches
                // Source.Fling deltas,
                //    and settles with onPostFling(consumed != 0, available == 0).
                flingOrder.clear()
                preFlingConsumeAll = false
                flingDeltaSourceCount = 0
                app.fling(fromXDp = 150f, fromYDp = 320f, toXDp = 150f, toYDp = 120f)
                val yBeforeFlingFrames = scroll.scrollY
                app.settle()
                assertTrue(
                    scroll.scrollY > yBeforeFlingFrames,
                    "Child should fling with remaining velocity",
                )
                assertTrue(
                    flingDeltaSourceCount > 0,
                    "Fling frames must dispatch NestedScrollSource.Fling deltas",
                )
                assertEquals(
                    listOf("outer:pre", "inner:pre", "inner:post", "outer:post"),
                    flingOrder,
                )
                assertTrue(
                    lastPostConsumed.y < 0f,
                    "Settled upward fling should report negative consumed.y, got $lastPostConsumed",
                )
                assertEquals(Velocity.Zero, lastPostAvailable)
            }
    }

    @Test
    fun flingIntoEndCallsPostFlingAndAbsorbsOverscrollOnlyIfAncestorsDecline() {
        var consumePostFling = true
        var observedPostAvailableY = 0f

        val conn =
            object : NestedScrollConnection {
                override fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                    observedPostAvailableY = available.y
                    return if (consumePostFling) available else Velocity.Zero
                }
            }

        headless(widthDp = 300, heightDp = 400, density = 1f) {
                Box(Modifier.fillMaxSize().nestedScroll(conn)) {
                    VerticalScroll(Modifier.fillMaxSize()) {
                        Box(Modifier.fillMaxWidth().height(2000.dp))
                    }
                }
            }
            .use { app ->
                val scroll = findFirst(app.root) { it.kind == LNode.SCROLL }

                // 1. Fling downward into top while ancestor consumes onPostFling -> no overscroll
                // absorb.
                //    Start at scrollY = 250 so the 160dp drag finishes above 0 (no drag overscroll)
                // and
                //    the OverScroller fling slams into y = 0 with remaining velocity.
                scroll.scrollY = 250
                app.fling(
                    fromXDp = 150f,
                    fromYDp = 100f,
                    toXDp = 150f,
                    toYDp = 260f,
                    steps = 4,
                    durationMs = 40L,
                )
                assertTrue(scroll.scrollY > 0, "Drag should end before y = 0 so fling hits the end")
                app.frames(30)
                assertEquals(0, scroll.scrollY)
                assertTrue(
                    observedPostAvailableY > 0f,
                    "onPostFling should receive positive leftover downward velocity, got $observedPostAvailableY",
                )
                assertNull(
                    scroll.overscroll,
                    "Child must not absorb overscroll when ancestor consumed onPostFling",
                )

                // 2. Now ancestor declines onPostFling -> child absorbs the leftover velocity into
                // startEdge.
                //    Step computeScroll() directly so Robolectric's software backingCanvas draw in
                //    HeadlessApp.frame() does not immediately finish the hardware-only TYPE_STRETCH
                // effect.
                consumePostFling = false
                observedPostAvailableY = 0f
                scroll.scrollY = 250
                app.fling(
                    fromXDp = 150f,
                    fromYDp = 100f,
                    toXDp = 150f,
                    toYDp = 260f,
                    steps = 4,
                    durationMs = 40L,
                )
                assertTrue(scroll.scrollY > 0)
                for (step in 1..30) {
                    org.robolectric.shadows.ShadowLooper.idleMainLooper(
                        16L,
                        java.util.concurrent.TimeUnit.MILLISECONDS,
                    )
                    app.host.computeScroll()
                    if (scroll.overscroll != null) break
                }
                assertEquals(0, scroll.scrollY)
                assertTrue(
                    observedPostAvailableY > 0f,
                    "onPostFling should receive leftover velocity",
                )
                val os =
                    assertNotNull(
                        scroll.overscroll,
                        "Child should absorb overscroll once ancestor declines onPostFling",
                    )
                assertFalse(
                    os.startEdge.isFinished,
                    "Start edge should be active after absorbing fling velocity",
                )
            }
    }

    @Test
    fun sameAxisVerticalScrollHandsOffDragAndFlingAtEndsWithoutConnection() {
        headless(widthDp = 300, heightDp = 400, density = 1f) {
                VerticalScroll(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxWidth().height(100.dp))
                    VerticalScroll(Modifier.fillMaxWidth().height(250.dp)) {
                        Box(Modifier.fillMaxWidth().height(400.dp)) // inner maxScrollY = 150
                    }
                    Box(
                        Modifier.fillMaxWidth().height(500.dp)
                    ) // outer total = 850, maxScrollY = 450
                }
            }
            .use { app ->
                val scrolls = findAllNodes(app.root) { it.kind == LNode.SCROLL }
                assertEquals(2, scrolls.size)
                val outer = scrolls[0]
                val inner = scrolls[1]
                assertEquals(450, outer.maxScrollY)
                assertEquals(150, inner.maxScrollY)

                // 1. Drag up 250px starting inside inner: inner scrolls to its max (150), then
                // outer takes the rest.
                app.drag(fromXDp = 150f, fromYDp = 320f, toXDp = 150f, toYDp = 70f)
                assertEquals(150, inner.scrollY, "Inner should reach its bottom")
                assertTrue(
                    outer.scrollY > 40,
                    "Outer should take leftover upward drag, got ${outer.scrollY}",
                )
                assertNull(
                    inner.overscroll,
                    "Inner must not overscroll while outer can still scroll",
                )

                // 2. Drag down 300px starting inside inner: inner returns to 0, then outer returns
                // to 0.
                app.drag(fromXDp = 150f, fromYDp = 120f, toXDp = 150f, toYDp = 400f)
                assertEquals(0, inner.scrollY)
                assertEquals(0, outer.scrollY)

                // 3. Fling up from near bottom of inner: inner hits 150 mid-fling and hands
                // momentum to outer!
                inner.scrollY = 120
                outer.scrollY = 0
                app.fling(
                    fromXDp = 150f,
                    fromYDp = 300f,
                    toXDp = 150f,
                    toYDp = 120f,
                    steps = 4,
                    durationMs = 40L,
                )
                app.settle()
                assertEquals(150, inner.scrollY)
                assertTrue(
                    outer.scrollY > 50,
                    "Outer should receive fling hand-off after inner hits bottom, got ${outer.scrollY}",
                )

                // 4. When BOTH inner and outer are at top (0), dragging down overscrolls inner.
                inner.scrollY = 0
                outer.scrollY = 0
                val t0 = android.os.SystemClock.uptimeMillis()
                app.host.dispatchTouchEvent(
                    android.view.MotionEvent.obtain(
                        t0,
                        t0,
                        android.view.MotionEvent.ACTION_DOWN,
                        150f,
                        150f,
                        0,
                    )
                )
                app.host.dispatchTouchEvent(
                    android.view.MotionEvent.obtain(
                        t0,
                        t0 + 16,
                        android.view.MotionEvent.ACTION_MOVE,
                        150f,
                        200f,
                        0,
                    )
                )
                app.host.dispatchTouchEvent(
                    android.view.MotionEvent.obtain(
                        t0,
                        t0 + 32,
                        android.view.MotionEvent.ACTION_MOVE,
                        150f,
                        330f,
                        0,
                    )
                )
                val os =
                    assertNotNull(
                        inner.overscroll,
                        "Inner should overscroll once both inner and outer are at start",
                    )
                assertTrue(inner.isOverscrollStretched)
                assertFalse(os.startEdge.isFinished)
                app.host.dispatchTouchEvent(
                    android.view.MotionEvent.obtain(
                        t0,
                        t0 + 48,
                        android.view.MotionEvent.ACTION_UP,
                        150f,
                        330f,
                        0,
                    )
                )
            }
    }

    @Test
    fun sameAxisHorizontalScrollHandsOffAndCrossAxisDoesNot() {
        // Part A: HorizontalScroll inside HorizontalScroll hands off at end.
        headless(widthDp = 300, heightDp = 200, density = 1f) {
                HorizontalScroll(Modifier.fillMaxSize()) {
                    HorizontalScroll(Modifier.width(200.dp).height(200.dp)) {
                        Box(Modifier.size(300.dp, 200.dp)) // inner maxScrollX = 100
                    }
                    Box(Modifier.size(400.dp, 200.dp)) // outer total = 600, maxScrollX = 300
                }
            }
            .use { app ->
                val scrolls = findAllNodes(app.root) { it.kind == LNode.HSCROLL }
                assertEquals(2, scrolls.size)
                val outer = scrolls[0]
                val inner = scrolls[1]

                app.drag(fromXDp = 180f, fromYDp = 100f, toXDp = 10f, toYDp = 100f)
                assertEquals(100, inner.scrollX)
                assertTrue(
                    outer.scrollX > 20,
                    "Outer HorizontalScroll should take leftover drag, got ${outer.scrollX}",
                )
                assertNull(inner.overscroll)
            }

        // Part B: HorizontalScroll inside VerticalScroll does NOT hand off horizontal deltas to
        // vertical parent.
        headless(widthDp = 300, heightDp = 400, density = 1f) {
                VerticalScroll(Modifier.fillMaxSize()) {
                    HorizontalScroll(Modifier.fillMaxWidth().height(150.dp)) {
                        Box(Modifier.size(400.dp, 150.dp)) // inner maxScrollX = 100
                    }
                    Box(Modifier.fillMaxWidth().height(800.dp))
                }
            }
            .use { app ->
                val vScroll = findFirst(app.root) { it.kind == LNode.SCROLL }
                val hScroll = findFirst(app.root) { it.kind == LNode.HSCROLL }

                app.drag(fromXDp = 250f, fromYDp = 75f, toXDp = 10f, toYDp = 75f)
                assertEquals(100, hScroll.scrollX)
                assertEquals(
                    0,
                    vScroll.scrollY,
                    "Vertical ancestor must not scroll on horizontal drag",
                )
                assertNotNull(
                    hScroll.overscroll,
                    "Inner HorizontalScroll should overscroll at its own end",
                )
            }
    }

    @Test
    fun lazyColumnWithCollapsingHeaderConnectionNeverRemounts() {
        var mounts = 0
        var headerHeightPx by signal(160f)
        val minHeader = 56f
        val maxHeader = 160f

        val conn =
            object : NestedScrollConnection {
                override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                    // Collapse header before LazyColumn scrolls down (finger moving up: available.y
                    // < 0).
                    if (available.y < 0f && headerHeightPx > minHeader) {
                        val next = (headerHeightPx + available.y).coerceIn(minHeader, maxHeader)
                        val consumed = next - headerHeightPx
                        headerHeightPx = next
                        return Offset(0f, consumed)
                    }
                    return Offset.Zero
                }

                override fun onPostScroll(
                    consumed: Offset,
                    available: Offset,
                    source: NestedScrollSource,
                ): Offset {
                    // Expand header after LazyColumn reaches top (finger moving down: available.y >
                    // 0).
                    if (available.y > 0f && headerHeightPx < maxHeader) {
                        val next = (headerHeightPx + available.y).coerceIn(minHeader, maxHeader)
                        val consumedY = next - headerHeightPx
                        headerHeightPx = next
                        return Offset(0f, consumedY)
                    }
                    return Offset.Zero
                }
            }

        val items = List(40) { "Row #$it" }
        headless(widthDp = 300, heightDp = 500, density = 1f) {
                mounts++
                Column(Modifier.fillMaxSize().nestedScroll(conn)) {
                    Box(
                        Modifier.fillMaxWidth().height(160.dp).graphicsLayer {
                            translationY = headerHeightPx - maxHeader
                        }
                    ) {
                        Text("Header", style = Body)
                    }
                    LazyColumn(items, modifier = Modifier.weight(1f)) { label ->
                        Text(label, style = Body, modifier = Modifier.padding(all = 12.dp))
                    }
                }
            }
            .use { app ->
                val lazy = findFirst(app.root) { it is LazyListNode } as LazyListNode
                assertEquals(1, mounts)
                assertEquals(160f, headerHeightPx, 0.01f)
                assertTrue(lazy.layout.atStart)

                // Drag up 180px on the LazyColumn: header collapses 160 -> 56 (104px), LazyColumn
                // scrolls the rest.
                app.drag(fromXDp = 150f, fromYDp = 420f, toXDp = 150f, toYDp = 240f)
                assertEquals(1, mounts, "Nested scroll must never remount")
                assertEquals(56f, headerHeightPx, 0.01f)
                assertTrue(
                    "ty=-104" in app.dump(),
                    "Header layer translation should reflect collapse:\n${app.dump()}",
                )
                assertFalse(
                    lazy.layout.atStart,
                    "LazyColumn should scroll after header finished collapsing",
                )

                // Drag down enough to return LazyColumn to top, then a second drag expands the
                // header via onPostScroll.
                app.drag(fromXDp = 150f, fromYDp = 240f, toXDp = 150f, toYDp = 480f)
                assertTrue(lazy.layout.atStart)
                app.drag(fromXDp = 150f, fromYDp = 240f, toXDp = 150f, toYDp = 420f)
                assertEquals(160f, headerHeightPx, 0.01f)
                assertEquals(1, mounts, "Expanding header must never remount")
            }
    }

    @Test
    fun shortScrollContainerWithNestedScrollAncestorDispatchesWithoutOverscroll() {
        var totalPreY = 0f
        var totalPostY = 0f
        val conn =
            object : NestedScrollConnection {
                override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                    totalPreY += available.y
                    return Offset.Zero
                }

                override fun onPostScroll(
                    consumed: Offset,
                    available: Offset,
                    source: NestedScrollSource,
                ): Offset {
                    totalPostY += available.y
                    return Offset.Zero
                }
            }

        headless(widthDp = 300, heightDp = 400, density = 1f) {
                Box(Modifier.fillMaxSize().nestedScroll(conn)) {
                    VerticalScroll(Modifier.fillMaxSize()) {
                        Box(
                            Modifier.fillMaxWidth().height(100.dp)
                        ) // fits inside 400dp viewport -> maxScrollY = 0
                    }
                }
            }
            .use { app ->
                val scroll = findFirst(app.root) { it.kind == LNode.SCROLL }
                assertEquals(0, scroll.maxScrollY)

                app.drag(fromXDp = 150f, fromYDp = 100f, toXDp = 150f, toYDp = 260f)
                assertTrue(
                    totalPreY > 100f,
                    "Short scroller should still dispatch onPreScroll to ancestors, got $totalPreY",
                )
                assertEquals(totalPreY, totalPostY, 0.5f)
                assertNull(
                    scroll.overscroll,
                    "Non-overflowing scroll container must not overscroll",
                )
            }
    }

    @Test
    fun reversingDragUnwindsActiveOverscrollBeforePreScroll() {
        var preScrollUpSeen = 0f
        val conn =
            object : NestedScrollConnection {
                override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                    if (available.y < 0f) preScrollUpSeen += -available.y
                    return Offset.Zero
                }
            }

        headless(widthDp = 300, heightDp = 400, density = 1f) {
                Box(Modifier.fillMaxSize().nestedScroll(conn)) {
                    VerticalScroll(Modifier.fillMaxSize()) {
                        Box(Modifier.fillMaxWidth().height(1200.dp))
                    }
                }
            }
            .use { app ->
                val scroll = findFirst(app.root) { it.kind == LNode.SCROLL }
                val t0 = android.os.SystemClock.uptimeMillis()
                // Pull down past top to build stretch (ancestor declines downward pull).
                app.host.dispatchTouchEvent(
                    android.view.MotionEvent.obtain(
                        t0,
                        t0,
                        android.view.MotionEvent.ACTION_DOWN,
                        150f,
                        100f,
                        0,
                    )
                )
                app.host.dispatchTouchEvent(
                    android.view.MotionEvent.obtain(
                        t0,
                        t0 + 16,
                        android.view.MotionEvent.ACTION_MOVE,
                        150f,
                        180f,
                        0,
                    )
                )
                app.host.dispatchTouchEvent(
                    android.view.MotionEvent.obtain(
                        t0,
                        t0 + 32,
                        android.view.MotionEvent.ACTION_MOVE,
                        150f,
                        260f,
                        0,
                    )
                )
                val os = assertNotNull(scroll.overscroll)
                val peak = os.startEdge.distance
                assertTrue(peak > 0f)

                // Reverse slightly upward: must unwind stretch without firing preScroll upward yet.
                app.host.dispatchTouchEvent(
                    android.view.MotionEvent.obtain(
                        t0,
                        t0 + 48,
                        android.view.MotionEvent.ACTION_MOVE,
                        150f,
                        230f,
                        0,
                    )
                )
                assertTrue(os.startEdge.distance < peak)
                assertEquals(
                    0f,
                    preScrollUpSeen,
                    0.01f,
                    "Active stretch must unwind before preScroll runs",
                )
                assertEquals(0, scroll.scrollY)

                // Continue dragging upward past full unwind: now preScroll and scroll receive the
                // remainder.
                app.host.dispatchTouchEvent(
                    android.view.MotionEvent.obtain(
                        t0,
                        t0 + 64,
                        android.view.MotionEvent.ACTION_MOVE,
                        150f,
                        40f,
                        0,
                    )
                )
                assertEquals(0f, os.startEdge.distance)
                assertTrue(preScrollUpSeen > 0f && abs(preScrollUpSeen - scroll.scrollY) < 2f)
                app.host.dispatchTouchEvent(
                    android.view.MotionEvent.obtain(
                        t0,
                        t0 + 80,
                        android.view.MotionEvent.ACTION_UP,
                        150f,
                        40f,
                        0,
                    )
                )
            }
    }

    private fun findFirst(node: LNode, predicate: (LNode) -> Boolean): LNode {
        if (predicate(node)) return node
        for (i in 0 until node.childCount) {
            findFirstOrNull(node.child(i), predicate)?.let {
                return it
            }
        }
        throw AssertionError("No matching LNode found")
    }

    private fun findFirstOrNull(node: LNode, predicate: (LNode) -> Boolean): LNode? {
        if (predicate(node)) return node
        for (i in 0 until node.childCount) {
            findFirstOrNull(node.child(i), predicate)?.let {
                return it
            }
        }
        return null
    }

    private fun findAllNodes(node: LNode, predicate: (LNode) -> Boolean): List<LNode> {
        val out = ArrayList<LNode>()
        fun walk(n: LNode) {
            if (predicate(n)) out += n
            for (i in 0 until n.childCount) walk(n.child(i))
        }
        walk(node)
        return out
    }
}
