// Canonical @Ui Counter snippet for the compiler lab on the examples page.
// Verified by `gradle :checkSiteSnippets` and lowered by `gradle :generateSiteCounterArtifact`
// using K2JVMCompiler + crow-compiler (`-Xphases-to-dump-before=JvmUpgradeCallableReferences`).

export const COUNTER_SNIPPET_RAW = /* kotlin */ `import crow.runtime.Ui // hide
import crow.signals.getValue // hide
import crow.signals.provideDelegate // hide
import crow.signals.setValue // hide
import crow.signals.signal // hide
import crow.ui.Arrangement // hide
import crow.ui.Box // hide
import crow.ui.Column // hide
import crow.ui.Modifier // hide
import crow.ui.Row // hide
import crow.ui.Text // hide
import crow.ui.background // hide
import crow.ui.clickable // hide
import crow.ui.dp // hide
import crow.ui.size // hide

private const val EMBER: Int = 0xFFFF855F.toInt() // hide
private const val INK: Int = 0xFF1F201E.toInt() // hide

@Ui
fun Counter() {
    var count by signal(0)
    var accent by signal(false)

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Count: \$count")
        Box(Modifier.size(16.dp).background(if (accent) EMBER else INK))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("+1", modifier = Modifier.clickable { count++ })
            Text("Accent", modifier = Modifier.clickable { accent = !accent })
        }
    }
}
`;
