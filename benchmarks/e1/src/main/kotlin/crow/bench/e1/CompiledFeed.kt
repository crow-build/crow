package crow.bench.e1

import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.Signal
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.signals.untrack
import crow.ui.Alignment
import crow.ui.Box
import crow.ui.Column
import crow.ui.LazyColumn
import crow.ui.Modifier
import crow.ui.Row
import crow.ui.Shape
import crow.ui.Text
import crow.ui.TextStyle
import crow.ui.VerticalScroll
import crow.ui.background
import crow.ui.clickable
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.padding
import crow.ui.size
import crow.ui.weight

// E1, "crow-compiled": the same screen as CrowFeed.kt, written as Crow source and compiled
// by the Crow compiler plugin (scope threading + dual-slot props). Local state uses runtime
// signals; compiling it into a LocalGraph is the next compiler milestone.

private val Title = TextStyle(fontSizeSp = 16f, color = 0xFF1B1B1F.toInt())
private val Subtitle = TextStyle(fontSizeSp = 14f, color = 0xFF5E5E66.toInt())

@Ui
fun CompiledFeed(iteration: Int, rows: Int) {
    VerticalScroll {
        Column(Modifier.fillMaxWidth()) {
            repeat(rows) { i ->
                CompiledRow(
                    title = "Item $iteration-$i",
                    initialCount = untrack { iteration } * 100_000 + i,
                    avatar = Avatars[i % Avatars.size],
                )
            }
        }
    }
}

@Ui
fun CompiledRow(title: String, @Once initialCount: Int, avatar: Int) {
    var liked by signal(false)
    var count by signal(initialCount)
    Row(
        Modifier.fillMaxWidth().clickable { count++ }.padding(horizontal = 16.dp, vertical = 8.dp)
    ) {
        Box(Modifier.size(40.dp).background(avatar, Shape.Circle))
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(title, style = Title)
            Text("$count likes", style = Subtitle)
        }
        Box(
            Modifier.size(48.dp).clickable { liked = !liked },
            contentAlignment = Alignment.Center,
        ) {
            Box(Modifier.size(24.dp).background(if (liked) LikedRed else Gray, Shape.Circle))
        }
    }
}

/** The update benchmark's screen: each row's count comes from external state. */
@Ui
fun CompiledUpdateFeed(@Once counts: List<Signal<Int>>) {
    VerticalScroll {
        Column(Modifier.fillMaxWidth()) {
            repeat(counts.size) { i ->
                val source = counts[i]
                CompiledUpdateRow(
                    title = "Item $i",
                    count = source.value,
                    avatar = Avatars[i % Avatars.size],
                )
            }
        }
    }
}

/** [CompiledUpdateFeed] as a lazy list, the way an app would write it. */
@Ui
fun CompiledLazyUpdateFeed(@Once counts: List<Signal<Int>>) {
    LazyColumn(Modifier.fillMaxSize()) {
        items(counts.size, key = { it }) { i ->
            CompiledUpdateRow(
                title = "Item $i",
                count = counts[i].value,
                avatar = Avatars[i % Avatars.size],
            )
        }
    }
}

@Ui
fun CompiledUpdateRow(title: String, count: Int, avatar: Int) {
    var liked by signal(false)
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Box(Modifier.size(40.dp).background(avatar, Shape.Circle))
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(title, style = Title)
            Text("$count likes", style = Subtitle)
        }
        Box(
            Modifier.size(48.dp).clickable { liked = !liked },
            contentAlignment = Alignment.Center,
        ) {
            Box(Modifier.size(24.dp).background(if (liked) LikedRed else Gray, Shape.Circle))
        }
    }
}
