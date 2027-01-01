package crow.lens

import crow.ui.Shape
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Lens's shape standard: every corner comes from [LensRadius] or [LensShape], so a new component
 * can't quietly bring its own radius or a `999.dp` capsule.
 */
class LensShapeStandardTest {
    @Test
    fun lensSourcesUseOnlyTokenCorners() {
        assertEquals(emptyList(), literalCorners(File("src/main/kotlin")))
    }

    @Test
    fun theCapsuleIsFullyRoundAtAnyLength() {
        // CircleShape would draw an oval on a wide bar; an oversized radius clamps to round ends.
        val capsule = LensShape.Capsule as? Shape.Rounded ?: error("${LensShape.Capsule}")
        val radii = listOf(capsule.topStart, capsule.topEnd, capsule.bottomEnd, capsule.bottomStart)
        assertTrue(radii.all { it >= 500f }, "$radii")
    }

    @Test
    fun theScanCatchesLiteralCorners() {
        val dir = createTempDirectory("lens-shape").toFile()
        try {
            File(dir, "A.kt")
                .writeText(
                    "val a = RoundedCornerShape(18.dp)\n" +
                        "val b = RoundedCornerShape(999.dp)\n" +
                        "val c = RoundedCornerShape(LensRadius.md)\n"
                )
            assertEquals(listOf("A.kt:1", "A.kt:2"), literalCorners(dir))
        } finally {
            dir.deleteRecursively()
        }
    }
}

private val LITERAL_CORNER = Regex("""RoundedCornerShape\(\s*\d|\b999(\.\d+)?f?\.dp""")

/** `file:line` for each literal corner under [root], outside `Theme.kt` where the tokens live. */
internal fun literalCorners(root: File): List<String> {
    assertTrue(root.isDirectory, "missing ${root.absolutePath}")
    return root
        .walk()
        .filter { it.isFile && it.extension == "kt" && it.name != "Theme.kt" }
        .sortedBy { it.path }
        .flatMap { file ->
            file
                .readLines()
                .withIndex()
                .filter { LITERAL_CORNER.containsMatchIn(it.value) }
                .map {
                    "${file.relativeTo(root).path}:${it.index + 1}"
                }
        }
        .toList()
}
