package crow.build.headless

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Label
import org.objectweb.asm.Opcodes

/** Unit tests for [PreviewScanner] bytecode scanning, filtering, and deterministic output stems. */
class PreviewScannerTest {

    @Test
    fun slugifyAndAssignOutputStemsMatchSpec() {
        assertEquals("light-phone", PreviewScanner.slugify("Light · Phone"))
        assertEquals("dark-phone", PreviewScanner.slugify("Dark · Phone"))
        assertEquals("", PreviewScanner.slugify("   ···  "))

        val singleUnnamed = preview("com.example.AppKt", "HomeCard", "")
        assertEquals(
            listOf("HomeCard"),
            PreviewScanner.assignOutputStems(listOf(singleUnnamed)).map { it.second },
        )

        val lightDark =
            listOf(
                preview("com.example.AppKt", "AppPreview", "Light · Phone"),
                preview("com.example.AppKt", "AppPreview", "Dark · Phone"),
            )
        assertEquals(
            listOf("AppPreview__light-phone", "AppPreview__dark-phone"),
            PreviewScanner.assignOutputStems(lightDark).map { it.second },
        )

        val dupUnnamed =
            listOf(
                preview("com.example.AppKt", "CardPreview", ""),
                preview("com.example.AppKt", "CardPreview", ""),
            )
        assertEquals(
            listOf("CardPreview__1", "CardPreview__2"),
            PreviewScanner.assignOutputStems(dupUnnamed).map { it.second },
        )

        val crossPackageCollision =
            listOf(
                preview("com.example.home.HomeScreenKt", "ScreenPreview", "Light"),
                preview("com.example.settings.SettingsScreenKt", "ScreenPreview", "Light"),
            )
        assertEquals(
            listOf("home.ScreenPreview__light", "settings.ScreenPreview__light"),
            PreviewScanner.assignOutputStems(crossPackageCollision).map { it.second },
        )

        val samePackageCollision =
            listOf(
                preview("com.example.home.CardAKt", "CardPreview", ""),
                preview("com.example.home.CardBKt", "CardPreview", ""),
            )
        assertEquals(
            listOf("home.CardAKt.CardPreview", "home.CardBKt.CardPreview"),
            PreviewScanner.assignOutputStems(samePackageCollision).map { it.second },
        )

        val sameLastSegmentAndClassCollision =
            listOf(
                preview("com.alpha.ui.AppKt", "CardPreview", ""),
                preview("com.beta.ui.AppKt", "CardPreview", ""),
            )
        assertEquals(
            listOf("com.alpha.ui.AppKt.CardPreview", "com.beta.ui.AppKt.CardPreview"),
            PreviewScanner.assignOutputStems(sameLastSegmentAndClassCollision).map { it.second },
        )
    }

    @Test
    fun filterMatchesFunctionQualifiedNameAndPreviewLabelCaseInsensitively() {
        val items =
            listOf(
                preview("com.example.home.HomeKt", "AppPreview", "Light · Phone"),
                preview("com.example.home.HomeKt", "AppPreview", "Dark · Phone"),
                preview("com.example.detail.DetailKt", "DetailPreview", "Tablet"),
            )
        assertEquals(3, PreviewScanner.filter(items, null).size)
        assertEquals(3, PreviewScanner.filter(items, "   ").size)
        assertEquals(1, PreviewScanner.filter(items, "dark").size)
        assertEquals(2, PreviewScanner.filter(items, "homekt.apppreview").size)
        assertEquals(1, PreviewScanner.filter(items, "detail").size)
        assertEquals(0, PreviewScanner.filter(items, "nonexistent").size)
    }

    @Test
    fun scanParsesRepeatableContainerPreviewGraphAndReportsInvalidTargets() {
        val tmp = Files.createTempDirectory("crow-preview-scan-").toFile()
        try {
            val classesDir = File(tmp, "classes").apply { mkdirs() }
            val srcFile =
                File(tmp, "src/main/kotlin/com/example/Sample.kt").apply {
                    parentFile.mkdirs()
                    writeText(
                        """
                        package com.example

                        fun ValidMulti() {}
                        fun MemberPreview() {}
                        fun NonPositiveSize() {}
                        fun BadFontScale() {}
                        """
                            .trimIndent()
                    )
                }

            val cw = ClassWriter(0)
            cw.visit(
                Opcodes.V17,
                Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL,
                "com/example/SampleKt",
                null,
                "java/lang/Object",
                null,
            )
            cw.visitSource("Sample.kt", null)

            // 1. Valid repeatable @Preview.Container + @PreviewGraph.
            val mv1 =
                cw.visitMethod(
                    Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC,
                    "ValidMulti",
                    "(Lcrow/runtime/UiScope;)V",
                    null,
                    null,
                )
            val cont = mv1.visitAnnotation("Lcrow/runtime/Preview\$Container;", true)
            val arr = cont.visitArray("value")
            arr.visitAnnotation(null, "Lcrow/runtime/Preview;").apply {
                visit("name", "Light")
                visit("widthDp", 390)
                visit("heightDp", 844)
                visit("darkTheme", false)
                visitEnd()
            }
            arr.visitAnnotation(null, "Lcrow/runtime/Preview;").apply {
                visit("name", "Dark RTL")
                visit("widthDp", 412)
                visit("heightDp", 915)
                visit("darkTheme", true)
                visit("fontScale", 1.25f)
                visit("rtl", true)
                visitEnd()
            }
            arr.visitEnd()
            cont.visitEnd()
            mv1.visitAnnotation("Lcrow/runtime/PreviewGraph;", true).apply {
                visit("graph", org.objectweb.asm.Type.getObjectType("com/example/FakeGraph"))
                visitEnd()
            }
            mv1.visitCode()
            val l1 = Label()
            mv1.visitLabel(l1)
            mv1.visitLineNumber(3, l1)
            mv1.visitInsn(Opcodes.RETURN)
            mv1.visitMaxs(0, 1)
            mv1.visitEnd()

            // 2. Non-static member method -> diagnostic.
            val mv2 =
                cw.visitMethod(
                    Opcodes.ACC_PUBLIC,
                    "MemberPreview",
                    "(Lcrow/runtime/UiScope;)V",
                    null,
                    null,
                )
            mv2.visitAnnotation("Lcrow/runtime/Preview;", true).visitEnd()
            mv2.visitCode()
            mv2.visitInsn(Opcodes.RETURN)
            mv2.visitMaxs(0, 2)
            mv2.visitEnd()

            // 3. Non-positive viewport -> diagnostic.
            val mv3 =
                cw.visitMethod(
                    Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC,
                    "NonPositiveSize",
                    "(Lcrow/runtime/UiScope;)V",
                    null,
                    null,
                )
            mv3.visitAnnotation("Lcrow/runtime/Preview;", true).apply {
                visit("widthDp", 0)
                visit("heightDp", 800)
                visitEnd()
            }
            mv3.visitCode()
            mv3.visitInsn(Opcodes.RETURN)
            mv3.visitMaxs(0, 1)
            mv3.visitEnd()

            // 4. Non-positive fontScale -> diagnostic.
            val mv4 =
                cw.visitMethod(
                    Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC,
                    "BadFontScale",
                    "(Lcrow/runtime/UiScope;)V",
                    null,
                    null,
                )
            mv4.visitAnnotation("Lcrow/runtime/Preview;", true).apply {
                visit("fontScale", 0f)
                visitEnd()
            }
            mv4.visitCode()
            mv4.visitInsn(Opcodes.RETURN)
            mv4.visitMaxs(0, 1)
            mv4.visitEnd()

            cw.visitEnd()
            File(classesDir, "com/example/SampleKt.class").apply {
                parentFile.mkdirs()
                writeBytes(cw.toByteArray())
            }

            val result = PreviewScanner.scan(classesDir, tmp, listOf(srcFile))
            assertEquals(2, result.previews.size)
            assertEquals("Light", result.previews[0].name)
            assertEquals("com.example.FakeGraph", result.previews[0].graphClassName)
            assertEquals("Dark RTL", result.previews[1].name)
            assertTrue(result.previews[1].darkTheme)
            assertTrue(result.previews[1].rtl)
            assertEquals(1.25f, result.previews[1].fontScale)

            assertEquals(3, result.diagnostics.size, "Diagnostics: ${result.diagnostics}")
            assertTrue(result.diagnostics.any { "top-level" in it.message })
            assertTrue(result.diagnostics.any { "widthDp" in it.message })
            assertTrue(result.diagnostics.any { "fontScale" in it.message })
            assertTrue(result.diagnostics.all { it.file == srcFile.absolutePath && it.line > 0 })
        } finally {
            tmp.deleteRecursively()
        }
    }

    private fun preview(className: String, fn: String, name: String): DiscoveredPreview =
        DiscoveredPreview(
            className = className,
            functionName = fn,
            name = name,
            widthDp = 390,
            heightDp = 844,
            darkTheme = false,
            fontScale = 1f,
            rtl = false,
            graphClassName = null,
            sourceFile = null,
            line = 1,
        )
}
