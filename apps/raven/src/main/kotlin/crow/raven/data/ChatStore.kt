package crow.raven.data

import crow.store.ReactiveStore
import crow.store.StoreCodecs
import crow.store.StoreMigration
import crow.store.openFileStore
import java.io.File

/**
 * Opens Chat's store in [dir] at the current schema.
 *
 * - **1:** a conversation was a tree of message versions (edits and regenerations).
 * - **2:** one log per conversation (RAVEN.md R1). [FlattenVersions] keeps the path last viewed.
 */
public fun openChatStore(dir: File, asyncWrites: Boolean = true): ReactiveStore =
    openFileStore(
        file = File(dir, "chat.cstore"),
        schemaVersion = SCHEMA,
        migrations = listOf(FlattenVersions),
        asyncWrites = asyncWrites,
    )

internal const val SCHEMA: Int = 2

/**
 * Schema 1 → 2: each conversation keeps the messages the old app showed, its visible path, and the
 * rest are deleted with their images ([flattenVersions] returns the image files to delete).
 */
internal val FlattenVersions: StoreMigration =
    StoreMigration(fromVersion = 1, toVersion = 2) { raw ->
        for (path in flattenVersions(raw)) File(path).delete()
    }

/**
 * Rewrites [raw] (the store's records) to schema 2 and returns the image files of dropped messages.
 * It reproduces the old app exactly:
 * - messages in time order, ties in stored order;
 * - a record from before versions existed (no parent field) follows the message before it, as the
 *   old loader chained them, including in threads that were edited later;
 * - from the first turn, the selected child at each step, else the newest.
 */
internal fun flattenVersions(raw: MutableMap<String, String>): List<String> {
    val convPrefix = "${ConversationRepository.CONVERSATIONS}/"
    val msgPrefix = "${ConversationRepository.MESSAGES}/"
    val msgOrder = "${msgPrefix}__order__"
    val mediaPrefix = "media/"
    val mediaOrder = "${mediaPrefix}__order__"

    class Msg(
        val id: String,
        val conv: String,
        val created: Long,
        val parent: String?,
        val legacy: Boolean,
        val order: Int,
    )

    val orderIndex =
        raw[msgOrder]
            ?.let { StoreCodecs.unpackFields(it) }
            .orEmpty()
            .withIndex()
            .associate { (i, id) -> id to i }
    val byConv = HashMap<String, MutableList<Msg>>()
    for ((key, value) in raw) {
        if (!key.startsWith(msgPrefix) || key == msgOrder) continue
        val f = StoreCodecs.unpackFields(value)
        val id = f.getOrElse(0) { "" }
        val parentField = f.getOrNull(10)
        val msg =
            Msg(
                id = id,
                conv = f.getOrElse(1) { "" },
                created = f.getOrElse(8) { "0" }.toLongOrNull() ?: 0L,
                parent = parentField?.removePrefix("p:")?.ifEmpty { null },
                legacy = parentField == null,
                order = orderIndex[id] ?: Int.MAX_VALUE,
            )
        byConv.getOrPut(msg.conv) { ArrayList() } += msg
    }

    val dropped = HashSet<String>()
    for ((convId, msgs) in byConv) {
        val selections =
            raw["$convPrefix$convId"]
                ?.let { StoreCodecs.unpackFields(it).getOrNull(5) }
                ?.let { packed ->
                    StoreCodecs.unpackFields(packed)
                        .chunked(2)
                        .filter { it.size == 2 }
                        .associate { it[0] to it[1] }
                }
                .orEmpty()
        val sorted = msgs.sortedWith(compareBy<Msg>({ it.created }, { it.order }))
        val children = LinkedHashMap<String, MutableList<String>>()
        var previous: String? = null
        for (m in sorted) {
            val parent = if (m.legacy) previous else m.parent
            children.getOrPut(parent ?: "") { ArrayList() } += m.id
            previous = m.id
        }
        val kept = HashSet<String>()
        var key = ""
        while (true) {
            val kids = children[key].orEmpty()
            if (kids.isEmpty()) break
            val chosen = kids.firstOrNull { it == selections[key] } ?: kids.last()
            if (!kept.add(chosen)) break // a malformed cycle ends the walk
            key = chosen
        }
        for (m in msgs) if (m.id !in kept) dropped += m.id
    }

    for (id in dropped) raw.remove("$msgPrefix$id")
    raw[msgOrder]?.let { order ->
        raw[msgOrder] =
            StoreCodecs.packFields(StoreCodecs.unpackFields(order).filter { it !in dropped })
    }

    // Images made by dropped replies go too: they'd show on the Media page, opening a missing
    // message.
    val droppedMedia = HashSet<String>()
    val files = ArrayList<String>()
    for (key in raw.keys.filter { it.startsWith(mediaPrefix) && it != mediaOrder }) {
        val f = StoreCodecs.unpackFields(raw.getValue(key))
        if (f.getOrNull(2) in dropped) {
            droppedMedia += f.getOrElse(0) { "" }
            f.getOrNull(7)?.takeIf { it.isNotEmpty() }?.let(files::add)
            raw.remove(key)
        }
    }
    raw[mediaOrder]?.let { order ->
        raw[mediaOrder] =
            StoreCodecs.packFields(StoreCodecs.unpackFields(order).filter { it !in droppedMedia })
    }

    // Conversation records drop their sixth field (the selections).
    for (key in raw.keys.filter { it.startsWith(convPrefix) && !it.endsWith("/__order__") }) {
        val f = StoreCodecs.unpackFields(raw.getValue(key))
        if (f.size > 5) raw[key] = StoreCodecs.packFields(f.take(5))
    }
    return files
}
