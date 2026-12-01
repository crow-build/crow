package crow.signals

/**
 * Thrown when a signal is written while a tracking scope is running (inside a [derived] computation
 * or the `track` half of an [effect], RFC §5.7). Write from event handlers or effect bodies
 * instead, or derive the value. Signals that legitimately need this opt in with `ownedWrite =
 * true`.
 *
 * @param message Diagnostic detail explaining the invalid write.
 */
public class ReactiveWriteInOwnedScopeException(message: String) : IllegalStateException(message)

/**
 * Thrown when a [derived] value depends on itself, directly or indirectly (RFC §5.2).
 *
 * @param message Diagnostic detail describing the cycle.
 */
public class ReactiveCycleException(message: String) : IllegalStateException(message)

/**
 * Thrown when a [flush] exceeds [Reactivity.maxFlushIterations] rounds, which almost always
 * indicates an effect writing a signal it (directly or indirectly) depends on (RFC §5.5).
 *
 * @param message Diagnostic detail including the round limit.
 */
public class FlushCascadeException(message: String) : IllegalStateException(message)

/**
 * Thrown when a [Context] without a default value is read with no provider above the current
 * [Owner] (RFC §7.5).
 *
 * @param message Diagnostic detail describing the missing context.
 */
public class ContextNotFoundException(message: String) : IllegalStateException(message)

/**
 * Thrown when an API that requires an active [Owner] (for example [effect], [renderEffect],
 * [reaction], [resource], [action], or [onCleanup]) is called with no current owner (RFC §5.6).
 *
 * @param message Diagnostic detail naming the API that required an owner.
 */
public class NoOwnerException(message: String) : IllegalStateException(message)
