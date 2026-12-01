package crow.ui

import crow.runtime.FusedModifiers
import crow.runtime.FusedTarget
import crow.runtime.OnceContent
import crow.runtime.Ui
import crow.runtime.currentUiScope
import crow.runtime.invokeUi
import crow.ui.node.FlowNode
import crow.ui.node.LNode

/**
 * A wrapping layout that places children horizontally and starts a new row when the available width
 * or [maxItemsInEachRow] is reached (RFC §9).
 *
 * Use [horizontalArrangement] (RTL-aware) to space or align items within each row,
 * [verticalArrangement] to space or align rows vertically, and [itemVerticalAlignment] (or
 * per-child [Modifier.align]) to align items of different heights inside a row. Region anchors and
 * hidden or dormant children take no space and contribute no gaps.
 *
 * Layout configuration parameters and [content] (`@OnceContent`) are read once at mount on the UI
 * thread.
 */
@Ui
@FusedTarget("FlowRowFused")
public inline fun FlowRow(
    modifier: Modifier = Modifier,
    horizontalArrangement: Arrangement = Arrangement.Start,
    verticalArrangement: Arrangement = Arrangement.Top,
    itemVerticalAlignment: Alignment.Vertical = Alignment.Top,
    maxItemsInEachRow: Int = Int.MAX_VALUE,
    @OnceContent content: @Ui () -> Unit,
) {
    FlowRowFused(
        modifier,
        horizontalArrangement,
        verticalArrangement,
        itemVerticalAlignment,
        maxItemsInEachRow,
        { _, _ -> },
        content,
    )
}

/**
 * A wrapping layout that places children vertically and starts a new column when the available
 * height or [maxItemsInEachColumn] is reached (RFC §9).
 *
 * Use [verticalArrangement] to space or align items within each column, [horizontalArrangement]
 * (RTL-aware) to space or align columns horizontally, and [itemHorizontalAlignment] (or per-child
 * [Modifier.align]) to align items of different widths inside a column. Region anchors and hidden
 * or dormant children take no space and contribute no gaps.
 *
 * Layout configuration parameters and [content] (`@OnceContent`) are read once at mount on the UI
 * thread.
 */
@Ui
@FusedTarget("FlowColumnFused")
public inline fun FlowColumn(
    modifier: Modifier = Modifier,
    verticalArrangement: Arrangement = Arrangement.Top,
    horizontalArrangement: Arrangement = Arrangement.Start,
    itemHorizontalAlignment: Alignment.Horizontal = Alignment.Start,
    maxItemsInEachColumn: Int = Int.MAX_VALUE,
    @OnceContent content: @Ui () -> Unit,
) {
    FlowColumnFused(
        modifier,
        verticalArrangement,
        horizontalArrangement,
        itemHorizontalAlignment,
        maxItemsInEachColumn,
        { _, _ -> },
        content,
    )
}

@Ui
@PublishedApi
internal inline fun FlowRowFused(
    modifier: Modifier = Modifier,
    horizontalArrangement: Arrangement = Arrangement.Start,
    verticalArrangement: Arrangement = Arrangement.Top,
    itemVerticalAlignment: Alignment.Vertical = Alignment.Top,
    maxItemsInEachRow: Int = Int.MAX_VALUE,
    @FusedModifiers fused: (LNode, UiEnv) -> Unit,
    @OnceContent content: @Ui () -> Unit,
) {
    val scope = currentUiScope() as UiNodeScope
    val node =
        FlowNode(
            horizontal = true,
            mainArrangement = horizontalArrangement.kind,
            mainSpacing = scope.env.px(horizontalArrangement.spacing),
            crossArrangement = verticalArrangement.kind,
            crossSpacing = scope.env.px(verticalArrangement.spacing),
            itemCrossAlign = itemVerticalAlignment.code,
            maxItemsInEachLine = maxItemsInEachRow,
        )
    container(scope, node, modifier, fused)
    invokeUi(content, scope.enter(node))
}

@Ui
@PublishedApi
internal inline fun FlowColumnFused(
    modifier: Modifier = Modifier,
    verticalArrangement: Arrangement = Arrangement.Top,
    horizontalArrangement: Arrangement = Arrangement.Start,
    itemHorizontalAlignment: Alignment.Horizontal = Alignment.Start,
    maxItemsInEachColumn: Int = Int.MAX_VALUE,
    @FusedModifiers fused: (LNode, UiEnv) -> Unit,
    @OnceContent content: @Ui () -> Unit,
) {
    val scope = currentUiScope() as UiNodeScope
    val node =
        FlowNode(
            horizontal = false,
            mainArrangement = verticalArrangement.kind,
            mainSpacing = scope.env.px(verticalArrangement.spacing),
            crossArrangement = horizontalArrangement.kind,
            crossSpacing = scope.env.px(horizontalArrangement.spacing),
            itemCrossAlign = itemHorizontalAlignment.code,
            maxItemsInEachLine = maxItemsInEachColumn,
        )
    container(scope, node, modifier, fused)
    invokeUi(content, scope.enter(node))
}
