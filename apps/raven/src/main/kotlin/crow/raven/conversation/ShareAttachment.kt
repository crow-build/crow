package crow.raven.conversation

import android.content.ContentResolver
import android.net.Uri
import crow.agent.AgentHome
import crow.agent.AgentImage
import crow.agent.HiddenItem
import crow.agent.InboxEvent
import crow.agent.Provenance
import crow.agent.SensitiveContentFilter
import crow.agent.SensitiveFilterMode
import crow.agent.TaintSources
import crow.agent.android.AgentPhotos
import crow.system.IncomingShare
import crow.system.SharedStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.URI
import java.util.Locale
import java.util.UUID
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * One verified shared image staged into a raven's workspace as an untrusted file (`FileTrust`)
 * (`SHARE-TARGETS.md` §7, §10).
 *
 * Only streams whose magic-byte [sniffedMimeType] is in [ShareAttachments.ACCEPTED_IMAGE_MIME_TYPES]
 * are ever staged; sender-declared MIME types and display names are never trusted for file type or
 * path decisions.
 */
public data class AttachedSharedImage(
    /** App-owned staged file inside the target raven's `workspace/shared/` folder. */
    public val file: File,
    /** Workspace-relative path (`"shared/<name>"`) recorded on the untrusted external event. */
    public val workspaceRelativePath: String,
    /** Verified magic-byte MIME type (one of [ShareAttachments.ACCEPTED_IMAGE_MIME_TYPES]). */
    public val sniffedMimeType: String,
    /** Sanitized sender display name (untrusted; never used as a filesystem path), or `null`. */
    public val displayName: String? = null,
    /** Exact number of bytes copied into [file]. */
    public val sizeBytes: Long = 0L,
    /**
     * `true` when Android could decode it, so a model can be shown it. Otherwise it's only a file in
     * the workspace.
     */
    public val viewable: Boolean = true,
)

/**
 * Untrusted incoming share waiting above a raven's composer as dismissible chips (`SHARE-TARGETS.md`
 * §7, §10).
 *
 * Shared content is **never** prefilled into the composer `TextState` (which would launder external
 * prompt injections into `Provenance.Trusted` user instructions). Tapping Send — with an empty
 * composer or paired with a typed instruction — enqueues [toExternalEvent] with
 * [Provenance.Untrusted] and clears the chips. Dismissing an image chip deletes its staged file from
 * the workspace immediately.
 */
public data class AttachedShareContext(
    /** Single-use incoming share identifier (`"share:<shareId>"` event id). */
    public val shareId: String,
    /** Target raven conversation id (`"raven:<ravenId>"`). */
    public val conversationId: String,
    /** Filtered and capped subject from `EXTRA_SUBJECT` / `EXTRA_TITLE`, or `null`. */
    public val subject: String? = null,
    /** Filtered and capped standalone `http://` or `https://` URL, or `null`. */
    public val url: String? = null,
    /** Filtered and capped plain text body, or `null`. */
    public val text: String? = null,
    /** Whether [text] or [subject] was truncated by share or external-event safety caps. */
    public val truncated: Boolean = false,
    /** Verified untrusted images staged inside the target raven's workspace (at most 4). */
    public val images: List<AttachedSharedImage> = emptyList(),
    /** Sensitive tokens redacted when preparing [subject], [url], and [text]. */
    public val hiddenItems: List<HiddenItem> = emptyList(),
    /** Lowercase `http(s)` host extracted at capture for chip labeling and taint attribution. */
    public val urlHost: String? = ShareAttachments.extractWebHost(url),
) {
    /** `true` when this attachment carries a shared URL, subject, or plain text. */
    public val hasTextContent: Boolean
        get() = url != null || text != null || subject != null

    /** `true` when at least one text chip or staged image chip remains attached. */
    public val hasContent: Boolean
        get() = hasTextContent || images.isNotEmpty()

    /** Label shown on the text/URL chip (`"Shared · <host>"` or `"Shared text"`), or `null`. */
    public val textChipLabel: String?
        get() =
            when {
                !hasTextContent -> null
                url != null && !urlHost.isNullOrBlank() -> "Shared · $urlHost"
                else -> "Shared text"
            }

    /** Normalized taint attribution label (`"share:<host>"`, `"share:text"`, or `"share:image"`). */
    public val taintSource: String
        get() =
            when {
                url != null && !urlHost.isNullOrBlank() -> TaintSources.share("https://$urlHost")
                hasTextContent -> TaintSources.share(null, kind = "text")
                else -> TaintSources.share(null, kind = "image")
            }

    /**
     * Concise label shown on the user's chat bubble when sending with an empty composer. Never
     * embeds untrusted body text.
     */
    public fun bubbleSummary(): String {
        val textPart = textChipLabel
        val imagePart =
            when (images.size) {
                0 -> null
                1 -> "1 photo"
                else -> "${images.size} photos"
            }
        return when {
            textPart != null && imagePart != null -> "$textPart · $imagePart"
            textPart != null -> textPart
            images.size == 1 -> "Photo"
            images.size > 1 -> "${images.size} photos"
            else -> "Shared content"
        }
    }

    /** Returns a copy without text/URL content, or `null` if no staged images remain. */
    public fun withoutText(): AttachedShareContext? =
        if (images.isEmpty()) {
            null
        } else {
            copy(
                subject = null,
                url = null,
                text = null,
                truncated = false,
                hiddenItems = emptyList(),
                urlHost = null,
            )
        }

    /** Returns a copy without the image at [workspaceRelativePath], or `null` if nothing remains. */
    public fun withoutImage(workspaceRelativePath: String): AttachedShareContext? {
        val remaining = images.filterNot { it.workspaceRelativePath == workspaceRelativePath }
        val next = copy(images = remaining)
        return next.takeIf { it.hasContent }
    }

    /** Builds the untrusted [InboxEvent.ExternalEvent] enqueued on Send. */
    public fun toExternalEvent(createdAtMillis: Long): InboxEvent.ExternalEvent =
        InboxEvent.ExternalEvent(
            id = "share:$shareId",
            source = taintSource,
            text = ShareAttachments.formatExternalEventText(this),
            provenance = Provenance.Untrusted,
            createdAtMillis = createdAtMillis,
            hiddenItems = hiddenItems,
            images =
                images.filter { it.viewable }.map { AgentImage(it.workspaceRelativePath, it.sniffedMimeType) },
        )
}

/** Filtered text portion of an [IncomingShare] ready to attach to a raven composer. */
internal data class PreparedShareText(
    val subject: String?,
    val url: String?,
    val urlHost: String?,
    val text: String?,
    val truncated: Boolean,
    val hiddenItems: List<HiddenItem>,
) {
    val hasContent: Boolean
        get() = subject != null || url != null || text != null
}

/**
 * Pure-JVM helpers for preparing untrusted shared text and staging verified untrusted images into
 * a raven's workspace (`SHARE-TARGETS.md` §7, §10).
 */
public object ShareAttachments {
    /** Magic-byte MIME types accepted as shared images. */
    public val ACCEPTED_IMAGE_MIME_TYPES: Set<String> =
        setOf("image/jpeg", "image/png", "image/webp", "image/gif")

    /** Maximum number of verified shared images staged per share. */
    public const val MAX_IMAGES: Int = 4

    /** External-event text budget matching Raven's screen-text / workspace-tool caps. */
    public const val MAX_EVENT_CHARS: Int = 16_000

    /** Maximum characters retained for a shared subject line. */
    public const val MAX_SUBJECT_CHARS: Int = 256

    /** Maximum characters retained for a shared URL. */
    public const val MAX_URL_CHARS: Int = 2_048

    /** Maximum characters retained for the shared plain-text body before formatting. */
    public const val MAX_BODY_CHARS: Int = 14_000

    /** Maximum byte size copied per staged image stream. */
    public const val MAX_IMAGE_BYTES: Long = IncomingShare.MAX_STREAM_BYTES

    /** Subdirectory inside a raven's workspace where untrusted shared files are staged. */
    public const val SHARED_DIR_NAME: String = "shared"

    private const val COPY_BUFFER_BYTES = 8 * 1024
    private const val TRUNCATION_SUFFIX = "\n…(truncated)"

    /** Returns up to [MAX_IMAGES] streams whose magic-byte [SharedStream.sniffedMimeType] is accepted. */
    public fun acceptedImageStreams(streams: List<SharedStream>): List<SharedStream> =
        streams.filter { it.sniffedMimeType in ACCEPTED_IMAGE_MIME_TYPES }.take(MAX_IMAGES)

    /** Extracts a normalized lowercase host from a standalone `http(s)` URL, or `null`. */
    internal fun extractWebHost(rawUrl: String?): String? {
        val trimmed = rawUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (trimmed.any { it.isWhitespace() }) return null
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        if (scheme != "http" && scheme != "https") return null
        val host = uri.host?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (host.any { it.isWhitespace() }) return null
        return host.lowercase(Locale.ROOT)
    }

    /**
     * Caps and filters [share]'s subject, URL, and plain text through [SensitiveContentFilter]
     * using [filterMode], never placing raw credentials, OTPs, or card numbers into the attachment.
     */
    internal fun prepareText(
        share: IncomingShare,
        filterMode: SensitiveFilterMode = SensitiveFilterMode.ExternalOnly,
    ): PreparedShareText {
        val rawUrl = share.url?.trim()?.takeIf { it.isNotEmpty() }
        val urlHost = extractWebHost(rawUrl)
        val rawSubject = share.subject?.trim()?.takeIf { it.isNotEmpty() }
        val rawText =
            share.text
                ?.trim()
                ?.takeIf { it.isNotEmpty() && (rawUrl == null || it != rawUrl) }

        val hasAnyText = rawSubject != null || rawUrl != null || rawText != null
        val source =
            TaintSources.share(
                url = if (rawUrl != null && urlHost != null) "https://$urlHost" else null,
                kind = if (hasAnyText) "text" else "image",
            )

        var truncated = share.truncated
        val cappedSubject =
            rawSubject?.let {
                if (it.length > MAX_SUBJECT_CHARS) {
                    truncated = true
                    it.take(MAX_SUBJECT_CHARS).trimEnd()
                } else {
                    it
                }
            }
        val cappedUrl =
            rawUrl?.let {
                if (it.length > MAX_URL_CHARS) {
                    truncated = true
                    it.take(MAX_URL_CHARS)
                } else {
                    it
                }
            }
        val cappedText =
            rawText?.let {
                if (it.length > MAX_BODY_CHARS) {
                    truncated = true
                    it.take(MAX_BODY_CHARS - TRUNCATION_SUFFIX.length).trimEnd() + TRUNCATION_SUFFIX
                } else {
                    it
                }
            }

        val hidden = ArrayList<HiddenItem>()
        val filteredSubject =
            cappedSubject?.let {
                val res = SensitiveContentFilter.filter(text = it, source = source, mode = filterMode)
                hidden += res.hiddenItems
                res.text.trim().takeIf { s -> s.isNotEmpty() }
            }
        val filteredUrl =
            cappedUrl?.let {
                val res = SensitiveContentFilter.filter(text = it, source = source, mode = filterMode)
                hidden += res.hiddenItems
                res.text.trim().takeIf { s -> s.isNotEmpty() }
            }
        val filteredText =
            cappedText?.let {
                val res = SensitiveContentFilter.filter(text = it, source = source, mode = filterMode)
                hidden += res.hiddenItems
                res.text.trim().takeIf { s -> s.isNotEmpty() }
            }

        return PreparedShareText(
            subject = filteredSubject,
            url = filteredUrl,
            urlHost = if (filteredUrl != null) urlHost else null,
            text = filteredText,
            truncated = truncated,
            hiddenItems = SensitiveContentFilter.mergeHiddenItems(hidden),
        )
    }

    /**
     * Copies up to [MAX_IMAGES] verified image streams off the main thread into
     * `home.workspace/shared/` as **untrusted** files in [AgentHome.trust] (`FileTrust`).
     *
     * Deletes any partial files if copying fails, overflows [MAX_IMAGE_BYTES], or is cancelled.
     */
    public suspend fun stageImages(
        streams: List<SharedStream>,
        home: AgentHome,
        io: CoroutineContext = Dispatchers.IO,
        filterMode: SensitiveFilterMode = SensitiveFilterMode.ExternalOnly,
    ): List<AttachedSharedImage> {
        val candidates = acceptedImageStreams(streams)
        if (candidates.isEmpty()) return emptyList()
        return withContext(io) {
            val sharedDir = File(home.workspace, SHARED_DIR_NAME)
            sharedDir.mkdirs()
            val staged = ArrayList<AttachedSharedImage>(candidates.size)
            try {
                for (stream in candidates) {
                    coroutineContext.ensureActive()
                    val mime = stream.sniffedMimeType ?: continue
                    val ext = extensionForAcceptedImage(mime) ?: continue
                    val src = stream.file
                    if (!src.isFile) continue
                    val safeName =
                        stream.displayName
                            ?.trim()
                            ?.takeIf { it.isNotEmpty() }
                            ?.let {
                                SensitiveContentFilter.filter(
                                    text = it,
                                    source = TaintSources.share(null, kind = "image"),
                                    mode = filterMode,
                                ).text
                            }
                    val photo = AgentPhotos.add(home) { FileInputStream(src) }
                    if (photo != null) {
                        staged += attached(home, photo, safeName)
                        continue
                    }
                    val fileName = "share-${UUID.randomUUID()}.$ext"
                    val dest = File(sharedDir, fileName)
                    val copied = copyBounded(src, dest, MAX_IMAGE_BYTES)
                    if (copied <= 0L) {
                        deleteQuietly(dest)
                        continue
                    }
                    // Explicitly mark untrusted in FileTrust (never trust shared external files).
                    home.trust.distrust(dest)
                    staged +=
                        AttachedSharedImage(
                            file = dest,
                            workspaceRelativePath = "$SHARED_DIR_NAME/$fileName",
                            sniffedMimeType = mime,
                            displayName = safeName,
                            sizeBytes = copied,
                            viewable = false,
                        )
                }
                staged
            } catch (ce: CancellationException) {
                deleteStagedFiles(staged)
                throw ce
            }
        }
    }

    /**
     * Prepares the [uris] the person picked from their gallery for [home]'s raven, in order
     * ([AgentPhotos]); one that can't be read is left out. Cancelling deletes what was prepared.
     */
    public suspend fun stagePicked(
        resolver: ContentResolver,
        uris: List<Uri>,
        home: AgentHome,
    ): List<AttachedSharedImage> {
        val staged = ArrayList<AttachedSharedImage>(uris.size)
        try {
            for (uri in uris) {
                val photo = AgentPhotos.add(home) { resolver.openInputStream(uri) } ?: continue
                staged += attached(home, photo, name = null)
            }
        } catch (ce: CancellationException) {
            deleteStagedFiles(staged)
            throw ce
        }
        return staged
    }

    private fun attached(home: AgentHome, photo: AgentImage, name: String?): AttachedSharedImage {
        val file = File(home.workspace, photo.path)
        return AttachedSharedImage(
            file = file,
            workspaceRelativePath = photo.path,
            sniffedMimeType = photo.mimeType,
            displayName = name,
            sizeBytes = file.length(),
        )
    }

    /**
     * The event for [photos] that were sent with a message but never reached the raven (there was no
     * key yet, say), rebuilt from the message so sending it again brings them along.
     */
    internal fun photoEvent(messageId: String, photos: List<String>, createdAtMillis: Long): InboxEvent.ExternalEvent =
        InboxEvent.ExternalEvent(
            id = "photos:$messageId",
            source = TaintSources.share(null, kind = "image"),
            text = photos.joinToString("\n", prefix = "Shared images (untrusted workspace files):\n") { "- $it" },
            createdAtMillis = createdAtMillis,
            images = photos.mapNotNull { path -> mimeTypeOf(path)?.let { AgentImage(path, it) } },
        )

    private fun mimeTypeOf(path: String): String? =
        when (path.substringAfterLast('.')) {
            "jpg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            else -> null
        }

    /** Deletes a single staged workspace image file; returns `true` if deleted. */
    public fun deleteStagedFile(image: AttachedSharedImage): Boolean =
        runCatching { image.file.delete() }.getOrDefault(false)

    /** Deletes all staged workspace image files in [images]. */
    public fun deleteStagedFiles(images: List<AttachedSharedImage>) {
        for (image in images) {
            deleteStagedFile(image)
        }
    }

    /**
     * Formats [attached] into the untrusted `InboxEvent.ExternalEvent.text` body, capped to
     * [MAX_EVENT_CHARS] while keeping staged untrusted workspace image references intact.
     */
    internal fun formatExternalEventText(attached: AttachedShareContext): String {
        val header = buildString {
            val subject = attached.subject?.trim()?.takeIf { it.isNotEmpty() }
            if (subject != null) {
                append("Subject: ")
                append(subject)
            }
            val url = attached.url?.trim()?.takeIf { it.isNotEmpty() }
            if (url != null) {
                if (isNotEmpty()) append('\n')
                append("URL: ")
                append(url)
            }
        }
        val imageBlock =
            if (attached.images.isEmpty()) {
                ""
            } else {
                buildString {
                    append("Shared images (untrusted workspace files):")
                    for (img in attached.images) {
                        append("\n- ")
                        append(img.workspaceRelativePath)
                        append(" (")
                        append(img.sniffedMimeType)
                        append(", ")
                        append(img.sizeBytes)
                        append(" bytes")
                        val label = img.displayName?.trim()?.takeIf { it.isNotEmpty() }
                        if (label != null) {
                            append(", name: ")
                            append(label)
                        }
                        append(')')
                    }
                }
            }
        val body =
            attached.text
                ?.trim()
                ?.takeIf { it.isNotEmpty() && it != attached.url?.trim() }
                .orEmpty()

        val sepBeforeBody = if (header.isNotEmpty() && body.isNotEmpty()) "\n\n" else ""
        val sepBeforeImages =
            if ((header.isNotEmpty() || body.isNotEmpty()) && imageBlock.isNotEmpty()) "\n\n" else ""
        val fixedChars = header.length + sepBeforeBody.length + sepBeforeImages.length + imageBlock.length
        val remainingForBody = (MAX_EVENT_CHARS - fixedChars).coerceAtLeast(0)
        val fittedBody =
            if (body.length <= remainingForBody) {
                body
            } else if (remainingForBody > TRUNCATION_SUFFIX.length) {
                body.take(remainingForBody - TRUNCATION_SUFFIX.length).trimEnd() + TRUNCATION_SUFFIX
            } else {
                body.take(remainingForBody)
            }

        val combined = buildString {
            if (header.isNotEmpty()) append(header)
            if (fittedBody.isNotEmpty()) {
                append(sepBeforeBody)
                append(fittedBody)
            }
            if (imageBlock.isNotEmpty()) {
                append(sepBeforeImages)
                append(imageBlock)
            }
        }
        return if (combined.length <= MAX_EVENT_CHARS) {
            combined
        } else {
            combined.take(MAX_EVENT_CHARS - TRUNCATION_SUFFIX.length).trimEnd() + TRUNCATION_SUFFIX
        }
    }

    private fun extensionForAcceptedImage(mimeType: String): String? =
        when (mimeType) {
            "image/jpeg" -> "jpg"
            "image/png" -> "png"
            "image/webp" -> "webp"
            "image/gif" -> "gif"
            else -> null
        }

    private fun copyBounded(src: File, dest: File, maxBytes: Long): Long {
        val buf = ByteArray(COPY_BUFFER_BYTES)
        var total = 0L
        return try {
            FileInputStream(src).use { input ->
                FileOutputStream(dest).use { output ->
                    while (true) {
                        val read = input.read(buf)
                        if (read < 0) break
                        total += read
                        if (total > maxBytes) {
                            return -1L
                        }
                        output.write(buf, 0, read)
                    }
                    output.fd.sync()
                }
            }
            total
        } catch (_: Throwable) {
            deleteQuietly(dest)
            -1L
        }
    }

    private fun deleteQuietly(file: File) {
        try {
            file.delete()
        } catch (_: Throwable) {
            // Best-effort cleanup of partial staged files.
        }
    }
}
