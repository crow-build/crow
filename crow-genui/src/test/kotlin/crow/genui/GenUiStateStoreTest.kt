package crow.genui

import crow.schema.JsonParser
import crow.schema.JsonValue
import crow.signals.derived
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GenUiStateStoreTest {
    @Test
    fun seedsNeverOverwriteThePersonsEdits() {
        val store = GenUiStateStore(mapOf("/day" to GenUiValue.Str("sat")))
        assertTrue(store.seed("/day", GenUiValue.Str("sun")))
        assertEquals(GenUiValue.Str("sun"), store.peek("/day"))
        store.set("/day", GenUiValue.Str("mon"))
        assertFalse(store.seed("/day", GenUiValue.Str("tue")))
        assertEquals(GenUiValue.Str("mon"), store.peek("/day"))
        assertTrue(store.isEdited("/day"))
    }

    @Test
    fun readsTrackOnlyThePathsTheyRead() {
        val store = GenUiStateStore(mapOf("/a" to GenUiValue.Num(1.0), "/b" to GenUiValue.Num(2.0)))
        var runs = 0
        val text =
            derived(lazy = true) {
                runs++
                store.interpolate("a is {{/a}}, unset is '{{/zzz}}', bad is {{nope}}")
            }
        assertEquals("a is 1, unset is '', bad is {{nope}}", text.value)
        store.set("/b", GenUiValue.Num(5.0))
        assertEquals("a is 1, unset is '', bad is {{nope}}", text.value)
        assertEquals(1, runs)
        store.set("/zzz", GenUiValue.Str("now set"))
        assertEquals("a is 1, unset is 'now set', bad is {{nope}}", text.value)
        store.set("/a", GenUiValue.Num(2.5))
        assertEquals("a is 2.5, unset is 'now set', bad is {{nope}}", text.value)
        assertEquals(3, runs)

        val visible =
            derived(lazy = true) { store.evaluate(GenUiExpr.Eq("/a", GenUiValue.Num(3.0))) }
        assertFalse(visible.value)
        store.set("/a", GenUiValue.Num(3.0))
        assertTrue(visible.value)
    }

    @Test
    fun tapsResolveBindsAndIncludedState() {
        val store =
            GenUiStateStore(
                mapOf(
                    "/time" to GenUiValue.Str("07:00"),
                    "/days" to GenUiValue.StrList(listOf("mon", "tue")),
                )
            )
        val args =
            JsonParser.parse(
                    """{"time":{"${'$'}bind":"/time"},"label":"Wake","nested":[{"${'$'}bind":"/days"}],"two":{"${'$'}bind":"/time","x":1}}"""
                )
                .getOrThrow() as JsonValue.Obj
        assertEquals(
            """{"time":"07:00","label":"Wake","nested":[["mon","tue"]],"two":{"${'$'}bind":"/time","x":1}}""",
            store.resolveArgs(args).toJsonString(),
        )
        assertEquals(
            "Set alarm at 07:00\ntime: 07:00\ndays: mon, tue\nmissing: ",
            store.resolveMessage(
                GenUiAction.SendMessage(
                    "Set alarm at {{/time}}",
                    listOf("/time", "/days", "/missing"),
                )
            ),
        )
    }

    @Test
    fun writesAreCapped() {
        val store = GenUiStateStore()
        assertFalse(store.set("not/a/path", GenUiValue.Num(1.0)))
        assertFalse(store.set("/big", GenUiValue.Str("x".repeat(GenUiSpec.MAX_STATE_VALUE_BYTES))))
        repeat(GenUiSpec.MAX_STATE_KEYS) {
            assertTrue(store.set("/k$it", GenUiValue.Num(it.toDouble())))
        }
        assertFalse(store.set("/one-more", GenUiValue.Num(1.0)))
        assertTrue(store.set("/k0", GenUiValue.Num(9.0)))
    }

    @Test
    fun snapshotsKeepEditsWithinTheirBudgetAndRestore() {
        val store = GenUiStateStore(mapOf("/seeded" to GenUiValue.Str("not an edit")))
        repeat(10) { store.set("/k$it", GenUiValue.Str("x".repeat(1_000))) }
        val snapshot = store.snapshot()
        assertEquals((0 until 8).map { "/k$it" }, snapshot.keys.toList())

        val restored = GenUiStateStore(mapOf("/k0" to GenUiValue.Str("seed")))
        restored.restore(snapshot + ("bad path" to GenUiValue.Null))
        assertEquals(GenUiValue.Str("x".repeat(1_000)), restored.peek("/k0"))
        assertFalse(restored.seed("/k0", GenUiValue.Str("late seed")))
        assertEquals(GenUiValue.Null, restored.peek("bad path"))
    }
}
