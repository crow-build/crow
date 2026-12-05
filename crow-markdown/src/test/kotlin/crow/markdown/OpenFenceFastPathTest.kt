package crow.markdown

import crow.markdown.parser.IncrementalMarkdownParser
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The open-fence fast path must be invisible: after every single append, a parser using it holds
 * exactly the same committed and tail blocks (and IDs) as one that re-parses the whole tail.
 */
class OpenFenceFastPathTest {
    private val corpus: List<String> =
        listOf(
            "```kotlin\nfun a() = 1\n\n    indented\n\tTabbed\n```\nAfter.\n",
            "Intro\n\n~~~ python extra info\nx = 1\n```\nnot a close\n~~~~\n\nNext para\n",
            "```\nshort close below is too short\n``\n````\nstill code\n```\n",
            "  ```\n   three-space line\n      deeper\n  ```\n# Heading\n",
            "````md\n```\ninner fence is content\n```\n````\ntext\n",
            "```mermaid\nflowchart TD\n  A --> B\n  B --> C\n```\n\nDone\n",
            "- item\n\n  ```\n  code in list\n  ```\n- next\n\n> ```\n> quoted code\n> ```\n",
            "```js\r\nconst a = 1;\r\nconst b = '\u0000';\r\n```\r\nemoji 🚀👨‍👩‍👧 here\n",
            "```\nnever closed 🚀\nline two\n\n\nline five",
            "```\n```\n```\nopen again\n",
            "Text before\n```\ncode\n```   \n   ```\n\n```\n\n",
            "```\n" + (1..60).joinToString("\n") { "    val v$it = f($it) // 🚀 $it" } + "\n```\n",
        )

    private fun chunks(text: String, rng: Random, max: Int): List<String> = buildList {
        var i = 0
        while (i < text.length) {
            val e = minOf(text.length, i + 1 + rng.nextInt(max))
            add(text.substring(i, e))
            i = e
        }
    }

    @Test
    fun fastPathMatchesFullReparseAfterEveryAppend() {
        val rng = Random(20261205)
        for (doc in corpus) {
            val schedules =
                listOf(doc.map { it.toString() }) + List(25) { chunks(doc, rng, if (it < 15) 4 else 40) }
            for ((s, schedule) in schedules.withIndex()) {
                for (speculative in listOf(true, false)) {
                    val fast = IncrementalMarkdownParser(speculativeStreaming = speculative)
                    val slow =
                        IncrementalMarkdownParser(speculativeStreaming = speculative).apply {
                            fenceFastPathEnabled = false
                        }
                    for ((k, chunk) in schedule.withIndex()) {
                        fast.append(chunk)
                        slow.append(chunk)
                        val where = "doc=${doc.take(24).escape()} schedule=$s step=$k speculative=$speculative"
                        assertEquals(slow.committedBlocks, fast.committedBlocks, where)
                        assertEquals(slow.tailBlocks, fast.tailBlocks, where)
                    }
                    fast.finish()
                    slow.finish()
                    assertEquals(slow.toDocument(), fast.toDocument())
                }
            }
        }
    }

    @Test
    fun aLongOpenFenceStreamsOnTheFastPathUntilItCloses() {
        val parser = IncrementalMarkdownParser()
        parser.append("Intro paragraph.\n\n```kotlin\n")
        repeat(200) { parser.append("    val v$it = f($it)\n") }
        assertTrue(parser.isOnFenceFastPath, "an open fence must stream on the fast path")
        val block = parser.tailBlocks.single().block as MarkdownBlock.CodeBlock
        assertEquals(200, block.code.lines().size)
        assertFalse(block.isClosed)

        parser.append("``")
        assertTrue(parser.isOnFenceFastPath, "a too-short partial closer keeps the fast path")
        parser.append("`")
        assertFalse(parser.isOnFenceFastPath, "a full closer (even unterminated) leaves the fast path")
        assertTrue((parser.tailBlocks.single().block as MarkdownBlock.CodeBlock).isClosed)
        parser.append("\nAfter.\n")
        assertEquals(2, parser.committedBlocks.size)
    }

    private fun String.escape(): String = replace("\n", "\\n").replace("\r", "\\r")
}
