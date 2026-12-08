package crow.raven.notify

import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Parsed notification, assistant, or external deep link targeting a raven or one of its pending
 * approvals (`RAVEN-R6.md` §5, `RAVEN-R8.md` §4.2).
 */
public sealed interface RavenDeepLink {
    /** Opens [ravenId]'s conversation (`raven://agent/<id>`). */
    public data class Agent(public val ravenId: String) : RavenDeepLink

    /**
     * Opens [ravenId]'s conversation scrolled to pending approval [approvalId]
     * (`raven://agent/<id>/approval/<aprId>`).
     */
    public data class Approval(
        public val ravenId: String,
        public val approvalId: String,
    ) : RavenDeepLink

    /**
     * Opens the primary raven's conversation and focuses the composer
     * (`raven://assistant[?token=<id>]`). When [token] matches a single-use snapshot buffered in
     * `AndroidAssistantRelay`, attaches a dismissible screen-context chip above the composer.
     */
    public data class Assistant(
        public val token: String? = null,
    ) : RavenDeepLink

    /**
     * Opens the primary raven's conversation and focuses the composer for a new message
     * (`raven://new`, static launcher shortcut).
     */
    public data object NewMessage : RavenDeepLink

    /** Opens the Ravens list page (`raven://ravens`, static launcher shortcut). */
    public data object Ravens : RavenDeepLink
}

/**
 * One-shot scroll request telling `ConversationScreen` to bring [conversationId]'s pending
 * approval card into view when opened via a `raven://agent/<id>/approval/<aprId>` deep link.
 */
public data class ApprovalFocusRequest(
    public val conversationId: String,
    public val approvalId: String,
    /** Monotonic token so tapping the same approval notification twice re-scrolls cleanly. */
    public val sequence: Long,
)

/** Builds the canonical deep link opening [ravenId]'s conversation. */
public fun agentDeepLink(ravenId: String): String =
    "raven://agent/${encodeSegment(ravenId)}"

/** Builds the canonical deep link opening [ravenId]'s pending [approvalId] card. */
public fun approvalDeepLink(ravenId: String, approvalId: String): String =
    "raven://agent/${encodeSegment(ravenId)}/approval/${encodeSegment(approvalId)}"

/** Builds the canonical assistant handoff deep link carrying single-use [token]. */
public fun assistantDeepLink(token: String? = null): String {
    val clean = token?.trim()?.takeIf { it.isNotEmpty() }
    return if (clean != null) "raven://assistant?token=${encodeSegment(clean)}" else "raven://assistant"
}

/** Canonical deep link for the "New message" static shortcut (`raven://new`). */
public const val NEW_MESSAGE_DEEP_LINK: String = "raven://new"

/** Canonical deep link for the "Ravens" static shortcut (`raven://ravens`). */
public const val RAVENS_DEEP_LINK: String = "raven://ravens"

/**
 * Parses `raven://agent/<id>`, `raven://agent/<id>/approval/<aprId>`,
 * `raven://assistant[?token=<id>]`, `raven://new`, and `raven://ravens` deep links.
 *
 * Returns `null` for any other scheme, host, or malformed path so unknown links are ignored safely.
 */
public fun parseRavenDeepLink(uri: String): RavenDeepLink? {
    val trimmed = uri.trim()
    if (!trimmed.startsWith("raven://", ignoreCase = true)) return null
    val parsed = runCatching { URI(trimmed) }.getOrNull() ?: return null
    if (!parsed.scheme.equals("raven", ignoreCase = true)) return null
    val rawPath = parsed.rawPath.orEmpty()
    if (parsed.host.equals("assistant", ignoreCase = true)) {
        if (rawPath.isNotEmpty() && rawPath != "/") return null
        val token = extractQueryParam(parsed.rawQuery, "token")?.trim()?.takeIf { it.isNotEmpty() }
        return RavenDeepLink.Assistant(token = token)
    }
    if (parsed.host.equals("new", ignoreCase = true)) {
        return if (rawPath.isEmpty() || rawPath == "/") RavenDeepLink.NewMessage else null
    }
    if (parsed.host.equals("ravens", ignoreCase = true)) {
        return if (rawPath.isEmpty() || rawPath == "/") RavenDeepLink.Ravens else null
    }
    if (!parsed.host.equals("agent", ignoreCase = true)) return null
    val segments = rawPath.split('/').filter { it.isNotEmpty() }.mapNotNull(::decodeSegment)
    return when {
        segments.size == 1 && segments[0].isNotBlank() ->
            RavenDeepLink.Agent(segments[0])
        segments.size == 3 &&
            segments[0].isNotBlank() &&
            segments[1] == "approval" &&
            segments[2].isNotBlank() ->
            RavenDeepLink.Approval(segments[0], segments[2])
        else -> null
    }
}

private fun extractQueryParam(rawQuery: String?, key: String): String? {
    if (rawQuery.isNullOrEmpty()) return null
    for (pair in rawQuery.split('&')) {
        if (pair.isEmpty()) continue
        val eq = pair.indexOf('=')
        val rawKey = if (eq >= 0) pair.substring(0, eq) else pair
        if (decodeSegment(rawKey) != key) continue
        val rawVal = if (eq >= 0) pair.substring(eq + 1) else ""
        return decodeSegment(rawVal)
    }
    return null
}

private fun encodeSegment(segment: String): String =
    URLEncoder.encode(segment, "UTF-8").replace("+", "%20")

private fun decodeSegment(segment: String): String? =
    runCatching { URLDecoder.decode(segment, "UTF-8") }.getOrNull()
