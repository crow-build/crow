package crow.genui

import crow.schema.JsonParseOptions
import crow.schema.JsonParser
import crow.schema.JsonValue
import crow.schema.ParseResult
import crow.schema.ValidationIssue

/**
 * Something the parser dropped or changed while reading a spec, with the 1-based [line] it came
 * from (0 for the spec as a whole). Diagnostics are for logs and tests; the card still renders
 * everything that was valid.
 */
public data class GenUiDiagnostic(
    public val line: Int,
    public val code: String,
    public val message: String,
    public val nodeId: String? = null,
)

/**
 * What one call to [GenUiStreamParser] changed, so a renderer updates only those parts: the nodes
 * added, replaced or patched ([nodeIds]), the state paths set ([statePaths]), and whether the
 * title, fallback, root or version changed ([metaChanged]). [reset] means the source was replaced
 * rather than extended, and everything must be read again.
 */
public data class GenUiUpdate(
    public val reset: Boolean = false,
    public val metaChanged: Boolean = false,
    public val nodeIds: Set<String> = emptySet(),
    public val statePaths: Set<String> = emptySet(),
) {
    /** Whether nothing changed. */
    public val isEmpty: Boolean
        get() = !reset && !metaChanged && nodeIds.isEmpty() && statePaths.isEmpty()
}

/**
 * Reads a card spec as the model streams it: one JSON object per line (`meta`, `state`, `node`,
 * `patch`), or a whole snapshot object (see [GenUiSpec.toSnapshotJson]), in chunks of any size.
 *
 * Feeding the same text in one piece, one character at a time, or in any other chunks gives the
 * same [spec] and the same [diagnostics]. A bad line is skipped with a diagnostic and never undoes
 * the lines before it. With a [catalog], unknown components are dropped, unknown props removed, and
 * props checked against the component's schema. Every limit in [GenUiSpec.Companion] is enforced
 * here, before anything renders.
 *
 * `{"$bind":"/path"}` in props becomes the text `"{{/path}}"`, so a bound value is ordinary text
 * the component's schema checks like any other. (Tool arguments in `on` keep their binds; they are
 * resolved when the person taps.)
 *
 * Not thread-safe: feed one parser from one thread.
 */
public class GenUiStreamParser(private val catalog: GenUiCatalog? = null) {
    private val source = StringBuilder()
    private var offeredLength = 0
    private var bytes = 0
    private var lineStart = 0
    private var lineNumber = 0

    private var closed = false
    private var truncated = false
    private var unsupported = false
    private var sawContent = false
    private var snapshotStart = -1

    private var version = GenUiSpec.SPEC_VERSION
    private var metaSeen = false
    private var specId: String? = null
    private var title: String? = null
    private var fallback = ""
    private var rootId = GenUiSpec.DEFAULT_ROOT
    private val state = LinkedHashMap<String, GenUiValue>()
    private val nodes = LinkedHashMap<String, GenUiNode>()
    private val diagnosticList = ArrayList<GenUiDiagnostic>()
    private var cachedSpec: GenUiSpec? = null

    private var pendingReset = false
    private var pendingMeta = false
    private val pendingNodes = LinkedHashSet<String>()
    private val pendingState = LinkedHashSet<String>()

    /** The spec as read so far. A snapshot written across several lines appears once it closes. */
    public val spec: GenUiSpec
        get() =
            cachedSpec
                ?: GenUiSpec(
                        version = version,
                        id = specId,
                        title = title,
                        fallback = fallback,
                        rootId = rootId,
                        initialState = LinkedHashMap(state),
                        nodes = LinkedHashMap(nodes),
                    )
                    .also { cachedSpec = it }

    /** What was dropped or changed so far, oldest first (at most [MAX_DIAGNOSTICS]). */
    public val diagnostics: List<GenUiDiagnostic>
        get() = diagnosticList.toList()

    /** Whether [close] was called: the spec is complete. */
    public val isClosed: Boolean
        get() = closed

    /** Whether the spec passed [GenUiSpec.MAX_BYTES] and the rest was ignored. */
    public val isTruncated: Boolean
        get() = truncated

    /** Whether `meta` named a version this library can't read; nothing after it is parsed. */
    public val isUnsupportedVersion: Boolean
        get() = unsupported

    /** Reads [chunk], the next piece of the spec's text. */
    public fun append(chunk: String): GenUiUpdate {
        check(!closed) { "GenUiStreamParser is closed" }
        offeredLength += chunk.length
        accept(chunk)
        return drainUpdate()
    }

    /** Marks the spec complete and reads its last line (which has no newline). */
    public fun close(): GenUiUpdate {
        finish()
        return drainUpdate()
    }

    private fun finish() {
        if (closed) return
        closed = true
        if (!truncated) {
            if (lineStart < source.length) processLine(lineStart, source.length)
            lineStart = source.length
            if (snapshotStart >= 0 && !unsupported) finishSnapshot(source.length)
        }
    }

    /**
     * Reads [text], the whole spec so far, as a Markdown fence's growing content arrives. Only what
     * was added since the last call is parsed; if [text] doesn't extend what came before, the
     * parser starts over and the update says [GenUiUpdate.reset].
     */
    public fun setSource(text: String, isClosed: Boolean): GenUiUpdate {
        val extends =
            text.length >= offeredLength &&
                text.regionMatches(0, source, 0, source.length) &&
                (!closed || text.length == offeredLength)
        if (!extends) reset()
        if (text.length > offeredLength) {
            val added = text.substring(offeredLength)
            offeredLength = text.length
            accept(added)
        }
        if (isClosed) finish()
        return drainUpdate()
    }

    /** Reads a whole snapshot object. Used by [GenUiSpec.fromSnapshotJson]. */
    internal fun parseSnapshot(json: String): ParseResult<GenUiSpec> {
        val parsed = JsonParser.parse(json, JsonParseOptions(maxDepth = SNAPSHOT_JSON_DEPTH))
        val obj =
            when (parsed) {
                is ParseResult.Failure -> return parsed
                is ParseResult.Success -> parsed.value as? JsonValue.Obj
            }
                ?: return ParseResult.Failure(
                    listOf(
                        ValidationIssue(
                            code = "invalid_type",
                            message = "A snapshot is a JSON object",
                        )
                    )
                )
        applySnapshot(obj)
        closed = true
        drainUpdate()
        return ParseResult.Success(spec)
    }

    private fun reset() {
        source.setLength(0)
        offeredLength = 0
        bytes = 0
        lineStart = 0
        lineNumber = 0
        closed = false
        truncated = false
        unsupported = false
        sawContent = false
        snapshotStart = -1
        version = GenUiSpec.SPEC_VERSION
        metaSeen = false
        specId = null
        title = null
        fallback = ""
        rootId = GenUiSpec.DEFAULT_ROOT
        state.clear()
        nodes.clear()
        diagnosticList.clear()
        cachedSpec = null
        pendingReset = true
        pendingMeta = false
        pendingNodes.clear()
        pendingState.clear()
    }

    private fun accept(chunk: String) {
        if (truncated) return
        for (ch in chunk) {
            // UTF-8 size: a surrogate pair is 4 bytes, so each half counts 2.
            val cost =
                when {
                    ch.code < 0x80 -> 1
                    ch.code < 0x800 || ch.isSurrogate() -> 2
                    else -> 3
                }
            if (bytes + cost > GenUiSpec.MAX_BYTES) {
                truncated = true
                diagnose(
                    0,
                    "truncated",
                    "The card passed ${GenUiSpec.MAX_BYTES} bytes; the rest was ignored",
                )
                return
            }
            bytes += cost
            source.append(ch)
            if (ch == '\n') {
                processLine(lineStart, source.length - 1)
                lineStart = source.length
            }
        }
    }

    private fun processLine(start: Int, end: Int) {
        lineNumber++
        if (unsupported) return
        val line = source.substring(start, end).trim()
        if (line.isEmpty()) return
        if (snapshotStart >= 0) {
            if (line == "}") finishSnapshot(end)
            return
        }
        if (!sawContent) {
            sawContent = true
            // A JSONL op is one object on one line; a first line that doesn't close its object
            // starts a snapshot written across lines.
            if (line.startsWith("{") && !line.endsWith("}")) {
                snapshotStart = start
                return
            }
        }
        val obj =
            when (
                val parsed =
                    JsonParser.parse(line, JsonParseOptions(maxDepth = GenUiSpec.MAX_JSON_DEPTH))
            ) {
                is ParseResult.Failure ->
                    return diagnose(lineNumber, "invalid_json", parsed.issues.first().message)
                is ParseResult.Success -> parsed.value as? JsonValue.Obj
            } ?: return diagnose(lineNumber, "invalid_line", "Each line is one JSON object")
        when (val op = (obj["op"] as? JsonValue.Str)?.value) {
            "meta" -> applyMeta(obj)
            "state" -> applyStateOp(obj)
            "node" -> applyNode(obj)
            "patch" -> applyPatch(obj)
            null ->
                if (obj["nodes"] != null) applySnapshot(obj)
                else diagnose(lineNumber, "missing_op", "A line names its \"op\"")
            else ->
                diagnose(
                    lineNumber,
                    "unknown_op",
                    "Unknown op '$op' (use meta, state, node or patch)",
                )
        }
    }

    private fun finishSnapshot(end: Int) {
        val text = source.substring(snapshotStart, end).trim()
        val parsed = JsonParser.parse(text, JsonParseOptions(maxDepth = SNAPSHOT_JSON_DEPTH))
        val obj = (parsed as? ParseResult.Success)?.value as? JsonValue.Obj
        if (obj == null) {
            // Not complete yet (a "}" closing an inner object), or not JSON at all.
            if (closed)
                diagnose(
                    lineNumber,
                    "invalid_json",
                    parsed.issuesOrEmpty.firstOrNull()?.message ?: "Expected an object",
                )
            return
        }
        snapshotStart = -1
        applySnapshot(obj)
    }

    private fun applySnapshot(obj: JsonValue.Obj) {
        applyMeta(obj)
        if (unsupported) return
        when (val stateObj = obj["state"]) {
            null -> {}
            is JsonValue.Obj -> for ((path, value) in stateObj.fields) applyState(path, value)
            else -> diagnose(lineNumber, "invalid_state", "\"state\" maps paths to values")
        }
        when (val nodesObj = obj["nodes"]) {
            is JsonValue.Obj ->
                for ((id, node) in nodesObj.fields) {
                    val fields = (node as? JsonValue.Obj)?.fields
                    if (fields == null) {
                        diagnose(lineNumber, "invalid_node", "A node is a JSON object", id)
                        continue
                    }
                    applyNode(JsonValue.Obj(fields + ("id" to JsonValue.Str(id))))
                }
            else -> diagnose(lineNumber, "invalid_nodes", "\"nodes\" maps ids to nodes")
        }
    }

    private fun applyMeta(obj: JsonValue.Obj) {
        if (metaSeen)
            return diagnose(lineNumber, "duplicate_meta", "Only the first meta line counts")
        metaSeen = true
        pendingMeta = true
        cachedSpec = null
        val v = obj["v"]
        if (v != null) {
            val number = (v as? JsonValue.Number)?.asIntOrNull()
            if (number != GenUiSpec.SPEC_VERSION) {
                version = number ?: -1
                unsupported = true
            }
        }
        when (val raw = obj["fallback"]) {
            is JsonValue.Str -> fallback = raw.value.take(GenUiSpec.MAX_FALLBACK)
            null -> diagnose(lineNumber, "missing_fallback", "meta needs a plain-text \"fallback\"")
            else -> diagnose(lineNumber, "invalid_fallback", "\"fallback\" is text")
        }
        if (unsupported)
            return diagnose(
                lineNumber,
                "unsupported_version",
                "Spec version ${v?.toJsonString()} is not supported",
            )
        (obj["title"] as? JsonValue.Str)?.let { title = it.value.take(GenUiSpec.MAX_TITLE) }
        obj["id"]?.let { raw ->
            val value = (raw as? JsonValue.Str)?.value
            if (value != null && isId(value)) specId = value
            else diagnose(lineNumber, "invalid_id", "meta id must match [a-zA-Z0-9_-]{1,40}")
        }
        obj["root"]?.let { raw ->
            val value = (raw as? JsonValue.Str)?.value
            if (value != null && isId(value)) rootId = value
            else diagnose(lineNumber, "invalid_root", "meta root must be a node id")
        }
    }

    private fun applyStateOp(obj: JsonValue.Obj) {
        val path =
            (obj["path"] as? JsonValue.Str)?.value
                ?: return diagnose(lineNumber, "invalid_state", "state needs a \"path\"")
        val value =
            obj["value"] ?: return diagnose(lineNumber, "invalid_state", "state needs a \"value\"")
        applyState(path, value)
    }

    private fun applyState(path: String, json: JsonValue) {
        if (!GenUiPaths.isValid(path))
            return diagnose(
                lineNumber,
                "invalid_path",
                "'$path' is not a state path like \"/budget\"",
            )
        val value =
            GenUiValue.fromJson(json)
                ?: return diagnose(
                    lineNumber,
                    "invalid_value",
                    "State at $path must be text, a number, true/false, a list of text, or null",
                )
        if (utf8Size(json.toJsonString()) > GenUiSpec.MAX_STATE_VALUE_BYTES) {
            return diagnose(
                lineNumber,
                "value_too_large",
                "State at $path passes ${GenUiSpec.MAX_STATE_VALUE_BYTES} bytes",
            )
        }
        if (path !in state && state.size >= GenUiSpec.MAX_STATE_KEYS) {
            return diagnose(
                lineNumber,
                "too_many_state_keys",
                "A card keeps at most ${GenUiSpec.MAX_STATE_KEYS} state paths",
            )
        }
        state[path] = value
        pendingState += path
        cachedSpec = null
    }

    private fun applyNode(obj: JsonValue.Obj) {
        val id = (obj["id"] as? JsonValue.Str)?.value
        if (id == null || !isId(id))
            return diagnose(lineNumber, "invalid_id", "A node id must match [a-zA-Z0-9_-]{1,40}")
        val rawType =
            (obj["type"] as? JsonValue.Str)?.value
                ?: return diagnose(lineNumber, "invalid_node", "A node names its \"type\"", id)
        val component =
            if (catalog != null) {
                catalog.component(rawType)
                    ?: return diagnose(
                        lineNumber,
                        "unknown_component",
                        "Unknown component '$rawType'",
                        id,
                    )
            } else {
                null
            }
        val props =
            when (val raw = obj["props"]) {
                null -> JsonValue.Obj(emptyMap())
                is JsonValue.Obj -> raw
                else -> return diagnose(lineNumber, "invalid_props", "\"props\" is an object", id)
            }
        var children = readChildren(obj["children"], id)
        if (component != null && !component.acceptsChildren && children.isNotEmpty()) {
            diagnose(lineNumber, "children_ignored", "${component.type} holds no children", id)
            children = emptyList()
        }
        val visible = readVisible(obj["visible"], id)
        val on = readEvents(obj["on"], component, id)
        val checkedProps = checkProps(component, props, id) ?: return
        if (id !in nodes && nodes.size >= GenUiSpec.MAX_NODES) {
            return diagnose(
                lineNumber,
                "too_many_nodes",
                "A card holds at most ${GenUiSpec.MAX_NODES} nodes",
                id,
            )
        }
        nodes[id] = GenUiNode(id, component?.type ?: rawType, checkedProps, children, visible, on)
        pendingNodes += id
        cachedSpec = null
    }

    private fun applyPatch(obj: JsonValue.Obj) {
        val id =
            (obj["id"] as? JsonValue.Str)?.value
                ?: return diagnose(lineNumber, "invalid_patch", "patch names the node \"id\"")
        val node =
            nodes[id]
                ?: return diagnose(
                    lineNumber,
                    "unknown_node",
                    "patch names a node that doesn't exist",
                    id,
                )
        val component = catalog?.component(node.type)
        var props = node.props
        when (val raw = obj["props"]) {
            null -> {}
            is JsonValue.Obj ->
                props =
                    checkProps(component, JsonValue.Obj(node.props.fields + raw.fields), id)
                        ?: return
            else -> return diagnose(lineNumber, "invalid_props", "\"props\" is an object", id)
        }
        var children = node.children
        obj["appendChildren"]?.let { raw ->
            if (component != null && !component.acceptsChildren) {
                diagnose(lineNumber, "children_ignored", "${component.type} holds no children", id)
            } else {
                children = cappedChildren(children + readChildren(raw, id), id)
            }
        }
        val visible = if (obj["visible"] != null) readVisible(obj["visible"], id) else node.visible
        nodes[id] = node.copy(props = props, children = children, visible = visible)
        pendingNodes += id
        cachedSpec = null
    }

    private fun readChildren(raw: JsonValue?, id: String): List<String> {
        if (raw == null) return emptyList()
        val elements =
            (raw as? JsonValue.Arr)?.elements
                ?: return emptyList<String>().also {
                    diagnose(lineNumber, "invalid_children", "\"children\" lists node ids", id)
                }
        val ids = elements.mapNotNull { child ->
            (child as? JsonValue.Str)?.value?.takeIf(::isId)
                ?: null.also { diagnose(lineNumber, "invalid_child", "A child is a node id", id) }
        }
        return cappedChildren(ids, id)
    }

    private fun cappedChildren(ids: List<String>, id: String): List<String> {
        val distinct = ids.distinct()
        if (distinct.size <= GenUiSpec.MAX_CHILDREN) return distinct
        diagnose(
            lineNumber,
            "too_many_children",
            "A node lists at most ${GenUiSpec.MAX_CHILDREN} children",
            id,
        )
        return distinct.take(GenUiSpec.MAX_CHILDREN)
    }

    private fun readVisible(raw: JsonValue?, id: String): GenUiExpr? {
        if (raw == null) return null
        return when (val expr = GenUiExpr.fromJson(raw)) {
            is ParseResult.Success -> expr.value
            is ParseResult.Failure ->
                null.also {
                    diagnose(lineNumber, "invalid_visible", expr.issues.first().message, id)
                }
        }
    }

    private fun readEvents(
        raw: JsonValue?,
        component: GenUiComponent<*>?,
        id: String,
    ): Map<String, GenUiAction> {
        if (raw == null) return emptyMap()
        val fields =
            (raw as? JsonValue.Obj)?.fields
                ?: return emptyMap<String, GenUiAction>().also {
                    diagnose(lineNumber, "invalid_on", "\"on\" maps events to actions", id)
                }
        val out = LinkedHashMap<String, GenUiAction>()
        for ((event, actionJson) in fields) {
            if (component != null && event !in component.events) {
                diagnose(lineNumber, "unknown_event", "${component.type} has no '$event' event", id)
                continue
            }
            when (val action = GenUiAction.fromJson(actionJson)) {
                is ParseResult.Success -> out[event] = action.value
                is ParseResult.Failure ->
                    diagnose(lineNumber, "invalid_action", action.issues.first().message, id)
            }
        }
        return out
    }

    private fun checkProps(
        component: GenUiComponent<*>?,
        props: JsonValue.Obj,
        id: String,
    ): JsonValue.Obj? {
        var fields = (rewriteBinds(props) as JsonValue.Obj).fields
        if (component == null) return JsonValue.Obj(fields)
        val known = component.propNames
        if (known.isNotEmpty()) {
            val unknown = fields.keys - known
            if (unknown.isNotEmpty()) {
                diagnose(
                    lineNumber,
                    "unknown_props",
                    "${component.type} has no ${unknown.joinToString()}",
                    id,
                )
                fields = fields.filterKeys { it in known }
            }
        }
        val checked = JsonValue.Obj(fields)
        val result = component.decode(checked)
        if (result is ParseResult.Failure) {
            val detail =
                result.issues.take(3).joinToString("; ") {
                    "${it.pathString.ifEmpty { "props" }}: ${it.message}"
                }
            diagnose(lineNumber, "invalid_props", "${component.type} props: $detail", id)
            return null
        }
        return checked
    }

    private fun rewriteBinds(value: JsonValue): JsonValue =
        when (value) {
            is JsonValue.Obj -> {
                val bind = (value.fields["\$bind"] as? JsonValue.Str)?.value
                if (value.fields.size == 1 && bind != null && GenUiPaths.isValid(bind)) {
                    JsonValue.Str("{{$bind}}")
                } else {
                    JsonValue.Obj(value.fields.mapValues { rewriteBinds(it.value) })
                }
            }
            is JsonValue.Arr -> JsonValue.Arr(value.elements.map(::rewriteBinds))
            else -> value
        }

    private fun diagnose(line: Int, code: String, message: String, nodeId: String? = null) {
        if (diagnosticList.size < MAX_DIAGNOSTICS)
            diagnosticList += GenUiDiagnostic(line, code, message, nodeId)
    }

    private fun drainUpdate(): GenUiUpdate {
        val update =
            GenUiUpdate(pendingReset, pendingMeta, pendingNodes.toSet(), pendingState.toSet())
        pendingReset = false
        pendingMeta = false
        pendingNodes.clear()
        pendingState.clear()
        return update
    }

    public companion object {
        /** The most diagnostics one parser keeps. */
        public const val MAX_DIAGNOSTICS: Int = 100

        // A snapshot wraps nodes and props in two more objects than a line does.
        private const val SNAPSHOT_JSON_DEPTH = GenUiSpec.MAX_JSON_DEPTH + 2

        private val ID = Regex("^[a-zA-Z0-9_-]{1,40}$")

        internal fun isId(value: String): Boolean = ID.matches(value)

        internal fun utf8Size(text: String): Int {
            var size = 0
            for (ch in text) {
                size +=
                    when {
                        ch.code < 0x80 -> 1
                        ch.code < 0x800 || ch.isSurrogate() -> 2
                        else -> 3
                    }
            }
            return size
        }
    }
}
