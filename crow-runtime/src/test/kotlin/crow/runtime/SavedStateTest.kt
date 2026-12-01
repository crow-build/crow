package crow.runtime

import crow.signals.flush
import crow.signals.root
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Process death (RFC §14.2): the vault's encoding and the registry's save and restore. */
class SavedStateTest {
    private enum class Sort {
        Name,
        Date,
    }

    @Test
    fun everySavableTypeRoundTrips() {
        val value =
            mapOf(
                "b" to true,
                "i" to -7,
                "l" to Long.MAX_VALUE,
                "f" to 1.5f,
                "d" to -0.25,
                "s" to "héllo ✓",
                "n" to null,
                "list" to listOf(1, "two", listOf(3.0)),
                "set" to setOf("a", "b"),
                "bytes" to byteArrayOf(1, 2, 3),
            )
        val back = SavedCodec.decode(SavedCodec.encode(value)) as Map<*, *>
        assertEquals<Map<*, *>>(
            value.filterKeys { it != "bytes" },
            back.filterKeys { it != "bytes" },
        )
        assertContentEquals(byteArrayOf(1, 2, 3), back["bytes"] as ByteArray)
        assertEquals("Date", SavedCodec.decode(SavedCodec.encode(Sort.Date)))
    }

    @Test
    fun randomValueTreesRoundTrip() {
        val random = Random(42)
        fun tree(depth: Int): Any? =
            when (if (depth > 3) random.nextInt(7) else random.nextInt(10)) {
                0 -> null
                1 -> random.nextBoolean()
                2 -> random.nextInt()
                3 -> random.nextLong()
                4 -> random.nextDouble()
                5 -> random.nextFloat()
                6 -> String(CharArray(random.nextInt(8)) { ('a'..'z').random(random) })
                7 -> List(random.nextInt(4)) { tree(depth + 1) }
                8 -> List(random.nextInt(4)) { random.nextInt() }.toSet()
                else -> List(random.nextInt(4)) { "k$it" to tree(depth + 1) }.toMap()
            }
        repeat(500) {
            val value = tree(0)
            assertEquals(value, SavedCodec.decode(SavedCodec.encode(value)))
        }
    }

    @Test
    fun unsavableValuesFailWhenSavedWithTheirTypeNamed() {
        class Point(val x: Int)
        val error =
            assertFailsWith<IllegalArgumentException> { SavedCodec.encode(listOf(Point(1))) }
        assertTrue("Point" in error.message!!)
    }

    @Test
    fun valuesSurviveAProcessDeathAndAreClaimedByKey() {
        // First process: two screens' state under their structural keys.
        val first = SavedStateRegistry()
        var vault: Map<String, ByteArray> = emptyMap()
        root { dispose ->
            LocalSavedState(first) {
                savedKey("entry:1") {
                    val query = savedState("query", "")
                    val sort = savedState("sort", Sort.Name, enumSaver())
                    query.value = "pika"
                    sort.value = Sort.Date
                }
                savedKey("entry:2") { savedState("page", 1).value = 3 }
            }
            flush()
            vault = first.save()
            dispose()
        }
        assertEquals(setOf("entry:1/query", "entry:1/sort", "entry:2/page"), vault.keys)

        // The process died. A new one restores from the vault; screens claim their values by key.
        val second = SavedStateRegistry(vault)
        root { dispose ->
            LocalSavedState(second) {
                savedKey("entry:1") {
                    assertEquals("pika", savedState("query", "").value)
                    assertEquals(Sort.Date, savedState("sort", Sort.Name, enumSaver()).value)
                }
            }
            // entry:2 hasn't mounted yet: its value waits, and is still saved if the process dies
            // again.
            assertEquals(setOf("entry:2/page"), second.unclaimedKeys)
            assertEquals(setOf("entry:1/query", "entry:1/sort", "entry:2/page"), second.save().keys)
            dispose()
        }
    }

    @Test
    fun disposingAnOwnerDropsItsValuesAndDuplicateKeysAreAnError() {
        val registry = SavedStateRegistry()
        root { dispose ->
            LocalSavedState(registry) {
                root { disposeScreen ->
                    savedState("draft", "hello")
                    assertEquals(setOf("draft"), registry.liveKeys)
                    disposeScreen() // the screen left the back stack
                }
                assertTrue(registry.liveKeys.isEmpty())
                savedState("a", 1)
                assertFailsWith<IllegalStateException> { savedState("a", 2) }
            }
            dispose()
        }
    }

    @Test
    fun withoutAHostItIsAPlainSignal() = root { dispose ->
        val s = savedState("x", 5)
        s.value = 6
        assertEquals(6, s.value)
        dispose()
    }

    @Test
    fun enumSavedStateRestoresWithoutExplicitSaver() {
        val first = SavedStateRegistry()
        val vault = root { dispose ->
            LocalSavedState(first) {
                val direct = savedState("direct", Sort.Name)
                val lazy = savedState("lazy") { Sort.Name }
                direct.value = Sort.Date
                lazy.value = Sort.Date
            }
            val saved = first.save()
            dispose()
            saved
        }

        val second = SavedStateRegistry(vault)
        root { dispose ->
            LocalSavedState(second) {
                val direct = savedState("direct", Sort.Name)
                val lazy = savedState("lazy") { Sort.Name }
                assertEquals(Sort.Date, direct.value)
                assertEquals(Sort.Date, lazy.value)
            }
            dispose()
        }
    }
}
