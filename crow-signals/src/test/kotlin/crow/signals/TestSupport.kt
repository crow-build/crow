package crow.signals

/**
 * Runs [block] inside a fresh root and tears everything down afterwards, so a failing test can't
 * leave queued reactions behind for the next one.
 */
internal fun reactiveTest(block: () -> Unit) {
    resetRuntime()
    try {
        root { dispose ->
            try {
                block()
            } finally {
                dispose()
            }
        }
    } finally {
        resetRuntime()
    }
}

internal fun resetRuntime() {
    Runtime.observer = null
    Runtime.owner = null
    Runtime.flushing = false
    Runtime.flushRequested = false
    Runtime.localGraphQueue.clear()
    Runtime.renderQueue.clear()
    Runtime.effectQueue.clear()
    Runtime.settledQueue.clear()
    Runtime.pendingErrors.clear()
    Runtime.transition = null
    Runtime.transitionPending.set(false)
    Runtime.revealQueue.clear()
    Runtime.resourceQueue.clear()
    while (Runtime.tasks.poll() != null) {}
    Runtime.scheduler = Scheduler.Manual
    Runtime.maxFlushIterations = 100
}

internal fun subscribers(read: Read<*>): Int = subscriberCount(read as Source)
