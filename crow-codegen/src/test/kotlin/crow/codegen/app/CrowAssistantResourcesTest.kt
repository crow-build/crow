package crow.codegen.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CrowAssistantResourcesTest {

    @Test
    fun disabledEmitsZeroFiles() {
        assertEquals(emptyMap(), CrowAssistantResources.files(enabled = false))
    }

    @Test
    fun enabledEmitsVoiceInteractionXmlWithSessionAndRecognitionServices() {
        val files = CrowAssistantResources.files(enabled = true)
        assertEquals(setOf(CrowAssistantResources.FILE_PATH), files.keys)
        val xml = files.getValue(CrowAssistantResources.FILE_PATH)
        assertTrue("""<voice-interaction-service xmlns:android="http://schemas.android.com/apk/res/android"""" in xml, xml)
        assertTrue("""android:sessionService="crow.system.CrowVoiceInteractionSessionService"""" in xml, xml)
        assertTrue("""android:recognitionService="crow.system.CrowRecognitionService"""" in xml, xml)
        assertTrue("""android:supportsAssist="true"""" in xml, xml)
        assertTrue("""android:supportsLaunchVoiceAssistFromKeyguard="false"""" in xml, xml)
    }
}
