package crow.ui.node

import android.graphics.Canvas
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider

/**
 * An [LNode] that embeds a real Android [View] (`EditText`, `WebView`, `MapView`, `ComposeView`)
 * inside a [CrowView] (`ViewGroup`).
 *
 * The child view is attached to the host eagerly at mount (never lazily inside measure), measured
 * with [View.MeasureSpec]s derived from Crow UI's constraints, laid out in host-relative
 * coordinates (tracking enclosing scroll offsets), drawn in exact tree order through
 * [CrowView.drawNativeChildInTree] so Crow overlays and modal scrims paint above it, and stitched
 * into [NodeAccessibilityProvider] so TalkBack traverses it in visual order.
 */
internal class NativeViewNode(val view: View) : LNode(BOX) {
    private var attachedHost: CrowView? = null
    private var a11yHost: CrowView? = null
    private var a11yParentId: Int = AccessibilityNodeProvider.HOST_VIEW_ID
    private var a11yDelegateInstalled = false

    /** Attaches [view] to [host] eagerly so Compose/WebView/EditText initialize before measure. */
    fun attachToHost(host: CrowView) {
        if (attachedHost === host) return
        detachFromHost()
        attachedHost = host
        host.registerNativeView(this)
        if (view.parent !== host) {
            (view.parent as? android.view.ViewGroup)?.removeView(view)
            host.addView(view)
        }
        syncVisibilityAndA11y()
    }

    /** Detaches [view] from its host on cleanup. */
    fun detachFromHost() {
        val host = attachedHost ?: return
        attachedHost = null
        host.unregisterNativeView(this)
        if (view.parent === host) {
            host.removeView(view)
        }
        if (a11yDelegateInstalled) {
            view.accessibilityDelegate = null
            a11yDelegateInstalled = false
        }
        a11yHost = null
    }

    override fun intrinsicContentWidth(max: Boolean, maxHeight: Int): Int {
        val wSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        val hSpec =
            if (maxHeight == INFINITE) {
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            } else {
                View.MeasureSpec.makeMeasureSpec(maxHeight, View.MeasureSpec.AT_MOST)
            }
        view.measure(wSpec, hSpec)
        return view.measuredWidth
    }

    override fun intrinsicContentHeight(max: Boolean, maxWidth: Int): Int {
        val wSpec =
            if (maxWidth == INFINITE) {
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            } else {
                View.MeasureSpec.makeMeasureSpec(maxWidth, View.MeasureSpec.AT_MOST)
            }
        val hSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        view.measure(wSpec, hSpec)
        return view.measuredHeight
    }

    override fun measureContent(maxWidth: Int, maxHeight: Int) {
        val host = attachedHost ?: findHost()
        if (host != null && attachedHost == null) attachToHost(host)

        val wSpec =
            when {
                width > 0 ->
                    View.MeasureSpec.makeMeasureSpec(
                        width - paddingLeft - paddingRight,
                        View.MeasureSpec.EXACTLY,
                    )
                width == FILL && maxWidth != INFINITE ->
                    View.MeasureSpec.makeMeasureSpec(maxWidth, View.MeasureSpec.EXACTLY)
                maxWidth == INFINITE ->
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                else -> View.MeasureSpec.makeMeasureSpec(maxWidth, View.MeasureSpec.AT_MOST)
            }
        val hSpec =
            when {
                height > 0 ->
                    View.MeasureSpec.makeMeasureSpec(
                        height - paddingTop - paddingBottom,
                        View.MeasureSpec.EXACTLY,
                    )
                height == FILL && maxHeight != INFINITE ->
                    View.MeasureSpec.makeMeasureSpec(maxHeight, View.MeasureSpec.EXACTLY)
                maxHeight == INFINITE ->
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                else -> View.MeasureSpec.makeMeasureSpec(maxHeight, View.MeasureSpec.AT_MOST)
            }
        view.measure(wSpec, hSpec)
        contentWidth = view.measuredWidth
        contentHeight = view.measuredHeight
    }

    /** Positions [view] inside [attachedHost] using this node's absolute host coordinates. */
    fun syncLayout() {
        val host = attachedHost ?: return
        syncVisibilityAndA11y()
        if (view.visibility == View.GONE) return
        var ox = contentInsetLeft
        var oy = contentInsetTop
        var cur: LNode? = this
        while (cur != null) {
            ox += cur.x + cur.offsetX
            oy += cur.y + cur.offsetY
            val p = cur.parent
            if (p != null) {
                if (p.offsetsChildrenY) oy -= p.scrollY
                if (p.offsetsChildrenX) ox -= p.childScrollOffsetX
            }
            cur = p
        }
        val w = (measuredWidth - contentInsetLeft - contentInsetRight).coerceAtLeast(0)
        val h = (measuredHeight - contentInsetTop - contentInsetBottom).coerceAtLeast(0)
        if (view.measuredWidth != w || view.measuredHeight != h) {
            view.measure(
                View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY),
            )
        }
        if (
            view.left != ox ||
                view.top != oy ||
                view.right != ox + w ||
                view.bottom != oy + h ||
                view.isLayoutRequested
        ) {
            view.layout(ox, oy, ox + w, oy + h)
        }
        if (view.parent === host) {
            // Re-sync insets if the child's position changed after layout.
            host.dispatchChildInsetsIfReady(view)
        }
    }

    override fun drawContent(canvas: Canvas, ox: Float, oy: Float) {
        val host = attachedHost ?: findHost()?.also { attachToHost(it) } ?: return
        syncVisibilityAndA11y()
        if (view.visibility != View.VISIBLE) return
        val left = (ox + contentInsetLeft).toInt()
        val top = (oy + contentInsetTop).toInt()
        val w = (measuredWidth - contentInsetLeft - contentInsetRight).coerceAtLeast(0)
        val h = (measuredHeight - contentInsetTop - contentInsetBottom).coerceAtLeast(0)
        if (w <= 0 || h <= 0) return
        // Keep the Android View's layout bounds aligned with its scrolled visual position so touch
        // dispatch and IME cursor anchor info match what is drawn on screen.
        if (
            view.left != left || view.top != top || view.right != left + w || view.bottom != top + h
        ) {
            if (view.measuredWidth != w || view.measuredHeight != h) {
                view.measure(
                    View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY),
                )
            }
            view.layout(left, top, left + w, top + h)
        }
        DrawReach.current?.unknown() // its shadow and its own children, wherever they are
        host.drawNativeChildInTree(view, canvas, left.toFloat(), top.toFloat())
    }

    /**
     * Keeps [view]'s visibility and accessibility importance in sync with ancestor
     * dormant/hidden/inert state.
     */
    fun syncVisibilityAndA11y() {
        var hiddenOrDormant = false
        var inert = false
        var cur: LNode? = this
        while (cur != null) {
            if (cur.isHidden || cur.isDormant || cur.isUnplaced) hiddenOrDormant = true
            if (cur.isInert) inert = true
            cur = cur.parent
        }
        val desiredVisibility = if (hiddenOrDormant) View.GONE else View.VISIBLE
        if (view.visibility != desiredVisibility) view.visibility = desiredVisibility
        val desiredA11y =
            if (hiddenOrDormant || inert) {
                View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            } else {
                View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
            }
        if (view.importantForAccessibility != desiredA11y) {
            view.importantForAccessibility = desiredA11y
        }
    }

    /** Links [view]'s accessibility parent to [host]'s virtual semantic [parentId]. */
    internal fun syncAccessibilityParent(host: CrowView, parentId: Int) {
        a11yHost = host
        a11yParentId = parentId
        if (!a11yDelegateInstalled) {
            a11yDelegateInstalled = true
            view.accessibilityDelegate =
                object : View.AccessibilityDelegate() {
                    override fun onInitializeAccessibilityNodeInfo(
                        v: View,
                        info: AccessibilityNodeInfo,
                    ) {
                        super.onInitializeAccessibilityNodeInfo(v, info)
                        val h = a11yHost ?: return
                        if (a11yParentId == AccessibilityNodeProvider.HOST_VIEW_ID) {
                            info.setParent(h)
                        } else {
                            info.setParent(h, a11yParentId)
                        }
                    }
                }
        }
    }

    private fun findHost(): CrowView? {
        var r: LNode = this
        while (true) r = r.parent ?: break
        return r.host
    }
}
