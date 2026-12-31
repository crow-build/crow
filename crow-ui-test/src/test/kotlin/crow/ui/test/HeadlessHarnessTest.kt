package crow.ui.test

import android.graphics.BitmapFactory
import crow.runtime.BackStack
import crow.runtime.For
import crow.runtime.InputTransformation
import crow.runtime.ModalRoute
import crow.runtime.NavHost
import crow.runtime.Once
import crow.runtime.TextRange
import crow.runtime.TextState
import crow.runtime.Ui
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.style.style
import crow.ui.Alignment
import crow.ui.AnimatedVisibility
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.ButtonBase
import crow.ui.Capitalization
import crow.ui.Circle
import crow.ui.CircularProgress
import crow.ui.Column
import crow.ui.FontWeight
import crow.ui.HorizontalScroll
import crow.ui.Image
import crow.ui.ImeAction
import crow.ui.KeyboardOptions
import crow.ui.KeyboardType
import crow.ui.LazyColumn
import crow.ui.LazyRow
import crow.ui.LazyVerticalGrid
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.SwitchBase
import crow.ui.Text
import crow.ui.TextField
import crow.ui.TextStyle
import crow.ui.ToggleBase
import crow.ui.VerticalScroll
import crow.ui.VisibilityTransition
import crow.ui.background
import crow.ui.border
import crow.ui.centeredPadding
import crow.ui.clickable
import crow.ui.clip
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.node.LNode
import crow.ui.node.LazyListNode
import crow.ui.node.TextFieldNode
import crow.ui.onSizeChanged
import crow.ui.padding
import crow.ui.size
import crow.ui.weight
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Verifies the headless test harness ([headless], [HeadlessApp]) on core capabilities (tree dump,
 * accessibility semantics, PNG rendering, deterministic frame stepping, drag/fling, real
 * InputConnection typing) and on the demo app's flows plus the Pokédex 2-column grid with fake
 * data.
 */
@RunWith(RobolectricTestRunner::class)
class HeadlessHarnessTest {
    private val Heading = TextStyle(fontSizeSp = 18f, color = 0xFF1B1B1F.toInt())
    private val Body = TextStyle(fontSizeSp = 15f, color = 0xFF5E5E66.toInt())

    // --- Core harness capabilities ----------------------------------------------------------

    @Test
    fun pngWritesValidRenderedBitmapOfViewportSize() {
        headless(widthDp = 200, heightDp = 120, density = 2f) {
                Column(Modifier.fillMaxSize().background(0xFFFFFFFF.toInt()).padding(all = 16.dp)) {
                    Box(
                        Modifier.size(40.dp)
                            .background(0xFFD53A47.toInt(), RoundedCornerShape(8.dp))
                    )
                    Text("Hello PNG", style = Heading)
                }
            }
            .use { app ->
                val file = File.createTempFile("crow-headless-", ".png")
                try {
                    app.png(file)
                    assertTrue(file.exists() && file.length() > 100, "PNG file should be non-empty")
                    val bytes = file.readBytes()
                    // PNG magic bytes: 89 50 4E 47 0D 0A 1A 0A
                    assertEquals(0x89.toByte(), bytes[0])
                    assertEquals(0x50.toByte(), bytes[1])
                    assertEquals(0x4E.toByte(), bytes[2])
                    assertEquals(0x47.toByte(), bytes[3])

                    val decoded = BitmapFactory.decodeFile(file.absolutePath)
                    assertNotNull(decoded)
                    assertEquals(400, decoded.width)
                    assertEquals(240, decoded.height)
                    // Inside the red box at (16..56 dp -> 32..112 px) should be red; top-left
                    // margin white.
                    assertEquals(0xFFFFFFFF.toInt(), decoded.getPixel(4, 4))
                    assertEquals(0xFFD53A47.toInt(), decoded.getPixel(60, 60))
                    decoded.recycle()
                } finally {
                    file.delete()
                }
            }
    }

    @Test
    fun aScreenPushedOverAFocusedFieldTakesTheKeyboardAway() {
        // The covered screen stays alive but dormant; its field kept focus and the keyboard, so
        // typing on the detail screen edited the list's hidden field (the first-app tutorial).
        val title = TextState("")
        headless(widthDp = 300, heightDp = 400, density = 2f) {
                val stack = BackStack<Route>(HomeRoute)
                NavHost(stack) { route ->
                    when (route) {
                        HomeRoute ->
                            Column(Modifier.fillMaxSize()) {
                                TextField(title, Modifier.fillMaxWidth().padding(all = 12.dp))
                                ButtonBase(onClick = { stack.push(DetailRoute(1)) }) {
                                    Text("Open", style = Body)
                                }
                            }
                        is DetailRoute -> Text("Detail ${route.n}", style = Body)
                        else -> Unit
                    }
                }
            }
            .use { app ->
                app.settle()
                val field = app.findAll { it is TextFieldNode }.single()
                app.tap(field.centerX, field.centerY)
                app.type("a")
                app.tap("Open")
                app.settle()
                assertNotNull(app.findOrNull("Detail 1"), app.dump())
                assertFailsWith<IllegalStateException> { app.type("ghost") }
                app.back()
                app.settle()
                assertEquals("a", title.text.toString())
            }
    }

    @Test
    fun aQuickFirstTapDoesNotLeaveTheButtonLookingPressed() {
        // The press started a spring towards alpha 0.8; the release, before any frame ran it,
        // asked for identity on a node with no layer props yet and was skipped, so the spring
        // landed on 0.8 and stayed (the crow new starter's button after its first tap).
        val btnStyle = style {
            background(0xFF1C1B1F.toInt())
            padding(horizontal = 16.dp, vertical = 8.dp)
            pressed { alpha(0.8f) }
        }
        headless(widthDp = 300, heightDp = 200, density = 2f) {
                ButtonBase(onClick = {}, style = btnStyle) { Text("Increment", style = Body) }
            }
            .use { app ->
                app.settle()
                app.tap("Increment")
                app.settle()
                val settled = app.dump()
                assertFalse("alpha=" in settled, "The button must not stay pressed:\n$settled")
            }
    }

    @Test
    fun dumpReportsRolesCheckedLayerPropsAndSkipsAnchorsByDefault() {
        val btnStyle = style {
            background(0xFF6750A4.toInt())
            padding(horizontal = 16.dp, vertical = 8.dp)
            pressed { scale(0.95f) }
        }
        headless(widthDp = 300, heightDp = 200, density = 2f) {
                var on by signal(false)
                var showBanner by signal(false)
                Column(Modifier.fillMaxSize().padding(all = 12.dp)) {
                    ButtonBase(onClick = { showBanner = !showBanner }, style = btnStyle) {
                        Text("Toggle banner", style = Body)
                    }
                    SwitchBase(
                        checked = on,
                        onCheckedChange = { on = it },
                        modifier = Modifier.size(48.dp),
                    ) {
                        Box(Modifier.size(20.dp))
                    }
                    AnimatedVisibility(showBanner, VisibilityTransition.Rise) {
                        Text("Animated", style = Body)
                    }
                }
            }
            .use { app ->
                val before = app.dump()
                assertTrue("role=button" in before, before)
                assertTrue("role=switch unchecked" in before, before)
                assertFalse("Animated" in before, before)

                // Toggle the switch by tapping its bounds.
                val switchBounds = app.findAll { it.role == LNode.ROLE_SWITCH }.single()
                app.tap(switchBounds.centerX, switchBounds.centerY)
                app.settle()
                assertTrue("role=switch checked" in app.dump(), app.dump())

                // Trigger AnimatedVisibility and inspect mid-animation layer properties before
                // settling.
                app.tap("Toggle banner")
                app.frame()
                val mid = app.dump()
                assertTrue("Animated" in mid, mid)
                assertTrue(
                    "alpha=" in mid || "ty=" in mid,
                    "Expected non-identity layer props mid-animation:\n$mid",
                )

                app.settle()
                val settled = app.dump()
                assertTrue("Animated" in settled, settled)
                assertFalse(
                    "alpha=" in settled,
                    "Settled banner should have identity alpha:\n$settled",
                )
                assertFalse(
                    "ty=" in settled,
                    "Settled banner should have identity translation:\n$settled",
                )
            }
    }

    @Test
    fun dumpReportsDisabledSelectedAndContentDescriptionSemantics() {
        var canSave by signal(false)
        var selectedTab by signal(false)
        var iconTaps by signal(0)
        headless(widthDp = 300, heightDp = 200, density = 2f) {
                Column(Modifier.fillMaxSize().padding(all = 12.dp)) {
                    ButtonBase(onClick = { selectedTab = !selectedTab }, enabled = canSave) {
                        Text("Save", style = Body)
                    }
                    ButtonBase(onClick = { canSave = !canSave }) {
                        Text("Enable save", style = Body)
                    }
                    ToggleBase(
                        checked = selectedTab,
                        onCheckedChange = { selectedTab = it },
                        role = LNode.ROLE_TAB,
                    ) {
                        Text("Home tab", style = Body)
                    }
                    Image(
                        source = null,
                        contentDescription = "Avatar \"main\"",
                        modifier = Modifier.size(32.dp).clickable { iconTaps++ },
                    )
                }
            }
            .use { app ->
                app.settle()
                val initial = app.dump()
                assertTrue("role=button disabled" in initial, initial)
                assertTrue("role=tab" in initial, initial)
                assertFalse("role=tab selected" in initial, initial)
                assertFalse(
                    "checked" in initial,
                    "Tab role must report selected, not checked:\n$initial",
                )
                assertTrue("contentDescription=\"Avatar \\\"main\\\"\"" in initial, initial)

                // Tapping the disabled Save button does not flip selectedTab.
                app.tap("Save")
                app.settle()
                assertFalse(selectedTab)

                // Enable Save, verify `disabled` disappears from dump(), then tap Save to select
                // the tab.
                app.tap("Enable save")
                app.settle()
                val afterEnable = app.dump()
                assertFalse("disabled" in afterEnable, afterEnable)

                app.tap("Save")
                app.settle()
                assertTrue(selectedTab)
                assertTrue("role=tab selected" in app.dump(), app.dump())

                // find() and tap() locate a non-text node by its contentDescription.
                val avatarBounds = app.find("Avatar \"main\"")
                assertEquals(32f, avatarBounds.width, 0.5f)
                app.tap("Avatar \"main\"")
                app.settle()
                assertEquals(1, iconTaps)

                // A zero-size node carrying contentDescription is not elided as a region anchor.
                val zeroBox = LNode(LNode.BOX).apply { contentDescription = "Zero-size landmark" }
                app.root.append(zeroBox)
                app.frame(dtMillis = 0L)
                assertTrue("contentDescription=\"Zero-size landmark\"" in app.dump(), app.dump())
            }
    }

    @Test
    fun settleThrowsOnInfiniteSpinner() {
        headless(widthDp = 200, heightDp = 200, density = 1f) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgress(color = 0xFF6750A4.toInt())
                }
            }
            .use { app ->
                app.frames(3)
                val err = assertFailsWith<AssertionError> { app.settle(maxFrames = 10) }
                assertTrue("did not settle" in (err.message ?: ""), err.message)
            }
    }

    @Test
    fun verticalScrollDragAndFlingAdvanceOffset() {
        headless(widthDp = 300, heightDp = 200, density = 2f) {
                VerticalScroll(Modifier.fillMaxSize()) {
                    repeat(40) { i ->
                        Text("Row $i", style = Heading, modifier = Modifier.padding(all = 12.dp))
                    }
                }
            }
            .use { app ->
                assertFalse("scrollY=" in app.dump(), app.dump())

                // Pure drag: moves scrollY without starting a fling.
                app.drag(fromXDp = 150f, fromYDp = 160f, toXDp = 150f, toYDp = 40f)
                assertFalse(app.hasPendingWork(), "Pure drag should not trigger a fling")
                val afterDragY = app.root.child(0).scrollY
                assertTrue(afterDragY > 0, "Expected scrollY > 0 after drag, was $afterDragY")
                assertTrue("scrollY=" in app.dump(), app.dump())

                // Fast fling: starts OverScroller and keeps moving across frames until settle().
                app.fling(fromXDp = 150f, fromYDp = 180f, toXDp = 150f, toYDp = 20f)
                assertTrue(app.hasPendingWork(), "Fling should leave OverScroller active")
                val flingFrames = app.settle()
                assertTrue(
                    flingFrames > 1,
                    "Expected fling to run across multiple frames, ran $flingFrames",
                )
                val afterFlingY = app.root.child(0).scrollY
                assertTrue(
                    afterFlingY > afterDragY,
                    "Expected fling to scroll further ($afterFlingY > $afterDragY)",
                )
            }
    }

    // --- Demo flow 1: Expand and tap counter ------------------------------------------------

    @Test
    fun demoExpandAndTapCounter() {
        headless {
            var expanded by signal(false)
            var taps by signal(0)
            var cardWidth by signal(0)
            var cardHeight by signal(0)
            val cardShape = RoundedCornerShape(16.dp)
            Column(Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 16.dp)) {
                Column(
                    Modifier.fillMaxWidth()
                        .clip(cardShape)
                        .background(0xFFF3F0FA.toInt())
                        .border(
                            2.dp,
                            if (expanded) 0xFFE53935.toInt() else 0xFF6750A4.toInt(),
                            cardShape,
                        )
                        .onSizeChanged { w, h ->
                            cardWidth = w
                            cardHeight = h
                        }
                        .padding(all = 16.dp)
                ) {
                    Row(Modifier.fillMaxWidth().clickable { expanded = !expanded }) {
                        Column(Modifier.padding(start = 12.dp)) {
                            Text(if (expanded) "Hide details" else "Show details", style = Heading)
                            Text("Card size: $cardWidth × $cardHeight px", style = Body)
                        }
                    }
                    if (expanded) {
                        Text(
                            "Details are mounted only while visible.",
                            style = Body,
                            modifier = Modifier.padding(top = 12.dp),
                        )
                        Row(Modifier.clickable { taps++ }.padding(top = 8.dp)) {
                            Text("Tapped $taps times (tap me)", style = Heading)
                        }
                    } else {
                        Text(
                            "Tap the card above to expand.",
                            style = Body,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                }
                Text(
                    "Footer: stays below the branch",
                    style = Body,
                    modifier = Modifier.padding(top = 12.dp),
                )
            }
        }
            .use { app ->
                app.settle()
                val collapsedDump = app.dump()
                assertTrue("\"Show details\"" in collapsedDump, collapsedDump)
                assertTrue("\"Tap the card above to expand.\"" in collapsedDump, collapsedDump)
                assertFalse(
                    "Details are mounted only while visible." in collapsedDump,
                    collapsedDump,
                )
                val collapsedFooterY = app.find("Footer: stays below the branch").top

                // Expand the card.
                app.tap("Show details")
                app.settle()
                val expandedDump = app.dump()
                assertTrue("\"Hide details\"" in expandedDump, expandedDump)
                assertTrue(
                    "\"Details are mounted only while visible.\"" in expandedDump,
                    expandedDump,
                )
                assertTrue("\"Tapped 0 times (tap me)\"" in expandedDump, expandedDump)
                val expandedFooterY = app.find("Footer: stays below the branch").top
                assertTrue(
                    expandedFooterY > collapsedFooterY,
                    "Footer should shift down when expanded ($expandedFooterY > $collapsedFooterY)",
                )

                // Tap the counter twice.
                app.tap("Tapped 0 times (tap me)")
                app.tap("Tapped 1 times (tap me)")
                app.settle()
                assertTrue("\"Tapped 2 times (tap me)\"" in app.dump(), app.dump())

                // Collapse and re-expand: external taps state survives the branch unmount/remount.
                app.tap("Hide details")
                app.settle()
                assertNull(app.findOrNull("Tapped 2 times (tap me)"))
                app.tap("Show details")
                app.settle()
                assertTrue("\"Tapped 2 times (tap me)\"" in app.dump(), app.dump())
            }
    }

    // --- Demo flow 2: Keyed list edits ------------------------------------------------------

    private data class Fruit(val id: Int, val name: String)

    @Test
    fun demoKeyedListEditsPreserveItemStateAcrossMoves() {
        headless {
            var fruits by signal(listOf(Fruit(1, "Apple"), Fruit(2, "Banana"), Fruit(3, "Cherry")))
            var nextId by signal(4)
            Column(Modifier.fillMaxSize().padding(all = 16.dp)) {
                Row(Modifier.padding(vertical = 8.dp)) {
                    Text(
                        "[add]",
                        style = Heading,
                        modifier =
                            Modifier.padding(end = 12.dp).clickable {
                                fruits = fruits + Fruit(nextId, "Fruit $nextId")
                                nextId++
                            },
                    )
                    Text(
                        "[rotate]",
                        style = Heading,
                        modifier =
                            Modifier.padding(end = 12.dp).clickable {
                                if (fruits.isNotEmpty()) fruits = fruits.drop(1) + fruits.first()
                            },
                    )
                    Text(
                        "[drop first]",
                        style = Heading,
                        modifier =
                            Modifier.clickable {
                                fruits = fruits.drop(1)
                            },
                    )
                }
                For(fruits, key = { it.id }) { fruit ->
                    var taps by signal(0)
                    Text(
                        "${fruit.name}: tapped $taps",
                        style = Body,
                        modifier = Modifier.padding(vertical = 4.dp).clickable { taps++ },
                    )
                }
            }
        }
            .use { app ->
                app.settle()
                // Tap Banana twice so it has distinct local state.
                app.tap("Banana: tapped 0")
                app.tap("Banana: tapped 1")
                app.settle()
                assertTrue("\"Banana: tapped 2\"" in app.dump(), app.dump())

                // Add Fruit 4.
                app.tap("[add]")
                app.settle()
                assertTrue("\"Fruit 4: tapped 0\"" in app.dump(), app.dump())

                // Rotate: Apple moves to the end, Banana becomes first with its local taps=2
                // intact.
                app.tap("[rotate]")
                app.settle()
                val afterRotate = app.dump()
                assertTrue("\"Banana: tapped 2\"" in afterRotate, afterRotate)
                assertTrue(
                    afterRotate.indexOf("Banana: tapped 2") <
                        afterRotate.indexOf("Cherry: tapped 0"),
                    afterRotate,
                )
                assertTrue(
                    afterRotate.indexOf("Fruit 4: tapped 0") <
                        afterRotate.indexOf("Apple: tapped 0"),
                    afterRotate,
                )
                assertTrue(app.find("Banana: tapped 2").top < app.find("Apple: tapped 0").top)

                // Drop first (Banana): Cherry is now first, Apple stays at the end.
                app.tap("[drop first]")
                app.settle()
                val afterDrop = app.dump()
                assertFalse("Banana" in afterDrop, afterDrop)
                assertTrue(
                    afterDrop.indexOf("Cherry: tapped 0") < afterDrop.indexOf("Fruit 4: tapped 0"),
                    afterDrop,
                )
            }
    }

    // --- Demo flow 3: Route push and back with transition settled ---------------------------

    private sealed interface Route

    private data object HomeRoute : Route

    private data class DetailRoute(val n: Int) : Route

    private data object ConfirmModal : Route, ModalRoute

    @Test
    fun demoRoutePushAndBackWithTransitionSettled() {
        headless {
            val stack = BackStack<Route>(HomeRoute)
            Box(Modifier.fillMaxSize()) {
                NavHost(stack) { route ->
                    when (route) {
                        HomeRoute -> HomeNavScreen(stack)
                        is DetailRoute -> DetailNavScreen(route.n, stack)
                        ConfirmModal ->
                            Box(
                                Modifier.fillMaxSize().background(0x66000000),
                                contentAlignment = Alignment.Center,
                            ) {
                                Column(
                                    Modifier.background(0xFFFFFFFF.toInt()).padding(all = 24.dp)
                                ) {
                                    Text("Are you sure?", style = Heading)
                                    Text(
                                        "Close",
                                        style = Heading,
                                        modifier = Modifier.clickable { stack.pop() },
                                    )
                                }
                            }
                    }
                }
            }
        }
            .use { app ->
                app.settle()
                assertTrue("\"Home screen\"" in app.dump(), app.dump())
                assertFalse(app.back(), "Back at root should not be consumed")

                // Push Detail 1: verify SlideNavTransition animates translationX mid-flight.
                app.tap("Open details")
                app.frame()
                val midPush = app.dump()
                assertTrue("\"Detail 1\"" in midPush, midPush)
                assertTrue(
                    "tx=" in midPush,
                    "Expected horizontal slide translation mid-push:\n$midPush",
                )

                val pushFrames = app.settle()
                assertTrue(
                    pushFrames > 1,
                    "Expected spring transition to run multiple frames, ran $pushFrames",
                )
                val settledDetail = app.dump()
                assertTrue("\"Detail 1\"" in settledDetail, settledDetail)
                assertTrue(
                    "dormant" in settledDetail,
                    "Covered Home screen should be dormant:\n$settledDetail",
                )
                // Home's text is dormant so findOrNull skips it; Detail's text is active.
                assertNull(app.findOrNull("Home screen"))
                assertNotNull(app.findOrNull("Detail 1"))

                // Tap counter on Detail 1.
                app.tap("Detail taps: 0")
                app.settle()
                assertTrue("\"Detail taps: 1\"" in app.dump(), app.dump())

                // Press system back: transition animates back to Home and removes Detail 1 when
                // settled.
                assertTrue(app.back(), "Back on Detail 1 should be consumed")
                app.frame()
                val midPop = app.dump()
                assertTrue(
                    "tx=" in midPop,
                    "Expected horizontal slide translation mid-pop:\n$midPop",
                )

                app.settle()
                val backHome = app.dump()
                assertTrue("\"Home screen\"" in backHome, backHome)
                assertFalse(
                    "Detail 1" in backHome,
                    "Popped Detail 1 should be removed after transition settles:\n$backHome",
                )
                assertFalse("dormant" in backHome, "Home should no longer be dormant:\n$backHome")
                assertNotNull(app.findOrNull("Home screen"))
            }
    }

    @Ui
    private fun HomeNavScreen(@Once stack: BackStack<Route>) {
        Column(Modifier.fillMaxSize().background(0xFFFFFFFF.toInt()).padding(all = 24.dp)) {
            Text("Home screen", style = Heading)
            Text(
                "Open details",
                style = Heading,
                modifier =
                    Modifier.padding(vertical = 12.dp).clickable { stack.push(DetailRoute(1)) },
            )
        }
    }

    @Ui
    private fun DetailNavScreen(@Once n: Int, @Once stack: BackStack<Route>) {
        var taps by signal(0)
        Column(Modifier.fillMaxSize().background(0xFFF3F0FA.toInt()).padding(all = 24.dp)) {
            Text("Detail $n", style = Heading)
            Text(
                "Detail taps: $taps",
                style = Body,
                modifier = Modifier.padding(vertical = 12.dp).clickable { taps++ },
            )
            Text(
                "← Back",
                style = Heading,
                modifier = Modifier.padding(vertical = 12.dp).clickable { stack.pop() },
            )
        }
    }

    // --- Demo flow 4: Form typing into both fields ------------------------------------------

    @Test
    fun demoFormTypingIntoBothFieldsThroughInputConnection() {
        headless {
            val name = signal("")
            val phone =
                TextState().apply {
                    maxLength = 10
                    inputTransformation = InputTransformation { edit, before ->
                        if (edit.any { !it.isDigit() })
                            edit.revertAllChanges(before, TextRange(before.length))
                    }
                }
            val fieldShape = RoundedCornerShape(8.dp)
            Column(
                Modifier.fillMaxSize()
                    .background(0xFFFFFFFF.toInt())
                    .padding(horizontal = 24.dp, vertical = 12.dp)
            ) {
                Text("Name", style = Body)
                TextField(
                    name,
                    Modifier.fillMaxWidth()
                        .background(0xFFF0EEF6.toInt(), fieldShape)
                        .padding(all = 12.dp),
                    keyboardOptions =
                        KeyboardOptions(
                            capitalization = Capitalization.Words,
                            imeAction = ImeAction.Next,
                        ),
                )
                Text(
                    "Phone (digits only, at most 10)",
                    style = Body,
                    modifier = Modifier.padding(vertical = 8.dp),
                )
                TextField(
                    phone,
                    Modifier.fillMaxWidth()
                        .background(0xFFF0EEF6.toInt(), fieldShape)
                        .padding(all = 12.dp),
                    keyboardOptions =
                        KeyboardOptions(type = KeyboardType.Phone, imeAction = ImeAction.Done),
                )
                Text(
                    "Hello, ${name.value.ifEmpty { "stranger" }}! (${phone.text.length}/10 digits)",
                    style = Heading,
                    modifier = Modifier.padding(vertical = 16.dp),
                )
            }
        }
            .use { app ->
                app.settle()
                assertTrue("\"Hello, stranger! (0/10 digits)\"" in app.dump(), app.dump())

                val fields = app.findAll { it is TextFieldNode }
                assertEquals(2, fields.size)

                // Tap first field, type "Ada", then press IME Next to move focus to the phone
                // field.
                app.tap(fields[0].centerX, fields[0].centerY)
                app.type("Ada")
                app.imeAction()
                app.settle()

                // Type mixed letters and 12 digits into the phone field: letters rejected, capped
                // at 10.
                app.type("12a34b56789099")
                app.settle()

                val dump = app.dump()
                assertTrue("value=\"Ada\"" in dump, dump)
                assertTrue("value=\"1234567890\"" in dump, dump)
                assertTrue("\"Hello, Ada! (10/10 digits)\"" in dump, dump)
            }
    }

    // --- Demo flow 5: Feed's horizontal row -------------------------------------------------

    private data class FeedPost(val id: Int, val title: String)

    private data class SpriteCard(val id: Int, val label: String)

    @Test
    fun demoFeedHorizontalScrollAndLazyRow() {
        val tags =
            listOf(
                "All",
                "Kanto",
                "Fire",
                "Water",
                "Grass",
                "Electric",
                "Psychic",
                "Dragon",
                "Ghost",
                "Steel",
            )
        val cards = List(30) { SpriteCard(it + 1, "Sprite #${it + 1}") }
        val posts =
            listOf(FeedPost(Int.MIN_VALUE, "Featured")) + List(100) { FeedPost(it, "Post #$it") }

        headless {
            var activeTag by signal("All")
            var lastCard by signal(0)
            Column(Modifier.fillMaxSize().background(0xFFFFFFFF.toInt())) {
                Row(Modifier.padding(horizontal = 24.dp, vertical = 12.dp)) {
                    Text(if (lastCard > 0) "Card #$lastCard" else activeTag, style = Heading)
                }
                HorizontalScroll(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                    for (tag in tags) {
                        Box(
                            Modifier.padding(horizontal = 4.dp)
                                .background(
                                    if (activeTag == tag) 0xFFE8DEF8.toInt()
                                    else 0xFFF2F0F7.toInt(),
                                    RoundedCornerShape(16.dp),
                                )
                                .clickable { activeTag = tag }
                                .padding(horizontal = 14.dp, vertical = 8.dp)
                        ) {
                            Text(tag, style = Body)
                        }
                    }
                }
                LazyColumn(posts, key = { it.id }, modifier = Modifier.weight(1f)) { post ->
                    if (post.id == Int.MIN_VALUE) {
                        LazyRow(
                            cards,
                            key = { it.id },
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        ) { card ->
                            var picked by signal(false)
                            Column(
                                Modifier.padding(horizontal = 6.dp)
                                    .background(
                                        if (picked) 0xFFE8DEF8.toInt() else 0xFFF5F4FA.toInt(),
                                        RoundedCornerShape(12.dp),
                                    )
                                    .clickable {
                                        picked = !picked
                                        lastCard = card.id
                                    }
                                    .padding(all = 10.dp)
                            ) {
                                Box(Modifier.size(64.dp).background(0xFFEDEDF2.toInt()))
                                Row(Modifier.padding(top = 6.dp)) {
                                    Circle(
                                        color =
                                            if (picked) 0xFFE53935.toInt() else 0xFF888888.toInt(),
                                        size = 14.dp,
                                    )
                                    Text(" ${card.label}", style = Body)
                                }
                            }
                        }
                    } else {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 10.dp)) {
                            Text(post.title, style = Heading)
                        }
                    }
                }
            }
        }
            .use { app ->
                app.settle()
                val initialDump = app.dump()
                assertTrue("HScroll" in initialDump, initialDump)
                assertTrue("LazyRow" in initialDump, initialDump)
                assertTrue("Sprite #1" in initialDump, initialDump)
                assertFalse(
                    "Sprite #15" in initialDump,
                    "Off-screen lazy cards should not be mounted yet:\n$initialDump",
                )

                // Tap a tag chip in the HorizontalScroll.
                app.tap("Fire")
                app.settle()
                assertTrue("\"Fire\"" in app.dump(), app.dump())

                // Drag the LazyRow horizontally to reveal later sprite cards, then tap one.
                val rowBounds =
                    app.findAll { it is LazyListNode && it.scrollsHorizontally }.single()
                app.drag(
                    fromXDp = rowBounds.right - 20f,
                    fromYDp = rowBounds.centerY,
                    toXDp = rowBounds.left + 20f,
                    toYDp = rowBounds.centerY,
                )
                app.drag(
                    fromXDp = rowBounds.right - 20f,
                    fromYDp = rowBounds.centerY,
                    toXDp = rowBounds.left + 20f,
                    toYDp = rowBounds.centerY,
                )
                app.settle()
                val afterScroll = app.dump()
                assertTrue(
                    "Sprite #6" in afterScroll ||
                        "Sprite #7" in afterScroll ||
                        "Sprite #8" in afterScroll,
                    afterScroll,
                )

                val visibleCard =
                    (5..12).firstNotNullOf { id ->
                        app.findOrNull("Sprite #$id", onScreenOnly = true)?.let { id to it }
                    }
                app.tap(visibleCard.second.centerX, visibleCard.second.centerY)
                app.settle()
                assertTrue("\"Card #${visibleCard.first}\"" in app.dump(), app.dump())
            }
    }

    // --- Pokédex grid with fake data (no network) -------------------------------------------

    private data class FakePokemon(val id: Int, val name: String)

    private sealed interface PokedexRoute

    private data object PokedexHome : PokedexRoute

    private data class PokedexDetails(val pokemon: FakePokemon) : PokedexRoute

    @Test
    fun pokedexTwoColumnGridWithFakeData() {
        val pokemon = List(40) { i -> FakePokemon(i + 1, "Pokemon #${i + 1}") }

        headless(widthDp = 411, heightDp = 891, density = 2.625f) {
                val stack = BackStack<PokedexRoute>(PokedexHome)
                Box(Modifier.fillMaxSize().background(0xFFF4EBF4.toInt())) {
                    NavHost(stack) { screen ->
                        when (screen) {
                            PokedexHome ->
                                Column(Modifier.fillMaxSize()) {
                                    Row(
                                        Modifier.fillMaxWidth()
                                            .height(64.dp)
                                            .background(0xFFD53A47.toInt())
                                            .padding(horizontal = 16.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Text(
                                            "Pokedex",
                                            style =
                                                TextStyle(
                                                    fontSizeSp = 18f,
                                                    color = 0xFFFFFFFF.toInt(),
                                                    fontWeight = FontWeight.Bold,
                                                ),
                                        )
                                    }
                                    LazyVerticalGrid(
                                        pokemon,
                                        columns = 2,
                                        key = { it.id },
                                        modifier =
                                            Modifier.fillMaxWidth().weight(1f).padding(all = 12.dp),
                                        horizontalSpacing = 12.dp,
                                        verticalSpacing = 12.dp,
                                    ) { item ->
                                        Column(
                                            Modifier.fillMaxWidth()
                                                .background(
                                                    0xFFFFFFFF.toInt(),
                                                    RoundedCornerShape(14.dp),
                                                )
                                                .clickable { stack.push(PokedexDetails(item)) }
                                                .padding(all = 14.dp)
                                        ) {
                                            Box(Modifier.size(96.dp).background(0xFFEEE8F4.toInt()))
                                            Text(
                                                item.name,
                                                style = Heading,
                                                modifier = Modifier.padding(top = 8.dp),
                                            )
                                        }
                                    }
                                }
                            is PokedexDetails ->
                                Column(
                                    Modifier.fillMaxSize()
                                        .background(0xFFFFFFFF.toInt())
                                        .padding(all = 24.dp)
                                ) {
                                    Text(
                                        "← Back",
                                        style = Heading,
                                        modifier = Modifier.clickable { stack.pop() },
                                    )
                                    Text(
                                        screen.pokemon.name,
                                        style = Heading,
                                        modifier = Modifier.padding(top = 16.dp),
                                    )
                                    Text(
                                        "National Dex #${screen.pokemon.id}",
                                        style = Body,
                                        modifier = Modifier.padding(top = 8.dp),
                                    )
                                }
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                val initialDump = app.dump()
                assertTrue("\"Pokedex\"" in initialDump, initialDump)
                assertTrue("LazyGrid" in initialDump, initialDump)
                assertTrue("\"Pokemon #1\"" in initialDump, initialDump)
                assertTrue("\"Pokemon #2\"" in initialDump, initialDump)
                assertFalse(
                    "\"Pokemon #40\"" in initialDump,
                    "Bottom of 40-item grid should not be mounted yet:\n$initialDump",
                )

                // Verify 2-column grid layout: #1 and #2 share the same top, #2 is to the right of
                // #1, #3 is below #1.
                val p1 = app.find("Pokemon #1")
                val p2 = app.find("Pokemon #2")
                val p3 = app.find("Pokemon #3")
                assertEquals(p1.top, p2.top, 0.5f, "Row 0 items should align vertically")
                assertTrue(
                    p2.left > p1.right,
                    "Column 1 should be to the right of column 0 ($p2 vs $p1)",
                )
                assertTrue(p3.top > p1.bottom, "Row 1 should be below row 0 ($p3 vs $p1)")

                // Fling down the grid to mount later items.
                app.fling(fromXDp = 205f, fromYDp = 750f, toXDp = 205f, toYDp = 150f)
                app.settle()
                val scrolledDump = app.dump()
                assertTrue(
                    (15..40).any { "\"Pokemon #$it\"" in scrolledDump },
                    "Expected later items after fling:\n$scrolledDump",
                )

                // Tap a visible card on screen to navigate to details, settle transition, verify
                // dump, then go back.
                val targetId =
                    (10..40).first { app.findOrNull("Pokemon #$it", onScreenOnly = true) != null }
                app.tap("Pokemon #$targetId")
                app.settle()
                val detailsDump = app.dump()
                assertTrue("\"National Dex #$targetId\"" in detailsDump, detailsDump)

                assertTrue(app.back())
                app.settle()
                val backDump = app.dump()
                assertTrue("\"Pokedex\"" in backDump, backDump)
                assertFalse("National Dex #$targetId" in backDump, backDump)
            }
    }

    @Test
    fun centeredPaddingKeepsAColumnInAWideWindowAndFollowsItsWidth() {
        headless(widthDp = 1000, heightDp = 400, density = 2f) {
                val window = crow.ui.windowSize()
                Column(Modifier.fillMaxWidth().padding(window.centeredPadding(600.dp))) {
                    Box(Modifier.fillMaxWidth().height(20.dp).contentDescription("row"))
                }
            }
            .use { app ->
                app.settle()
                var row = app.find("row")
                assertEquals(200f to 800f, row.left to row.right)

                app.resize(widthDp = 600, heightDp = 800)
                app.settle()
                row = app.find("row")
                assertEquals(0f to 600f, row.left to row.right)

                app.resize(widthDp = 400, heightDp = 800)
                app.settle()
                row = app.find("row")
                assertEquals(0f to 400f, row.left to row.right, "no negative padding")
            }
    }

    @Test
    fun windowSizeUpdatesLiveOnResizeAndTracksAxesIndependently() {
        var widthReads = 0
        var lastWidth = 0f
        var lastHeight = 0f
        headless(widthDp = 400, heightDp = 800, density = 2f) {
                val size = crow.ui.windowSize()
                crow.signals.renderEffect({ size.width }) { w, _ ->
                    widthReads++
                    lastWidth = w.value
                }
                crow.signals.renderEffect({ size.height }) { h, _ ->
                    lastHeight = h.value
                }
                Text("W=${size.width.value.toInt()} H=${size.height.value.toInt()}")
            }
            .use { app ->
                app.settle()
                assertEquals(400f, lastWidth, 0.5f)
                assertEquals(800f, lastHeight, 0.5f)
                assertEquals(1, widthReads)
                assertNotNull(app.findOrNull("W=400 H=800"))

                // Height-only resize updates height without waking width-only observers.
                app.resize(widthDp = 400, heightDp = 500)
                app.settle()
                assertEquals(500f, lastHeight, 0.5f)
                assertEquals(1, widthReads, "Height-only resize must not invalidate width readers")
                assertNotNull(app.findOrNull("W=400 H=500"))

                // Width resize updates synchronously in the same frame.
                app.resize(widthDp = 900, heightDp = 500)
                app.settle()
                assertEquals(900f, lastWidth, 0.5f)
                assertEquals(2, widthReads)
                assertNotNull(app.findOrNull("W=900 H=500"))
            }
    }
}
