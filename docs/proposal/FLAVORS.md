# Proposal: Flavors, Typed `CrowConfig`, and CI Overrides in `crow.jsonc`

Status: **implemented** · Touches: `crow-codegen/`, `build-logic/` (`build.crow.app`), `:crow-build`, `crow-cli/`, `site/public/schemas/crow.v1.schema.json` · Refines: [BUILD-PATHS.md](BUILD-PATHS.md), [reviews/config-format.md](reviews/config-format.md)

---

## 1. Goal

Keep `crow.jsonc` / `crow.toml` declarative, hermetic, and sub-millisecond to parse (no executable `crow.config.kt`), while supporting the real-world app variations teams reach for Gradle DSLs to express:

1. **Product flavors** (`"flavors": { "free": { ... }, "pro": { ... } }` + optional `"defaultFlavor"`) across both build paths (`crow-build` and `build.crow.app`).
2. **Typed `CrowConfig`** generated in Kotlin (`<package>.CrowConfig`) from base + per-flavor `"config"` entries plus standard build metadata (`APPLICATION_ID`, `VERSION_NAME`, `VERSION_CODE`, `FLAVOR`, `IS_DEBUG`), replacing untyped `BuildConfig` string hacks.
3. **CI values without code:** explicit environment variable expansion (`${env:VAR}`, `${env:VAR:-default}`) and CLI / Gradle overrides for `versionCode` and `versionName`.
4. **Live editor validation:** `$schema` pointers in apps and live `ManifestValidator` diagnostics in `crow lsp` as you edit `crow.jsonc` or `crow.toml`.

---

## 2. Flavors v1: Single Dimension (`"crow"`)

In v1, Crow supports a **single flavor dimension** (`"crow"` in AGP). Keeping flavors single-dimensional covers the overwhelming majority of apps (`free`/`pro`, `staging`/`prod`, white-label brands) without combinatorial variant explosion. Multi-dimension support remains a clean future extension if needed.

```jsonc
{
  "$schema": "https://crow.build/schemas/crow.v1.schema.json",
  "name": "my-app",
  "package": "com.example.myapp",
  "version": "1.2.0",
  "defaultFlavor": "free",
  "config": {
    "API_URL": "${env:API_URL:-https://api.example.com}",
    "MAX_RETRIES": 3,
    "ENABLE_ANALYTICS": true
  },
  "flavors": {
    "free": {
      "applicationIdSuffix": ".free",
      "versionNameSuffix": "-free",
      "label": "My App Free",
      "config": {
        "PRO_FEATURES": false
      }
    },
    "pro": {
      "applicationIdSuffix": ".pro",
      "label": "My App Pro",
      "android": {
        "background": "#09090B",
        "signingEnvPrefix": "CROW_RELEASE_PRO"
      },
      "dependencies": {
        "crow-media": "bom"
      },
      "config": {
        "PRO_FEATURES": true
      }
    }
  }
}
```

### Flavor Naming & Selection

- Flavor names must match `^[a-z][a-zA-Z0-9]*$` and must not collide with reserved source set / build type names (`main`, `debug`, `release`, `test`, `androidTest`, `crow`).
- When `"flavors"` is non-empty:
  - `--flavor <name>` (in `crow build`, `crow run`, `crow dev`) selects that flavor explicitly; unknown names fail with the list of valid flavors.
  - When `--flavor` is omitted, `defaultFlavor` is used if declared; otherwise the first declared flavor is selected.
- When `"flavors"` is empty:
  - Passing `--flavor` fails immediately; `CrowConfig.FLAVOR` is `""`.

---

## 3. Merge Rules (Base + Flavor)

Both `crow-build` and `build.crow.app` use the exact same merge logic in `crow-codegen` (`CrowManifest.resolveFlavor(...)`):

| Field | Merge rule |
|---|---|
| `applicationId` | `flavor.applicationId` (mutually exclusive with `applicationIdSuffix`), else `base.resolvedApplicationId + (flavor.applicationIdSuffix ?: "")` |
| `versionName` | CLI/Gradle `--version-name` override, else `base.resolvedVersionName + (flavor.versionNameSuffix ?: "")` |
| `versionCode` | CLI/Gradle `--version-code` override, else `base.android.versionCode` |
| `label`, `icon`, `roundIcon` | Flavor overrides base when set |
| `android.background`, `backgroundDark`, `splash`, `minSdk`, `targetSdk`, `signing` | Flavor overrides base when set; merged `targetSdk >= minSdk` and `compileSdk >= minSdk` are re-validated |
| `android.permissions`, `android.proguardFiles` | Appended in order with deduplication (`(base + flavor).distinct()`) |
| `dependencies` | Map merge (`base + flavor`, flavor wins on duplicate coordinate) |
| `config` | Map merge (`base + flavor`, flavor wins on duplicate key; conflicting primitive types between base and flavor are a validation error) |
| Sources & Resources | `src/<flavor>/kotlin` (or `src/<flavor>/`) is compiled alongside `src/main/kotlin`; `src/<flavor>/res` overlays `src/main/res`; `src/<flavor>/assets` overlays `src/main/assets` |

---

## 4. Typed `CrowConfig`

Both build paths generate `<package>.CrowConfig` (a `public object` with `const val` fields) before Kotlin compilation:

```kotlin
package com.example.myapp

public object CrowConfig {
    public const val APPLICATION_ID: String = "com.example.myapp.pro"
    public const val VERSION_NAME: String = "1.2.0"
    public const val VERSION_CODE: Int = 1
    public const val FLAVOR: String = "pro"
    public const val IS_DEBUG: Boolean = true

    public const val API_URL: String = "https://api.example.com"
    public const val ENABLE_ANALYTICS: Boolean = true
    public const val MAX_RETRIES: Int = 3
    public const val PRO_FEATURES: Boolean = true
}
```

Supported `config` value types: `String`, `Boolean`, `Int`, `Long`, `Double`. Keys must be valid Kotlin identifiers (`^[A-Za-z_][A-Za-z0-9_]*$`) and must not collide with the five standard fields above.

---

## 5. CI Values Without Code & Per-Flavor Release Signing

### Environment Variable Expansion

String values in the manifest (`version`, `android.versionName`, `android.label`, `android.applicationId`, `android.signing.*`, flavor string overrides, and `config` string values) support explicit expansion:

- `${env:VAR}` — expands to `VAR`; fails `ManifestValidator` with `missing_env_var` if unset or empty.
- `${env:VAR:-default}` — expands to `VAR` if set and non-empty, otherwise `default`.

### CLI & Gradle Overrides

- `crow build/run/dev`: `--flavor <name>`, `--version-code <int>`, `--version-name <str>`
- Gradle (`build.crow.app`): `-Pcrow.versionCode=<int>`, `-Pcrow.versionName=<str>` (plus standard AGP tasks like `:app:assembleProRelease` / `:app:bundleProRelease`)

### Release Signing per Flavor

1. If a flavor sets `android.signingEnvPrefix` (e.g. `"CROW_RELEASE_PRO"`), release signing resolves `<PREFIX>_STORE_FILE`, `<PREFIX>_STORE_PASSWORD`, `<PREFIX>_KEY_ALIAS`, `<PREFIX>_KEY_PASSWORD` (falling back to gitignored `keystore.<flavor>.properties`, then base `CROW_RELEASE_*` / `keystore.properties`).
2. Otherwise, if a flavor sets `android.signing` (`storeFile`, `keyAlias`, `storePasswordEnv`, `keyPasswordEnv`), that keystore config is used for the flavor.
3. Otherwise, the app's base release signing convention (`CROW_RELEASE_*` / `keystore.properties`) applies.

---

## 6. Build Parity

`gradle checkBuildParity` verifies both `apps/showcase` (unflavored) and a flavored app built by both `crow-build` and `build.crow.app`, asserting identical `applicationId`, `versionName`, `versionCode`, flavor resources, and generated `CrowConfig` across both build paths.
