package crow.raven

import crow.raven.data.ConversationCodec
import crow.raven.data.MessageCodec
import crow.raven.data.flattenVersions
import crow.store.StoreCodecs
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/** Schema 1 → 2: a conversation tree becomes the one log the user last viewed (RAVEN.md R1). */
class FlattenVersionsTest {
    /** A schema-1 message record: field 10 is "p:<parent>" (or absent for pre-version records). */
    private fun msg(
        id: String,
        conv: String,
        at: Long,
        parent: String?,
        legacy: Boolean = false,
    ): String {
        val f = MutableList(13) { "" }
        f[0] = id
        f[1] = conv
        f[2] = "User"
        f[3] = "text $id"
        f[5] = "Complete"
        f[8] = at.toString()
        if (legacy) return StoreCodecs.packFields(f.take(9))
        f[10] = "p:" + parent.orEmpty()
        return StoreCodecs.packFields(f)
    }

    private fun conv(id: String, selections: Map<String, String>): String =
        StoreCodecs.packFields(
            listOf(
                id,
                "Title",
                "1",
                "2",
                "preview",
                StoreCodecs.packFields(selections.flatMap { (k, v) -> listOf(k, v) }),
            )
        )

    private fun raw(
        vararg msgs: Pair<String, String>,
        convs: Map<String, String>,
    ): MutableMap<String, String> {
        val map = HashMap<String, String>()
        for ((id, record) in msgs) map["messages/$id"] = record
        map["messages/__order__"] = StoreCodecs.packFields(msgs.map { it.first })
        for ((id, record) in convs) map["conversations/$id"] = record
        return map
    }

    private fun kept(raw: Map<String, String>): List<String> =
        raw.keys
            .filter { it.startsWith("messages/") && !it.endsWith("__order__") }
            .map { it.removePrefix("messages/") }
            .sorted()

    @Test
    fun keepsTheSelectedPathAndDropsOtherVersions() {
        // q1 → a1 | a1b (selected); a1b → q2 ; a1 → q2x (off path)
        val raw =
            raw(
                "q1" to msg("q1", "c", 10, null),
                "a1" to msg("a1", "c", 20, "q1"),
                "a1b" to msg("a1b", "c", 30, "q1"),
                "q2x" to msg("q2x", "c", 40, "a1"),
                "q2" to msg("q2", "c", 50, "a1b"),
                convs = mapOf("c" to conv("c", mapOf("q1" to "a1b"))),
            )
        flattenVersions(raw)
        assertEquals(listOf("a1b", "q1", "q2"), kept(raw))
        assertEquals(
            listOf("q1", "a1b", "q2"),
            StoreCodecs.unpackFields(raw.getValue("messages/__order__")),
        )
        assertEquals(
            5,
            StoreCodecs.unpackFields(raw.getValue("conversations/c")).size,
            "selections are dropped",
        )
        assertEquals(
            "preview",
            ConversationCodec.decode(raw.getValue("conversations/c")).lastPreview,
        )
        assertEquals("text q2", MessageCodec.decode(raw.getValue("messages/q2")).text)
    }

    @Test
    fun withoutASelectionTheNewestVersionWins() {
        val raw =
            raw(
                "q1" to msg("q1", "c", 10, null),
                "a1" to msg("a1", "c", 20, "q1"),
                "a2" to msg("a2", "c", 30, "q1"),
                convs = mapOf("c" to conv("c", emptyMap())),
            )
        flattenVersions(raw)
        assertEquals(listOf("a2", "q1"), kept(raw))
    }

    @Test
    fun preVersionRecordsAreOneChainAndAllKept() {
        val raw =
            raw(
                "q1" to msg("q1", "old", 10, null, legacy = true),
                "a1" to msg("a1", "old", 20, null, legacy = true),
                convs =
                    mapOf("old" to StoreCodecs.packFields(listOf("old", "Title", "1", "2", "p"))),
            )
        flattenVersions(raw)
        assertEquals(listOf("a1", "q1"), kept(raw))
    }

    /**
     * Random trees: what's kept is exactly one root-to-leaf chain, following every selection on it.
     */
    @Test
    fun randomTreesFlattenToOneSelectedChain() {
        repeat(300) { seed ->
            val random = Random(seed)
            val ids = ArrayList<String>()
            val parents = HashMap<String, String?>()
            val msgs = ArrayList<Pair<String, String>>()
            repeat(random.nextInt(1, 25)) { i ->
                val id = "m$i"
                val parent =
                    if (ids.isEmpty() || random.nextInt(4) == 0) null else ids.random(random)
                ids += id
                parents[id] = parent
                msgs += id to msg(id, "c", (i + 1) * 10L, parent)
            }
            val selections = HashMap<String, String>()
            for ((parent, kids) in ids.groupBy { parents[it] ?: "" }) if (random.nextBoolean())
                selections[parent] = kids.random(random)
            val raw = raw(*msgs.toTypedArray(), convs = mapOf("c" to conv("c", selections)))
            flattenVersions(raw)

            val keptIds = kept(raw).toSet()
            var key = ""
            val chain = ArrayList<String>()
            while (true) {
                val kids = ids.filter { (parents[it] ?: "") == key }
                if (kids.isEmpty()) break
                val next = selections[key]?.takeIf { it in kids } ?: kids.last()
                chain += next
                key = next
            }
            assertEquals(chain.toSet(), keptIds, "seed $seed")
            assertEquals(chain.size, keptIds.size, "seed $seed: one chain")
        }
    }

    /** The old loader chained pre-version records, then honoured parents of later ones (edits). */
    @Test
    fun aThreadStartedBeforeVersionsAndEditedLaterKeepsOnlyThePathShown() {
        // q1, a1 are pre-version (no parent field); q2 follows a1; q2b is an edit of q2 (same
        // parent a1).
        val raw =
            raw(
                "q1" to msg("q1", "c", 10, null, legacy = true),
                "a1" to msg("a1", "c", 20, null, legacy = true),
                "q2" to msg("q2", "c", 30, "a1"),
                "q2b" to msg("q2b", "c", 40, "a1"),
                convs = mapOf("c" to conv("c", mapOf("a1" to "q2"))),
            )
        flattenVersions(raw)
        assertEquals(listOf("a1", "q1", "q2"), kept(raw), "the edit q2b was not on the shown path")
    }

    @Test
    fun imagesOfDroppedRepliesAreRemovedAndTheirFilesReturned() {
        val raw =
            raw(
                "q1" to msg("q1", "c", 10, null),
                "a1" to msg("a1", "c", 20, "q1"),
                "a2" to msg("a2", "c", 30, "q1"),
                convs = mapOf("c" to conv("c", mapOf("q1" to "a2"))),
            )
        fun media(id: String, messageId: String) =
            StoreCodecs.packFields(
                listOf(id, "c", messageId, "prompt", "model", "1", "1", "/files/$id.png", "5")
            )
        raw["media/m1"] = media("m1", "a1")
        raw["media/m2"] = media("m2", "a2")
        raw["media/__order__"] = StoreCodecs.packFields(listOf("m1", "m2"))
        val files = flattenVersions(raw)
        assertEquals(listOf("/files/m1.png"), files)
        assertEquals(null, raw["media/m1"])
        assertEquals(listOf("m2"), StoreCodecs.unpackFields(raw.getValue("media/__order__")))
    }

    @Test
    fun aMalformedCycleEndsTheWalk() {
        val raw =
            raw(
                "q1" to msg("q1", "c", 10, null),
                "a1" to msg("a1", "c", 20, "a1"), // its own parent
                convs = mapOf("c" to conv("c", emptyMap())),
            )
        flattenVersions(raw) // must return
        assertEquals(listOf("q1"), kept(raw))
    }
}
