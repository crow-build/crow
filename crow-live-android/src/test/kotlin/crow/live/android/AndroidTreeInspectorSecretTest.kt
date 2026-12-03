package crow.live.android

import android.text.InputType
import crow.runtime.PasswordTransformation
import crow.runtime.TextState
import crow.ui.node.LNode
import crow.ui.node.TextFieldNode
import crow.ui.node.TextNodeStyle
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidTreeInspectorSecretTest {

    private fun field(desc: String, configure: TextFieldNode.() -> Unit): TextFieldNode =
        TextFieldNode(TextNodeStyle(16f, 0xFF000000.toInt(), 400, 0, 0f, 0f)).apply {
            state = TextState("")
            contentDescription = desc
            configure()
        }

    @Test
    fun crowActTypeRedactsPasswordAndMaskedFields() {
        val passwordField =
            field("Pass") {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
        val maskedField = field("Token") { outputTransformation = PasswordTransformation }
        val plainField = field("Title") {}

        val root =
            LNode(LNode.BOX).apply {
                append(passwordField)
                append(maskedField)
                append(plainField)
            }

        val passRes =
            JSONObject(
                AndroidTreeInspector.performActionJson(
                    root,
                    """{"action":"type","text":"Pass","value":"top-secret-pw"}""",
                )
            )
        assertTrue(passRes.getBoolean("ok"))
        assertEquals("top-secret-pw", passwordField.state!!.text)
        assertEquals("[redacted]", passRes.getString("text"))
        assertFalse(passRes.toString().contains("top-secret-pw"))

        val secretRes =
            JSONObject(
                AndroidTreeInspector.performActionJson(
                    root,
                    """{"action":"type","text":"Token","value":"sk-secret-key"}""",
                )
            )
        assertTrue(secretRes.getBoolean("ok"))
        assertEquals("sk-secret-key", maskedField.state!!.text)
        assertEquals("[redacted]", secretRes.getString("text"))
        assertFalse(secretRes.toString().contains("sk-secret-key"))

        val plainRes =
            JSONObject(
                AndroidTreeInspector.performActionJson(
                    root,
                    """{"action":"type","text":"Title","value":"Hello world"}""",
                )
            )
        assertTrue(plainRes.getBoolean("ok"))
        assertEquals("Hello world", plainRes.getString("text"))

        // Substring oracle check: crow_act MUST NOT match password or masked field text!
        val probePass =
            JSONObject(
                AndroidTreeInspector.performActionJson(
                    root,
                    """{"action":"tap","text":"top-secret"}""",
                )
            )
        assertFalse("crow_act must not match password field text", probePass.getBoolean("ok"))

        val probeMasked =
            JSONObject(
                AndroidTreeInspector.performActionJson(
                    root,
                    """{"action":"tap","text":"sk-secret"}""",
                )
            )
        assertFalse("crow_act must not match masked field text", probeMasked.getBoolean("ok"))
    }
}
