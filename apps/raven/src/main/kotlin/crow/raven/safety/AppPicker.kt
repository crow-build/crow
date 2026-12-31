package crow.raven.safety

import android.content.Context
import android.graphics.drawable.Drawable
import crow.lens.Button
import crow.lens.ButtonVariant
import crow.lens.Lens
import crow.lens.LensRadius
import crow.lens.ListRow
import crow.lens.SearchField
import crow.lens.Sheet
import crow.lens.listGroup
import crow.runtime.Once
import crow.runtime.TextState
import crow.runtime.Ui
import crow.signals.currentCoroutineScope
import crow.signals.derived
import crow.signals.getValue
import crow.signals.provideDelegate
import crow.signals.signal
import crow.symbols.Symbols
import crow.symbols.rounded.Check
import crow.ui.Alignment
import crow.ui.Box
import crow.ui.Column
import crow.ui.Icon
import crow.ui.Image
import crow.ui.LazyColumn
import crow.ui.Modifier
import crow.ui.PaddingValues
import crow.ui.Role
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.SheetState
import crow.ui.Text
import crow.ui.background
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.imePadding
import crow.ui.padding
import crow.ui.semantics
import crow.ui.size
import crow.ui.weight
import kotlinx.coroutines.launch

/** The apps on this phone, to pick from by name and icon instead of by package name. */
internal class InstalledApps(
    val load: suspend () -> List<NotificationAppInfo>,
    val icon: suspend (packageName: String) -> Drawable?,
) {
    companion object {
        fun of(context: Context): InstalledApps =
            InstalledApps(
                load = {
                    filterAndSortNotificationApps(queryLauncherApps(context)) {
                        it == context.packageName
                    }
                },
                icon = { loadAppIcon(context, it) },
            )
    }
}

/** Picks any number of [apps]: a tap turns one on or off at once, and swiping the sheet away is done. */
@Ui
internal fun AppPickerSheet(
    @Once state: SheetState,
    apps: List<NotificationAppInfo>,
    selected: Set<String>,
    @Once loadIcon: suspend (packageName: String) -> Drawable?,
    @Once onChange: (packageName: String, selected: Boolean) -> Unit,
) {
    val query = TextState("")
    Sheet(state = state, onDismissRequest = { state.hide() }) {
        val found = derived {
            val words = query.text.toString().trim()
            apps.filter { it.label.contains(words, ignoreCase = true) }
        }
        Column(Modifier.fillMaxSize().imePadding()) {
            Row(
                Modifier.fillMaxWidth().padding(start = 24.dp, top = 8.dp, end = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "Choose apps",
                    style = Lens.typography.title2,
                    color = Lens.colors.foreground,
                    modifier = Modifier.weight(1f),
                )
                Button(onClick = { state.hide() }, variant = ButtonVariant.Ghost) { Text("Done") }
            }
            SearchField(
                state = query,
                placeholder = "Search apps",
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            )
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f),
                contentPadding = PaddingValues(bottom = 24.dp),
            ) {
                if (found.value.isEmpty()) {
                    item(key = "none") { VaultNotice("No apps found.") }
                } else {
                    listGroup(found.value, key = { it.packageName }) { app ->
                        val on by { app.packageName in selected }
                        ListRow(
                            title = app.label,
                            onClick = { onChange(app.packageName, !on) },
                            modifier =
                                Modifier.semantics {
                                    role = Role.Checkbox
                                    stateDescription { if (on) "Selected" else "Not selected" }
                                },
                            leading = { AppIcon(app.packageName, loadIcon) },
                            trailing = {
                                if (on) {
                                    Icon(
                                        Symbols.Rounded.Check,
                                        size = 22.dp,
                                        tint = Lens.colors.accent,
                                        contentDescription = null,
                                    )
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}

/** An app's launcher icon, with a plain tile while it loads and when it has none. */
@Ui
internal fun AppIcon(
    @Once packageName: String,
    @Once loadIcon: suspend (packageName: String) -> Drawable?,
) {
    val icon = signal<Drawable?>(null)
    currentCoroutineScope().launch { icon.value = loadIcon(packageName) }
    Box(
        Modifier.size(30.dp)
            .background(
                if (icon.value == null) Lens.colors.secondaryFill else 0,
                RoundedCornerShape(LensRadius.xs),
            )
    ) {
        Image(icon.value, contentDescription = null, modifier = Modifier.fillMaxSize())
    }
}
