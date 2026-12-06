package crow.lens.agent

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/** Lens's shape standard holds in the agent components too: corners come from `LensRadius`. */
class LensAgentShapeStandardTest {
    @Test
    fun agentSourcesUseOnlyTokenCorners() {
        val literal = Regex("""RoundedCornerShape\(\s*\d|\b999(\.\d+)?f?\.dp""")
        val hits =
            File("src/main/kotlin")
                .walk()
                .filter { it.isFile && it.extension == "kt" }
                .flatMap { f ->
                    f.readLines().withIndex().filter { literal.containsMatchIn(it.value) }.map {
                        "${f.name}:${it.index + 1}"
                    }
                }
                .toList()
        assertEquals(emptyList(), hits)
    }
}
