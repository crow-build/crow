package crow.runtime

import kotlin.test.Test
import kotlin.test.assertEquals

private class FakePreviewGraph

@Preview(name = "Light · Phone")
@Preview(
    name = "Dark · Tablet",
    widthDp = 1024,
    heightDp = 768,
    darkTheme = true,
    fontScale = 1.25f,
    rtl = true,
)
@PreviewGraph(FakePreviewGraph::class)
private fun samplePreviewTarget(): String = "preview-ok"

class PreviewAnnotationTest {
    @Test
    fun previewAnnotationsCompileWithRepeatableAndDefaults() {
        val defaultPreview = Preview()
        assertEquals("", defaultPreview.name)
        assertEquals(390, defaultPreview.widthDp)
        assertEquals(844, defaultPreview.heightDp)
        assertEquals(false, defaultPreview.darkTheme)
        assertEquals(1f, defaultPreview.fontScale)
        assertEquals(false, defaultPreview.rtl)

        val graph = PreviewGraph(FakePreviewGraph::class)
        assertEquals(FakePreviewGraph::class, graph.graph)
        assertEquals("preview-ok", samplePreviewTarget())
    }
}
