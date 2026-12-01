package crow.live.android

import android.text.InputType
import crow.runtime.PasswordTransformation
import crow.runtime.TextState
import crow.ui.node.LNode
import crow.ui.node.TextFieldNode
import crow.ui.node.TextNodeStyle
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Agent snapshots never carry secrets: a password field's text (and its inner display text) is
 * redacted in the JSON snapshot and the text dump, and a filter can't probe it by substring.
 * TalkBack already worked this way; the dev agent read the raw text.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TreeInspectorSecretsTest {

    private fun field(secret: String, configure: TextFieldNode.() -> Unit): TextFieldNode =
        TextFieldNode(TextNodeStyle(16f, 0xFF000000.toInt(), 400, 0, 0f, 0f)).apply {
            state = TextState(secret)
            configure()
        }

    private fun tree(vararg children: LNode): LNode =
        LNode(LNode.BOX).apply { children.forEach { append(it) } }

    @Test
    fun passwordFieldsAreRedactedInTheSnapshotTheDumpAndFilters() {
        val masked = field("hunter2-masked") { outputTransformation = PasswordTransformation }
        // A password keyboard with no mask still holds a secret (TextView counts it as one).
        val typed =
            field("hunter2-typed") {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
        val plain = field("public-handle") {}
        val root = tree(masked, typed, plain)

        val json = AndroidTreeInspector.inspectTreeJson(root)
        val dump = AndroidTreeInspector.dumpTree(root)
        for (out in listOf(json, dump)) {
            assertFalse("hunter2" in out, "A password must never reach an agent snapshot:\n$out")
            assertTrue("[redacted]" in out, "A redacted field still says it holds a value:\n$out")
            assertTrue("public-handle" in out, "Ordinary fields stay readable:\n$out")
        }
        assertTrue("\"secret\":true" in json, "The snapshot marks the secret field: $json")

        val probe = AndroidTreeInspector.inspectTreeJson(root, filter = "hunter")
        assertTrue(
            "\"root\":null" in probe,
            "A filter must not match a password by substring: $probe",
        )
    }
}
