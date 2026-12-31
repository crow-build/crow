package crow.raven.safety

import crow.agent.AgentEvent
import crow.agent.Capability
import crow.agent.CapabilityGrantState
import crow.agent.GrantDuration
import crow.agent.InterAgentTools
import crow.agent.ScopeMode
import crow.agent.VaultAuditEntry
import crow.agent.VaultAuditOutcome
import crow.agent.WebSearchTools
import crow.agent.android.AgentActivityEntry
import crow.raven.ravens.RavenScopes
import crow.schema.JsonParser
import crow.schema.JsonValue
import crow.schema.ParseResult
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/**
 * Pure-JVM presentation metadata for one active R7 [Capability] (`RAVEN-R7.md` §§2–3).
 *
 * Kept free of UI and Android imports so formatters and summary logic run in fast JVM tests.
 */
internal data class CapabilityInfo(
    val capability: Capability,
    val label: String,
    val shortLabel: String,
    val description: String,
    val isAlwaysAsk: Boolean = false,
)

/** Active R7 capability metadata and human-readable summary formatters. */
internal object CapabilityMeta {
    val active: List<CapabilityInfo> =
        listOf(
            CapabilityInfo(
                capability = Capability.WorkspaceRead,
                label = "Read files",
                shortLabel = "Read",
                description = "Read and search workspace notes and files",
            ),
            CapabilityInfo(
                capability = Capability.WorkspaceWrite,
                label = "Write files",
                shortLabel = "Write",
                description = "Save and edit notes and workspace files",
            ),
            CapabilityInfo(
                capability = Capability.WorkspaceShell,
                label = "Shell",
                shortLabel = "Shell",
                description = "Run confined workspace shell commands",
                isAlwaysAsk = true,
            ),
            CapabilityInfo(
                capability = Capability.Timers,
                label = "Timers",
                shortLabel = "Timers",
                description = "Schedule and cancel follow-up timers",
            ),
            CapabilityInfo(
                capability = Capability.Intents,
                label = "Open apps",
                shortLabel = "Apps",
                description = "Alarms, calendar and email drafts, maps, the dialer, apps and settings",
            ),
            CapabilityInfo(
                capability = Capability.NotificationListener,
                label = "Notifications",
                shortLabel = "Notifications",
                description = "Read and reply to notifications from apps you allow",
            ),
            CapabilityInfo(
                capability = Capability.ScreenContext,
                label = "Screen text",
                shortLabel = "Screen text",
                description = "Attach visible screen text when invoked as your digital assistant",
            ),
            CapabilityInfo(
                capability = Capability.Location,
                label = "Location",
                shortLabel = "Location",
                description = "Read the phone's location while Raven is open",
            ),
            CapabilityInfo(
                capability = Capability.Contacts,
                label = "Contacts",
                shortLabel = "Contacts",
                description = "Search the phone's contacts (read-only)",
            ),
            CapabilityInfo(
                capability = Capability.Calendar,
                label = "Calendar",
                shortLabel = "Calendar",
                description = "Read events from the phone's calendar",
            ),
            CapabilityInfo(
                capability = Capability.WebSearch,
                label = "Web search",
                shortLabel = "Web search",
                description = "Search the web through OpenRouter, paid from your credits",
            ),
            CapabilityInfo(
                capability = Capability.ImageGeneration,
                label = "Images",
                shortLabel = "Images",
                description = "Generate images with fal.ai",
            ),
            CapabilityInfo(
                capability = Capability.Vault,
                label = "Vault",
                shortLabel = "Vault",
                description = "Use vault items explicitly shared with this raven",
            ),
        )

    private val byCapability: Map<Capability, CapabilityInfo> =
        active.associateBy { it.capability }

    fun info(capability: Capability): CapabilityInfo =
        byCapability[capability]
            ?: CapabilityInfo(
                capability = capability,
                label = capability.name,
                shortLabel = capability.name,
                description = capability.name,
            )

    fun label(capability: Capability): String = info(capability).label

    /**
     * What a person can pick for [capability], most open first. One that asks every time anyway
     * has no "Allow": it would promise something the harness never does.
     */
    fun choices(capability: Capability): List<CapabilityGrantState> =
        if (info(capability).isAlwaysAsk) {
            listOf(CapabilityGrantState.Ask, CapabilityGrantState.Denied)
        } else {
            listOf(CapabilityGrantState.Allowed, CapabilityGrantState.Ask, CapabilityGrantState.Denied)
        }

    /** Where [state] is in [choices]. */
    fun choiceIndex(capability: Capability, state: CapabilityGrantState): Int {
        val shown =
            if (info(capability).isAlwaysAsk && state == CapabilityGrantState.Allowed) {
                CapabilityGrantState.Ask
            } else {
                state
            }
        return choices(capability).indexOf(shown)
    }

    /** The name of [state] as a choice. */
    fun choiceLabel(state: CapabilityGrantState): String =
        when (state) {
            CapabilityGrantState.Allowed -> "Allow"
            CapabilityGrantState.Ask -> "Ask first"
            CapabilityGrantState.Denied -> "Off"
        }

    /**
     * One-line summary for the new-raven scope confirmation card (`RAVEN-R7.md` §2), e.g.:
     * `"Shopping will use: Files · Timers · Images · Shell (always asks)"` in Simple mode, or
     * `"Shopping will ask before using any capability."` when every active capability is `Ask`.
     */
    fun formatCreationSummary(
        ravenName: String,
        scopes: Map<Capability, CapabilityGrantState>,
        mode: ScopeMode,
    ): String {
        val name = ravenName.trim().ifEmpty { "This raven" }
        val states =
            RavenScopes.ACTIVE_CAPABILITIES.associateWith { cap ->
                scopes[cap] ?: CapabilityGrantState.Ask
            }
        if (states.values.all { it == CapabilityGrantState.Ask }) {
            return if (mode == ScopeMode.Strict) {
                "$name will ask before using any capability (Strict mode)."
            } else {
                "$name will ask before using any capability."
            }
        }
        if (states.values.all { it == CapabilityGrantState.Denied }) {
            return "$name won't have any capabilities enabled."
        }

        val parts = ArrayList<String>()
        val readAllowed = states[Capability.WorkspaceRead] == CapabilityGrantState.Allowed
        val writeAllowed = states[Capability.WorkspaceWrite] == CapabilityGrantState.Allowed
        when {
            readAllowed && writeAllowed -> parts += "Files"
            readAllowed -> parts += "Read files"
            writeAllowed -> parts += "Write files"
        }
        if (states[Capability.Timers] == CapabilityGrantState.Allowed) parts += "Timers"
        if (states[Capability.Intents] == CapabilityGrantState.Allowed) parts += "Apps"
        if (states[Capability.NotificationListener] == CapabilityGrantState.Allowed) parts += "Notifications"
        if (states[Capability.ScreenContext] == CapabilityGrantState.Allowed) parts += "Screen text"
        if (states[Capability.Location] == CapabilityGrantState.Allowed) parts += "Location"
        if (states[Capability.Contacts] == CapabilityGrantState.Allowed) parts += "Contacts"
        if (states[Capability.Calendar] == CapabilityGrantState.Allowed) parts += "Calendar"
        if (states[Capability.WebSearch] == CapabilityGrantState.Allowed) parts += "Web search"
        if (states[Capability.ImageGeneration] == CapabilityGrantState.Allowed) parts += "Images"
        if (states[Capability.Vault] == CapabilityGrantState.Allowed) parts += "Vault"
        val shellState = states[Capability.WorkspaceShell]
        if (shellState == CapabilityGrantState.Allowed || shellState == CapabilityGrantState.Ask) {
            parts += "Shell (always asks)"
        }

        if (parts.isEmpty()) {
            val askOthers =
                RavenScopes.ACTIVE_CAPABILITIES.filter { states[it] == CapabilityGrantState.Ask }
                    .map(::label)
            return if (askOthers.isEmpty()) {
                "$name won't have any capabilities enabled."
            } else {
                "$name will ask before using: ${askOthers.joinToString(" · ")}"
            }
        }
        return "$name will use: ${parts.joinToString(" · ")}"
    }
}

/** Activity log filter pills. */
public enum class ActivityFilter(public val label: String) {
    All("All"),
    Actions("Actions"),
    Approvals("Approvals"),
    Vault("Vault"),
    Receipts("Receipts"),
}

/** Category of one formatted [ActivityItem]. */
public enum class ActivityCategory {
    Action,
    Approval,
    Vault,
    Receipt,
}

/** Visual tone for an [ActivityItem] row icon. */
public enum class ActivityTone {
    Neutral,
    Positive,
    Warning,
    Error,
}

/** One human-readable row rendered on `ActivityLogScreen`, guaranteed free of raw JSON or secrets. */
public data class ActivityItem(
    val id: String,
    val agentId: String,
    val ravenName: String,
    val description: String,
    val timestampMillis: Long,
    val category: ActivityCategory,
    val tone: ActivityTone,
    val runId: String? = null,
)

/**
 * Pure-JVM formatter translating durable [AgentActivityEntry] lists from `AgentHost.readActivity`
 * into human-readable [ActivityItem] rows (`RAVEN-R7.md` §3).
 *
 * Security invariant: never embeds raw tool arguments JSON, file contents, shell command strings,
 * tool outputs, or vault/secret values in any row description.
 */
internal object ActivityFormatter {
    private const val LABEL_LIMIT = 48

    /** Wording for one intent tool: pending, done, failed, and as an action ("Asked to …"). */
    private class IntentWords(val pending: String, val done: String, val failed: String, val action: String)

    // Fixed wording only: phone numbers, addresses, drafts, contacts, event text, and coordinates
    // never reach the log.
    private val INTENT_WORDS: Map<String, IntentWords> =
        mapOf(
            "set_alarm" to
                IntentWords("Setting an alarm", "Set an alarm in the clock app", "Couldn't set the alarm", "set an alarm"),
            "set_countdown" to
                IntentWords("Starting a countdown", "Started a countdown in the clock app", "Couldn't start the countdown", "start a countdown"),
            "insert_calendar_event" to
                IntentWords("Drafting a calendar event", "Opened a calendar event draft", "Couldn't open the calendar", "draft a calendar event"),
            "compose_email" to
                IntentWords("Drafting an email", "Opened an email draft", "Couldn't open an email draft", "draft an email"),
            "share_text" to
                IntentWords("Sharing text", "Opened the share sheet", "Couldn't open the share sheet", "share text"),
            "dial_number" to
                IntentWords("Filling in the dialer", "Opened the dialer", "Couldn't open the dialer", "fill in the dialer"),
            "open_maps" to IntentWords("Opening maps", "Opened maps", "Couldn't open maps", "open maps"),
            "open_app" to IntentWords("Opening an app", "Opened an app", "Couldn't open the app", "open an app"),
            "open_settings" to
                IntentWords("Opening settings", "Opened settings", "Couldn't open settings", "open a settings page"),
            "get_location" to
                IntentWords("Checking your location", "Checked your location", "Couldn't check your location", "check your location"),
            "search_contacts" to
                IntentWords("Searching contacts", "Searched contacts", "Couldn't search contacts", "search contacts"),
            "list_calendar_events" to
                IntentWords("Checking your calendar", "Checked your calendar", "Couldn't check your calendar", "check your calendar"),
            "list_notifications" to
                IntentWords("Checking notifications", "Checked notifications", "Couldn't check notifications", "check notifications"),
            "triage_notifications" to
                IntentWords("Sorting notifications", "Sorted notifications", "Couldn't sort notifications", "sort notifications"),
            "read_notification" to
                IntentWords("Reading notifications", "Read notifications", "Couldn't read notifications", "read notifications"),
            "reply_notification" to
                IntentWords(
                    "Replying to a notification",
                    "Replied to a notification",
                    "Couldn't reply to the notification",
                    "reply to a notification",
                ),
        )

    fun format(
        entries: List<AgentActivityEntry>,
        ravenNames: Map<String, String>,
    ): List<ActivityItem> {
        if (entries.isEmpty()) return emptyList()

        // Index requests by (agentId, runId, callId) and approvalId so results and decisions can
        // produce concise single human descriptions without duplicating every tool call.
        val toolRequests = HashMap<Triple<String, String, String>, AgentEvent.ToolCallRequested>()
        val toolResultsByCall = HashSet<Triple<String, String, String>>()
        val approvalRequests = HashMap<Pair<String, String>, AgentEvent.ApprovalRequested>()
        val grantTimestamps = HashSet<Pair<String, Long>>()

        for (entry in entries) {
            when (val ev = entry.event) {
                is AgentEvent.ToolCallRequested ->
                    toolRequests[Triple(entry.agentId, ev.runId, ev.callId)] = ev
                is AgentEvent.ToolResult ->
                    toolResultsByCall += Triple(entry.agentId, ev.runId, ev.callId)
                is AgentEvent.ApprovalRequested ->
                    approvalRequests[entry.agentId to ev.approvalId] = ev
                is AgentEvent.CapabilityGranted ->
                    grantTimestamps += entry.agentId to ev.timestampMillis
                else -> Unit
            }
        }

        val items = ArrayList<ActivityItem>(entries.size)
        for (entry in entries) {
            val ravenName = ravenNames[entry.agentId] ?: entry.agentId
            val id = "${entry.agentId}:${entry.seq}"
            when (val ev = entry.event) {
                is AgentEvent.ToolResult -> {
                    val req = toolRequests[Triple(entry.agentId, ev.runId, ev.callId)]
                    val desc =
                        formatCompletedTool(
                            toolName = ev.toolName,
                            argumentsJson = req?.argumentsJson,
                            isError = ev.isError,
                            ravenNames = ravenNames,
                        )
                    items +=
                        ActivityItem(
                            id = id,
                            agentId = entry.agentId,
                            ravenName = ravenName,
                            description = desc,
                            timestampMillis = ev.timestampMillis,
                            category = ActivityCategory.Action,
                            tone = if (ev.isError) ActivityTone.Error else ActivityTone.Neutral,
                            runId = ev.runId.takeIf { it.isNotBlank() },
                        )
                }
                is AgentEvent.ToolCallRequested -> {
                    // Only show pending/uncompleted tool requests; completed ones appear via ToolResult.
                    if (Triple(entry.agentId, ev.runId, ev.callId) !in toolResultsByCall) {
                        items +=
                            ActivityItem(
                                id = id,
                                agentId = entry.agentId,
                                ravenName = ravenName,
                                description = formatPendingTool(ev.toolName, ev.argumentsJson, ravenNames),
                                timestampMillis = ev.timestampMillis,
                                category = ActivityCategory.Action,
                                tone = ActivityTone.Neutral,
                                runId = ev.runId.takeIf { it.isNotBlank() },
                            )
                    }
                }
                is AgentEvent.ApprovalRequested -> {
                    items +=
                        ActivityItem(
                            id = id,
                            agentId = entry.agentId,
                            ravenName = ravenName,
                            description = formatApprovalRequest(ev.toolName, ev.argumentsJson, ravenNames),
                            timestampMillis = ev.timestampMillis,
                            category = ActivityCategory.Approval,
                            tone = if (ev.tainted) ActivityTone.Warning else ActivityTone.Neutral,
                            runId = ev.runId.takeIf { it.isNotBlank() },
                        )
                }
                is AgentEvent.CapabilityGranted -> {
                    items +=
                        ActivityItem(
                            id = id,
                            agentId = entry.agentId,
                            ravenName = ravenName,
                            description = formatCapabilityGrant(ev.capability, ev.duration),
                            timestampMillis = ev.timestampMillis,
                            category = ActivityCategory.Approval,
                            tone = ActivityTone.Positive,
                            runId = ev.runId.takeIf { it.isNotBlank() },
                        )
                }
                is AgentEvent.ApprovalResolved -> {
                    // When a ForThisTask/Always CapabilityGranted already recorded the approval at
                    // the same timestamp, skip the redundant plain Approved row.
                    if (ev.approved && (entry.agentId to ev.timestampMillis) in grantTimestamps) {
                        continue
                    }
                    val req = approvalRequests[entry.agentId to ev.approvalId]
                    val action = shortActionLabel(req?.toolName, req?.argumentsJson, ravenNames)
                    val desc =
                        if (ev.approved) "You allowed $action once"
                        else "You denied $action"
                    items +=
                        ActivityItem(
                            id = id,
                            agentId = entry.agentId,
                            ravenName = ravenName,
                            description = desc,
                            timestampMillis = ev.timestampMillis,
                            category = ActivityCategory.Approval,
                            tone = if (ev.approved) ActivityTone.Positive else ActivityTone.Warning,
                            runId = req?.runId?.takeIf { it.isNotBlank() },
                        )
                }
                is AgentEvent.PrivacyReceiptRecorded -> {
                    val r = ev.receipt
                    if (r.provider != "tool") {
                        val size = ReceiptFormatter.formatBytes(r.payloadBytes)
                        val desc =
                            if (r.provider == "fal") {
                                "Sent image prompt to fal ($size)"
                            } else {
                                "Sent request to ${r.provider} ($size)"
                            }
                        items +=
                            ActivityItem(
                                id = id,
                                agentId = entry.agentId,
                                ravenName = ravenName,
                                description = desc,
                                timestampMillis = ev.timestampMillis,
                                category = ActivityCategory.Receipt,
                                tone = ActivityTone.Neutral,
                                runId = r.runId.takeIf { it.isNotBlank() },
                            )
                    }
                }
                else -> Unit
            }
        }
        return items
    }

    fun formatVaultAudit(
        entries: List<VaultAuditEntry>,
        ravenNames: Map<String, String>,
        itemLabels: Map<String, String>,
    ): List<ActivityItem> =
        entries.mapIndexed { idx, entry ->
            val agentId = entry.agentId.orEmpty()
            val actorName =
                entry.agentId?.let { ravenNames[it] ?: it } ?: "Vault"
            val tone =
                when (entry.outcome) {
                    VaultAuditOutcome.Created,
                    VaultAuditOutcome.Substituted -> ActivityTone.Positive
                    VaultAuditOutcome.BiometricFailed,
                    VaultAuditOutcome.BlockedPolicy,
                    VaultAuditOutcome.BlockedTarget,
                    VaultAuditOutcome.BlockedTainted -> ActivityTone.Warning
                    VaultAuditOutcome.Deleted -> ActivityTone.Error
                    VaultAuditOutcome.Updated,
                    VaultAuditOutcome.RevealedInUi -> ActivityTone.Neutral
                }
            ActivityItem(
                id = "vault:${entry.timestampMillis}:${entry.itemId}:${entry.outcome.name}:$idx",
                agentId = agentId,
                ravenName = actorName,
                description = VaultMeta.formatAuditDescription(entry, itemLabels, ravenNames),
                timestampMillis = entry.timestampMillis,
                category = ActivityCategory.Vault,
                tone = tone,
            )
        }

    fun filter(items: List<ActivityItem>, filter: ActivityFilter): List<ActivityItem> =
        when (filter) {
            ActivityFilter.All -> items
            ActivityFilter.Actions -> items.filter { it.category == ActivityCategory.Action }
            ActivityFilter.Approvals -> items.filter { it.category == ActivityCategory.Approval }
            ActivityFilter.Vault -> items.filter { it.category == ActivityCategory.Vault }
            ActivityFilter.Receipts -> items.filter { it.category == ActivityCategory.Receipt }
        }

    /** Formats [timestampMillis] relative to [nowMillis] or as a localized clock/date string. */
    fun formatTime(
        timestampMillis: Long,
        nowMillis: Long,
        zone: ZoneId = ZoneId.systemDefault(),
        locale: Locale = Locale.getDefault(),
    ): String {
        val diffMs = nowMillis - timestampMillis
        if (diffMs in 0L until 60_000L) return "Just now"
        if (diffMs in 60_000L until 3_600_000L) return "${diffMs / 60_000L}m ago"
        val instant = Instant.ofEpochMilli(timestampMillis).atZone(zone)
        val nowZoned = Instant.ofEpochMilli(nowMillis).atZone(zone)
        return if (instant.toLocalDate() == nowZoned.toLocalDate()) {
            DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(locale).format(instant)
        } else {
            DateTimeFormatter.ofPattern("MMM d, ", locale)
                .format(instant) +
                DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(locale).format(instant)
        }
    }

    private fun formatCompletedTool(
        toolName: String,
        argumentsJson: String?,
        isError: Boolean,
        ravenNames: Map<String, String>,
    ): String {
        val path = safePath(argumentsJson)
        val timerLabel = safeField(argumentsJson, "label")
        val targetRaven = safeTargetRaven(argumentsJson, ravenNames)
        return if (isError) {
            when (toolName) {
                "read" -> if (path != null) "Couldn't read $path" else "Couldn't read file"
                "write" -> if (path != null) "Couldn't save $path" else "Couldn't save file"
                "edit" -> if (path != null) "Couldn't edit $path" else "Couldn't edit file"
                "glob", "grep" -> "Workspace search failed"
                "sh" -> "Shell command didn't run"
                "set_timer" ->
                    if (timerLabel != null) "Couldn't set timer “$timerLabel”" else "Couldn't set timer"
                "list_timers" -> "Couldn't check timers"
                "cancel_timer" -> "Couldn't cancel timer"
                InterAgentTools.TOOL_SEND_TO_RAVEN ->
                    if (targetRaven != null) "Couldn't message $targetRaven" else "Couldn't message another raven"
                "generate_image" -> "Couldn't generate image"
                WebSearchTools.TOOL_WEB_SEARCH -> "Web search failed"
                else -> INTENT_WORDS[toolName]?.failed ?: "Couldn't use $toolName"
            }
        } else {
            when (toolName) {
                "read" -> if (path != null) "Read $path" else "Read a workspace file"
                "write" -> if (path != null) "Saved $path" else "Saved a workspace file"
                "edit" -> if (path != null) "Edited $path" else "Edited a workspace file"
                "glob" -> "Listed workspace files"
                "grep" -> "Searched workspace files"
                "sh" -> "Ran sh"
                "set_timer" ->
                    if (timerLabel != null) "Set timer “$timerLabel”" else "Set a timer"
                "list_timers" -> "Checked timers"
                "cancel_timer" -> "Cancelled a timer"
                InterAgentTools.TOOL_SEND_TO_RAVEN ->
                    if (targetRaven != null) "Messaged $targetRaven" else "Messaged another raven"
                "generate_image" -> "Generated an image"
                WebSearchTools.TOOL_WEB_SEARCH -> "Searched the web"
                else -> INTENT_WORDS[toolName]?.done ?: "Used $toolName"
            }
        }
    }

    private fun formatPendingTool(
        toolName: String,
        argumentsJson: String?,
        ravenNames: Map<String, String>,
    ): String {
        val path = safePath(argumentsJson)
        val timerLabel = safeField(argumentsJson, "label")
        val targetRaven = safeTargetRaven(argumentsJson, ravenNames)
        return when (toolName) {
            "read" -> if (path != null) "Reading $path" else "Reading a file"
            "write" -> if (path != null) "Saving $path" else "Saving a file"
            "edit" -> if (path != null) "Editing $path" else "Editing a file"
            "glob", "grep" -> "Searching workspace files"
            "sh" -> "Running sh"
            "set_timer" -> if (timerLabel != null) "Setting timer “$timerLabel”" else "Setting a timer"
            "list_timers" -> "Checking timers"
            "cancel_timer" -> "Cancelling a timer"
            InterAgentTools.TOOL_SEND_TO_RAVEN ->
                if (targetRaven != null) "Messaging $targetRaven" else "Messaging another raven"
            "generate_image" -> "Generating an image"
            WebSearchTools.TOOL_WEB_SEARCH -> "Searching the web"
            else -> INTENT_WORDS[toolName]?.pending ?: "Using $toolName"
        }
    }

    private fun formatApprovalRequest(
        toolName: String,
        argumentsJson: String?,
        ravenNames: Map<String, String>,
    ): String =
        "Asked to ${shortActionLabel(toolName, argumentsJson, ravenNames)}"

    private fun formatCapabilityGrant(capability: Capability, duration: GrantDuration): String {
        val capLabel = CapabilityMeta.label(capability)
        val suffix =
            when (duration) {
                GrantDuration.Once -> "once"
                GrantDuration.ForThisTask -> "for this task"
                GrantDuration.Always -> "always"
            }
        return "You allowed $capLabel $suffix"
    }

    private fun shortActionLabel(
        toolName: String?,
        argumentsJson: String?,
        ravenNames: Map<String, String>,
    ): String {
        val path = safePath(argumentsJson)
        val timerLabel = safeField(argumentsJson, "label")
        val targetRaven = safeTargetRaven(argumentsJson, ravenNames)
        return when (toolName) {
            "read" -> if (path != null) "read $path" else "read a file"
            "write" -> if (path != null) "save $path" else "save a file"
            "edit" -> if (path != null) "edit $path" else "edit a file"
            "glob", "grep" -> "search workspace files"
            "sh" -> "run sh"
            "set_timer" -> if (timerLabel != null) "set timer “$timerLabel”" else "set a timer"
            "list_timers" -> "check timers"
            "cancel_timer" -> "cancel a timer"
            InterAgentTools.TOOL_SEND_TO_RAVEN ->
                if (targetRaven != null) "message $targetRaven" else "message another raven"
            "generate_image" -> "generate an image"
            WebSearchTools.TOOL_WEB_SEARCH -> "search the web"
            null -> "run an action"
            else -> INTENT_WORDS[toolName]?.action ?: "use $toolName"
        }
    }

    /** Resolves `to_raven_id` to its display name; never reads `message` (`RAVEN-R8.md` §7). */
    private fun safeTargetRaven(
        argumentsJson: String?,
        ravenNames: Map<String, String>,
    ): String? {
        val targetId = safeField(argumentsJson, "to_raven_id") ?: return null
        val displayName = ravenNames[targetId]?.replace(Regex("\\s+"), " ")?.trim()?.takeIf { it.isNotEmpty() }
        val resolved = displayName ?: targetId
        return if (resolved.length <= LABEL_LIMIT) resolved else resolved.take(LABEL_LIMIT) + "…"
    }

    private fun safePath(argumentsJson: String?): String? =
        safeField(argumentsJson, "path")?.takeIf { !it.contains("{{vault:") }

    private fun safeField(argumentsJson: String?, key: String): String? {
        if (argumentsJson.isNullOrBlank()) return null
        val obj =
            ((JsonParser.parse(argumentsJson) as? ParseResult.Success)?.value as? JsonValue.Obj)
                ?: return null
        val raw = (obj.fields[key] as? JsonValue.Str)?.value ?: return null
        val cleaned = raw.replace(Regex("\\s+"), " ").trim()
        if (cleaned.isEmpty() || "{{vault:" in cleaned) return null
        return if (cleaned.length <= LABEL_LIMIT) cleaned else cleaned.take(LABEL_LIMIT) + "…"
    }
}
