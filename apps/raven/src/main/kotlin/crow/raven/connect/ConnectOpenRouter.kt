package crow.raven.connect

import crow.lens.ActivityIndicator
import crow.lens.Button
import crow.lens.ButtonVariant
import crow.lens.Lens
import crow.runtime.Once
import crow.runtime.Ui
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Column
import crow.ui.LiveRegion
import crow.ui.Modifier
import crow.ui.Row
import crow.ui.Text
import crow.ui.TextAlign
import crow.ui.appContext
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.openUrl
import crow.ui.semantics

/**
 * The button that signs in to OpenRouter, what it's waiting for while the browser is open, and why
 * it failed if it did.
 */
@Ui
internal fun ConnectOpenRouter(
    @Once connector: OpenRouterConnector,
    @Once modifier: Modifier = Modifier,
) {
    val context = appContext()
    Column(
        modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (connector.connecting.value) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ActivityIndicator()
                Text("Finish signing in in your browser", style = Lens.typography.subheadline)
            }
            Button(onClick = connector::cancel, variant = ButtonVariant.Ghost) { Text("Cancel") }
        } else {
            Button(
                onClick = { connector.connect(context::openUrl) },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Connect with OpenRouter")
            }
        }
        if (connector.problem.value != null) {
            Text(
                connector.problem.value.orEmpty(),
                style = Lens.typography.footnote.copy(textAlign = TextAlign.Center),
                color = Lens.colors.destructive,
                modifier = Modifier.semantics { liveRegion = LiveRegion.Polite },
            )
        }
    }
}
