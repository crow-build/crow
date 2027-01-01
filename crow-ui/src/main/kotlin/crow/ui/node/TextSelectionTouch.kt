package crow.ui.node

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Resources
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.ActionMode
import android.view.HapticFeedbackConstants
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.Magnifier
import crow.signals.flush
import crow.ui.ChangeOrigin
import crow.ui.withChangeOrigin
import kotlin.math.hypot

/**
 * The host's side of text selection: a long press picks a word, dragging on adds words, the handles
 * move either end, and the system's menu offers what to do with it. One selection per window, as on
 * the rest of Android. Created by the first long press on selectable text.
 */
internal class TextSelectionTouch(private val view: CrowView) {
    private var active: TextSelectionController? = null
    private var menu: ActionMode? = null
    private var menuBounds = Rect()

    /** The end that stays put while the other is dragged. */
    private var fixed: TextSelectionController.End? = null

    /** The long-pressed word, while the finger that picked it is still down. */
    private var word: Pair<TextSelectionController.End, TextSelectionController.End>? = null
    private var grabX = 0f
    private var grabY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var magnifier: Magnifier? = null
    private val handler = Handler(Looper.getMainLooper())

    val isSelecting: Boolean
        get() = active != null

    /** Whether the touch in progress is moving the selection. */
    val isDragging: Boolean
        get() = fixed != null || word != null

    private val density: Float
        get() = view.resources.displayMetrics.density

    private val followSelection: () -> Unit = {
        val selection = active
        if (selection != null) {
            // The text can change or leave (a streaming reply, a list row scrolled away) without
            // telling the selection. Clearing writes state, which a draw must not.
            if (!selection.revalidate()) handler.post { selection.clear(byPerson = false) }
            else {
                if (revealPending) {
                    revealPending = false
                    handler.post { if (active === selection) selection.scrollToSelection(view) }
                }
                val now = Rect()
                if (selection.bounds(now) && now != menuBounds) {
                    menuBounds = now
                    menu?.invalidateContentRect()
                }
            }
        }
    }

    /** The magnifier copies what's on screen, so the new highlight only shows a frame later. */
    private val refreshMagnifier = Runnable {
        if (Build.VERSION.SDK_INT >= 28 && isDragging) magnifier?.update()
    }

    private var scrollPosted = false

    /**
     * One step of scrolling while a dragged end is held near the edge. On the frame clock, as a
     * fling is, so the list is laid out at its new place in the same frame.
     */
    private val scrollFrame: (Long) -> Unit = {
        scrollPosted = false
        val by = if (isDragging) edgeScroll() else 0
        val scroller = if (by != 0) scroller() else null
        if (scroller != null) {
            view.scrollForDrag(scroller, by)
            moveTo(lastX, lastY)
            requestScroll()
        }
    }

    private fun requestScroll() {
        if (scrollPosted || edgeScroll() == 0) return
        scrollPosted = true
        val clock = crow.motion.Motion.clock
        if (clock != null) clock.requestFrame(scrollFrame)
        else view.postOnAnimation { scrollFrame(0L) }
    }

    /** A scroll to the selection that waits for the layout its place depends on. */
    private var revealPending = false

    /**
     * Scrolls to [selection], which the app just made. Text in a list row that was scrolled to in
     * the same go is measured but not placed yet: then it happens after the frame that places it.
     */
    fun reveal(selection: TextSelectionController) {
        if (view.isLayoutRequested) {
            revealPending = true
            view.invalidate()
        } else {
            selection.scrollToSelection(view)
        }
    }

    fun activate(selection: TextSelectionController) {
        if (active === selection) return
        active?.clear(byPerson = false)
        active = selection
        view.beforeDraw += followSelection
    }

    fun deactivate(selection: TextSelectionController) {
        if (active !== selection) return
        endDrag()
        active = null
        revealPending = false
        view.beforeDraw -= followSelection
        hideMenu()
    }

    fun clear() {
        val selection = active ?: return
        withChangeOrigin(ChangeOrigin.Person) { selection.clear(byPerson = true) }
        flush()
    }

    // --- Touch ----------------------------------------------------------------------------

    /**
     * A finger went down at ([x], [y]), over [hit] (what a tap there would press). True when it
     * took a handle: the rest of the touch comes to [move] and [up].
     */
    fun down(x: Float, y: Float, hit: LNode?): Boolean {
        val selection = active ?: return false
        // A handle that scrolled under a bar isn't there to be taken.
        if (hit != null && !related(hit, selection.container)) return false
        val at = FloatArray(3)
        var taken: Boolean? = null
        var nearest = SelectionHandles.reach(density)
        for (isStart in booleanArrayOf(true, false)) {
            if (!selection.handle(isStart, density, at)) continue
            val distance = hypot(x - at[0], y - at[1])
            if (distance <= nearest) {
                nearest = distance
                taken = isStart
                // The finger is on the handle, the point it moves is on the text above it.
                grabX = SelectionHandles.centerX(at[0], at[2], hangsLeft = isStart) - x
                grabY = at[1] - at[2] - 1f - lineHalf(selection, isStart) - y
            }
        }
        val isStart = taken ?: return false
        fixed = if (isStart) selection.end else selection.start
        lastX = x
        lastY = y
        hideMenu()
        return true
    }

    private fun lineHalf(selection: TextSelectionController, isStart: Boolean): Float {
        val end = (if (isStart) selection.start else selection.end) ?: return 0f
        return end.node.style.lineHeight / 2f
    }

    private fun related(a: LNode, b: LNode): Boolean = isInside(a, b) || isInside(b, a)

    private fun isInside(node: LNode, ancestor: LNode): Boolean {
        var at: LNode? = node
        while (at != null) {
            if (at === ancestor) return true
            at = at.parent
        }
        return false
    }

    /** A long press at ([x], [y]) on [selection]'s text. False when there's no word there. */
    fun longPress(selection: TextSelectionController, x: Float, y: Float): Boolean {
        val at = selection.endAt(x, y) ?: return false
        val picked = selection.wordAt(at) ?: return false
        withChangeOrigin(ChangeOrigin.Person) {
            selection.select(picked.first, picked.second, byPerson = true)
            selection.onWordSelected?.invoke(selection.text())
        }
        flush()
        view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        hideMenu()
        word = picked
        grabX = 0f
        grabY = 0f
        lastX = x
        lastY = y
        return true
    }

    /**
     * Selects all of [node]'s text and offers the menu: a long press without a finger (TalkBack).
     */
    fun selectNode(selection: TextSelectionController, node: TextNode): Boolean {
        val from = TextSelectionController.End(node, 0)
        val to = TextSelectionController.End(node, node.text.length)
        withChangeOrigin(ChangeOrigin.Person) { selection.select(from, to, byPerson = true) }
        flush()
        if (active !== selection) return false
        showMenu()
        return true
    }

    fun move(x: Float, y: Float) {
        lastX = x
        lastY = y
        moveTo(x, y)
        requestScroll()
    }

    private fun moveTo(x: Float, y: Float) {
        val selection = active ?: return
        val at = selection.endAt(x + grabX, y + grabY) ?: return
        val changed =
            withChangeOrigin(ChangeOrigin.Person) {
                val held = fixed
                val first = word
                if (held != null) {
                    val order = selection.compare(at, held)
                    when {
                        // Something always stays selected.
                        order == 0 -> false
                        order < 0 -> selection.select(at, held, byPerson = true)
                        else -> selection.select(held, at, byPerson = true)
                    }
                } else if (first != null) {
                    // Whole words, from the one first pressed.
                    val here = selection.wordAt(at)
                    when {
                        selection.compare(at, first.first) < 0 ->
                            selection.select(here?.first ?: at, first.second, byPerson = true)
                        selection.compare(at, first.second) > 0 ->
                            selection.select(first.first, here?.second ?: at, byPerson = true)
                        else -> selection.select(first.first, first.second, byPerson = true)
                    }
                } else {
                    false
                }
            }
        if (changed) {
            flush()
            if (Build.VERSION.SDK_INT >= 27) {
                view.performHapticFeedback(HapticFeedbackConstants.TEXT_HANDLE_MOVE)
            }
        }
        magnify(selection, at, x)
    }

    fun up() {
        if (!isDragging) return
        endDrag()
        if (active != null) showMenu()
    }

    private fun endDrag() {
        fixed = null
        word = null
        if (Build.VERSION.SDK_INT >= 28) magnifier?.dismiss()
        active?.hiddenHandle = null
    }

    /** Shows the line being pointed at above the finger that covers it. */
    private fun magnify(
        selection: TextSelectionController,
        at: TextSelectionController.End,
        x: Float,
    ) {
        if (Build.VERSION.SDK_INT < 28 || !view.isHardwareAccelerated) return
        if (!selection.isActive) return
        val glass =
            magnifier
                ?: (if (Build.VERSION.SDK_INT >= 29) Magnifier.Builder(view).build()
                    else @Suppress("DEPRECATION") Magnifier(view))
                    .also { magnifier = it }
        val pos = IntArray(2)
        val edge = FloatArray(3)
        at.node.positionInRoot(pos)
        at.node.selectionEdge(at.offset, at == selection.end, edge)
        val left = pos[0].toFloat()
        val right = left + at.node.measuredWidth
        selection.hiddenHandle = at
        view.removeCallbacks(refreshMagnifier)
        view.postOnAnimation(refreshMagnifier)
        glass.show((x + grabX).coerceIn(left, right), pos[1] + (edge[1] + edge[2]) / 2f)
    }

    // --- Scrolling while dragging ----------------------------------------------------------

    private fun scroller(): LNode? {
        var at = active?.container
        while (at != null) {
            if (at.isScrollContainer && !at.scrollsHorizontally) return at
            at = at.parent
        }
        return null
    }

    /**
     * How far to scroll this frame: faster the nearer the finger is to the edge, 0 away from it.
     */
    private fun edgeScroll(): Int {
        val scroller = scroller() ?: return 0
        val pos = IntArray(2)
        scroller.positionInRoot(pos)
        val list = scroller as? LazyListNode
        // Content padding is where a list's bars are, which cover the text just as its edge does.
        val top = maxOf(pos[1], 0) + (list?.padTop ?: 0)
        val bottom = minOf(pos[1] + scroller.measuredHeight, view.height) - (list?.padBottom ?: 0)
        val zone = EDGE_DP * density
        val by =
            when {
                lastY < top + zone -> -(top + zone - lastY)
                lastY > bottom - zone -> lastY - (bottom - zone)
                else -> return 0
            }
        val step = (by / zone).coerceIn(-1.5f, 1.5f) * MAX_STEP_DP * density
        val whole = if (step < 0) minOf(step.toInt(), -1) else maxOf(step.toInt(), 1)
        return if (scroller.canScroll(whole)) whole else 0
    }

    // --- The menu -------------------------------------------------------------------------

    private fun hideMenu() {
        val mode = menu ?: return
        menu = null
        mode.finish()
    }

    fun showMenu() {
        hideMenu()
        active?.bounds(menuBounds)
        menu = view.startActionMode(callback, ActionMode.TYPE_FLOATING)
    }

    /** Runs the menu's item [id] on the selection. False when it isn't one of ours. */
    fun act(id: Int): Boolean {
        val selection = active ?: return false
        when (id) {
            android.R.id.copy -> {
                copy(selection.text())
                clear()
            }
            android.R.id.selectAll -> {
                withChangeOrigin(ChangeOrigin.Person) { selection.selectAll(byPerson = true) }
                flush()
                menu?.invalidateContentRect()
            }
            android.R.id.shareText -> {
                val send =
                    Intent(Intent.ACTION_SEND)
                        .setType("text/plain")
                        .putExtra(Intent.EXTRA_TEXT, selection.text())
                start(Intent.createChooser(send, null))
                clear()
            }
            else -> return false
        }
        return true
    }

    private fun copy(text: String) {
        val clipboard =
            view.context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        clipboard.setPrimaryClip(ClipData.newPlainText(null, text))
    }

    private fun start(intent: Intent) {
        try {
            view.context.startActivity(intent)
        } catch (_: android.content.ActivityNotFoundException) {
            // The app that offered to take the text is gone since the menu opened.
        }
    }

    private val callback =
        object : ActionMode.Callback2() {
            override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
                menu.add(0, android.R.id.copy, 0, android.R.string.copy)
                menu.add(0, android.R.id.shareText, 1, systemLabel("share", "Share"))
                menu.add(0, android.R.id.selectAll, 2, android.R.string.selectAll)
                addTextActions(menu)
                return true
            }

            override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean = false

            override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
                if (act(item.itemId)) return true
                val action = item.intent ?: return false
                val text = active?.text() ?: return false
                start(action.putExtra(Intent.EXTRA_PROCESS_TEXT, text))
                clear()
                return true
            }

            override fun onDestroyActionMode(mode: ActionMode) {
                // Closed by the person or the system, not by us for a drag: the selection goes too.
                if (menu === mode) {
                    menu = null
                    clear()
                }
            }

            override fun onGetContentRect(mode: ActionMode, host: View, out: Rect) {
                if (active?.bounds(out) != true) return super.onGetContentRect(mode, host, out)
                // Room for the handles, so the menu never covers them when it goes below.
                out.bottom += (2 * SelectionHandles.radius(density)).toInt()
            }
        }

    /** What other apps offer to do with text (Translate, a dictionary), as in any other app. */
    private fun addTextActions(menu: Menu) {
        val packages = view.context.packageManager
        val query = Intent(Intent.ACTION_PROCESS_TEXT).setType("text/plain")
        @Suppress("DEPRECATION")
        for ((i, found) in packages.queryIntentActivities(query, 0).withIndex()) {
            val activity = found.activityInfo ?: continue
            if (!activity.exported && activity.packageName != view.context.packageName) continue
            menu.add(1, Menu.NONE, 100 + i, found.loadLabel(packages)).intent =
                Intent(query)
                    .setClassName(activity.packageName, activity.name)
                    .putExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true)
        }
    }

    /** One of Android's own labels it has no public id for, in the person's language. */
    private fun systemLabel(name: String, fallback: String): String {
        val system = Resources.getSystem()
        val id = system.getIdentifier(name, "string", "android")
        return if (id != 0) view.resources.getString(id) else fallback
    }

    private companion object {
        private const val EDGE_DP = 40f
        private const val MAX_STEP_DP = 10f
    }
}
