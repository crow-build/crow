package crow.bench.splash

import android.os.Handler
import android.os.Looper
import crow.runtime.Ui
import crow.signals.signal
import crow.ui.Alignment
import crow.ui.Box
import crow.ui.Column
import crow.ui.Image
import crow.ui.Modifier
import crow.ui.Text
import crow.ui.TextStyle
import crow.ui.background
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.padding
import crow.ui.size
import crow.ui.sp

// Kept identical in benchmarks/splash-crow and benchmarks/splash-androidx: only the splash differs.

/** Simulated startup work: [loaded] turns true 400 ms after the first [begin]. */
object Startup {
    const val LOAD_MILLIS = 400L
    val loaded = signal(false)
    private var started = false

    fun begin() {
        if (started) return
        started = true
        Handler(Looper.getMainLooper()).postDelayed({ loaded.value = true }, LOAD_MILLIS)
    }
}

/** The first screen: the mark where the splash icon was, a title and a list of rows. */
@Ui
fun LabScreen() {
    Column(Modifier.fillMaxSize().background(0xFF09090B.toInt()).padding(24.dp)) {
        Box(Modifier.fillMaxWidth().padding(top = 48.dp), contentAlignment = Alignment.Center) {
            Image(R.drawable.crow_mark, contentDescription = null, modifier = Modifier.size(96.dp))
        }
        Text(
            "Ready",
            style = TextStyle(fontSize = 28.sp, color = 0xFFFAFAFA.toInt()),
            modifier = Modifier.padding(vertical = 16.dp),
        )
        for (i in 1..24) {
            Text(
                "Row $i: loaded after ${Startup.LOAD_MILLIS} ms",
                style = TextStyle(fontSize = 15.sp, color = 0xFFA1A1AA.toInt()),
                modifier = Modifier.padding(vertical = 4.dp),
            )
        }
    }
}
