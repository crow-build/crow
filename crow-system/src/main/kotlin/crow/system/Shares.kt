package crow.system

import crow.runtime.ProcessHost
import crow.runtime.ProcessKey
import crow.ui.node.androidContext
import java.io.File
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * One file item copied into app-owned cache storage from an incoming Android share (`ACTION_SEND`
 * / `ACTION_SEND_MULTIPLE`) (`SHARE-TARGETS.md` §10 decision 1).
 *
 * `CrowShareActivity` copies each accepted `content://` stream on `Dispatchers.IO` into
 * `cacheDir/crow-shares/<share-id>/` before finishing so temporary read grants cannot expire out
 * from under the app. Treat [declaredMimeType] and [displayName] as untrusted sender metadata and
 * prefer [sniffedMimeType] when checking actual file content.
 *
 * @property file App-owned cached file containing the copied stream bytes.
 * @property sniffedMimeType Best-effort MIME type sniffed from header magic bytes, or `null` if
 *   unrecognized.
 * @property declaredMimeType Sender-declared MIME type from `ContentResolver.getType` or the
 *   share intent (untrusted).
 * @property displayName Sanitized `OpenableColumns.DISPLAY_NAME` (untrusted; path separators and
 *   control characters removed), or `null` if unavailable.
 * @property sizeBytes Exact number of bytes written to [file].
 */
public data class SharedStream(
    public val file: File,
    public val sniffedMimeType: String? = null,
    public val declaredMimeType: String? = null,
    public val displayName: String? = null,
    public val sizeBytes: Long = 0L,
)

/**
 * Immutable incoming share delivered from Android's Share sheet or Direct Share
 * (`SHARE-TARGETS.md` §2, §10 decisions 1 & 4).
 *
 * Every field is untrusted external input, capped at capture time ([MAX_TEXT_LENGTH],
 * [MAX_SUBJECT_LENGTH], [MAX_STREAMS], [MAX_STREAM_BYTES]). Call [release] once the app has
 * finished using (or moved) the files in [streams]; any unreleased share files are also swept
 * automatically after [RETENTION_MILLIS] (24 hours).
 *
 * @property id Unique single-use identifier for this share delivery.
 * @property mimeType Sender-declared MIME type from `Intent.type` (untrusted).
 * @property text Shared plain text from `Intent.EXTRA_TEXT`, capped at [MAX_TEXT_LENGTH] chars, or
 *   `null`.
 * @property subject Optional subject/title from `Intent.EXTRA_SUBJECT` or `Intent.EXTRA_TITLE`,
 *   capped at [MAX_SUBJECT_LENGTH] chars.
 * @property url Standalone `http://` or `https://` URL extracted when trimmed [text] parses as a
 *   single web URL with a non-empty host (never `file://`, `javascript:`, `content:`, or custom
 *   schemes); `null` otherwise.
 * @property streams App-owned cached copies of validated `content://` streams (at most
 *   [MAX_STREAMS]).
 * @property shortcutId Direct Share shortcut id from `Intent.EXTRA_SHORTCUT_ID` (API 29+) when the
 *   user picked a conversation target in the Share sheet, or `null` for an app-level share.
 * @property isMultiple `true` when delivered via `ACTION_SEND_MULTIPLE`.
 * @property droppedStreamCount Count of streams dropped during sanitization or copy (non-`content://`,
 *   own-app authority or UID, unreadable/ungranted, over [MAX_STREAM_BYTES], or over [MAX_STREAMS]).
 * @property truncated `true` when [text] or [subject] was truncated to its safety cap.
 * @property receivedAtMillis Epoch timestamp in milliseconds when the share was received.
 */
public class IncomingShare(
    public val id: String,
    public val mimeType: String,
    public val text: String? = null,
    public val subject: String? = null,
    public val url: String? = null,
    public val streams: List<SharedStream> = emptyList(),
    public val shortcutId: String? = null,
    public val isMultiple: Boolean = false,
    public val droppedStreamCount: Int = 0,
    public val truncated: Boolean = false,
    public val receivedAtMillis: Long = 0L,
) {
    private val releaseRef = AtomicReference<(() -> Unit)?>(null)
    private val releasedFlag = AtomicBoolean(false)

    // A plain class, not a data class: a copy would share the files but not the release action.

    override fun toString(): String =
        "IncomingShare(id=$id, mimeType=$mimeType, streams=${streams.size}, " +
            "shortcutId=$shortcutId, isMultiple=$isMultiple, droppedStreamCount=$droppedStreamCount)"

    /** Whether [release] has already been called on this share instance. */
    public val isReleased: Boolean
        get() = releasedFlag.get()

    internal fun attachRelease(action: () -> Unit): IncomingShare {
        releaseRef.set(action)
        return this
    }

    /**
     * Deletes this share's cached files (if any) immediately. Safe to call more than once; calls
     * after the first are no-ops.
     */
    public fun release() {
        if (!releasedFlag.compareAndSet(false, true)) return
        releaseRef.getAndSet(null)?.invoke()
    }

    /** Safety caps and retention defaults applied to every [IncomingShare]. */
    public companion object {
        /** Maximum character length kept from `Intent.EXTRA_TEXT` (64 KiB chars). */
        public const val MAX_TEXT_LENGTH: Int = 64 * 1024

        /** Maximum character length kept from `Intent.EXTRA_SUBJECT` / `Intent.EXTRA_TITLE`. */
        public const val MAX_SUBJECT_LENGTH: Int = 512

        /** Maximum number of accepted streams copied per share (`SHARE-TARGETS.md` §10 decision 1). */
        public const val MAX_STREAMS: Int = 8

        /** Maximum bytes copied per stream (25 MiB; larger streams are aborted and dropped). */
        public const val MAX_STREAM_BYTES: Long = 25L * 1024L * 1024L

        /** Maximum sanitized character length kept for [SharedStream.displayName]. */
        public const val MAX_DISPLAY_NAME_LENGTH: Int = 128

        /** Maximum time (24 hours) cached share files stay on disk if [release] is never called. */
        public const val RETENTION_MILLIS: Long = 24L * 60L * 60L * 1000L
    }
}

/**
 * Process-scoped incoming-share controller, accessed via [ProcessHost.shares]
 * (`SHARE-TARGETS.md` §10 decision 4).
 *
 * Exposes push-only [onShare] delivery: at most one undelivered share is held until a handler
 * attaches (supporting cold launches and login/onboarding gates), then delivered once.
 */
public interface Shares {
    /**
     * Subscribes to incoming shares from cold launches and warm `onNewIntent` handoffs.
     *
     * If an undelivered share is waiting, [handler] runs synchronously on attach and clears the
     * held share so it is delivered once. Automatically unsubscribes on the current
     * [crow.signals.Owner]'s cleanup when called inside an owner.
     */
    public fun onShare(handler: (IncomingShare) -> Unit): () -> Unit
}

/**
 * [ProcessKey] attaching the [Shares] capability to a [ProcessHost].
 *
 * Tests using `TestProcessHost` can pre-install a [FakeShares] under this key before accessing
 * [ProcessHost.shares], or let [ProcessHost.shares] attach one automatically.
 */
public val SharesProcessKey: ProcessKey<Shares> = ProcessKey("crow.system.shares")

/**
 * Process-scoped [Shares] capability (`SHARE-TARGETS.md` §2, §10).
 *
 * On an Android `CrowApplication`-backed [ProcessHost], this is backed by [AndroidShares] and
 * receives single-use share tokens forwarded from `CrowShareActivity` through `CrowActivity`. On a
 * non-Android [ProcessHost] (such as `TestProcessHost`), it automatically creates a [FakeShares]
 * bound to this host.
 */
public val ProcessHost.shares: Shares
    get() =
        getOrPut(SharesProcessKey) {
            val ctx = runCatching { androidContext }.getOrNull()
            if (ctx != null) AndroidShares(this, ctx) else FakeShares(this)
        }

internal data class TruncatedText(val value: String?, val truncated: Boolean)

internal fun capShareText(raw: String?, maxLength: Int): TruncatedText {
    if (raw.isNullOrEmpty()) return TruncatedText(null, false)
    if (raw.length <= maxLength) return TruncatedText(raw, false)
    return TruncatedText(raw.substring(0, maxLength), true)
}

internal fun extractSingleWebUrl(text: String?): String? {
    val trimmed = text?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (trimmed.any { it.isWhitespace() }) return null
    val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
    val scheme = uri.scheme?.lowercase() ?: return null
    if (scheme != "http" && scheme != "https") return null
    val host = uri.host?.takeIf { it.isNotBlank() } ?: return null
    if (host.any { it.isWhitespace() }) return null
    return trimmed
}

internal fun sanitizeDisplayName(raw: String?): String? {
    if (raw.isNullOrBlank()) return null
    val cleaned =
        buildString(raw.length) {
                for (ch in raw) {
                    val code = ch.code
                    if (code < 0x20 || code == 0x7F) continue
                    if (ch == '/' || ch == '\\') {
                        append('_')
                    } else {
                        append(ch)
                    }
                }
            }
            .replace("..", "_")
            .trim()
            .take(IncomingShare.MAX_DISPLAY_NAME_LENGTH)
            .trim()
    return cleaned.takeIf { it.isNotEmpty() }
}

internal fun sniffMimeType(header: ByteArray, length: Int = header.size): String? {
    val len = minOf(length, header.size)
    if (len < 3) return null
    // PNG: 89 50 4E 47 0D 0A 1A 0A
    if (
        len >= 8 &&
            header[0] == 0x89.toByte() &&
            header[1] == 0x50.toByte() &&
            header[2] == 0x4E.toByte() &&
            header[3] == 0x47.toByte() &&
            header[4] == 0x0D.toByte() &&
            header[5] == 0x0A.toByte() &&
            header[6] == 0x1A.toByte() &&
            header[7] == 0x0A.toByte()
    ) {
        return "image/png"
    }
    // JPEG: FF D8 FF
    if (header[0] == 0xFF.toByte() && header[1] == 0xD8.toByte() && header[2] == 0xFF.toByte()) {
        return "image/jpeg"
    }
    // GIF: GIF87a / GIF89a
    if (
        len >= 6 &&
            header[0] == 'G'.code.toByte() &&
            header[1] == 'I'.code.toByte() &&
            header[2] == 'F'.code.toByte() &&
            header[3] == '8'.code.toByte() &&
            (header[4] == '7'.code.toByte() || header[4] == '9'.code.toByte()) &&
            header[5] == 'a'.code.toByte()
    ) {
        return "image/gif"
    }
    // WebP: RIFF....WEBP
    if (
        len >= 12 &&
            header[0] == 'R'.code.toByte() &&
            header[1] == 'I'.code.toByte() &&
            header[2] == 'F'.code.toByte() &&
            header[3] == 'F'.code.toByte() &&
            header[8] == 'W'.code.toByte() &&
            header[9] == 'E'.code.toByte() &&
            header[10] == 'B'.code.toByte() &&
            header[11] == 'P'.code.toByte()
    ) {
        return "image/webp"
    }
    // PDF: %PDF-
    if (
        len >= 5 &&
            header[0] == '%'.code.toByte() &&
            header[1] == 'P'.code.toByte() &&
            header[2] == 'D'.code.toByte() &&
            header[3] == 'F'.code.toByte() &&
            header[4] == '-'.code.toByte()
    ) {
        return "application/pdf"
    }
    // ISO Base Media File Format: ....ftyp<brand>
    if (
        len >= 12 &&
            header[4] == 'f'.code.toByte() &&
            header[5] == 't'.code.toByte() &&
            header[6] == 'y'.code.toByte() &&
            header[7] == 'p'.code.toByte()
    ) {
        val brand = String(header, 8, 4, Charsets.US_ASCII)
        return when (brand) {
            "heic",
            "heix",
            "hevc",
            "hevx",
            "mif1",
            "msf1" -> "image/heic"
            "avif",
            "avis" -> "image/avif"
            else -> "video/mp4"
        }
    }
    return null
}

internal fun extensionForMimeType(mimeType: String?): String =
    when (mimeType) {
        "image/png" -> "png"
        "image/jpeg" -> "jpg"
        "image/gif" -> "gif"
        "image/webp" -> "webp"
        "image/heic" -> "heic"
        "image/avif" -> "avif"
        "application/pdf" -> "pdf"
        "video/mp4" -> "mp4"
        else -> "bin"
    }
