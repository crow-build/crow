package crow.raven.chrome

import crow.lens.Lens
import crow.runtime.Once
import crow.runtime.Ui
import crow.symbols.Symbols
import crow.symbols.rounded.ArrowBack
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Column
import crow.ui.LazyColumn
import crow.ui.LazyListScope
import crow.ui.Modifier
import crow.ui.PaddingValues
import crow.ui.ScrollState
import crow.ui.WindowInsetsType
import crow.ui.align
import crow.ui.background
import crow.ui.centeredPadding
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.imePadding
import crow.ui.navigationBarsPadding
import crow.ui.padding
import crow.ui.plus
import crow.ui.statusBarsPadding
import crow.ui.verticalScroll
import crow.ui.windowInsets
import crow.ui.windowSize

/**
 * A pushed page of grouped rows: the content scrolls under the status bar, and a glass pill with
 * [title] goes back. [action] is the page's own button, across from it.
 */
@Ui
internal fun GroupedPage(
    title: String,
    @Once onBack: () -> Unit,
    @Once action: (@Ui () -> Unit)? = null,
    content: @Ui () -> Unit,
) {
    PageFrame(title, onBack, action) {
        Column(
            Modifier.fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding()
                .verticalScroll(ScrollState())
                .padding(pageMargins())
                .padding(top = PAGE_TOP, bottom = PAGE_BOTTOM),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            content()
        }
    }
}

/** A [GroupedPage] with a long list, of which only the rows on screen are built. */
@Ui
internal fun GroupedListPage(
    title: String,
    @Once onBack: () -> Unit,
    @Once action: (@Ui () -> Unit)? = null,
    @Once content: LazyListScope.() -> Unit,
) {
    PageFrame(title, onBack, action) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding =
                windowInsets().asPaddingValues(WindowInsetsType.SystemBars) +
                    pageMargins() +
                    PaddingValues(top = PAGE_TOP, bottom = PAGE_BOTTOM),
            content = content,
        )
    }
}

@Ui
private fun PageFrame(
    title: String,
    @Once onBack: () -> Unit,
    @Once action: (@Ui () -> Unit)?,
    @Once content: @Ui () -> Unit,
) {
    Box(Modifier.fillMaxSize().background(Lens.colors.groupedBackground)) {
        content()
        TopEdge(Modifier.align(Alignment.TopCenter))
        GlassActionPill(
            symbol = Symbols.Rounded.ArrowBack,
            contentDescription = "Back",
            title = title,
            onClick = onBack,
            modifier =
                Modifier.align(Alignment.TopStart)
                    .statusBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
        )
        if (action != null) {
            Box(
                Modifier.align(Alignment.TopEnd)
                    .statusBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 10.dp)
            ) {
                action()
            }
        }
    }
}

/** The widest a page's content gets: on a tablet it's a centered column, not lines across it all. */
internal val PAGE_WIDTH = 720.dp

/** What centers a page's content in a wide window; nothing on a phone held upright. */
@Ui internal fun pageMargins(): PaddingValues = windowSize().centeredPadding(PAGE_WIDTH)

/** Room for the floating title above the first row, and for a thumb below the last. */
private val PAGE_TOP = 64.dp
private val PAGE_BOTTOM = 28.dp
