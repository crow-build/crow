package crow.image

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.lang.ref.WeakReference
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicLong

internal fun <I : Any> platformWeakRef(value: I): WeakRef<I> {
    val ref = WeakReference(value)
    return WeakRef { ref.get() }
}

internal class PlatformLock {
    private val monitor = Any()

    fun <T> withLock(block: () -> T): T = synchronized(monitor, block)
}

private val tmpCounter = AtomicLong(0L)

internal fun platformEnsureDir(path: String): Boolean {
    val dir = File(path)
    return dir.isDirectory || dir.mkdirs()
}

internal fun platformFileExists(path: String): Boolean = File(path).isFile

internal fun platformFileSize(path: String): Long {
    val f = File(path)
    return if (f.isFile) f.length() else -1L
}

internal fun platformReadFile(path: String): ByteArray? {
    val f = File(path)
    if (!f.isFile) return null
    return try {
        f.readBytes()
    } catch (_: IOException) {
        null
    }
}

internal fun platformWriteFileAtomic(targetPath: String, bytes: ByteArray): Boolean {
    val target = File(targetPath)
    val parent = target.parentFile
    if (parent != null && !parent.isDirectory && !parent.mkdirs()) return false
    val tmp = File(parent ?: File("."), "${target.name}.${tmpCounter.incrementAndGet()}.tmp")
    return try {
        FileOutputStream(tmp).use { fos ->
            fos.write(bytes)
            fos.flush()
            fos.channel.force(true)
        }
        try {
            Files.move(
                tmp.toPath(),
                target.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: Exception) {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        true
    } catch (_: Throwable) {
        tmp.delete()
        false
    }
}

internal fun platformDeleteFile(path: String): Boolean {
    val f = File(path)
    return f.exists() && f.delete()
}

internal fun platformListFiles(dirPath: String): List<String> {
    val dir = File(dirPath)
    if (!dir.isDirectory) return emptyList()
    return dir.list()?.toList().orEmpty()
}

internal fun platformCurrentTimeMillis(): Long = System.currentTimeMillis()

internal fun platformPathJoin(dir: String, child: String): String = File(dir, child).path

/** Convenience factory constructing a crash-safe [FileDiskCache] rooted at [dir]. */
public fun FileDiskCache(dir: File, maxSize: Long): FileDiskCache =
    FileDiskCache(dir.absolutePath, maxSize)

/**
 * Built-in JVM/Android [HttpTransport] backed by [HttpURLConnection] with zero third-party
 * dependencies (IMAGE-V2.md §3.3).
 *
 * Forwards custom request headers (including `Authorization`, `If-None-Match`,
 * `If-Modified-Since`), follows redirects, and returns `304 Not Modified` responses without
 * attempting to read a body.
 */
public class JvmHttpTransport(
    private val connectTimeoutMs: Int = 15_000,
    private val readTimeoutMs: Int = 15_000,
) : HttpTransport {
    override suspend fun execute(url: String, headers: Map<String, String>): HttpResponse {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = connectTimeoutMs
            connection.readTimeout = readTimeoutMs
            connection.instanceFollowRedirects = true
            for ((name, value) in headers) {
                connection.setRequestProperty(name, value)
            }
            val code = connection.responseCode
            val responseHeaders = LinkedHashMap<String, String>()
            var idx = 0
            while (true) {
                val value = connection.getHeaderField(idx) ?: break
                val key = connection.getHeaderFieldKey(idx)
                if (key != null) {
                    val existing = responseHeaders[key]
                    responseHeaders[key] = if (existing == null) value else "$existing, $value"
                }
                idx++
            }
            val body =
                if (code in 200..299) {
                    connection.inputStream.use { it.readBytes() }
                } else {
                    ByteArray(0)
                }
            return HttpResponse(statusCode = code, headers = responseHeaders, body = body)
        } finally {
            connection.disconnect()
        }
    }
}
