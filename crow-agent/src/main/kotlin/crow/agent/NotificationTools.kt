package crow.agent

import crow.schema.JsonValue
import crow.schema.Schema
import crow.schema.Schemas
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * Closed classification assigned by `triage_notifications` (`RAVEN-R8.md` §3.4).
 *
 * Kept strictly finite so the quarantined reader ([QuarantinedReader]) cannot return free-form
 * prompt-injection text to the privileged planner.
 */
public enum class NotificationCategory {
    /** Personal chats and direct messages. */
    Personal,

    /** Work chat, email, or team notifications. */
    Work,

    /** Package tracking, rides, or food delivery updates. */
    Delivery,

    /** Calendar reminders and event updates. */
    Calendar,

    /** Security, login, or account alerts. */
    Security,

    /** Promotions, marketing, or newsletters. */
    Promo,

    /** Anything that does not fit a more specific category. */
    Other,
}

/**
 * Closed urgency level assigned by `triage_notifications` (`RAVEN-R8.md` §3.4).
 */
public enum class NotificationUrgency {
    /** Low-value noise that does not need the person's attention. */
    Ignore,

    /** Worth including in a summary or morning brief, not time-critical. */
    Digest,

    /** Time-sensitive or important notification that warrants immediate attention. */
    Urgent,
}

/**
 * Non-content metadata for one captured notification (`RAVEN-R8.md` §3.3, Decision 6).
 *
 * Intentionally omits `title`, `text`, and `messages` so `list_notifications` can stay
 * [Provenance.Trusted] without exposing attacker-controlled notification bodies. Never carries raw
 * Android `StatusBarNotification` keys — only an opaque monotonic [id] such as `"n_14"`.
 *
 * @property id Opaque monotonic handle (for example `"n_14"`).
 * @property packageName Package name of the posting app.
 * @property appLabel Human-readable app label, capped at [NotificationTools.MAX_APP_LABEL_LENGTH]
 *   characters (Decision 6).
 * @property postedAtMillis Epoch timestamp in milliseconds when the notification was posted.
 * @property category Optional Android `Notification.category` (for example `"msg"` or `"email"`); tool
 *   output keeps only Android's own `CATEGORY_*` values.
 * @property canReply `true` iff the notification is currently active in the shade with a free-form
 *   inline-reply action.
 */
public data class NotificationMetadata(
    val id: String,
    val packageName: String,
    val appLabel: String,
    val postedAtMillis: Long,
    val category: String? = null,
    val canReply: Boolean = false,
)

/**
 * One message line from a conversation (`MessagingStyle`) notification (`RAVEN-R8.md` §3.3).
 *
 * @property sender Display name of the sender, or `null` when omitted (for example outgoing lines).
 * @property text Message body text (redacted by [SensitiveContentFilter] when enabled).
 * @property timestampMillis Epoch timestamp in milliseconds reported by the notification (`0L` if absent).
 */
public data class NotificationMessage(
    val sender: String?,
    val text: String,
    val timestampMillis: Long,
)

/**
 * Full captured notification returned by [NotificationBackend.read] (`RAVEN-R8.md` §3.3).
 *
 * Content fields ([title], [text], [messages]) are untrusted external text and must be returned to
 * models only with [Provenance.Untrusted] (or inspected inside [QuarantinedReader]).
 *
 * @property metadata Non-content metadata identifying the notification and app.
 * @property title Conversation or notification title (capped at [NotificationTools.MAX_TITLE_LENGTH]).
 * @property text Notification body text (capped at [NotificationTools.MAX_TEXT_LENGTH]).
 * @property messages Up to [NotificationTools.MAX_MESSAGE_LINES] recent lines from `MessagingStyle`.
 * @property hiddenItems Counts of sensitive tokens already redacted at the capture boundary before
 *   persistence (never matched plaintext).
 */
public data class CapturedNotification(
    val metadata: NotificationMetadata,
    val title: String = "",
    val text: String = "",
    val messages: List<NotificationMessage> = emptyList(),
    val hiddenItems: List<HiddenItem> = emptyList(),
)

/**
 * Outcome of listing recent notifications via [NotificationBackend.list]. Carries no raw OS
 * exception strings so tool errors stay [Provenance.Trusted].
 */
public sealed interface NotificationListOutcome {
    /** Listing succeeded with zero or more matching notification metadata records. */
    public data class Found(val notifications: List<NotificationMetadata>) : NotificationListOutcome

    /**
     * Notification access is enabled, but no apps are on the notification allow-list yet
     * (`RAVEN-R8.md` §3.2).
     */
    public data object NoAppsAllowed : NotificationListOutcome

    /** Notification Access is not granted or the listener service is not connected. */
    public data object ListenerDisconnected : NotificationListOutcome

    /** Recent notifications could not be queried right now. */
    public data object Unavailable : NotificationListOutcome
}

/**
 * Outcome of reading captured notifications via [NotificationBackend.read]. Carries no raw OS
 * exception strings so tool errors stay [Provenance.Trusted].
 */
public sealed interface NotificationReadOutcome {
    /** Read succeeded with the matching captured notifications (unknown/expired IDs omitted). */
    public data class Found(val notifications: List<CapturedNotification>) : NotificationReadOutcome

    /** Notification Access is not granted or the listener service is not connected. */
    public data object ListenerDisconnected : NotificationReadOutcome

    /** Captured notifications could not be read right now. */
    public data object Unavailable : NotificationReadOutcome
}

/**
 * Outcome of sending an inline notification reply via [NotificationBackend.reply]. Carries no raw
 * external exception strings so tool results stay [Provenance.Trusted].
 */
public sealed interface NotificationReplyOutcome {
    /** The inline reply was dispatched via Android's `RemoteInput`. */
    public data object Sent : NotificationReplyOutcome

    /** The notification expired, was dismissed, or is no longer active in the shade. */
    public data object NotActive : NotificationReplyOutcome

    /** The notification is active but exposes no free-form inline-reply action. */
    public data object NoReplyAction : NotificationReplyOutcome

    /** The posting app is not on the user's notification allow-list (or is hard-excluded). */
    public data object NotAllowed : NotificationReplyOutcome

    /** Notification Access is not granted or the listener service is not connected. */
    public data object ListenerDisconnected : NotificationReplyOutcome

    /** Android failed to dispatch the inline reply. */
    public data object Failed : NotificationReplyOutcome
}

/**
 * Pure-JVM backend contract for [NotificationTools] (`RAVEN-R8.md` §§3, 11); on Android,
 * `AndroidNotificationBackend` in `crow-agent-android`. Fakes implement it in tests.
 */
public interface NotificationBackend {
    /**
     * Lists recent notifications matching optional [appFilter] (app label or package name) and
     * [sinceMillis] (inclusive lower bound on [NotificationMetadata.postedAtMillis]), newest first,
     * up to [limit] entries.
     */
    public suspend fun list(
        appFilter: String? = null,
        sinceMillis: Long? = null,
        limit: Int = NotificationTools.DEFAULT_LIST_LIMIT,
    ): NotificationListOutcome

    /**
     * Reads full captured notifications for the opaque [ids], preserving request order and omitting
     * any ID that is unknown, expired, or no longer allowed.
     */
    public suspend fun read(ids: List<String>): NotificationReadOutcome

    /** Sends an inline reply containing [text] to the active notification identified by [id]. */
    public suspend fun reply(id: String, text: String): NotificationReplyOutcome
}

/**
 * Notification read, quarantined triage, and inline-reply tools (`RAVEN-R8.md` §3 and review
 * decisions 2, 3, 4, 6): `list_notifications`, `triage_notifications`, `read_notification`, and
 * `reply_notification`.
 *
 * Safety classification:
 * - All four tools declare [Capability.NotificationListener] and [VaultConsumerMode.Forbidden].
 * - `list_notifications`, `triage_notifications`, and `read_notification` are [ToolRisk.ReadOnly]
 *   with [ToolReplayPolicy.AtLeastOnce] (per review decision 3).
 * - `list_notifications` returns metadata only (no title/text/messages) with [Provenance.Trusted]
 *   and caps `appLabel` to [MAX_APP_LABEL_LENGTH] characters (decision 6).
 * - `triage_notifications` runs [QuarantinedReader] with zero tools and a closed
 *   [QuarantinedSchema] (`FiniteId`, [NotificationCategory], [NotificationUrgency], `Boolean`),
 *   emitting every Q-LLM [PrivacyReceipt] via [onReceipt] and returning [Provenance.Trusted].
 * - `read_notification` accepts `ids: List<String>` (1..[MAX_READ_IDS]), enforces length caps and
 *   [SensitiveContentFilter] defensively at the tool layer, and returns [Provenance.Untrusted] with
 *   a [TaintSources.notification] label naming the posting app(s).
 * - `reply_notification` is [ToolRisk.SideEffect] + [ToolReplayPolicy.AtMostOnce] with
 *   [AlwaysAskCategory.ActingAsPerson] and `requiresBiometrics = true`, so every reply pauses for
 *   explicit `Once` biometric confirmation in-app regardless of scope or taint.
 *
 * @param backend Notification storage and inline-reply backend.
 * @param triageReader Supplies a [QuarantinedReader] for `triage_notifications`, or `null` when
 *   unavailable.
 * @param onReceipt Persists each [PrivacyReceipt] emitted by `triage_notifications` into the
 *   calling agent's event log so nothing leaves the device invisibly.
 * @param filterMode Live [SensitiveFilterMode] supplier; defaults to
 *   [SensitiveFilterMode.ExternalOnly].
 */
public class NotificationTools(
    private val backend: NotificationBackend,
    private val triageReader: () -> QuarantinedReader? = { null },
    private val onReceipt: suspend (PrivacyReceipt) -> Unit = {},
    private val filterMode: () -> SensitiveFilterMode = { SensitiveFilterMode.ExternalOnly },
) {
    /** The notification tools, in the order models see them. */
    public fun all(): List<AgentTool<*>> =
        listOf(
            ListNotificationsTool(),
            TriageNotificationsTool(),
            ReadNotificationTool(),
            ReplyNotificationTool(),
        )

    // --- list_notifications -------------------------------------------------------------------

    private data class ListArgs(
        val app: String?,
        val sinceMinutes: Int?,
        val limit: Int,
    )

    private inner class ListNotificationsTool : AgentTool<ListArgs> {
        override val name: String = "list_notifications"
        override val description: String =
            "Lists recent notifications from allowed apps (metadata only: id, app, timestamp, " +
                "category, and whether inline reply is available; omits titles and message text). " +
                "Optionally filter by app name/package or 'since_minutes' (up to 1440)."
        override val risk: ToolRisk = ToolRisk.ReadOnly
        override val requiredCapabilities: Set<Capability> = setOf(Capability.NotificationListener)
        override val parameters: Schema<ListArgs> = Schemas.objectOf {
            field("app", ListArgs::app, Schemas.string().trim().max(MAX_APP_FILTER_LENGTH).nullable(), required = false)
            field(
                "since_minutes",
                ListArgs::sinceMinutes,
                Schemas.int().min(1).max(MAX_SINCE_MINUTES).nullable(),
                required = false,
            )
            field(
                "limit",
                ListArgs::limit,
                Schemas.int().min(1).max(MAX_LIST_LIMIT).default(DEFAULT_LIST_LIMIT),
                required = false,
            )
            construct { m ->
                ListArgs(
                    app = (m["app"] as String?)?.ifBlank { null },
                    sinceMinutes = m["since_minutes"] as Int?,
                    limit = m["limit"] as Int,
                )
            }
        }

        override suspend fun execute(args: ListArgs, context: ToolCallContext): ToolExecutionResult {
            val sinceMillis =
                args.sinceMinutes?.let { mins ->
                    (context.clock.nowMillis() - mins * 60_000L).coerceAtLeast(0L)
                }
            return when (val outcome = backend.list(args.app, sinceMillis, args.limit)) {
                is NotificationListOutcome.Found -> {
                    val mode = filterMode()
                    val capped = outcome.notifications.take(minOf(args.limit, MAX_LIST_LIMIT))
                    val hidden = ArrayList<HiddenItem>()
                    val items =
                        capped.map { meta ->
                            val labelRes =
                                SensitiveContentFilter.filter(
                                    text = capAppLabel(meta.appLabel),
                                    source = filterSource(meta),
                                    mode = mode,
                                )
                            hidden += labelRes.hiddenItems
                            val fields = linkedMapOf<String, JsonValue>(
                                "id" to JsonValue.Str(meta.id),
                                "packageName" to JsonValue.Str(meta.packageName),
                                "appLabel" to JsonValue.Str(labelRes.text),
                                "postedAt" to JsonValue.Str(formatTimestamp(meta.postedAtMillis)),
                                "canReply" to JsonValue.Bool(meta.canReply),
                            )
                            knownCategory(meta.category)?.let { fields["category"] = JsonValue.Str(it) }
                            JsonValue.Obj(fields)
                        }
                    val root =
                        JsonValue.Obj(
                            linkedMapOf(
                                "count" to JsonValue.Number(items.size.toString()),
                                "notifications" to JsonValue.Arr(items),
                            )
                        )
                    ToolExecutionResult(
                        output = root.toJsonString(),
                        provenance = Provenance.Trusted,
                        hiddenItems = SensitiveContentFilter.mergeHiddenItems(hidden),
                    )
                }
                NotificationListOutcome.NoAppsAllowed -> noAppsAllowedResult()
                NotificationListOutcome.ListenerDisconnected -> disconnectedError()
                NotificationListOutcome.Unavailable ->
                    trusted("Could not list recent notifications on this phone right now.", isError = true)
            }
        }
    }

    // --- triage_notifications -----------------------------------------------------------------

    private data class TriageArgs(val ids: List<String>?)

    private data class TriageItem(
        val id: String,
        val category: NotificationCategory,
        val urgency: NotificationUrgency,
        val needsReply: Boolean,
    )

    private data class TriageBatch(val items: List<TriageItem>)

    private inner class TriageNotificationsTool : AgentTool<TriageArgs> {
        override val name: String = "triage_notifications"
        override val description: String =
            "Classifies recent notifications (up to 20; omit 'ids' to triage the latest ones) " +
                "into closed category, urgency, and needsReply fields using an isolated reader " +
                "without exposing untrusted message text to this conversation."
        override val risk: ToolRisk = ToolRisk.ReadOnly
        override val requiredCapabilities: Set<Capability> = setOf(Capability.NotificationListener)
        override val parameters: Schema<TriageArgs> = Schemas.objectOf {
            field(
                "ids",
                TriageArgs::ids,
                Schemas.list(Schemas.string().trim().nonBlank().max(MAX_ID_LENGTH))
                    .min(1)
                    .max(MAX_TRIAGE_ITEMS)
                    .nullable(),
                required = false,
            )
            construct { m ->
                @Suppress("UNCHECKED_CAST") // The "ids" field's schema decodes List<String>?.
                TriageArgs(ids = m["ids"] as List<String>?)
            }
        }

        override suspend fun execute(args: TriageArgs, context: ToolCallContext): ToolExecutionResult {
            val targetIds: List<String> =
                if (args.ids != null) {
                    args.ids.distinct().take(MAX_TRIAGE_ITEMS)
                } else {
                    when (val listed = backend.list(appFilter = null, sinceMillis = null, limit = MAX_TRIAGE_ITEMS)) {
                        is NotificationListOutcome.Found ->
                            listed.notifications.map { it.id }.distinct().take(MAX_TRIAGE_ITEMS)
                        NotificationListOutcome.NoAppsAllowed -> return noAppsAllowedResult()
                        NotificationListOutcome.ListenerDisconnected -> return disconnectedError()
                        NotificationListOutcome.Unavailable ->
                            return trusted("Could not list recent notifications for triage right now.", isError = true)
                    }
                }
            if (targetIds.isEmpty()) {
                return trusted("""{"count":0,"items":[]}""")
            }

            val captured: List<CapturedNotification> =
                when (val readOutcome = backend.read(targetIds)) {
                    is NotificationReadOutcome.Found -> {
                        val allowed = targetIds.toSet()
                        readOutcome.notifications
                            .filter { it.metadata.id in allowed }
                            .distinctBy { it.metadata.id }
                            .take(MAX_TRIAGE_ITEMS)
                    }
                    NotificationReadOutcome.ListenerDisconnected -> return disconnectedError()
                    NotificationReadOutcome.Unavailable ->
                        return trusted("Could not read notifications for triage right now.", isError = true)
                }
            if (captured.isEmpty()) {
                return trusted("""{"count":0,"items":[]}""")
            }

            val reader =
                triageReader()
                    ?: return trusted("Notification triage is unavailable right now.", isError = true)

            val mode = filterMode()
            val sanitized = captured.map { sanitizeNotification(it, mode) }
            val preHidden = SensitiveContentFilter.mergeHiddenItems(sanitized.flatMap { it.hiddenItems })
            val allowedIds = sanitized.map { it.notification.metadata.id }
            val verifiedSchema = QuarantinedSchema.verified(buildTriageSchema(allowedIds))
            val payload = formatTriagePayload(sanitized.map { it.notification })
            val distinctPackages =
                sanitized.map { it.notification.metadata.packageName.trim() }.filter { it.isNotEmpty() }.distinct()
            val extractSource =
                if (distinctPackages.size == 1) TaintSources.notification(distinctPackages.single()) else null

            val extraction =
                reader.extract(
                    runId = context.runId,
                    instruction = TRIAGE_INSTRUCTION,
                    untrustedPayload = payload,
                    source = extractSource,
                    outputSchema = verifiedSchema,
                    onReceipt = { receipt ->
                        val mergedHidden = SensitiveContentFilter.mergeHiddenItems(preHidden + receipt.hiddenItems)
                        val enriched =
                            if (mergedHidden == receipt.hiddenItems) receipt
                            else receipt.copy(hiddenItems = mergedHidden)
                        onReceipt(enriched)
                    },
                )

            return extraction.fold(
                onSuccess = { result ->
                    val deduped = result.value.items.distinctBy { it.id }.take(allowedIds.size)
                    val itemsJson =
                        deduped.map { item ->
                            JsonValue.Obj(
                                linkedMapOf(
                                    "id" to JsonValue.Str(item.id),
                                    "category" to JsonValue.Str(item.category.name),
                                    "urgency" to JsonValue.Str(item.urgency.name),
                                    "needsReply" to JsonValue.Bool(item.needsReply),
                                )
                            )
                        }
                    val root =
                        JsonValue.Obj(
                            linkedMapOf(
                                "count" to JsonValue.Number(itemsJson.size.toString()),
                                "items" to JsonValue.Arr(itemsJson),
                            )
                        )
                    trusted(root.toJsonString())
                },
                onFailure = { err ->
                    val safeMsg =
                        (err as? QuarantinedExtractionException)?.message
                            ?: QuarantinedReader.VALIDATION_FAILED_MESSAGE
                    trusted(safeMsg, isError = true)
                },
            )
        }

        private fun buildTriageSchema(allowedIds: List<String>): Schema<TriageBatch> =
            Schemas.objectOf {
                val itemSchema =
                    Schemas.objectOf<TriageItem> {
                        field("id", TriageItem::id, Schemas.string().oneOf(*allowedIds.toTypedArray()))
                        field("category", TriageItem::category, Schemas.enumOf(NotificationCategory.entries))
                        field("urgency", TriageItem::urgency, Schemas.enumOf(NotificationUrgency.entries))
                        field("needsReply", TriageItem::needsReply, Schemas.boolean())
                        construct { m ->
                            TriageItem(
                                id = m["id"] as String,
                                category = m["category"] as NotificationCategory,
                                urgency = m["urgency"] as NotificationUrgency,
                                needsReply = m["needsReply"] as Boolean,
                            )
                        }
                    }
                field("items", TriageBatch::items, Schemas.list(itemSchema).max(allowedIds.size))
                construct { m ->
                    @Suppress("UNCHECKED_CAST") // The "items" field's schema decodes List<TriageItem>.
                    TriageBatch(m["items"] as List<TriageItem>)
                }
            }

        private fun formatTriagePayload(notifications: List<CapturedNotification>): String {
            val items =
                notifications.map { n ->
                    val fields = linkedMapOf<String, JsonValue>(
                        "id" to JsonValue.Str(n.metadata.id),
                        "packageName" to JsonValue.Str(n.metadata.packageName),
                        "appLabel" to JsonValue.Str(n.metadata.appLabel),
                        "postedAt" to JsonValue.Str(formatTimestamp(n.metadata.postedAtMillis)),
                        "canReply" to JsonValue.Bool(n.metadata.canReply),
                        "title" to JsonValue.Str(n.title),
                        "text" to JsonValue.Str(n.text),
                    )
                    knownCategory(n.metadata.category)?.let { fields["category"] = JsonValue.Str(it) }
                    if (n.messages.isNotEmpty()) {
                        fields["messages"] = JsonValue.Arr(n.messages.map(::messageToJson))
                    }
                    JsonValue.Obj(fields)
                }
            return JsonValue.Obj(linkedMapOf("notifications" to JsonValue.Arr(items))).toJsonString()
        }
    }

    // --- read_notification --------------------------------------------------------------------

    private data class ReadArgs(val ids: List<String>)

    private inner class ReadNotificationTool : AgentTool<ReadArgs> {
        override val name: String = "read_notification"
        override val description: String =
            "Reads the full title, text, and recent message lines for 1 to 10 notification IDs " +
                "returned by list_notifications or triage_notifications. Notification content is " +
                "untrusted outside text."
        override val risk: ToolRisk = ToolRisk.ReadOnly
        override val requiredCapabilities: Set<Capability> = setOf(Capability.NotificationListener)
        override val parameters: Schema<ReadArgs> = Schemas.objectOf {
            field(
                "ids",
                ReadArgs::ids,
                Schemas.list(Schemas.string().trim().nonBlank().max(MAX_ID_LENGTH))
                    .min(1)
                    .max(MAX_READ_IDS),
            )
            construct { m ->
                @Suppress("UNCHECKED_CAST") // The "ids" field's schema decodes List<String>.
                ReadArgs(ids = m["ids"] as List<String>)
            }
        }

        override suspend fun execute(args: ReadArgs, context: ToolCallContext): ToolExecutionResult {
            val requestedIds = args.ids.distinct()
            return when (val outcome = backend.read(requestedIds)) {
                is NotificationReadOutcome.Found -> {
                    val requestedSet = requestedIds.toSet()
                    val matched =
                        outcome.notifications
                            .filter { it.metadata.id in requestedSet }
                            .distinctBy { it.metadata.id }
                            .take(MAX_READ_IDS)
                    if (matched.isEmpty()) {
                        return trusted(
                            "No recent notifications matched the requested ID(s).",
                            isError = true,
                        )
                    }
                    val mode = filterMode()
                    val sanitized = matched.map { sanitizeNotification(it, mode) }
                    val allHidden = SensitiveContentFilter.mergeHiddenItems(sanitized.flatMap { it.hiddenItems })
                    val foundIds = sanitized.map { it.notification.metadata.id }.toSet()
                    val missingIds = requestedIds.filter { it !in foundIds }

                    val itemsJson =
                        sanitized.map { entry ->
                            val n = entry.notification
                            val fields = linkedMapOf<String, JsonValue>(
                                "id" to JsonValue.Str(n.metadata.id),
                                "packageName" to JsonValue.Str(n.metadata.packageName),
                                "appLabel" to JsonValue.Str(n.metadata.appLabel),
                                "postedAt" to JsonValue.Str(formatTimestamp(n.metadata.postedAtMillis)),
                                "canReply" to JsonValue.Bool(n.metadata.canReply),
                                "title" to JsonValue.Str(n.title),
                                "text" to JsonValue.Str(n.text),
                                "messages" to JsonValue.Arr(n.messages.map(::messageToJson)),
                            )
                            knownCategory(n.metadata.category)?.let { fields["category"] = JsonValue.Str(it) }
                            JsonValue.Obj(fields)
                        }

                    val rootFields = linkedMapOf<String, JsonValue>(
                        "count" to JsonValue.Number(itemsJson.size.toString()),
                        "notifications" to JsonValue.Arr(itemsJson),
                    )
                    if (missingIds.isNotEmpty()) {
                        rootFields["missingIds"] = JsonValue.Arr(missingIds.map { JsonValue.Str(it) })
                    }

                    val distinctPackages =
                        sanitized
                            .map { it.notification.metadata.packageName.trim() }
                            .filter { it.isNotEmpty() }
                            .distinct()
                    val taintSource =
                        TaintSources.notification(
                            packageName = distinctPackages.joinToString(", "),
                            secretValues = context.vault.knownSecretValues(),
                        )

                    ToolExecutionResult(
                        output = JsonValue.Obj(rootFields).toJsonString(),
                        provenance = Provenance.Untrusted,
                        source = taintSource,
                        hiddenItems = allHidden,
                    )
                }
                NotificationReadOutcome.ListenerDisconnected -> disconnectedError()
                NotificationReadOutcome.Unavailable ->
                    trusted("Could not read recent notifications on this phone right now.", isError = true)
            }
        }
    }

    // --- reply_notification -------------------------------------------------------------------

    private data class ReplyArgs(val id: String, val text: String)

    private inner class ReplyNotificationTool : AgentTool<ReplyArgs> {
        override val name: String = "reply_notification"
        override val description: String =
            "Sends an inline reply to an active notification that supports replies (canReply=true). " +
                "Always asks the person for biometric confirmation first."
        override val risk: ToolRisk = ToolRisk.SideEffect
        override val replayPolicy: ToolReplayPolicy = ToolReplayPolicy.AtMostOnce
        override val requiredCapabilities: Set<Capability> = setOf(Capability.NotificationListener)
        override val alwaysAskCategory: AlwaysAskCategory = AlwaysAskCategory.ActingAsPerson
        override val requiresBiometrics: Boolean = true
        override val parameters: Schema<ReplyArgs> = Schemas.objectOf {
            field("id", ReplyArgs::id, Schemas.string().trim().nonBlank().max(MAX_ID_LENGTH))
            field("text", ReplyArgs::text, Schemas.string().trim().nonBlank().max(MAX_REPLY_LENGTH))
            construct { m -> ReplyArgs(id = m["id"] as String, text = m["text"] as String) }
        }

        override suspend fun execute(args: ReplyArgs, context: ToolCallContext): ToolExecutionResult =
            when (backend.reply(args.id, args.text)) {
                NotificationReplyOutcome.Sent -> trusted("Sent reply to notification ${args.id}.")
                NotificationReplyOutcome.NotActive ->
                    trusted("Notification is no longer active; reply was not sent.", isError = true)
                NotificationReplyOutcome.NoReplyAction ->
                    trusted("Notification does not support inline replies; reply was not sent.", isError = true)
                NotificationReplyOutcome.NotAllowed ->
                    trusted("That app is not on the notification allow-list; reply was not sent.", isError = true)
                NotificationReplyOutcome.ListenerDisconnected ->
                    trusted("Notification access is not enabled on this phone; reply was not sent.", isError = true)
                NotificationReplyOutcome.Failed ->
                    trusted("Could not send the reply through Android; reply was not sent.", isError = true)
            }
    }

    // --- sanitization & helpers ---------------------------------------------------------------

    private data class SanitizedNotification(
        val notification: CapturedNotification,
        val hiddenItems: List<HiddenItem>,
    )

    private fun sanitizeNotification(
        raw: CapturedNotification,
        mode: SensitiveFilterMode,
    ): SanitizedNotification {
        val cappedLabel = capAppLabel(raw.metadata.appLabel)
        val source = filterSource(raw.metadata.packageName, cappedLabel)
        val hidden = ArrayList<HiddenItem>(raw.hiddenItems)

        val labelRes = SensitiveContentFilter.filter(cappedLabel, source = source, mode = mode)
        hidden += labelRes.hiddenItems

        val titleRes =
            SensitiveContentFilter.filter(raw.title.take(MAX_TITLE_LENGTH), source = source, mode = mode)
        hidden += titleRes.hiddenItems

        val textRes =
            SensitiveContentFilter.filter(raw.text.take(MAX_TEXT_LENGTH), source = source, mode = mode)
        hidden += textRes.hiddenItems

        val filteredMessages =
            raw.messages.takeLast(MAX_MESSAGE_LINES).map { msg ->
                val senderRes =
                    msg.sender?.take(MAX_SENDER_LENGTH)?.let { s ->
                        SensitiveContentFilter.filter(s, source = source, mode = mode).also {
                            hidden += it.hiddenItems
                        }.text
                    }
                val bodyRes =
                    SensitiveContentFilter.filter(msg.text.take(MAX_TEXT_LENGTH), source = source, mode = mode)
                hidden += bodyRes.hiddenItems
                NotificationMessage(
                    sender = senderRes,
                    text = bodyRes.text,
                    timestampMillis = msg.timestampMillis,
                )
            }

        val mergedHidden = SensitiveContentFilter.mergeHiddenItems(hidden)
        val clean =
            CapturedNotification(
                metadata = raw.metadata.copy(appLabel = labelRes.text),
                title = titleRes.text,
                text = textRes.text,
                messages = filteredMessages,
                hiddenItems = mergedHidden,
            )
        return SanitizedNotification(notification = clean, hiddenItems = mergedHidden)
    }

    private fun messageToJson(msg: NotificationMessage): JsonValue.Obj {
        val fields = linkedMapOf<String, JsonValue>()
        msg.sender?.takeIf { it.isNotBlank() }?.let { fields["sender"] = JsonValue.Str(it) }
        fields["text"] = JsonValue.Str(msg.text)
        if (msg.timestampMillis > 0L) {
            fields["sentAt"] = JsonValue.Str(formatTimestamp(msg.timestampMillis))
        }
        return JsonValue.Obj(fields)
    }

    private fun formatTimestamp(epochMillis: Long): String =
        Instant.ofEpochMilli(epochMillis.coerceAtLeast(0L)).truncatedTo(ChronoUnit.SECONDS).toString()

    private fun filterSource(meta: NotificationMetadata): String =
        filterSource(meta.packageName, capAppLabel(meta.appLabel))

    private fun filterSource(packageName: String, appLabel: String): String =
        "${TaintSources.PREFIX_NOTIFICATION}${packageName.trim()} $appLabel".trim()

    private fun noAppsAllowedResult(): ToolExecutionResult =
        trusted(
            "No apps are allowed for notifications yet; the person can choose them in " +
                "Settings → Safety → Notification access.",
        )

    private fun disconnectedError(): ToolExecutionResult =
        trusted(
            "Notification access is not enabled on this phone. Ask the person to turn on " +
                "Notification access in Settings.",
            isError = true,
        )

    private fun trusted(output: String, isError: Boolean = false): ToolExecutionResult =
        ToolExecutionResult(output = output, isError = isError, provenance = Provenance.Trusted)

    public companion object {
        /** Default `limit` argument for `list_notifications` (`RAVEN-R8.md` §3.4). */
        public const val DEFAULT_LIST_LIMIT: Int = 20

        /** Maximum `limit` argument for `list_notifications`. */
        public const val MAX_LIST_LIMIT: Int = 50

        /** Maximum `since_minutes` lookback window (24 hours, matching store retention). */
        public const val MAX_SINCE_MINUTES: Int = 1_440

        /** Maximum notifications triaged in one `triage_notifications` call (`RAVEN-R8.md` §3.4). */
        public const val MAX_TRIAGE_ITEMS: Int = 20

        /** Maximum notification IDs accepted by `read_notification` (`RAVEN-R8.md` Decision 3). */
        public const val MAX_READ_IDS: Int = 10

        /** Maximum character length for app labels (`RAVEN-R8.md` Decision 6). */
        public const val MAX_APP_LABEL_LENGTH: Int = 50

        /** Maximum character length for a notification title (`RAVEN-R8.md` §3.3). */
        public const val MAX_TITLE_LENGTH: Int = 200

        /** Maximum character length for notification body or message text (`RAVEN-R8.md` §3.3). */
        public const val MAX_TEXT_LENGTH: Int = 4_096

        /** Maximum character length for a `MessagingStyle` sender name. */
        public const val MAX_SENDER_LENGTH: Int = 100

        /** Maximum recent `MessagingStyle` lines kept per notification (`RAVEN-R8.md` §3.3). */
        public const val MAX_MESSAGE_LINES: Int = 5

        /** Maximum character length for an inline reply body sent by `reply_notification`. */
        public const val MAX_REPLY_LENGTH: Int = 2_000

        private const val MAX_ID_LENGTH = 64
        private const val MAX_APP_FILTER_LENGTH = 100

        /**
         * Android's `Notification.CATEGORY_*` values. An app may set any string as its category,
         * and `list_notifications` output is trusted, so anything else is dropped rather than shown
         * to the model.
         */
        private val ANDROID_CATEGORIES: Set<String> =
            setOf(
                "alarm", "call", "email", "err", "event", "location_sharing", "missed_call", "msg",
                "navigation", "progress", "promo", "recommendation", "reminder", "service", "social",
                "status", "stopwatch", "sys", "transport", "voicemail", "workout",
            )

        private fun knownCategory(raw: String?): String? = raw?.trim()?.takeIf { it in ANDROID_CATEGORIES }

        private const val TRIAGE_INSTRUCTION =
            "Classify each notification in the JSON list by its exact 'id' into: " +
                "category (Personal, Work, Delivery, Calendar, Security, Promo, Other), " +
                "urgency (Ignore, Digest, Urgent), and needsReply (boolean). " +
                "Return one item per notification using only IDs present in the input."

        /** Trims and caps developer-supplied app labels to [MAX_APP_LABEL_LENGTH] characters. */
        public fun capAppLabel(raw: String): String = raw.trim().take(MAX_APP_LABEL_LENGTH)
    }
}
