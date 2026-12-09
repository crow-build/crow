package crow.bench.splash

import crow.runtime.CrowApp
import crow.runtime.Ui
import crow.ui.SplashHold

/** Holds Crow's splash until [Startup] has loaded, then shows [LabScreen]. */
@CrowApp(label = "Splash Crow")
@Ui
fun SplashLab() {
    Startup.begin()
    SplashHold(until = { Startup.loaded.value })
    LabScreen()
}
