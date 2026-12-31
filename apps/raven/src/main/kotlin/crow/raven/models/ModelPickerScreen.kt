package crow.raven.models

import crow.lens.ActivityIndicator
import crow.lens.Button
import crow.lens.ButtonSize
import crow.lens.ButtonVariant
import crow.lens.Empty
import crow.lens.Lens
import crow.lens.ListRow
import crow.lens.SearchField
import crow.raven.chrome.GlassActionPill
import crow.raven.chrome.TopEdge
import crow.raven.chrome.pageMargins
import crow.raven.data.ChatModelOption
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.Read
import crow.signals.getValue
import crow.signals.provideDelegate
import crow.signals.signal
import crow.signals.untrack
import crow.symbols.Symbols
import crow.symbols.rounded.ArrowBack
import crow.symbols.rounded.Check
import crow.symbols.rounded.CloudOff
import crow.ui.Alignment
import crow.ui.Box
import crow.ui.Icon
import crow.ui.LazyColumn
import crow.ui.Modifier
import crow.ui.PaddingValues
import crow.ui.Text
import crow.ui.WindowInsetsType
import crow.ui.align
import crow.ui.background
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.padding
import crow.ui.plus
import crow.ui.statusBarsPadding
import crow.ui.windowInsets
import java.util.Locale

/**
 * Every OpenRouter model Chat can use, searchable by name or id, with the suggested ones first.
 * Opens with the stored list at once and refreshes it in the background when it's a day old.
 * [onPick] gets the chosen id; [selected] is checked. With [appDefault] (the id Settings picked),
 * the first row is "Same as Settings", picked as `""`: a raven that follows Settings' model.
 */
@Ui
internal fun ModelPickerScreen(
    @Once catalog: ModelCatalog,
    @Once selected: Read<String>,
    @Once onPick: (String) -> Unit,
    @Once onBack: () -> Unit,
    @Once appDefault: Read<String>? = null,
) {
    catalog.refreshIfStale()
    val query = signal("")
    Box(Modifier.fillMaxSize().background(Lens.colors.groupedBackground)) {
        val listPadding =
            windowInsets().asPaddingValues(WindowInsetsType.SystemBars) +
                pageMargins() +
                PaddingValues(top = 64.dp, bottom = 28.dp)
        LazyColumn(modifier = Modifier.fillMaxSize(), contentPadding = listPadding) {
            item(key = "search") {
                Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                    SearchField(value = query, placeholder = "Search models")
                }
            }
            if (appDefault != null) {
                item(key = "default") {
                    ListRow(
                        title = SAME_AS_SETTINGS,
                        // Read once: Settings' model can't change while this page is open, and
                        // before the list first loads the id stands in for the name.
                        subtitle = untrack { ModelPicker.name(appDefault.value, catalog.models.value) },
                        onClick = { onPick("") },
                        trailing = { SelectedMark(selected.value.isEmpty()) },
                    )
                }
            }
            item(key = "status") { CatalogStatusLine(catalog) }
            items(
                ModelPicker.visible(catalog.models.value, query.value),
                key = { it.id },
            ) { model ->
                ListRow(
                    title = model.name,
                    subtitle = ModelPicker.details(model),
                    onClick = { onPick(model.id) },
                    trailing = { SelectedMark(selected.value == model.id) },
                )
            }
        }

        TopEdge(Modifier.align(Alignment.TopCenter))
        GlassActionPill(
            symbol = Symbols.Rounded.ArrowBack,
            contentDescription = "Back",
            title = "Model",
            onClick = onBack,
            modifier =
                Modifier.align(Alignment.TopStart)
                    .statusBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
        )
    }
}

/** What a raven that follows Settings' model shows instead of a model's name. */
internal const val SAME_AS_SETTINGS: String = "Same as Settings"

@Ui
private fun SelectedMark(selected: Boolean) {
    if (selected) {
        Icon(
            symbol = Symbols.Rounded.Check,
            size = 20.dp,
            tint = Lens.colors.accent,
            contentDescription = "Selected",
        )
    }
}

/** Loading, a failure with a way to try again, or nothing. */
@Ui
private fun CatalogStatusLine(@Once catalog: ModelCatalog) {
    val firstLoad by {
        catalog.status.value is CatalogStatus.Loading && catalog.models.value.isEmpty()
    }
    val failure by { (catalog.status.value as? CatalogStatus.Failed)?.message }
    if (firstLoad) {
        Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
            ActivityIndicator()
        }
    } else if (failure != null) {
        Box(
            Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 48.dp),
            contentAlignment = Alignment.Center,
        ) {
            Empty(
                icon = Symbols.Rounded.CloudOff,
                title = "Models didn't load",
                description = failure.orEmpty(),
                actions = {
                    Button(
                        onClick = catalog::refresh,
                        variant = ButtonVariant.Outline,
                        size = ButtonSize.Sm,
                    ) {
                        Text("Try again")
                    }
                },
            )
        }
    }
}

/** What the picker lists and how it describes a model (pure, so tests check it without UI). */
internal object ModelPicker {
    /**
     * The models matching [query] (every word must appear in the name or the id, ignoring case):
     * Chat's suggested models first, in their order, then the rest as OpenRouter lists them.
     */
    fun visible(models: List<OpenRouterModel>, query: String): List<OpenRouterModel> {
        val words = query.lowercase(Locale.ROOT).split(' ').filter { it.isNotEmpty() }
        val matching = models.filter { m ->
            val text = (m.name + " " + m.id).lowercase(Locale.ROOT)
            words.all { it in text }
        }
        val suggested =
            ChatModelOption.entries.mapNotNull { option ->
                matching.firstOrNull { it.id == option.id }
            }
        return suggested + (matching - suggested.toSet())
    }

    /** A model's display name: from the catalog, else Chat's suggested labels, else its id. */
    fun name(id: String, models: List<OpenRouterModel>): String =
        models.firstOrNull { it.id == id }?.name
            ?: ChatModelOption.entries.firstOrNull { it.id == id }?.label
            ?: id

    /** `anthropic · 1M context · $5 / $25 per M`, leaving out what OpenRouter didn't say. */
    fun details(model: OpenRouterModel): String = buildList {
        add(model.provider)
        if (model.contextLength > 0) add("${tokens(model.contextLength)} context")
        val input = model.promptPerMillion
        val output = model.completionPerMillion
        if (input != null && output != null) {
            add(
                if (input == 0.0 && output == 0.0) "Free"
                else "${price(input)} / ${price(output)} per M"
            )
        }
    }
        .joinToString(" · ")

    private fun tokens(n: Int): String =
        when {
            n >= 1_000_000 -> trim(n / 1_000_000.0) + "M"
            n >= 1_000 -> "${n / 1_000}K"
            else -> n.toString()
        }

    private fun price(dollars: Double): String =
        "$" + if (dollars >= 1) trim(dollars) else String.format(Locale.ROOT, "%.2f", dollars)

    /** One decimal at most, none when whole: 1.0 → "1", 1.05 → "1.1". */
    private fun trim(x: Double): String {
        val oneDecimal = String.format(Locale.ROOT, "%.1f", x)
        return oneDecimal.removeSuffix(".0")
    }
}
