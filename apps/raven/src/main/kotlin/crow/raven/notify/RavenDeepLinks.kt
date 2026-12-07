package crow.raven.notify

import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Parsed notification / external deep link targeting a raven or one of its pending approvals
 * (`RAVEN-R6.md` §5).
 */
public sealed interface RavenDeepLink {
    /** Target raven identifier (`AgentProfile.id`). */
    public val ravenId: String

    /** Opens [ravenId]'s conversation (`raven://agent/<id>`). */
    public data class Agent(override val ravenId: String) : RavenDeepLink

    /**
     * Opens [ravenId]'s conversation scrolled to pending approval [approvalId]
     * (`raven://agent/<id>/approval/<aprId>`).
     */
    public data class Approval(
        override val ravenId: String,
        public val approvalId: String,
    ) : RavenDeepLink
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

/**
 * Parses `raven://agent/<id>` and `raven://agent/<id>/approval/<aprId>` deep links.
 *
 * Returns `null` for any other scheme, host, or malformed path so unknown links are ignored safely.
 */
public fun parseRavenDeepLink(uri: String): RavenDeepLink? {
    val trimmed = uri.trim()
    if (!trimmed.startsWith("raven://", ignoreCase = true)) return null
    val parsed = runCatching { URI(trimmed) }.getOrNull() ?: return null
    if (!parsed.scheme.equals("raven", ignoreCase = true)) return null
    if (!parsed.host.equals("agent", ignoreCase = true)) return null
    val rawPath = parsed.rawPath.orEmpty()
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

private fun encodeSegment(segment: String): String =
    URLEncoder.encode(segment, "UTF-8").replace("+", "%20")

private fun decodeSegment(segment: String): String? =
    runCatching { URLDecoder.decode(segment, "UTF-8") }.getOrNull()
