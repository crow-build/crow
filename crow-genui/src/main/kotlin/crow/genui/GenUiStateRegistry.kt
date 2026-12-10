package crow.genui

/**
 * The cards of one message, each kept by a key the renderer gives it (a Markdown block id), so a
 * card's state outlives the view that draws it: a code-fence slot remounts when its block commits,
 * and a chat list unmounts rows that scroll away.
 *
 * [restoredEdits] gives back the edits saved with the message for a card's key, so a reopened
 * conversation shows the person's answers. Save [edits] with the message to persist them; [onEdit]
 * says which card the person just changed, so an app can save it (debounced) as they go.
 */
public class GenUiStateRegistry(
    public val catalog: GenUiCatalog,
    // Before restoredEdits, so a trailing lambda stays the restore it always was.
    private val onEdit: (key: Long) -> Unit = {},
    private val restoredEdits: (key: Long) -> Map<String, GenUiValue> = { emptyMap() },
) {
    private val states = LinkedHashMap<Long, GenUiStreamState>()

    /** The card kept under [key], created on first use. */
    public fun state(key: Long): GenUiStreamState =
        states.getOrPut(key) {
            // Restored edits aren't new: the hook is attached after they're back.
            GenUiStreamState(catalog, restoredEdits(key)).also { it.store.onEdit = { onEdit(key) } }
        }

    /** Each card's edits by key, for saving with the message; cards without edits are left out. */
    public fun edits(): Map<Long, Map<String, GenUiValue>> =
        states.mapValues { (_, state) -> state.store.snapshot() }.filterValues { it.isNotEmpty() }
}
