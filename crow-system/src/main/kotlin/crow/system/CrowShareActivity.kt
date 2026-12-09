package crow.system

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.provider.OpenableColumns
import android.system.Os
import crow.runtime.EXTRA_SHARE_TOKEN
import crow.ui.node.crowProcessHost
import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.util.UUID
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Translucent trampoline `Activity` declared in the app manifest only when `android.shares` is set
 * in `crow.jsonc` (`SHARE-TARGETS.md` §3, §10 decisions 1 & 6).
 *
 * Accepts `ACTION_SEND` and `ACTION_SEND_MULTIPLE`, validates and copies accepted `content://`
 * streams into `cacheDir/crow-shares/<share-id>/` on `Dispatchers.IO` before finishing (because
 * Android revokes temporary read grants when a `noHistory` trampoline finishes), stages the
 * resulting [IncomingShare] in [AndroidShares], forwards only [EXTRA_SHARE_TOKEN] to the app's
 * launcher activity, and finishes quietly.
 */
internal class CrowShareActivity : Activity() {
    private val activityScope = CoroutineScope(SupervisorJob() + ioDispatcherOverride)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // A recreated trampoline (a rotation or a process death while copying) processes the share
        // again: the destroyed instance drops its copy, and the activity record keeps the sender's
        // read grant. It is never relaunched from Recents (noHistory, excludeFromRecents), but a
        // history launch carries no live grant, so skip one.
        val incoming = intent
        val action = incoming?.action
        val fromHistory =
            ((incoming?.flags ?: 0) and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0
        if (fromHistory || (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE)) {
            finishQuietly()
            return
        }
        val processHost = crowProcessHost
        val androidShares = processHost?.shares as? AndroidShares
        if (androidShares == null) {
            SystemLog.warn(
                TAG,
                "CrowShareActivity requires a CrowApplication host; dropping incoming share.",
            )
            finishQuietly()
            return
        }

        val isMultiple = action == Intent.ACTION_SEND_MULTIPLE
        val rawMimeType = incoming.type?.takeIf { it.isNotBlank() } ?: "*/*"
        val rawText = incoming.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
        val rawSubject =
            incoming.getCharSequenceExtra(Intent.EXTRA_SUBJECT)?.toString()
                ?: incoming.getCharSequenceExtra(Intent.EXTRA_TITLE)?.toString()
        val shortcutId =
            incoming.getStringExtra(EXTRA_SHORTCUT_ID_PLATFORM)?.takeIf { it.isNotBlank() }
        val candidateUris = collectCandidateUris(incoming, isMultiple)

        // Launch copy on Dispatchers.IO while keeping this translucent trampoline alive so the
        // sender's temporary FLAG_GRANT_READ_URI_PERMISSION stays active until copy finishes.
        activityScope.launch {
            val shareId = UUID.randomUUID().toString()
            val shareDir = File(androidShares.sharesRootDir, shareId)
            try {
                val receivedAt = System.currentTimeMillis()
                val copyResult =
                    copyAcceptedStreams(
                        context = this@CrowShareActivity,
                        uris = candidateUris,
                        shareDir = shareDir,
                        fallbackMimeType = rawMimeType,
                        maxStreams = IncomingShare.MAX_STREAMS,
                        maxStreamBytes = IncomingShare.MAX_STREAM_BYTES,
                    )
                // Opportunistically sweep expired (>24h) share directories while already on IO.
                androidShares.purgeExpiredShares(nowMillis = receivedAt, excludeShareId = shareId)

                val cappedText = capShareText(rawText, IncomingShare.MAX_TEXT_LENGTH)
                val cappedSubject = capShareText(rawSubject, IncomingShare.MAX_SUBJECT_LENGTH)
                val extractedUrl = extractSingleWebUrl(cappedText.value)
                val truncated = cappedText.truncated || cappedSubject.truncated

                val share =
                    IncomingShare(
                        id = shareId,
                        mimeType = rawMimeType,
                        text = cappedText.value,
                        subject = cappedSubject.value,
                        url = extractedUrl,
                        streams = copyResult.streams,
                        shortcutId = shortcutId,
                        isMultiple = isMultiple,
                        droppedStreamCount = copyResult.droppedCount,
                        truncated = truncated,
                        receivedAtMillis = receivedAt,
                    )

                val hasPayload =
                    share.text != null ||
                        share.subject != null ||
                        share.streams.isNotEmpty() ||
                        share.droppedStreamCount > 0

                runOnUiThread {
                    if (isDestroyed || isFinishing) {
                        androidShares.deleteShareDir(shareDir)
                        return@runOnUiThread
                    }
                    if (!hasPayload) {
                        androidShares.deleteShareDir(shareDir)
                        finishQuietly()
                        return@runOnUiThread
                    }
                    val token = androidShares.stage(share)
                    val launched = launchMainWithToken(token)
                    if (!launched) {
                        // Nothing to deliver to; pop & release immediately.
                        androidShares.onTokenDelivered(token)
                        share.release()
                    }
                    finishQuietly()
                }
            } catch (t: Throwable) {
                SystemLog.warn(TAG, "Failed to process incoming share.", t)
                androidShares.deleteShareDir(shareDir)
                runOnUiThread {
                    if (!isDestroyed && !isFinishing) finishQuietly()
                }
            }
        }
    }

    override fun onDestroy() {
        activityScope.cancel()
        super.onDestroy()
    }

    private fun launchMainWithToken(token: String): Boolean {
        val launchIntent =
            packageManager.getLaunchIntentForPackage(packageName)
                ?: run {
                    SystemLog.warn(TAG, "No launch intent found for package '$packageName'.")
                    return false
                }
        launchIntent.flags =
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
        launchIntent.putExtra(EXTRA_SHARE_TOKEN, token)
        return try {
            startActivity(launchIntent)
            true
        } catch (t: Throwable) {
            SystemLog.warn(TAG, "Failed to launch main activity for incoming share.", t)
            false
        }
    }

    private fun finishQuietly() {
        finish()
        @Suppress("DEPRECATION") // No transition: translucent trampoline hands off seamlessly.
        overridePendingTransition(0, 0)
    }

    internal data class StreamCopyBatch(
        val streams: List<SharedStream>,
        val droppedCount: Int,
    )

    internal companion object {
        private const val TAG = "CrowShareActivity"
        private const val COPY_BUFFER_BYTES = 8 * 1024
        private const val SNIFF_HEADER_BYTES = 32
        private const val EXTRA_SHORTCUT_ID_PLATFORM = "android.intent.extra.shortcut.ID"

        /** Test hook allowing Robolectric tests to run copy work deterministically. */
        @Volatile
        internal var ioDispatcherOverride: CoroutineDispatcher = Dispatchers.IO

        /**
         * Test hook resolving the owning UID of an opened [FileDescriptor] via `Os.fstat`
         * (overridable in Robolectric tests to verify both own-UID rejection and foreign-UID
         * acceptance).
         */
        @Volatile
        internal var uidOfDescriptor: (FileDescriptor) -> Int? = { fd ->
            runCatching { Os.fstat(fd).st_uid }.getOrNull()
        }

        internal fun collectCandidateUris(intent: Intent, isMultiple: Boolean): List<Uri> {
            val result = LinkedHashSet<Uri>()
            if (isMultiple) {
                val list =
                    if (Build.VERSION.SDK_INT >= 33) {
                        intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
                    }
                if (list != null) {
                    for (uri in list) {
                        if (uri != null) result += uri
                    }
                }
            } else {
                val single =
                    if (Build.VERSION.SDK_INT >= 33) {
                        intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
                    }
                if (single != null) result += single
            }
            // The shared streams are EXTRA_STREAM. ClipData only mirrors them, or, on a text
            // ACTION_SEND, carries the Sharesheet's preview thumbnail (Chrome attaches a favicon),
            // which is not shared content. It is read only for an ACTION_SEND_MULTIPLE whose
            // sender left EXTRA_STREAM out.
            val clip = intent.clipData
            if (result.isEmpty() && isMultiple && clip != null) {
                for (i in 0 until clip.itemCount) {
                    clip.getItemAt(i)?.uri?.let { result += it }
                }
            }
            return result.toList()
        }

        internal fun isOwnAppAuthority(context: Context, uri: Uri): Boolean {
            // `content://10@authority/...` addresses the provider in another user; the provider
            // itself is the part after '@'.
            val authority =
                uri.authority?.substringAfterLast('@')?.takeIf { it.isNotBlank() } ?: return true
            val provider =
                if (Build.VERSION.SDK_INT >= 33) {
                    try {
                        context.packageManager.resolveContentProvider(
                            authority,
                            PackageManager.ComponentInfoFlags.of(0L),
                        )
                    } catch (_: UnsupportedOperationException) {
                        @Suppress("DEPRECATION")
                        context.packageManager.resolveContentProvider(authority, 0)
                    }
                } else {
                    @Suppress("DEPRECATION")
                    context.packageManager.resolveContentProvider(authority, 0)
                }
            return provider?.packageName == context.packageName
        }

        internal fun copyAcceptedStreams(
            context: Context,
            uris: List<Uri>,
            shareDir: File,
            fallbackMimeType: String?,
            maxStreams: Int = IncomingShare.MAX_STREAMS,
            maxStreamBytes: Long = IncomingShare.MAX_STREAM_BYTES,
        ): StreamCopyBatch {
            if (uris.isEmpty()) return StreamCopyBatch(emptyList(), 0)
            val accepted = ArrayList<SharedStream>()
            var dropped = 0
            val myUid = Process.myUid()

            for (uri in uris) {
                if (accepted.size >= maxStreams) {
                    dropped++
                    continue
                }
                if (!uri.scheme.equals("content", ignoreCase = true)) {
                    dropped++
                    continue
                }
                if (isOwnAppAuthority(context, uri)) {
                    dropped++
                    continue
                }
                val copied =
                    copySingleUri(
                        context = context,
                        uri = uri,
                        shareDir = shareDir,
                        fallbackMimeType = fallbackMimeType,
                        maxStreamBytes = maxStreamBytes,
                        myUid = myUid,
                    )
                if (copied != null) {
                    accepted += copied
                } else {
                    dropped++
                }
            }

            if (accepted.isEmpty() && shareDir.exists()) {
                try {
                    shareDir.deleteRecursively()
                } catch (_: Throwable) {
                    // Best-effort cleanup of empty share directory.
                }
            }
            return StreamCopyBatch(accepted, dropped)
        }

        private fun copySingleUri(
            context: Context,
            uri: Uri,
            shareDir: File,
            fallbackMimeType: String?,
            maxStreamBytes: Long,
            myUid: Int,
        ): SharedStream? {
            val resolver = context.contentResolver
            val afd =
                try {
                    resolver.openAssetFileDescriptor(uri, "r")
                } catch (t: Throwable) {
                    SystemLog.warn(TAG, "Refused or unreadable shared URI '$uri'.", t)
                    null
                } ?: return null

            return afd.use { descriptor ->
                val fdUid = uidOfDescriptor(descriptor.fileDescriptor)
                if (fdUid != null && fdUid == myUid) {
                    SystemLog.warn(TAG, "Rejected shared URI whose descriptor belongs to own UID.")
                    return@use null
                }

                if (!shareDir.exists() && !shareDir.mkdirs()) {
                    SystemLog.warn(TAG, "Failed to create share cache directory '${shareDir.path}'.")
                    return@use null
                }

                val tempFile = File(shareDir, "${UUID.randomUUID()}.tmp")
                val header = ByteArray(SNIFF_HEADER_BYTES)
                var headerLen = 0
                var totalBytes = 0L
                val buffer = ByteArray(COPY_BUFFER_BYTES)

                val succeeded =
                    try {
                        descriptor.createInputStream().use { input ->
                            FileOutputStream(tempFile).use { output ->
                                while (true) {
                                    val read = input.read(buffer)
                                    if (read < 0) break
                                    if (read == 0) continue
                                    totalBytes += read
                                    if (totalBytes > maxStreamBytes) {
                                        return@use false
                                    }
                                    if (headerLen < SNIFF_HEADER_BYTES) {
                                        val copyHeader = minOf(read, SNIFF_HEADER_BYTES - headerLen)
                                        System.arraycopy(buffer, 0, header, headerLen, copyHeader)
                                        headerLen += copyHeader
                                    }
                                    output.write(buffer, 0, read)
                                }
                                output.flush()
                                true
                            }
                        }
                    } catch (t: Throwable) {
                        SystemLog.warn(TAG, "Failed to copy shared stream '$uri'.", t)
                        false
                    }

                if (!succeeded) {
                    try {
                        tempFile.delete()
                    } catch (_: Throwable) {
                        // Best-effort cleanup of partial file.
                    }
                    return@use null
                }

                val sniffed = sniffMimeType(header, headerLen)
                val ext = extensionForMimeType(sniffed)
                val finalFile = File(shareDir, "${UUID.randomUUID()}.$ext")
                val targetFile = if (tempFile.renameTo(finalFile)) finalFile else tempFile
                val declaredMime =
                    runCatching { resolver.getType(uri) }.getOrNull()?.takeIf { it.isNotBlank() }
                        ?: fallbackMimeType?.takeIf { it.isNotBlank() }
                val displayName = queryDisplayName(context, uri)

                SharedStream(
                    file = targetFile,
                    sniffedMimeType = sniffed,
                    declaredMimeType = declaredMime,
                    displayName = displayName,
                    sizeBytes = totalBytes,
                )
            }
        }

        private fun queryDisplayName(context: Context, uri: Uri): String? =
            runCatching {
                    context.contentResolver
                        .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                        ?.use { cursor ->
                            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                            if (idx >= 0 && cursor.moveToFirst()) {
                                sanitizeDisplayName(cursor.getString(idx))
                            } else {
                                null
                            }
                        }
                }
                .getOrNull()
    }
}
