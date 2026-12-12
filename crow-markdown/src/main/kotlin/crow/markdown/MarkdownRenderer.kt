package crow.markdown

import android.net.Uri
import crow.markdown.parser.MarkdownParser
import java.util.Locale
import crow.runtime.For
import crow.runtime.LayoutDirection
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.Context as CrowContext
import crow.signals.Read
import crow.signals.contextOf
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
import crow.ui.CompositingStrategy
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
import crow.ui.SpanRange
import crow.ui.SpanStyle
import crow.ui.Spacer
import crow.ui.Text
import crow.ui.TextAlign
import crow.ui.TextSelectionState
import crow.ui.TextStyle
import crow.ui.UiThread
import crow.ui.WithLayoutDirection
import crow.ui.appContext
import crow.ui.background
import crow.ui.border
import crow.ui.clickable
import crow.ui.clip
import crow.ui.copyToClipboard
import crow.ui.displayDensity
import crow.ui.dp
import crow.ui.drawBehind
import crow.ui.fillMaxWidth
import crow.ui.graphicsLayer
import crow.ui.height
import crow.ui.heightIn
import crow.ui.layoutDirection
import crow.ui.onSizeChanged
import crow.ui.padding
import crow.ui.semantics
import crow.ui.verticalScroll
import crow.ui.weight
import crow.ui.width
import crow.ui.windowSize

/** Annotation tag attached to clickable inline citation spans inside built [AnnotatedText]. */
public const val MARKDOWN_CITATION_TAG: String = "crow.markdown.citation"

private val LocalSelectionOrder: CrowContext<Long> = contextOf(0L)

/**
 * The id of the top-level block being drawn: stable while a reply streams and when the block is
 * committed, so a custom [MarkdownBlockView] slot (a live card in a code fence) can keep its own
 * state outside the slot, keyed by it, across the one remount at commit. `null` outside Markdown.
 * Blocks nested in a list or quote share their top-level block's id.
 */
public val LocalMarkdownBlockId: CrowContext<Long?> = contextOf(null)

@Ui
private fun MarkdownBlockScope(@Once id: Long, content: @Ui () -> Unit) {
    LocalSelectionOrder(id * 1_000_000_000L) { LocalMarkdownBlockId(id) { content() } }
}

/**
 * Renders static or live Markdown [content] using Crow's unstyled, themeable renderer.
 *
 * When [content] is a live reactive expression (e.g. a streaming message signal), updates feed
 * incrementally into an internal [StreamingMarkdownState] using its safe rollback watermark so
 * finished blocks are never recreated or split. Set [virtualized] to `true` (with a bounded height
 * on [modifier]) to back long standalone documents with [LazyColumn], or use
 * [LazyListScope.markdownItems] when embedding inside an existing chat [LazyColumn].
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
    @Once listState: LazyListState? = null,
    @Once selectionScope: MarkdownSelectionScope? = null,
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
        selectionScope = selectionScope,
        imageContent = imageContent,
        codeBlockContent = codeBlockContent,
    )
}

/**
 * Renders a live [StreamingMarkdownState] with zero recomposition on committed blocks.
 *
 * Renders [StreamingMarkdownState.committedBlocks] and [StreamingMarkdownState.tailBlocks] in
 * separate keyed loops so streaming tokens in the tail never re-diff or touch committed blocks.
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
    @Once listState: LazyListState? = null,
    @Once selectionScope: MarkdownSelectionScope? = null,
    @Once imageContent: (@Ui (MarkdownInline.Image) -> Unit)? = null,
    @Once codeBlockContent: (@Ui (MarkdownBlock.CodeBlock) -> Unit)? = null,
) {
    val activeScope = selectionScope ?: LocalMarkdownSelectionScope.current
    LocalMarkdownSelectionScope(activeScope) {
        LocalDetailsOverrides(state.detailsOverrides) {
            if (virtualized) {
                val resolvedListState = listState ?: LazyListState()
                LazyColumn(
                    modifier = modifier,
                    state = resolvedListState,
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
                    val window = windowSize()
                    val density = displayDensity()
                    For(state.committedBlocks.value, key = { it.id }) { entry ->
                        // While the reply streams, the list scrolls under it every frame; caching each
                        // finished block as its own offscreen layer turns its redraw into one texture
                        // draw. Released when the stream ends, so a long chat history holds no buffers.
                        // A code block drawn by the app's slot (a live card) stays out of the cache:
                        // its controls change on their own, and each change would redraw the buffer.
                        val custom =
                            codeBlockContent != null && untrack { entry.block } is MarkdownBlock.CodeBlock
                        // Wait for real bounds before allocating a texture. Filling a tall block in
                        // one pass can stall RenderThread (STREAM.md), even when later draws are cheap.
                        var heightPx by signal(0)
                        Box(
                            Modifier.onSizeChanged { _, height -> heightPx = height }
                                .graphicsLayer {
                                    compositingStrategy =
                                        if (!custom && state.isStreaming.value && heightPx > 0 &&
                                            heightPx <= window.height.value * density * 0.4f
                                        ) CompositingStrategy.Offscreen
                                        else CompositingStrategy.Auto
                                }
                        ) {
                            MarkdownBlockScope(untrack { entry.id }) {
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
                    For(state.tailBlocks.value, key = { it.id }) { entry ->
                        MarkdownBlockScope(untrack { entry.id }) {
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
        }
    }
}

private val LocalDetailsOverrides: CrowContext<MutableMap<Long, Boolean>?> = contextOf(null)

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
    @Once listState: LazyListState? = null,
    @Once selectionScope: MarkdownSelectionScope? = null,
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
        selectionScope = selectionScope,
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
    @Once listState: LazyListState? = null,
    @Once selectionScope: MarkdownSelectionScope? = null,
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
        selectionScope = selectionScope,
        imageContent = imageContent,
        codeBlockContent = codeBlockContent,
    )
}

/**
 * Emits the blocks of [state] directly as keyed items inside an outer [LazyColumn] (such as a chat
 * conversation list), enabling block-by-block virtualization of long answers with zero nested
 * vertical scrolling.
 *
 * Committed blocks are emitted as individual lazy items; active streaming tail blocks render inside
 * a single stable trailing slot so tail token updates never re-run the outer `LazyListScope` DSL.
 * When [style] or [components] is `null`, each item inherits [LocalMarkdownStyle] /
 * [LocalMarkdownComponents] from the enclosing tree.
 */
public fun LazyListScope.markdownItems(
    state: StreamingMarkdownState,
    keyPrefix: String = "md",
    style: MarkdownStyle? = null,
    components: MarkdownComponents? = null,
    callbacks: MarkdownCallbacks = MarkdownCallbacks.Empty,
    selectable: Boolean = true,
    imageContent: (@Ui (MarkdownInline.Image) -> Unit)? = null,
    codeBlockContent: (@Ui (MarkdownBlock.CodeBlock) -> Unit)? = null,
) {
    val committed = state.committedBlocks.value
    items(
        items = committed,
        key = { entry -> "$keyPrefix:${entry.id}" },
    ) { entry ->
        val resolvedStyle = style ?: LocalMarkdownStyle.current
        val resolvedComponents = components ?: LocalMarkdownComponents.current
        Box(Modifier.fillMaxWidth().padding(bottom = resolvedStyle.blockSpacing)) {
            LocalDetailsOverrides(state.detailsOverrides) {
                MarkdownBlockScope(entry.id) {
                    MarkdownBlockView(
                        block = entry.block,
                        style = resolvedStyle,
                        components = resolvedComponents,
                        callbacks = callbacks,
                        selectable = selectable,
                        imageContent = imageContent,
                        codeBlockContent = codeBlockContent,
                    )
                }
            }
        }
    }
    // Single stable tail item: reads state.tailBlocks INSIDE the item so streaming tokens update
    // only this item without re-evaluating the outer LazyColumn DSL or diffing committed items.
    item(key = "$keyPrefix:__tail__") {
        val resolvedStyle = style ?: LocalMarkdownStyle.current
        val resolvedComponents = components ?: LocalMarkdownComponents.current
        val tail by { state.tailBlocks.value }
        if (tail.isNotEmpty()) {
            LocalDetailsOverrides(state.detailsOverrides) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(resolvedStyle.blockSpacing),
                ) {
                    For(tail, key = { it.id }) { entry ->
                        MarkdownBlockScope(untrack { entry.id }) {
                            MarkdownBlockView(
                                block = entry.block,
                                style = resolvedStyle,
                                components = resolvedComponents,
                                callbacks = callbacks,
                                selectable = selectable,
                                imageContent = imageContent,
                                codeBlockContent = codeBlockContent,
                            )
                        }
                    }
                }
            }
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
    style: MarkdownStyle? = null,
    components: MarkdownComponents? = null,
    callbacks: MarkdownCallbacks = MarkdownCallbacks.Empty,
    selectable: Boolean = true,
    imageContent: (@Ui (MarkdownInline.Image) -> Unit)? = null,
    codeBlockContent: (@Ui (MarkdownBlock.CodeBlock) -> Unit)? = null,
) {
    itemsIndexed(
        items = document.blocks,
        key = { index, _ -> "$keyPrefix:$index" },
    ) { index, block ->
        val resolvedStyle = style ?: LocalMarkdownStyle.current
        val resolvedComponents = components ?: LocalMarkdownComponents.current
        Box(Modifier.fillMaxWidth().padding(bottom = resolvedStyle.blockSpacing)) {
            MarkdownBlockScope(index.toLong()) {
                MarkdownBlockView(
                    block = block,
                    style = resolvedStyle,
                    components = resolvedComponents,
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
                LocalCodeBlockDefaults(CodeBlockDefaults(style, components, callbacks, selectable)) {
                    codeBlockContent(b)
                }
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

private data class BlockImageEntry(
    val image: MarkdownInline.Image,
    val linkUrl: String? = null,
)

private fun extractStandaloneImages(inlines: List<MarkdownInline>): List<BlockImageEntry> {
    val out = ArrayList<BlockImageEntry>(0)
    for (node in inlines) {
        when (node) {
            is MarkdownInline.Image -> out.add(BlockImageEntry(node, linkUrl = null))
            is MarkdownInline.Link -> {
                val singleImg = node.children.singleOrNull() as? MarkdownInline.Image
                if (singleImg != null) {
                    out.add(BlockImageEntry(singleImg, linkUrl = node.destination))
                }
            }
            else -> Unit
        }
    }
    return out
}

private fun stripStandaloneImages(inlines: List<MarkdownInline>): List<MarkdownInline> {
    var hasStandalone = false
    for (node in inlines) {
        if (node is MarkdownInline.Image ||
            (node is MarkdownInline.Link && node.children.singleOrNull() is MarkdownInline.Image)
        ) {
            hasStandalone = true
            break
        }
    }
    if (!hasStandalone) return inlines
    return inlines.filterNot { node ->
        node is MarkdownInline.Image ||
            (node is MarkdownInline.Link && node.children.singleOrNull() is MarkdownInline.Image)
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
    val images by { extractStandaloneImages(inlines) }
    val proseInlines by { stripStandaloneImages(inlines) }
    val annotated by {
        buildInlineAnnotatedText(
            inlines = proseInlines,
            style = style,
            components = components,
            isRtlContext = isRtl,
            inlineImagesAsAlt = true,
        )
    }
    val citationMap by { collectCitationMap(proseInlines) }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (annotated.text.isNotEmpty()) {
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
            For(indexedImages, key = { "${it.index}:${it.value.image.url}:${it.value.linkUrl}" }) { entry ->
                val item by { entry.value }
                val img by { item.image }
                val linkUrl by { item.linkUrl }
                if (imageContent != null) {
                    val onLink = callbacks.onLinkClick
                    if (linkUrl != null && onLink != null) {
                        Box(Modifier.fillMaxWidth().clickable { onLink(untrack { linkUrl ?: "" }) }) {
                            imageContent(img)
                        }
                    } else {
                        imageContent(img)
                    }
                } else {
                    DefaultMarkdownImage(img, linkUrl, style, components, callbacks)
                }
            }
        }
    }
}

internal fun isLocalImageUrl(url: String): Boolean {
    val trimmed = url.trim()
    if (trimmed.isEmpty()) return false
    val uri = Uri.parse(trimmed)
    val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
    return when (scheme) {
        "file" -> uri.host.isNullOrEmpty() || uri.host.equals("localhost", ignoreCase = true)
        "content", "android.resource" -> true
        else -> false
    }
}

internal fun extractRemoteImageHost(url: String): String? {
    val trimmed = url.trim()
    if (trimmed.isEmpty()) return null
    val host = Uri.parse(trimmed).host?.trim()?.lowercase(Locale.ROOT)
    if (host.isNullOrEmpty() || host.any { it.isISOControl() || it.isWhitespace() }) return null
    return host
}

internal fun remoteImagePlaceholderLabel(url: String): String {
    val host = extractRemoteImageHost(url)
    return if (host != null) {
        "Image from $host · Tap to load"
    } else {
        "Remote image · Tap to load"
    }
}

@Ui
private fun DefaultMarkdownImage(
    image: MarkdownInline.Image,
    linkUrl: String?,
    @Once style: MarkdownStyle,
    @Once components: MarkdownComponents,
    @Once callbacks: MarkdownCallbacks,
) {
    val shape = RoundedCornerShape(style.cornerRadius)
    var loadedUrl by signal<String?>(null)
    val requiresTap by {
        components.remoteImages == RemoteImagePolicy.OnTap && !isLocalImageUrl(image.url)
    }
    val showImage by { !requiresTap || loadedUrl == image.url }
    val captionText by { image.title?.ifEmpty { null } ?: image.alt.ifEmpty { null } ?: "" }

    if (showImage) {
        val canClick =
            callbacks.onImageClick != null ||
                (untrack { linkUrl != null } && callbacks.onLinkClick != null)
        val imageSource: Any by {
            val trimmed = image.url.trim()
            if (isLocalImageUrl(trimmed)) Uri.parse(trimmed) else image.url
        }
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .let { base ->
                        if (canClick) {
                            base.clickable {
                                val targetLink = untrack { linkUrl }
                                if (targetLink != null && callbacks.onLinkClick != null) {
                                    callbacks.onLinkClick.invoke(targetLink)
                                } else {
                                    callbacks.onImageClick?.invoke(untrack { image })
                                }
                            }
                        } else {
                            base
                        }
                    },
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Image(
                source = imageSource,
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
            if (captionText.isNotEmpty()) {
                Text(
                    text = captionText,
                    style = style.captionStyle,
                    color = style.mutedTextColor,
                )
            }
        }
    } else {
        val placeholderLabel by { remoteImagePlaceholderLabel(image.url) }
        val accessibilityLabel by {
            if (captionText.isNotEmpty()) "$placeholderLabel. $captionText" else placeholderLabel
        }
        ButtonBase(
            onClick = { loadedUrl = untrack { image.url } },
            modifier =
                Modifier.fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clip(shape)
                    .background(style.codeBackground, shape)
                    .border(1.dp, style.codeBorderColor, shape)
                    .semantics(mergeDescendants = true) {
                        role = Role.Button
                        contentDescription { accessibilityLabel }
                    },
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = placeholderLabel,
                    style = style.captionStyle.copy(fontWeight = FontWeight.Medium),
                    color = style.textColor,
                )
                if (captionText.isNotEmpty()) {
                    Text(
                        text = captionText,
                        style = style.captionStyle,
                        color = style.mutedTextColor,
                    )
                }
            }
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
    val annotated by {
        buildInlineAnnotatedText(heading.inlines, style, components, isRtl, inlineImagesAsAlt = true)
    }
    val citationMap by { collectCitationMap(heading.inlines) }
    val headingModifier =
        Modifier.fillMaxWidth()
            .padding(top = style.headingTopSpacing)
            .semantics {
                heading()
                stateDescription { "Heading level ${heading.level}" }
            }
    InlineRichText(
        annotated = annotated,
        textStyle = resolvedStyle,
        color = style.textColor,
        selectable = selectable,
        modifier = headingModifier,
        onAnnotationClick = { tag, value ->
            dispatchAnnotationClick(tag, value, citationMap, callbacks)
        },
    )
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
    val quoteChildStyle = style.copy(bodyStyle = style.quoteStyle, textColor = style.mutedTextColor)
    // Draw a full-height start-edge accent bar via drawBehind so multi-line & nested quotes stay
    // bordered end-to-end and mirror cleanly in RTL (P1-6).
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .background(style.quoteBackground, shape)
                .drawBehind {
                    val barW = style.quoteBarWidth.toPx()
                    val left = if (isRtl) width - barW else 0f
                    drawRoundRect(
                        color = style.quoteBarColor,
                        cornerRadius = 2.dp.toPx(),
                        left = left,
                        top = 0f,
                        right = left + barW,
                        bottom = height,
                    )
                }
                .padding(
                    start = (style.quoteBarWidth.value + 10f).dp,
                    top = 2.dp,
                    end = 0.dp,
                    bottom = 2.dp,
                )
                .semantics { contentDescription = "Block quote" },
        verticalArrangement = Arrangement.spacedBy(style.blockSpacing),
    ) {
        val baseOrder = LocalSelectionOrder.current
        For(indexed, key = { it.index }) { entry ->
            LocalSelectionOrder(baseOrder + (untrack { entry.index } + 1L) * 1_000_000L) {
                MarkdownBlockView(
                    block = entry.value,
                    style = quoteChildStyle,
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
    val itemGapDp by { if (list.tight) 4.dp else 10.dp }
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .padding(start = if (listDepth > 0) style.listIndent else 4.dp)
                .semantics {
                    contentDescription { "List, ${list.items.size} items" }
                },
        verticalArrangement = Arrangement.Top,
    ) {
        val baseOrder = LocalSelectionOrder.current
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
            val itemOrder = baseOrder + (untrack { entry.index } + 1L) * 1_000_000L
            Column(Modifier.fillMaxWidth()) {
                if (entry.index > 0) {
                    Spacer(Modifier.height { itemGapDp })
                }
                Row(
                    modifier =
                        Modifier.fillMaxWidth().semantics {
                            checked { item.checked }
                        },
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
                            LocalSelectionOrder(itemOrder + (untrack { childEntry.index } + 1L) * 1_000L) {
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
    val itemGapDp by { if (list.tight) 4.dp else 10.dp }
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .padding(start = if (listDepth > 0) style.listIndent else 4.dp)
                .semantics {
                    contentDescription { "Ordered list, ${list.items.size} items" }
                },
        verticalArrangement = Arrangement.Top,
    ) {
        val baseOrder = LocalSelectionOrder.current
        For(indexed, key = { it.index }) { entry ->
            val numLabel by { "${list.startNumber + entry.index}${list.delimiter}" }
            val childIndexed by { entry.value.children.withIndex().toList() }
            val itemOrder = baseOrder + (untrack { entry.index } + 1L) * 1_000_000L
            Column(Modifier.fillMaxWidth()) {
                if (entry.index > 0) {
                    Spacer(Modifier.height { itemGapDp })
                }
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
                            LocalSelectionOrder(itemOrder + (untrack { childEntry.index } + 1L) * 1_000L) {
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
    }
}

/** What the renderer was drawing with when it handed a code block to the app's slot. */
private class CodeBlockDefaults(
    val style: MarkdownStyle,
    val components: MarkdownComponents,
    val callbacks: MarkdownCallbacks,
    val selectable: Boolean,
)

private val LocalCodeBlockDefaults: CrowContext<CodeBlockDefaults?> = contextOf(null)

/**
 * Draws [block] the way Markdown draws code blocks, with the style, components and callbacks of
 * the Markdown around it. Call it from a `codeBlockContent` slot for the fences the slot doesn't
 * handle itself:
 * ```kotlin
 * codeBlockContent = { block -> if (block.language == "chart") MyChart(block) else DefaultMarkdownCodeBlock(block) }
 * ```
 */
@Ui
public fun DefaultMarkdownCodeBlock(block: MarkdownBlock.CodeBlock) {
    val defaults = LocalCodeBlockDefaults.current
    CodeBlockView(
        block = block,
        style = defaults?.style ?: LocalMarkdownStyle.current,
        components = defaults?.components ?: LocalMarkdownComponents.current,
        callbacks = defaults?.callbacks ?: MarkdownCallbacks.Empty,
        selectable = defaults?.selectable ?: true,
    )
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

            // Code body: soft-wrapped (with per-line aligned gutters if line numbers enabled)
            // or horizontally scrollable (cooperating with HorizontalPager).
            if (wrapLines) {
                if (components.showLineNumbers) {
                    val indexedLines by { splitAnnotatedLines(highlighted).withIndex().toList() }
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(0.dp),
                    ) {
                        For(indexedLines, key = { it.index }) { entry ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.Top,
                            ) {
                                Text(
                                    text = "${entry.index + 1}",
                                    style = style.codeStyle,
                                    color = style.mutedTextColor,
                                    textAlign = TextAlign.End,
                                    modifier = Modifier.width(28.dp),
                                )
                                Box(Modifier.weight(1f)) {
                                    CodeTextNode(
                                        annotated = entry.value,
                                        codeStyle = style.codeStyle,
                                        color = style.syntaxColors.plain,
                                        softWrap = true,
                                        selectable = selectable,
                                    )
                                }
                            }
                        }
                    }
                } else {
                    CodeParts(
                        highlighted = highlighted,
                        style = style,
                        softWrap = true,
                        lineNumbers = false,
                        selectable = selectable,
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                    )
                }
            } else {
                val hScroll = ScrollState()
                HorizontalScroll(modifier = Modifier.fillMaxWidth(), state = hScroll) {
                    CodeParts(
                        highlighted = highlighted,
                        style = style,
                        softWrap = false,
                        lineNumbers = components.showLineNumbers,
                        selectable = selectable,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }
        }
    }
}

/**
 * Splits [annotated] at its line breaks into parts of up to [linesPerPart] lines (the breaks
 * between parts are dropped; spans are clipped and shifted into their part).
 *
 * Code renders one `Text` per part so a streaming code block only changes, measures and lays out
 * its last part instead of the whole block on every token.
 */
private fun splitAnnotatedLines(annotated: AnnotatedText, linesPerPart: Int = 1): List<AnnotatedText> {
    val text = annotated.text
    if (text.isEmpty()) return listOf(AnnotatedText.Empty)

    // Pass 1: find all line boundaries in O(N).
    val lineStarts = ArrayList<Int>()
    val lineEnds = ArrayList<Int>()
    var lineStart = 0
    while (lineStart <= text.length) {
        val nl = text.indexOf('\n', lineStart)
        val lineEnd = if (nl < 0) text.length else nl
        lineStarts.add(lineStart)
        lineEnds.add(lineEnd)
        if (nl < 0) break
        lineStart = nl + 1
    }
    val lineCount = lineStarts.size
    val perLineSpans = Array(lineCount) { ArrayList<SpanRange<SpanStyle>>() }

    // Pass 2: distribute spans to intersecting lines in O(L + S) using a monotonic line cursor.
    val rawSpans = annotated.spanStyles
    var sorted = true
    for (k in 1 until rawSpans.size) {
        if (rawSpans[k].start < rawSpans[k - 1].start) {
            sorted = false
            break
        }
    }
    val orderedSpans = if (sorted) rawSpans else rawSpans.sortedBy { it.start }
    var lineIdx = 0
    for (r in orderedSpans) {
        if (r.end <= r.start) continue
        while (lineIdx < lineCount && lineEnds[lineIdx] <= r.start) {
            lineIdx++
        }
        var j = lineIdx
        while (j < lineCount && lineStarts[j] < r.end) {
            val lStart = lineStarts[j]
            val lEnd = lineEnds[j]
            val s = r.start.coerceAtLeast(lStart)
            val e = r.end.coerceAtMost(lEnd)
            if (e > s) {
                perLineSpans[j].add(SpanRange(r.item, s - lStart, e - lStart))
            }
            j++
        }
    }

    val result = ArrayList<AnnotatedText>((lineCount + linesPerPart - 1) / linesPerPart)
    var first = 0
    while (first < lineCount) {
        val last = minOf(lineCount, first + linesPerPart) - 1
        val partStart = lineStarts[first]
        val spans = ArrayList<SpanRange<SpanStyle>>()
        for (i in first..last) {
            val shift = lineStarts[i] - partStart
            for (r in perLineSpans[i]) spans.add(SpanRange(r.item, r.start + shift, r.end + shift))
        }
        result.add(AnnotatedText(text.substring(partStart, lineEnds[last]), spans))
        first = last + 1
    }
    return result
}

/** Lines per `Text` in a code block body (see [splitAnnotatedLines]). */
private const val CODE_LINES_PER_PART: Int = 24

/**
 * A code block body as one `Text` per [CODE_LINES_PER_PART] lines, each with its own line numbers
 * when [lineNumbers] is set (exact alignment needs [softWrap] off; wrapped bodies with numbers use
 * one row per line instead). Parts are keyed by position, so while code streams in only the last
 * part changes.
 */
@Ui
private fun CodeParts(
    highlighted: AnnotatedText,
    @Once style: MarkdownStyle,
    @Once softWrap: Boolean,
    @Once lineNumbers: Boolean,
    @Once selectable: Boolean,
    @Once modifier: Modifier = Modifier,
) {
    val parts by { splitAnnotatedLines(highlighted, CODE_LINES_PER_PART).withIndex().toList() }
    // Every part's numbers are padded to the block's widest number so code columns line up.
    val numberDigits by {
        if (lineNumbers) (highlighted.text.count { it == '\n' } + 1).toString().length else 0
    }
    val baseOrder = LocalSelectionOrder.current
    Column(modifier = modifier) {
        For(parts) { part ->
            LocalSelectionOrder(baseOrder + untrack { part.index } + 1L) {
                if (lineNumbers) {
                    val numbers by {
                        val firstLine = part.index * CODE_LINES_PER_PART + 1
                        val count = part.value.text.count { it == '\n' } + 1
                        (firstLine until firstLine + count).joinToString("\n") {
                            // U+2007 (figure space) is as wide as a digit, so padded numbers align.
                            it.toString().padStart(numberDigits, '\u2007')
                        }
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Text(
                            text = numbers,
                            style = style.codeStyle,
                            color = style.mutedTextColor,
                            textAlign = TextAlign.End,
                        )
                        CodeTextNode(
                            annotated = part.value,
                            codeStyle = style.codeStyle,
                            color = style.syntaxColors.plain,
                            softWrap = softWrap,
                            selectable = selectable,
                        )
                    }
                } else {
                    CodeTextNode(
                        annotated = part.value,
                        codeStyle = style.codeStyle,
                        color = style.syntaxColors.plain,
                        softWrap = softWrap,
                        selectable = selectable,
                    )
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
    // Monospace comes from the base style, never a whole-text span: a span re-applies the typeface
    // to every highlighted run on each measure and draw (docs/benchmarks/STREAM.md).
    val monoStyle = if (codeStyle.monospace) codeStyle else codeStyle.copy(monospace = true)
    if (selectable) {
        val selectionScope = LocalMarkdownSelectionScope.current
        val selectionOrder = LocalSelectionOrder.current
        val selectionState = TextSelectionState()
        val key = Any()
        if (selectionScope != null) {
            val unregister = selectionScope.register(key, selectionState, order = selectionOrder)
            onCleanup { unregister() }
        }
        SelectableText(
            text = annotated,
            state = selectionState,
            style = monoStyle,
            color = color,
            softWrap = softWrap,
            onSelectionChange = { picked ->
                if (picked.isNotEmpty()) selectionScope?.notifySelectionChanged(key)
            },
        )
    } else {
        Text(
            text = annotated,
            style = monoStyle,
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
    val density = displayDensity()
    // Measured card width: a table narrower than its card stretches to fill it, a wider one scrolls.
    var availableWidthPx by signal(0)
    val colWidths by {
        fitTableColumnWidths(computeTableColumnWidths(table), availableWidthPx / density)
    }
    val totalWidthDp by { colWidths.sum().coerceAtLeast(76f).dp }
    val shape = RoundedCornerShape(style.cornerRadius)
    val hScroll = ScrollState()
    val usePinnedBodyScroll by {
        style.maxTableBodyHeight != Dp.Unspecified &&
            table.rows.size > style.tablePinnedHeaderRowThreshold
    }

    Column(
        modifier =
            Modifier.fillMaxWidth()
                .onSizeChanged { w, _ -> availableWidthPx = w }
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
                // Explicit width matching sum of column widths so divider renders cleanly inside HorizontalScroll (P0-5).
                Box(Modifier.width { totalWidthDp }.height(1.dp).background(style.tableBorderColor))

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
                            totalWidthDp = totalWidthDp,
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
                            totalWidthDp = totalWidthDp,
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
    totalWidthDp: Dp,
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
                Box(Modifier.width { totalWidthDp }.height(1.dp).background(style.tableBorderColor))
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
    val annotated by {
        buildInlineAnnotatedText(cell.inlines, style, components, isRtl, inlineImagesAsAlt = true)
    }
    val citationMap by { collectCitationMap(cell.inlines) }
    Box(
        modifier = Modifier.width { widthDp }.padding(horizontal = 10.dp, vertical = 7.dp),
    ) {
        InlineRichText(
            annotated = annotated,
            textStyle = cellStyle,
            color = style.textColor,
            selectable = selectable,
            modifier = Modifier.fillMaxWidth(),
            onAnnotationClick = { tag, value ->
                dispatchAnnotationClick(tag, value, citationMap, callbacks)
            },
        )
    }
}

/**
 * Widens [natural] column widths (dp) proportionally so they fill [availableDp] when the table is
 * narrower than its container; a table already as wide or wider keeps its widths and scrolls.
 */
internal fun fitTableColumnWidths(natural: List<Float>, availableDp: Float): List<Float> {
    val sum = natural.sum()
    if (natural.isEmpty() || sum <= 0f || availableDp <= sum) return natural
    val scale = availableDp / sum
    return natural.map { it * scale }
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
    val detailsOverrides = LocalDetailsOverrides.current
    val baseOrder = LocalSelectionOrder.current
    val overrideKey = baseOrder + listDepth.toLong()
    val savedOverride = if (detailsOverrides != null && overrideKey > 0L) detailsOverrides[overrideKey] else null
    val initialOpen = savedOverride ?: untrack { details.openByDefault }
    val disclosureState = DisclosureState(initialExpanded = initialOpen)
    var userInteracted = savedOverride != null
    var lastSyncedOpen = initialOpen
    // Track user-initiated toggles vs model openByDefault updates during streaming (P1-7).
    // Once userInteracted is true, the model renderEffect never mutates disclosureState, so
    // every subsequent isExpanded change is user-initiated and must update detailsOverrides.
    renderEffect({ disclosureState.isExpanded }) { expanded, prev ->
        if (prev != null && (userInteracted || expanded != lastSyncedOpen)) {
            userInteracted = true
            if (detailsOverrides != null && overrideKey > 0L) {
                detailsOverrides[overrideKey] = expanded
            }
        }
    }
    renderEffect({ details.openByDefault }) { open, prev ->
        if (prev != null && open != prev && !userInteracted) {
            lastSyncedOpen = open
            if (open) disclosureState.expand() else disclosureState.collapse()
        }
    }

    val shape = RoundedCornerShape(style.cornerRadius)
    val summaryAnnotated by {
        buildInlineAnnotatedText(details.summary, style, components, isRtl, inlineImagesAsAlt = true)
    }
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
                LocalSelectionOrder(baseOrder + (untrack { entry.index } + 1L) * 1_000L) {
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
    textStyle: TextStyle,
    @Once color: Int,
    @Once selectable: Boolean,
    @Once modifier: Modifier,
    @Once onAnnotationClick: (tag: String, value: String) -> Unit,
) {
    if (selectable) {
        val selectionScope = LocalMarkdownSelectionScope.current
        val selectionOrder = LocalSelectionOrder.current
        val selectionState = TextSelectionState()
        val key = Any()
        if (selectionScope != null) {
            val unregister = selectionScope.register(key, selectionState, order = selectionOrder)
            onCleanup { unregister() }
        }
        SelectableText(
            text = annotated,
            state = selectionState,
            style = textStyle,
            color = color,
            modifier = modifier,
            onSelectionChange = { picked ->
                if (picked.isNotEmpty()) selectionScope?.notifySelectionChanged(key)
            },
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
    inlineImagesAsAlt: Boolean = false,
): AnnotatedText {
    val builder = AnnotatedTextBuilder()
    appendInlinesToBuilder(inlines, builder, style, components, isRtlContext, inlineImagesAsAlt)
    return builder.toAnnotatedText()
}

private fun appendInlinesToBuilder(
    inlines: List<MarkdownInline>,
    builder: AnnotatedTextBuilder,
    style: MarkdownStyle,
    components: MarkdownComponents,
    isRtlContext: Boolean,
    inlineImagesAsAlt: Boolean,
) {
    for (node in inlines) {
        when (node) {
            is MarkdownInline.Text -> builder.append(node.literal)
            is MarkdownInline.Emphasis -> {
                builder.withStyle(SpanStyle(italic = true)) {
                    appendInlinesToBuilder(node.children, this, style, components, isRtlContext, inlineImagesAsAlt)
                }
            }
            is MarkdownInline.Strong -> {
                builder.withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                    appendInlinesToBuilder(node.children, this, style, components, isRtlContext, inlineImagesAsAlt)
                }
            }
            is MarkdownInline.Strikethrough -> {
                builder.withStyle(SpanStyle(strikethrough = true)) {
                    appendInlinesToBuilder(node.children, this, style, components, isRtlContext, inlineImagesAsAlt)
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
                    append(display)
                }
            }
            is MarkdownInline.Link -> {
                builder.withLink(
                    url = node.destination,
                    style = SpanStyle(color = style.linkColor, underline = true),
                ) {
                    appendInlinesToBuilder(node.children, this, style, components, isRtlContext, inlineImagesAsAlt = true)
                }
            }
            is MarkdownInline.Image -> {
                if (inlineImagesAsAlt) {
                    val label = node.alt.ifEmpty { "image" }
                    builder.append('[').append(label).append(']')
                }
            }
            MarkdownInline.SoftBreak -> builder.append(' ')
            MarkdownInline.HardBreak -> builder.append('\n')
            is MarkdownInline.InlineMath -> {
                // Math reads left to right even inside an RTL paragraph.
                if (isRtlContext) builder.append(LRI)
                builder.appendInlineMath(node.ast.nodes)
                if (isRtlContext) builder.append(PDI)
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
