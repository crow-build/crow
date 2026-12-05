package crow.markdown

/** Layout direction of a Mermaid flowchart (`flowchart TD|TB|LR|BT|RL` or `graph ...`). */
public enum class FlowDirection {
    /** Top to bottom (`TD` / `TB`). */
    TD,
    /** Left to right (`LR`). */
    LR,
    /** Bottom to top (`BT`). */
    BT,
    /** Right to left (`RL`). */
    RL,
}

/** Visual shape of a node inside a [MermaidDiagram.Flowchart]. */
public enum class FlowNodeShape {
    /** Square-corner rectangle (`A[Label]`). */
    Rectangle,
    /** Rounded rectangle (`A(Label)`). */
    Rounded,
    /** Decision diamond (`A{Label}`). */
    Diamond,
    /** Circle (`A((Label))`). */
    Circle,
    /** Pill / stadium (`A([Label])`). */
    Stadium,
    /** Database cylinder (`A[(Label)]`). */
    Cylinder,
}

/** Node inside a [MermaidDiagram.Flowchart]. */
public data class FlowNode(
    public val id: String,
    public val label: String,
    public val shape: FlowNodeShape = FlowNodeShape.Rectangle,
)

/** Line stroke style of an edge in a [MermaidDiagram.Flowchart]. */
public enum class FlowEdgeStyle {
    /** Standard solid line (`-->` / `---`). */
    Solid,
    /** Dashed/dotted line (`-.->` / `-.-`). */
    Dotted,
    /** Thick line (`==>` / `===`). */
    Thick,
}

/** Directed or undirected edge inside a [MermaidDiagram.Flowchart]. */
public data class FlowEdge(
    public val from: String,
    public val to: String,
    public val label: String? = null,
    public val style: FlowEdgeStyle = FlowEdgeStyle.Solid,
    public val hasArrow: Boolean = true,
)

/** Actor or participant column in a [MermaidDiagram.SequenceDiagram]. */
public data class SequenceParticipant(
    public val id: String,
    public val label: String,
)

/** Arrow style for a message inside a [MermaidDiagram.SequenceDiagram]. */
public enum class SequenceArrow {
    /** Solid line with arrowhead (`->>`). */
    SolidArrow,
    /** Dotted line with arrowhead (`-->>`). */
    DottedArrow,
    /** Solid line (`->`). */
    SolidLine,
    /** Dotted line (`-->`). */
    DottedLine,
    /** Solid line with cross (`-x`). */
    SolidCross,
    /** Dotted line with cross (`--x`). */
    DottedCross,
}

/** Single message interaction in a [MermaidDiagram.SequenceDiagram]. */
public data class SequenceMessage(
    public val from: String,
    public val to: String,
    public val text: String,
    public val arrow: SequenceArrow = SequenceArrow.SolidArrow,
)

/** State node in a [MermaidDiagram.StateDiagram]. */
public data class StateNode(
    public val id: String,
    public val label: String,
    /** `true` for the synthetic start/end `[*]` pseudostate. */
    public val isTerminal: Boolean = false,
)

/** Transition edge in a [MermaidDiagram.StateDiagram]. */
public data class StateTransition(
    public val from: String,
    public val to: String,
    public val label: String? = null,
)

/** Single slice in a [MermaidDiagram.PieChart]. */
public data class PieSlice(
    public val label: String,
    public val value: Double,
)

/**
 * Structured AST for Mermaid diagrams rendered natively on Crow `Canvas`.
 *
 * Produced by [MermaidParser.parse].
 */
public sealed interface MermaidDiagram {
    /** `flowchart` / `graph` diagram with layout direction, nodes, and edges. */
    public data class Flowchart(
        public val direction: FlowDirection,
        public val nodes: List<FlowNode>,
        public val edges: List<FlowEdge>,
    ) : MermaidDiagram

    /** `sequenceDiagram` with participants and ordered message exchanges. */
    public data class SequenceDiagram(
        public val participants: List<SequenceParticipant>,
        public val messages: List<SequenceMessage>,
    ) : MermaidDiagram

    /** `stateDiagram` / `stateDiagram-v2` with state nodes and transitions. */
    public data class StateDiagram(
        public val states: List<StateNode>,
        public val transitions: List<StateTransition>,
    ) : MermaidDiagram

    /** `pie` chart with optional title and weighted slices. */
    public data class PieChart(
        public val title: String?,
        public val slices: List<PieSlice>,
    ) : MermaidDiagram
}

/**
 * Resilient parser for common Mermaid diagram types (`flowchart`/`graph`, `sequenceDiagram`,
 * `stateDiagram`, `pie`).
 *
 * Returns `null` when the source is empty, uses an unsupported diagram type, or has no drawable
 * elements yet (for example while a fenced Mermaid block is mid-stream).
 */
public object MermaidParser {
    private const val MAX_NODES: Int = 256
    private const val MAX_EDGES: Int = 1024

    private val FLOW_HEADER_RE = Regex("""^(?:flowchart|graph)\s+(TD|TB|LR|BT|RL)\b.*$""", RegexOption.IGNORE_CASE)
    private val FLOW_HEADER_BARE_RE = Regex("""^(?:flowchart|graph)\s*$""", RegexOption.IGNORE_CASE)
    private val SEQ_PARTICIPANT_RE = Regex("""^(?:participant|actor)\s+([A-Za-z0-9_-]+)(?:\s+as\s+(.+))?$""")
    private val SEQ_MSG_RE =
        Regex("""^([A-Za-z0-9_]+(?:-[A-Za-z0-9_]+)*)\s*(-->>|->>|-->|->|--x|-x)\s*([A-Za-z0-9_]+(?:-[A-Za-z0-9_]+)*)\s*:\s*(.*)$""")
    private val STATE_ALIAS_RE = Regex("""^state\s+"([^"]+)"\s+as\s+([A-Za-z0-9_-]+)\s*$""")
    private val STATE_TRANS_RE = Regex("""^(\[\*]|[A-Za-z0-9_-]+)\s*-->\s*(\[\*]|[A-Za-z0-9_-]+)(?:\s*:\s*(.*))?$""")
    private val PIE_SLICE_RE = Regex("""^"([^"]+)"\s*:\s*([0-9]+(?:\.[0-9]+)?)\s*$""")

    /** Parses Mermaid [source] into a [MermaidDiagram], or `null` if unparseable/unsupported. */
    public fun parse(source: String): MermaidDiagram? {
        val rawLines =
            source
                .replace("\r\n", "\n")
                .replace('\r', '\n')
                .lines()
                .map { stripComment(it).trim() }
                .filter { it.isNotEmpty() }
        if (rawLines.isEmpty()) return null

        val header = rawLines.first()
        val body = rawLines.drop(1)
        return when {
            FLOW_HEADER_RE.matches(header) || FLOW_HEADER_BARE_RE.matches(header) ->
                parseFlowchart(header, body)
            header.startsWith("sequenceDiagram", ignoreCase = true) ->
                parseSequence(body)
            header.startsWith("stateDiagram", ignoreCase = true) ->
                parseState(body)
            header.startsWith("pie", ignoreCase = true) ->
                parsePie(header, body)
            else -> null
        }
    }

    private fun stripComment(line: String): String {
        val idx = line.indexOf("%%")
        return if (idx >= 0) line.substring(0, idx) else line
    }

    private fun parseFlowchart(header: String, lines: List<String>): MermaidDiagram.Flowchart? {
        val dirToken = FLOW_HEADER_RE.matchEntire(header)?.groupValues?.get(1)?.uppercase() ?: "TD"
        val direction =
            when (dirToken) {
                "LR" -> FlowDirection.LR
                "BT" -> FlowDirection.BT
                "RL" -> FlowDirection.RL
                else -> FlowDirection.TD
            }
        val nodes = LinkedHashMap<String, FlowNode>()
        val edges = ArrayList<FlowEdge>()

        fun registerNode(raw: String): FlowNode? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null
            val parsed = parseFlowNodeToken(trimmed) ?: return null
            val existing = nodes[parsed.id]
            // Prefer a richer declaration (explicit label/shape) over a bare reference.
            if (existing == null || (existing.label == existing.id && existing.shape == FlowNodeShape.Rectangle && (parsed.label != parsed.id || parsed.shape != FlowNodeShape.Rectangle))) {
                nodes[parsed.id] = parsed
            }
            return nodes[parsed.id]
        }

        for (rawLine in lines) {
            if (rawLine.startsWith("subgraph ", ignoreCase = true) ||
                rawLine.equals("end", ignoreCase = true) ||
                rawLine.startsWith("style ", ignoreCase = true) ||
                rawLine.startsWith("classDef ", ignoreCase = true) ||
                rawLine.startsWith("class ", ignoreCase = true) ||
                rawLine.startsWith("linkStyle ", ignoreCase = true)
            ) {
                continue
            }
            val statements = rawLine.split(';').map { it.trim() }.filter { it.isNotEmpty() }
            for (stmt in statements) {
                val parsedChain = parseFlowChain(stmt, MAX_EDGES - edges.size)
                if (parsedChain == null && findFlowEdges(stmt).isNotEmpty()) {
                    // Edge cap exceeded — fall back to source view safely.
                    return null
                }
                if (parsedChain != null && parsedChain.edges.isNotEmpty()) {
                    for (nodeToken in parsedChain.nodeTokens) {
                        registerNode(nodeToken)
                        if (nodes.size > MAX_NODES) return null
                    }
                    for (e in parsedChain.edges) {
                        val fromNode = registerNode(e.from)
                        val toNode = registerNode(e.to)
                        if (nodes.size > MAX_NODES) return null
                        if (fromNode != null && toNode != null) {
                            edges.add(e.copy(from = fromNode.id, to = toNode.id))
                            if (edges.size > MAX_EDGES) return null
                        }
                    }
                } else {
                    registerNode(stmt)
                    if (nodes.size > MAX_NODES) return null
                }
            }
        }
        if (nodes.isEmpty()) return null
        return MermaidDiagram.Flowchart(direction, nodes.values.toList(), edges)
    }

    private data class FlowChain(
        val nodeTokens: List<String>,
        val edges: List<FlowEdge>,
    )

    private data class EdgeMatch(
        val start: Int,
        val end: Int,
        val style: FlowEdgeStyle,
        val hasArrow: Boolean,
        val label: String?,
    )

    private fun parseFlowChain(stmt: String, remainingEdgeBudget: Int): FlowChain? {
        val matches = findFlowEdges(stmt)
        if (matches.isEmpty()) return null
        val nodeTokens = ArrayList<String>()
        val edges = ArrayList<FlowEdge>()
        var prevEnd = 0
        for (m in matches) {
            nodeTokens.add(stmt.substring(prevEnd, m.start).trim())
            prevEnd = m.end
        }
        nodeTokens.add(stmt.substring(prevEnd).trim())
        if (nodeTokens.any { it.isEmpty() }) return null
        for (i in matches.indices) {
            val fromParts = nodeTokens[i].split('&')
            val toParts = nodeTokens[i + 1].split('&')
            val m = matches[i]
            // Guard against quadratic `&` fan-out DoS before allocating edges.
            if (fromParts.size.toLong() * toParts.size.toLong() > remainingEdgeBudget - edges.size) {
                return null
            }
            for (f in fromParts) {
                val ft = f.trim()
                if (ft.isEmpty()) continue
                for (t in toParts) {
                    val tt = t.trim()
                    if (tt.isNotEmpty()) {
                        edges.add(FlowEdge(ft, tt, m.label, m.style, m.hasArrow))
                        if (edges.size > remainingEdgeBudget) return null
                    }
                }
            }
        }
        return FlowChain(
            nodeTokens = nodeTokens.flatMap { it.split('&') }.map { it.trim() }.filter { it.isNotEmpty() },
            edges = edges,
        )
    }

    private fun findFlowEdges(stmt: String): List<EdgeMatch> {
        val result = ArrayList<EdgeMatch>()
        var i = 0
        var bracketDepth = 0
        var parenDepth = 0
        var braceDepth = 0
        var inQuote = false

        while (i < stmt.length) {
            val c = stmt[i]
            if (c == '"') {
                inQuote = !inQuote
                i++
                continue
            }
            if (!inQuote) {
                when (c) {
                    '[' -> { bracketDepth++; i++; continue }
                    ']' -> { if (bracketDepth > 0) bracketDepth--; i++; continue }
                    '(' -> { parenDepth++; i++; continue }
                    ')' -> { if (parenDepth > 0) parenDepth--; i++; continue }
                    '{' -> { braceDepth++; i++; continue }
                    '}' -> { if (braceDepth > 0) braceDepth--; i++; continue }
                }
            }
            if (!inQuote && bracketDepth == 0 && parenDepth == 0 && braceDepth == 0) {
                val edge = matchFlowEdgeAt(stmt, i)
                if (edge != null) {
                    result.add(edge)
                    i = edge.end
                    continue
                }
            }
            i++
        }
        return result
    }

    private fun matchFlowEdgeAt(stmt: String, start: Int): EdgeMatch? {
        // Dotted: -.-> or -.- or -. label .->
        if (stmt.regionMatches(start, "-.->", 0, 4)) {
            val (label, after) = readPipeLabel(stmt, start + 4)
            return EdgeMatch(start, after, FlowEdgeStyle.Dotted, hasArrow = true, label = label)
        }
        if (stmt.regionMatches(start, "-.-", 0, 3)) {
            val (label, after) = readPipeLabel(stmt, start + 3)
            return EdgeMatch(start, after, FlowEdgeStyle.Dotted, hasArrow = false, label = label)
        }
        if (stmt.regionMatches(start, "-. ", 0, 3)) {
            val close = stmt.indexOf(" .->", start + 3)
            if (close > start + 3) {
                return EdgeMatch(
                    start,
                    close + 4,
                    FlowEdgeStyle.Dotted,
                    hasArrow = true,
                    label = stmt.substring(start + 3, close).trim().ifEmpty { null },
                )
            }
        }
        // Thick: ==> or ===
        if (stmt.regionMatches(start, "==>", 0, 3)) {
            val (label, after) = readPipeLabel(stmt, start + 3)
            return EdgeMatch(start, after, FlowEdgeStyle.Thick, hasArrow = true, label = label)
        }
        if (stmt.regionMatches(start, "===", 0, 3)) {
            val (label, after) = readPipeLabel(stmt, start + 3)
            return EdgeMatch(start, after, FlowEdgeStyle.Thick, hasArrow = false, label = label)
        }
        // Solid with inline label: -- label -->
        if (stmt.regionMatches(start, "-- ", 0, 3)) {
            val close = stmt.indexOf(" -->", start + 3)
            if (close > start + 3) {
                return EdgeMatch(
                    start,
                    close + 4,
                    FlowEdgeStyle.Solid,
                    hasArrow = true,
                    label = stmt.substring(start + 3, close).trim().ifEmpty { null },
                )
            }
        }
        // Solid: --> or ---
        if (stmt.regionMatches(start, "-->", 0, 3)) {
            val (label, after) = readPipeLabel(stmt, start + 3)
            return EdgeMatch(start, after, FlowEdgeStyle.Solid, hasArrow = true, label = label)
        }
        if (stmt.regionMatches(start, "---", 0, 3)) {
            val (label, after) = readPipeLabel(stmt, start + 3)
            return EdgeMatch(start, after, FlowEdgeStyle.Solid, hasArrow = false, label = label)
        }
        return null
    }

    private fun readPipeLabel(stmt: String, from: Int): Pair<String?, Int> {
        var i = from
        while (i < stmt.length && stmt[i] == ' ') i++
        if (i < stmt.length && stmt[i] == '|') {
            val close = stmt.indexOf('|', i + 1)
            if (close > i) {
                val label = stmt.substring(i + 1, close).trim().ifEmpty { null }
                return label to (close + 1)
            }
        }
        return null to from
    }

    private fun parseFlowNodeToken(token: String): FlowNode? {
        var idEnd = 0
        while (idEnd < token.length && (token[idEnd].isLetterOrDigit() || token[idEnd] == '_' || token[idEnd] == '-')) {
            idEnd++
        }
        if (idEnd == 0) return null
        val id = token.substring(0, idEnd)
        val rest = token.substring(idEnd).trim()
        if (rest.isEmpty()) return FlowNode(id = id, label = id, shape = FlowNodeShape.Rectangle)

        fun clean(s: String): String = s.trim().removeSurrounding("\"")

        return when {
            rest.startsWith("((") && rest.endsWith("))") && rest.length >= 4 ->
                FlowNode(id, clean(rest.substring(2, rest.length - 2)), FlowNodeShape.Circle)
            rest.startsWith("([") && rest.endsWith("])") && rest.length >= 4 ->
                FlowNode(id, clean(rest.substring(2, rest.length - 2)), FlowNodeShape.Stadium)
            rest.startsWith("[(") && rest.endsWith(")]") && rest.length >= 4 ->
                FlowNode(id, clean(rest.substring(2, rest.length - 2)), FlowNodeShape.Cylinder)
            rest.startsWith("[") && rest.endsWith("]") && rest.length >= 2 ->
                FlowNode(id, clean(rest.substring(1, rest.length - 1)), FlowNodeShape.Rectangle)
            rest.startsWith("(") && rest.endsWith(")") && rest.length >= 2 ->
                FlowNode(id, clean(rest.substring(1, rest.length - 1)), FlowNodeShape.Rounded)
            rest.startsWith("{") && rest.endsWith("}") && rest.length >= 2 ->
                FlowNode(id, clean(rest.substring(1, rest.length - 1)), FlowNodeShape.Diamond)
            else -> FlowNode(id, id, FlowNodeShape.Rectangle)
        }
    }

    private fun parseSequence(lines: List<String>): MermaidDiagram.SequenceDiagram? {
        val participants = LinkedHashMap<String, SequenceParticipant>()
        val messages = ArrayList<SequenceMessage>()

        fun ensureParticipant(id: String) {
            if (id !in participants) {
                participants[id] = SequenceParticipant(id = id, label = id)
            }
        }

        for (line in lines) {
            val partMatch = SEQ_PARTICIPANT_RE.matchEntire(line)
            if (partMatch != null) {
                val id = partMatch.groupValues[1]
                val alias = partMatch.groupValues[2].trim().ifEmpty { id }
                participants[id] = SequenceParticipant(id = id, label = alias)
                continue
            }
            val msgMatch = SEQ_MSG_RE.matchEntire(line)
            if (msgMatch != null) {
                val from = msgMatch.groupValues[1]
                val arrowTok = msgMatch.groupValues[2]
                val to = msgMatch.groupValues[3]
                val text = msgMatch.groupValues[4].trim()
                ensureParticipant(from)
                ensureParticipant(to)
                val arrow =
                    when (arrowTok) {
                        "->>" -> SequenceArrow.SolidArrow
                        "-->>" -> SequenceArrow.DottedArrow
                        "->" -> SequenceArrow.SolidLine
                        "-->" -> SequenceArrow.DottedLine
                        "-x" -> SequenceArrow.SolidCross
                        "--x" -> SequenceArrow.DottedCross
                        else -> SequenceArrow.SolidArrow
                    }
                messages.add(SequenceMessage(from, to, text, arrow))
                if (participants.size > MAX_NODES || messages.size > MAX_EDGES) return null
            }
        }
        if (participants.isEmpty() && messages.isEmpty()) return null
        if (participants.size > MAX_NODES) return null
        return MermaidDiagram.SequenceDiagram(participants.values.toList(), messages)
    }

    private fun parseState(lines: List<String>): MermaidDiagram.StateDiagram? {
        val states = LinkedHashMap<String, StateNode>()
        val transitions = ArrayList<StateTransition>()

        fun ensureState(id: String) {
            if (id !in states) {
                val isTerminal = id == "[*]"
                states[id] = StateNode(id = id, label = if (isTerminal) "" else id, isTerminal = isTerminal)
            }
        }

        for (line in lines) {
            val aliasMatch = STATE_ALIAS_RE.matchEntire(line)
            if (aliasMatch != null) {
                val label = aliasMatch.groupValues[1]
                val id = aliasMatch.groupValues[2]
                states[id] = StateNode(id = id, label = label, isTerminal = false)
                continue
            }
            val transMatch = STATE_TRANS_RE.matchEntire(line)
            if (transMatch != null) {
                val from = transMatch.groupValues[1]
                val to = transMatch.groupValues[2]
                val label = transMatch.groupValues[3].trim().ifEmpty { null }
                ensureState(from)
                ensureState(to)
                transitions.add(StateTransition(from, to, label))
                if (states.size > MAX_NODES || transitions.size > MAX_EDGES) return null
            }
        }
        if (states.isEmpty() || states.size > MAX_NODES) return null
        return MermaidDiagram.StateDiagram(states.values.toList(), transitions)
    }

    private fun parsePie(header: String, lines: List<String>): MermaidDiagram.PieChart? {
        var title: String? = null
        val headerRest = header.removePrefix("pie").removePrefix("PIE").trim()
        if (headerRest.startsWith("title ", ignoreCase = true)) {
            title = headerRest.substring(6).trim().ifEmpty { null }
        }
        val slices = ArrayList<PieSlice>()
        for (line in lines) {
            if (line.startsWith("title ", ignoreCase = true)) {
                title = line.substring(6).trim().ifEmpty { null }
                continue
            }
            val m = PIE_SLICE_RE.matchEntire(line)
            if (m != null) {
                val label = m.groupValues[1]
                val value = m.groupValues[2].toDoubleOrNull()
                if (value != null && value.isFinite() && value > 0.0) {
                    slices.add(PieSlice(label, value))
                    if (slices.size > MAX_NODES) return null
                }
            }
        }
        if (slices.isEmpty()) return null
        val total = slices.sumOf { it.value }
        if (!total.isFinite() || total <= 0.0) return null
        return MermaidDiagram.PieChart(title, slices)
    }
}
