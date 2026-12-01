package e2.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.platform.ComposeView

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val index = intent.getIntExtra("screen", 0)
        val state = mutableIntStateOf(0)
        setContentView(ComposeView(this).apply { setContent { ScreenAt(index, state) } })
    }
}
