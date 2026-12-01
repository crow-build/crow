# Crow Local Store (`crow-store`) & Validation/Forms (`crow-schema`) Reference

Packages: `crow.store` (`:crow-store`, an Android library: platform-free store API, `FileStoreBackend`, and the `AndroidKeyStore`-backed `openSecretStore(context)`), `crow.schema` (`:crow-schema`, platform-free).

## `crow-store` — Reactive Local Persistence

### Opening & Lifecycle
```kotlin
// Android / JVM durable WAL store:
val backing = openFileStore(
    file = File(process.androidContext.filesDir, "crow-store/app.cstore"),
    schemaVersion = 1,
    migrations = listOf(
        StoreMigration(fromVersion = 1, toVersion = 2) { map -> /* mutate raw key/value map */ },
    ),
    asyncWrites = true, // signals update synchronously; disk writes coalesce on daemon thread
)

// Headless / JVM unit tests:
val testStore = ReactiveStore(InMemoryStoreBackend())
```
- **Always flush on background & close on cleanup** when using `asyncWrites = true`:
  ```kotlin
  runWithOwner(process.owner) {
      effect({ process.isForeground.value }) { fg, prev ->
          if (!fg && prev == true) backing.flushDisk()
      }
      onCleanup { backing.close() }
  }
  ```
- **Storage mechanics (`FileStoreBackend`):** Snapshot (`crow-store/v1`) written via `.tmp` + `fsync` + `ATOMIC_MOVE`; incremental batches append to `<file>.wal` with `CRC32` framing + `fsync` (corrupt tails ignored cleanly); auto-compacts after `compactionThreshold` (default 128) batches or via `compactNow()`.

### Keys, Codecs & Collections
- **Typed keys (`StoreKeys`):** `string`, `int`, `long`, `float`, `double`, `boolean`, `enum(name, entries, default)`, `list(name, elementCodec, default)`, `custom(name, default, codec)`.
  - `val themeState: Signal<ThemeMode> = store.state(ThemeKey)` (memoized per key name).
  - Direct ops: `store.get(key)`, `store.set(key, v)`, `store.remove(key)`, `store.clear()` (preserves `__crow_store_version__`).
- **Zero-reflection codecs (`StoreCodecs`):** `StringCodec`, `IntCodec`, `LongCodec`, `FloatCodec`, `DoubleCodec`, `BooleanCodec`, `enum(entries, fallback)`, `list(element)`, `nullable(inner)`, plus length-prefixed framing `packFields(listOf(...))` / `unpackFields(raw)` (handles newlines, colons, empty strings safely).
  ```kotlin
  val BeanCodec = object : StoreCodec<CoffeeBean> {
      override fun encode(v: CoffeeBean) = StoreCodecs.packFields(listOf(
          v.id.toString(), v.name, StoreCodecs.list(StoreCodecs.StringCodec).encode(v.notes),
      ))
      override fun decode(raw: String): CoffeeBean {
          val f = StoreCodecs.unpackFields(raw)
          return CoffeeBean(f[0].toInt(), f[1], StoreCodecs.list(StoreCodecs.StringCodec).decode(f[2]))
      }
  }
  ```
- **Collections & O(1) Secondary Indexes:**
  ```kotlin
  val brews = store.collection("brews", idOf = { it.id.toString() }, codec = BrewCodec, initial = DefaultBrews)
  val byBean = brews.index("byBean") { it.beanId }
  // Fine-grained reads:
  brews.items.value          // full list
  brews.observe(id).value    // single doc signal (or brews.byId(id))
  byBean.get(beanId).value   // O(1) bucket signal — mutating bean A never wakes bean B!
  byBean.count(beanId).value // O(1) bucket count
  // Mutations:
  brews.upsert(entry, prepend = true) // updating an existing doc writes ONLY "<name>/<id>"
  brews.delete(id)
  brews.replaceAll(nextList)
  ```
- **ACID `transaction { }`:** Nested transactions coalesce; on any thrown exception, `raw`, every touched `BoundSignal`, and every touched `StoreCollection` (including `observe` signals and `StoreIndex`es) roll back atomically.
- **Guards:** Key/collection names cannot be empty or start with `"__crow_store_"` (collections forbid `'/'`). Downgrading `schemaVersion` throws `IllegalStateException`. `initial` seeds only when `"<name>/__order__"` does not exist yet.

---

## `crow-schema` — Validation, JSON Schema & Reactive Forms

### Schema Builders (`Schemas`)
| Builder | Chainable Validators |
|---|---|
| `Schemas.string()` | `trim()`, `lowercase()`, `nonBlank(msg)`, `min(len)`, `max(len)`, `length(len)`, `email()`, `url()`, `uuid()`, `matches(regex)`, `oneOf(vararg)` |
| `Schemas.int()` / `long()` / `double()` | `min`, `max`, `positive`; `int()` also has `inRange(IntRange)` and `nonNegative` (`double` rejects `NaN`/`Infinity`) |
| `Schemas.boolean()` | `mustBeTrue(msg)` |
| `Schemas.enumOf(entries)` | `parseName(name, ignoreCase = false)` |
| `Schemas.list(elemSchema)` | `min(n)`, `max(n)`, `nonEmpty()`, `unique(msg, keyOf = { it })` |
| `Schemas.objectOf<T> { ... }` | `field("name", T::prop, schema, required = true)`, `refine(field = null, code, message) { ... }` |
| `Schemas.discriminatedUnion(...)` | `discriminatedUnion(discriminatorName, discriminatorOf, branches)` |
| `Schemas.coerceInt(...)` / `coerceDouble(...)` | `CoercingSchema<String, Int\|Double>` (chain `.then { it.min(1) }`) |

Common on every `Schema<T>`: `safeParse(input): ParseResult<T>`, `parse(input): T` (throws `SchemaValidationException`), `describe(text)`, `refine(code, message) { ... }`, `nullable()`, `toJsonSchema(): String` (Draft 2020-12).
- `ParseResult<T>`: `Success(value)` | `Failure(issues: List<ValidationIssue>)` with `isSuccess`, `getOrNull()`, `getOrThrow()`, `firstError`, `issuesOrEmpty`, `map { ... }`.
- **Note:** `ObjectSchema.safeParse(input)` validates fields and returns `Success(input)` unchanged (field-level `trim()` affects validation, not object reconstruction).

### Reactive Forms (`FormState` & `FieldState`)
```kotlin
val form = FormState(mode = ValidationMode.OnTouched) // OnChange | OnBlur | OnSubmit | OnTouched
onCleanup { form.dispose() }

val username = form.field(
    name = "username",
    initial = "",
    schema = Schemas.string().trim().min(3, "At least 3 characters"),
    asyncValidator = AsyncFieldValidator { value, onResult ->
        val job = scope.launch { onResult(if (api.isTaken(value)) "Already taken" else null) }
        Disposable { job.cancel() }
    },
)
val password = form.field("password", "", Schemas.string().min(8))
val confirm = form.field("confirm", "", Schemas.string())
form.crossField("confirm", "Passwords must match") { confirm.value.value == password.value.value }
```
- **`FieldState<T>`:** `value: Signal<T>`, `touched`, `dirty`, `validating`, `issues`, `valid`, `error: Read<String?>`; methods `setValue(next)`, `onBlur()`, `touch()`, `setExternalError(msg)`, `validate()`, `reset()`.
- **`FormState`:** `submitCount`, `isSubmitting`, `isValid`, `isDirty`, `isValidating`, `allIssues`; methods `validateAll()`, `submit { ... }`, `setSubmitting(Boolean)`, `reset()`, `dispose()`.
- **Gotchas:**
  1. Always update via `field.setValue(next)` (clears `externalError`, runs race-safe generation-guarded `asyncValidator` only when sync schema passes).
  2. `setExternalError(msg)` surfaces immediately regardless of `ValidationMode`.
  3. `form.submit { ... }` returns `false` if `isSubmitting` is already true or any field is invalid / async-validating.
