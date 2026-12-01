package crow.store

import crow.signals.effect
import crow.signals.flush
import crow.signals.getValue
import crow.signals.root
import crow.signals.setValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReactiveStoreTest {

    private enum class Mode {
        System,
        Light,
        Dark,
    }

    private data class Note(val id: Int, val tag: String, val title: String, val body: String)

    private val noteCodec =
        object : StoreCodec<Note> {
            override fun encode(value: Note): String =
                StoreCodecs.packFields(
                    listOf(value.id.toString(), value.tag, value.title, value.body)
                )

            override fun decode(raw: String): Note {
                val f = StoreCodecs.unpackFields(raw)
                return Note(f[0].toInt(), f[1], f[2], f[3])
            }
        }

    @Test
    fun stateSignalsTrackFineGrainedReadsAndPersistAcrossReopen() {
        val backend = InMemoryStoreBackend()
        val themeKey = StoreKeys.enum("theme", Mode.entries, Mode.System)
        val countKey = StoreKeys.int("count", 0)
        val flagKey = StoreKeys.boolean("private", false)

        val store1 = ReactiveStore(backend)
        var theme by store1.state(themeKey)
        var count by store1.state(countKey)
        var priv by store1.state(flagKey)

        val themeEvents = mutableListOf<Mode>()
        val countEvents = mutableListOf<Int>()
        val dispose = root { d ->
            effect({ theme }) { v, _ -> themeEvents += v }
            effect({ count }) { v, _ -> countEvents += v }
            d
        }
        flush()
        assertEquals(listOf(Mode.System), themeEvents)
        assertEquals(listOf(0), countEvents)

        // Writing theme notifies ONLY theme observers, not count observers.
        theme = Mode.Dark
        flush()
        assertEquals(listOf(Mode.System, Mode.Dark), themeEvents)
        assertEquals(listOf(0), countEvents)

        // Transaction coalesces multiple writes into 1 durable backend writeBatch.
        val writesBefore = backend.writeCount
        store1.transaction {
            count = 42
            priv = true
        }
        flush()
        assertEquals(writesBefore + 1, backend.writeCount)
        assertEquals(listOf(0, 42), countEvents)
        dispose()

        // Cold restart: a brand new ReactiveStore on the same backend restores everything.
        val store2 = ReactiveStore(backend)
        assertEquals(Mode.Dark, store2.get(themeKey))
        assertEquals(42, store2.get(countKey))
        assertEquals(true, store2.get(flagKey))
    }

    @Test
    fun transactionRollbackRestoresSignalsCollectionsAndStagesZeroDiskWrites() {
        val backend = InMemoryStoreBackend()
        val countKey = StoreKeys.int("count", 10)
        val store = ReactiveStore(backend)
        val notes =
            store.collection(
                "notes",
                idOf = { it.id.toString() },
                codec = noteCodec,
                initial = listOf(Note(1, "work", "Keep", "orig")),
            )
        val writesBefore = backend.writeCount

        assertFailsWith<IllegalStateException> {
            store.transaction {
                store.set(countKey, 999)
                notes.upsert(Note(1, "work", "Corrupted", "bad"))
                notes.upsert(Note(2, "home", "Temp", "bad"))
                throw IllegalStateException("boom")
            }
        }
        flush()

        assertEquals(
            writesBefore,
            backend.writeCount,
            "failed transaction must not write to backend",
        )
        assertEquals(10, store.get(countKey))
        assertEquals(listOf(1), notes.items.value.map { it.id })
        assertEquals("Keep", notes.byId("1")?.title)
        assertNull(notes.byId("2"))
    }

    @Test
    fun collectionsProvidePerDocumentSignalsAndO1SecondaryIndexes() {
        val backend = InMemoryStoreBackend()
        val seed =
            listOf(
                Note(1, "work", "First", "Line 1\nLine 2: with | pipes & colons"),
                Note(2, "home", "Second", ""),
            )
        val store1 = ReactiveStore(backend)
        val notes1 =
            store1.collection(
                "notes",
                idOf = { it.id.toString() },
                codec = noteCodec,
                initial = seed,
            )
        val byTag = notes1.index("byTag") { it.tag }

        val doc1Events = mutableListOf<String?>()
        val doc2Events = mutableListOf<String?>()
        val workBucketEvents = mutableListOf<List<Int>>()
        val homeBucketEvents = mutableListOf<List<Int>>()

        val dispose = root { d ->
            effect({ notes1.observe("1").value?.title }) { v, _ -> doc1Events += v }
            effect({ notes1.observe("2").value?.title }) { v, _ -> doc2Events += v }
            effect({ byTag.get("work").value.map { it.id } }) { v, _ -> workBucketEvents += v }
            effect({ byTag.get("home").value.map { it.id } }) { v, _ -> homeBucketEvents += v }
            d
        }
        flush()
        assertEquals(listOf<String?>("First"), doc1Events)
        assertEquals(listOf<String?>("Second"), doc2Events)
        assertEquals(listOf(listOf(1)), workBucketEvents)
        assertEquals(listOf(listOf(2)), homeBucketEvents)

        // Editing doc #1 in "work" wakes ONLY doc #1 and "work" bucket — NEVER doc #2 or "home"!
        notes1.upsert(Note(1, "work", "First Edited", "Updated body"))
        flush()
        assertEquals(listOf<String?>("First", "First Edited"), doc1Events)
        assertEquals(listOf<String?>("Second"), doc2Events, "unrelated doc observer must not fire")
        assertEquals(listOf(listOf(1), listOf(1)), workBucketEvents)
        assertEquals(listOf(listOf(2)), homeBucketEvents, "unrelated index bucket must not fire")

        // Moving doc #1 from "work" to "home" updates BOTH buckets cleanly.
        notes1.upsert(Note(1, "home", "First Moved", "Updated body"))
        flush()
        assertEquals(emptyList(), byTag.get("work").value)
        assertEquals(listOf(2, 1), byTag.get("home").value.map { it.id })
        assertEquals(2, byTag.count("home").value)

        notes1.upsert(Note(3, "work", "Newest", "Prepended"), prepend = true)
        notes1.delete("2")
        flush()
        assertEquals(listOf(3, 1), notes1.items.value.map { it.id })
        assertNull(notes1.byId("2"))
        dispose()

        // Cold restart restores exact order and edited UTF-8 payloads.
        val store2 = ReactiveStore(backend)
        val notes2 =
            store2.collection(
                "notes",
                idOf = { it.id.toString() },
                codec = noteCodec,
                initial = seed,
            )
        assertEquals(listOf(3, 1), notes2.items.value.map { it.id })
        assertEquals("First Moved", notes2.byId("1")?.title)
        assertEquals("Updated body", notes2.byId("1")?.body)
    }

    @Test
    fun schemaMigrationsUpgradeInOrderAndRejectDowngrades() {
        val backend =
            InMemoryStoreBackend(
                mapOf(
                    "__crow_store_version__" to "1",
                    "old_name" to "Alice",
                )
            )
        val m1to2 =
            StoreMigration(1, 2) { map ->
                val old = map.remove("old_name") ?: ""
                map["display_name"] = old.uppercase()
            }
        val store = ReactiveStore(backend, schemaVersion = 2, migrations = listOf(m1to2))
        assertEquals("ALICE", store.get(StoreKeys.string("display_name")))
        assertNull(backend.snapshot()["old_name"])
        assertEquals("2", backend.snapshot()["__crow_store_version__"])

        assertFailsWith<IllegalStateException> {
            ReactiveStore(backend, schemaVersion = 1)
        }
    }

    @Test
    fun packFieldsRoundTripsArbitraryStringsAndDelimiters() {
        val tricky = listOf("", ":", "|", "12:abc|def\n\r\t", "☕️ Espresso — 93°C", "0|")
        val packed = StoreCodecs.packFields(tricky)
        assertEquals(tricky, StoreCodecs.unpackFields(packed))
        assertTrue(StoreCodecs.unpackFields(StoreCodecs.packFields(emptyList())).isEmpty())
    }
}
