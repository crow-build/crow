package crow.genui

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class GenUiPromptBudgetTest {
    private val prompt = GenUiPromptBuilder.build(GenUiStandard.catalog())

    @Test
    fun theStandardSectionFitsTheBudget() {
        assertTrue(
            prompt.length <= GenUiPromptBuilder.MAX_CHARS,
            "The prompt section is ${prompt.length} characters (budget ${GenUiPromptBuilder.MAX_CHARS}):\n$prompt",
        )
    }

    @Test
    fun theSectionIsDeterministicAndListsEveryComponent() {
        assertEquals(prompt, GenUiPromptBuilder.build(GenUiStandard.catalog()))
        for (component in GenUiStandard.all) assertTrue(
            "\n${component.type}(" in prompt,
            component.type,
        )
        assertTrue(
            "Slider(bind, label, min: number, max: number, step?: number, unit?)" in prompt,
            prompt,
        )
        assertTrue(
            "Button(label, variant?: primary|secondary|outline|ghost|destructive, icon?: " in
                prompt,
            prompt,
        )
        assertTrue("KeyValueList(items: [{label, value, caption?}])" in prompt, prompt)
    }

    @Test
    fun theExampleInThePromptParsesCleanly() {
        val example = prompt.substringAfter("```crow-ui\n").substringBefore("```")
        val parser = GenUiStreamParser(GenUiStandard.catalog())
        parser.append(example)
        parser.close()
        assertEquals(emptyList(), parser.diagnostics)
        assertTrue(parser.spec.isRenderable)
        assertEquals(4, parser.spec.reachableIds().size)
    }

    @Test
    fun theEngineNeverTouchesAndroid() {
        val engine =
            listOf(
                "GenUiValue.kt",
                "GenUiExpr.kt",
                "GenUiAction.kt",
                "GenUiSpec.kt",
                "GenUiStreamParser.kt",
                "GenUiStateStore.kt",
                "GenUiCatalog.kt",
                "GenUiStandard.kt",
                "GenUiPromptBuilder.kt",
            )
        val dir = File("src/main/kotlin/crow/genui")
        for (name in engine) {
            val source = File(dir, name).readText()
            assertTrue(
                "import android." !in source && "android.os" !in source,
                "$name imports Android",
            )
        }
    }
}
