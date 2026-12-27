package crow.ui.node

import android.app.ActivityManager
import android.app.ActivityManager.RunningAppProcessInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Process
import crow.signals.Reactivity
import crow.signals.Scheduler
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RenderWarmupTest {
    private lateinit var before: Scheduler

    @BeforeTest
    fun reset() {
        before = Reactivity.scheduler
        RenderWarmup.started.set(false)
        RenderWarmup.appIsDrawing = false
    }

    @AfterTest
    fun restore() {
        Reactivity.scheduler = before
    }

    private fun processImportance(importance: Int) {
        val manager = RuntimeEnvironment.getApplication().getSystemService(ActivityManager::class.java)
        val me = RunningAppProcessInfo("crow", Process.myPid(), emptyArray())
        me.importance = importance
        shadowOf(manager).setProcesses(listOf(me))
    }

    @Test
    fun aProcessStartedToShowUiWarmsUpAsSoonAsCrowIsInstalled() {
        processImportance(RunningAppProcessInfo.IMPORTANCE_FOREGROUND)
        AndroidScheduler.install()
        assertTrue(RenderWarmup.started.get())
    }

    @Test
    fun aProcessStartedForBackgroundWorkDoesNot() {
        processImportance(RunningAppProcessInfo.IMPORTANCE_SERVICE)
        AndroidScheduler.install()
        assertFalse(RenderWarmup.started.get())
    }

    @Test
    @Config(sdk = [28])
    fun androidVersionsWithoutHardwareRendererAreSkipped() {
        processImportance(RunningAppProcessInfo.IMPORTANCE_FOREGROUND)
        AndroidScheduler.install()
        assertFalse(RenderWarmup.started.get())
    }

    @Test
    fun theAppsFirstFrameEndsTheWarmUp() {
        val view = CrowView(RuntimeEnvironment.getApplication())
        view.layout(0, 0, 10, 10)
        assertFalse(RenderWarmup.appIsDrawing)
        view.draw(Canvas(Bitmap.createBitmap(10, 10, Bitmap.Config.ARGB_8888)))
        assertTrue(RenderWarmup.appIsDrawing)
    }
}
