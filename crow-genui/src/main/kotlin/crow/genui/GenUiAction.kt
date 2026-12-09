package crow.genui

import crow.schema.JsonValue
import crow.schema.ParseResult
import crow.schema.ValidationIssue
import java.net.URI

/**
 * What a control on a generated card does when the person taps it. The set is closed: a card can
 * change its own state, send the person's message, ask the app to run one of its tools, or open a
 * web page, and nothing else. None of them fires on mount, render or state change; only a tap runs
 * one, and the app decides how (an approval, a confirmation sheet, or straight away).
 *
 * JSON form: `{"action":"set_state","path":"/day","value":"sun"}`,
 * `{"action":"send_message","text":"Save my plan","includeState":["/day"]}`,
 * `{"action":"call_tool","tool":"set_alarm","args":{"time":{"$bind":"/time"}}}`,
 * `{"action":"open_url","url":"https://example.com"}`.
 */
public sealed interface GenUiAction {
    /** Writes [value] at [path] in the card's own state. Local only; it never leaves the card. */
    public data class SetState(public val path: String, public val value: GenUiValue) : GenUiAction

    /**
     * Sends [text] as a message, followed by the values at [includeState] (as `label: value` lines
     * the app formats). [text] may contain `{{/path}}`.
     */
    public data class SendMessage(
        public val text: String,
        public val includeState: List<String> = emptyList(),
    ) : GenUiAction

    /**
     * Asks the app to run its tool [tool] with [args]. A `{"$bind":"/path"}` argument is replaced
     * by that state value when the person taps. The card never runs a tool itself: the app routes
     * the request through the same approvals as a tool call the model made.
     */
    public data class CallTool(public val tool: String, public val args: JsonValue.Obj) :
        GenUiAction

    /** Opens [url], which is always `https://`. */
    public data class OpenUrl(public val url: String) : GenUiAction

    /** This action in its JSON form. */
    public fun toJson(): JsonValue.Obj =
        when (this) {
            is SetState ->
                obj("action" to str("set_state"), "path" to str(path), "value" to value.toJson())
            is SendMessage ->
                if (includeState.isEmpty()) {
                    obj("action" to str("send_message"), "text" to str(text))
                } else {
                    obj(
                        "action" to str("send_message"),
                        "text" to str(text),
                        "includeState" to JsonValue.Arr(includeState.map(::str)),
                    )
                }
            is CallTool -> obj("action" to str("call_tool"), "tool" to str(tool), "args" to args)
            is OpenUrl -> obj("action" to str("open_url"), "url" to str(url))
        }

    public companion object {
        /** The longest [SendMessage.text], in characters. */
        public const val MAX_TEXT: Int = 2_000

        /** The most paths one [SendMessage] may include. */
        public const val MAX_INCLUDED_STATE: Int = 16

        /** The longest [OpenUrl.url], in characters. */
        public const val MAX_URL: Int = 2_048

        private val TOOL_NAME = Regex("^[a-zA-Z][a-zA-Z0-9_]{0,63}$")

        /** Reads an action from its JSON form, rejecting anything outside the closed set. */
        public fun fromJson(json: JsonValue): ParseResult<GenUiAction> {
            val fields =
                (json as? JsonValue.Obj)?.fields ?: return fail("An action is a JSON object")
            val kind =
                (fields["action"] as? JsonValue.Str)?.value
                    ?: return fail("An action names its \"action\"")
            return when (kind) {
                "set_state" -> {
                    val path =
                        path(fields["path"]) ?: return fail("set_state needs a state \"path\"")
                    val value =
                        fields["value"]?.let(GenUiValue::fromJson)
                            ?: return fail("set_state needs a flat \"value\"")
                    ParseResult.Success(SetState(path, value))
                }
                "send_message" -> {
                    val text = (fields["text"] as? JsonValue.Str)?.value?.trim()
                    if (text.isNullOrEmpty()) return fail("send_message needs \"text\"")
                    if (text.length > MAX_TEXT)
                        return fail("send_message text is at most $MAX_TEXT characters")
                    val include =
                        when (val raw = fields["includeState"]) {
                            null -> emptyList()
                            is JsonValue.Arr ->
                                raw.elements.map {
                                    path(it) ?: return fail("includeState lists state paths")
                                }
                            else -> return fail("includeState lists state paths")
                        }
                    if (include.size > MAX_INCLUDED_STATE)
                        return fail("includeState lists at most $MAX_INCLUDED_STATE paths")
                    ParseResult.Success(SendMessage(text, include.distinct()))
                }
                "call_tool" -> {
                    val tool = (fields["tool"] as? JsonValue.Str)?.value
                    if (tool == null || !TOOL_NAME.matches(tool))
                        return fail("call_tool needs a tool name")
                    val args =
                        when (val raw = fields["args"]) {
                            null -> JsonValue.Obj(emptyMap())
                            is JsonValue.Obj -> raw
                            else -> return fail("call_tool \"args\" is an object")
                        }
                    ParseResult.Success(CallTool(tool, args))
                }
                "open_url" -> {
                    val url =
                        (fields["url"] as? JsonValue.Str)?.value
                            ?: return fail("open_url needs a \"url\"")
                    if (!isSafeHttpsUrl(url)) return fail("open_url opens https:// links only")
                    ParseResult.Success(OpenUrl(url))
                }
                else ->
                    fail(
                        "Unknown action '$kind' (use set_state, send_message, call_tool or open_url)"
                    )
            }
        }

        /**
         * Whether [url] is an absolute `https://` link with an ASCII host (punycode for an
         * international name, so one script can't pass for another) and no credentials, spaces or
         * control characters: the only kind a card may open.
         */
        public fun isSafeHttpsUrl(url: String): Boolean {
            if (url.length > MAX_URL || !url.startsWith("https://")) return false
            if (url.any { it.isWhitespace() || it.isISOControl() || it == '\\' }) return false
            val uri =
                try {
                    URI(url)
                } catch (_: Exception) {
                    return false
                }
            // URI gives no host for a non-ASCII name, which rejects Unicode hosts.
            return uri.scheme == "https" && !uri.host.isNullOrEmpty() && uri.rawUserInfo == null
        }

        private fun path(json: JsonValue?): String? =
            (json as? JsonValue.Str)?.value?.takeIf(GenUiPaths::isValid)

        private fun fail(message: String): ParseResult<Nothing> =
            ParseResult.Failure(listOf(ValidationIssue(code = "invalid_action", message = message)))

        private fun str(value: String): JsonValue.Str = JsonValue.Str(value)

        private fun obj(vararg fields: Pair<String, JsonValue>): JsonValue.Obj =
            JsonValue.Obj(linkedMapOf(*fields))
    }
}
