package crow.genui

import crow.schema.JsonValue
import crow.signals.Signal
import crow.signals.signal
import crow.signals.untrack

/**
 * A card's local state: one signal per path, so moving a slider bound to `/budget` updates only the
 * nodes that read `/budget`.
 *
 * The spec's `state` lines [seed] it; the person's edits [set] it. A seed never overwrites a value
 * the person already changed, so a line that streams in late can't undo their input. [snapshot] and
 * [restore] carry the person's edits across a restart.
 *
 * Reads ([read], [interpolate], [evaluate]) are reactive inside a derived value, effect or `@Ui`
 * body; the [peek] forms and the tap-time resolvers are not.
 */
public class GenUiStateStore(initial: Map<String, GenUiValue> = emptyMap()) {
    private val signals = LinkedHashMap<String, Signal<GenUiValue>>()
    private val written = LinkedHashSet<String>()
    private val edited = LinkedHashSet<String>()

    init {
        seedAll(initial)
    }

    /**
     * The value at [path] ([GenUiValue.Null] when unset), tracked by the reactive scope reading it.
     */
    public fun read(path: String): GenUiValue = slot(path)?.value ?: GenUiValue.Null

    /** Every slot's signal, for the leak checks in tests. */
    internal fun reactiveSources(): List<crow.signals.Read<*>> = signals.values.toList()

    /** The value at [path] without tracking it. */
    public fun peek(path: String): GenUiValue = signals[path]?.peek() ?: GenUiValue.Null

    /**
     * Writes the person's [value] at [path] (an input change or a `set_state` tap). Returns false,
     * changing nothing, for an invalid path, a value over [GenUiSpec.MAX_STATE_VALUE_BYTES], or a
     * new path once [GenUiSpec.MAX_STATE_KEYS] are in use.
     */
    public fun set(path: String, value: GenUiValue): Boolean {
        if (!write(path, value)) return false
        edited += path
        onEdit?.invoke()
        return true
    }

    /** Called after each accepted [set]; [GenUiStateRegistry] uses it to report edits. */
    internal var onEdit: (() -> Unit)? = null

    /** Writes the spec's initial [value] at [path], unless the person already changed it. */
    public fun seed(path: String, value: GenUiValue): Boolean =
        path !in edited && write(path, value)

    /** [seed]s every entry of [values]. */
    public fun seedAll(values: Map<String, GenUiValue>) {
        for ((path, value) in values) seed(path, value)
    }

    /** Whether the person changed [path] (through [set] or [restore]). */
    public fun isEdited(path: String): Boolean = path in edited

    /**
     * Replaces each `{{/path}}` in [template] with that value's [GenUiValue.displayText] (nothing
     * when unset), tracking the paths it read.
     */
    public fun interpolate(template: String): String = interpolate(template, ::read)

    /** Evaluates [expr] against this state, tracking the paths it read. */
    public fun evaluate(expr: GenUiExpr): Boolean = expr.evaluate(::read)

    /**
     * The arguments a `call_tool` tap sends: [args] with every `{"$bind":"/path"}` replaced by the
     * current value at that path, read without tracking.
     */
    public fun resolveArgs(args: JsonValue.Obj): JsonValue.Obj = resolveBinds(args) as JsonValue.Obj

    /**
     * The message a `send_message` tap sends: its text with `{{/path}}` filled in, then one `name:
     * value` line per included path (the path without its leading `/`), read without tracking.
     */
    public fun resolveMessage(action: GenUiAction.SendMessage): String = buildString {
        append(interpolate(action.text, ::peek).trim())
        for (path in action.includeState) {
            append('\n')
                .append(path.removePrefix("/"))
                .append(": ")
                .append(peek(path).displayText())
        }
    }

    /**
     * The person's edits, for saving with the message: at most [MAX_SNAPSHOT_BYTES] of JSON, oldest
     * edits first.
     */
    public fun snapshot(): Map<String, GenUiValue> {
        val out = LinkedHashMap<String, GenUiValue>()
        var size = 0
        for (path in edited) {
            val value = peek(path)
            size +=
                GenUiStreamParser.utf8Size(path) +
                    GenUiStreamParser.utf8Size(value.toJson().toJsonString())
            if (size > MAX_SNAPSHOT_BYTES) break
            out[path] = value
        }
        return out
    }

    /** Puts back edits a [snapshot] saved. Invalid entries are skipped. */
    public fun restore(edits: Map<String, GenUiValue>) {
        for ((path, value) in edits) set(path, value)
    }

    private fun write(path: String, value: GenUiValue): Boolean {
        if (!GenUiPaths.isValid(path)) return false
        if (
            GenUiStreamParser.utf8Size(value.toJson().toJsonString()) >
                GenUiSpec.MAX_STATE_VALUE_BYTES
        )
            return false
        if (path !in written && written.size >= GenUiSpec.MAX_STATE_KEYS) return false
        val slot = slot(path) ?: return false
        written += path
        slot.value = value
        return true
    }

    // Reads of a path nobody set yet get a slot too, so a later write reaches them. Paths come
    // from a spec of at most MAX_BYTES, but the slot count is capped anyway.
    private fun slot(path: String): Signal<GenUiValue>? {
        signals[path]?.let {
            return it
        }
        if (!GenUiPaths.isValid(path) || signals.size >= MAX_SLOTS) return null
        return untrack { signal<GenUiValue>(GenUiValue.Null) }.also { signals[path] = it }
    }

    private fun resolveBinds(value: JsonValue): JsonValue =
        when (value) {
            is JsonValue.Obj -> {
                val bind = (value.fields["\$bind"] as? JsonValue.Str)?.value
                if (value.fields.size == 1 && bind != null && GenUiPaths.isValid(bind)) {
                    peek(bind).toJson()
                } else {
                    JsonValue.Obj(value.fields.mapValues { resolveBinds(it.value) })
                }
            }
            is JsonValue.Arr -> JsonValue.Arr(value.elements.map(::resolveBinds))
            else -> value
        }

    public companion object {
        /** The most JSON bytes [snapshot] returns. */
        public const val MAX_SNAPSHOT_BYTES: Int = 8 * 1024

        // Written paths are capped at MAX_STATE_KEYS; reads may name a few more.
        private const val MAX_SLOTS = 256

        private val TEMPLATE = Regex("\\{\\{(/[a-zA-Z0-9_/-]{1,124})\\}\\}")

        private fun interpolate(template: String, read: (String) -> GenUiValue): String {
            if (!template.contains("{{")) return template
            return TEMPLATE.replace(template) { match ->
                val path = match.groupValues[1]
                if (GenUiPaths.isValid(path)) read(path).displayText() else match.value
            }
        }
    }
}
