# Crow Layouts, Modifiers, Lazy Lists, Pagers, Text & Images Reference

Packages: `crow.ui`, `crow.runtime` (`TextState`), `crow.image` (`ImageLoader`, `ImageEngine`).

## Compose → Crow Quick Map (Don't Hallucinate!)

`crow-ui` mirrors Jetpack Compose layout/modifier names while dropping `ColumnScope`/`RowScope` receiver wrappers and `remember` boilerplate. Avoid hallucinated shorthands (`gap`, `.rounded()`, `.margin()`, `Modifier.Empty`, `ScrollColumn`, or legacy `Box(center = true)`):

| Wrong / Hallucinated | Correct Crow (`crow.ui`) |
|---|---|
| `Row(gap = 10.dp, alignment = Alignment.Center)` | `Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically)` (`Row` defaults to `Alignment.Top`, matching Compose) |
| `Column(gap = 8.dp, arrangement = ...)` | `Column(verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.Start)` |
| `Box(center = true)` or `Box(alignment = Alignment.Center)` | `Box(contentAlignment = Alignment.Center)` |
| `Modifier.rounded(8.dp)` | `Modifier.clip(RoundedCornerShape(8.dp))` (clips children) or `Modifier.background(color, RoundedCornerShape(8.dp))` (rounds fill without clip layer). `ContinuousCornerShape(radius)` is the same with iOS's continuous corners |
| `Modifier.clip()` *(no-arg)* | `Modifier.clip(RectangleShape)` or `Modifier.clip(RoundedCornerShape(8.dp))` |
| `Modifier.margin(8.dp)` | `Modifier.padding(8.dp)` placed **before** `.background(...)` |
| `Modifier.Empty` | `Modifier` |
| `Layout(measurePolicy = { m, constraints -> ... }) { }` | `Layout(modifier, measurePolicy = { measurables, maxW, maxH -> ... layout(w, h) { p.placeRelative(x, y) } }) { }` *(max-only `Int`s, `UnboundedSize`, `Modifier.layoutId`)* |
| `Color(0xFF...)` | ARGB `Int` (`0xFF... .toInt()`, or `Unspecified` for default) |

## Core Layout Containers (`crow.ui`)

```kotlin
Box(modifier = Modifier, contentAlignment = Alignment.TopStart) { ... }
Row(modifier = Modifier, horizontalArrangement = Arrangement.Start, verticalAlignment = Alignment.Top) { ... }
Column(modifier = Modifier, verticalArrangement = Arrangement.Top, horizontalAlignment = Alignment.Start) { ... }
Spacer(Modifier.height(12.dp)) // or Spacer(Modifier.weight(1f)) or Spacer(12.dp)
FlowRow(modifier = Modifier, horizontalArrangement = Arrangement.Start, verticalArrangement = Arrangement.Top, itemVerticalAlignment = Alignment.Top, maxItemsInEachRow = Int.MAX_VALUE) { ... }
FlowColumn(modifier = Modifier, verticalArrangement = Arrangement.Top, horizontalArrangement = Arrangement.Start, itemHorizontalAlignment = Alignment.Start, maxItemsInEachColumn = Int.MAX_VALUE) { ... }
Column(Modifier.fillMaxSize().verticalScroll(state)) { ... }   // single node, Compose-identical
Row(Modifier.fillMaxWidth().horizontalScroll(state)) { ... }   // single node, Compose-identical
VerticalScroll(modifier = Modifier, state = null) { ... }      // fills width & height by default
HorizontalScroll(modifier = Modifier, state = null) { ... }    // requires bounded width
```
- `Arrangement`: `Start`, `Top`, `Center`, `End`, `Bottom`, `SpaceEvenly`, `SpaceBetween`, `SpaceAround`, `Arrangement.spacedBy(12.dp)` (+ alignment overloads).
- `Alignment`: 2D (`TopStart`, `TopCenter`, `TopEnd`, `CenterStart`, `Center`, `CenterEnd`, `BottomStart`, `BottomCenter`, `BottomEnd`), `Alignment.Vertical` (`Top`, `CenterVertically`, `Bottom`), `Alignment.Horizontal` (`Start`, `CenterHorizontally`, `End`).
- `ScrollState(initial = 0)`: immediate-lane tracked `value`, `maxValue`, `isScrollInProgress`; `scrollTo(px)`, `animateScrollTo(px, spring = Spring.Default)`.
- `Dp`: `16.dp`, `1.5f.dp`, `Dp.Unspecified`.
- `PaddingValues`: `PaddingValues(all = 16.dp)`, `PaddingValues(horizontal = 16.dp, vertical = 8.dp)`, `PaddingValues(start, top, end, bottom)`, supports `+`.

## Modifier Reference (`crow.ui`)

Modifiers follow **Compose order-dependent chain semantics** (e.g., `padding` before `background` = margin; `padding` after `background` = inner padding).

| Category | Modifiers |
|---|---|
| **Padding & Insets** | `padding(all)`, `padding(horizontal, vertical)`, `padding(start, top, end, bottom)`, `padding(PaddingValues)`, `safeDrawingPadding()`, `systemBarsPadding()`, `statusBarsPadding()`, `navigationBarsPadding()`, `imePadding()`, `windowInsetsPadding(WindowInsetsType.StatusBars or WindowInsetsType.Ime)`. Each inset is padded once down a branch (later and nested inset paddings leave out what's already padded; `safeDrawingPadding()` includes the IME) |
| **Sizing** | `fillMaxWidth(fraction = 1f)`, `fillMaxHeight()`, `fillMaxSize()`, `size(dp)`, `size(w, h)`, `width(dp)`, `height(dp)`, **live:** `width { dp }`, `height { dp }`, `size({ w }, { h })`, `width(IntrinsicSize.Min\|Max)`, `height(IntrinsicSize.Min\|Max)`, `widthIn(min, max)`, `heightIn(min, max)`, `sizeIn(...)`, `defaultMinSize(...)`, `requiredSize(...)`, `wrapContentSize(align, unbounded)`, `aspectRatio(ratio)`, `weight(1f, fill = true)` |
| **Alignment** | `align(Alignment)` (in `Box`), `align(Alignment.Vertical)` (in `Row`), `align(Alignment.Horizontal)` (in `Column`), `layoutId(id)` (in `Layout`, outermost wins) |
| **Surface & Clip** | `background(color, shape)` *(live color)*, `background(brush, shape)` *(live brush)*, `border(width, color, shape)` *(live color)*, `clip(shape)`, `shadow(elevation, shape)`. Shapes: `RectangleShape`, `CircleShape`, `RoundedCornerShape(12.dp)` |
| **Layer & Offset** | `graphicsLayer { alpha; scaleX; scaleY; scale; translationX; translationY; rotation; transformOriginX; transformOriginY; compositingStrategy }` *(zero relayout; does NOT move hit-testing; `CompositingStrategy.Offscreen` keeps the node in its own GPU buffer, for big static content that moves every frame, and costs width × height × 4 bytes)*, `offset { Offset(xPx, yPx) }` *(moves draw + hit-testing + a11y)*, `clipInsets { left; top; right; bottom }` |
| **Callbacks** | `onSizeChanged { w, h -> }`, `onPlaced { x, y, w, h -> }`, `onGloballyPositioned { rootX, rootY, w, h -> }` *(never run during measure)* |
| **Input & Focus** | `clickable { }`, `combinedClickable(onClick = {}, onLongClick = {})`, `minimumTouchTarget(size = 48.dp)` *(expands hit area + TalkBack bounds centered without changing layout/draw; nearest real bounds wins on overlap)*, `draggable(...)`, `anchoredDraggable(...)`, `focusable(enabled, interaction)`, `focusRequester(req)`, `onFocusChanged { }`, `onFocusVisibleChanged { }`, `onKeyEvent { }`, `rovingFocus(state)` *(and `LazyListState` overload)*, `rovingItem(state, key, ...)`, `consumeTouches()` |
| **Scroll & Coord** | `verticalScroll(state, enabled = true)`, `horizontalScroll(state, enabled = true)`, `nestedScroll(connection)`, `collapsible(...)`, `bringIntoViewRequester(req)`, `anchor(ref)`, `sharedElement(key)` |

## Layout Direction / RTL (`crow.runtime.LayoutDirection` + `crow.ui`)

```kotlin
import crow.runtime.LayoutDirection // crow.runtime, NOT crow.ui
import crow.ui.WithLayoutDirection
import crow.ui.layoutDirection
```

- Direction comes from the host (locale, Force RTL) and flips live. Rows, `Alignment.Start`/`End`, `padding(start, end)`, `PaddingValues`, `RoundedCornerShape(topStart…)` and text `Start`/`End` alignment all mirror automatically.
- **Override a subtree:** `WithLayoutDirection(LayoutDirection.Ltr) { PhoneNumber() }` (`crow.ui.WithLayoutDirection`, `crow.runtime.LayoutDirection`; no wrapper node; nests; overlays opened inside inherit it). There is no `Modifier.layoutDirection`.
- **Read it:** `val dir = layoutDirection()` (`crow.ui.layoutDirection`, returns live `Read<LayoutDirection>`) at mount, then `dir.value` inside `offset { }`, `graphicsLayer { }`, drag callbacks. In draw code, `DrawScope.isRtl`.
- **Offsets are physical** (`Modifier.offset`, style `offset`, drag deltas, `translationX`): pick the sign from `dir.value` for anything that moves toward start or end.
- `LazyRow`, lazy grids, `HorizontalPager` and `horizontalScroll` content don't mirror yet (roadmap).

## Lazy Lists & Grids (`crow.ui`)

### Heterogeneous `LazyListScope` DSL (`LazyColumn` / `LazyRow`)
```kotlin
val state = LazyListState()
LazyColumn(
    modifier = Modifier.fillMaxSize(), // MUST have bounded height!
    state = state,
    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
) {
    pinnedHeader(key = "toolbar") { // PinnedHeaderScope: isScrolled, firstVisibleItemIndex, firstVisibleItemScrollOffset
        Header(elevated = isScrolled)
    }
    stickyHeader(key = "section-a") { // StickyHeaderScope: isPinned, pushProgress (0f..1f)
        SectionBanner("Active", pinned = isPinned)
    }
    item(key = "banner") { PromoCard() }
    items(items = list, key = { it.id }) { item -> RowItem(item) }
    itemsIndexed(items = list, key = { _, it -> it.id }) { index, item -> RowItem(index, item) }
    empty { EmptyPlaceholder() }
}
```
- **Homogeneous overloads:** `LazyColumn(items, key = { it.id }, modifier, state, contentPadding) { item -> ... }`, `LazyRow(items, ...)`, `LazyVerticalGrid(items, columns = 2, key = { it.id }, modifier, horizontalSpacing = 8.dp, verticalSpacing = 8.dp, state = LazyGridState(), contentPadding) { item -> ... }`.
- **`LazyListState` / `LazyGridState`** (Immediate-lane tracked): `firstVisibleItemIndex`, `firstVisibleItemScrollOffset`, `canScrollBackward`, `canScrollForward`, `layoutInfo`, `scrollToItem(index, offset = 0)`, `animateScrollToItem(index, offset = 0, spring = Spring.Default)`.
- **Constraint gotcha:** Unbounded main axis fails measurement. Duplicate keys throw `IllegalArgumentException`.

## Pagers (`crow.ui`)

```kotlin
val pagerState = PagerState(initialPage = 0) { items.size }
HorizontalPager(
    state = pagerState,
    modifier = Modifier.fillMaxWidth().height(240.dp),
    contentPadding = PaddingValues(horizontal = 32.dp), // peeking carousel
    pageSpacing = 12.dp,
    beyondViewportPageCount = 1,
) { page ->
    // PagerPageScope: page, pageOffset (signed), absoluteOffset, pageProgress (0f..1f)
    Card(Modifier.fillMaxSize().pagerScale(minScale = 0.90f, minAlpha = 0.7f)) {
        Image(items[page].url, contentDescription = items[page].title, modifier = Modifier.fillMaxSize().pagerParallax(0.25f))
    }
}
```
- `VerticalPager` has the exact same signature.
- `PagerState` tracked APIs: `pageCount`, `currentPage`, `settledPage`, `targetPage`, `currentPageOffsetFraction`, `isScrollInProgress`, `offsetForPage(page)`, `indicatorProgress(page)`, `betweenPages { from, to, fraction -> ... }`, `interpolateColor { page -> argb }`, `scrollToPage(page)`, `animateScrollToPage(page)`.
- Built-in layer-phase `PagerPageScope` modifiers: `pagerScale`, `pagerParallax`, `pagerDepth`, `pagerTilt`, `pagerTransition { pageOffset -> ... }`.

## Text & Text Input (`crow.ui`, `crow.runtime`)

```kotlin
Text(
    text = title, // live prop
    style = MaterialTheme.typography.titleMedium, // live prop
    color = Unspecified, // live prop; falls back to style.color → LocalContentColor
    fontSize = 16.sp, // optional @Once override (Sp.Unspecified inherits style)
    fontWeight = FontWeight.SemiBold, // optional @Once override
    textAlign = TextAlign.Start, // optional @Once override
    maxLines = 2,
    overflow = TextOverflow.Ellipsis, // Clip | Ellipsis | StartEllipsis | MiddleEllipsis
)
```
- **Selecting text:** wrap any content in `SelectionContainer { ... }` and people can long-press a word, drag handles across paragraphs, and use the system's Copy/Share menu. The selected text copies as it looks (rows with a space, paragraphs with a blank line). Buttons and other clickables are left out; leave out more with `Modifier.disableSelection()`. Pass a `SelectionContainerState` for `selectedText`, `hasSelection`, `selectAll()`, `find(text)` (selects it and scrolls there), `clear()`. A container inside another is part of the outer one. `SelectableText` is the same for one text. Never build long-press copy by hand.
- `TextField` accepts either `@Once state: TextState` or `@Once value: Signal<String>`:
  ```kotlin
  val state = TextState(initial = "").apply {
      maxLength = 64
      inputTransformation = InputTransformation { edit, _ -> /* filter/normalize */ }
  }
  TextField(
      state = state,
      modifier = Modifier.fillMaxWidth().padding(12.dp),
      keyboardOptions = KeyboardOptions(type = KeyboardType.Email, imeAction = ImeAction.Search),
      singleLine = true,
      onImeAction = { action -> performSearch(); true },
      placeholder = { Text("Search…", color = mutedColor) },
      outputTransformation = PasswordTransformation(), // or GroupingTransformation(4, 4, 4, 4, separator = "-")
      enabled = !isBusy,
  )
  ```
- `TextState` has immediate-lane tracked `text`, `selection`, `composition`, `canUndo`, `canRedo`, plus `edit { }`, `setText()`, `setSelection()`, `undo()`, `redo()`.

## Images (`crow.ui`, `crow.image`)

```kotlin
Image(
    source = item.posterUrl,       // live: URL String, Uri, drawable Int, Bitmap, Drawable, Read<*>/Resource<*>, or null
    contentDescription = item.name, // null if decorative
    modifier = Modifier.fillMaxWidth().aspectRatio(2f / 3f).clip(RoundedCornerShape(12.dp)),
    contentScale = ContentScale.Crop, // Fit | Crop | FillBounds | Inside
    placeholder = placeholderColorArgb,
    error = errorColorArgb,
    crossfade = true,
    allowHardware = true, // set false (or wrap in SoftwareSource(url)) if reading pixels
    onLoaded = { bitmap -> ... },
)
```
- **Hold navigation/Loading until image decodes:** `val bmp = imageResource(url, widthPx = 600, heightPx = 900)` integrates with `Loading { }` and transitions (cache hits settle synchronously with zero placeholder flash).
- **Prefetch:** `ImageLoader.get(context).prefetch(url, widthPx, heightPx)` returns an `ImageHandle` (`cancel()`).
- **Custom fetcher (offline/auth/tests):** `ImageLoader.get(context).fetcher = ImageFetcher { source -> ... }`.
- Animated GIF/WebP automatically pauses while dormant or off-screen.

## Custom Layouts (`Layout`)

```kotlin
Layout(measurePolicy = { (text, time), maxW, maxH ->
    val t = text.measure(maxW, maxH)
    val s = time.measure(maxW, maxH)
    val beside = t.width + s.width <= maxW
    val w = if (beside) t.width + s.width else max(t.width, s.width)
    val h = if (beside) max(t.height, s.height) else t.height + s.height
    layout(w, h) {
        t.placeRelative(0, 0)
        s.placeRelative(width - s.width, height - s.height)
    }
}) {
    Text(message)
    Text(time, fontSize = 11.sp)
}
```
- `measurables` excludes anchors (`If`/`For`), hidden, and dormant nodes; tag slots with `Modifier.layoutId(id)` (outermost wins).
- `measurable.measure(maxW, maxH, exactWidth = false)` runs outside the parent tracking reaction; scrolled axes pass `UnboundedSize`.
- In `layout(w, h) { ... }`, `width`/`height` are the real content box; `place(x, y)` is physical, `placeRelative(x, y)` mirrors in RTL. Unplaced children are omitted from drawing, hit-testing, focus, and accessibility for that pass.
- Both `measurePolicy` and `layout { ... }` are read-only tracked scopes (writing a normal `signal` throws `ReactiveWriteInOwnedScopeException`); publish measured sizes via `externalSignal(..., lane = Lane.Immediate)`.

## ScaffoldBase (`crow.ui`)

```kotlin
ScaffoldBase(
    topBar = { ... },
    bottomBar = { ... },
    floatingActionButton = { ... },
    fabPosition = FabPosition.End, // Start | Center | End
    snackbarHost = { ... },
) { innerPadding ->
    // innerPadding stays constant while bars collapse in the layer phase (zero relayout per frame)
    LazyColumn(Modifier.fillMaxSize(), contentPadding = innerPadding) { ... }
}
```
Provides `LocalScrollCoordinator`; use `crow.material3.Scaffold` or `crow.lens.LensScaffold` when building inside a design system.

## Roving Focus & Typeahead (`crow.ui`)

Collapse composite widgets (tabs, segmented controls, radio groups, menus, toolbars, listboxes) to one Tab stop with arrow/D-pad navigation (`Horizontal`, `Vertical`, `Both`), RTL horizontal mirroring, `Home`/`End`, optional `loop`, disabled skipping + focus recovery, `selectionFollowsFocus`, and Unicode-aware typeahead—without fighting TalkBack (all enabled items stay focusable and accessible for swipe exploration).

```kotlin
val selection = SelectionGroupState.single("all")
val roving = RovingFocusState<String>(
    orientation = RovingOrientation.Horizontal,
    loop = true,
    remember = false,                // Tab re-enters preferred/selected item
    selectionFollowsFocus = true,    // arrows & typeahead select; Tab entry does not
    preferredKey = { selection.selectedItem.value },
    typeahead = TypeaheadState(timeoutMillis = 500L), // lazy expiry; injectable clock for tests
)
Row(Modifier.rovingFocus(roving)) {
    for (id in listOf("all", "active", "done")) {
        SelectableItemBase(
            item = id,
            state = selection,
            modifier = Modifier.rovingItem(roving, key = id),
        ) { Text(id) }
    }
}
```
- **Virtualized `LazyColumn`/`LazyRow`:** Use `Modifier.rovingFocus(state, lazyListState, count = { items.size }, keyAt = { items[it].id }, enabledAt = { !items[it].disabled }, labelAt = { items[it].label })` so `End`, arrows, typeahead, and Tab re-entry scroll uncomposed items into view and focus them on the same frame once placed.
- **Typeahead (`TypeaheadState`):** `query` and `isActive` are plain (non-signal) properties with lazy expiration against `clock` (default `UiClock.uptimeMillis()`). Idle `Space` activates the focused item; active `Space` continues a multi-word query (`"save a"` → `"Save as"`). Normalization folds Latin accents, Arabic/Persian variants, and case while preserving Japanese Kana voiced marks (`か` ≠ `が`) and Hangul syllables (`가` ≠ `각`).
- **Core `RadioGroup`:** `RadioGroup` + `RadioButtonBase` already wire roving focus (`Both`, `loop = true`, `remember = false`, `selectionFollowsFocus = true`, typeahead) automatically.
