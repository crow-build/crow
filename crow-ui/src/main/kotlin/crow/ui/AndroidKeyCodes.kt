package crow.ui

import android.view.KeyEvent

public typealias PlatformKeyEvent = KeyEvent

internal val PlatformKeyEvent.platformKeyCode: Int
    get() = keyCode

internal val PlatformKeyEvent.isActionDown: Boolean
    get() = action == KeyEvent.ACTION_DOWN
