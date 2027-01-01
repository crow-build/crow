package crow.ui.node

import android.graphics.Canvas
import android.graphics.Paint
import android.os.SystemClock
import android.text.InputType
import android.text.TextDirectionHeuristics
import crow.runtime.OffsetMapping
import crow.runtime.OutputTransformation
import crow.runtime.PasswordTransformation
import crow.runtime.TextState

/**
 * Editable text field container node (RFC §10).
 *
 * Hosts an editable [textNode] displaying [state]'s text (optionally passed through
 * [outputTransformation] while [state] and the IME retain the original buffer), an optional inert
 * [placeholderNode] shown when [state]'s text is empty, and draw-phase rendering for the selection
 * highlight, IME composing underline, and blinking caret mapped through [offsetMapping]. When
 * [singleLine] is `true`, scrolls horizontally during placement to keep the caret visible.
 *
 * Automatically marks itself focusable on construction. Keyboard, IME, and pointer input are routed
 * here by [CrowView] while [isFocused] is `true`. Main-thread only.
 *
 * @param style Initial [TextNodeStyle] applied to [textNode].
 */
public class TextFieldNode constructor(style: TextNodeStyle) : LNode(TEXT_FIELD) {
    /** The text being shown (editable layout: offsets map to positions). */
    public val textNode: TextNode =
        TextNode("", style).also {
            it.editable = true
            append(it)
        }

    /** The edited text. Set by the text field component. */
    public var state: TextState? = null
        set(value) {
            field = value
            syncText()
        }

    /**
     * Display-only transformation applied before shaping and drawing [textNode] (password bullets,
     * phone grouping); [state] and the IME always keep the original text.
     */
    public var outputTransformation: OutputTransformation? = null
        set(value) {
            if (field === value) return
            field = value
            syncText()
            notifyAccessibilityChange()
        }

    /** Maps offsets between [state]'s original text and [textNode]'s transformed display text. */
    public var offsetMapping: OffsetMapping = OffsetMapping.Identity
        internal set

    /** Optional subtree shown while [state]'s text is empty. */
    public var placeholderNode: LNode? = null
        set(value) {
            if (field === value) return
            field?.let { remove(it) }
            field = value
            if (value != null) {
                value.isInert = true
                value.isHidden = state?.text?.isNotEmpty() == true
                if (value.parent !== this) append(value)
            }
            if (!neverMeasured) invalidateLayout()
        }

    /** One line, scrolling horizontally (true), or wrapping lines (false). */
    public var singleLine: Boolean = true
        set(value) {
            if (field == value) return
            field = value
            invalidateLayout()
        }

    /** Android `EditorInfo.inputType` bitmask reported to the IME when focused. */
    public var inputType: Int = android.text.InputType.TYPE_CLASS_TEXT

    /**
     * Android `EditorInfo.imeOptions` bitmask (for example `IME_ACTION_DONE` or `IME_ACTION_NEXT`)
     * reported to the IME.
     */
    public var imeOptions: Int = android.view.inputmethod.EditorInfo.IME_ACTION_DONE

    /**
     * Whether this field holds a secret ([PasswordTransformation] or a password [inputType],
     * including a visible-password one, as `TextView` counts it): copy and cut are disabled while
     * paste stays, and accessibility services report `isPassword` and never read the text. Tools
     * that read the node tree (the dev agent, inspectors) must redact a field where this is true.
     */
    public val isPassword: Boolean
        get() =
            outputTransformation is PasswordTransformation ||
                // PasswordTransformation's companion delegates to an instance rather than
                // subclassing it.
                outputTransformation === PasswordTransformation ||
                isPasswordInputType(inputType)

    /**
     * The [inputType] the keyboard is told. A field that is only masked on screen is a password to
     * it too: a plain text field's words show in its suggestions.
     */
    internal val keyboardInputType: Int
        get() {
            if (!isPassword || isPasswordInputType(inputType)) return inputType
            val plain =
                inputType and
                    (android.text.InputType.TYPE_MASK_VARIATION or
                            android.text.InputType.TYPE_TEXT_FLAG_AUTO_CORRECT)
                        .inv()
            return when (inputType and android.text.InputType.TYPE_MASK_CLASS) {
                android.text.InputType.TYPE_CLASS_TEXT ->
                    plain or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
                android.text.InputType.TYPE_CLASS_NUMBER ->
                    plain or android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD
                else -> inputType // a phone pad has no password form, and no suggestions
            }
        }

    /** Called with the IME action (Done, Next, Search, …); returns whether it was handled. */
    public var onImeAction: ((action: Int) -> Boolean)? = null
        set(value) {
            field = value
            if (value != null) captureHandlerOwner()
        }

    /**
     * The caret's color; [TextNode.COLOR_UNSPECIFIED] (the default) draws it in the text's color.
     */
    public var caretColor: Int = TextNode.COLOR_UNSPECIFIED

    /**
     * The selection highlight; unspecified (the default) is the text's color at a quarter opacity.
     */
    public var selectionColor: Int = TextNode.COLOR_UNSPECIFIED

    /**
     * Whether draggable teardrop selection handles are drawn while focused with a non-empty
     * selection.
     */
    public var showSelectionHandles: Boolean = true
        set(value) {
            if (field == value) return
            field = value
            if (!neverMeasured) invalidateDraw()
        }

    /** Optional color for selection handles; defaults to [caretColor] (or the text's color). */
    public var selectionHandleColor: Int = TextNode.COLOR_UNSPECIFIED

    /** Whether this field has focus (caret blinking, input arriving). */
    public var isFocused: Boolean = false
        internal set(value) {
            if (field == value) return
            field = value
            restartBlink()
            invalidateDraw()
        }

    /**
     * How far the line is moved left of the content's edge: positive once it's scrolled, negative
     * when it fits and is centered or at the end.
     */
    private var textScrollX = 0
    private var blinkStart = 0L

    init {
        setFocusable()
        set(F_PROMOTE, true) // a layer of its own, so the blinking caret redraws nothing else
    }

    internal fun syncText() {
        val s = state ?: return
        val raw = s.text
        placeholderNode?.isHidden = raw.isNotEmpty()
        val transform = outputTransformation
        if (transform == null) {
            offsetMapping = OffsetMapping.Identity
            textNode.setText(raw)
        } else {
            val out = transform.transform(raw)
            offsetMapping = out.offsetMapping
            textNode.setText(out.text)
        }
    }

    private fun toTransformed(originalOffset: Int): Int {
        val rawLen = state?.text?.length ?: 0
        val clamped = originalOffset.coerceIn(0, rawLen)
        return offsetMapping.originalToTransformed(clamped).coerceIn(0, textNode.text.length)
    }

    private fun toOriginal(transformedOffset: Int): Int {
        val rawLen = state?.text?.length ?: 0
        val clamped = transformedOffset.coerceIn(0, textNode.text.length)
        return offsetMapping.transformedToOriginal(clamped).coerceIn(0, rawLen)
    }

    /**
     * Called when the text, selection or composition changed: updates display text, restarts blink,
     * keeps the caret visible.
     */
    public fun stateChanged() {
        syncText()
        restartBlink()
        invalidateLayout() // the caret may need scrolling into view
    }

    /**
     * Updates the field's text style (draw phase when only the color changed, else layout phase).
     */
    internal fun setTextStyle(value: TextNodeStyle) {
        val oldColor = textNode.color
        textNode.setStyle(value)
        if (textNode.color != oldColor && state?.composition != null && !neverMeasured)
            invalidateDraw()
    }

    /** Updates the content color for [textNode] (`LocalContentColor`, draw phase only). */
    internal fun setContentColor(value: Int) {
        val oldColor = textNode.color
        textNode.setContentColor(value)
        if (textNode.color != oldColor && state?.composition != null && !neverMeasured)
            invalidateDraw()
    }

    private fun restartBlink() {
        blinkStart = SystemClock.uptimeMillis()
    }

    override fun intrinsicContentWidth(max: Boolean, maxHeight: Int): Int {
        var w =
            if (max) textNode.maxIntrinsicWidth(INFINITE) else textNode.minIntrinsicWidth(INFINITE)
        placeholderNode?.let { p ->
            val pw = if (max) p.maxIntrinsicWidth(maxHeight) else p.minIntrinsicWidth(maxHeight)
            if (pw > w) w = pw
        }
        return w
    }

    override fun intrinsicContentHeight(max: Boolean, maxWidth: Int): Int {
        val textW = if (singleLine) INFINITE else maxWidth
        var h = if (max) textNode.maxIntrinsicHeight(textW) else textNode.minIntrinsicHeight(textW)
        placeholderNode?.let { p ->
            val ph = if (max) p.maxIntrinsicHeight(maxWidth) else p.minIntrinsicHeight(maxWidth)
            if (ph > h) h = ph
        }
        return h
    }

    override fun measureContent(maxWidth: Int, maxHeight: Int) {
        textNode.measure(if (singleLine) INFINITE else maxWidth, INFINITE)
        var w = minOf(textNode.measuredWidth, maxWidth)
        var h = textNode.measuredHeight
        placeholderNode?.let { p ->
            p.measure(maxWidth, maxHeight)
            w = maxOf(w, minOf(p.measuredWidth, maxWidth))
            h = maxOf(h, p.measuredHeight)
        }
        contentWidth = w
        contentHeight = h
    }

    override fun placeCustomChildren(left: Int, top: Int) {
        val inner = measuredWidth - left - contentInsetRight
        if (singleLine) {
            val room = inner - CARET_WIDTH - textNode.measuredWidth
            if (room >= 0) {
                // It all fits: place the line as Text would, by its alignment and direction.
                textScrollX = -(room * alignedFraction()).toInt()
            } else keepCaretVisible(inner)
        } else {
            textScrollX = 0
        }
        textNode.moveTo(left - textScrollX, top)
        textNode.place()
        placeholderNode?.let { p ->
            p.moveTo(left, top)
            p.place()
        }
    }

    /** Scrolls a line longer than the [inner] width so the caret is inside it. */
    private fun keepCaretVisible(inner: Int) {
        val caret = textNode.caretX(toTransformed(state?.selection?.end ?: 0)).toInt()
        if (caret - textScrollX > inner - CARET_WIDTH) textScrollX = caret - inner + CARET_WIDTH
        if (caret < textScrollX) textScrollX = caret
        textScrollX = textScrollX.coerceIn(0, textNode.measuredWidth - inner + CARET_WIDTH)
    }

    /**
     * How much of the free width goes left of a line that fits: none at the left edge, half when
     * centered. Start is the right edge in an RTL layout and for a right-to-left text.
     */
    private fun alignedFraction(): Float {
        val text = textNode.text
        val startRight =
            effectiveRtl() || TextDirectionHeuristics.FIRSTSTRONG_LTR.isRtl(text, 0, text.length)
        return when (textNode.style.align) {
            TextNodeStyle.ALIGN_CENTER -> 0.5f
            TextNodeStyle.ALIGN_END -> if (startRight) 0f else 1f
            else -> if (startRight) 1f else 0f
        }
    }

    /** The text offset (in [state]'s original text) at ([x], [y]) in this node's coordinates. */
    public fun offsetAt(x: Int, y: Int): Int =
        toOriginal(
            textNode.offsetAt(
                (x - contentInsetLeft + textScrollX).toFloat(),
                (y - contentInsetTop).toFloat(),
            )
        )

    /**
     * Writes the caret's position and vertical span in this node's coordinates into [out] (used for
     * context menus and IME cursor-anchor reporting).
     *
     * [out] must have length at least 3: `out[0]` receives the caret X coordinate, `out[1]` the
     * line top Y coordinate, and `out[2]` the line bottom Y coordinate (all in pixels). Main-thread
     * only.
     */
    public fun caretBounds(out: IntArray) {
        val offset = toTransformed(state?.selection?.end ?: 0)
        val line = textNode.lineOf(offset)
        out[0] = contentInsetLeft - textScrollX + textNode.caretX(offset).toInt()
        out[1] = contentInsetTop + textNode.lineTop(line)
        out[2] = contentInsetTop + textNode.lineBottom(line)
    }

    /**
     * Writes the teardrop selection handle geometry into [out] (`out[0] = centerX`, `out[1] =
     * centerY`, `out[2] = radiusPx`) in this node's coordinates. Returns `false` when handles are
     * disabled, the field is unfocused, or the current selection is collapsed.
     */
    public fun selectionHandleBounds(startHandle: Boolean, out: IntArray): Boolean {
        val s = state ?: return false
        val sel = s.selection
        if (!showSelectionHandles || !isFocused || sel.collapsed) return false
        val offset = toTransformed(if (startHandle) sel.min else sel.max)
        val line = textNode.lineOf(offset)
        val density = hostOf(this)?.resources?.displayMetrics?.density ?: 1f
        val radius = SelectionHandles.radius(density).toInt()
        val edge = contentInsetLeft - textScrollX + textNode.caretX(offset)
        val cx =
            SelectionHandles.centerX(edge, radius.toFloat(), handleHangsLeft(startHandle)).toInt()
        val cy = contentInsetTop + textNode.lineBottom(line) + radius
        out[0] = cx
        out[1] = cy
        out[2] = radius
        return true
    }

    /**
     * Hit-tests ([x], [y]) in this node's coordinates against the active start/end selection
     * handles, returning [HANDLE_START], [HANDLE_END], or [HANDLE_NONE].
     */
    public fun hitTestSelectionHandle(x: Int, y: Int): Int {
        val bounds = IntArray(3)
        val density = hostOf(this)?.resources?.displayMetrics?.density ?: 1f
        val reach = SelectionHandles.reach(density).toLong()
        var bestHandle = HANDLE_NONE
        var bestDistSq = Long.MAX_VALUE
        for (handle in intArrayOf(HANDLE_START, HANDLE_END)) {
            if (!selectionHandleBounds(startHandle = handle == HANDLE_START, bounds)) continue
            val dx = (x - bounds[0]).toLong()
            val dy = (y - bounds[1]).toLong()
            val distSq = dx * dx + dy * dy
            if (distSq <= reach * reach && distSq < bestDistSq) {
                bestDistSq = distSq
                bestHandle = handle
            }
        }
        return bestHandle
    }

    /**
     * Updates the active selection range while dragging [handle] ([HANDLE_START] or [HANDLE_END])
     * to ([x], [y]) in this node's coordinates. Returns the active handle ID (which may swap if
     * dragged across the opposite handle), or [HANDLE_NONE] if no state is attached.
     */
    public fun dragSelectionHandle(handle: Int, x: Int, y: Int): Int {
        val s = state ?: return HANDLE_NONE
        if (handle != HANDLE_START && handle != HANDLE_END) return HANDLE_NONE
        val sel = s.selection
        val min = sel.min
        val max = sel.max
        // Offset y upward by handle radius so the user's finger points cleanly at the text line
        // above the teardrop.
        val density = hostOf(this)?.resources?.displayMetrics?.density ?: 1f
        val radius = SelectionHandles.radius(density)
        val targetY = y - radius.toInt()
        // The finger is on the handle's middle, beside the edge it moves.
        val hangsLeft = handleHangsLeft(startHandle = handle == HANDLE_START)
        val targetX = if (hangsLeft) x + radius.toInt() else x - radius.toInt()
        val moved = offsetAt(targetX, targetY).coerceIn(0, s.text.length)
        var activeHandle = handle
        val newStart: Int
        val newEnd: Int
        if (handle == HANDLE_START) {
            if (moved <= max) {
                newStart = moved
                newEnd = max
            } else {
                newStart = max
                newEnd = moved
                activeHandle = HANDLE_END
            }
        } else {
            if (moved >= min) {
                newStart = min
                newEnd = moved
            } else {
                newStart = moved
                newEnd = min
                activeHandle = HANDLE_START
            }
        }
        if (newStart != sel.start || newEnd != sel.end) {
            s.edit { select(newStart, newEnd) }
            stateChanged()
        }
        return activeHandle
    }

    /** Selects all text in [state]. Returns `true` when non-empty text was selected. */
    public fun selectAll(): Boolean {
        val s = state ?: return false
        if (s.text.isEmpty()) return false
        s.edit { select(0, length) }
        stateChanged()
        return true
    }

    /** Copies the currently selected text to Android's clipboard (disabled for password fields). */
    public fun copySelection(context: android.content.Context): Boolean {
        if (isPassword) return false
        val s = state ?: return false
        val sel = s.selection
        if (sel.collapsed) return false
        val selected = s.text.substring(sel.min, sel.max)
        val cm =
            context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                as? android.content.ClipboardManager ?: return false
        cm.setPrimaryClip(android.content.ClipData.newPlainText(null, selected))
        return true
    }

    /**
     * Cuts the currently selected text to Android's clipboard (disabled for password or disabled
     * fields).
     */
    public fun cutSelection(context: android.content.Context): Boolean {
        if (isPassword || !isEnabled) return false
        val s = state ?: return false
        val sel = s.selection
        if (sel.collapsed) return false
        if (!copySelection(context)) return false
        s.edit { replace(sel.min, sel.max, "") }
        stateChanged()
        return true
    }

    /**
     * Pastes plain text from Android's clipboard at the current selection (disabled when
     * `!isEnabled`).
     */
    public fun paste(context: android.content.Context): Boolean {
        if (!isEnabled) return false
        val s = state ?: return false
        val cm =
            context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                as? android.content.ClipboardManager ?: return false
        val clip =
            cm.primaryClip
                ?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)
                ?.coerceToText(context)
                ?.toString() ?: return false
        val sel = s.selection
        s.edit { replace(sel.min, sel.max, clip) }
        stateChanged()
        return true
    }

    override fun drawContent(canvas: Canvas, ox: Float, oy: Float) {
        val s = state ?: return
        val x0 = ox + contentInsetLeft - textScrollX
        val y0 = oy + contentInsetTop
        val sel = s.selection
        if (!sel.collapsed && isFocused) {
            val start = toTransformed(sel.min)
            val end = toTransformed(sel.max)
            paint.color =
                if (selectionColor != TextNode.COLOR_UNSPECIFIED) selectionColor
                else (textNode.color and 0x00FFFFFF) or 0x40000000
            highlight(canvas, x0, y0, minOf(start, end), maxOf(start, end), underline = false)
            if (showSelectionHandles) {
                drawSelectionHandles(canvas, ox, oy)
            }
        }
        s.composition?.let {
            val start = toTransformed(it.min)
            val end = toTransformed(it.max)
            paint.color = textNode.color
            highlight(canvas, x0, y0, minOf(start, end), maxOf(start, end), underline = true)
        }
        if (isFocused && sel.collapsed) {
            val now = SystemClock.uptimeMillis()
            val phase = (now - blinkStart) % (BLINK_MILLIS * 2)
            if (phase < BLINK_MILLIS) {
                val caret = toTransformed(sel.end)
                val line = textNode.lineOf(caret)
                val x = x0 + textNode.caretX(caret)
                paint.color =
                    if (caretColor != TextNode.COLOR_UNSPECIFIED) caretColor else textNode.color
                DrawReach.current?.add(
                    canvas,
                    x,
                    y0 + textNode.lineTop(line),
                    x + CARET_WIDTH,
                    y0 + textNode.lineBottom(line),
                )
                canvas.drawRect(
                    x,
                    y0 + textNode.lineTop(line),
                    x + CARET_WIDTH,
                    y0 + textNode.lineBottom(line),
                    paint,
                )
            }
            hostOf(this)?.redrawLater(this, BLINK_MILLIS - phase % BLINK_MILLIS)
        }
    }

    // Selection rectangles (or a composition underline), line by line.
    private fun highlight(
        canvas: Canvas,
        x0: Float,
        y0: Float,
        start: Int,
        end: Int,
        underline: Boolean,
    ) {
        val first = textNode.lineOf(start)
        val last = textNode.lineOf(end)
        for (line in first..last) {
            val from = if (line == first) textNode.caretX(start) else 0f
            val to = if (line == last) textNode.caretX(end) else textNode.measuredWidth.toFloat()
            val top = y0 + textNode.lineTop(line)
            val bottom = y0 + textNode.lineBottom(line)
            DrawReach.current?.add(canvas, x0 + minOf(from, to), top, x0 + maxOf(from, to), bottom)
            if (underline) canvas.drawRect(x0 + from, bottom - UNDERLINE, x0 + to, bottom, paint)
            else canvas.drawRect(x0 + from, top, x0 + to, bottom, paint)
        }
    }

    private fun drawSelectionHandles(canvas: Canvas, ox: Float, oy: Float) {
        val handleColor =
            when {
                selectionHandleColor != TextNode.COLOR_UNSPECIFIED -> selectionHandleColor
                caretColor != TextNode.COLOR_UNSPECIFIED -> caretColor
                else -> textNode.color
            }
        val b = IntArray(3)
        for (startHandle in booleanArrayOf(true, false)) {
            if (!selectionHandleBounds(startHandle, b)) continue
            SelectionHandles.draw(
                canvas,
                ox + b[0],
                oy + b[1],
                b[2].toFloat(),
                handleHangsLeft(startHandle),
                handleColor,
            )
        }
    }

    /** The start handle hangs left of its edge and the end handle right, mirrored in RTL text. */
    private fun handleHangsLeft(startHandle: Boolean): Boolean =
        startHandle != textNode.isParagraphRtl

    public companion object {
        /** No selection handle hit. */
        public const val HANDLE_NONE: Int = 0

        /** Leading (start) selection handle. */
        public const val HANDLE_START: Int = 1

        /** Trailing (end) selection handle. */
        public const val HANDLE_END: Int = 2

        private const val CARET_WIDTH = 4
        private const val UNDERLINE = 3f
        private const val BLINK_MILLIS = 500L
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

        private fun isPasswordInputType(inputType: Int): Boolean {
            val cls = inputType and android.text.InputType.TYPE_MASK_CLASS
            val variation = inputType and android.text.InputType.TYPE_MASK_VARIATION
            return (cls == android.text.InputType.TYPE_CLASS_TEXT &&
                (variation == android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                    variation == android.text.InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD ||
                    variation == android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)) ||
                (cls == android.text.InputType.TYPE_CLASS_NUMBER &&
                    variation == android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD)
        }
    }
}
