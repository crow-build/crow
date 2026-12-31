package crow.raven.settings

import crow.lens.AlertDialog
import crow.lens.Button
import crow.lens.ButtonSize
import crow.lens.ButtonVariant
import crow.lens.Input
import crow.lens.Lens
import crow.lens.ListGroup
import crow.lens.ListRow
import crow.raven.connect.ConnectOpenRouter
import crow.raven.connect.OpenRouterConnector
import crow.raven.data.ApiKeyStore
import crow.raven.data.ChatKeys
import crow.runtime.Once
import crow.runtime.PasswordTransformation
import crow.runtime.TextState
import crow.runtime.Ui
import crow.signals.signal
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Column
import crow.ui.ImeAction
import crow.ui.KeyboardOptions
import crow.ui.KeyboardType
import crow.ui.LiveRegion
import crow.ui.Modifier
import crow.ui.Row
import crow.ui.Text
import crow.ui.appContext
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.openUrl
import crow.ui.padding
import crow.ui.semantics

/** OpenRouter for replies (signed in, or a pasted key) and fal for pictures. */
@Ui
internal fun ConnectionsPage(@Once keys: ChatKeys, @Once connector: OpenRouterConnector) {
    val pasting = signal(false)
    ListGroup(
        header = "OpenRouter",
        footer =
            "Replies run on your own OpenRouter account, which bills you for what you use. " +
                "Your key is encrypted on this phone and is never backed up.",
    ) {
        if (keys.openRouter.hasKey.value) {
            ConnectedRow("OpenRouter", keys.openRouter)
        } else {
            Column(
                Modifier.fillMaxWidth().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                ConnectOpenRouter(connector)
                if (pasting.value) {
                    KeyField(
                        placeholder = "sk-or-…",
                        store = keys.openRouter,
                        onSaved = {
                            connector.cancel()
                            pasting.value = false
                        },
                        modifier = Modifier.padding(top = 8.dp),
                    )
                } else if (!connector.connecting.value) {
                    Button(
                        onClick = { pasting.value = true },
                        variant = ButtonVariant.Ghost,
                        size = ButtonSize.Sm,
                    ) {
                        Text("Paste a key instead")
                    }
                }
            }
        }
    }
    ListGroup(
        header = "fal",
        footer = "Optional. Your ravens draw pictures with fal, and Whisper dictation uses it too.",
    ) {
        if (keys.fal.hasKey.value) {
            ConnectedRow("fal", keys.fal)
        } else {
            KeyField(
                placeholder = "Paste your fal key",
                store = keys.fal,
                getKeyUrl = "https://fal.ai/dashboard/keys",
                modifier = Modifier.padding(16.dp),
            )
        }
    }
}

/** A saved key: that it's there, and a way to remove it. The key itself is never shown again. */
@Ui
private fun ConnectedRow(@Once name: String, @Once store: ApiKeyStore) {
    val confirming = signal(false)
    val problem = signal<String?>(null)
    ListRow(
        title = "Connected",
        subtitle = problem.value ?: if (store.isPersistent) "Key saved on this phone" else "Key kept until you close Raven",
        trailing = {
            Button(
                onClick = { confirming.value = true },
                variant = ButtonVariant.Outline,
                size = ButtonSize.Sm,
            ) {
                Text("Disconnect")
            }
        },
        divider = false,
    )
    AlertDialog(
        open = confirming.value,
        onDismissRequest = { confirming.value = false },
        title = "Disconnect $name?",
        message = "Raven forgets the key. It stays in your $name account until you delete it there.",
        confirm = "Disconnect",
        onConfirm = {
            confirming.value = false
            problem.value =
                try {
                    store.clearKey()
                    null
                } catch (_: IllegalStateException) {
                    "Couldn't remove the key. Please try again."
                }
        },
        destructive = true,
    )
}

/** A masked field for a pasted key. */
@Ui
private fun KeyField(
    @Once placeholder: String,
    @Once store: ApiKeyStore,
    @Once modifier: Modifier = Modifier,
    @Once getKeyUrl: String? = null,
    @Once onSaved: () -> Unit = {},
) {
    val context = appContext()
    val input = TextState("")
    val problem = signal<String?>(null)

    fun save() {
        val raw = input.text.trim()
        if (raw.isEmpty()) {
            problem.value = "Enter a key first."
            return
        }
        try {
            store.setKey(raw)
        } catch (_: IllegalStateException) {
            problem.value = "Couldn't save the key on this phone. Please try again."
            return
        }
        input.setText("")
        problem.value = null
        onSaved()
    }

    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Input(
            state = input,
            placeholder = placeholder,
            keyboardOptions =
                KeyboardOptions(
                    type = KeyboardType.Password,
                    imeAction = ImeAction.Done,
                    autoCorrect = false,
                ),
            onImeAction = {
                save()
                true
            },
            outputTransformation = PasswordTransformation(),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = ::save, size = ButtonSize.Sm, enabled = input.text.isNotBlank()) {
                Text("Save key")
            }
            if (getKeyUrl != null) {
                Button(
                    onClick = { context.openUrl(getKeyUrl) },
                    variant = ButtonVariant.Ghost,
                    size = ButtonSize.Sm,
                ) {
                    Text("Get a key")
                }
            }
        }
        if (problem.value != null) {
            Text(
                problem.value.orEmpty(),
                style = Lens.typography.footnote,
                color = Lens.colors.destructive,
                modifier = Modifier.semantics { liveRegion = LiveRegion.Polite },
            )
        }
    }
}
