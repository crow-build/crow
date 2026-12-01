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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.layout
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// E1, Compose side: the same screen written the way an experienced Compose developer would,
// with features matched to the Crow side (BasicText, no ripple indication, circle backgrounds
// rather than clips). The label is a plain expression, the idiomatic Compose form.

private val TitleStyle = TextStyle(fontSize = 16.sp, color = Color(0xFF1B1B1F))
private val SubtitleStyle = TextStyle(fontSize = 14.sp, color = Color(0xFF5E5E66))
private val AvatarColors = Avatars.map { Color(it) }
private val LikedColor = Color(LikedRed)
private val GrayColor = Color(Gray)

/** Rows composed in the last composition (harness check). */
var composedRows = 0

/** Height of the scrolled content after the last measure (harness check). */
var composeContentHeight = 0

@Composable
fun ComposeFeed(iteration: Int, rows: Int) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).layout {
            measurable,
            constraints ->
            val placeable = measurable.measure(constraints)
            composeContentHeight = placeable.height
            layout(placeable.width, placeable.height) { placeable.place(0, 0) }
        }
    ) {
        for (i in 0 until rows) {
            ComposeFeedRow(
                title = "Item $iteration-$i",
                initialCount = iteration * 100_000 + i,
                avatar = AvatarColors[i % AvatarColors.size],
            )
        }
    }
}

@Composable
fun ComposeFeedRow(title: String, initialCount: Int, avatar: Color) {
    composedRows++
    var liked by remember { mutableStateOf(false) }
    var count by remember { mutableIntStateOf(initialCount) }
    val label = "$count likes"
    Row(
        Modifier.fillMaxWidth()
            .clickable(interactionSource = null, indication = null) { count++ }
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(40.dp).background(avatar, CircleShape))
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            BasicText(title, style = TitleStyle)
            BasicText(label, style = SubtitleStyle)
        }
        Box(
            Modifier.size(48.dp).clickable(interactionSource = null, indication = null) {
                liked = !liked
            },
            contentAlignment = Alignment.Center,
        ) {
            Box(Modifier.size(24.dp).background(if (liked) LikedColor else GrayColor, CircleShape))
        }
    }
}
