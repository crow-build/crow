package crow.bench.e1

import crow.material3.FilledTonalButton
import crow.material3.HorizontalDivider
import crow.material3.ListItem
import crow.material3.MaterialTheme
import crow.material3.PullToRefreshBox
import crow.material3.PullToRefreshState
import crow.material3.Surface
import crow.runtime.Ui
import crow.signals.Crow
import crow.signals.getValue
import crow.signals.onCleanup
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Arrangement
import crow.ui.Column
import crow.ui.LazyColumn
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.Text
import crow.ui.border
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.padding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Gallery section for Material 3 [PullToRefreshBox]: pull down the nested [LazyColumn] past the
 * threshold (or tap Refresh) to watch the indicator spring to its resting position, spin, and
 * spring back once the simulated reload finishes.
 */
@Ui
internal fun PullToRefreshGallery() {
    val scheme = MaterialTheme.colorScheme
    val state = PullToRefreshState()
    val scope = CoroutineScope(Dispatchers.Crow + Job())
    onCleanup { scope.cancel() }

    var isRefreshing by signal(false)
    var refreshCount by signal(0)
    var items by signal(sampleFeed(0))

    fun triggerRefresh() {
        if (isRefreshing) return
        isRefreshing = true
        scope.launch {
            delay(1200)
            val next = refreshCount + 1
            refreshCount = next
            items = sampleFeed(next)
            isRefreshing = false
        }
    }

    Surface(
        modifier =
            Modifier.fillMaxWidth().border(1.dp, scheme.outlineVariant, RoundedCornerShape(12.dp)),
        shape = RoundedCornerShape(12.dp),
        color = scheme.surfaceContainerLow,
    ) {
        Column(Modifier.fillMaxWidth().padding(12.dp)) {
            Row(
                Modifier.fillMaxWidth().padding(bottom = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column {
                    Text(
                        if (isRefreshing) "Refreshing feed…" else "Pull down inside the list",
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Text(
                        "Refreshed $refreshCount ${if (refreshCount == 1) "time" else "times"}",
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                    )
                }
                FilledTonalButton(
                    onClick = { triggerRefresh() },
                    enabled = !isRefreshing,
                ) {
                    Text("Refresh")
                }
            }

            Surface(
                modifier =
                    Modifier.fillMaxWidth()
                        .height(240.dp)
                        .border(1.dp, scheme.outlineVariant, RoundedCornerShape(12.dp)),
                shape = RoundedCornerShape(12.dp),
                color = scheme.surface,
            ) {
                PullToRefreshBox(
                    isRefreshing = isRefreshing,
                    onRefresh = { triggerRefresh() },
                    modifier = Modifier.fillMaxSize(),
                    state = state,
                ) {
                    LazyColumn(
                        items = items,
                        modifier = Modifier.fillMaxSize(),
                    ) { entry ->
                        Column(Modifier.fillMaxWidth()) {
                            ListItem(
                                headlineContent = { Text(entry.title) },
                                supportingContent = { Text(entry.subtitle) },
                            )
                            HorizontalDivider()
                        }
                    }
                }
            }
        }
    }
}

private data class PullFeedEntry(val title: String, val subtitle: String)

private fun sampleFeed(generation: Int): List<PullFeedEntry> =
    List(12) { index ->
        PullFeedEntry(
            title = "Story #${index + 1} (rev $generation)",
            subtitle =
                if (generation == 0) "Pull down from the top to fetch updates"
                else "Updated in refresh #$generation",
        )
    }
