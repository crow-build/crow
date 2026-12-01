package crow.raven.data

import crow.signals.Read
import crow.store.ReactiveStore
import crow.store.StoreCodec
import crow.store.StoreCodecs
import crow.store.StoreCollection
import java.io.File

/** One generated image: where it came from and the file it lives in on the device. */
public data class MediaItem(
    public val id: String,
    public val threadId: String,
    public val messageId: String,
    public val prompt: String,
    public val model: String,
    public val width: Int,
    public val height: Int,
    public val path: String,
    public val createdAtMs: Long,
)

/**
 * Generated images across all threads, kept in the app's `crow-store` (the image bytes live in
 * files, fal's own links expire). [items] is newest first, for the Media page.
 */
public class MediaRepository(private val store: ReactiveStore) {
    private val codec =
        object : StoreCodec<MediaItem> {
            override fun encode(value: MediaItem): String =
                StoreCodecs.packFields(
                    listOf(
                        value.id,
                        value.threadId,
                        value.messageId,
                        value.prompt,
                        value.model,
                        value.width.toString(),
                        value.height.toString(),
                        value.path,
                        value.createdAtMs.toString(),
                    )
                )

            override fun decode(raw: String): MediaItem {
                val f = StoreCodecs.unpackFields(raw)
                return MediaItem(
                    id = f.getOrElse(0) { "" },
                    threadId = f.getOrElse(1) { "" },
                    messageId = f.getOrElse(2) { "" },
                    prompt = f.getOrElse(3) { "" },
                    model = f.getOrElse(4) { "" },
                    width = f.getOrElse(5) { "0" }.toIntOrNull() ?: 0,
                    height = f.getOrElse(6) { "0" }.toIntOrNull() ?: 0,
                    path = f.getOrElse(7) { "" },
                    createdAtMs = f.getOrElse(8) { "0" }.toLongOrNull() ?: 0L,
                )
            }
        }

    private val collection: StoreCollection<MediaItem> =
        store.collection("media", idOf = { it.id }, codec = codec)

    /** Every image, newest first (kept in that order on write). Tracked. */
    public val items: Read<List<MediaItem>>
        get() = collection.items

    /** The image made by reply [messageId], or `null`. */
    public fun byMessage(messageId: String): MediaItem? =
        collection.items.peek().firstOrNull { it.messageId == messageId }

    public fun add(item: MediaItem) {
        val index =
            collection.items.peek().count { it.id != item.id && it.createdAtMs > item.createdAtMs }
        collection.upsertAt(item, index)
    }

    /** Removes [id] and deletes its file. */
    public fun delete(id: String) {
        val item = collection.byId(id) ?: return
        collection.delete(id)
        File(item.path).delete()
    }

    /** Removes every image of [threadId] (when the thread is deleted) and their files. */
    public fun deleteThread(threadId: String) {
        for (item in collection.items.peek().filter { it.threadId == threadId }) delete(item.id)
    }
}

/** Where generated images are kept: their records and the folder holding the files. */
public class ImageStore(public val media: MediaRepository, public val dir: File)
