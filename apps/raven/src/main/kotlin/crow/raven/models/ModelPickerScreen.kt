package crow.raven.models

import crow.lens.ActivityIndicator
import crow.lens.Lens
import crow.lens.ListRow
import crow.lens.SearchField
import crow.raven.chrome.GlassActionPill
import crow.raven.chrome.StatusBarGlass
import crow.raven.data.ChatModelOption
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.Signal
import crow.signals.getValue
import crow.signals.provideDelegate
import crow.signals.signal
import crow.symbols.Symbols
import crow.symbols.rounded.ArrowBack
import crow.symbols.rounded.Check
import crow.ui.Alignment
import crow.ui.Box
import crow.ui.Icon
import crow.ui.LazyColumn
import crow.ui.Modifier
import crow.ui.PaddingValues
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
 * Picking a model makes it the one every new reply uses.
 */
@Ui
internal fun ModelPickerScreen(
    @Once catalog: ModelCatalog,
    @Once selected: Signal<String>,
    @Once onBack: () -> Unit,
) {
    catalog.refreshIfStale()
    val query = signal("")
    Box(Modifier.fillMaxSize().background(Lens.colors.groupedBackground)) {
        val listPadding =
            windowInsets().asPaddingValues(WindowInsetsType.SystemBars) +
                PaddingValues(top = 64.dp, bottom = 28.dp)
        LazyColumn(modifier = Modifier.fillMaxSize(), contentPadding = listPadding) {
            item(key = "search") {
                Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                    SearchField(value = query, placeholder = "Search models")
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
                    onClick = {
                        selected.value = model.id
                        onBack()
                    },
                    trailing = {
                        if (selected.value == model.id) {
                            Icon(
                                symbol = Symbols.Rounded.Check,
                                size = 20.dp,
                                tint = Lens.colors.accent,
                                contentDescription = "Selected",
                            )
                        }
                    },
                )
            }
        }

        StatusBarGlass(Modifier.align(Alignment.TopCenter))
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

/** Loading, a failure with a retry, or nothing. */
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
        ListRow(
            title = failure.orEmpty(),
            subtitle = "Tap to try again",
            onClick = catalog::refresh,
            divider = false,
        )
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
