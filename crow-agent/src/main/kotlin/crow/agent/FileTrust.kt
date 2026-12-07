package crow.agent

import crow.schema.JsonParser
import crow.schema.JsonValue
import crow.schema.ParseResult
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/** Text read from a file together with whether it can be trusted ([FileTrust]). */
public data class TrustedText(
    /** The text. */
    val text: String,
    /** [Provenance.Trusted] only when every byte of [text] came from the person or a clean run. */
    val provenance: Provenance = Provenance.Trusted,
    /**
     * Normalized taint source labels (for example `"file:USER.md"`, `"file:memory/INDEX.md"`) that
     * made [provenance] [Provenance.Untrusted], in oldest-first order (`RAVEN-R7.md` §4).
     */
    val taintSources: List<String> = emptyList(),
) {
    /** `true` when [provenance] is [Provenance.Untrusted]. */
    val untrusted: Boolean
        get() = provenance == Provenance.Untrusted
}

/**
 * Which files under [root] hold only clean text, so a raven can read its own memory without
 * tainting its context (`RAVEN-R5C.md` §3.3).
 *
 * [record] maps each trusted file's path (relative to [root], canonical) to the sha256 of its bytes.
 * A file is trusted only when the bytes just read hash to its recorded sum, so any change made
 * outside [trust] (another process, a crash between a write and its record) makes it read as
 * untrusted: the failure is asking too often, never trusting too much. Empty and missing files'
 * content is trusted, since no bytes carry no injection; their names are another matter
 * ([nameTrusted]).
 *
 * Keep [record] outside every directory a tool can write. Every [FileTrust] over the same [record]
 * in this process shares one lock.
 */
public class FileTrust(
    /** The directory the recorded paths are relative to. */
    public val root: File,
    /** The record file. */
    private val record: File,
) {
    private val lock: Any = LOCKS.computeIfAbsent(record.canonicalPath) { Any() }

    /**
     * Reads [file] once and returns its text with its provenance, computed from those same bytes.
     * A missing file reads as empty and trusted.
     */
    public fun read(file: File): TrustedText {
        val bytes = if (file.isFile) file.readBytes() else ByteArray(0)
        val provenance = provenanceOf(file, bytes)
        val sources =
            if (provenance == Provenance.Untrusted) {
                listOfNotNull(keyOf(file)?.let { TaintSources.file(it) })
            } else {
                emptyList()
            }
        return TrustedText(bytes.toString(Charsets.UTF_8), provenance, sources)
    }

    /** Whether [bytes], read from [file], are what was recorded as trusted. */
    public fun provenanceOf(file: File, bytes: ByteArray): Provenance {
        if (bytes.isEmpty()) return Provenance.Trusted
        val key = keyOf(file) ?: return Provenance.Untrusted
        val sum = synchronized(lock) { load()[key] }
        return if (sum != null && sum == sha256(bytes)) Provenance.Trusted else Provenance.Untrusted
    }

    /**
     * Whether [file]'s *name* can be trusted: it was created or last written by the person or a
     * clean run (an empty file's content is trusted, but a tainted run may have chosen its name).
     */
    public fun nameTrusted(file: File): Boolean {
        val key = keyOf(file) ?: return false
        return synchronized(lock) { key in load() }
    }

    /** Records that [file] now holds [bytes], written by the person or a clean run. */
    public fun trust(file: File, bytes: ByteArray) {
        val key = requireNotNull(keyOf(file)) { "$file is outside ${root.path}" }
        update { it[key] = sha256(bytes) }
    }

    /** Records that [file] holds text that may have come from outside. */
    public fun distrust(file: File) {
        val key = keyOf(file) ?: return
        update { it.remove(key) }
    }

    private fun update(change: (MutableMap<String, String>) -> Unit) {
        synchronized(lock) {
            val sums = load()
            change(sums)
            val json = JsonValue.Obj(sums.mapValues { JsonValue.Str(it.value) })
            writeAtomically(record, json.toJsonString())
        }
    }

    // A record that can't be read trusts nothing (fail closed) until the next trusted write
    // replaces it.
    private fun load(): MutableMap<String, String> {
        val text = record.readTextOrEmpty()
        if (text.isBlank()) return LinkedHashMap()
        val parsed = JsonParser.parse(text)
        val fields = ((parsed as? ParseResult.Success)?.value as? JsonValue.Obj)?.fields ?: return LinkedHashMap()
        return fields.entries
            .mapNotNull { (key, value) -> (value as? JsonValue.Str)?.let { key to it.value } }
            .toMap(LinkedHashMap())
    }

    private fun keyOf(file: File): String? {
        val base = root.canonicalPath
        val path = file.canonicalPath
        if (!path.startsWith(base + File.separator)) return null
        return path.removePrefix(base + File.separator).replace(File.separatorChar, '/')
    }

    private companion object {
        val LOCKS = ConcurrentHashMap<String, Any>()

        fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
