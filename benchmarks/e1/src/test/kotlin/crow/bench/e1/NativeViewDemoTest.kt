package crow.bench.e1

import android.webkit.WebView
import android.widget.EditText
import crow.ui.test.headless
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Opens the NativeView demo headlessly: both platform views mount as children of the host, the
 * dialog opens above them and closes again (AGENTS.md: every demo is opened by a test, including
 * what it opens).
 */
@RunWith(RobolectricTestRunner::class)
class NativeViewDemoTest {
    @Test
    fun mountsTheNativeViewsAndOpensTheDialogAboveThem() {
        headless(widthDp = 411, heightDp = 891, density = 2.625f) {
                NativeViewDemoScreen(onBack = {})
            }
            .use { app ->
                app.settle()
                val children = (0 until app.host.childCount).map { app.host.getChildAt(it) }
                assertEquals(1, children.count { it is EditText }, "children: $children")
                assertEquals(1, children.count { it is WebView }, "children: $children")
                assertNotNull(app.findOrNull("NativeView Interop"), app.dump())

                app.tap("Open dialog above views")
                app.settle()
                assertNotNull(app.findOrNull("Dialog above NativeView"), app.dump())

                app.tap("Close")
                app.settle()
                assertNull(app.findOrNull("Dialog above NativeView"), app.dump())
            }
    }
}
