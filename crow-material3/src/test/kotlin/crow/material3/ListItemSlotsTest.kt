package crow.material3

import androidx.test.core.app.ApplicationProvider
import crow.signals.Reactivity
import crow.signals.Scheduler
import crow.signals.flush
import crow.ui.Text
import crow.ui.node.CrowView
import crow.ui.node.LNode
import crow.ui.node.TextNode
import crow.ui.setContent
import kotlin.test.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Every optional slot of a ListItem mounts (they are smart-cast `@Ui` lambdas: see
 * NullableSlotTest).
 */
@RunWith(RobolectricTestRunner::class)
class ListItemSlotsTest {
    @Test
    fun allOptionalSlotsMountAndAbsentOnesDoNot() {
        Reactivity.scheduler = Scheduler.Manual
        val host = CrowView(ApplicationProvider.getApplicationContext())
        val owner = host.setContent {
            ListItem(
                headlineContent = { Text("headline") },
                overlineContent = { Text("overline") },
                supportingContent = { Text("supporting") },
                leadingContent = { Text("leading") },
                trailingContent = { Text("trailing") },
            )
            ListItem(headlineContent = { Text("only") })
        }
        flush()
        val texts = ArrayList<String>()
        fun walk(n: LNode) {
            if (n is TextNode) texts += n.text.toString()
            for (i in 0 until n.childCount) walk(n.child(i))
        }
        walk(requireNotNull(host.root))
        assertEquals(
            listOf("leading", "overline", "headline", "supporting", "trailing", "only"),
            texts,
        )
        owner.dispose()
    }
}
