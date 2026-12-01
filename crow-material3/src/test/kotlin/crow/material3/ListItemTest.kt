package crow.material3

import crow.ui.dp
import kotlin.test.Test
import kotlin.test.assertEquals

class ListItemTest {
    @Test
    fun specHeightsAndVerticalPaddingsForOneTwoAndThreeLineItems() {
        // One-line: headline only -> 56 dp, 8 dp vertical padding.
        assertEquals(56.dp, ListItemDefaults.minHeight(hasOverline = false, hasSupporting = false))
        assertEquals(
            8.dp,
            ListItemDefaults.verticalPadding(hasOverline = false, hasSupporting = false),
        )

        // Two-line: headline + supporting -> 72 dp, 8 dp vertical padding.
        assertEquals(72.dp, ListItemDefaults.minHeight(hasOverline = false, hasSupporting = true))
        assertEquals(
            8.dp,
            ListItemDefaults.verticalPadding(hasOverline = false, hasSupporting = true),
        )

        // Two-line: headline + overline -> 72 dp, 8 dp vertical padding.
        assertEquals(72.dp, ListItemDefaults.minHeight(hasOverline = true, hasSupporting = false))
        assertEquals(
            8.dp,
            ListItemDefaults.verticalPadding(hasOverline = true, hasSupporting = false),
        )

        // Three-line: headline + overline + supporting -> 88 dp, 12 dp vertical padding.
        assertEquals(88.dp, ListItemDefaults.minHeight(hasOverline = true, hasSupporting = true))
        assertEquals(
            12.dp,
            ListItemDefaults.verticalPadding(hasOverline = true, hasSupporting = true),
        )

        // Explicit three-line override (e.g. multi-line supporting text without overline).
        assertEquals(
            88.dp,
            ListItemDefaults.minHeight(hasOverline = false, hasSupporting = true, threeLine = true),
        )
        assertEquals(
            12.dp,
            ListItemDefaults.verticalPadding(
                hasOverline = false,
                hasSupporting = true,
                threeLine = true,
            ),
        )
    }
}
