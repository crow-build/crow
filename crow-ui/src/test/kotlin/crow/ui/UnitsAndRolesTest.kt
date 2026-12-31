package crow.ui

import crow.ui.node.LNode
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test

/** Paper cuts from the first real apps: `1.5.dp` / `1.6.sp` literals, and roles by name. */
class UnitsAndRolesTest {
    @Test
    fun doubleLiteralsConvertLikeFloatOnes() {
        assertEquals(1.5f.dp, 1.5.dp)
        assertEquals(1.6f.sp, 1.6.sp)
        assertEquals(Dp(0.1f), 0.1.dp) // rounded to the nearest Float, as Compose does
    }

    @Test
    fun eachRoleIsTheNodeRoleTalkBackAnnounces() {
        assertEquals(
            listOf(
                LNode.ROLE_NONE,
                LNode.ROLE_BUTTON,
                LNode.ROLE_CHECKBOX,
                LNode.ROLE_SWITCH,
                LNode.ROLE_RADIO,
                LNode.ROLE_TAB,
                LNode.ROLE_RADIO_GROUP,
                LNode.ROLE_PROGRESS,
                LNode.ROLE_SLIDER,
                LNode.ROLE_LINK,
                LNode.ROLE_TAB_LIST,
            ),
            listOf(
                Role.None,
                Role.Button,
                Role.Checkbox,
                Role.Switch,
                Role.RadioButton,
                Role.Tab,
                Role.RadioGroup,
                Role.ProgressIndicator,
                Role.Slider,
                Role.Link,
                Role.TabList,
            ),
        )
    }

    @Test
    fun lengthsAddScaleAndCompare() {
        assertEquals(58.dp, 16.dp + 30.dp + 12.dp)
        assertEquals(4.dp, 16.dp - 12.dp)
        assertEquals((-8).dp, -(8.dp))
        assertEquals(24.dp, 16.dp * 1.5f)
        assertEquals(32.dp, 16.dp * 2)
        assertEquals(4.dp, 10.dp / 2.5f)
        assertEquals(5.dp, 10.dp / 2)
        assertEquals(2.5f, 10.dp / 4.dp)
        assertTrue(8.dp < 16.dp)
        assertEquals(16.dp, maxOf(8.dp, 16.dp))
        assertEquals(600.dp, 1000.dp.coerceAtMost(600.dp))
        assertTrue((Dp.Unspecified + 8.dp).value.isNaN(), "arithmetic keeps an unspecified length")
    }
}
