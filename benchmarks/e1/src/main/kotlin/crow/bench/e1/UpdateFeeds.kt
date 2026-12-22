package crow.bench.e1

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import crow.signals.IntProp
import crow.signals.LocalGraph
import crow.signals.Prop
import crow.signals.renderEffect
import crow.signals.runWithOwner
import crow.ui.node.LNode
import crow.ui.node.TextNode

// Update benchmark screens: the same rows, but each row's count comes from external state
// (as when rows render data from a store). Writing that state is the update under test.

// ---- Crow ---------------------------------------------------------------------------
// Source:
// @Ui fun UpdateFeed(counts: List<Signal<Int>>) {
//     Scroll(Modifier.fillMaxSize()) { Column(Modifier.fillMaxWidth()) {
//         Repeat(counts.size) { i -> UpdateRow(title = "Item $i", count = counts[i].value, avatar =
// Avatars[i % 6]) }
//     } }
// }
// @Ui fun UpdateRow(title: String, count: Int, avatar: Color) { var liked by signal(false); ...
// Text("$count likes") ... }
//
// `count = counts[i].value` is a dynamic argument, so it is passed as a getter. The label reads
// it, so its binding depends on a dynamic source: a render effect (RFC §6.3, rule 2).

fun CrowUpdateFeed(scope: FeedScope, counts: List<crow.signals.Signal<Int>>): LNode {
    val scroll =
        LNode(LNode.SCROLL).apply {
            width = LNode.FILL
            height = LNode.FILL
        }
    val column = scroll.append(LNode(LNode.COLUMN).apply { width = LNode.FILL })
    for (i in counts.indices) {
        val source = counts[i]
        UpdateRowState(
            scope,
            column,
            "Item $i",
            null,
            0,
            IntProp { source.value },
            Avatars[i % Avatars.size],
            null,
        )
    }
    return scroll
}

class UpdateRowState(
    scope: FeedScope,
    parent: LNode,
    title: String,
    title_p: Prop<String>?,
    count: Int,
    count_p: IntProp?,
    avatar: Int,
    avatar_p: IntProp?,
) : LocalGraph() {
    private var liked = false
    private val dotNode: LNode

    init {
        val row =
            parent.append(LNode(LNode.ROW)).apply {
                width = LNode.FILL
                paddingLeft = scope.dp16
                paddingRight = scope.dp16
                paddingTop = scope.dp8
                paddingBottom = scope.dp8
            }
        row.append(LNode(LNode.BOX)).apply {
            width = scope.dp40
            height = scope.dp40
            background = avatar_p?.get() ?: avatar
            backgroundShape = LNode.SHAPE_CIRCLE
        }
        val column =
            row.append(LNode(LNode.COLUMN)).apply {
                weight = 1f
                paddingLeft = scope.dp12
            }
        column.append(TextNode(title_p?.get() ?: title, scope.title))
        val subtitle = column.append(TextNode("", scope.subtitle))
        if (count_p == null) {
            subtitle.setText("$count likes")
        } else {
            runWithOwner(this) {
                renderEffect({ "${count_p.get()} likes" }) { label, _ -> subtitle.setText(label) }
            }
        }
        val like =
            row.append(LNode(LNode.BOX)).apply {
                width = scope.dp48
                height = scope.dp48
                contentAlignment = LNode.ALIGN_CENTER
                clickable { setLiked(!liked) }
            }
        dotNode =
            like.append(LNode(LNode.BOX)).apply {
                width = scope.dp24
                height = scope.dp24
                background = Gray
                backgroundShape = LNode.SHAPE_CIRCLE
            }
    }

    private fun setLiked(value: Boolean) {
        if (value == liked) return
        liked = value
        markDirty(1L)
    }

    override fun update(mask: Long) {
        if (mask and 1L != 0L) dotNode.setBackgroundColor(if (liked) LikedRed else Gray)
    }
}

// ---- Compose --------------------------------------------------------------------------
// Rows receive `count: () -> Int` and read it inside, the recommended way to keep a change
// from recomposing the parent: only the changed row recomposes.

private val TitleStyleU = TextStyle(fontSize = 16.sp, color = Color(0xFF1B1B1F))
private val SubtitleStyleU = TextStyle(fontSize = 14.sp, color = Color(0xFF5E5E66))
private val AvatarColorsU = Avatars.map { Color(it) }

@Composable
fun ComposeUpdateFeed(counts: List<androidx.compose.runtime.MutableIntState>) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        for (i in counts.indices) {
            val state = counts[i]
            ComposeUpdateRow(
                title = "Item $i",
                count = { state.intValue },
                avatar = AvatarColorsU[i % AvatarColorsU.size],
            )
        }
    }
}

/** [ComposeUpdateFeed] as a lazy list, the way an app would write it. */
@Composable
fun ComposeLazyUpdateFeed(counts: List<androidx.compose.runtime.MutableIntState>) {
    LazyColumn(Modifier.fillMaxSize()) {
        items(counts.size, key = { it }) { i ->
            ComposeUpdateRow(
                title = "Item $i",
                count = { counts[i].intValue },
                avatar = AvatarColorsU[i % AvatarColorsU.size],
            )
        }
    }
}

@Composable
fun ComposeUpdateRow(title: String, count: () -> Int, avatar: Color) {
    var liked by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(40.dp).background(avatar, CircleShape))
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            BasicText(title, style = TitleStyleU)
            BasicText("${count()} likes", style = SubtitleStyleU)
        }
        Box(
            Modifier.size(48.dp).clickable(interactionSource = null, indication = null) {
                liked = !liked
            },
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier.size(24.dp)
                    .background(if (liked) Color(LikedRed) else Color(Gray), CircleShape)
            )
        }
    }
}
