package crow.ui.node

/**
 * Marks low-level `CrowView` and animation hooks exposed solely so `crow-ui-test` can drive frames
 * deterministically across module boundaries. Not intended for application code.
 */
@RequiresOptIn(
    message = "Internal Crow UI hook for crow-ui-test; not part of the stable application API.",
    level = RequiresOptIn.Level.ERROR,
)
@Retention(AnnotationRetention.BINARY)
public annotation class InternalUiTestApi

/**
 * Clears active `NodeAnimations` registrations between isolated headless test runs so leftover
 * springs from one test cannot leak into the next. Call on the test/main thread between tests.
 */
@InternalUiTestApi
public fun resetNodeAnimations() {
    NodeAnimations.reset()
    crow.ui.LoopingPhaseDriver.reset()
}

/**
 * Stops shader time (`uTime`) and clears its active timers between isolated headless test runs.
 * Call on the test/main thread between tests.
 */
@InternalUiTestApi
public fun resetShaderClock() {
    resetPlatformShaderClock()
}
