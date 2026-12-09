package crow.bench.splash

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.ViewTreeObserver
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import crow.ui.enableEdgeToEdge
import crow.ui.node.AndroidScheduler
import crow.ui.node.CrowView
import crow.ui.setContent

/**
 * benchmarks/splash-crow's app on AndroidX `core-splashscreen`: the splash stays up until [Startup]
 * has loaded
 * ([setKeepOnScreenCondition][androidx.core.splashscreen.SplashScreen.setKeepOnScreenCondition],
 * the hold Crow's `SplashHold` matches), and [reportFullyDrawn] runs after the first frame drawn
 * once it is released, where `CrowActivity` reports it.
 */
class MainActivity : Activity() {
    private var reported = false

    override fun onCreate(savedInstanceState: Bundle?) {
        val splash = installSplashScreen()
        super.onCreate(savedInstanceState)
        Startup.begin()
        splash.setKeepOnScreenCondition { !Startup.loaded.value }
        AndroidScheduler.install()
        val host = CrowView(this)
        setContentView(host)
        enableEdgeToEdge()
        host.setContent { LabScreen() }
        val main = Handler(Looper.getMainLooper())
        host.viewTreeObserver.addOnDrawListener(
            object : ViewTreeObserver.OnDrawListener {
                override fun onDraw() {
                    if (reported || !Startup.loaded.value) return
                    reported = true
                    main.postAtFrontOfQueue {
                        host.viewTreeObserver.removeOnDrawListener(this)
                        reportFullyDrawn()
                    }
                }
            }
        )
    }
}
