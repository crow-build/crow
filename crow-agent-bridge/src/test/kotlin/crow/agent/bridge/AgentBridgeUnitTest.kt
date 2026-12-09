package crow.agent.bridge

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AgentBridgeUnitTest {

    @Test
    fun textMatchFoldsLatinDiacriticsAndCase() {
        assertTrue(AgentTextMatch.matches("Région", "Region"))
        assertTrue(AgentTextMatch.matches("Café Latte", "cafe"))
        assertTrue(AgentTextMatch.matches("Weekly digest", "WEEKLY"))
        assertFalse(AgentTextMatch.matches("Notifications", "not"))
    }

    @Test
    fun textMatchFoldsArabicAndPersianScripts() {
        // Harakat stripped + Arabic yeh/kaf unified with Persian + ZWNJ ignored.
        assertTrue(AgentTextMatch.matches("تنظیمات", "تنظيمات"))
        assertTrue(AgentTextMatch.matches("كِتاب", "کتاب"))
        assertTrue(AgentTextMatch.matches("می\u200Cخواهم", "میخواهم"))
        assertTrue(AgentTextMatch.matches("أحمد", "احمد"))
    }

    @Test
    fun textMatchUsesSubstringForCjkAndThai() {
        assertTrue(AgentTextMatch.matches("アカウント設定", "設定"))
        assertTrue(AgentTextMatch.matches("การตั้งค่าบัญชี", "ตั้งค่า"))
        assertFalse(AgentTextMatch.matches("Settings", "Set"))
    }

    @Test
    fun textMatchPreservesKanaVoicedMarksAndHangulSyllables() {
        assertTrue(AgentTextMatch.matches("がっこう", "が"))
        assertFalse(AgentTextMatch.matches("がっこう", "か"))
        assertTrue(AgentTextMatch.matches("가나다", "가"))
        assertFalse(AgentTextMatch.matches("각", "가"))
    }

    @Test
    fun kindSerialNamesRoundTripAllFrozenKinds() {
        for (kind in AgentKind.entries) {
            assertEquals(kind, AgentKind.fromSerialName(kind.serialName))
        }
        assertNull(AgentKind.fromSerialName("unknownWidget"))
    }

    @Test
    fun paginationSplitsLargeListsAt100Items() {
        val items =
            List(135) { i ->
                AgentComponent(
                    ref = "c$i",
                    kind = AgentKind.Button,
                    label = "Item $i",
                    row = null,
                    section = null,
                )
            }
        val page1 = AgentSnapshotBuilder.paginate(items, from = 0)
        assertEquals(100, page1.components.size)
        assertEquals(100, page1.more)

        val page2 = AgentSnapshotBuilder.paginate(items, from = 100)
        assertEquals(35, page2.components.size)
        assertNull(page2.more)

        val pastEnd = AgentSnapshotBuilder.paginate(items, from = 200)
        assertTrue(pastEnd.components.isEmpty())
        assertNull(pastEnd.more)
    }
}
