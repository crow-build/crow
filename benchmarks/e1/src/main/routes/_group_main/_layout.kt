package crow.bench.e1.files

import crow.router.SelectedTab
import crow.router.TabsLayout
import crow.router.TabsScope
import crow.runtime.Once
import crow.runtime.Ui
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Column
import crow.ui.Modifier
import crow.ui.Row
import crow.ui.Text
import crow.ui.TextStyle
import crow.ui.background
import crow.ui.clickable
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.padding
import crow.ui.weight

private val TabLabel = TextStyle(fontSizeSp = 15f)

/** Three tabs, each with its own history: switching keeps where each one was. */
@TabsLayout("home", "search", "profile")
@Ui
fun MainTabs(@Once tabs: TabsScope) {
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxWidth().weight(1f)) { SelectedTab(tabs) }
        Row(
            Modifier.fillMaxWidth().background(0xFFF3EDF7.toInt()).padding(vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
        ) {
            tabs.tabs.forEachIndexed { i, tab ->
                Text(
                    tab.item.title ?: tab.name,
                    style = TabLabel,
                    color = if (tabs.selected == i) Accent else Muted,
                    modifier =
                        Modifier.padding(horizontal = 16.dp, vertical = 4.dp).clickable {
                            tabs.select(i)
                        },
                )
            }
        }
    }
}
