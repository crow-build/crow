package crow.pokedex

import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import crow.inject.createGraph
import crow.ui.node.AndroidScheduler

/**
 * Process-scoped entry point owning the app's [PokedexGraph] (`docs/proposal/INJECT.md` §2).
 *
 * Hosting the graph on [Application] lets activities, configuration changes, and memory-trim
 * callbacks share one [crow.query.QueryClient], [ThemeState], and [PokemonRepository] across
 * recreations without static singletons.
 */
class PokedexApplication : Application() {
    /** The process-lifetime dependency graph created in [onCreate]. */
    lateinit var graph: PokedexGraph
        private set

    override fun onCreate() {
        super.onCreate()
        AndroidScheduler.install()
        PokeApi.cacheDir = cacheDir
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val saved = prefs.getString(KEY_UI_THEME, null)
        val initialTheme = UiTheme.entries.firstOrNull { it.name == saved } ?: UiTheme.FOLLOW_SYSTEM
        // Follows the persisted theme preference (or the system theme), as the Compose app does.
        val theme =
            ThemeState(
                initialTheme = initialTheme,
                initialSystemDark = isNightMode(resources.configuration),
                onThemeChanged = { prefs.edit().putString(KEY_UI_THEME, it.name).apply() },
            )
        graph = createGraph<PokedexGraph>(theme)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        graph.theme.onSystemDarkChanged(isNightMode(newConfig))
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // Running low, or in the background: drop cached data no screen shows.
        @Suppress("DEPRECATION") // the RUNNING_* levels still arrive on older APIs
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            graph.queryClient.trim()
        }
    }

    override fun onTerminate() {
        graph.queryClient.close()
        graph.close()
        super.onTerminate()
    }

    internal companion object {
        const val PREFS_NAME = "pokedex_settings"
        const val KEY_UI_THEME = "ui_theme"

        fun isNightMode(config: Configuration): Boolean =
            config.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    }
}
