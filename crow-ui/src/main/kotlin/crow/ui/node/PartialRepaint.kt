package crow.ui.node

/** PROTOTYPE: repaint only what moved. `adb shell setprop debug.crow.partial 1`, then restart. */
internal object PartialRepaint {
    val on: Boolean by lazy {
        try {
            Class.forName("android.os.SystemProperties")
                .getMethod("get", String::class.java)
                .invoke(null, "debug.crow.partial") == "1"
        } catch (e: ReflectiveOperationException) {
            false
        }
    }

    /** Room (px) around a layer for what it draws past its node: Android repaints layer bounds. */
    val pad: Int
        get() = if (on) 66 else 0
}
