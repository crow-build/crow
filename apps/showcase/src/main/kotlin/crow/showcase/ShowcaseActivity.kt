package crow.showcase

import android.os.Bundle
import crow.runtime.Ui
import crow.showcase.model.DataSourceMode
import crow.showcase.model.ShowcaseStore
import crow.showcase.model.parseStudioDeepLink
import crow.store.FileStoreBackend
import crow.ui.node.CrowActivity
import java.io.File

/** Zero-AndroidX Android entry point for **Crow Showcase** (`crow.showcase`). */
public class ShowcaseActivity : CrowActivity() {
    private var showcaseStore: ShowcaseStore? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        val walFile = File(filesDir, "showcase.wal")
        showcaseStore =
            ShowcaseStore(
                backend = FileStoreBackend(walFile),
                defaultDataMode = DataSourceMode.LiveNetwork,
            )
        super.onCreate(savedInstanceState)
    }

    override fun onDestroy() {
        showcaseStore?.close()
        showcaseStore = null
        super.onDestroy()
    }

    @Ui
    override fun Content() {
        val store = showcaseStore ?: ShowcaseStore().also { showcaseStore = it }
        val initialTarget = parseStudioDeepLink(intent?.dataString)
        ShowcaseRoot(store = store, initialTarget = initialTarget)
    }
}
