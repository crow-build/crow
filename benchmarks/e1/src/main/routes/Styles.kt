package crow.bench.e1.files

import crow.ui.FontWeight
import crow.ui.TextStyle

// The file-routes demo's looks: shared by its pages (a routes folder can hold plain Kotlin too).
internal const val Ink = 0xFF1B1B1F.toInt()
internal const val Muted = 0xFF5E5E66.toInt()
internal const val Accent = 0xFF6750A4.toInt()
internal val PageTitle = TextStyle(fontSizeSp = 24f, fontWeight = FontWeight.SemiBold, color = Ink)
internal val Body = TextStyle(fontSizeSp = 16f, color = Muted)
internal val LinkText = TextStyle(fontSizeSp = 17f, fontWeight = FontWeight.Medium, color = Accent)
