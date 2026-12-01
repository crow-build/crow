package crow.bench.e1

import crow.signals.IntProp
import crow.signals.LocalGraph
import crow.signals.Prop
import crow.ui.node.LNode
import crow.ui.node.TextNode
import crow.ui.node.TextNodeStyle

// E1, Crow side. This file is hand-written to be exactly what the Crow compiler would
// generate (RFC §6.2–§6.4) for the source below — no tricks the compiler couldn't do:
// one LocalGraph per component instance, owned by the screen's owner; the dual-slot prop ABI;
// intrinsic modifiers written as node fields; one binding per dynamic node property.
// Not modeled yet (would make Crow faster): static blueprints and binding fusion.
//
// ---- Source ---------------------------------------------------------------------------
// @Ui fun Feed(iteration: Int, rows: Int) {
//     Scroll(Modifier.fillMaxSize()) {
//         Column(Modifier.fillMaxWidth()) {
//             Repeat(rows) { i ->
//                 FeedRow(title = "Item $iteration-$i", initialCount = iteration * 100_000 + i,
// avatar = Avatars[i % Avatars.size])
//             }
//         }
//     }
// }
//
// @Ui fun FeedRow(title: String, @Once initialCount: Int, avatar: Color) {
//     var liked by signal(false)
//     var count by signal(initialCount)
//     val label by { "$count likes" }
//     Row(Modifier.fillMaxWidth().clickable { count++ }.padding(horizontal = 16.dp, vertical =
// 8.dp)) {
//         Box(Modifier.size(40.dp).background(avatar, CircleShape))
//         Column(Modifier.weight(1f).padding(start = 12.dp)) {
//             Text(title, style = Title)
//             Text(label, style = Subtitle)
//         }
//         Box(Modifier.size(48.dp).clickable { liked = !liked }, contentAlignment =
// Alignment.Center) {
//             Box(Modifier.size(24.dp).background(if (liked) LikedRed else Gray, CircleShape))
//         }
//     }
// }
// ---------------------------------------------------------------------------------------

/** Per-screen constants the compiler hoists (density-resolved sizes and shared text styles). */
class FeedScope(density: Float, spToPx: (Float) -> Float) {
    val dp8 = px(8f, density)
    val dp12 = px(12f, density)
    val dp16 = px(16f, density)
    val dp24 = px(24f, density)
    val dp40 = px(40f, density)
    val dp48 = px(48f, density)
    // sp must be converted per size: Android 14+ scales font sizes nonlinearly.
    val title = TextNodeStyle(spToPx(16f), 0xFF1B1B1F.toInt())
    val subtitle = TextNodeStyle(spToPx(14f), 0xFF5E5E66.toInt())

    private fun px(dp: Float, density: Float) = (dp * density + 0.5f).toInt()
}

/** Generated for `Feed`. Returns the root node; rows are owned by the current owner. */
fun Feed(scope: FeedScope, iteration: Int, rows: Int): LNode {
    val scroll =
        LNode(LNode.SCROLL).apply {
            width = LNode.FILL
            height = LNode.FILL
        }
    val column = scroll.append(LNode(LNode.COLUMN).apply { width = LNode.FILL })
    for (i in 0 until rows) {
        // Static arguments: raw values with null getters (no allocation, no boxing).
        FeedRow(
            scope,
            column,
            "Item $iteration-$i",
            null,
            iteration * 100_000 + i,
            Avatars[i % Avatars.size],
            null,
        )
    }
    return scroll
}

/** Generated for `FeedRow`: its compiled local graph (RFC §6.3). */
@Suppress("FunctionName")
fun FeedRow(
    scope: FeedScope,
    parent: LNode,
    title: String,
    title_p: Prop<String>?,
    initialCount: Int, // @Once: single slot
    avatar: Int,
    avatar_p: IntProp?,
) = FeedRowState(scope, parent, title, title_p, initialCount, avatar, avatar_p)

class FeedRowState(
    scope: FeedScope,
    parent: LNode,
    title: String,
    title_p: Prop<String>?,
    initialCount: Int,
    avatar: Int,
    avatar_p: IntProp?,
) : LocalGraph() {
    // Local state as plain fields.
    private var liked = false
    private var count = initialCount
    private var label = "$count likes"

    // Nodes that have dynamic properties.
    private val subtitleNode: TextNode
    private val dotNode: LNode

    init {
        val row =
            parent.append(LNode(LNode.ROW)).apply {
                width = LNode.FILL
                paddingLeft = scope.dp16
                paddingRight = scope.dp16
                paddingTop = scope.dp8
                paddingBottom = scope.dp8
                clickable { setCount(count + 1) }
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
        subtitleNode = column.append(TextNode(label, scope.subtitle))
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
                background = if (liked) LikedRed else Gray
                backgroundShape = LNode.SHAPE_CIRCLE
            }
    }

    private fun setLiked(value: Boolean) {
        if (value == liked) return
        liked = value
        markDirty(SLOT_LIKED)
    }

    private fun setCount(value: Int) {
        if (value == count) return
        count = value
        markDirty(SLOT_COUNT)
    }

    override fun update(mask: Long) {
        if (mask and SLOT_COUNT != 0L) {
            val newLabel = "$count likes"
            if (newLabel != label) {
                label = newLabel
                subtitleNode.setText(newLabel) // layout phase
            }
        }
        if (mask and SLOT_LIKED != 0L) {
            dotNode.setBackgroundColor(if (liked) LikedRed else Gray) // draw phase
        }
    }

    private companion object {
        const val SLOT_LIKED = 1L
        const val SLOT_COUNT = 2L
    }
}

val Avatars =
    intArrayOf(
        0xFFE57373.toInt(),
        0xFF64B5F6.toInt(),
        0xFF81C784.toInt(),
        0xFFFFB74D.toInt(),
        0xFFBA68C8.toInt(),
        0xFF4DB6AC.toInt(),
    )
const val LikedRed = 0xFFD32F2F.toInt()
const val Gray = 0xFFBDBDBD.toInt()
