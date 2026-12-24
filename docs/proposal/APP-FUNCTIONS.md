# App functions: let assistants use a Crow app

Status: proposal, 2026-12-24, not yet reviewed by Gemini. Replaces step B4 of [AGENT-BRIDGE.md](AGENT-BRIDGE.md). Nothing here is built.

Android's [AppFunctions](https://developer.android.com/ai/appfunctions) let an app offer functions ("create a task") that assistants such as Gemini find and call without opening the app. This document gives Crow apps that in one annotation. Android 16 and newer; on older versions the functions are never called and cost nothing.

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

A throwaway app with a hand-written service and schema, built with `crow build` 0.1.4 and called with `adb shell cmd app_function` on an Android 17 emulator (API 37.0):

| Checked | Result |
|---|---|
| App closed, force-stopped, open, R8 release build | All work. Android starts the process, and calls arrive on the main thread. |
| Input checks | Android does none. A missing required value, a wrong type, an unknown enum value and an unknown parameter all reach the app. |
| Numbers | Integers arrive as `long`, with no range check: 9999999999 reached an `int` parameter. A `double` sent as `2` arrives as a `long`. |
| Omitted values | Absent, so they can be told apart from `0` or `false`. An empty list is absent too. |
| An exception thrown by the function | Its message goes to the caller, whatever it says. |
| Caller gives up | The cancellation signal fires. Work goes on unless the app stops it. |
| A mistake in the schema file | The whole file is ignored. Only the system log says so. |
| Google's `app_functions_schema.xsd` left out | Calls still work, but parameters vanish from what assistants see. |
| Turning a function on or off from the app | Works. A disabled call never reaches the app. |
| After installing | Functions are listed within 2 to 6 seconds. Two calls right after that failed with a system error (2000). |

Not tested: Android 16, Android 17.2's access levels, and Gemini itself, which needs a Play developer account and Google's preview program.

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
)

val ProcessHost.appFunctions: AppFunctions

interface AppFunctions {
    /** Offers every @AppFunction of [functions]. Call it in the process entry. */
    fun register(functions: Any)

    /** Turns one function on or off. Android remembers it across restarts. */
    suspend fun setEnabled(name: String, enabled: Boolean)
}

/** Ends the call and tells the assistant what to fix. */
fun invalidArgument(message: String): Nothing

/** Ends the call: the thing asked for doesn't exist. */
fun notFound(message: String): Nothing
```

- **Registered in the process entry**, like notification actions and jobs. Android can start the process just to call a function. The app builds the object itself, by hand or from its `@AppGraph`, so nothing new is needed for injection. An app without a `@CrowApplication` entry gets the same build error as for the rest of `android.system`.
- **`setEnabled` survives a fresh install.** Until Android has listed the functions, which takes a few seconds, its own call can fail. Crow keeps the wanted state and tries again. The service checks that state too, so a function turned off is off at once.
- **A function's name is its id.** Names must be unique in the app, because assistants and saved on/off states refer to them. Renaming one is a breaking change.
- **`@AppFunction` goes on public member functions of a class or object**, `suspend` or not. Generics, `vararg`, extension functions and `@Ui` functions are compile errors.

### Types

| Kotlin | Notes |
|---|---|
| `String`, `Boolean`, `Int`, `Long`, `Float`, `Double` | `Int` is range-checked. |
| `enum class` | Sent as the entry's name. Assistants see the allowed values. |
| `data class` | Its primary constructor's properties, nested as needed. Recursive types are a compile error. |
| `List<T>` of these | An omitted list and an empty one look the same, so the only default allowed is `emptyList()`. |
| `Unit` | Result only. |

Dates, files and images come later (AF4). Anything else is a compile error that names the parameter and the types that work.

**Optional** means the parameter has a default value or is nullable. The default is the real Kotlin default, because an omitted value arrives as absent. Google's library passes `0`, `false` or `null` instead and asks each function to handle that.

## 5. What happens on a call

1. Android binds `crow.system.CrowAppFunctionService`. The process entry has already run.
2. Crow finds the function by name. An unknown one, or one never registered, returns "function not found" and logs which `register` call is missing.
3. Crow checks every argument and reports all problems at once, by name: `priority must be Low, Normal or High, not "urgent"`. Unknown parameters are ignored and logged in debug builds.
4. The function runs as a coroutine on the main thread, where Crow's state lives. Slow work moves off it as anywhere else in a Crow app.
5. The result goes back, exactly once. If the caller gives up, the coroutine is cancelled.

| Function ends with | Assistant gets |
|---|---|
| A value | The value |
| `invalidArgument` | Error 1001 and the message |
| `notFound` | Error 1500 and the message |
| Any other exception | Error 3000 and "createTask failed". The details go to the app's log, never to the caller. |

## 6. How the build does it

The compiler knows the types but not the documentation. The source scanner knows the documentation but not the types. So each does its half, and packaging joins them.

1. **Compile.** `crow-compiler` checks each `@AppFunction` and makes its class implement an internal interface, with code that checks the arguments, calls the function (using Kotlin's own defaults) and encodes the result. `register` uses that interface, so there is no reflection and nothing for R8 to be told. The compiler also stores the function's shape as JSON in a class-file annotation that only the build reads.
2. **Scan.** `crow-codegen` reads the KDoc of the functions, their parameters and the data classes, by full name.
3. **Package.** Both build paths read the shapes from the compiled classes, add the KDoc, and write `assets/crow_app_functions.xml` next to Google's schema file. One shared writer in `crow-codegen` does this for `crow-build` and Gradle, so they can't drift; `checkBuildParity` covers it.
4. **Manifest.** `CrowSystemManifestContributor` adds the service, guarded by `BIND_APP_FUNCTION_SERVICE`, when `appFunctions` is on.

The shape is stored per class so that incremental compiles work: an unchanged class keeps its shape. KDoc isn't part of a class's binary interface, so a KDoc edit wouldn't recompile the functions that use the class; scanning it separately avoids stale descriptions.

**Build errors:** two functions with one name; `@AppFunction` without `appFunctions` in the config, or the reverse; no KDoc on a function (an assistant can't choose a function that isn't described). **Warning:** a parameter without KDoc.

**Where functions can live:** the app and its local modules. Functions in published libraries are left out: their sources aren't there to read, and a dependency shouldn't add things an assistant can do without the app saying so.

**During `crow dev`:** a change inside a function reloads as usual. A change to its name, types or KDoc changes a packaged file, so it needs a reinstall, and `crow dev` says so.

## 7. Safety

- **Off unless asked for,** twice: the config flag and the annotation.
- **Only trusted callers.** Other apps need `EXECUTE_APP_FUNCTIONS`, which Android gives to authorized assistants. Only the system can bind the service.
- **The app still decides.** An assistant can misunderstand, or be steered by text it read somewhere. The docs will say: offer what's easy to undo, never payments or deletion without a screen to confirm on, and return no more than the question needs.
- **No leaks through errors** (§5).
- **Crow doesn't pass on who is calling.** Android advises against behaving differently per caller, and `adb` calls showed an empty name.

## 8. Testing

```kotlin
@Test fun rejectsAnUnknownPriority() = runTest {
    val process = TestProcessHost()
    process.appFunctions.register(TaskFunctions(TaskRepository(process)))
    val result = process.appFunctions.call("createTask", """{"title":"Milk","priority":"urgent"}""")
    assertEquals("priority must be Low, Normal or High, not \"urgent\"", result.error?.message)
}
```

`call` is a test helper that runs the same generated checks as a real call.

On a device, `crow functions` lists what Android actually registered, and `crow functions call createTask '{"title":"Milk"}'` runs one. If Android dropped the schema, the command finds the reason in the system log and prints it.

## 9. Alternatives

| Option | Why not |
|---|---|
| Google's Jetpack library | Needs KSP, an abstract service, a manifest block and wrapper classes, and passes `0` for omitted numbers. An app built with Gradle can still use it. |
| Describe functions in `crow.jsonc` | A second source that drifts from the code. |
| Describe them with `crow-schema` in code | Android reads the schema from the APK, so the build would have to run app code. |
| Do everything in the source scanner, as for routes | It can't resolve types from other files. |
| Expose the agent bridge's `act` | It needs an open screen, and gives an assistant every button. |

## 10. Slices

| Slice | What | Proof |
|---|---|---|
| AF0 | Two unknowns, before any product code. Android 16: run the test app there (needs a system image download). Gradle: turn compiled classes into an asset without a task cycle. | Both work, or this design changes. |
| AF1 | API, compiler checks and generated code, for simple types and enums. Test helper. | Compiler tests for every error. Property test: any JSON input gives a value or an error, never a crash. |
| AF2 | Shapes, KDoc scan, schema writer, manifest and config, in both build paths. | `checkBuildParity`. Listed and called on an emulator, debug and release. |
| AF3 | Data classes, lists, `setEnabled`, `crow functions`. Docs page, skill, a function in the Showcase. | Emulator runs of §2's table. |
| AF4 | Dates; files and images; asking the user to continue on a screen; the same functions as tools for an app's own agent (`crow-agent`). Each designed when an app needs it. | |

A Gemini test comes whenever there is a Play account. Raven is the first user, with a function such as "ask a raven".

The roadmap puts performance first and new features only when listed. This one is listed (B4), but it doesn't go ahead of the phone measurements.

## 11. Open questions

1. **Is the config flag worth it?** The annotation already says yes once. For: the manifest gains an exported service, and `crow-system` asks for this everywhere else. Against: one more thing to forget, though the build error names the line to add. This proposal keeps it.
2. **Should missing KDoc be an error or a warning?** This proposal says error for functions, warning for parameters.
