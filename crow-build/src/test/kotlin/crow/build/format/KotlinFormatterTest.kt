package crow.build.format

import crow.build.daemon.CrowDaemonClient
import crow.build.daemon.CrowDaemonConfig
import crow.build.daemon.CrowDaemonServer
import crow.codegen.manifest.ConfigNode
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * `crow format` (ROADMAP App-structure step 4) against the real pinned ktfmt: the jar comes from
 * the user's Crow cache, downloaded once (~71 MB) and verified by SHA-256.
 */
class KotlinFormatterTest {
    private val dir: File = Files.createTempDirectory("crow-format").toFile()

    @AfterTest
    fun cleanUp() {
        dir.deleteRecursively()
    }

    private fun file(path: String, text: String): File =
        File(dir, path).apply {
            parentFile.mkdirs()
            writeText(text)
        }

    private val formatted =
        """
        package demo

        context(scope: Scope)
        fun greet(name: String) = scope.say("Hello, ${'$'}name")

        class Scope {
            fun say(text: String) = text
        }

        """
            .trimIndent()

    @Test
    fun checkReportsWithoutWritingThenFormatWritesOnlyWhatChanged() {
        val messy =
            file(
                "src/main/kotlin/demo/Messy.kt",
                "package demo\nfun  add( a:Int,b :Int ) : Int{ return a+b }\n",
            )
        val clean = file("src/main/kotlin/demo/Clean.kt", formatted)
        val before = messy.readText()
        val files = KotlinFormatter.targets(dir, dir, emptyList(), null)
        assertEquals(listOf(clean.canonicalFile, messy.canonicalFile), files)

        val check = KotlinFormatter().format(files, check = true)
        assertEquals(
            listOf(messy.canonicalFile),
            check.changed,
            "the context parameter file parses and is already formatted",
        )
        assertEquals(emptyList(), check.failures)
        assertEquals(before, messy.readText(), "a check writes nothing")

        val cleanStamp = clean.lastModified()
        val run = KotlinFormatter().format(files, check = false)
        assertEquals(listOf(messy.canonicalFile), run.changed)
        // ktfmt keeps the source's blank lines between declarations as they were.
        assertEquals(
            "package demo\nfun add(a: Int, b: Int): Int {\n    return a + b\n}\n",
            messy.readText(),
        )
        assertEquals(cleanStamp, clean.lastModified(), "a formatted file isn't rewritten")
        assertEquals(emptyList(), KotlinFormatter().format(files, check = true).changed)
    }

    @Test
    fun aFileKtfmtCantParseIsReportedAndLeftAlone() {
        val broken = file("src/Broken.kt", "package demo\nfun broken( {\n")
        val res = KotlinFormatter().format(listOf(broken.canonicalFile), check = false)
        assertTrue(res.failures.single().contains("Broken.kt"), "${res.failures}")
        assertEquals("package demo\nfun broken( {\n", broken.readText())
    }

    @Test
    fun theDaemonChecksThenFormatsAProject() {
        // `crow format` with no paths formats a Crow project, so this one needs a manifest.
        file(
            "crow.jsonc",
            """{ "name": "demo", "package": "com.example.demo", "crow": "0.1.0", "android": """ +
                """{ "applicationId": "com.example.demo", "minSdk": 26, "compileSdk": 36, "targetSdk": 36 } }""",
        )
        file(
            "src/main/kotlin/demo/Messy.kt",
            "package demo\nfun  add( a:Int,b :Int ) : Int{ return a+b }\n",
        )
        val home = File("/tmp/crh-fmt-${System.nanoTime() % 1_000_000L}")
        CrowDaemonServer(CrowDaemonConfig(crowHome = home, forceTcp = true)).use { srv ->
            CrowDaemonClient.connect(srv.startAsync()).use { client ->
                fun format(check: Boolean): ConfigNode.ObjectNode =
                    client.callRpc(
                        "build/format",
                        mapOf(
                            "projectDir" to ConfigNode.StringNode(dir.path),
                            "check" to ConfigNode.BoolNode(check),
                        ),
                    ) as ConfigNode.ObjectNode
                fun ConfigNode.ObjectNode.exit() = (entries["exitCode"] as ConfigNode.IntNode).value
                fun ConfigNode.ObjectNode.changed() =
                    (entries["changedFiles"] as ConfigNode.ArrayNode).elements.map {
                        (it as ConfigNode.StringNode).value
                    }

                val check = format(check = true)
                assertEquals(1L, check.exit(), "a check that finds work fails, for CI")
                assertEquals(listOf("src/main/kotlin/demo/Messy.kt"), check.changed())
                val run = format(check = false)
                assertEquals(0L, run.exit())
                assertEquals(listOf("src/main/kotlin/demo/Messy.kt"), run.changed())
                assertEquals(0L, format(check = true).exit(), "formatted now")
            }
        }
        home.deleteRecursively()
    }

    @Test
    fun pathsAreFilesOrDirectoriesAndBuildOutputsAreSkipped() {
        val a = file("app/src/A.kt", "")
        file("app/build/generated/G.kt", "")
        file("app/.crow/build/H.kt", "")
        val b = file("lib/B.kts", "")
        file("lib/notes.txt", "")
        assertEquals(
            listOf(a.canonicalFile, b.canonicalFile),
            KotlinFormatter.targets(dir, dir, listOf("app", "lib/B.kts", "lib/notes.txt"), null),
        )
        assertFailsWith<IllegalArgumentException> {
            KotlinFormatter.targets(dir, dir, listOf("missing"), null)
        }
    }
}
