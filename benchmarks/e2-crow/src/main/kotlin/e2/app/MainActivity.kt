package e2.app

import android.app.Activity
import android.os.Bundle
import crow.signals.intSignal
import crow.ui.node.AndroidScheduler
import crow.ui.node.CrowView
import crow.ui.setContent

class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AndroidScheduler.install()
        val index = intent.getIntExtra("screen", 0)
        val state = intSignal(0)
        val host = CrowView(this)
        setContentView(host)
        host.setContent { ScreenAt(index, state) }
    }
}
