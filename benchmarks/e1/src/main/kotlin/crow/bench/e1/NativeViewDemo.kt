package crow.bench.e1

import android.webkit.WebView
import android.widget.EditText
import crow.material3.Button
import crow.material3.OutlinedButton
import crow.runtime.Once
import crow.runtime.TextState
import crow.runtime.Ui
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Box
import crow.ui.Column
import crow.ui.DialogBase
import crow.ui.FontWeight
import crow.ui.Modifier
import crow.ui.NativeView
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.Text
import crow.ui.TextField
import crow.ui.TextStyle
import crow.ui.background
import crow.ui.border
import crow.ui.clickable
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.padding
import crow.ui.safeDrawingPadding
import crow.ui.shadow
import crow.ui.width

/**
 * NativeView interop demo (`interop-host`): hosts a Crow `TextField`, a platform `EditText`, and a
 * platform `WebView` side by side, plus a modal `DialogBase` that paints above both native views
 * and intercepts touches over them while open.
 */
@Ui
internal fun NativeViewDemoScreen(@Once onBack: () -> Unit) {
    val crowState = TextState("Crow field")
    var nativeHint by signal("Native Android EditText")
    var showDialog by signal(false)

    Box(Modifier.fillMaxSize().background(0xFFF6F2FA.toInt())) {
        Column(
            Modifier.fillMaxSize()
                .safeDrawingPadding()
                .padding(horizontal = 20.dp, vertical = 16.dp)
        ) {
            Row(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
                Text(
                    "← Back",
                    style =
                        TextStyle(
                            fontSizeSp = 18f,
                            fontWeight = FontWeight.Bold,
                            color = 0xFF6750A4.toInt(),
                        ),
                    modifier = Modifier.clickable { onBack() }.padding(end = 16.dp),
                )
                Text(
                    "NativeView Interop",
                    style =
                        TextStyle(
                            fontSizeSp = 20f,
                            fontWeight = FontWeight.Bold,
                            color = 0xFF1D1B20.toInt(),
                        ),
                )
            }

            Text(
                "1. Crow TextField",
                style =
                    TextStyle(
                        fontSizeSp = 14f,
                        fontWeight = FontWeight.Medium,
                        color = 0xFF49454F.toInt(),
                    ),
            )
            TextField(
                crowState,
                modifier =
                    Modifier.fillMaxWidth()
                        .padding(vertical = 8.dp)
                        .background(0xFFFFFFFF.toInt(), RoundedCornerShape(8.dp))
                        .border(1.dp, 0xFF79747E.toInt(), RoundedCornerShape(8.dp))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
            )

            Text(
                "2. Native Android EditText",
                style =
                    TextStyle(
                        fontSizeSp = 14f,
                        fontWeight = FontWeight.Medium,
                        color = 0xFF49454F.toInt(),
                    ),
                modifier = Modifier.padding(top = 8.dp),
            )
            NativeView(
                factory = { ctx ->
                    EditText(ctx).apply {
                        setSingleLine(true)
                        setText("Hello from EditText")
                    }
                },
                modifier = Modifier.fillMaxWidth().height(52.dp).padding(vertical = 4.dp),
                update = { et -> et.hint = nativeHint },
            )

            Row(Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
                Button(onClick = { showDialog = true }) {
                    Text("Open dialog above views")
                }
            }

            Text(
                "3. Native Android WebView",
                style =
                    TextStyle(
                        fontSizeSp = 14f,
                        fontWeight = FontWeight.Medium,
                        color = 0xFF49454F.toInt(),
                    ),
                modifier = Modifier.padding(top = 8.dp, bottom = 6.dp),
            )
            NativeView(
                factory = { ctx ->
                    WebView(ctx).apply {
                        loadData(
                            "<html><body style='font-family:sans-serif;padding:16px;background:#EADDFF;color:#21005D;'>" +
                                "<h3>Embedded WebView</h3><p>Rendered inside CrowView in tree order underneath Crow overlays.</p></body></html>",
                            "text/html",
                            "utf-8",
                        )
                    }
                },
                modifier = Modifier.fillMaxWidth().height(200.dp),
            )
        }

        DialogBase(open = showDialog, onDismissRequest = { showDialog = false }) {
            Column(
                Modifier.width(300.dp)
                    .shadow(8.dp, RoundedCornerShape(24.dp))
                    .background(0xFFFFFFFF.toInt(), RoundedCornerShape(24.dp))
                    .padding(all = 24.dp)
            ) {
                Text(
                    "Dialog above NativeView",
                    style =
                        TextStyle(
                            fontSizeSp = 18f,
                            fontWeight = FontWeight.Bold,
                            color = 0xFF1D1B20.toInt(),
                        ),
                )
                Text(
                    "This modal paints above both EditText and WebView.",
                    style = TextStyle(fontSizeSp = 14f, color = 0xFF49454F.toInt()),
                    modifier = Modifier.padding(top = 8.dp, bottom = 16.dp),
                )
                OutlinedButton(onClick = { showDialog = false }) {
                    Text("Close")
                }
            }
        }
    }
}
