# Build-Time AGSL Validation & Typed Uniforms

**Status:** Proposed (Phase 1 closeout)
**Modules:** `crow-compiler` (FIR checker, pure JVM), `crow-ui` (small `ShaderUniforms` additions)

## Problem

`crow.ui.ShaderBrush(agsl, fallback, uniforms)` and `Modifier.contentShader(agsl, contentUniform, uniforms)` accept AGSL as a raw `String` and bind uniforms by string name. Because headless tests run on software canvases (or fall back on API < 33), syntax errors, misspelled uniform names, and setter/type mismatches only crash mid-draw on an API 33+ device (`IllegalArgumentException` from `RuntimeShader`).

## 1. Where checks run

A K2 FIR `FirFunctionCallChecker` (`AgslShaderChecker`) in `crow-compiler` — pure JVM, zero `android.*`, zero bundled native/SkSL compiler. It inspects calls to:

- `crow.ui.ShaderBrush(...)`
- `crow.ui.contentShader(...)` (`Modifier.contentShader`)

The checker runs only when `agsl` evaluates to a compile-time constant string via a small FIR constant evaluator supporting:

- string literals (`"..."`, `"""..."""`),
- `const val` references,
- same-module final `val` references without custom getters (covering `private val FooAgsl = """...""".trimIndent()`, the dominant idiom in Crow),
- constant string concatenation (`+` and string templates with constant parts),
- `.trimIndent()` and `.trimMargin(...)` (with a constant prefix or default `"|"`).

Non-constant `agsl` sources (parameters, `var`, runtime interpolation, control flow) are skipped silently.

## 2. Diagnostics (`CR4001`–`CR4005`)

`CR1001`–`CR1005` (reactivity), `CR2001`–`CR2007` (DI), and `CR3001`–`CR3005` (lint warnings) are taken, so AGSL checks use `CR4001`–`CR4005` in `CrowErrors`.

**Guiding rule:** zero false positives beats broader coverage. When unsure, do not report.

| Code | Severity | What it catches |
|---|---|---|
| `CR4001` | Error | Structural/syntax errors in AGSL: unbalanced `{}()[]`, unclosed `/*` comment, missing `half4\|float4\|vec4 main(float2\|vec2 ...)` definition with a body, malformed top-level `uniform` declaration (missing name/`;` or unsupported uniform type), GLSL-only syntax AGSL rejects (`#version`, top-level `precision`/`varying`/`attribute`, `sampler2D`, `texture2D`, `gl_FragColor`, `gl_FragCoord`, `void main(`), or `Modifier.contentShader` whose AGSL lacks `uniform shader <contentUniform>;` (when `contentUniform` is constant or defaulted). |
| `CR4002` | Error | `ShaderUniforms` setter called with a constant name not declared as a `uniform` in `agsl`. |
| `CR4003` | Error | `ShaderUniforms` setter type does not match the uniform's declared AGSL type (e.g. `float` on `float2`, `color` on `half3`, scalar/vector setter on an array uniform of length ≠ 1, `int` on `float`). |
| `CR4004` | Warning | `color(name, argb)` targeting a plain `uniform half4\|float4\|vec4` without `layout(color)`. `Shaders.kt` catches `IllegalArgumentException` and falls back to `setFloatUniform(r, g, b, a)`, so it does not crash, but it throws/catches every frame on API 33+ and skips Android's working-color-space conversion. Suppressible with `@Suppress("CR4004")`. |
| `CR4005` | Warning | Declared `uniform` never set in `uniforms { ... }`. Excludes `uTime` (`float`/`half`) on `ShaderBrush` (auto-fed by `ShaderClock`) and `<contentUniform>` (`shader`) on `Modifier.contentShader` (auto-fed by `RenderEffect`). Suppressible with `@Suppress("CR4005")`. |

### Uniform type compatibility (`CR4003`)

| `ShaderUniforms` setter | Accepted AGSL uniform types |
|---|---|
| `float(name, v)` | `float`, `half` (non-array) |
| `float2(name, x, y)` | `float2`, `half2`, `vec2` (non-array) |
| `float3(name, x, y, z)` | `float3`, `half3`, `vec3` (non-array) |
| `float4(name, x, y, z, w)` | `float4`, `half4`, `vec4` (non-array, with or without `layout(color)`) |
| `floatArray(name, values)` | any `float`/`half`/`vec`/`mat` scalar, vector, matrix, or array thereof |
| `int(name, v)` | `int`, `short` (non-array) |
| `int2(name, x, y)` | `int2`, `ivec2`, `short2` (non-array) |
| `int3(name, x, y, z)` | `int3`, `ivec3`, `short3` (non-array) |
| `int4(name, x, y, z, w)` | `int4`, `ivec4`, `short4` (non-array) |
| `intArray(name, values)` | any `int`/`ivec`/`short` scalar, vector, or array thereof |
| `color(name, argb)` | `half4`, `float4`, `vec4` (non-array; warns `CR4004` without `layout(color)`) |

### False-positive guards

- Both SkSL array forms (`uniform float4 rects[8];` and `uniform float4[8] rects;`) and multi-declarator uniforms (`uniform float a, b;`) are parsed cleanly.
- If `CR4001` reports a malformed `uniform` declaration, `CR4002` and `CR4005` are skipped for that call to prevent cascading noise.
- Non-constant uniform names in setter calls are skipped silently.
- `CR4005` (unused uniform) is skipped whenever `uniforms` is not a direct lambda literal, contains a setter call with a non-constant name, passes `this` (`ShaderUniforms`) to another function, or invokes an unknown member/extension function on `ShaderUniforms` (a helper may populate the remaining uniforms).

## 3. Typed uniforms API

`ShaderUniforms` today only exposes `float`, `float2`, and `color`. Rather than inventing a codegen DSL or wrapper `UniformKey` classes — which add boilerplate and build-path coupling without catching anything the FIR checker does not already check directly against the AGSL string — we complete the minimal `RuntimeShader`-aligned typed setter surface on `ShaderUniforms` in `crow-ui`:

```kotlin
public fun float3(name: String, x: Float, y: Float, z: Float)
public fun float4(name: String, x: Float, y: Float, z: Float, w: Float)
public fun floatArray(name: String, values: FloatArray)
public fun int(name: String, value: Int)
public fun int2(name: String, x: Int, y: Int)
public fun int3(name: String, x: Int, y: Int, z: Int)
public fun int4(name: String, x: Int, y: Int, z: Int, w: Int)
public fun intArray(name: String, values: IntArray)
```

Each maps 1:1 to an API 33 `android.graphics.RuntimeShader` method (`setFloatUniform` / `setIntUniform`), adds zero runtime allocation, and is validated at compile time by `CR4002`/`CR4003`.

## 4. Source locations

The constant string evaluator preserves a per-character offset map back to the Kotlin source file through raw string literals, `.trimIndent()`, `.trimMargin(...)`, and concatenations:

- **`CR4001`** (syntax/structure): when the offending AGSL span maps into the current `KtSourceFile`, report using `KtSourceElement.fakeElement(..., KtSourceElementOffsetStrategy.Custom.Initialized(start, end))` pointing directly at the AGSL token's line and column; otherwise fall back to the `agsl` argument expression. Always include `(AGSL line L:C)` in the message. Missing `uniform shader <contentUniform>;` reports on the `contentUniform` argument (or `contentShader` call).
- **`CR4002`, `CR4003`, `CR4004`**: report directly on the offending setter call inside `uniforms { ... }`.
- **`CR4005`**: report on the `uniforms` lambda (or the `ShaderBrush`/`contentShader` call when omitted), unambiguously identifying which call site omitted the uniform even when multiple sites share one AGSL constant.

## 5. Non-goals

- No bundled SkSL/AGSL compiler, JNI, or native binary.
- No expression-level type checking or control-flow analysis inside AGSL function bodies.
- No codegen DSL or generated uniform-holder classes.
