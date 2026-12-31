package crow.system

import android.app.Activity
import android.content.ClipData
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Opens the system share sheet with [file], so the person can send a picture, a document or an
 * export to another app. No provider to declare and no `FileProvider` paths file: the app picked
 * gets to read a copy of this one file, and nothing else of the app's.
 *
 * [name] is the file name the other app sees; [title] is a short line some share sheets show.
 * Returns `false` when [file] can't be read or nothing can receive it.
 */
public suspend fun Context.shareFile(
    file: File,
    mimeType: String,
    name: String = file.name,
    title: String? = null,
): Boolean {
    val copy = withContext(Dispatchers.IO) { SharedFiles.copyIn(this@shareFile, file, name) } ?: return false
    val uri = SharedFiles.uriOf(this, copy)
    val send =
        Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            if (title != null) putExtra(Intent.EXTRA_TITLE, title)
            // The share sheet itself reads the clip to draw its preview.
            clipData = ClipData.newRawUri(name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    val chooser =
        Intent.createChooser(send, title).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (this@shareFile !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    return runCatching { startActivity(chooser) }
        .onFailure { SystemLog.warn(TAG, "Couldn't open the share sheet", it) }
        .isSuccess
}

/** `true` when [saveImageToGallery] can work here: Android 10 or later. */
public val canSaveImageToGallery: Boolean
    get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

/**
 * Saves the picture [file] to the person's gallery as [name], in Pictures/[album], and returns
 * `true` when it's there. Asks for no permission, which Android allows from version 10 on; before
 * that it returns `false`, so show the button only when [canSaveImageToGallery].
 */
public suspend fun Context.saveImageToGallery(
    file: File,
    mimeType: String,
    name: String,
    album: String,
): Boolean =
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) false
    else
        withContext(Dispatchers.IO) {
            val images = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            var saved: Uri? = null
            runCatching {
                    val values =
                        ContentValues().apply {
                            put(MediaStore.Images.Media.DISPLAY_NAME, name)
                            put(MediaStore.Images.Media.MIME_TYPE, mimeType)
                            put(
                                MediaStore.Images.Media.RELATIVE_PATH,
                                "${Environment.DIRECTORY_PICTURES}/${SharedFiles.safeName(album)}",
                            )
                            // Hidden from the gallery until every byte is written.
                            put(MediaStore.Images.Media.IS_PENDING, 1)
                        }
                    val uri = checkNotNull(contentResolver.insert(images, values)) { "No gallery entry" }
                    saved = uri
                    checkNotNull(contentResolver.openOutputStream(uri)) { "No gallery file" }
                        .use { out -> file.inputStream().use { it.copyTo(out) } }
                    val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
                    contentResolver.update(uri, done, null, null)
                }
                .onFailure { err ->
                    SystemLog.warn(TAG, "Couldn't save to the gallery", err)
                    saved?.let { uri -> runCatching { contentResolver.delete(uri, null, null) } }
                }
                .isSuccess
        }

private const val TAG = "SharedFiles"

/** The copies [shareFile] hands out: one folder per share, cleared once they're a day old. */
internal object SharedFiles {
    private const val FOLDER = "crow-share"
    private const val KEEP_MS = 24L * 60 * 60 * 1000

    fun root(context: Context): File = File(context.cacheDir, FOLDER)

    fun authority(context: Context): String = "${context.packageName}.crow-share"

    fun copyIn(context: Context, file: File, name: String): File? {
        val root = root(context)
        val now = System.currentTimeMillis()
        // The other app may still be reading a recent one.
        root.listFiles()?.filter { now - it.lastModified() > KEEP_MS }?.forEach { it.deleteRecursively() }
        val folder = File(root, UUID.randomUUID().toString())
        return runCatching {
                folder.mkdirs()
                file.copyTo(File(folder, safeName(name)))
            }
            .onFailure {
                SystemLog.warn(TAG, "Couldn't copy the file to share", it)
                folder.deleteRecursively()
            }
            .getOrNull()
    }

    /** [name] as one plain file name: no folders, no leading dots. */
    fun safeName(name: String): String =
        name.replace(Regex("[/\\\\:*?\"<>|\\p{Cntrl}]"), "-").trim().trimStart('.').take(100).ifEmpty { "file" }

    fun uriOf(context: Context, copy: File): Uri =
        Uri.Builder()
            .scheme("content")
            .authority(authority(context))
            .appendPath(copy.parentFile?.name.orEmpty())
            .appendPath(copy.name)
            .build()

    /** The copy [uri] names, or `null`: exactly `<share>/<name>`, inside [root]. */
    fun fileOf(context: Context, uri: Uri): File? {
        val parts = uri.pathSegments
        if (parts.size != 2) return null
        val root = root(context).canonicalFile
        val file = File(File(root, parts[0]), parts[1]).canonicalFile
        return file.takeIf { it.isFile && it.parentFile?.parentFile == root }
    }
}

/** Serves the copies [shareFile] made, read-only, to the app each was shared with. */
internal class CrowShareFileProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("Shared files are read-only")
        return ParcelFileDescriptor.open(find(uri), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri): String {
        val extension = uri.lastPathSegment.orEmpty().substringAfterLast('.', "").lowercase()
        return android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
            ?: "application/octet-stream"
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        val file = runCatching { find(uri) }.getOrNull()
        val columns =
            (projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)).filter {
                it == OpenableColumns.DISPLAY_NAME || it == OpenableColumns.SIZE
            }
        val cursor = MatrixCursor(columns.toTypedArray(), 1)
        if (file != null) {
            cursor.addRow(columns.map { if (it == OpenableColumns.SIZE) file.length() else file.name })
        }
        return cursor
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        0

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    private fun find(uri: Uri): File =
        context?.let { SharedFiles.fileOf(it, uri) } ?: throw FileNotFoundException("No shared file at $uri")
}
