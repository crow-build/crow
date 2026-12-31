package crow.markdown

import crow.signals.flush
import crow.signals.renderEffect
import crow.signals.root
import crow.signals.signal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A state is created while UI mounts: making one must not run anyone else's effects. */
class StreamingStateCreationTest {
    @Test
    fun creatingAStateFlushesNothingAndHasItsContent() {
        root {
            val other = signal(0)
            val seen = ArrayList<Int>()
            renderEffect({ other.value }) { v, _ -> seen += v }
            other.value = 1

            val done = StreamingMarkdownState("# Title\n\nBody", finished = true)
            val open = StreamingMarkdownState("# Title\n\nBody")

            assertEquals(listOf(0), seen, "creating a state ran a waiting effect")
            assertEquals(2, done.committedBlocks.value.size)
            assertTrue(done.tailBlocks.value.isEmpty())
            assertFalse(done.isStreaming.value)
            assertEquals(1, open.committedBlocks.value.size)
            assertEquals(1, open.tailBlocks.value.size)
            assertTrue(open.isStreaming.value)
            flush()
            assertEquals(listOf(0, 1), seen)
        }
    }
}
