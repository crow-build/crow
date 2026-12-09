package crow.genui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame

class GenUiStateRegistryTest {
    @Test
    fun aKeyKeepsOneCardAndItsRestoredEdits() {
        val saved = mapOf(7L to mapOf("/name" to GenUiValue.Str("Ada")))
        val registry = GenUiStateRegistry(GenUiStandard.catalog()) { key -> saved[key].orEmpty() }
        val card = registry.state(7L)
        assertSame(card, registry.state(7L))
        assertEquals(GenUiValue.Str("Ada"), card.store.peek("/name"))
        // A spec seeding the same path doesn't overwrite the person's restored answer.
        card.setSource("""{"op":"state","path":"/name","value":"seed"}""" + "\n", isClosed = true)
        assertEquals(GenUiValue.Str("Ada"), card.store.peek("/name"))
    }

    @Test
    fun editsListOnlyCardsThePersonChanged() {
        val registry = GenUiStateRegistry(GenUiStandard.catalog())
        registry.state(1L).store.set("/veg", GenUiValue.Bool(true))
        registry.state(2L)
        assertEquals(mapOf(1L to mapOf("/veg" to GenUiValue.Bool(true))), registry.edits())
    }

    @Test
    fun onEditNamesTheCardThePersonChangedButNotRestoresOrSeeds() {
        val edited = ArrayList<Long>()
        val saved = mapOf(3L to mapOf("/name" to GenUiValue.Str("Ada")))
        val registry = GenUiStateRegistry(GenUiStandard.catalog(), onEdit = { edited += it }) { saved[it].orEmpty() }
        val card = registry.state(3L)
        card.setSource("""{"op":"state","path":"/veg","value":false}""" + "\n", isClosed = true)
        assertEquals(emptyList(), edited)
        card.store.set("/veg", GenUiValue.Bool(true))
        registry.state(4L).store.set("/x", GenUiValue.Num(1.0))
        assertFalse(card.store.set("bad path", GenUiValue.Null))
        assertEquals(listOf(3L, 4L), edited)
    }
}
