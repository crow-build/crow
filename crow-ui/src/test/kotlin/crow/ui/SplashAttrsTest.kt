package crow.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Verifies Crow's splash theme attributes declared in `crow-ui/src/main/res/values/attrs.xml`
 * (`SPLASH.md` §1).
 */
class SplashAttrsTest {
    @Test
    fun splashThemeAttributesAreDeclaredInCrowUiResources() {
        val ids =
            listOf(
                R.attr.crowSplashBackground,
                R.attr.crowSplashIcon,
                R.attr.crowSplashIconBackground,
            )
        assertTrue(ids.all { it != 0 }, "Expected non-zero R.attr IDs, got $ids")
        assertEquals(ids.size, ids.distinct().size, "Expected distinct R.attr IDs, got $ids")
    }
}
