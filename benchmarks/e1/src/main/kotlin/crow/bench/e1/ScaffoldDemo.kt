package crow.bench.e1

import crow.material3.ExtendedFloatingActionButton
import crow.material3.LargeTopAppBar
import crow.material3.MaterialTheme
import crow.material3.NavigationBar
import crow.material3.NavigationBarItem
import crow.material3.Scaffold
import crow.material3.expandedByScroll
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Collapsible
import crow.ui.Column
import crow.ui.Floating
import crow.ui.LazyColumn
import crow.ui.Modifier
import crow.ui.Text
import crow.ui.TextStyle
import crow.ui.clickable
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.padding

private val Sender = TextStyle(fontSizeSp = 16f)
private val Preview = TextStyle(fontSizeSp = 14f, color = 0xFF49454F.toInt())

private class Mail(val id: Int, val from: String, val subject: String)

private val inbox =
    List(80) { i ->
        val names = listOf("Ada", "Grace", "Linus", "Margaret", "Alan", "Barbara", "Ken", "Frances")
        Mail(
            i,
            names[i % names.size],
            "Re: build #${1000 + i} is green, the release is ready to ship",
        )
    }

/**
 * Scaffold v2 and scroll choreography (docs/proposal/SCAFFOLD.md): a large top bar that collapses
 * with the list (and settles open or closed), a navigation bar that floats away and back, and an
 * extended FAB that shrinks while reading and rides down with the bar. No nested scroll wiring;
 * nothing is laid out per scroll frame.
 */
@Ui
fun ScaffoldDemo(@Once onBack: () -> Unit) {
    var tab by signal(0)
    var opened by signal("")
    MaterialTheme {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            topBar = {
                LargeTopAppBar(
                    title = { Text(if (opened.isEmpty()) "Inbox" else "Opened ${opened}") },
                    navigationIcon = {
                        Text("←", modifier = Modifier.padding(12.dp).clickable { onBack() })
                    },
                    actions = { Text("⋮", modifier = Modifier.padding(12.dp)) },
                    scrollBehavior = Collapsible(),
                )
            },
            bottomBar = {
                NavigationBar(scrollBehavior = Floating()) {
                    NavigationBarItem(
                        tab == 0,
                        onClick = { tab = 0 },
                        icon = { Text("✉") },
                        label = { Text("Mail") },
                    )
                    NavigationBarItem(
                        tab == 1,
                        onClick = { tab = 1 },
                        icon = { Text("☆") },
                        label = { Text("Starred") },
                    )
                    NavigationBarItem(
                        tab == 2,
                        onClick = { tab = 2 },
                        icon = { Text("⚙") },
                        label = { Text("Settings") },
                    )
                }
            },
            floatingActionButton = {
                ExtendedFloatingActionButton(
                    text = { Text("Compose") },
                    icon = { Text("✎") },
                    onClick = { opened = "draft" },
                    expanded = expandedByScroll(),
                )
            },
        ) { padding ->
            LazyColumn(
                inbox,
                key = { it.id },
                modifier = Modifier.fillMaxSize(),
                contentPadding = padding,
            ) { mail ->
                Column(
                    Modifier.fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                        .clickable { opened = mail.from }
                ) {
                    Text(mail.from, style = Sender)
                    Text(mail.subject, style = Preview)
                }
            }
        }
    }
}
