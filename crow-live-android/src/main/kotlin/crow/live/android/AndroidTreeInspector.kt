package crow.live.android

import android.os.SystemClock
import android.view.MotionEvent
import crow.ui.node.CrowView
import crow.ui.node.LNode
import crow.ui.node.TextFieldNode
import crow.ui.node.TextNode
import org.json.JSONObject

/**
 * Android-side `LiveProtocol` v2 JSON serializers for `LNode` trees, hit-testing, signal graphs,
 * and `.crow-trace` windows (`TOOLING.md §3.2`).
 */
public object AndroidTreeInspector {
    /** Returns a human-readable indented dump of [root] for `crow inspect` and live debugging. */
    public fun dumpTree(root: LNode?): String {
        if (root == null) return "<empty>"
        val sb = StringBuilder()
        fun walk(node: LNode, depth: Int, inSecret: Boolean) {
            if (node.isHiddenFromAgent()) return
            val secret = inSecret || node.isSecretField()
            repeat(depth) { sb.append("  ") }
            sb.append(kindName(node.kind))
            sb.append(" [")
                .append(node.measuredWidth)
                .append('x')
                .append(node.measuredHeight)
                .append(']')
            if (node is TextNode) {
                sb.append(" \"").append(if (secret) REDACTED else node.text).append('"')
            } else if (node is TextFieldNode) {
                sb.append(" text=\"")
                    .append(if (secret) REDACTED else node.state?.text ?: "")
                    .append('"')
                if (secret) sb.append(" secret")
            }
            if (node.onClick != null) sb.append(" clickable")
            sb.append('\n')
            for (i in 0 until node.childCount) walk(node.child(i), depth + 1, secret)
        }
        walk(root, 0, inSecret = false)
        return sb.toString()
    }

    /**
     * Serializes [root] into canonical `LiveProtocol` v2 JSON with optional case-insensitive
     * [filter].
     */
    public fun inspectTreeJson(root: LNode?, filter: String? = null): String {
        if (root == null) return "{\"root\":null,\"nodeCount\":0}"
        val query = filter?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()
        var count = 0

        // A secret's text is never matched either, or a filter could probe it by substring.
        fun matchesSelf(node: LNode, secret: Boolean): Boolean {
            if (query == null) return true
            if (kindName(node.kind).lowercase().contains(query)) return true
            if (node.contentDescription?.lowercase()?.contains(query) == true) return true
            if (secret) return false
            if (node is TextNode && node.text.toString().lowercase().contains(query)) return true
            if (node is TextFieldNode && (node.state?.text ?: "").lowercase().contains(query))
                return true
            return false
        }

        fun subtreeMatches(node: LNode, inSecret: Boolean = false): Boolean {
            if (node.isHiddenFromAgent()) return false
            val secret = inSecret || node.isSecretField()
            if (matchesSelf(node, secret)) return true
            for (i in 0 until node.childCount) {
                if (subtreeMatches(node.child(i), secret)) return true
            }
            return false
        }

        val pos = IntArray(2)
        val sb = StringBuilder(512)

        fun writeNode(node: LNode, path: String, inSecret: Boolean) {
            if (node.isHiddenFromAgent()) return
            val secret = inSecret || node.isSecretField()
            count++
            node.positionInRoot(pos)
            sb.append('{')
            sb.append("\"nodeId\":").append(quoteJson(path)).append(',')
            sb.append("\"kind\":").append(quoteJson(kindName(node.kind))).append(',')
            sb.append("\"bounds\":{")
            sb.append("\"x\":").append(pos[0]).append(',')
            sb.append("\"y\":").append(pos[1]).append(',')
            sb.append("\"width\":").append(node.measuredWidth).append(',')
            sb.append("\"height\":").append(node.measuredHeight).append("},")
            sb.append("\"clickable\":").append(node.onClick != null).append(',')
            sb.append("\"focusable\":").append(node.focusable).append(',')
            sb.append("\"enabled\":").append(node.isEnabled).append(',')
            sb.append("\"visible\":").append(!node.isHidden && !node.isDormant).append(',')
            sb.append("\"clipped\":").append(node.isClipped).append(',')
            sb.append("\"background\":").append(node.background).append(',')
            sb.append("\"role\":").append(node.role).append(',')
            sb.append("\"selected\":").append(node.selected)
            node.contentDescription?.let { desc ->
                sb.append(",\"contentDescription\":").append(quoteJson(desc))
            }
            when (node) {
                is TextNode ->
                    sb.append(",\"text\":")
                        .append(quoteJson(if (secret) REDACTED else node.text.toString()))
                is TextFieldNode -> {
                    sb.append(",\"text\":")
                        .append(quoteJson(if (secret) REDACTED else node.state?.text ?: ""))
                    if (secret) sb.append(",\"secret\":true")
                }
            }
            sb.append(",\"children\":[")
            var emitted = 0
            for (i in 0 until node.childCount) {
                val child = node.child(i)
                if (child.isHiddenFromAgent()) continue
                if (query != null && !subtreeMatches(child, secret)) continue
                if (emitted > 0) sb.append(',')
                writeNode(child, "$path/$i", secret)
                emitted++
            }
            sb.append("]}")
        }

        if (root.isHiddenFromAgent()) {
            return if (query != null) "{\"root\":null,\"nodeCount\":0,\"filter\":${quoteJson(query)}}"
            else "{\"root\":null,\"nodeCount\":0}"
        }
        if (query != null && !subtreeMatches(root)) {
            return "{\"root\":null,\"nodeCount\":0,\"filter\":${quoteJson(query)}}"
        }

        sb.append("{\"root\":")
        writeNode(root, "0", inSecret = false)
        sb.append(",\"nodeCount\":").append(count)
        if (query != null) sb.append(",\"filter\":").append(quoteJson(query))
        sb.append('}')
        return sb.toString()
    }

    /** Maps root-pixel coordinates `([x], [y])` to the deepest hit node and its ancestor chain. */
    public fun hitTestJson(root: LNode?, x: Float, y: Float): String {
        if (root == null) {
            return "{\"hit\":false,\"x\":$x,\"y\":$y,\"nodeId\":null,\"kind\":null,\"ancestors\":[]}"
        }
        val pos = IntArray(2)
        val chain = ArrayList<Triple<String, LNode, IntArray>>()

        fun findDeepest(node: LNode, path: String): Boolean {
            if (node.isHidden || node.isDormant) return false
            node.positionInRoot(pos)
            val nx = pos[0]
            val ny = pos[1]
            val nw = node.measuredWidth
            val nh = node.measuredHeight
            val inside = x >= nx && x <= nx + nw && y >= ny && y <= ny + nh
            if (!inside && node.isClipped) return false

            chain.add(Triple(path, node, intArrayOf(nx, ny, nw, nh)))
            for (i in node.childCount - 1 downTo 0) {
                if (findDeepest(node.child(i), "$path/$i")) return true
            }
            if (inside) return true
            chain.removeAt(chain.lastIndex)
            return false
        }

        val hit = findDeepest(root, "0")
        if (!hit || chain.isEmpty()) {
            return "{\"hit\":false,\"x\":$x,\"y\":$y,\"nodeId\":null,\"kind\":null,\"ancestors\":[]}"
        }
        val deepest = chain.last()
        return buildString {
            append("{\"hit\":true,\"x\":").append(x).append(",\"y\":").append(y)
            append(",\"nodeId\":").append(quoteJson(deepest.first))
            append(",\"kind\":").append(quoteJson(kindName(deepest.second.kind)))
            append(",\"bounds\":{\"x\":").append(deepest.third[0])
            append(",\"y\":").append(deepest.third[1])
            append(",\"width\":").append(deepest.third[2])
            append(",\"height\":").append(deepest.third[3]).append('}')
            append(",\"ancestors\":[")
            for (i in chain.indices) {
                if (i > 0) append(',')
                val (p, n, b) = chain[i]
                append("{\"nodeId\":").append(quoteJson(p))
                append(",\"kind\":").append(quoteJson(kindName(n.kind)))
                append(",\"bounds\":{\"x\":").append(b[0])
                append(",\"y\":").append(b[1])
                append(",\"width\":").append(b[2])
                append(",\"height\":").append(b[3]).append("}}")
            }
            append("]}")
        }
    }

    /** Captures the live reactive signal graph as JSON via [AndroidSignalGraphInspector]. */
    public fun inspectGraphJson(filter: String? = null): String =
        AndroidSignalGraphInspector.captureGraphJson(filter)

    /** Captures a `.crow-trace` JSON window. */
    public fun captureTraceJson(durationMs: Long = 0L): String {
        val clamped = durationMs.coerceIn(0L, 10_000L)
        if (clamped > 0L) {
            if (!AndroidSignalGraphInspector.isEnabled) AndroidSignalGraphInspector.startTrace()
            try {
                Thread.sleep(clamped)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        return AndroidSignalGraphInspector.captureTraceJson()
    }

    /**
     * Executes a structured runtime UI action (`tap`, `type`, `scroll`, `back`) against [root] and
     * its hosting `CrowView`, returning a canonical JSON status object.
     *
     * Must be invoked on the Android main thread (as guaranteed by [CrowDevAgent]).
     */
    public fun performActionJson(root: LNode?, actionJson: String, host: CrowView? = null): String {
        if (root == null) {
            return """{"ok":false,"error":"No mounted Crow UI root node"}"""
        }
        val obj =
            try {
                JSONObject(actionJson)
            } catch (t: Throwable) {
                return """{"ok":false,"error":${quoteJson("Invalid action JSON: ${t.message}")}}"""
            }
        val action = obj.optString("action", "").trim().lowercase()
        val nodeId = obj.optString("nodeId", "").takeIf { it.isNotEmpty() }
        val textQuery = obj.optString("text", "").takeIf { it.isNotEmpty() }

        return when (action) {
            "tap",
            "click" -> {
                val target = resolveNode(root, nodeId, textQuery)
                val (cx, cy) =
                    if (obj.has("x") && obj.has("y")) {
                        val x = obj.optDouble("x").toFloat()
                        val y = obj.optDouble("y").toFloat()
                        if (!x.isFinite() || !y.isFinite()) {
                            return """{"ok":false,"action":"tap","error":"Invalid non-finite x/y coordinates"}"""
                        }
                        x to y
                    } else if (target != null) {
                        val pos = IntArray(2)
                        target.positionInRoot(pos)
                        (pos[0] + target.measuredWidth * 0.5f) to
                            (pos[1] + target.measuredHeight * 0.5f)
                    } else {
                        return """{"ok":false,"action":"tap","error":"No target matched nodeId/text and no x,y coordinates supplied"}"""
                    }
                if (host != null) {
                    val now = SystemClock.uptimeMillis()
                    val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, cx, cy, 0)
                    val up = MotionEvent.obtain(now, now + 16L, MotionEvent.ACTION_UP, cx, cy, 0)
                    try {
                        host.dispatchTouchEvent(down)
                        host.dispatchTouchEvent(up)
                    } finally {
                        down.recycle()
                        up.recycle()
                    }
                    """{"ok":true,"action":"tap","x":$cx,"y":$cy}"""
                } else if (target != null) {
                    var clickable: LNode? = target
                    while (clickable != null && clickable.onClick == null) clickable =
                        clickable.parent
                    if (clickable == null || clickable.onClick == null) {
                        return """{"ok":false,"action":"tap","error":"Target node has no click handler and no attached host"}"""
                    }
                    if (!clickable.isEnabled) {
                        return """{"ok":false,"action":"tap","error":"Target node is disabled"}"""
                    }
                    clickable.onClick?.invoke()
                    """{"ok":true,"action":"tap","x":$cx,"y":$cy}"""
                } else {
                    """{"ok":false,"action":"tap","error":"No attached CrowView to dispatch coordinates"}"""
                }
            }
            "type",
            "input" -> {
                val value = obj.optString("value", "")
                val append = obj.optBoolean("append", false)
                val field: TextFieldNode =
                    if (nodeId != null || textQuery != null) {
                        val resolved =
                            resolveNode(root, nodeId, textQuery)
                                ?: return """{"ok":false,"action":"type","error":"No target node matched nodeId/text"}"""
                        findEnclosingOrDescendantTextField(resolved)
                            ?: return """{"ok":false,"action":"type","error":"Matched node is not a TextFieldNode"}"""
                    } else {
                        findFirstTextField(root)
                            ?: return """{"ok":false,"action":"type","error":"No visible TextFieldNode found"}"""
                    }
                if (!field.isEnabled) {
                    return """{"ok":false,"action":"type","error":"Target TextFieldNode is disabled"}"""
                }
                val state =
                    field.state
                        ?: return """{"ok":false,"action":"type","error":"TextFieldNode has no bound TextState"}"""
                state.setText(if (append) state.text + value else value)
                @OptIn(crow.ui.CrowSemanticsSpi::class)
                val reported = if (field.isInSecretSubtree()) "[redacted]" else state.text
                """{"ok":true,"action":"type","text":${quoteJson(reported)}}"""
            }
            "scroll",
            "drag" -> {
                if (host == null) {
                    return """{"ok":false,"action":"scroll","error":"No attached CrowView"}"""
                }
                val target =
                    if (nodeId != null || textQuery != null) {
                        resolveNode(root, nodeId, textQuery)
                            ?: return """{"ok":false,"action":"scroll","error":"No target node matched nodeId/text"}"""
                    } else {
                        root
                    }
                val pos = IntArray(2)
                target.positionInRoot(pos)
                val defaultX = pos[0] + target.measuredWidth * 0.5f
                val defaultY = pos[1] + target.measuredHeight * 0.5f
                val fromX = if (obj.has("fromX")) obj.optDouble("fromX").toFloat() else defaultX
                val fromY = if (obj.has("fromY")) obj.optDouble("fromY").toFloat() else defaultY
                val toX =
                    if (obj.has("toX")) obj.optDouble("toX").toFloat()
                    else fromX + obj.optDouble("dx", 0.0).toFloat()
                val toY =
                    if (obj.has("toY")) obj.optDouble("toY").toFloat()
                    else fromY + obj.optDouble("dy", -240.0).toFloat()
                if (!fromX.isFinite() || !fromY.isFinite() || !toX.isFinite() || !toY.isFinite()) {
                    return """{"ok":false,"action":"scroll","error":"Invalid non-finite scroll coordinates"}"""
                }
                val steps = obj.optInt("steps", 8).coerceIn(2, 32)
                val t0 = SystemClock.uptimeMillis()
                val down = MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, fromX, fromY, 0)
                try {
                    host.dispatchTouchEvent(down)
                } finally {
                    down.recycle()
                }
                for (i in 1..steps) {
                    val frac = i.toFloat() / steps.toFloat()
                    val mx = fromX + (toX - fromX) * frac
                    val my = fromY + (toY - fromY) * frac
                    val move =
                        MotionEvent.obtain(t0, t0 + i * 12L, MotionEvent.ACTION_MOVE, mx, my, 0)
                    try {
                        host.dispatchTouchEvent(move)
                    } finally {
                        move.recycle()
                    }
                }
                val up =
                    MotionEvent.obtain(
                        t0,
                        t0 + (steps + 1) * 12L,
                        MotionEvent.ACTION_UP,
                        toX,
                        toY,
                        0,
                    )
                try {
                    host.dispatchTouchEvent(up)
                } finally {
                    up.recycle()
                }
                """{"ok":true,"action":"scroll","fromX":$fromX,"fromY":$fromY,"toX":$toX,"toY":$toY}"""
            }
            "back" -> {
                if (host == null) {
                    return """{"ok":false,"action":"back","error":"No attached CrowView"}"""
                }
                val handled = host.handleBack()
                """{"ok":true,"action":"back","handled":$handled}"""
            }
            else ->
                """{"ok":false,"error":${quoteJson("Unknown action '$action'. Expected: tap, type, scroll, back")}}"""
        }
    }

    private fun resolveNode(root: LNode, nodeId: String?, textQuery: String?): LNode? {
        if (nodeId != null) {
            val parts = nodeId.split('/')
            if (parts.firstOrNull() == "0") {
                var cur: LNode = root
                var valid = true
                for (i in 1 until parts.size) {
                    val idx = parts[i].toIntOrNull()
                    if (idx == null || idx < 0 || idx >= cur.childCount) {
                        valid = false
                        break
                    }
                    cur = cur.child(idx)
                }
                if (valid && !cur.isHidden && !cur.isDormant && !cur.isInert && !cur.isHiddenFromAgent()) return cur
            }
        }
        if (textQuery != null) {
            val q = textQuery.lowercase()
            fun findText(node: LNode, inSecret: Boolean): LNode? {
                if (node.isHidden || node.isDormant || node.isInert || node.isHiddenFromAgent()) return null
                val secret = inSecret || node.isSecretField()
                // Never match text or editable value inside password or agentSecret() subtrees
                // so crow_act cannot brute-force secrets via substring queries.
                if (!secret) {
                    if (node is TextNode && node.text.toString().lowercase().contains(q)) return node
                    if (node is TextFieldNode && (node.state?.text ?: "").lowercase().contains(q))
                        return node
                }
                if (node.contentDescription?.lowercase()?.contains(q) == true) return node
                for (i in 0 until node.childCount) {
                    findText(node.child(i), secret)?.let {
                        return it
                    }
                }
                return null
            }
            return findText(root, inSecret = false)
        }
        return null
    }

    private fun findEnclosingOrDescendantTextField(node: LNode): TextFieldNode? {
        var cur: LNode? = node
        while (cur != null) {
            if (cur is TextFieldNode) return cur
            cur = cur.parent
        }
        return findFirstTextField(node)
    }

    private fun findFirstTextField(node: LNode): TextFieldNode? {
        if (node.isHidden || node.isDormant || node.isInert) return null
        if (node is TextFieldNode) return node
        for (i in 0 until node.childCount) {
            findFirstTextField(node.child(i))?.let {
                return it
            }
        }
        return null
    }

    private fun kindName(kind: Int): String =
        when (kind) {
            LNode.BOX -> "Box"
            LNode.ROW -> "Row"
            LNode.COLUMN -> "Column"
            LNode.SCROLL -> "Scroll"
            LNode.HSCROLL -> "HScroll"
            LNode.TEXT -> "Text"
            LNode.LAZY -> "Lazy"
            LNode.IMAGE -> "Image"
            LNode.TEXT_FIELD -> "TextField"
            else -> "Node($kind)"
        }
}

internal fun quoteJson(text: String): String =
    buildString(text.length + 2) {
        append('"')
        for (ch in text) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else ->
                    if (ch.code < 0x20) {
                        append("\\u")
                        val hex = ch.code.toString(16)
                        repeat(4 - hex.length) { append('0') }
                        append(hex)
                    } else {
                        append(ch)
                    }
            }
        }
        append('"')
    }

/**
 * A password field or node inside an `agentSecret()` subtree: its text never leaves the device and
 * can never be probed via substring filters or `crow_act` text resolution.
 */
@OptIn(crow.ui.CrowSemanticsSpi::class)
private fun LNode.isSecretField(): Boolean = isInSecretSubtree()

@OptIn(crow.ui.CrowSemanticsSpi::class)
private fun LNode.isHiddenFromAgent(): Boolean = isInHiddenSubtree()

private const val REDACTED = "[redacted]"
