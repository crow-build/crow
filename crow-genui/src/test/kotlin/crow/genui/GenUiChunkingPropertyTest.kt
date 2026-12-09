package crow.genui

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * However a spec's text is split into chunks, the parser ends with the same spec and the same
 * diagnostics, including specs that hit the byte budget mid-character and specs with bad lines.
 */
class GenUiChunkingPropertyTest {
    private val catalog = GenUiStandard.catalog()

    private val words =
        listOf("Kyoto", "سلام", "東京", "😀🎉", "naïve", "\"quoted\"", "line\\nbreak", "{{/a}}")

    private fun randomSpec(random: Random): String = buildString {
        if (random.nextBoolean())
            appendLine(
                """{"v":1,"op":"meta","title":"${words.random(random)}","fallback":"${words.random(random)}"}"""
            )
        val ids = (0 until random.nextInt(1, 30)).map { "n$it" }
        appendLine(
            """{"op":"node","id":"root","type":"Column","children":[${ids.joinToString(",") { "\"$it\"" }}]}"""
        )
        repeat(random.nextInt(0, 120)) {
            val id = ids.random(random)
            when (random.nextInt(9)) {
                0 ->
                    appendLine(
                        """{"op":"node","id":"$id","type":"Text","props":{"text":"${words.random(random)}"}}"""
                    )
                1 ->
                    appendLine(
                        """{"op":"node","id":"$id","type":"Badge","props":{"label":"${words.random(random)}","variant":"outline"}}"""
                    )
                2 ->
                    appendLine(
                        """{"op":"state","path":"/s${random.nextInt(80)}","value":${random.nextInt(1000)}}"""
                    )
                3 ->
                    appendLine(
                        """{"op":"patch","id":"$id","props":{"text":"${words.random(random)}"}}"""
                    )
                4 -> appendLine("""{"op":"node","id":"$id","type":"Unknown"}""")
                5 -> appendLine("""{"op":"node","id":"$id","type":"Text","props":{"text":""")
                6 ->
                    appendLine(
                        """{"op":"state","path":"/big","value":"${words.random(random).repeat(random.nextInt(1, 400))}"}"""
                    )
                7 -> appendLine("")
                else ->
                    appendLine(
                        """{"op":"node","id":"$id","type":"Row","children":["${ids.random(random)}"],"visible":{"${'$'}truthy":"/s1"}}"""
                    )
            }
        }
        if (random.nextBoolean()) append("""{"op":"node","id":"tail","type":"Divider"}""")
    }

    private fun parseInChunks(text: String, cut: (Int) -> Int): GenUiStreamParser {
        val parser = GenUiStreamParser(catalog)
        var at = 0
        while (at < text.length) {
            val end = minOf(text.length, at + cut(text.length - at))
            parser.append(text.substring(at, end))
            at = end
        }
        parser.close()
        return parser
    }

    private fun assertSameResult(
        expected: GenUiStreamParser,
        actual: GenUiStreamParser,
        seed: Int,
    ) {
        assertEquals(expected.spec, actual.spec, "seed $seed")
        assertEquals(expected.diagnostics, actual.diagnostics, "seed $seed")
        assertEquals(expected.isTruncated, actual.isTruncated, "seed $seed")
    }

    @Test
    fun anyChunkingGivesTheSameSpec() {
        repeat(200) { seed ->
            val random = Random(seed)
            val text = randomSpec(random)
            val whole = parseInChunks(text) { it }
            assertSameResult(whole, parseInChunks(text) { 1 }, seed)
            assertSameResult(
                whole,
                parseInChunks(text) { remaining -> random.nextInt(1, minOf(remaining, 64) + 1) },
                seed,
            )
        }
    }

    @Test
    fun growingSourceGivesTheSameSpecAsOneAppend() {
        repeat(100) { seed ->
            val random = Random(seed)
            val text = randomSpec(random)
            val whole = parseInChunks(text) { it }
            val parser = GenUiStreamParser(catalog)
            var end = 0
            while (end < text.length) {
                end = minOf(text.length, end + random.nextInt(1, 40))
                parser.setSource(text.substring(0, end), isClosed = false)
            }
            parser.setSource(text, isClosed = true)
            assertSameResult(whole, parser, seed)
        }
    }

    @Test
    fun theByteBudgetCutsAtTheSamePlaceForAnyChunking() {
        repeat(50) { seed ->
            val random = Random(seed)
            val text = buildString {
                appendLine("""{"op":"node","id":"root","type":"Column","children":["a"]}""")
                while (length < GenUiSpec.MAX_BYTES) {
                    appendLine(
                        """{"op":"state","path":"/p${random.nextInt(50)}","value":"${words.random(random)}"}"""
                    )
                }
            }
            val whole = parseInChunks(text) { it }
            assertEquals(true, whole.isTruncated, "seed $seed")
            assertSameResult(
                whole,
                parseInChunks(text) { remaining -> random.nextInt(1, minOf(remaining, 97) + 1) },
                seed,
            )
        }
    }
}
