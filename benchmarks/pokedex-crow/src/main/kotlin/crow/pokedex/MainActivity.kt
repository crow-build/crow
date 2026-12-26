package crow.pokedex

import android.app.Activity
import android.content.ComponentCallbacks2
import android.content.res.Configuration
import android.os.Bundle
import crow.ui.enableEdgeToEdge
import crow.ui.node.CrowView
import crow.ui.saveInstanceState
import crow.ui.setContent

class MainActivity : Activity() {
    private lateinit var host: CrowView
    private val graph: PokedexGraph
        get() = (application as PokedexApplication).graph

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        intent.getStringExtra("apiUrl")?.let { PokeApi.apiUrl = it }
        // As in pokedex-compose. It also lets the renderer turn the full-screen backgrounds into one
        // clear, instead of painting them over each other.
        enableEdgeToEdge()
        host = CrowView(this)
        setContentView(host)
        host.setContent(savedInstanceState) { PokedexApp(graph) }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        host.saveInstanceState(outState)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        graph.theme.onSystemDarkChanged(PokedexApplication.isNightMode(newConfig))
    }

    override fun onStart() {
        super.onStart()
        graph.queryClient.onForeground()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // Running low, or in the background: drop cached data no screen shows.
        @Suppress("DEPRECATION") // the RUNNING_* levels still arrive on older APIs
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) graph.queryClient.trim()
    }

    @Deprecated("Forwarding back to Crow on APIs without OnBackInvokedCallback")
    override fun onBackPressed() {
        if (!host.handleBack()) @Suppress("DEPRECATION") super.onBackPressed()
    }
}
