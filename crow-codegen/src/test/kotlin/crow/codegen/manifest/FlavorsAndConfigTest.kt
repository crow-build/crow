package crow.codegen.manifest

import crow.codegen.app.CrowConfigGenerator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class FlavorsAndConfigTest {

    @Test
    fun parsesAndResolvesFlavorsAndTypedConfigWithEnvExpansion() {
        val jsonc =
            """
            {
              "name": "demo-app",
              "package": "com.example.demo",
              "version": "1.2.0",
              "defaultFlavor": "free",
              "android": {
                "label": "Demo",
                "versionCode": 10,
                "minSdk": 26,
                "targetSdk": 36,
                "permissions": ["android.permission.INTERNET"],
                "proguardFiles": ["proguard-base.pro"]
              },
              "config": {
                "API_URL": "${'$'}{env:API_HOST:-https://api.example.com}",
                "MAX_RETRIES": 3,
                "BIG_LIMIT": 5000000000,
                "SAMPLE_RATE": 0.25,
                "ENABLE_CACHE": true
              },
              "dependencies": {
                "crow-ui": "bom"
              },
              "flavors": {
                "free": {
                  "applicationIdSuffix": ".free",
                  "versionNameSuffix": "-free",
                  "label": "Demo Free",
                  "config": {
                    "PRO_TIER": false
                  }
                },
                "pro": {
                  "applicationIdSuffix": ".pro",
                  "label": "Demo Pro",
                  "icon": "@mipmap/ic_pro",
                  "android": {
                    "background": "#09090B",
                    "minSdk": 28,
                    "permissions": ["android.permission.CAMERA"],
                    "proguardFiles": ["proguard-pro.pro"],
                    "signingEnvPrefix": "CROW_RELEASE_PRO"
                  },
                  "dependencies": {
                    "crow-media": "bom"
                  },
                  "config": {
                    "API_URL": "${'$'}{env:PRO_API_URL:-https://pro.example.com}",
                    "PRO_TIER": true,
                    "MAX_RETRIES": 5
                  }
                }
              }
            }
            """
                .trimIndent()

        val env = mapOf("PRO_API_URL" to "https://custom.pro.example.com")
        val manifest = ManifestLoader.parseString(jsonc, ManifestFormat.Jsonc, envLookup = env::get)

        // Default flavor ("free")
        val free = manifest.resolveFlavor(envLookup = env::get)
        assertEquals("free", free.flavorName)
        assertEquals("com.example.demo.free", free.applicationId)
        assertEquals("1.2.0-free", free.versionName)
        assertEquals(10, free.versionCode)
        assertEquals("Demo Free", free.manifest.android.label)
        assertEquals(
            ConfigValue.StringValue("https://api.example.com"),
            free.config["API_URL"],
        )
        assertEquals(ConfigValue.BoolValue(false), free.config["PRO_TIER"])
        assertEquals(ConfigValue.IntValue(3), free.config["MAX_RETRIES"])
        assertEquals(ConfigValue.LongValue(5_000_000_000L), free.config["BIG_LIMIT"])
        assertEquals(ConfigValue.DoubleValue(0.25), free.config["SAMPLE_RATE"])

        // Explicit flavor ("pro") + CLI version overrides
        val pro =
            manifest.resolveFlavor(
                flavorName = "pro",
                versionCodeOverride = 42,
                versionNameOverride = "2.0.0-rc1",
                envLookup = env::get,
            )
        assertEquals("pro", pro.flavorName)
        assertEquals("com.example.demo.pro", pro.applicationId)
        assertEquals("2.0.0-rc1", pro.versionName)
        assertEquals(42, pro.versionCode)
        assertEquals("Demo Pro", pro.manifest.android.label)
        assertEquals("@mipmap/ic_pro", pro.manifest.android.icon)
        assertEquals("#09090B", pro.manifest.android.background)
        assertEquals(28, pro.manifest.android.minSdk)
        assertEquals("CROW_RELEASE_PRO", pro.signingEnvPrefix)
        assertEquals(
            listOf("android.permission.INTERNET", "android.permission.CAMERA"),
            pro.manifest.android.permissions,
        )
        assertEquals(
            listOf("proguard-base.pro", "proguard-pro.pro"),
            pro.manifest.android.proguardFiles,
        )
        assertTrue("build.crow:crow-media" in pro.manifest.dependencies)
        assertEquals(
            ConfigValue.StringValue("https://custom.pro.example.com"),
            pro.config["API_URL"],
        )
        assertEquals(ConfigValue.BoolValue(true), pro.config["PRO_TIER"])
        assertEquals(ConfigValue.IntValue(5), pro.config["MAX_RETRIES"])

        // Generated CrowConfig Kotlin source
        val kt = CrowConfigGenerator.generate(pro, isDebug = false)
        assertTrue("package com.example.demo" in kt, kt)
        assertTrue("public object CrowConfig {" in kt, kt)
        assertTrue("""public const val APPLICATION_ID: String = "com.example.demo.pro"""" in kt, kt)
        assertTrue("""public const val VERSION_NAME: String = "2.0.0-rc1"""" in kt, kt)
        assertTrue("public const val VERSION_CODE: Int = 42" in kt, kt)
        assertTrue("""public const val FLAVOR: String = "pro"""" in kt, kt)
        assertTrue("public const val IS_DEBUG: Boolean = false" in kt, kt)
        assertTrue(
            """public const val API_URL: String = "https://custom.pro.example.com"""" in kt,
            kt,
        )
        assertTrue("public const val BIG_LIMIT: Long = 5000000000L" in kt, kt)
        assertTrue("public const val ENABLE_CACHE: Boolean = true" in kt, kt)
        assertTrue("public const val MAX_RETRIES: Int = 5" in kt, kt)
        assertTrue("public const val PRO_TIER: Boolean = true" in kt, kt)
        assertTrue("public const val SAMPLE_RATE: Double = 0.25" in kt, kt)
    }

    @Test
    fun validatorRejectsInvalidFlavorsKeywordsAndSyntaxAndExpandsEnvLazilyPerFlavor() {
        val badManifest =
            """
            {
              "name": "bad-flavors",
              "package": "com.example.bad",
              "defaultFlavor": "missing",
              "config": {
                "APPLICATION_ID": "reserved",
                "class": "kotlin-keyword",
                "_": "underscore",
                "BAD_SYNTAX": "${'$'}{env:123INVALID}",
                "RETRIES": 3
              },
              "flavors": {
                "BadName": {
                  "applicationId": "not_a_valid_id",
                  "applicationIdSuffix": ".a",
                  "android": {
                    "minSdk": 35,
                    "targetSdk": 30,
                    "proguardFiles": ["../escape.pro"]
                  },
                  "config": {
                    "RETRIES": "three"
                  }
                },
                "testCustom": {
                  "applicationIdSuffix": ".123invalid"
                },
                "lint": {}
              }
            }
            """
                .trimIndent()

        val ex =
            assertFailsWith<ManifestValidationException> {
                ManifestLoader.parseString(
                    badManifest,
                    ManifestFormat.Jsonc,
                    envLookup = { null },
                )
            }
        val codes = ex.issues.map { it.code }.toSet()
        assertTrue("unknown_flavor" in codes, ex.errors.toString())
        assertTrue("forbidden" in codes, ex.errors.toString())
        assertTrue("reserved_keyword" in codes, ex.errors.toString())
        assertTrue("invalid_env_ref" in codes, ex.errors.toString())
        assertTrue("invalid_regex" in codes, ex.errors.toString())
        assertTrue("sdk_order" in codes, ex.errors.toString())
        assertTrue(ManifestValidator.PATH_OUTSIDE_PROJECT_CODE in codes, ex.errors.toString())
        assertTrue("config_type_mismatch" in codes, ex.errors.toString())
        // Both `class` and `_` must fail with `reserved_keyword`.
        val keywordPaths = ex.issues.filter { it.code == "reserved_keyword" }.map { it.pathString }.toSet()
        assertEquals(setOf("config.class", "config._"), keywordPaths)
    }

    @Test
    fun lazyEnvValidationIgnoresInactiveFlavorAndReleaseSigningInDebug() {
        val manifest =
            ManifestLoader.parseString(
                """
                {
                  "name": "lazy-env",
                  "package": "com.example.lazy",
                  "defaultFlavor": "free",
                  "android": {
                    "signing": {
                      "storeFile": "${'$'}{env:BASE_KEYSTORE}",
                      "keyAlias": "${'$'}{env:BASE_ALIAS}"
                    }
                  },
                  "flavors": {
                    "free": {
                      "applicationIdSuffix": ".free",
                      "config": {
                        "API_URL": "${'$'}{env:FREE_API_URL:-https://free.example.com}"
                      }
                    },
                    "pro": {
                      "applicationIdSuffix": ".pro",
                      "config": {
                        "API_URL": "${'$'}{env:PRO_SECRET_URL}"
                      },
                      "android": {
                        "signing": {
                          "storeFile": "${'$'}{env:PRO_KEYSTORE}",
                          "keyAlias": "${'$'}{env:PRO_ALIAS}"
                        }
                      }
                    }
                  }
                }
                """
                    .trimIndent(),
                ManifestFormat.Jsonc,
                envLookup = { null },
            )

        // Resolving `free` in debug mode succeeds even though PRO_SECRET_URL and BASE_KEYSTORE are unset!
        val freeDebug = manifest.resolveFlavor(flavorName = "free", envLookup = { null }, includeReleaseSigning = false)
        assertEquals("com.example.lazy.free", freeDebug.applicationId)
        assertEquals(ConfigValue.StringValue("https://free.example.com"), freeDebug.config["API_URL"])

        // Resolving `pro` fails lazily on PRO_SECRET_URL when unset.
        val proEx =
            assertFailsWith<ManifestValidationException> {
                manifest.resolveFlavor(flavorName = "pro", envLookup = { null }, includeReleaseSigning = false)
            }
        assertTrue(proEx.issues.any { it.code == "missing_env_var" }, proEx.errors.toString())

        // Resolving `pro` in debug mode succeeds once PRO_SECRET_URL is set, even without PRO_KEYSTORE.
        val proDebug =
            manifest.resolveFlavor(
                flavorName = "pro",
                envLookup = mapOf("PRO_SECRET_URL" to "https://pro.example.com")::get,
                includeReleaseSigning = false,
            )
        assertEquals(ConfigValue.StringValue("https://pro.example.com"), proDebug.config["API_URL"])

        // Resolving `pro` for release fails when PRO_KEYSTORE is unset, and succeeds when set.
        val proRelFail =
            assertFailsWith<ManifestValidationException> {
                manifest.resolveFlavor(
                    flavorName = "pro",
                    envLookup = mapOf("PRO_SECRET_URL" to "https://pro.example.com")::get,
                    includeReleaseSigning = true,
                )
            }
        assertTrue(proRelFail.issues.any { it.code == "missing_env_var" }, proRelFail.errors.toString())

        val proRelOk =
            manifest.resolveFlavor(
                flavorName = "pro",
                envLookup =
                    mapOf(
                        "PRO_SECRET_URL" to "https://pro.example.com",
                        "PRO_KEYSTORE" to "release-pro.jks",
                        "PRO_ALIAS" to "pro-key",
                    )::get,
                includeReleaseSigning = true,
            )
        assertEquals("release-pro.jks", proRelOk.manifest.android.signing?.storeFile)
        assertEquals("pro-key", proRelOk.manifest.android.signing?.keyAlias)
    }

    @Test
    fun mixedIntAndLongConfigWidensToLongAcrossAllFlavorsAndWarnsOnPartialFlavorKey() {
        val manifest =
            ManifestLoader.parseString(
                """
                {
                  "name": "widen-test",
                  "package": "com.example.widen",
                  "config": {
                    "QUOTA": 100
                  },
                  "flavors": {
                    "free": {
                      "config": {
                        "QUOTA": 500,
                        "ONLY_IN_FREE": true
                      }
                    },
                    "pro": {
                      "config": {
                        "QUOTA": 5000000000
                      }
                    }
                  }
                }
                """
                    .trimIndent(),
                ManifestFormat.Jsonc,
            )

        // ManifestValidator emits a WARNING (not error) for ONLY_IN_FREE.
        val issues = ManifestValidator.validate(manifest)
        val warnings = issues.filter { it.severity == ManifestIssueSeverity.WARNING }
        assertEquals(1, warnings.size, issues.toString())
        assertEquals("partial_flavor_config", warnings.single().code)
        assertTrue(issues.none { it.severity == ManifestIssueSeverity.ERROR }, issues.toString())

        // Both free and pro emit QUOTA as Long so shared Kotlin compiles identically across flavors!
        val freeResolved = manifest.resolveFlavor("free")
        val proResolved = manifest.resolveFlavor("pro")
        assertEquals(ConfigValue.LongValue(500L), freeResolved.config["QUOTA"])
        assertEquals(ConfigValue.LongValue(5_000_000_000L), proResolved.config["QUOTA"])
        assertTrue(
            "public const val QUOTA: Long = 500L" in CrowConfigGenerator.generate(freeResolved, isDebug = true)
        )
        assertTrue(
            "public const val QUOTA: Long = 5000000000L" in CrowConfigGenerator.generate(proResolved, isDebug = true)
        )
    }

    @Test
    fun crowConfigGeneratorEscapesStringsProperly() {
        val kt =
            CrowConfigGenerator.generate(
                packageName = "com.example.esc",
                applicationId = "com.example.esc",
                versionName = "1.0",
                versionCode = 1,
                flavor = "",
                isDebug = true,
                config =
                    mapOf(
                        "TRICKY" to ConfigValue.StringValue("a\"b\\c\$d\ne\tf"),
                    ),
            )
        assertTrue(
            "public const val TRICKY: String = \"a\\\"b\\\\c\\\$d\\ne\\tf\"" in kt,
            kt,
        )
    }

    @Test
    fun unknownFlavorThrowsActionableError() {
        val manifest =
            ManifestLoader.parseString(
                """
                {
                  "name": "plain",
                  "package": "com.example.plain"
                }
                """
                    .trimIndent(),
                ManifestFormat.Jsonc,
            )
        val ex =
            assertFailsWith<ManifestValidationException> {
                manifest.resolveFlavor(flavorName = "pro")
            }
        assertTrue("does not define any flavors" in ex.message.orEmpty())
    }
}
