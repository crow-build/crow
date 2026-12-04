package crow.markdown

import crow.markdown.parser.MarkdownParser
import crow.runtime.For
import crow.runtime.LayoutDirection
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.Read
import crow.signals.getValue
import crow.signals.onCleanup
import crow.signals.provideDelegate
import crow.signals.renderEffect
import crow.signals.setValue
import crow.signals.signal
import crow.signals.untrack
import crow.ui.Alignment
import crow.ui.AnnotatedText
import crow.ui.AnnotatedTextBuilder
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.ButtonBase
import crow.ui.Column
import crow.ui.ContentScale
import crow.ui.DisclosureBase
import crow.ui.DisclosureState
import crow.ui.Dp
import crow.ui.FontWeight
import crow.ui.HorizontalScroll
import crow.ui.Image
import crow.ui.LazyColumn
import crow.ui.LazyListScope
import crow.ui.LazyListState
import crow.ui.Modifier
import crow.ui.PaddingValues
import crow.ui.Role
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.ScrollState
import crow.ui.SelectableText
import crow.ui.SpanStyle
import crow.ui.Text
import crow.ui.TextAlign
import crow.ui.TextStyle
import crow.ui.UiThread
import crow.ui.Unspecified
import crow.ui.WithLayoutDirection
import crow.ui.appContext
import crow.ui.background
import crow.ui.border
import crow.ui.clickable
import crow.ui.clip
import crow.ui.copyToClipboard
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.heightIn
import crow.ui.layoutDirection
import crow.ui.padding
import crow.ui.semantics
import crow.ui.verticalScroll
import crow.ui.weight
import crow.ui.width

/** Annotation tag attached to clickable inline citation spans inside built [AnnotatedText]. */
public const val MARKDOWN_CITATION_TAG: String = "crow.markdown.citation"

/**
 * Renders static or live Markdown [content] using Crow's unstyled, themeable renderer.
 *
 * When [content] is a live reactive expression (e.g. a streaming message signal), updates feed
 * incrementally into an internal [StreamingMarkdownState] so finished blocks are never recreated or
 * re-measured. Set [virtualized] to `true` (with a bounded height on [modifier]) to back long
 * standalone documents with [LazyColumn], or use [LazyListScope.markdownItems] when embedding
 * inside an existing chat [LazyColumn].
 */
@Ui
public fun Markdown(
    content: String,
    @Once modifier: Modifier = Modifier,
    @Once style: MarkdownStyle = LocalMarkdownStyle.current,
    @Once components: MarkdownComponents = LocalMarkdownComponents.current,
    @Once options: MarkdownParserOptions = MarkdownParserOptions.Default,
    @Once callbacks: MarkdownCallbacks = MarkdownCallbacks.Empty,
    @Once selectable: Boolean = true,
    @Once virtualized: Boolean = false,
    @Once listState: LazyListState = LazyListState(),
    @Once imageContent: (@Ui (MarkdownInline.Image) -> Unit)? = null,
    @Once codeBlockContent: (@Ui (MarkdownBlock.CodeBlock) -> Unit)? = null,
) {
    val state = StreamingMarkdownState(initial = untrack { content }, options = options, finished = true)
    renderEffect({ content }) { next, prev ->
        if (prev != null && next != prev) {
            state.setText(next)
            state.finish()
        }
    }
    StreamingMarkdown(
        state = state,
        modifier = modifier,
        style = style,
        components = components,
        callbacks = callbacks,
        selectable = selectable,
        virtualized = virtualized,
        listState = listState,
        imageContent = imageContent,
        codeBlockContent = codeBlockContent,
    )
}

/**
 * Renders a live [StreamingMarkdownState] with zero recomposition on committed blocks.
 *
 * Committed blocks retain stable [MarkdownBlockEntry.id]s across streaming appends, so only the
 * active open tail block updates in place as tokens arrive.
 */
@Ui
public fun StreamingMarkdown(
    @Once state: StreamingMarkdownState,
    @Once modifier: Modifier = Modifier,
    @Once style: MarkdownStyle = LocalMarkdownStyle.current,
    @Once components: MarkdownComponents = LocalMarkdownComponents.current,
    @Once callbacks: MarkdownCallbacks = MarkdownCallbacks.Empty,
    @Once selectable: Boolean = true,
    @Once virtualized: Boolean = false,
    @Once listState: LazyListState = LazyListState(),
    @Once imageContent: (@Ui (MarkdownInline.Image) -> Unit)? = null,
    @Once codeBlockContent: (@Ui (MarkdownBlock.CodeBlock) -> Unit)? = null,
) {
    if (virtualized) {
        LazyColumn(
            modifier = modifier,
            state = listState,
            contentPadding = PaddingValues(0.dp),
        ) {
            markdownItems(
                state = state,
                keyPrefix = "md",
                style = style,
                components = components,
                callbacks = callbacks,
                selectable = selectable,
                imageContent = imageContent,
                codeBlockContent = codeBlockContent,
            )
        }
    } else {
        Column(
            modifier = modifier,
            verticalArrangement = Arrangement.spacedBy(style.blockSpacing),
        ) {
            For(state.blocks.value, key = { it.id }) { entry ->
                MarkdownBlockView(
                    block = entry.block,
                    style = style,
                    components = components,
                    callbacks = callbacks,
                    selectable = selectable,
                    imageContent = imageContent,
                    codeBlockContent = codeBlockContent,
                )
            }
        }
    }
}

/**
 * Reactive [StreamingMarkdown] overload observing a [Read]`<String>` directly.
 *
 * Feeds appended prefixes incrementally into an owner-scoped [StreamingMarkdownState], and calls
 * [StreamingMarkdownState.finish] automatically whenever [isStreaming] transitions to `false`.
 */
@Ui
public fun StreamingMarkdown(
    @Once content: Read<String>,
    @Once isStreaming: Read<Boolean>? = null,
    @Once modifier: Modifier = Modifier,
    @Once style: MarkdownStyle = LocalMarkdownStyle.current,
    @Once components: MarkdownComponents = LocalMarkdownComponents.current,
    @Once options: MarkdownParserOptions = MarkdownParserOptions.Default,
    @Once callbacks: MarkdownCallbacks = MarkdownCallbacks.Empty,
    @Once selectable: Boolean = true,
    @Once virtualized: Boolean = false,
    @Once listState: LazyListState = LazyListState(),
    @Once imageContent: (@Ui (MarkdownInline.Image) -> Unit)? = null,
    @Once codeBlockContent: (@Ui (MarkdownBlock.CodeBlock) -> Unit)? = null,
) {
    val initialFinished = isStreaming?.let { !untrack { it.value } } ?: false
    val state =
        StreamingMarkdownState(
            initial = untrack { content.value },
            options = options,
            finished = initialFinished,
        )
    renderEffect({ content.value }) { next, prev ->
        if (prev != null && next != prev) {
            state.setText(next)
            if (isStreaming != null && !untrack { isStreaming.value }) {
                state.finish()
            }
        }
    }
    if (isStreaming != null) {
        renderEffect({ isStreaming.value }) { streaming, _ ->
            if (!streaming) state.finish()
        }
    }
    StreamingMarkdown(
        state = state,
        modifier = modifier,
        style = style,
        components = components,
        callbacks = callbacks,
        selectable = selectable,
        virtualized = virtualized,
        listState = listState,
        imageContent = imageContent,
        codeBlockContent = codeBlockContent,
    )
}

/**
 * Reactive [StreamingMarkdown] overload taking a tracked lambda [content] (e.g. `{ msg.text }`).
 */
@Ui
public fun StreamingMarkdown(
    @Once content: () -> String,
    @Once isStreaming: (() -> Boolean)? = null,
    @Once modifier: Modifier = Modifier,
    @Once style: MarkdownStyle = LocalMarkdownStyle.current,
    @Once components: MarkdownComponents = LocalMarkdownComponents.current,
    @Once options: MarkdownParserOptions = MarkdownParserOptions.Default,
    @Once callbacks: MarkdownCallbacks = MarkdownCallbacks.Empty,
    @Once selectable: Boolean = true,
    @Once virtualized: Boolean = false,
    @Once listState: LazyListState = LazyListState(),
    @Once imageContent: (@Ui (MarkdownInline.Image) -> Unit)? = null,
    @Once codeBlockContent: (@Ui (MarkdownBlock.CodeBlock) -> Unit)? = null,
) {
    val initialFinished = isStreaming?.let { !untrack { it() } } ?: false
    val state =
        StreamingMarkdownState(
            initial = untrack { content() },
            options = options,
            finished = initialFinished,
        )
    renderEffect(content) { next, prev ->
        if (prev != null && next != prev) {
            state.setText(next)
            if (isStreaming != null && !untrack { isStreaming() }) {
                state.finish()
            }
        }
    }
    if (isStreaming != null) {
        renderEffect(isStreaming) { streaming, _ ->
            if (!streaming) state.finish()
        }
    }
    StreamingMarkdown(
        state = state,
        modifier = modifier,
        style = style,
        components = components,
        callbacks = callbacks,
        selectable = selectable,
        virtualized = virtualized,
        listState = listState,
        imageContent = imageContent,
        codeBlockContent = codeBlockContent,
    )
}

/**
 * Emits the blocks of [state] directly as keyed items inside an outer [LazyColumn] (such as a chat
 * conversation list), enabling block-by-block virtualization of long answers with zero nested
 * vertical scrolling.
 */
public fun LazyListScope.markdownItems(
    state: StreamingMarkdownState,
    keyPrefix: String = "md",
    style: MarkdownStyle = MarkdownStyle.Default,
    components: MarkdownComponents = MarkdownComponents.Default,
    callbacks: MarkdownCallbacks = MarkdownCallbacks.Empty,
    selectable: Boolean = true,
    imageContent: (@Ui (MarkdownInline.Image) -> Unit)? = null,
    codeBlockContent: (@Ui (MarkdownBlock.CodeBlock) -> Unit)? = null,
) {
    val blockEntries = state.blocks.value
    items(
        items = blockEntries,
        key = { entry -> "$keyPrefix:${entry.id}" },
    ) { entry ->
        Box(Modifier.fillMaxWidth().padding(bottom = style.blockSpacing)) {
            MarkdownBlockView(
                block = entry.block,
                style = style,
                components = components,
                callbacks = callbacks,
                selectable = selectable,
                imageContent = imageContent,
                codeBlockContent = codeBlockContent,
            )
        }
    }
}

/**
 * Emits a static [MarkdownDocument] (or raw Markdown string parsed via [MarkdownParser]) directly
 * as keyed items inside an outer [LazyColumn].
 */
public fun LazyListScope.markdownItems(
    document: MarkdownDocument,
    keyPrefix: String = "md",
    style: MarkdownStyle = MarkdownStyle.Default,
    components: MarkdownComponents = MarkdownComponents.Default,
    callbacks: MarkdownCallbacks = MarkdownCallbacks.Empty,
    selectable: Boolean = true,
    imageContent: (@Ui (MarkdownInline.Image) -> Unit)? = null,
    codeBlockContent: (@Ui (MarkdownBlock.CodeBlock) -> Unit)? = null,
) {
    itemsIndexed(
        items = document.blocks,
        key = { index, _ -> "$keyPrefix:$index" },
    ) { _, block ->
        Box(Modifier.fillMaxWidth().padding(bottom = style.blockSpacing)) {
            MarkdownBlockView(
                block = block,
                style = style,
                components = components,
                callbacks = callbacks,
                selectable = selectable,
                imageContent = imageContent,
                codeBlockContent = codeBlockContent,
            )
        }
    }
}

/**
 * Renders a single [MarkdownBlock] with automatic RTL/LTR direction handling, TalkBack semantics,
 * selection support, and optional custom [imageContent] / [codeBlockContent] slots.
 */
@Ui
public fun MarkdownBlockView(
    block: MarkdownBlock,
    @Once style: MarkdownStyle = LocalMarkdownStyle.current,
    @Once components: MarkdownComponents = LocalMarkdownComponents.current,
    @Once callbacks: MarkdownCallbacks = MarkdownCallbacks.Empty,
    @Once selectable: Boolean = true,
    @Once listDepth: Int = 0,
    @Once imageContent: (@Ui (MarkdownInline.Image) -> Unit)? = null,
    @Once codeBlockContent: (@Ui (MarkdownBlock.CodeBlock) -> Unit)? = null,
) {
    val ambientDir = layoutDirection()
    when (val b = block) {
        is MarkdownBlock.Paragraph -> {
            val dir by { b.detectDirection() ?: ambientDir.value }
            DirectionScope(dir) {
                ParagraphBlockView(
                    inlines = b.inlines,
                    textStyle = style.bodyStyle,
                    style = style,
                    components = components,
                    callbacks = callbacks,
                    selectable = selectable,
                    isRtl = dir == LayoutDirection.Rtl,
                    imageContent = imageContent,
                )
            }
        }
        is MarkdownBlock.Heading -> {
            val dir by { b.detectDirection() ?: ambientDir.value }
            DirectionScope(dir) {
                HeadingBlockView(
                    heading = b,
                    style = style,
                    components = components,
                    callbacks = callbacks,
                    selectable = selectable,
                    isRtl = dir == LayoutDirection.Rtl,
                )
            }
        }
        MarkdownBlock.ThematicBreak -> {
            Box(
                Modifier.fillMaxWidth()
                    .padding(vertical = 4.dp)
                    .height(1.dp)
                    .background(style.dividerColor)
                    .semantics { contentDescription = "Horizontal divider" }
            )
        }
        is MarkdownBlock.BlockQuote -> {
            val dir by { b.detectDirection() ?: ambientDir.value }
            DirectionScope(dir) {
                BlockQuoteView(
                    quote = b,
                    style = style,
                    components = components,
                    callbacks = callbacks,
                    selectable = selectable,
                    listDepth = listDepth,
                    imageContent = imageContent,
                    codeBlockContent = codeBlockContent,
                )
            }
        }
        is MarkdownBlock.BulletList -> {
            val dir by { b.detectDirection() ?: ambientDir.value }
            DirectionScope(dir) {
                BulletListView(
                    list = b,
                    style = style,
                    components = components,
                    callbacks = callbacks,
                    selectable = selectable,
                    listDepth = listDepth,
                    imageContent = imageContent,
                    codeBlockContent = codeBlockContent,
                )
            }
        }
        is MarkdownBlock.OrderedList -> {
            val dir by { b.detectDirection() ?: ambientDir.value }
            DirectionScope(dir) {
                OrderedListView(
                    list = b,
                    style = style,
                    components = components,
                    callbacks = callbacks,
                    selectable = selectable,
                    listDepth = listDepth,
                    imageContent = imageContent,
                    codeBlockContent = codeBlockContent,
                )
            }
        }
        is MarkdownBlock.CodeBlock -> {
            if (codeBlockContent != null) {
                codeBlockContent(b)
            } else {
                CodeBlockView(
                    block = b,
                    style = style,
                    components = components,
                    callbacks = callbacks,
                    selectable = selectable,
                )
            }
        }
        is MarkdownBlock.Table -> {
            val dir by { b.detectDirection() ?: ambientDir.value }
            DirectionScope(dir) {
                TableBlockView(
                    table = b,
                    style = style,
                    components = components,
                    callbacks = callbacks,
                    selectable = selectable,
                    isRtl = dir == LayoutDirection.Rtl,
                )
            }
        }
        is MarkdownBlock.DetailsBlock -> {
            val dir by { b.detectDirection() ?: ambientDir.value }
            DirectionScope(dir) {
                DetailsBlockView(
                    details = b,
                    style = style,
                    components = components,
                    callbacks = callbacks,
                    selectable = selectable,
                    isRtl = dir == LayoutDirection.Rtl,
                    listDepth = listDepth,
                    imageContent = imageContent,
                    codeBlockContent = codeBlockContent,
                )
            }
        }
        is MarkdownBlock.MathBlock -> {
            MathBlockView(block = b, style = style)
        }
        is MarkdownBlock.MermaidBlock -> {
            MermaidBlockView(
                block = b,
                style = style,
                components = components,
                callbacks = callbacks,
            )
        }
        is MarkdownBlock.FootnoteDefinitionBlock -> {
            val dir by { b.detectDirection() ?: ambientDir.value }
            DirectionScope(dir) {
                FootnoteBlockView(
                    footnote = b,
                    style = style,
                    components = components,
                    callbacks = callbacks,
                    selectable = selectable,
                    imageContent = imageContent,
                    codeBlockContent = codeBlockContent,
                )
            }
        }
    }
}

@Ui
private fun DirectionScope(
    direction: LayoutDirection,
    content: @Ui () -> Unit,
) {
    if (direction == LayoutDirection.Rtl) {
        WithLayoutDirection(LayoutDirection.Rtl, content)
    } else {
        WithLayoutDirection(LayoutDirection.Ltr, content)
    }
}

@Ui
private fun ParagraphBlockView(
    inlines: List<MarkdownInline>,
    @Once textStyle: TextStyle,
    @Once style: MarkdownStyle,
    @Once components: MarkdownComponents,
    @Once callbacks: MarkdownCallbacks,
    @Once selectable: Boolean,
    isRtl: Boolean,
    @Once imageContent: (@Ui (MarkdownInline.Image) -> Unit)?,
) {
    val images by { inlines.filterIsInstance<MarkdownInline.Image>() }
    val hasNonImage by { inlines.any { it !is MarkdownInline.Image } }
    val annotated by { buildInlineAnnotatedText(inlines, style, components, isRtl) }
    val citationMap by { collectCitationMap(inlines) }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (hasNonImage && annotated.text.isNotEmpty()) {
            InlineRichText(
                annotated = annotated,
                textStyle = textStyle,
                color = style.textColor,
                selectable = selectable,
                modifier = Modifier.fillMaxWidth(),
                onAnnotationClick = { tag, value ->
                    dispatchAnnotationClick(tag, value, citationMap, callbacks)
                },
            )
        }
        if (images.isNotEmpty()) {
            val indexedImages by { images.withIndex().toList() }
            For(indexedImages, key = { "${it.index}:${it.value.url}" }) { entry ->
                val img by { entry.value }
                if (imageContent != null) {
                    imageContent(img)
                } else {
                    DefaultMarkdownImage(img, style, callbacks)
                }
            }
        }
    }
}

@Ui
private fun DefaultMarkdownImage(
    image: MarkdownInline.Image,
    @Once style: MarkdownStyle,
    @Once callbacks: MarkdownCallbacks,
) {
    val shape = RoundedCornerShape(style.cornerRadius)
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .let { base ->
                    val onClick = callbacks.onImageClick
                    if (onClick != null) base.clickable { onClick(untrack { image }) } else base
                },
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Image(
            source = image.url,
            contentDescription = untrack { image.alt.ifEmpty { "Image" } },
            modifier =
                Modifier.fillMaxWidth()
                    .height(180.dp)
                    .clip(shape)
                    .background(style.codeBackground, shape),
            contentScale = ContentScale.Fit,
            placeholder = style.codeBackground,
            error = style.codeHeaderBackground,
        )
        val captionText by { image.title?.ifEmpty { null } ?: image.alt.ifEmpty { null } ?: "" }
        if (captionText.isNotEmpty()) {
            Text(
                text = captionText,
                style = style.captionStyle,
                color = style.mutedTextColor,
            )
        }
    }
}

@Ui
private fun HeadingBlockView(
    heading: MarkdownBlock.Heading,
    @Once style: MarkdownStyle,
    @Once components: MarkdownComponents,
    @Once callbacks: MarkdownCallbacks,
    @Once selectable: Boolean,
    isRtl: Boolean,
) {
    val resolvedStyle by { style.headingStyle(heading.level) }
    val annotated by { buildInlineAnnotatedText(heading.inlines, style, components, isRtl) }
    val citationMap by { collectCitationMap(heading.inlines) }
    val headingModifier =
        Modifier.fillMaxWidth()
            .padding(top = style.headingTopSpacing)
            .semantics {
                heading()
                stateDescription { "Heading level ${heading.level}" }
            }
    if (selectable) {
        SelectableText(
            text = annotated,
            style = resolvedStyle,
            color = style.textColor,
            modifier = headingModifier,
            onLinkClick = { tag, value ->
                dispatchAnnotationClick(tag, value, citationMap, callbacks)
            },
        )
    } else {
        Text(
            text = annotated,
            style = resolvedStyle,
            color = style.textColor,
            modifier = headingModifier,
            onLinkClick = { tag, value ->
                dispatchAnnotationClick(tag, value, citationMap, callbacks)
            },
        )
    }
}

@Ui
private fun BlockQuoteView(
    quote: MarkdownBlock.BlockQuote,
    @Once style: MarkdownStyle,
    @Once components: MarkdownComponents,
    @Once callbacks: MarkdownCallbacks,
    @Once selectable: Boolean,
    @Once listDepth: Int,
    @Once imageContent: (@Ui (MarkdownInline.Image) -> Unit)?,
    @Once codeBlockContent: (@Ui (MarkdownBlock.CodeBlock) -> Unit)?,
) {
    val indexed by { quote.children.withIndex().toList() }
    val shape = RoundedCornerShape(4.dp)
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .background(style.quoteBackground, shape)
                .padding(vertical = 2.dp)
                .semantics { contentDescription = "Block quote" },
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            Modifier.width(style.quoteBarWidth)
                .height(22.dp)
                .background(style.quoteBarColor, RoundedCornerShape(2.dp))
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(style.blockSpacing),
        ) {
            For(indexed, key = { it.index }) { entry ->
                MarkdownBlockView(
                    block = entry.value,
                    style = style.copy(textColor = style.mutedTextColor),
                    components = components,
                    callbacks = callbacks,
                    selectable = selectable,
                    listDepth = listDepth,
                    imageContent = imageContent,
                    codeBlockContent = codeBlockContent,
                )
            }
        }
    }
}

@Ui
private fun BulletListView(
    list: MarkdownBlock.BulletList,
    @Once style: MarkdownStyle,
    @Once components: MarkdownComponents,
    @Once callbacks: MarkdownCallbacks,
    @Once selectable: Boolean,
    @Once listDepth: Int,
    @Once imageContent: (@Ui (MarkdownInline.Image) -> Unit)?,
    @Once codeBlockContent: (@Ui (MarkdownBlock.CodeBlock) -> Unit)?,
) {
    val indexed by { list.items.withIndex().toList() }
    val marker =
        components.bulletMarkers[listDepth % components.bulletMarkers.size.coerceAtLeast(1)]
    val itemGap = untrack { if (list.tight) 4.dp else 10.dp }
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .padding(start = if (listDepth > 0) style.listIndent else 4.dp)
                .semantics {
                    contentDescription { "List, ${list.items.size} items" }
                },
        verticalArrangement = Arrangement.spacedBy(itemGap),
    ) {
        For(indexed, key = { it.index }) { entry ->
            val item by { entry.value }
            val checked by { item.checked }
            val prefixText by {
                when (checked) {
                    true -> "☑"
                    false -> "☐"
                    null -> marker
                }
            }
            val itemSemantics =
                Modifier.fillMaxWidth().semantics {
                    checked { item.checked }
                }
            Row(
                modifier = itemSemantics,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.Top,
            ) {
                Text(
                    text = prefixText,
                    style = style.bodyStyle,
                    color = if (checked == true) style.linkColor else style.mutedTextColor,
                )
                val childIndexed by { item.children.withIndex().toList() }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    For(childIndexed, key = { it.index }) { childEntry ->
                        MarkdownBlockView(
                            block = childEntry.value,
                            style = style,
                            components = components,
                            callbacks = callbacks,
                            selectable = selectable,
                            listDepth = listDepth + 1,
                            imageContent = imageContent,
                            codeBlockContent = codeBlockContent,
                        )
                    }
                }
            }
        }
    }
}

@Ui
private fun OrderedListView(
    list: MarkdownBlock.OrderedList,
    @Once style: MarkdownStyle,
    @Once components: MarkdownComponents,
    @Once callbacks: MarkdownCallbacks,
    @Once selectable: Boolean,
    @Once listDepth: Int,
    @Once imageContent: (@Ui (MarkdownInline.Image) -> Unit)?,
    @Once codeBlockContent: (@Ui (MarkdownBlock.CodeBlock) -> Unit)?,
) {
    val indexed by { list.items.withIndex().toList() }
    val itemGap = untrack { if (list.tight) 4.dp else 10.dp }
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .padding(start = if (listDepth > 0) style.listIndent else 4.dp)
                .semantics {
                    contentDescription { "Ordered list, ${list.items.size} items" }
                },
        verticalArrangement = Arrangement.spacedBy(itemGap),
    ) {
        For(indexed, key = { it.index }) { entry ->
            val numLabel by { "${list.startNumber + entry.index}${list.delimiter}" }
            val childIndexed by { entry.value.children.withIndex().toList() }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.Top,
            ) {
                Text(
                    text = numLabel,
                    style = style.bodyStyle,
                    color = style.mutedTextColor,
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    For(childIndexed, key = { it.index }) { childEntry ->
                        MarkdownBlockView(
                            block = childEntry.value,
                            style = style,
                            components = components,
                            callbacks = callbacks,
                            selectable = selectable,
                            listDepth = listDepth + 1,
                            imageContent = imageContent,
                            codeBlockContent = codeBlockContent,
                        )
                    }
                }
            }
        }
    }
}

@Ui
private fun CodeBlockView(
    block: MarkdownBlock.CodeBlock,
    @Once style: MarkdownStyle,
    @Once components: MarkdownComponents,
    @Once callbacks: MarkdownCallbacks,
    @Once selectable: Boolean,
) {
    var wrapLines by signal(components.defaultWrapCode)
    var copied by signal(false)
    var cancelCopiedReset: (() -> Unit)? = null
    onCleanup {
        cancelCopiedReset?.invoke()
        cancelCopiedReset = null
    }

    val ctx = appContext()
    val initialLang = CodeLanguage.fromInfoString(untrack { block.language ?: block.info })
    var highlighter = IncrementalCodeHighlighter(initialLang)

    val langLabel by { components.formatLanguageLabel(block.language ?: block.info) }
    val highlighted by {
        val lang = CodeLanguage.fromInfoString(block.language ?: block.info)
        if (highlighter.language != lang) {
            highlighter = IncrementalCodeHighlighter(lang)
        }
        highlighter.highlight(block.code, style.syntaxColors)
    }
    val lineNumbersText by {
        val count = block.code.count { it == '\n' } + 1
        (1..count).joinToString("\n")
    }
    val shape = RoundedCornerShape(style.cornerRadius)

    // Code blocks always render LTR regardless of surrounding Persian/Arabic/Hebrew prose.
    WithLayoutDirection(LayoutDirection.Ltr) {
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .clip(shape)
                    .background(style.codeBackground, shape)
                    .border(1.dp, style.codeBorderColor, shape)
                    .semantics {
                        contentDescription { "Code block, $langLabel" }
                    }
        ) {
            // Header bar with language label, wrap toggle, and copy button
            Row(
                modifier =
                    Modifier.fillMaxWidth()
                        .background(style.codeHeaderBackground)
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = langLabel,
                    style = style.captionStyle,
                    color = style.mutedTextColor,
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (components.showCodeWrapToggle) {
                        val wrapBtnLabel by {
                            if (wrapLines) components.scrollLabel else components.wrapLabel
                        }
                        ButtonBase(
                            onClick = { wrapLines = !wrapLines },
                            style = components.actionButtonStyle,
                            modifier =
                                Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                    .semantics {
                                        role = Role.Button
                                        stateDescription {
                                            if (wrapLines) "Line wrapping enabled" else "Horizontal scroll enabled"
                                        }
                                    },
                        ) {
                            Text(
                                text = wrapBtnLabel,
                                style = style.captionStyle,
                                color = style.mutedTextColor,
                            )
                        }
                    }
                    if (components.showCodeCopyButton) {
                        val copyBtnLabel by {
                            if (copied) components.copiedLabel else components.copyLabel
                        }
                        ButtonBase(
                            onClick = {
                                val currentCode = untrack { block.code }
                                val currentLang = untrack { block.language }
                                ctx.copyToClipboard(currentCode, currentLang ?: "code")
                                callbacks.onCodeCopy?.invoke(currentCode, currentLang)
                                copied = true
                                cancelCopiedReset?.invoke()
                                if (components.copiedFeedbackDurationMs > 0L) {
                                    cancelCopiedReset =
                                        UiThread.postDelayed(components.copiedFeedbackDurationMs) {
                                            copied = false
                                            cancelCopiedReset = null
                                        }
                                }
                            },
                            style = components.actionButtonStyle,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        ) {
                            Text(
                                text = copyBtnLabel,
                                style = style.captionStyle,
                                color = if (copied) style.linkColor else style.mutedTextColor,
                            )
                        }
                    }
                }
            }

            // Code body: either soft-wrapped or horizontally scrollable (cooperating with HorizontalPager)
            if (wrapLines) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    if (components.showLineNumbers) {
                        Text(
                            text = lineNumbersText,
                            style = style.codeStyle,
                            color = style.mutedTextColor,
                            textAlign = TextAlign.End,
                        )
                    }
                    Box(Modifier.weight(1f)) {
                        CodeTextNode(
                            annotated = highlighted,
                            codeStyle = style.codeStyle,
                            color = style.syntaxColors.plain,
                            softWrap = true,
                            selectable = selectable,
                        )
                    }
                }
            } else {
                val hScroll = ScrollState()
                HorizontalScroll(modifier = Modifier.fillMaxWidth(), state = hScroll) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        if (components.showLineNumbers) {
                            Text(
                                text = lineNumbersText,
                                style = style.codeStyle,
                                color = style.mutedTextColor,
                                textAlign = TextAlign.End,
                            )
                        }
                        CodeTextNode(
                            annotated = highlighted,
                            codeStyle = style.codeStyle,
                            color = style.syntaxColors.plain,
                            softWrap = false,
                            selectable = selectable,
                        )
                    }
                }
            }
        }
    }
}

@Ui
private fun CodeTextNode(
    annotated: AnnotatedText,
    @Once codeStyle: TextStyle,
    @Once color: Int,
    @Once softWrap: Boolean,
    @Once selectable: Boolean,
) {
    val monoAnnotated by {
        if (annotated.text.isEmpty()) annotated
        else
            annotated.copy(
                spanStyles =
                    listOf(
                        crow.ui.SpanRange(
                            SpanStyle(monospace = true),
                            0,
                            annotated.text.length,
                        )
                    ) + annotated.spanStyles
            )
    }
    if (selectable) {
        SelectableText(
            text = monoAnnotated,
            style = codeStyle,
            color = color,
            softWrap = softWrap,
        )
    } else {
        Text(
            text = monoAnnotated,
            style = codeStyle,
            color = color,
            softWrap = softWrap,
        )
    }
}

@Ui
private fun TableBlockView(
    table: MarkdownBlock.Table,
    @Once style: MarkdownStyle,
    @Once components: MarkdownComponents,
    @Once callbacks: MarkdownCallbacks,
    @Once selectable: Boolean,
    isRtl: Boolean,
) {
    val colWidths by { computeTableColumnWidths(table) }
    val shape = RoundedCornerShape(style.cornerRadius)
    val hScroll = ScrollState()
    val usePinnedBodyScroll by {
        style.maxTableBodyHeight != Dp.Unspecified &&
            table.rows.size > style.tablePinnedHeaderRowThreshold
    }

    Column(
        modifier =
            Modifier.fillMaxWidth()
                .clip(shape)
                .border(1.dp, style.tableBorderColor, shape)
                .semantics {
                    contentDescription {
                        "Table, ${table.headers.size} columns, ${table.rows.size} rows"
                    }
                }
    ) {
        if (callbacks.onTableExpand != null && components.showTableExpandButton) {
            Row(
                modifier =
                    Modifier.fillMaxWidth()
                        .background(style.tableHeaderBackground)
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ButtonBase(
                    onClick = { callbacks.onTableExpand.invoke(untrack { table }) },
                    style = components.actionButtonStyle,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = components.expandTableLabel,
                        style = style.captionStyle,
                        color = style.mutedTextColor,
                    )
                }
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(style.tableBorderColor))
        }

        // Single synchronized HorizontalScroll keeps pinned header and body columns aligned.
        HorizontalScroll(modifier = Modifier.fillMaxWidth(), state = hScroll) {
            Column {
                // Pinned header row
                val headerEntries by { table.headers.withIndex().toList() }
                Row(modifier = Modifier.background(style.tableHeaderBackground)) {
                    For(headerEntries, key = { it.index }) { entry ->
                        val colWidth by { colWidths.getOrElse(entry.index) { 96f }.dp }
                        val align by { table.alignments.getOrElse(entry.index) { TableAlignment.None } }
                        TableCellView(
                            cell = entry.value,
                            widthDp = colWidth,
                            alignment = align,
                            textStyle = style.tableHeaderStyle,
                            style = style,
                            components = components,
                            callbacks = callbacks,
                            selectable = selectable,
                            isRtl = isRtl,
                        )
                    }
                }
                Box(Modifier.fillMaxWidth().height(1.dp).background(style.tableBorderColor))

                // Body rows (vertically scrollable with pinned header above when tall)
                val rowEntries by { table.rows.withIndex().toList() }
                if (usePinnedBodyScroll) {
                    val vScroll = ScrollState()
                    Column(
                        modifier =
                            Modifier.heightIn(max = style.maxTableBodyHeight).verticalScroll(vScroll)
                    ) {
                        TableBodyRows(
                            rowEntries = rowEntries,
                            colWidths = colWidths,
                            alignments = table.alignments,
                            style = style,
                            components = components,
                            callbacks = callbacks,
                            selectable = selectable,
                            isRtl = isRtl,
                        )
                    }
                } else {
                    Column {
                        TableBodyRows(
                            rowEntries = rowEntries,
                            colWidths = colWidths,
                            alignments = table.alignments,
                            style = style,
                            components = components,
                            callbacks = callbacks,
                            selectable = selectable,
                            isRtl = isRtl,
                        )
                    }
                }
            }
        }
    }
}

@Ui
private fun TableBodyRows(
    rowEntries: List<IndexedValue<List<TableCell>>>,
    colWidths: List<Float>,
    alignments: List<TableAlignment>,
    @Once style: MarkdownStyle,
    @Once components: MarkdownComponents,
    @Once callbacks: MarkdownCallbacks,
    @Once selectable: Boolean,
    isRtl: Boolean,
) {
    For(rowEntries, key = { it.index }) { rowEntry ->
        val striped = rowEntry.index % 2 == 1
        val cellEntries by { rowEntry.value.withIndex().toList() }
        Column {
            if (rowEntry.index > 0) {
                Box(Modifier.fillMaxWidth().height(1.dp).background(style.tableBorderColor))
            }
            Row(
                modifier =
                    if (striped && style.tableStripeBackground != 0) {
                        Modifier.background(style.tableStripeBackground)
                    } else {
                        Modifier
                    }
            ) {
                For(cellEntries, key = { it.index }) { cellEntry ->
                    val colWidth by { colWidths.getOrElse(cellEntry.index) { 96f }.dp }
                    val align by { alignments.getOrElse(cellEntry.index) { TableAlignment.None } }
                    TableCellView(
                        cell = cellEntry.value,
                        widthDp = colWidth,
                        alignment = align,
                        textStyle = style.tableCellStyle,
                        style = style,
                        components = components,
                        callbacks = callbacks,
                        selectable = selectable,
                        isRtl = isRtl,
                    )
                }
            }
        }
    }
}

@Ui
private fun TableCellView(
    cell: TableCell,
    widthDp: Dp,
    alignment: TableAlignment,
    @Once textStyle: TextStyle,
    @Once style: MarkdownStyle,
    @Once components: MarkdownComponents,
    @Once callbacks: MarkdownCallbacks,
    @Once selectable: Boolean,
    isRtl: Boolean,
) {
    val resolvedAlign by {
        when (alignment) {
            TableAlignment.Left, TableAlignment.None -> TextAlign.Start
            TableAlignment.Center -> TextAlign.Center
            TableAlignment.Right -> TextAlign.End
        }
    }
    val cellStyle by { textStyle.copy(textAlign = resolvedAlign) }
    val annotated by { buildInlineAnnotatedText(cell.inlines, style, components, isRtl) }
    val citationMap by { collectCitationMap(cell.inlines) }
    Box(
        modifier = Modifier.width { widthDp }.padding(horizontal = 10.dp, vertical = 7.dp),
    ) {
        if (selectable) {
            SelectableText(
                text = annotated,
                style = cellStyle,
                color = style.textColor,
                modifier = Modifier.fillMaxWidth(),
                onLinkClick = { tag, value ->
                    dispatchAnnotationClick(tag, value, citationMap, callbacks)
                },
            )
        } else {
            Text(
                text = annotated,
                style = cellStyle,
                color = style.textColor,
                modifier = Modifier.fillMaxWidth(),
                onLinkClick = { tag, value ->
                    dispatchAnnotationClick(tag, value, citationMap, callbacks)
                },
            )
        }
    }
}

private fun computeTableColumnWidths(table: MarkdownBlock.Table): List<Float> {
    val cols = table.headers.size
    if (cols == 0) return emptyList()
    return List(cols) { c ->
        var maxChars = table.headers[c].inlines.toPlainText().length
        for (row in table.rows) {
            val len = row.getOrNull(c)?.inlines?.toPlainText()?.length ?: 0
            if (len > maxChars) maxChars = len
        }
        (maxChars * 8.2f + 26f).coerceIn(76f, 240f)
    }
}

@Ui
private fun DetailsBlockView(
    details: MarkdownBlock.DetailsBlock,
    @Once style: MarkdownStyle,
    @Once components: MarkdownComponents,
    @Once callbacks: MarkdownCallbacks,
    @Once selectable: Boolean,
    isRtl: Boolean,
    @Once listDepth: Int,
    @Once imageContent: (@Ui (MarkdownInline.Image) -> Unit)?,
    @Once codeBlockContent: (@Ui (MarkdownBlock.CodeBlock) -> Unit)?,
) {
    val disclosureState = DisclosureState(initialExpanded = untrack { details.openByDefault })
    val shape = RoundedCornerShape(style.cornerRadius)
    val summaryAnnotated by { buildInlineAnnotatedText(details.summary, style, components, isRtl) }
    val childEntries by { details.children.withIndex().toList() }

    DisclosureBase(
        state = disclosureState,
        modifier =
            Modifier.fillMaxWidth()
                .clip(shape)
                .background(style.detailsBackground, shape)
                .border(1.dp, style.detailsBorderColor, shape),
        triggerStyle = components.detailsTriggerStyle,
        trigger = { expanded ->
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (expanded) "▾" else "▸",
                    style = style.bodyStyle,
                    color = style.mutedTextColor,
                )
                Text(
                    text = summaryAnnotated,
                    style = style.bodyStyle.copy(fontWeight = FontWeight.SemiBold),
                    color = style.textColor,
                    modifier = Modifier.weight(1f),
                )
            }
        },
    ) {
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .padding(start = 12.dp, top = 0.dp, end = 12.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(style.blockSpacing),
        ) {
            For(childEntries, key = { it.index }) { entry ->
                MarkdownBlockView(
                    block = entry.value,
                    style = style,
                    components = components,
                    callbacks = callbacks,
                    selectable = selectable,
                    listDepth = listDepth,
                    imageContent = imageContent,
                    codeBlockContent = codeBlockContent,
                )
            }
        }
    }
}

@Ui
private fun FootnoteBlockView(
    footnote: MarkdownBlock.FootnoteDefinitionBlock,
    @Once style: MarkdownStyle,
    @Once components: MarkdownComponents,
    @Once callbacks: MarkdownCallbacks,
    @Once selectable: Boolean,
    @Once imageContent: (@Ui (MarkdownInline.Image) -> Unit)?,
    @Once codeBlockContent: (@Ui (MarkdownBlock.CodeBlock) -> Unit)?,
) {
    val childEntries by { footnote.children.withIndex().toList() }
    val indexLabel by { "[${footnote.index}]" }
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .padding(top = 4.dp)
                .semantics {
                    contentDescription { "Footnote ${footnote.index}" }
                },
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = indexLabel,
            style = style.captionStyle,
            color = style.citationTextColor,
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            For(childEntries, key = { it.index }) { entry ->
                MarkdownBlockView(
                    block = entry.value,
                    style = style.copy(bodyStyle = style.captionStyle, textColor = style.mutedTextColor),
                    components = components,
                    callbacks = callbacks,
                    selectable = selectable,
                    imageContent = imageContent,
                    codeBlockContent = codeBlockContent,
                )
            }
        }
    }
}

@Ui
private fun InlineRichText(
    annotated: AnnotatedText,
    @Once textStyle: TextStyle,
    @Once color: Int,
    @Once selectable: Boolean,
    @Once modifier: Modifier,
    @Once onAnnotationClick: (tag: String, value: String) -> Unit,
) {
    if (selectable) {
        SelectableText(
            text = annotated,
            style = textStyle,
            color = color,
            modifier = modifier,
            onLinkClick = onAnnotationClick,
        )
    } else {
        Text(
            text = annotated,
            style = textStyle,
            color = color,
            modifier = modifier,
            onLinkClick = onAnnotationClick,
        )
    }
}

private fun dispatchAnnotationClick(
    tag: String,
    value: String,
    citations: Map<String, MarkdownInline.Citation>,
    callbacks: MarkdownCallbacks,
) {
    when (tag) {
        AnnotatedText.LINK_TAG -> callbacks.onLinkClick?.invoke(value)
        MARKDOWN_CITATION_TAG -> {
            val cite = citations[value] ?: MarkdownInline.Citation(value, value)
            callbacks.onCitationClick?.invoke(cite)
        }
    }
}

private fun collectCitationMap(inlines: List<MarkdownInline>): Map<String, MarkdownInline.Citation> {
    var map: HashMap<String, MarkdownInline.Citation>? = null
    fun walk(list: List<MarkdownInline>) {
        for (node in list) {
            when (node) {
                is MarkdownInline.Citation -> {
                    val m = map ?: HashMap<String, MarkdownInline.Citation>().also { map = it }
                    m[node.key] = node
                }
                is MarkdownInline.Emphasis -> walk(node.children)
                is MarkdownInline.Strong -> walk(node.children)
                is MarkdownInline.Strikethrough -> walk(node.children)
                is MarkdownInline.Link -> walk(node.children)
                else -> Unit
            }
        }
    }
    walk(inlines)
    return map ?: emptyMap()
}

/**
 * Builds an immutable [AnnotatedText] from [inlines] applying [style] spans, link & citation
 * annotations, and LTR Unicode isolation for inline code/math embedded inside RTL prose.
 */
public fun buildInlineAnnotatedText(
    inlines: List<MarkdownInline>,
    style: MarkdownStyle = MarkdownStyle.Default,
    components: MarkdownComponents = MarkdownComponents.Default,
    isRtlContext: Boolean = false,
): AnnotatedText {
    val builder = AnnotatedTextBuilder()
    appendInlinesToBuilder(inlines, builder, style, components, isRtlContext)
    return builder.toAnnotatedText()
}

private fun appendInlinesToBuilder(
    inlines: List<MarkdownInline>,
    builder: AnnotatedTextBuilder,
    style: MarkdownStyle,
    components: MarkdownComponents,
    isRtlContext: Boolean,
) {
    for (node in inlines) {
        when (node) {
            is MarkdownInline.Text -> builder.append(node.literal)
            is MarkdownInline.Emphasis -> {
                builder.withStyle(SpanStyle(italic = true)) {
                    appendInlinesToBuilder(node.children, this, style, components, isRtlContext)
                }
            }
            is MarkdownInline.Strong -> {
                builder.withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                    appendInlinesToBuilder(node.children, this, style, components, isRtlContext)
                }
            }
            is MarkdownInline.Strikethrough -> {
                builder.withStyle(SpanStyle(strikethrough = true)) {
                    appendInlinesToBuilder(node.children, this, style, components, isRtlContext)
                }
            }
            is MarkdownInline.CodeSpan -> {
                val display = if (isRtlContext) isolateLtr(node.code) else node.code
                builder.withStyle(
                    SpanStyle(
                        color = style.inlineCodeColor,
                        background = style.inlineCodeBackground,
                        monospace = true,
                        fontSizeSp = (style.bodyStyle.fontSizeSp * 0.9f).coerceAtLeast(11f),
                    )
                ) {
                    append(" $display ")
                }
            }
            is MarkdownInline.Link -> {
                builder.withLink(
                    url = node.destination,
                    style = SpanStyle(color = style.linkColor, underline = true),
                ) {
                    appendInlinesToBuilder(node.children, this, style, components, isRtlContext)
                }
            }
            is MarkdownInline.Image -> {
                // Standalone images are rendered as image blocks in ParagraphBlockView.
            }
            MarkdownInline.SoftBreak -> builder.append(' ')
            MarkdownInline.HardBreak -> builder.append('\n')
            is MarkdownInline.InlineMath -> {
                val rendered = node.ast.toInlineDisplayString()
                val display = if (isRtlContext) isolateLtr(rendered) else rendered
                builder.withStyle(SpanStyle(italic = true)) {
                    append(display)
                }
            }
            is MarkdownInline.Citation -> {
                val label = components.formatCitationLabel(node)
                builder.withAnnotation(MARKDOWN_CITATION_TAG, node.key) {
                    withStyle(
                        SpanStyle(
                            color = style.citationTextColor,
                            background = style.citationBackground,
                            fontSizeSp = (style.bodyStyle.fontSizeSp * 0.8f).coerceAtLeast(10f),
                            fontWeight = FontWeight.SemiBold,
                        )
                    ) {
                        append(label)
                    }
                }
            }
        }
    }
}
