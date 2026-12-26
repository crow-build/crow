# App functions: let assistants use a Crow app

Status: proposal, 2026-12-24, revised 2026-12-26 after Gemini's review (§12). Replaces step B4 of [AGENT-BRIDGE.md](AGENT-BRIDGE.md). AF0 is done (§2); nothing else is built.

Android's [AppFunctions](https://developer.android.com/ai/appfunctions) let an app offer functions ("create a task") that assistants such as Gemini find and call without opening the app. This document gives Crow apps that in one annotation. Android 16 and newer; on older versions the service is switched off.

## 1. What it looks like

```kotlin
/** A saved task. */
data class Task(val id: Long, val title: String, val priority: Priority)

enum class Priority { Low, Normal, High }

class TaskFunctions(private val tasks: TaskRepository) {
    /**
     * Creates a task and returns it.
     *
     * @param title What to do, for example "Buy milk".
     * @param priority How urgent it is.
     */
    @AppFunction
    suspend fun createTask(title: String, priority: Priority = Priority.Normal): Task {
        if (title.isBlank()) invalidArgument("title must not be blank")
        return tasks.create(title, priority)
    }
}

@CrowApplication
fun start(process: ProcessHost): TaskRepository {
    val tasks = TaskRepository(process)
    process.appFunctions.register(TaskFunctions(tasks))
    return tasks
}
```

```jsonc
"android": { "system": { "appFunctions": true } }
```

That is all. The build writes the schema, the service and the manifest entry. If the app is open, the new task shows up on screen, because the function changes the same state the screen reads.

## 2. What we measured

A throwaway app with a hand-written service and schema, built with `crow build` 0.1.4 and called with `adb shell cmd app_function` on an Android 17 emulator (API 37.0). A second app repeated it on 2026-12-26 and also ran on an Android 16 emulator (API 36, image r07), where the app called its own functions:

| Checked | Result |
|---|---|
| App closed, force-stopped, open, R8 release build | All work. Android starts the process, and calls arrive on the main thread (not on Android 16, below). |
| Input checks | Android does none. A wrong type arrives as what it is (`"abc"` as `String[]`), so it can be told apart from an omitted value, though Android's typed getters return `null` for both. Several values can arrive for a single one. A missing required value, a wrong type, an unknown enum value and an unknown parameter all reach the app. |
| Numbers | Integers arrive as `long`, with no range check: 9999999999 reached an `int` parameter. A `double` sent as `2` arrives as a `long`. |
| Omitted values | Absent, and so is a JSON `null`, so they can be told apart from `0` or `false`. An empty list is absent too. |
| An exception thrown by the function | Its message goes to the caller, whatever it says. |
| Caller gives up | The cancellation signal fires. Work goes on unless the app stops it. |
| A mistake in the schema file | The whole file is ignored. Only the system log says so. |
| Google's `app_functions_schema.xsd` left out | Calls still work, but parameters vanish from what assistants see. |
| Turning a function on or off from the app | Works. A disabled call never reaches the app. |
| After installing | Functions are listed within 2 to 6 seconds, but after more than 20 right after a boot. Two calls right after that failed with a system error (2000). |
| Error 1500, which the platform has no constant for | Arrives with its message, on both versions. |
| A result of 3 million characters | Arrives, on both versions. |
| Phone locked with a PIN | **The function runs and its result comes back**, on both versions. Called with `adb` on Android 17 and by the app itself on both; an assistant may add its own check. |

Android 16 differs in ways that matter:

| Checked on Android 16 | Result |
|---|---|
| Only the newer file (`android.app.appfunctions.v2`) | **No function exists.** Every call fails with 1003. |
| Only the older file (`android.app.appfunctions`), or both | Works. Android 17 accepts both side by side. |
| Thread | Calls arrive on a background thread. |
| What an assistant can read | On this image only the function's name and whether it is on: no description, no parameters. Phones with a newer AppSearch system module may show more; not checked. |
| `adb shell cmd app_function` | Doesn't exist. |
| Errors, turning functions on, cancelling | As on Android 17. |

Not tested: a physical phone, Android 17.2's access levels, and Gemini itself, which needs a Play developer account and Google's preview program.

## 3. Principles

1. **One Kotlin function is the only source.** Name, types, optional parameters and documentation come from it. No second description to keep in step.
2. **Bad input never reaches the function.** Crow checks what Android doesn't.
3. **Mistakes fail the build, never silently.** A dropped schema is the worst failure here, so the app developer never writes one.
4. **No screen needed.** Functions belong to the process, so they live in `crow-system`, not in the agent bridge. The bridge operates the screen that is open; app functions are what the app can do without one.
5. **Platform API only**, as in the rest of `crow-system` ([SYSTEM.md](SYSTEM.md)). Google's Jetpack library needs KSP, which `crow-build` doesn't run.

## 4. API (`crow-system`)

```kotlin
@Target(FUNCTION) @Retention(BINARY)
annotation class AppFunction(
    /** Off until the app turns it on: for functions that need a signed-in user. */
    val enabledByDefault: Boolean = true,
    /** Refuses calls while the phone is locked: for functions that show or change private data. */
    val requireUnlocked: Boolean = false,
)

val ProcessHost.appFunctions: AppFunctions

interface AppFunctions {
    /** Offers every @AppFunction of [functions]. Call it in the process entry. */
    fun register(functions: Any)

    /** Turns one function on or off. Remembered across restarts. */
    fun setEnabled(name: String, enabled: Boolean)
}

/** Ends the call and tells the assistant what to fix. */
fun invalidArgument(message: String): Nothing

/** Ends the call: the thing asked for doesn't exist. */
fun notFound(message: String): Nothing
```

- **Registered in the process entry**, like notification actions and jobs. Android can start the process just to call a function. The app builds the object itself, by hand or from its `@AppGraph`, so nothing new is needed for injection. An app without a `@CrowApplication` entry gets the same build error as for the rest of `android.system`.
- **`register` fails loudly.** An object without `@AppFunction` functions, or a name that is already registered, throws at process start.
- **`setEnabled` takes effect at once and is never lost.** Crow saves the wanted state, returns, and tells Android in the background; the last call wins. Until Android has listed the functions, which takes a few seconds, its own call can fail, so Crow tries again, also after a restart. The service checks the saved state itself. The state is kept out of backups, so a new phone doesn't start with functions on that need a signed-in user. Before Android 16 it does nothing.
- **A function's name is its id.** Names must be unique in the app, because assistants and saved on/off states refer to them. Renaming one is a breaking change. Only letters, digits and `_`. A clear name matters most: on Android 16 it may be all an assistant sees.
- **`@AppFunction` goes on public, final member functions of a class or object**, `suspend` or not. Compile errors: generics, `vararg`, extension functions, overrides, `@Ui` functions, and owners that are abstract, inner, local, interfaces or value classes.
- **`invalidArgument` and `notFound` throw.** A `runCatching` around them swallows the answer; their KDoc says so.

### Types

| Kotlin | Notes |
|---|---|
| `String`, `Boolean`, `Int`, `Long`, `Float`, `Double` | `Int` and `Float` are range-checked. A whole number is accepted for `Double` and `Float`, a fraction is refused for `Int` and `Long`, and so are NaN and infinity. |
| `enum class` | Sent as the entry's name. Assistants see the allowed values. An empty enum is a compile error. |
| `data class` | Its primary constructor's public properties, nested as needed. Compile errors: recursion (also through a list), generics, and default values in a class used as input (below). |
| `List<T>` of these | An omitted list and an empty one look the same, so the only default allowed is `emptyList()`. `List<T>?`, `List<T?>` and lists of lists are compile errors. |
| `Unit` | Result only. |

Dates, files and images come later (AF4). Anything else is a compile error that names the parameter and the types that work.

**Optional** means the parameter has a default value or is nullable. The default is the real Kotlin default, because an omitted value arrives as absent. Google's library passes `0`, `false` or `null` instead and asks each function to handle that.

In a data class used as input, only a nullable property is optional. Its Kotlin defaults can't be used: when the class sits in another file, an incremental compile doesn't see them.

## 5. What happens on a call

1. Android binds `crow.system.CrowAppFunctionService`. The process entry has already run.
2. Crow finds the function by name and checks that it is on.
3. Crow checks every argument, by its actual type and not through Android's typed getters, and reports all problems at once, by name: `priority must be Low, Normal or High, not "urgent"`, or `item.title is missing` for a nested one. Unknown parameters are ignored and logged in debug builds.
4. The function runs as a coroutine on the main thread, where Crow's state lives. Android 16 calls on a background thread, so Crow always switches. Slow work moves off it as anywhere else in a Crow app. Two calls can overlap, like two button handlers.
5. The result goes back exactly once, even if the caller gives up as the function finishes. Giving up cancels the coroutine.

| What happens | Assistant gets |
|---|---|
| A value | The value |
| `invalidArgument`, or a failed check | 1001 and the message |
| The function is off | 1002 |
| `requireUnlocked`, and the phone is locked | 1000 and "unlock the phone first" |
| Unknown name, or never registered | 1003. The log says it wasn't registered in the process entry. |
| `notFound` | 1500 and the message. Google's library uses this code; the platform has no constant for it. |
| The caller gave up | 2001 |
| Any other exception | 3000 and "createTask failed". The details go to the app's log, never to the caller. |

## 6. How the build does it

The compiler does the work; packaging only collects it.

1. **Compile.** `crow-compiler` checks each `@AppFunction` and makes its class implement an internal interface, with code that checks the arguments, calls the function and encodes the result. `register` uses that interface, so there is no reflection and nothing for R8 to be told. For an omitted argument the code evaluates a copy of the parameter's own default expression, in order, so a default may use the parameters before it.
2. **Describe.** The compiler also reads the function's KDoc and stores shape and text as JSON in an annotation on the function, kept in the class file and out of the release app. One per function, because a class-file string can't pass 64 KB.
3. **Package.** Both build paths read those annotations from the app's compiled classes, before R8, and write two files next to Google's schema file: `assets/crow_app_functions.xml` with everything, and `assets/crow_app_functions_v1.xml` with only names and on/off defaults, without which Android 16 finds nothing. One shared writer in `crow-codegen` does this for `crow-build` and Gradle, so they can't drift. It needs a class-file reader there (ASM), its first dependency.
4. **Manifest.** `CrowSystemManifestContributor` adds the service when `appFunctions` is on (§7).

The build runs in this order: manifest, then compile, then schema. The manifest step can't know whether the code has functions, which is why there is a config flag.

**Incremental compiles.** Measured on `crow-build`'s incremental compiler: changing a data class or enum recompiles the functions that name it, but changing a class *nested* in that one doesn't. The schema would be stale and the generated code would call a constructor that is gone. When the checker records each nested type as used by the function, as `crow-inject` already does for its graphs, it recompiles. A KDoc edit recompiles its own file, so descriptions can't go stale.

**Only function KDoc is used.** Text on data classes and enums isn't passed on in the first version; it sits in other files, where the same staleness would return.

**Work this needs in `crow-build`:** a release bundle packs its assets before Kotlin compiles, so `AabPackager` must also take files made afterwards. Gradle already does the same for symbol fonts ([symbol-fonts.gradle.kts](../../gradle/symbol-fonts.gradle.kts)). `checkBuildParity` compares asset names only, in the APK only; it must compare the contents of these files, in the bundle too.

**Google's schema file** (`app_functions_schema.xsd`, Apache 2.0) ships inside `crow-codegen`, is credited in ACKNOWLEDGMENTS and NOTICE, and is packed only into apps with `appFunctions` on. Despite its name it isn't standard XML Schema (it uses `xs:documentType` and `cardinality`), so ordinary validators reject it.

**Build errors:** two functions with one name; `@AppFunction` without `appFunctions` in the config, or the reverse; no KDoc on a function (an assistant can't choose a function that isn't described). **Warning:** a parameter without KDoc.

**Where functions can live:** the app module. They are thin and call into any module, as `TaskFunctions` calls `TaskRepository`. `crow-build` doesn't compile local modules yet, and a dependency shouldn't add things an assistant can do without the app saying so.

**During `crow dev`:** editing a class with app functions rebuilds and reinstalls the app, which `crow dev` already does for a class that holds state. A change to a function's name, types or KDoc must always take that path, because it changes a packaged file.

## 7. Safety

- **Off unless asked for,** twice: the config flag and the annotation.
- **Only trusted callers.** Other apps need `EXECUTE_APP_FUNCTIONS`, which Android gives to authorized assistants. Only the system can bind the service, which `BIND_APP_FUNCTION_SERVICE` guards.
- **Off before Android 16.** There that permission doesn't exist, so another app could define it, bind the service and crash the app on a missing class. The service is enabled through a resource that is true only from API 36.
- **The phone may be locked.** A function runs with no screen and nobody watching. Android doesn't stop it (§2), so anyone holding the phone could ask an assistant for private data. `requireUnlocked` refuses such calls, as it already does for notification actions. It is off by default, because adding milk to a list from the lock screen is useful; the docs will say when to turn it on.
- **The app still decides.** An assistant can misunderstand, or be steered by text it read somewhere. The docs will say: offer what's easy to undo, never payments or deletion without a screen to confirm on, and return no more than the question needs.
- **No leaks through errors** (§5).
- **Crow doesn't pass on who is calling.** Android advises against behaving differently per caller.

## 8. Testing

```kotlin
@Test fun rejectsAnUnknownPriority() = runTest {
    val process = TestProcessHost()
    process.appFunctions.register(TaskFunctions(TaskRepository(process)))
    val result = (process.appFunctions as FakeAppFunctions).call("createTask", """{"title":"Milk","priority":"urgent"}""")
    assertEquals("priority must be Low, Normal or High, not \"urgent\"", result.error?.message)
}
```

`FakeAppFunctions` is what `process.appFunctions` is in tests, like `FakeWork` for jobs. `call` runs the same generated checks as a real call and copies Android's habits: whole numbers arrive as `Long`, empty lists as absent.

On a device, `crow functions` lists what Android actually registered, and `crow functions call createTask '{"title":"Milk"}'` runs one. If Android dropped the schema, the command finds the reason in the system log and prints it. It takes the CLI's usual `--device`, `--flavor` and `--json`, and needs Android 17: Android 16 has no such command, and `crow functions` says so.

## 9. Alternatives

| Option | Why not |
|---|---|
| Google's Jetpack library | Needs KSP, an abstract service, a manifest block and wrapper classes, and passes `0` for omitted numbers. An app built with Gradle can still use it. |
| Describe functions in `crow.jsonc` | A second source that drifts from the code. |
| Describe them with `crow-schema` in code | Android reads the schema from the APK, so the build would have to run app code. |
| Do everything in the source scanner, as for routes | It can't resolve types from other files. |
| Read KDoc in the source scanner and types in the compiler (this proposal's first version) | The compiler sees the KDoc too (checked with a probe), and matching the halves by name breaks on overloads. |
| Expose the agent bridge's `act` | It needs an open screen, and gives an assistant every button. |

## 10. Slices

| Slice | What | Proof |
|---|---|---|
| AF0 | Done 2026-12-26: Android 16, wrong types, error 1500, large results. It added the second file and the thread switch. | §2. |
| AF1 | API, compiler checks, generated code and recorded lookups, for simple types and enums. `FakeAppFunctions`. | Compiler tests for every error. Property test: any JSON input gives a value or an error, never a crash. Robolectric tests with real `GenericDocument`s, and on API 34 that nothing loads an Android 16 class. |
| AF2 | Schema writer, manifest and config, in both build paths, bundles included. One function in the Showcase. | A JVM test reads Google's schema file and checks every element, type and count in our XML against it, and that each nested element has an `<id>`. `checkBuildParity` with the content checks of §6. Incremental tests: edit KDoc, a parameter, an enum; add and remove a function. Listed and called on an Android 17 emulator, debug and R8 release; called on an Android 16 one. |
| AF3 | Data classes, lists, `setEnabled`, `requireUnlocked`, `crow functions`. Docs page and skill. | An incremental test with a nested type. Emulator runs of §2's tables, and `requireUnlocked` on a locked emulator. |
| AF4 | Dates; files and images; asking the user to continue on a screen; the same functions as tools for an app's own agent (`crow-agent`). Each designed when an app needs it. | |

Before Gemini, Google's open-source [testing agent](https://github.com/android/appfunctions) can find and call the functions on a device. Gemini itself needs an app on Play and Google's approval, so that test comes when an app is going there anyway. Raven is the first user, with a function such as "ask a raven".

The roadmap puts performance first and new features only when listed. This one is listed (B4), but it doesn't go ahead of the phone measurements.

## 11. Settled questions

1. **The config flag stays.** The manifest is written before the code is compiled, so without it every `crow-system` app would get an exported service.
2. **Missing KDoc is an error on a function and a warning on a parameter.** An assistant can't choose a function that isn't described; `id: Long` often explains itself.

## 12. Review, 2026-12-26

Gemini reviewed the first version against the code: build after changes. We checked each finding before taking it.

- **Taken:** the hole before Android 16, bundle assets, app module only, KDoc in the compiler, one annotation per function, default values, stricter types, the missing error codes, saved `setEnabled` state, the locked phone, stronger proofs.
- **Not taken:** a compile-time check of what is passed to `register`, since it already throws at process start.
- **Found while checking:** the nested types that incremental compiles miss (§6), and that input data classes can't use Kotlin defaults (§4).
