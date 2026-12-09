package crow.genui

import kotlin.test.Test
import kotlin.test.assertEquals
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
}
