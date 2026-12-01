// Composed screen snippet for the "Everything an app needs" section.
// Verified by `gradle :checkSiteSnippets` against local Crow modules with crow-compiler.

export const APP_STACK_SNIPPET_RAW = /* kotlin */ `import crow.material3.Button // hide
import crow.query.query // hide
import crow.router.router // hide
import crow.runtime.Errored // hide
import crow.runtime.Loading // hide
import crow.runtime.Once // hide
import crow.runtime.Ui // hide
import crow.store.ReactiveStore // hide
import crow.store.StoreKeys // hide
import crow.ui.Arrangement // hide
import crow.ui.Column // hide
import crow.ui.Row // hide
import crow.ui.Text // hide
import crow.ui.dp // hide

data class Release(val id: String, val name: String) // hide
interface ReleaseApi { suspend fun release(id: String): Release } // hide
private lateinit var api: ReleaseApi // hide
private val PinnedReleaseKey = StoreKeys.string("pinned.release") // hide
@Ui private fun RetryRow(err: Throwable, retry: () -> Unit) { // hide
    Button(onClick = retry) { Text(err.message ?: "Retry") } // hide
} // hide

val FetchRelease = query { id: String -> api.release(id) }

@Ui
fun ReleaseScreen(id: String, @Once store: ReactiveStore) {
    val router = router()
    val release = FetchRelease { id }
    val pinned = store.state(PinnedReleaseKey)

    Errored(fallback = { err, retry -> RetryRow(err, retry) }) {
        Loading(fallback = { Text("Loading...") }) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(release.value.name)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { pinned.value = release.value.id }) {
                        Text(if (pinned.value == id) "Pinned" else "Pin")
                    }
                    Button(onClick = { router.navigate("/releases/\$id/notes") }) {
                        Text("Notes")
                    }
                }
            }
        }
    }
}
`;

export function stripHiddenLines(raw: string): string {
  const kept = raw
    .split("\n")
    .filter((line) => !/(?:^|\s)\/\/\s*hide\s*$/.test(line));
  while (kept.length > 0 && kept[0].trim() === "") kept.shift();
  while (kept.length > 0 && kept[kept.length - 1].trim() === "") kept.pop();
  return kept.join("\n");
}

export const APP_STACK_SNIPPET_VISIBLE = stripHiddenLines(APP_STACK_SNIPPET_RAW);
