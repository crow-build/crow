package crow.ui.node

import android.graphics.RectF
import kotlin.math.abs
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The SVG path parser behind every vector symbol (Material's and imported sets). */
@RunWith(RobolectricTestRunner::class)
class SvgPathTest {
    private fun bounds(d: String): RectF =
        RectF().also { SvgPath.parse(d).asAndroidPath().computeBounds(it, true) }

    private fun assertBounds(expected: RectF, actual: RectF, tolerance: Float = 0.05f) {
        assertTrue(
            abs(expected.left - actual.left) <= tolerance &&
                abs(expected.top - actual.top) <= tolerance &&
                abs(expected.right - actual.right) <= tolerance &&
                abs(expected.bottom - actual.bottom) <= tolerance,
            "expected $expected, got $actual",
        )
    }

    @Test
    fun relativeCommandsDrawWhatTheirAbsoluteFormsDraw() {
        assertBounds(bounds("M2,2L22,2L22,22L2,22Z"), bounds("m2 2h20v20h-20z"))
    }

    @Test
    fun arcsBecomeCurvesThatStayOnTheEllipse() {
        // A circle of radius 10 from two half arcs, as importers write `<circle>`.
        assertBounds(
            RectF(2f, 2f, 22f, 22f),
            bounds("M2,12A10,10 0 1,0 22,12A10,10 0 1,0 2,12Z"),
            0.15f,
        )
        // An ellipse rotated a quarter turn swaps its extents.
        assertBounds(
            RectF(7f, 2f, 17f, 22f),
            bounds("M12,2A10,5 90 1,1 12,22A10,5 90 1,1 12,2Z"),
            0.25f,
        )
    }

    @Test
    fun compactNumbersAndFlagsParseAsSvgWritesThem() {
        // ".5.5" is two numbers; "-1e1" an exponent; arc flags without separators.
        assertBounds(RectF(0.5f, -10f, 10f, 0.5f), bounds("M.5.5L10-1e1"))
        assertBounds(RectF(0f, -5f, 10f, 0f), bounds("M0,0a5,5 0 1110,0"), 0.15f)
    }

    @Test
    fun smoothCurvesReflectTheLastControlPoint() {
        // A wave made of a cubic and its smooth mirror is symmetric about its middle.
        val b = bounds("M0,10C5,0 15,0 20,10S35,20 40,10")
        assertTrue(abs((b.top - 10f) + (b.bottom - 10f)) < 0.01f, "symmetric: $b")
        val q = bounds("M0,10Q10,0 20,10T40,10")
        assertTrue(abs((q.top - 10f) + (q.bottom - 10f)) < 0.01f, "symmetric: $q")
    }

    @Test
    fun malformedDataIsReportedNotDrawnWrong() {
        assertFailsWith<IllegalArgumentException> { SvgPath.parse("L1,1") }
        assertFailsWith<IllegalArgumentException> { SvgPath.parse("M0,0A5,5 0 2,0 10,0") }
    }
}
