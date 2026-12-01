package crow.store

import crow.signals.effect
import crow.signals.flush
import crow.signals.root
import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Unit and property tests for [StoreCollection.upsertAt]: incremental WAL writes (never rewriting
 * untouched documents), fine-grained observer and index isolation, bounds checks, transaction
 * rollback, and randomized insert/move/remove parity against a plain list model across reopen and
 * WAL crash recovery.
 */
class StoreCollectionOrderTest {

    private data class Item(val id: String, val tag: String, val rev: Int)

    private val itemCodec =
        object : StoreCodec<Item> {
            override fun encode(value: Item): String =
                StoreCodecs.packFields(listOf(value.id, value.tag, value.rev.toString()))

            override fun decode(raw: String): Item {
                val f = StoreCodecs.unpackFields(raw)
                return Item(f[0], f[1], f[2].toInt())
            }
        }

    /** Backend spy that records the exact keys written in every batch. */
    private class RecordingBackend : StoreBackend {
        private val inner = InMemoryStoreBackend()
        val recordedPutKeySets = mutableListOf<Set<String>>()

        override fun readAll(): Map<String, String> = inner.readAll()

        override fun writeBatch(puts: Map<String, String>, removes: Set<String>) {
            if (puts.isNotEmpty() || removes.isNotEmpty()) {
                recordedPutKeySets += puts.keys.toSet()
            }
            inner.writeBatch(puts, removes)
        }
    }

    @Test
    fun upsertAtWritesOnlyTouchedDocumentAndOrderKeyAndIsolatesObservers() {
        val backend = RecordingBackend()
        val store = ReactiveStore(backend)
        val col =
            store.collection(
                name = "threads",
                idOf = { it.id },
                codec = itemCodec,
                initial =
                    listOf(
                        Item("a", "work", 1),
                        Item("b", "home", 1),
                        Item("c", "work", 1),
                    ),
            )
        val byTag = col.index("byTag") { it.tag }

        val aEvents = mutableListOf<Int?>()
        val bEvents = mutableListOf<Int?>()
        val workEvents = mutableListOf<List<String>>()
        val homeEvents = mutableListOf<List<String>>()

        val dispose = root { d ->
            effect({ col.observe("a").value?.rev }) { v, _ -> aEvents += v }
            effect({ col.observe("b").value?.rev }) { v, _ -> bEvents += v }
            effect({ byTag.get("work").value.map { it.id } }) { v, _ -> workEvents += v }
            effect({ byTag.get("home").value.map { it.id } }) { v, _ -> homeEvents += v }
            d
        }
        flush()
        backend.recordedPutKeySets.clear()

        // Move "c" from index 2 to index 0 with rev=2: writes ONLY "threads/c" and
        // "threads/__order__".
        col.upsertAt(Item("c", "work", 2), 0)
        flush()
        assertEquals(listOf("c", "a", "b"), col.items.value.map { it.id })
        assertEquals(listOf(setOf("threads/c", "threads/__order__")), backend.recordedPutKeySets)
        assertEquals(listOf<Int?>(1), aEvents, "unrelated doc 'a' must not re-fire")
        assertEquals(listOf<Int?>(1), bEvents, "unrelated doc 'b' must not re-fire")
        assertEquals(
            listOf(listOf("a", "c"), listOf("c", "a")),
            workEvents,
            "affected bucket reflects new order",
        )
        assertEquals(listOf(listOf("b")), homeEvents, "unrelated index bucket must not re-fire")

        // Update "c" at its existing index 0: order did not change, so __order__ is NOT rewritten.
        backend.recordedPutKeySets.clear()
        col.upsertAt(Item("c", "work", 3), 0)
        flush()
        assertEquals(listOf(setOf("threads/c")), backend.recordedPutKeySets)
        assertEquals(listOf("c", "a", "b"), col.items.value.map { it.id })

        // Insert new "d" at index 1: writes ONLY "threads/d" and "threads/__order__".
        backend.recordedPutKeySets.clear()
        col.upsertAt(Item("d", "home", 1), 1)
        flush()
        assertEquals(listOf("c", "d", "a", "b"), col.items.value.map { it.id })
        assertEquals(listOf(setOf("threads/d", "threads/__order__")), backend.recordedPutKeySets)
        assertEquals(listOf("d", "b"), byTag.get("home").value.map { it.id })
        assertEquals(listOf<Int?>(1), aEvents)
        assertEquals(listOf<Int?>(1), bEvents)

        // Moving an existing item with index == size places it at the end.
        col.upsertAt(Item("c", "work", 4), col.items.peek().size)
        flush()
        assertEquals(listOf("d", "a", "b", "c"), col.items.value.map { it.id })
        assertEquals(listOf("a", "c"), byTag.get("work").value.map { it.id })

        dispose()

        // Reopen from backend and verify exact order and contents survive.
        val reopened =
            ReactiveStore(backend).collection("threads", idOf = { it.id }, codec = itemCodec)
        assertEquals(listOf("d", "a", "b", "c"), reopened.items.value.map { it.id })
        assertEquals(4, reopened.byId("c")?.rev)
    }

    @Test
    fun upsertAtRejectsOutOfBoundsIndicesAndRollsBackOnFailedTransaction() {
        val backend = InMemoryStoreBackend()
        val store = ReactiveStore(backend)
        val col =
            store.collection(
                "items",
                idOf = { it.id },
                codec = itemCodec,
                initial = listOf(Item("a", "t1", 1)),
            )
        val writesBefore = backend.writeCount

        assertFailsWith<IllegalArgumentException> { col.upsertAt(Item("b", "t1", 1), -1) }
        assertFailsWith<IllegalArgumentException> { col.upsertAt(Item("b", "t1", 1), 2) }
        assertEquals(writesBefore, backend.writeCount)
        assertEquals(listOf("a"), col.items.value.map { it.id })

        assertFailsWith<IllegalStateException> {
            store.transaction {
                col.upsertAt(Item("b", "t2", 1), 0)
                col.upsertAt(Item("a", "t1", 2), 0)
                throw IllegalStateException("abort")
            }
        }
        assertEquals(writesBefore, backend.writeCount, "failed transaction writes nothing")
        assertEquals(listOf(Item("a", "t1", 1)), col.items.value)
        assertNull(col.byId("b"))
    }

    @Test
    fun propertyTestRandomInsertMoveRemoveMatchesPlainListModelAndReopen() {
        val tags = listOf("red", "green", "blue")
        for (seed in listOf(1L, 42L, 1337L, 99999L)) {
            val rng = Random(seed)
            val backend = InMemoryStoreBackend()
            val store = ReactiveStore(backend)
            val col = store.collection("prop", idOf = { it.id }, codec = itemCodec)
            val byTag = col.index("byTag") { it.tag }
            val model = ArrayList<Item>()
            var nextId = 0
            var rev = 0

            repeat(200) { step ->
                val op = rng.nextInt(100)
                when {
                    // 35%: insert new item at random index 0..size
                    model.isEmpty() || op < 35 -> {
                        val item = Item("id-${nextId++}", tags[rng.nextInt(tags.size)], ++rev)
                        val idx = rng.nextInt(model.size + 1)
                        col.upsertAt(item, idx)
                        model.add(idx, item)
                    }
                    // 35%: update + move existing item to random index 0..size (including size =
                    // end)
                    op < 70 -> {
                        val existing = model[rng.nextInt(model.size)]
                        val updated = Item(existing.id, tags[rng.nextInt(tags.size)], ++rev)
                        val idx = rng.nextInt(model.size + 1)
                        col.upsertAt(updated, idx)
                        model.removeAll { it.id == updated.id }
                        model.add(idx.coerceAtMost(model.size), updated)
                    }
                    // 10%: in-place upsert (order must stay unchanged)
                    op < 80 -> {
                        val pos = rng.nextInt(model.size)
                        val existing = model[pos]
                        val updated = Item(existing.id, existing.tag, ++rev)
                        col.upsert(updated)
                        model[pos] = updated
                    }
                    // 15%: delete existing item
                    op < 95 -> {
                        val victim = model.removeAt(rng.nextInt(model.size))
                        col.delete(victim.id)
                    }
                    // 5%: rolled-back transaction mutating order must leave state untouched
                    else -> {
                        runCatching {
                            store.transaction {
                                val temp = Item("tx-$step", tags[0], ++rev)
                                col.upsertAt(temp, rng.nextInt(model.size + 1))
                                if (model.isNotEmpty()) {
                                    val moved = model[rng.nextInt(model.size)].copy(rev = ++rev)
                                    col.upsertAt(moved, 0)
                                }
                                error("rollback")
                            }
                        }
                    }
                }

                assertEquals(model, col.items.peek(), "seed=$seed step=$step list mismatch")
                for (item in model) {
                    assertEquals(
                        item,
                        col.byId(item.id),
                        "seed=$seed step=$step byId(${item.id}) mismatch",
                    )
                }
                for (tag in tags) {
                    assertEquals(
                        model.filter { it.tag == tag },
                        byTag.get(tag).peek(),
                        "seed=$seed step=$step index($tag) mismatch",
                    )
                }
            }

            // Reopen from backend and compare full order + indexes.
            val reopenedStore = ReactiveStore(backend)
            val reopenedCol = reopenedStore.collection("prop", idOf = { it.id }, codec = itemCodec)
            val reopenedIndex = reopenedCol.index("byTag") { it.tag }
            assertEquals(model, reopenedCol.items.peek(), "seed=$seed reopened list mismatch")
            for (tag in tags) {
                assertEquals(
                    model.filter { it.tag == tag },
                    reopenedIndex.get(tag).peek(),
                    "seed=$seed reopened index mismatch",
                )
            }
        }
    }

    @Test
    fun propertyTestPersistsOrderThroughFileStoreWalCompactionAndCrashRecovery() {
        val dir = Files.createTempDirectory("crow-store-order-wal").toFile()
        try {
            val file = File(dir, "ordered.cstore")
            val walFile = File(dir, "ordered.cstore.wal")
            val rng = Random(20261130L)
            // Small compaction threshold exercises both WAL replay and atomic snapshot compaction.
            val backend =
                FileStoreBackend(file = file, asyncWrites = false, compactionThreshold = 15)
            val store = ReactiveStore(backend)
            val col = store.collection("ordered", idOf = { it.id }, codec = itemCodec)
            val model = ArrayList<Item>()
            var nextId = 0
            var rev = 0

            repeat(75) {
                when (rng.nextInt(3)) {
                    0 -> {
                        val item = Item("f-${nextId++}", "t", ++rev)
                        val idx = rng.nextInt(model.size + 1)
                        col.upsertAt(item, idx)
                        model.add(idx, item)
                    }
                    1 ->
                        if (model.isNotEmpty()) {
                            val existing = model[rng.nextInt(model.size)]
                            val updated = existing.copy(rev = ++rev)
                            val idx = rng.nextInt(model.size)
                            col.upsertAt(updated, idx)
                            model.removeAll { it.id == updated.id }
                            model.add(idx, updated)
                        }
                    else ->
                        if (model.isNotEmpty()) {
                            val victim = model.removeAt(rng.nextInt(model.size))
                            col.delete(victim.id)
                        }
                }
            }
            // Add one more WAL write after last compaction, then simulate a torn tail record on
            // crash.
            val finalItem = Item("f-final", "t", ++rev)
            col.upsertAt(finalItem, 0)
            model.add(0, finalItem)
            store.close()

            assertTrue(file.isFile)
            walFile.appendText("R|deadbeef|99:truncated-crash-tail")

            val recoveredStore = openFileStore(file, asyncWrites = false)
            val recoveredCol =
                recoveredStore.collection("ordered", idOf = { it.id }, codec = itemCodec)
            assertEquals(
                model,
                recoveredCol.items.peek(),
                "order must survive WAL + compaction + torn tail crash",
            )
            recoveredStore.close()
        } finally {
            dir.deleteRecursively()
        }
    }
}
