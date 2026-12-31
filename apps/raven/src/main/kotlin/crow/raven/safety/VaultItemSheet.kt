package crow.raven.safety

import crow.agent.VaultItemDescriptor
import crow.agent.VaultItemKind
import crow.lens.AlertDialog
import crow.lens.Button
import crow.lens.ButtonSize
import crow.lens.ButtonVariant
import crow.lens.Lens
import crow.lens.ListGroup
import crow.lens.ListRow
import crow.lens.Sheet
import crow.raven.ravens.Ravens
import crow.runtime.For
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.getValue
import crow.signals.provideDelegate
import crow.signals.signal
import crow.symbols.Symbols
import crow.symbols.rounded.ContentCopy
import crow.symbols.rounded.Delete
import crow.symbols.rounded.Edit
import crow.symbols.rounded.Fingerprint
import crow.symbols.rounded.Public
import crow.symbols.rounded.Raven
import crow.symbols.rounded.Visibility
import crow.symbols.rounded.VisibilityOff
import crow.ui.Arrangement
import crow.ui.Column
import crow.ui.Icon
import crow.ui.Modifier
import crow.ui.ScrollState
import crow.ui.SheetState
import crow.ui.Symbol
import crow.ui.Text
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.padding
import crow.ui.verticalScroll

/**
 * One vault item: what's in it once it is unlocked, where it may be used and by whom, and the ways
 * to change it. [fields] is empty while it is locked.
 */
@Ui
internal fun VaultItemSheet(
    @Once state: SheetState,
    item: VaultItemDescriptor?,
    ravenNames: Map<String, String>,
    appNames: Map<String, String>,
    fields: Map<String, String>,
    busy: Boolean,
    message: String?,
    @Once onDismiss: () -> Unit,
    @Once onReveal: () -> Unit,
    @Once onHide: () -> Unit,
    @Once onCopyField: (fieldName: String) -> Unit,
    @Once onEdit: () -> Unit,
    @Once onDelete: () -> Unit,
) {
    val confirmingDelete = signal(false)
    Sheet(state = state, onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxSize().verticalScroll(ScrollState()).padding(bottom = 24.dp)) {
            For(listOfNotNull(item), key = { it }) { shown ->
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(shown.label, style = Lens.typography.title2, color = Lens.colors.foreground)
                    Text(
                        listOf(VaultMeta.kindLabel(shown.kind), shown.maskedHint)
                            .filter { it.isNotBlank() }
                            .joinToString(" · "),
                        style = Lens.typography.subheadline,
                        color = Lens.colors.mutedForeground,
                    )
                }
                if (shown.keyInvalidated) {
                    VaultNotice(
                        "Your fingerprints or screen lock changed, so Android threw away the key to this item. Edit it to enter it again."
                    )
                }
                if (fields.isEmpty()) {
                    Button(
                        onClick = onReveal,
                        enabled = !busy && !shown.keyInvalidated,
                        modifier =
                            Modifier.fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 8.dp)
                                .contentDescription("Reveal ${shown.label}"),
                    ) {
                        Icon(Symbols.Rounded.Visibility, size = 20.dp, contentDescription = null)
                        Text(
                            if (busy) "Unlocking…" else "Reveal",
                            modifier = Modifier.padding(start = 8.dp),
                        )
                    }
                } else {
                    VaultFields(shown.kind, fields, onHide, onCopyField)
                }
                if (message != null) VaultNotice(message.orEmpty())
                VaultItemFacts(shown, ravenNames, appNames)
                ListGroup {
                    ListRow(
                        "Edit",
                        onClick = onEdit,
                        modifier = Modifier.contentDescription("Edit ${shown.label}"),
                        leading = { SheetIcon(Symbols.Rounded.Edit) },
                    )
                    ListRow(
                        "Delete",
                        onClick = { confirmingDelete.value = true },
                        modifier = Modifier.contentDescription("Delete ${shown.label}"),
                        leading = {
                            Icon(
                                Symbols.Rounded.Delete,
                                size = 22.dp,
                                tint = Lens.colors.destructive,
                                contentDescription = null,
                            )
                        },
                        trailing = {},
                        divider = false,
                    )
                }
            }
        }
    }
    AlertDialog(
        open = confirmingDelete.value,
        onDismissRequest = { confirmingDelete.value = false },
        title = "Delete ${item?.label.orEmpty()}?",
        message = "It's gone for good: the vault is never backed up.",
        confirm = "Delete",
        onConfirm = {
            confirmingDelete.value = false
            onDelete()
        },
        destructive = true,
    )
}

/** What's in an unlocked item, each part with its own copy button. */
@Ui
private fun VaultFields(
    @Once kind: VaultItemKind,
    fields: Map<String, String>,
    @Once onHide: () -> Unit,
    @Once onCopyField: (fieldName: String) -> Unit,
) {
    ListGroup(footer = "Hides itself after 30 seconds, or when you leave Raven.") {
        val names by {
            val known = kind.standardFieldNames.filter { it in fields }
            known + fields.keys.filter { it !in known }.sorted()
        }
        For(names, key = { it }) { name ->
            val label = VaultMeta.fieldLabel(name)
            ListRow(
                title = VaultMeta.displayValue(name, fields[name].orEmpty()),
                subtitle = label,
                trailing = {
                    Button(
                        onClick = { onCopyField(name) },
                        variant = ButtonVariant.Ghost,
                        size = ButtonSize.Icon,
                        modifier = Modifier.contentDescription("Copy $label"),
                    ) {
                        Icon(Symbols.Rounded.ContentCopy, size = 20.dp, contentDescription = null)
                    }
                },
            )
        }
        ListRow(
            "Hide now",
            onClick = onHide,
            leading = { SheetIcon(Symbols.Rounded.VisibilityOff) },
            trailing = {},
            divider = false,
        )
    }
}

/** Where an item works, who may use it, and what opens it. */
@Ui
private fun VaultItemFacts(
    item: VaultItemDescriptor,
    ravenNames: Map<String, String>,
    appNames: Map<String, String>,
) {
    ListGroup {
        ListRow(
            title = "Works on",
            subtitle =
                (item.bindings.allowedDomains.sorted() +
                        item.bindings.allowedApps.map { appNames[it] ?: it }.sorted())
                    .joinToString(", ")
                    .ifEmpty {
                        if (item.bindings.allowUnbound) "Any website or app" else "Nowhere yet"
                    },
            leading = { SheetIcon(Symbols.Rounded.Public) },
        )
        ListRow(
            title = "Ravens that can use it",
            subtitle =
                item.policy.allowedAgents
                    .map { ravenNames[it] ?: it }
                    .sorted()
                    .joinToString(", ")
                    .ifEmpty { "None" },
            leading = { SheetIcon(Symbols.Rounded.Raven) },
        )
        ListRow(
            title = "Opens with",
            subtitle =
                if (item.policy.requireBiometrics) "Your fingerprint, face or screen lock"
                else "A tap",
            leading = { SheetIcon(Symbols.Rounded.Fingerprint) },
            divider = false,
        )
    }
}

@Ui
private fun SheetIcon(@Once symbol: Symbol) {
    Icon(symbol, size = 22.dp, tint = Lens.colors.mutedForeground, contentDescription = null)
}
