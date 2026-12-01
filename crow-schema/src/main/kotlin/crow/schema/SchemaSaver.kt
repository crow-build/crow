package crow.schema

import crow.runtime.Saver

/**
 * Converts this [Schema] into a Crow `savedState` [Saver] with zero reflection.
 *
 * Values are validated and normalized by [Schema.parse] on both save and restore. When restored
 * bytes fail validation (for example after an app update changed schema constraints),
 * [SchemaValidationException] is thrown and `SavedStateRegistry` cleanly falls back to the initial
 * state.
 *
 * Works directly for primitive, `String`, `Enum`, `List`, `Map`, `nullable`, `describe`, `refine`,
 * `discriminatedUnion`, and `objectOf` schemas that declare `construct { ... }`. For custom object
 * schemas without `construct { ... }`, use the explicit `toSaver(encode, decode)` overload.
 */
public fun <T> Schema<T>.toSaver(): Saver<T> =
    Saver(
        save = { value -> encodeSavable(value) },
        restore = { raw -> decodeSavable(raw) },
    )

/**
 * Converts this [Schema] into a Crow `savedState` [Saver] using explicit reflection-free [encode]
 * and [decode] lambdas while validating values through [Schema.parse] on both save and restore.
 */
public fun <T> Schema<T>.toSaver(
    encode: (T) -> Any?,
    decode: (Any?) -> T,
): Saver<T> =
    Saver(
        save = { value -> encode(parse(value)) },
        restore = { raw -> parse(decode(raw)) },
    )
