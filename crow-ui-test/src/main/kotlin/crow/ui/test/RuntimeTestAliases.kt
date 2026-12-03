package crow.ui.test

/**
 * Deprecated source-compatibility alias for [crow.runtime.TestProcessHost], which moved to
 * `:crow-runtime-test` so plain-JVM tests can use it under `crow test` without Robolectric.
 */
@Deprecated(
    message =
        "Moved to crow.runtime.TestProcessHost in :crow-runtime-test; will be removed in 0.2.0.",
    replaceWith = ReplaceWith("TestProcessHost", "crow.runtime.TestProcessHost"),
)
public typealias TestProcessHost = crow.runtime.TestProcessHost

/**
 * Deprecated source-compatibility alias for [crow.runtime.TestAppHost], which moved to
 * `:crow-runtime-test` so plain-JVM tests can use it under `crow test` without Robolectric.
 */
@Deprecated(
    message = "Moved to crow.runtime.TestAppHost in :crow-runtime-test; will be removed in 0.2.0.",
    replaceWith = ReplaceWith("TestAppHost", "crow.runtime.TestAppHost"),
)
public typealias TestAppHost = crow.runtime.TestAppHost
