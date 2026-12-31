package crow.raven.safety

import crow.agent.HiddenItem
import crow.agent.HiddenItemKind
import crow.agent.PrivacyReceipt
import crow.agent.VaultPlaceholders
import crow.lens.Badge
import crow.lens.BadgeVariant
import crow.lens.Button
import crow.lens.ButtonSize
import crow.lens.ButtonVariant
import crow.lens.Empty
import crow.lens.Lens
import crow.lens.LensRadius
import crow.lens.SegmentedControl
import crow.lens.Sheet
import crow.runtime.For
import crow.runtime.Once
import crow.runtime.Ui
import crow.schema.JsonParser
import crow.schema.JsonValue
import crow.schema.ParseResult
import crow.signals.Read
import crow.signals.derived
import crow.signals.getValue
import crow.signals.onCleanup
import crow.signals.setValue
import crow.signals.signal
import crow.symbols.Symbols
import crow.symbols.rounded.Check
import crow.symbols.rounded.Close
import crow.symbols.rounded.ContentCopy
import crow.symbols.rounded.ReceiptLong
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Column
import crow.ui.FlowRow
import crow.ui.FontWeight
import crow.ui.Icon
import crow.ui.LazyColumn
import crow.ui.Modifier
import crow.ui.PaddingValues
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.SheetState
import crow.ui.Text
import crow.ui.TextOverflow
import crow.ui.UiThread
import crow.ui.appContext
import crow.ui.background
import crow.ui.border
import crow.ui.contentDescription
import crow.ui.copyToClipboard
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.padding
import crow.ui.weight
import java.net.URI
import java.util.Locale

private val ReceiptCardShape = RoundedCornerShape(LensRadius.lg)
private val RawCodeShape = RoundedCornerShape(LensRadius.md)
private val VaultChipShape = RoundedCornerShape(LensRadius.xs)
private const val RECEIPT_COPY_FEEDBACK_MS = 2_000L

/** Display mode inside [PrivacyReceiptSheet] (`RAVEN-R7.md` §7). */
internal enum class ReceiptViewMode(val label: String) {
    Messages("Messages"),
    RawJson("Raw JSON"),
}

/** Aggregated header summary for every [PrivacyReceipt] recorded during one run. */
internal data class ReceiptSummary(
    val providers: List<String>,
    val models: List<String>,
    val hosts: List<String>,
    val modelTurns: Int,
    val imageCalls: Int,
    val totalBytes: Int,
    val vaultPlaceholders: List<String>,
    /**
     * Per kind, the most items any one request hid. Each request re-sends earlier messages, so
     * summing across requests would count the same code once per turn.
     */
    val hidden: List<HiddenItem> = emptyList(),
) {
    fun countLine(): String {
        val parts = ArrayList<String>(3)
        if (modelTurns > 0) {
            parts += if (modelTurns == 1) "1 turn" else "$modelTurns turns"
        }
        if (imageCalls > 0) {
            parts += if (imageCalls == 1) "1 image" else "$imageCalls images"
        }
        parts += ReceiptFormatter.formatBytes(totalBytes)
        return parts.joinToString(" · ")
    }
}

/** A longer message shows its first [COLLAPSED_LINES] lines until it's opened. */
private const val COLLAPSED_LINES = 6
private const val COLLAPSED_CHARS = 360

/** One readable message or image-prompt card parsed from a [PrivacyReceipt] wire body. */
internal data class ReceiptMessageItem(
    val key: String,
    val roleLabel: String,
    val body: String,
    val hasRedacted: Boolean,
    val vaultPlaceholders: List<String>,
)

/** One receipt section shown in [PrivacyReceiptSheet] (`Messages` and `Raw JSON` views). */
internal data class ReceiptSection(
    val key: String,
    val title: String,
    val subtitle: String,
    val receipt: PrivacyReceipt,
    val messages: List<ReceiptMessageItem>,
)

/**
 * Pure-JVM parser and formatter turning durable [PrivacyReceipt] lists into readable summaries,
 * message cards, and byte-accurate metadata (`RAVEN-R7.md` §7).
 */
internal object ReceiptFormatter {

    fun summarize(receipts: List<PrivacyReceipt>): ReceiptSummary {
        val providers = LinkedHashSet<String>()
        val models = LinkedHashSet<String>()
        val hosts = LinkedHashSet<String>()
        val vaultHandles = LinkedHashSet<String>()
        var modelTurns = 0
        var imageCalls = 0
        var totalBytes = 0
        val hiddenMax = IntArray(HiddenItemKind.entries.size)

        for (r in receipts) {
            if (r.provider == "tool") continue
            if (r.provider.isNotBlank()) providers += r.provider
            if (r.model.isNotBlank()) models += r.model
            hosts += extractHost(r.destination)
            if (r.provider == "fal") {
                imageCalls++
            } else {
                modelTurns++
            }
            totalBytes += r.payloadBytes
            for (item in r.hiddenItems) {
                hiddenMax[item.kind.ordinal] = maxOf(hiddenMax[item.kind.ordinal], item.count)
            }
            for (msg in parseMessages(r)) {
                vaultHandles += msg.vaultPlaceholders
            }
        }

        return ReceiptSummary(
            providers = providers.toList(),
            models = models.toList(),
            hosts = hosts.toList(),
            modelTurns = modelTurns,
            imageCalls = imageCalls,
            totalBytes = totalBytes,
            vaultPlaceholders = vaultHandles.toList(),
            hidden =
                HiddenItemKind.entries.mapNotNull { kind ->
                    hiddenMax[kind.ordinal].takeIf { it > 0 }?.let { HiddenItem(kind, it) }
                },
        )
    }

    /** A badge label such as `"2 codes hidden"` for one [HiddenItem]. */
    fun hiddenLabel(item: HiddenItem): String {
        val (one, many) =
            when (item.kind) {
                HiddenItemKind.OtpCode -> "2FA code" to "2FA codes"
                HiddenItemKind.MoneyAmount -> "money detail" to "money details"
                HiddenItemKind.CardNumber -> "card number" to "card numbers"
                HiddenItemKind.RawCredential -> "credential" to "credentials"
            }
        return "${item.count} ${if (item.count == 1) one else many} hidden"
    }

    fun sections(receipts: List<PrivacyReceipt>): List<ReceiptSection> =
        receipts
            .filterNot { it.provider == "tool" }
            .mapIndexed { idx, r ->
            val heading =
                when {
                    r.provider == "fal" -> "Image request · fal"
                    r.turnIndex > 0 -> "Turn ${r.turnIndex} · ${providerName(r.provider)}"
                    else -> "Request ${idx + 1} · ${providerName(r.provider)}"
                }
            val host = extractHost(r.destination)
            val sub =
                listOfNotNull(
                        r.model.takeIf { it.isNotBlank() },
                        host.takeIf { it.isNotBlank() },
                        formatBytes(r.payloadBytes),
                    )
                    .joinToString(" · ")
            ReceiptSection(
                key = "${r.runId}:$idx:${r.timestampMillis}",
                title = heading,
                subtitle = sub,
                receipt = r,
                messages = parseMessages(r, sectionIndex = idx),
            )
        }

    /** What people call [provider]. */
    private fun providerName(provider: String): String =
        when (provider) {
            "openrouter" -> "OpenRouter"
            "fake" -> "Offline demo"
            else -> provider
        }

    /** A message's `content`: text, or text and pictures as parts. */
    private fun contentOf(value: JsonValue?): String =
        when (value) {
            is JsonValue.Str -> value.value
            is JsonValue.Arr ->
                value.elements.filterIsInstance<JsonValue.Obj>().joinToString("\n\n") { part ->
                    when ((part["type"] as? JsonValue.Str)?.value) {
                        "image_url" -> pictureOf(part)
                        else -> (part["text"] as? JsonValue.Str)?.value.orEmpty()
                    }
                }
            else -> ""
        }

    /** `Photo · 480.0 KB`, from the size a receipt keeps in place of a picture's bytes. */
    private fun pictureOf(part: JsonValue.Obj): String {
        val url = ((part["image_url"] as? JsonValue.Obj)?.get("url") as? JsonValue.Str)?.value.orEmpty()
        val bytes = PICTURE_BYTES.find(url)?.groupValues?.get(1)?.toIntOrNull()
        return if (bytes == null) "Photo" else "Photo · ${formatBytes(bytes)}"
    }

    private val PICTURE_BYTES = Regex("""\[(\d+) bytes, not repeated here]""")

    fun parseMessages(receipt: PrivacyReceipt, sectionIndex: Int = 0): List<ReceiptMessageItem> {
        val parsed =
            (JsonParser.parse(receipt.requestPayloadRedacted) as? ParseResult.Success)?.value
                as? JsonValue.Obj
        if (parsed == null) {
            return listOf(
                messageItem(
                    key = "$sectionIndex:raw",
                    roleLabel = "Payload",
                    body = receipt.requestPayloadRedacted,
                )
            )
        }

        val msgs = (parsed["messages"] as? JsonValue.Arr)?.elements
        if (msgs != null && msgs.isNotEmpty()) {
            val out = ArrayList<ReceiptMessageItem>(msgs.size)
            for ((msgIdx, elem) in msgs.withIndex()) {
                val obj = elem as? JsonValue.Obj ?: continue
                val rawRole = (obj["role"] as? JsonValue.Str)?.value.orEmpty()
                val roleLabel =
                    when (rawRole.lowercase(Locale.ROOT)) {
                        "system" -> "Instructions"
                        "user" -> "User"
                        "assistant" -> "Assistant"
                        "tool" -> "Tool"
                        else -> rawRole.ifBlank { "Message" }
                    }
                val content = contentOf(obj["content"])
                val toolCalls = (obj["tool_calls"] as? JsonValue.Arr)?.elements.orEmpty()
                val body =
                    buildString {
                        if (content.isNotBlank()) append(content)
                        if (toolCalls.isNotEmpty()) {
                            if (isNotEmpty()) append("\n\n")
                            for ((tcIdx, tcElem) in toolCalls.withIndex()) {
                                val tcObj = tcElem as? JsonValue.Obj ?: continue
                                val fn = tcObj["function"] as? JsonValue.Obj
                                val name = (fn?.get("name") as? JsonValue.Str)?.value.orEmpty()
                                val args = (fn?.get("arguments") as? JsonValue.Str)?.value.orEmpty()
                                if (tcIdx > 0) append('\n')
                                append("Tool call: ").append(name)
                                if (args.isNotBlank()) append(' ').append(args)
                            }
                        }
                    }
                out +=
                    messageItem(
                        key = "$sectionIndex:m:$msgIdx",
                        roleLabel = roleLabel,
                        body = body.ifEmpty { "(empty)" },
                        // System prompts document the `{{vault:name}}` syntax; only flag real
                        // vault handles appearing in user/assistant/tool messages.
                        detectVaultHandles = !rawRole.equals("system", ignoreCase = true),
                    )
            }
            if (out.isNotEmpty()) return out
        }

        // fal.ai image submit payload (`{"prompt": "...", ...}`).
        val prompt = (parsed["prompt"] as? JsonValue.Str)?.value
        if (prompt != null) {
            val extras =
                parsed.fields.entries
                    .filter { it.key != "prompt" }
                    .mapNotNull { (k, v) ->
                        val str =
                            when (v) {
                                is JsonValue.Str -> v.value
                                is JsonValue.Number -> v.raw
                                is JsonValue.Bool -> v.value.toString()
                                else -> null
                            }
                        str?.let { "$k: $it" }
                    }
            val body =
                if (extras.isEmpty()) prompt
                else "$prompt\n\n${extras.joinToString(" · ")}"
            return listOf(
                messageItem(
                    key = "$sectionIndex:prompt",
                    roleLabel = "Image prompt",
                    body = body,
                )
            )
        }

        return listOf(
            messageItem(
                key = "$sectionIndex:json",
                roleLabel = "Payload",
                body = receipt.requestPayloadRedacted,
            )
        )
    }

    private fun messageItem(
        key: String,
        roleLabel: String,
        body: String,
        detectVaultHandles: Boolean = true,
    ): ReceiptMessageItem =
        ReceiptMessageItem(
            key = key,
            roleLabel = roleLabel,
            body = body,
            hasRedacted = VaultPlaceholders.REDACTED in body,
            vaultPlaceholders =
                if (detectVaultHandles) VaultPlaceholders.findPlaceholders(body) else emptyList(),
        )

    fun extractHost(destination: String): String {
        val trimmed = destination.trim()
        if (trimmed.isEmpty()) return ""
        return runCatching { URI(trimmed).host?.takeIf { it.isNotBlank() } }.getOrNull() ?: trimmed
    }

    fun formatBytes(bytes: Int): String {
        val safe = bytes.coerceAtLeast(0)
        return when {
            safe < 1_024 -> "$safe B"
            safe < 1_024 * 1_024 -> String.format(Locale.US, "%.1f KB", safe / 1_024.0)
            else -> String.format(Locale.US, "%.2f MB", safe / (1_024.0 * 1_024.0))
        }
    }
}

/**
 * Bottom sheet showing word-for-word what left the phone during one raven run (`RAVEN-R7.md` §7):
 * provider, model, destination host, turn/image count, exact byte size, `"API key header omitted"`,
 * any opaque `{{vault:...}}` placeholders (`"Kept as placeholder — never sent"`), and a
 * **`Messages`** vs **`Raw JSON`** segmented toggle with Copy.
 */
@Ui
internal fun PrivacyReceiptSheet(
    @Once receipts: Read<List<PrivacyReceipt>>,
    @Once loading: Read<Boolean>,
    @Once state: SheetState,
    @Once onDismiss: () -> Unit,
) {
    val viewMode = signal(ReceiptViewMode.Messages)
    val summary = derived { ReceiptFormatter.summarize(receipts.value) }
    val sections = derived { ReceiptFormatter.sections(receipts.value) }

    Sheet(state = state, onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxSize()) {
            // Sheet header.
            Row(
                Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "Privacy receipt",
                        style = Lens.typography.title3,
                        color = Lens.colors.foreground,
                    )
                    if (receipts.value.isNotEmpty()) {
                        Text(
                            text = summary.value.countLine(),
                            style = Lens.typography.footnote,
                            color = Lens.colors.mutedForeground,
                        )
                    }
                }
                Button(
                    onClick = onDismiss,
                    variant = ButtonVariant.Secondary,
                    size = ButtonSize.IconSm,
                    modifier = Modifier.contentDescription("Close"),
                ) {
                    Icon(
                        symbol = Symbols.Rounded.Close,
                        size = 18.dp,
                        tint = Lens.colors.mutedForeground,
                        contentDescription = null,
                    )
                }
            }

            Box(Modifier.fillMaxWidth().height(0.5f.dp).background(Lens.colors.separator))

            if (!loading.value && receipts.value.isEmpty()) {
                Box(
                    Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 28.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Empty(
                        icon = Symbols.Rounded.ReceiptLong,
                        title = "No privacy receipt recorded",
                        description =
                            "Outbound model and image requests from this run will appear here.",
                    )
                }
            } else {
                Column(
                    Modifier.fillMaxSize().padding(top = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    // Metadata summary & badges.
                    Column(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "Everything this reply sent off your phone, word for word.",
                            style = Lens.typography.footnote,
                            color = Lens.colors.mutedForeground,
                        )
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Badge(text = "API key header omitted", variant = BadgeVariant.Secondary)
                            For(summary.value.hidden, key = { it.kind }) { item ->
                                Badge(text = ReceiptFormatter.hiddenLabel(item), variant = BadgeVariant.Outline)
                            }
                            if (summary.value.vaultPlaceholders.isNotEmpty()) {
                                Box(
                                    modifier =
                                        Modifier.background(
                                                (Lens.colors.accent and 0x00FFFFFF) or 0x1F000000,
                                                VaultChipShape,
                                            )
                                            .border(1.dp, Lens.colors.accent, VaultChipShape)
                                            .padding(horizontal = 8.dp, vertical = 3.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = "Kept as placeholder — never sent",
                                        style =
                                            Lens.typography.caption1.copy(
                                                fontWeight = FontWeight.SemiBold
                                            ),
                                        color = Lens.colors.accent,
                                    )
                                }
                            }
                        }
                        SegmentedControl(
                            items = ReceiptViewMode.entries.map { it.label },
                            selected =
                                ReceiptViewMode.entries.indexOf(viewMode.value).coerceAtLeast(0),
                            onSelect = { idx ->
                                ReceiptViewMode.entries.getOrNull(idx)?.let { viewMode.value = it }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    Box(Modifier.fillMaxWidth().weight(1f)) {
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(start = 16.dp, top = 2.dp, end = 16.dp, bottom = 24.dp),
                        ) {
                            items(sections.value, key = { it.key }) { section ->
                                if (viewMode.value == ReceiptViewMode.Messages) {
                                    ReceiptMessagesSection(section)
                                } else {
                                    ReceiptRawJsonSection(section)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Ui
private fun ReceiptMessagesSection(section: ReceiptSection) {
    Column(
        Modifier.fillMaxWidth().padding(bottom = 14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = section.title,
                style = Lens.typography.subheadline.copy(fontWeight = FontWeight.SemiBold),
                color = Lens.colors.foreground,
            )
            if (section.subtitle.isNotEmpty()) {
                Text(
                    text = section.subtitle,
                    style = Lens.typography.caption1,
                    color = Lens.colors.mutedForeground,
                )
            }
        }
        // Exact counts for this request; the header shows the largest across requests.
        if (section.receipt.hiddenItems.isNotEmpty()) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                For(section.receipt.hiddenItems, key = { it.kind }) { item ->
                    Badge(text = ReceiptFormatter.hiddenLabel(item), variant = BadgeVariant.Outline)
                }
            }
        }
        For(section.messages, key = { it.key }) { msg ->
            // Long ones (the instructions every request starts with) open on a tap, so the
            // conversation isn't pages down.
            val long = msg.body.length > COLLAPSED_CHARS || msg.body.count { it == '\n' } >= COLLAPSED_LINES
            var open by signal(!long)
            Column(
                Modifier.fillMaxWidth()
                    .background(Lens.colors.card, ReceiptCardShape)
                    .border(1.dp, Lens.colors.border, ReceiptCardShape)
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = msg.roleLabel,
                        style = Lens.typography.caption1.copy(fontWeight = FontWeight.SemiBold),
                        color = Lens.colors.mutedForeground,
                        modifier = Modifier.weight(1f),
                    )
                    if (msg.hasRedacted) {
                        Badge(text = "Redacted", variant = BadgeVariant.Outline)
                    }
                    if (msg.vaultPlaceholders.isNotEmpty()) {
                        Badge(text = "Vault handle", variant = BadgeVariant.Secondary)
                    }
                }
                Text(
                    text = msg.body,
                    style = Lens.typography.footnote,
                    color = Lens.colors.foreground,
                    maxLines = if (open) Int.MAX_VALUE else COLLAPSED_LINES,
                    overflow = TextOverflow.Ellipsis,
                )
                if (long) {
                    Button(
                        onClick = { open = !open },
                        variant = ButtonVariant.Outline,
                        size = ButtonSize.Sm,
                    ) {
                        Text(if (open) "Show less" else "Show all")
                    }
                }
            }
        }
    }
}

@Ui
private fun ReceiptRawJsonSection(section: ReceiptSection) {
    val context = appContext()
    val copied = signal(false)
    var cancelReset: (() -> Unit)? = null
    onCleanup {
        cancelReset?.invoke()
        cancelReset = null
    }
    Column(
        Modifier.fillMaxWidth().padding(bottom = 14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = section.title,
                    style = Lens.typography.subheadline.copy(fontWeight = FontWeight.SemiBold),
                    color = Lens.colors.foreground,
                )
                if (section.subtitle.isNotEmpty()) {
                    Text(
                        text = section.subtitle,
                        style = Lens.typography.caption1,
                        color = Lens.colors.mutedForeground,
                    )
                }
            }
            Button(
                onClick = {
                    context.copyToClipboard(section.receipt.requestPayloadRedacted)
                    copied.value = true
                    cancelReset?.invoke()
                    cancelReset =
                        UiThread.postDelayed(RECEIPT_COPY_FEEDBACK_MS) { copied.value = false }
                },
                variant = ButtonVariant.Outline,
                size = ButtonSize.Sm,
            ) {
                Icon(
                    symbol = if (copied.value) Symbols.Rounded.Check else Symbols.Rounded.ContentCopy,
                    size = 14.dp,
                    contentDescription = null,
                )
                Text(if (copied.value) "Copied" else "Copy")
            }
        }
        Box(
            Modifier.fillMaxWidth()
                .background(Lens.colors.secondaryBackground, RawCodeShape)
                .border(1.dp, Lens.colors.border, RawCodeShape)
                .padding(12.dp)
        ) {
            Text(
                text = section.receipt.requestPayloadRedacted,
                style = Lens.typography.footnote.copy(monospace = true),
                color = Lens.colors.foreground,
            )
        }
    }
}
