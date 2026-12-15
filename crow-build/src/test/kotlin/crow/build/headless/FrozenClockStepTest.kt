package crow.build.headless

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** With the session clock frozen, only steps that wait on time are refused (not their labels). */
class FrozenClockStepTest {
    private val manager = HeadlessSessionManager()

    @Test
    fun waitStepsWaitOnTime() {
        assertTrue(manager.containsTimeDependentStep("""{"steps":[{"action":"waitFor","text":"Saved"}]}"""))
        assertTrue(
            manager.containsTimeDependentStep(
                """{"steps":[{"action":"waitUntil","target":"Save","key":"enabled","op":"eq","value":true},{"action":"press","target":"Save"}]}"""
            )
        )
    }

    @Test
    fun aTargetOrTextNamedWaitIsNotAWait() {
        assertFalse(manager.containsTimeDependentStep("""{"steps":[{"action":"press","target":"Wait"}]}"""))
        assertFalse(
            manager.containsTimeDependentStep("""{"steps":[{"action":"type","target":"Note","value":"\"wait\""}]}""")
        )
        assertFalse(manager.containsTimeDependentStep("not json"))
    }
}
