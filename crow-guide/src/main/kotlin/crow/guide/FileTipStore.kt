package crow.guide

import java.io.File
import java.io.IOException

/**
 * Crash-safe file-backed [TipStore] that writes to a sibling temporary file and atomically renames
 * it over `file` so interrupted writes never corrupt tip or tour progress.
 *
 * @param file Target file where the encoded [TipSnapshot] is stored.
 */
public class FileTipStore(private val file: File) : TipStore {
    override fun load(): TipSnapshot {
        if (!file.exists()) return TipSnapshot()
        return try {
            decodeTipSnapshot(file.readText(Charsets.UTF_8))
        } catch (_: IOException) {
            TipSnapshot()
        } catch (_: IllegalArgumentException) {
            TipSnapshot()
        }
    }

    override fun save(snapshot: TipSnapshot) {
        val parent = file.parentFile
        if (parent != null && !parent.exists()) parent.mkdirs()
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(encodeTipSnapshot(snapshot), Charsets.UTF_8)
        if (!tmp.renameTo(file)) {
            file.writeText(encodeTipSnapshot(snapshot), Charsets.UTF_8)
            tmp.delete()
        }
    }
}
