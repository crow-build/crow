package crow.build.manifest

import crow.build.android.AndroidSdkTools
import crow.codegen.app.CrowThemeResources
import crow.codegen.manifest.AndroidBackupConfig
import crow.codegen.manifest.AndroidConfig
import crow.codegen.manifest.AndroidShortcutConfig
import crow.codegen.manifest.AndroidSigningConfig
import crow.codegen.manifest.AndroidSplashConfig
import crow.codegen.manifest.AndroidSystemConfig
import crow.codegen.manifest.AndroidSystemForegroundConfig
import crow.codegen.manifest.AppMetadata
import crow.codegen.manifest.BuildTarget
import crow.codegen.manifest.ConfigNode
import crow.codegen.manifest.CrowManifest
import crow.codegen.manifest.CrowToolchainConfig
import crow.codegen.manifest.DependencySpec
import crow.codegen.manifest.JsoncParser
import crow.codegen.manifest.ManifestFormat
import crow.codegen.manifest.ManifestLoader
import crow.codegen.manifest.ManifestValidator
import crow.codegen.manifest.RepositorySpec
import crow.codegen.manifest.RoutesConfig
import crow.codegen.manifest.SourceRootsConfig
import crow.codegen.manifest.SymbolsConfig
import crow.schema.ParseResult
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ManifestAndSchemaTest {
    private fun baseValidManifest(): CrowManifest =
        CrowManifest(
            schemaVersion = 1,
            schemaRef = "https://crow.build/schemas/crow.v1.schema.json",
            app =
                AppMetadata(name = "demo-app", version = "1.0.0", packageName = "com.example.demo"),
            crow =
                CrowToolchainConfig(
                    version = "0.1.0",
                    kotlinVersion = "2.5.0",
                    jvmTarget = 17,
                    routes = false,
                ),
            targets = listOf(BuildTarget.Android),
            android =
                AndroidConfig(
                    applicationId = "com.example.demo",
                    minSdk = 26,
                    compileSdk = 36,
                    compileSdkMinor = 0,
                    targetSdk = 36,
                    versionCode = 1,
                    versionName = "1.0.0",
                    label = "Demo",
                    theme = "@android:style/Theme.DeviceDefault.NoActionBar",
                    icon = "@mipmap/ic_launcher",
                    roundIcon = "@mipmap/ic_launcher_round",
                    permissions = listOf("android.permission.INTERNET"),
                    proguardFiles = listOf("proguard-rules.pro"),
                    signing =
                        AndroidSigningConfig(
                            storeFile = "release.jks",
                            keyAlias = "release",
                            storePasswordEnv = "STORE_PASS",
                            keyPasswordEnv = "KEY_PASS",
                        ),
                ),
            routes =
                RoutesConfig(
                    enabled = true,
                    dir = "src/main/routes",
                    packageName = "com.example.demo.routes",
                ),
            symbols = SymbolsConfig(subsetFonts = true, keep = listOf("rounded:home")),
            repositories = listOf(RepositorySpec.MAVEN_CENTRAL),
            dependencies =
                mapOf(
                    "build.crow:crow-ui" to
                        DependencySpec.Bom(excludes = listOf("org.jetbrains:annotations")),
                    "org.example:http" to
                        DependencySpec.Version("1.2.3", excludes = listOf("org.example:unused")),
                    "shared-lib" to DependencySpec.LocalPath("../shared"),
                ),
            testDependencies = mapOf("build.crow:crow-ui-test" to DependencySpec.Bom()),
            overrides = mapOf("org.example:http" to "1.2.4"),
            sourceRoots =
                SourceRootsConfig(
                    main = listOf("src/main/kotlin"),
                    test = listOf("src/test/kotlin"),
                ),
        )

    @Test
    fun validatorAndCrowManifestSchemaAgreeAtEveryRuleBoundary() {
        val base = baseValidManifest()

        data class Case(val label: String, val expectValid: Boolean, val manifest: CrowManifest)

        val cases =
            listOf(
                // Baseline valid
                Case("baseline valid", true, base),

                // $schema (nullable, nonBlank)
                Case("schemaRef null valid", true, base.copy(schemaRef = null)),
                Case("schemaRef blank invalid", false, base.copy(schemaRef = "   ")),

                // schemaVersion (1..1)
                Case("schemaVersion=1 valid", true, base.copy(schemaVersion = 1)),
                Case("schemaVersion=0 invalid", false, base.copy(schemaVersion = 0)),
                Case("schemaVersion=2 invalid", false, base.copy(schemaVersion = 2)),

                // name (nonBlank + NAME_REGEX)
                Case("name single letter valid", true, base.copy(app = base.app.copy(name = "A"))),
                Case("name blank invalid", false, base.copy(app = base.app.copy(name = ""))),
                Case(
                    "name starts with digit invalid",
                    false,
                    base.copy(app = base.app.copy(name = "1app")),
                ),

                // version (nonBlank)
                Case(
                    "version non-blank valid",
                    true,
                    base.copy(app = base.app.copy(version = "0.0.1")),
                ),
                Case("version blank invalid", false, base.copy(app = base.app.copy(version = " "))),

                // package (nonBlank + PACKAGE_REGEX)
                Case(
                    "package two segments valid",
                    true,
                    base.copy(app = base.app.copy(packageName = "a.b")),
                ),
                Case(
                    "package blank invalid",
                    false,
                    base.copy(app = base.app.copy(packageName = "")),
                ),
                Case(
                    "package uppercase invalid",
                    false,
                    base.copy(app = base.app.copy(packageName = "com.Example")),
                ),
                Case(
                    "package single segment invalid",
                    false,
                    base.copy(app = base.app.copy(packageName = "single")),
                ),

                // crow / kotlin / jvmTarget (11..25)
                Case("crow blank invalid", false, base.copy(crow = base.crow.copy(version = ""))),
                Case(
                    "kotlin blank invalid",
                    false,
                    base.copy(crow = base.crow.copy(kotlinVersion = " ")),
                ),
                Case("jvmTarget=11 valid", true, base.copy(crow = base.crow.copy(jvmTarget = 11))),
                Case("jvmTarget=25 valid", true, base.copy(crow = base.crow.copy(jvmTarget = 25))),
                Case(
                    "jvmTarget=10 invalid",
                    false,
                    base.copy(crow = base.crow.copy(jvmTarget = 10)),
                ),
                Case(
                    "jvmTarget=26 invalid",
                    false,
                    base.copy(crow = base.crow.copy(jvmTarget = 26)),
                ),

                // targets (nonEmpty + unique)
                Case("targets empty invalid", false, base.copy(targets = emptyList())),
                Case(
                    "targets duplicate invalid",
                    false,
                    base.copy(targets = listOf(BuildTarget.Android, BuildTarget.Android)),
                ),

                // android.minSdk (21..40)
                Case("minSdk=21 valid", true, base.copy(android = base.android.copy(minSdk = 21))),
                Case(
                    "minSdk=20 invalid",
                    false,
                    base.copy(android = base.android.copy(minSdk = 20)),
                ),
                Case(
                    "minSdk=40 valid when compile/target=40",
                    true,
                    base.copy(
                        android = base.android.copy(minSdk = 40, compileSdk = 40, targetSdk = 40)
                    ),
                ),
                Case(
                    "minSdk=41 invalid",
                    false,
                    base.copy(android = base.android.copy(minSdk = 41)),
                ),

                // android.compileSdk (26..40) + compileSdk >= minSdk
                Case(
                    "compileSdk=26 valid",
                    true,
                    base.copy(android = base.android.copy(minSdk = 26, compileSdk = 26)),
                ),
                Case(
                    "compileSdk=25 invalid",
                    false,
                    base.copy(android = base.android.copy(minSdk = 21, compileSdk = 25)),
                ),
                Case(
                    "compileSdk=40 valid",
                    true,
                    base.copy(android = base.android.copy(compileSdk = 40)),
                ),
                Case(
                    "compileSdk=41 invalid",
                    false,
                    base.copy(android = base.android.copy(compileSdk = 41)),
                ),
                Case(
                    "compileSdk < minSdk invalid",
                    false,
                    base.copy(
                        android = base.android.copy(minSdk = 34, compileSdk = 33, targetSdk = 34)
                    ),
                ),

                // android.compileSdkMinor (>= 0)
                Case(
                    "compileSdkMinor=0 valid",
                    true,
                    base.copy(android = base.android.copy(compileSdk = 37, compileSdkMinor = 0)),
                ),
                Case(
                    "compileSdkMinor=2 valid",
                    true,
                    base.copy(android = base.android.copy(compileSdk = 37, compileSdkMinor = 2)),
                ),
                Case(
                    "compileSdkMinor=-1 invalid",
                    false,
                    base.copy(android = base.android.copy(compileSdk = 37, compileSdkMinor = -1)),
                ),

                // android.targetSdk (26..40) + targetSdk >= minSdk
                Case(
                    "targetSdk=26 valid",
                    true,
                    base.copy(android = base.android.copy(minSdk = 26, targetSdk = 26)),
                ),
                Case(
                    "targetSdk=25 invalid",
                    false,
                    base.copy(android = base.android.copy(minSdk = 21, targetSdk = 25)),
                ),
                Case(
                    "targetSdk=40 valid",
                    true,
                    base.copy(android = base.android.copy(targetSdk = 40)),
                ),
                Case(
                    "targetSdk=41 invalid",
                    false,
                    base.copy(android = base.android.copy(targetSdk = 41)),
                ),
                Case(
                    "targetSdk < minSdk invalid",
                    false,
                    base.copy(android = base.android.copy(minSdk = 34, targetSdk = 28)),
                ),

                // android.versionCode (> 0)
                Case(
                    "versionCode=1 valid",
                    true,
                    base.copy(android = base.android.copy(versionCode = 1)),
                ),
                Case(
                    "versionCode=0 invalid",
                    false,
                    base.copy(android = base.android.copy(versionCode = 0)),
                ),

                // android string/list/signing rules
                Case(
                    "label null valid",
                    true,
                    base.copy(android = base.android.copy(label = null)),
                ),
                Case(
                    "label blank invalid",
                    false,
                    base.copy(android = base.android.copy(label = "")),
                ),
                Case(
                    "theme blank invalid",
                    false,
                    base.copy(android = base.android.copy(theme = "")),
                ),
                Case(
                    "backgroundDark null valid",
                    true,
                    base.copy(android = base.android.copy(backgroundDark = null)),
                ),
                Case(
                    "backgroundDark valid hex",
                    true,
                    base.copy(android = base.android.copy(backgroundDark = "#09090B")),
                ),
                Case(
                    "backgroundDark valid argb",
                    true,
                    base.copy(android = base.android.copy(backgroundDark = "#FF09090B")),
                ),
                Case(
                    "backgroundDark bad hex invalid",
                    false,
                    base.copy(android = base.android.copy(backgroundDark = "#090")),
                ),
                Case(
                    "splash with Crow.Theme valid",
                    true,
                    base.copy(
                        android =
                            base.android.copy(
                                theme = CrowThemeResources.THEME,
                                splash =
                                    AndroidSplashConfig(
                                        icon = "@drawable/splash_icon",
                                        iconBackground = "#1F1F23",
                                    ),
                            )
                    ),
                ),
                Case(
                    "splash with mipmap icon valid",
                    true,
                    base.copy(
                        android =
                            base.android.copy(
                                theme = CrowThemeResources.THEME,
                                splash = AndroidSplashConfig(icon = "@mipmap/ic_launcher"),
                            )
                    ),
                ),
                Case(
                    "splash empty with Crow.Theme valid",
                    true,
                    base.copy(
                        android =
                            base.android.copy(
                                theme = CrowThemeResources.THEME,
                                splash = AndroidSplashConfig(),
                            )
                    ),
                ),
                Case(
                    "splash bad icon ref invalid",
                    false,
                    base.copy(
                        android =
                            base.android.copy(
                                theme = CrowThemeResources.THEME,
                                splash = AndroidSplashConfig(icon = "res/drawable/icon.png"),
                            )
                    ),
                ),
                Case(
                    "splash bad iconBackground invalid",
                    false,
                    base.copy(
                        android =
                            base.android.copy(
                                theme = CrowThemeResources.THEME,
                                splash = AndroidSplashConfig(iconBackground = "blue"),
                            )
                    ),
                ),
                Case(
                    "splash with custom theme forbidden",
                    false,
                    base.copy(
                        android =
                            base.android.copy(
                                splash = AndroidSplashConfig(icon = "@mipmap/ic_launcher")
                            )
                    ),
                ),
                Case("icon null valid", true, base.copy(android = base.android.copy(icon = null))),
                Case(
                    "icon blank invalid",
                    false,
                    base.copy(android = base.android.copy(icon = " ")),
                ),
                Case(
                    "roundIcon null valid",
                    true,
                    base.copy(android = base.android.copy(roundIcon = null)),
                ),
                Case(
                    "roundIcon blank invalid",
                    false,
                    base.copy(android = base.android.copy(roundIcon = "")),
                ),
                Case(
                    "permissions blank entry invalid",
                    false,
                    base.copy(
                        android =
                            base.android.copy(
                                permissions = listOf("android.permission.INTERNET", " ")
                            )
                    ),
                ),
                Case(
                    "proguardFiles blank entry invalid",
                    false,
                    base.copy(android = base.android.copy(proguardFiles = listOf(""))),
                ),
                Case(
                    "signing null valid",
                    true,
                    base.copy(android = base.android.copy(signing = null)),
                ),
                Case(
                    "signing storeFile blank invalid",
                    false,
                    base.copy(
                        android =
                            base.android.copy(signing = base.android.signing!!.copy(storeFile = ""))
                    ),
                ),
                Case(
                    "signing keyAlias blank invalid",
                    false,
                    base.copy(
                        android =
                            base.android.copy(signing = base.android.signing!!.copy(keyAlias = " "))
                    ),
                ),
                Case(
                    "signing storePasswordEnv blank invalid",
                    false,
                    base.copy(
                        android =
                            base.android.copy(
                                signing = base.android.signing!!.copy(storePasswordEnv = "")
                            )
                    ),
                ),
                Case(
                    "signing keyPasswordEnv blank invalid",
                    false,
                    base.copy(
                        android =
                            base.android.copy(
                                signing = base.android.signing!!.copy(keyPasswordEnv = "")
                            )
                    ),
                ),

                // routes
                Case(
                    "routes nulls valid",
                    true,
                    base.copy(
                        routes = RoutesConfig(enabled = false, dir = null, packageName = null)
                    ),
                ),
                Case(
                    "routes dir blank invalid",
                    false,
                    base.copy(routes = base.routes.copy(dir = "")),
                ),
                Case(
                    "routes package bad regex invalid",
                    false,
                    base.copy(routes = base.routes.copy(packageName = "Bad.Pkg")),
                ),

                // symbols
                Case(
                    "symbols keep blank entry invalid",
                    false,
                    base.copy(symbols = base.symbols.copy(keep = listOf(""))),
                ),

                // repositories
                Case("repositories empty invalid", false, base.copy(repositories = emptyList())),
                Case(
                    "repository name blank invalid",
                    false,
                    base.copy(repositories = listOf(RepositorySpec("", "https://example.com"))),
                ),
                Case(
                    "repository url blank invalid",
                    false,
                    base.copy(repositories = listOf(RepositorySpec("custom", " "))),
                ),

                // dependencies & testDependencies
                Case(
                    "dependency key invalid regex",
                    false,
                    base.copy(dependencies = mapOf("bad key!" to DependencySpec.Bom())),
                ),
                Case(
                    "dependency key blank invalid",
                    false,
                    base.copy(dependencies = mapOf("" to DependencySpec.Bom())),
                ),
                Case(
                    "dependency bom exclude blank invalid",
                    false,
                    base.copy(
                        dependencies = mapOf("build.crow:crow-ui" to DependencySpec.Bom(listOf("")))
                    ),
                ),
                Case(
                    "dependency version blank invalid",
                    false,
                    base.copy(dependencies = mapOf("org.example:a" to DependencySpec.Version(""))),
                ),
                Case(
                    "dependency version exclude blank invalid",
                    false,
                    base.copy(
                        dependencies =
                            mapOf("org.example:a" to DependencySpec.Version("1.0", listOf(" ")))
                    ),
                ),
                Case(
                    "dependency localPath blank invalid",
                    false,
                    base.copy(dependencies = mapOf("shared" to DependencySpec.LocalPath(""))),
                ),
                // android.backup: each rule, duplicates within a list, a rule in both lists
                Case(
                    "backup rules valid",
                    true,
                    base.copy(
                        android =
                            base.android.copy(
                                backup =
                                    AndroidBackupConfig(
                                        listOf("database:cache.db"),
                                        listOf("file:media/"),
                                    )
                            )
                    ),
                ),
                Case(
                    "backup empty valid",
                    true,
                    base.copy(android = base.android.copy(backup = AndroidBackupConfig())),
                ),
                Case(
                    "backup no domain invalid",
                    false,
                    base.copy(
                        android =
                            base.android.copy(
                                backup = AndroidBackupConfig(exclude = listOf("media/"))
                            )
                    ),
                ),
                Case(
                    "backup unknown domain invalid",
                    false,
                    base.copy(
                        android =
                            base.android.copy(
                                backup = AndroidBackupConfig(exclude = listOf("files:media/"))
                            )
                    ),
                ),
                Case(
                    "backup climbing path invalid",
                    false,
                    base.copy(
                        android =
                            base.android.copy(
                                backup = AndroidBackupConfig(excludeFromCloud = listOf("file:../x"))
                            )
                    ),
                ),
                Case(
                    "backup duplicate invalid",
                    false,
                    base.copy(
                        android =
                            base.android.copy(
                                backup = AndroidBackupConfig(exclude = listOf("file:a", "file:a"))
                            )
                    ),
                ),
                Case(
                    "backup in both lists invalid",
                    false,
                    base.copy(
                        android =
                            base.android.copy(
                                backup = AndroidBackupConfig(listOf("file:a"), listOf("file:a"))
                            )
                    ),
                ),
                Case(
                    "backup several issues in order",
                    false,
                    base.copy(
                        android =
                            base.android.copy(
                                backup =
                                    AndroidBackupConfig(
                                        listOf("x", "file:a", "file:a"),
                                        listOf("file:/abs", "file:a"),
                                    )
                            )
                    ),
                ),

                // android.shortcuts
                Case(
                    "shortcuts valid",
                    true,
                    base.copy(
                        android =
                            base.android.copy(
                                shortcuts =
                                    listOf(
                                        AndroidShortcutConfig(
                                            id = "new_chat",
                                            shortLabel = "New chat",
                                            longLabel = "Start a new chat",
                                            disabledMessage = "Unavailable",
                                            icon = "@drawable/ic_new_chat",
                                            route = "/chat/new?draft=1",
                                            categories = listOf("android.shortcut.conversation"),
                                        ),
                                        AndroidShortcutConfig(
                                            id = "search",
                                            shortLabel = "@string/shortcut_search",
                                            icon = "@mipmap/ic_search",
                                            enabled = false,
                                            route = "raven://agent/primary",
                                        ),
                                    ),
                            )
                    ),
                ),
                Case(
                    "shortcut id blank invalid",
                    false,
                    base.copy(
                        android =
                            base.android.copy(
                                shortcuts =
                                    listOf(
                                        AndroidShortcutConfig(
                                            id = "",
                                            shortLabel = "Hi",
                                            route = "/hi",
                                        )
                                    )
                            )
                    ),
                ),
                Case(
                    "shortcut id bad regex invalid",
                    false,
                    base.copy(
                        android =
                            base.android.copy(
                                shortcuts =
                                    listOf(
                                        AndroidShortcutConfig(
                                            id = "1bad",
                                            shortLabel = "Hi",
                                            route = "/hi",
                                        )
                                    )
                            )
                    ),
                ),
                Case(
                    "shortcut duplicate id invalid",
                    false,
                    base.copy(
                        android =
                            base.android.copy(
                                shortcuts =
                                    listOf(
                                        AndroidShortcutConfig(
                                            id = "dup",
                                            shortLabel = "One",
                                            route = "/one",
                                        ),
                                        AndroidShortcutConfig(
                                            id = "dup",
                                            shortLabel = "Two",
                                            route = "/two",
                                        ),
                                    )
                            )
                    ),
                ),
                Case(
                    "shortcut sanitized id collision via hyphen invalid",
                    false,
                    base.copy(
                        android =
                            base.android.copy(
                                shortcuts =
                                    listOf(
                                        AndroidShortcutConfig(
                                            id = "new_chat",
                                            shortLabel = "One",
                                            route = "/one",
                                        ),
                                        AndroidShortcutConfig(
                                            id = "new-chat",
                                            shortLabel = "Two",
                                            route = "/two",
                                        ),
                                    )
                            )
                    ),
                ),
                Case(
                    "shortcut sanitized id collision via dot and case invalid",
                    false,
                    base.copy(
                        android =
                            base.android.copy(
                                shortcuts =
                                    listOf(
                                        AndroidShortcutConfig(
                                            id = "New.Chat",
                                            shortLabel = "One",
                                            route = "/one",
                                        ),
                                        AndroidShortcutConfig(
                                            id = "new_chat",
                                            shortLabel = "Two",
                                            route = "/two",
                                        ),
                                    )
                            )
                    ),
                ),
                Case(
                    "shortcut shortLabel blank invalid",
                    false,
                    base.copy(
                        android =
                            base.android.copy(
                                shortcuts =
                                    listOf(
                                        AndroidShortcutConfig(
                                            id = "a",
                                            shortLabel = "  ",
                                            route = "/a",
                                        )
                                    )
                            )
                    ),
                ),
                Case(
                    "shortcut shortLabel bad @ref invalid",
                    false,
                    base.copy(
                        android =
                            base.android.copy(
                                shortcuts =
                                    listOf(
                                        AndroidShortcutConfig(
                                            id = "a",
                                            shortLabel = "@drawable/not_a_string",
                                            route = "/a",
                                        )
                                    )
                            )
                    ),
                ),
                Case(
                    "shortcut longLabel bad @ref invalid",
                    false,
                    base.copy(
                        android =
                            base.android.copy(
                                shortcuts =
                                    listOf(
                                        AndroidShortcutConfig(
                                            id = "a",
                                            shortLabel = "A",
                                            longLabel = "@bad",
                                            route = "/a",
                                        )
                                    )
                            )
                    ),
                ),
                Case(
                    "shortcut disabledMessage blank invalid",
                    false,
                    base.copy(
                        android =
                            base.android.copy(
                                shortcuts =
                                    listOf(
                                        AndroidShortcutConfig(
                                            id = "a",
                                            shortLabel = "A",
                                            disabledMessage = " ",
                                            route = "/a",
                                        )
                                    )
                            )
                    ),
                ),
                Case(
                    "shortcut icon bad ref invalid",
                    false,
                    base.copy(
                        android =
                            base.android.copy(
                                shortcuts =
                                    listOf(
                                        AndroidShortcutConfig(
                                            id = "a",
                                            shortLabel = "A",
                                            icon = "res/a.png",
                                            route = "/a",
                                        )
                                    )
                            )
                    ),
                ),
                Case(
                    "shortcut route invalid",
                    false,
                    base.copy(
                        android =
                            base.android.copy(
                                shortcuts =
                                    listOf(
                                        AndroidShortcutConfig(
                                            id = "a",
                                            shortLabel = "A",
                                            route = "no/leading/slash",
                                        )
                                    )
                            )
                    ),
                ),
                Case(
                    "shortcut category blank invalid",
                    false,
                    base.copy(
                        android =
                            base.android.copy(
                                shortcuts =
                                    listOf(
                                        AndroidShortcutConfig(
                                            id = "a",
                                            shortLabel = "A",
                                            route = "/a",
                                            categories = listOf(""),
                                        )
                                    )
                            )
                    ),
                ),
                Case(
                    "shortcuts more than 10 invalid",
                    false,
                    base.copy(
                        android =
                            base.android.copy(
                                shortcuts =
                                    (1..11).map { i ->
                                        AndroidShortcutConfig(
                                            id = "s$i",
                                            shortLabel = "S$i",
                                            route = "/s$i",
                                        )
                                    }
                            )
                    ),
                ),

                // android.system: exactAlarms + foreground types + specialUseReason iff specialUse
                Case(
                    "system default valid",
                    true,
                    base.copy(android = base.android.copy(system = AndroidSystemConfig())),
                ),
                Case(
                    "system exactAlarms valid",
                    true,
                    base.copy(
                        android =
                            base.android.copy(system = AndroidSystemConfig(exactAlarms = true))
                    ),
                ),
                Case(
                    "system notificationListener valid",
                    true,
                    base.copy(
                        android =
                            base.android.copy(
                                system = AndroidSystemConfig(notificationListener = true)
                            )
                    ),
                ),
                Case(
                    "system assistant valid",
                    true,
                    base.copy(
                        android =
                            base.android.copy(system = AndroidSystemConfig(assistant = true))
                    ),
                ),
                Case(
                    "system foreground dataSync+mediaProcessing valid",
                    true,
                    base.copy(
                        android =
                            base.android.copy(
                                system =
                                    AndroidSystemConfig(
                                        foreground =
                                            AndroidSystemForegroundConfig(
                                                types = listOf("dataSync", "mediaProcessing")
                                            )
                                    )
                            )
                    ),
                ),
                Case(
                    "system foreground specialUse with reason valid",
                    true,
                    base.copy(
                        android =
                            base.android.copy(
                                system =
                                    AndroidSystemConfig(
                                        foreground =
                                            AndroidSystemForegroundConfig(
                                                types = listOf("dataSync", "specialUse"),
                                                specialUseReason = "Runs user agent",
                                            )
                                    )
                            )
                    ),
                ),
                Case(
                    "system foreground empty types invalid",
                    false,
                    base.copy(
                        android =
                            base.android.copy(
                                system =
                                    AndroidSystemConfig(
                                        foreground =
                                            AndroidSystemForegroundConfig(types = emptyList())
                                    )
                            )
                    ),
                ),
                Case(
                    "system foreground unsupported type invalid",
                    false,
                    base.copy(
                        android =
                            base.android.copy(
                                system =
                                    AndroidSystemConfig(
                                        foreground =
                                            AndroidSystemForegroundConfig(
                                                types = listOf("shortService")
                                            )
                                    )
                            )
                    ),
                ),
                Case(
                    "system foreground duplicate type invalid",
                    false,
                    base.copy(
                        android =
                            base.android.copy(
                                system =
                                    AndroidSystemConfig(
                                        foreground =
                                            AndroidSystemForegroundConfig(
                                                types = listOf("dataSync", "dataSync")
                                            )
                                    )
                            )
                    ),
                ),
                Case(
                    "system foreground specialUse missing reason invalid",
                    false,
                    base.copy(
                        android =
                            base.android.copy(
                                system =
                                    AndroidSystemConfig(
                                        foreground =
                                            AndroidSystemForegroundConfig(
                                                types = listOf("specialUse")
                                            )
                                    )
                            )
                    ),
                ),
                Case(
                    "system foreground specialUse blank reason invalid",
                    false,
                    base.copy(
                        android =
                            base.android.copy(
                                system =
                                    AndroidSystemConfig(
                                        foreground =
                                            AndroidSystemForegroundConfig(
                                                types = listOf("specialUse"),
                                                specialUseReason = "   ",
                                            )
                                    )
                            )
                    ),
                ),
                Case(
                    "system foreground reason without specialUse invalid",
                    false,
                    base.copy(
                        android =
                            base.android.copy(
                                system =
                                    AndroidSystemConfig(
                                        foreground =
                                            AndroidSystemForegroundConfig(
                                                types = listOf("dataSync"),
                                                specialUseReason = "Not needed",
                                            )
                                    )
                            )
                    ),
                ),
                Case(
                    "testDependencies invalid key",
                    false,
                    base.copy(testDependencies = mapOf("not valid" to DependencySpec.Bom())),
                ),

                // overrides
                Case(
                    "overrides blank value invalid",
                    false,
                    base.copy(overrides = mapOf("org.example:http" to "")),
                ),

                // sourceRoots
                Case(
                    "sourceRoots main blank entry invalid",
                    false,
                    base.copy(sourceRoots = SourceRootsConfig(main = listOf(""))),
                ),
                Case(
                    "sourceRoots test blank entry invalid",
                    false,
                    base.copy(sourceRoots = SourceRootsConfig(test = listOf(" "))),
                ),
            )

        for (case in cases) {
            val validatorIssues = ManifestValidator.validate(case.manifest)
            val schemaRes = CrowManifestSchema.validate(case.manifest)
            val schemaIssues = schemaRes.issuesOrEmpty

            assertEquals(
                case.expectValid,
                validatorIssues.isEmpty(),
                "ManifestValidator mismatch on '${case.label}': $validatorIssues",
            )
            assertEquals(
                case.expectValid,
                schemaRes.isSuccess,
                "CrowManifestSchema mismatch on '${case.label}': $schemaIssues",
            )

            // Require identical (pathString, code, message) triples between both validators.
            val validatorTriples = validatorIssues.map {
                Triple(it.pathString, it.code, it.message)
            }
            val schemaTriples = schemaIssues.map { Triple(it.pathString, it.code, it.message) }
            assertEquals(
                schemaTriples,
                validatorTriples,
                "Validator and CrowManifestSchema disagreed on '${case.label}'",
            )
        }
    }

    @Test
    fun exportsDraft202012JsonSchemaWithWireFormatShorthands() {
        val jsonSchema = CrowManifestSchema.exportJsonSchema()
        assertTrue("https://json-schema.org/draft/2020-12/schema" in jsonSchema, jsonSchema)
        assertTrue("\"\$schema\"" in jsonSchema, jsonSchema)
        assertTrue("\"additionalProperties\"" in jsonSchema, jsonSchema)

        val schemaObj = JsoncParser.parseObject(jsonSchema, "crow.schema.json")
        val props = schemaObj.entries["properties"] as ConfigNode.ObjectNode

        val depsSchema = props.entries["dependencies"] as ConfigNode.ObjectNode
        val depValueSchema = depsSchema.entries["additionalProperties"] as ConfigNode.ObjectNode
        val depOneOf =
            (depValueSchema.entries["oneOf"] as ConfigNode.ArrayNode).elements.map {
                it as ConfigNode.ObjectNode
            }
        assertTrue(
            depOneOf.any { (it.entries["type"] as? ConfigNode.StringNode)?.value == "string" }
        )
        assertTrue(
            depOneOf.any {
                (it.entries["required"] as? ConfigNode.ArrayNode)?.elements?.any { e ->
                    (e as? ConfigNode.StringNode)?.value == "path"
                } == true
            }
        )

        val routesSchema = props.entries["routes"] as ConfigNode.ObjectNode
        val routesOneOf =
            (routesSchema.entries["oneOf"] as ConfigNode.ArrayNode).elements.map {
                it as ConfigNode.ObjectNode
            }
        assertTrue(
            routesOneOf.any { (it.entries["type"] as? ConfigNode.StringNode)?.value == "boolean" }
        )
        assertTrue(
            routesOneOf.any { (it.entries["type"] as? ConfigNode.StringNode)?.value == "object" }
        )

        val reposSchema = props.entries["repositories"] as ConfigNode.ObjectNode
        val reposOneOf =
            (reposSchema.entries["oneOf"] as ConfigNode.ArrayNode).elements.map {
                it as ConfigNode.ObjectNode
            }
        val repoArr = reposOneOf.first {
            (it.entries["type"] as? ConfigNode.StringNode)?.value == "array"
        }
        val repoItemsOneOf =
            ((repoArr.entries["items"] as ConfigNode.ObjectNode).entries["oneOf"]
                    as ConfigNode.ArrayNode)
                .elements
                .map { it as ConfigNode.ObjectNode }
        assertTrue(
            repoItemsOneOf.any { (it.entries["type"] as? ConfigNode.StringNode)?.value == "string" }
        )
        assertTrue(
            repoItemsOneOf.any { (it.entries["type"] as? ConfigNode.StringNode)?.value == "object" }
        )

        assertTrue("sourceRoots" in props.entries)
        val androidProps =
            (props.entries["android"] as ConfigNode.ObjectNode).entries["properties"]
                as ConfigNode.ObjectNode
        assertTrue("media" in androidProps.entries)
        assertTrue("signing" in androidProps.entries)
        assertTrue("icon" in androidProps.entries)
        assertTrue("proguardFiles" in androidProps.entries)
        assertTrue(
            "compileSdkMinor" !in androidProps.entries,
            "compileSdkMinor should not be exported as a separate wire key",
        )
        val compileSdkOneOf =
            ((androidProps.entries["compileSdk"] as ConfigNode.ObjectNode).entries["oneOf"]
                    as ConfigNode.ArrayNode)
                .elements
                .map { it as ConfigNode.ObjectNode }
        assertTrue(
            compileSdkOneOf.any {
                (it.entries["type"] as? ConfigNode.StringNode)?.value == "integer"
            }
        )
        assertTrue(
            compileSdkOneOf.any {
                (it.entries["type"] as? ConfigNode.StringNode)?.value == "string"
            }
        )
    }

    @Test
    fun exportedJsonSchemaRejectsUnknownKeysAndMatchesManifestLoaderAllowedKeys() {
        val schemaObj =
            JsoncParser.parseObject(CrowManifestSchema.exportJsonSchema(), "crow.schema.json")
        val rootProps = schemaObj.entries["properties"] as ConfigNode.ObjectNode

        fun objProps(obj: ConfigNode.ObjectNode): Set<String> =
            (obj.entries["properties"] as ConfigNode.ObjectNode).entries.keys

        fun assertClosedObject(
            label: String,
            obj: ConfigNode.ObjectNode,
            expectedKeys: Set<String>,
        ) {
            assertEquals(
                false,
                (obj.entries["additionalProperties"] as? ConfigNode.BoolNode)?.value,
                "Exported schema object '$label' must set additionalProperties=false",
            )
            assertEquals(
                expectedKeys,
                objProps(obj),
                "Exported schema properties for '$label' drifted from ManifestLoader.allowedKeysByObject",
            )
        }

        val crowObj =
            ((rootProps.entries["crow"] as ConfigNode.ObjectNode).entries["oneOf"]
                    as ConfigNode.ArrayNode)
                .elements
                .map { it as ConfigNode.ObjectNode }
                .first { (it.entries["type"] as? ConfigNode.StringNode)?.value == "object" }
        val androidObj = rootProps.entries["android"] as ConfigNode.ObjectNode
        val androidProps = androidObj.entries["properties"] as ConfigNode.ObjectNode
        val androidSplashObj =
            ((androidProps.entries["splash"] as ConfigNode.ObjectNode).entries["anyOf"]
                    as ConfigNode.ArrayNode)
                .elements
                .map { it as ConfigNode.ObjectNode }
                .first { (it.entries["type"] as? ConfigNode.StringNode)?.value == "object" }
        val androidMediaObj = androidProps.entries["media"] as ConfigNode.ObjectNode
        val androidSystemObj = androidProps.entries["system"] as ConfigNode.ObjectNode
        val androidSystemProps = androidSystemObj.entries["properties"] as ConfigNode.ObjectNode
        val androidSystemForegroundObj =
            ((androidSystemProps.entries["foreground"] as ConfigNode.ObjectNode).entries["anyOf"]
                    as ConfigNode.ArrayNode)
                .elements
                .map { it as ConfigNode.ObjectNode }
                .first { (it.entries["type"] as? ConfigNode.StringNode)?.value == "object" }
        val androidBackupObj =
            ((androidProps.entries["backup"] as ConfigNode.ObjectNode).entries["anyOf"]
                    as ConfigNode.ArrayNode)
                .elements
                .map { it as ConfigNode.ObjectNode }
                .first { (it.entries["type"] as? ConfigNode.StringNode)?.value == "object" }
        val androidShortcutObj =
            (androidProps.entries["shortcuts"] as ConfigNode.ObjectNode).entries["items"]
                as ConfigNode.ObjectNode
        val androidSharesObj =
            ((androidProps.entries["shares"] as ConfigNode.ObjectNode).entries["anyOf"]
                    as ConfigNode.ArrayNode)
                .elements
                .map { it as ConfigNode.ObjectNode }
                .first { (it.entries["type"] as? ConfigNode.StringNode)?.value == "object" }
        val androidSigningObj =
            ((androidProps.entries["signing"] as ConfigNode.ObjectNode).entries["anyOf"]
                    as ConfigNode.ArrayNode)
                .elements
                .map { it as ConfigNode.ObjectNode }
                .first { (it.entries["type"] as? ConfigNode.StringNode)?.value == "object" }
        val routesObj =
            ((rootProps.entries["routes"] as ConfigNode.ObjectNode).entries["oneOf"]
                    as ConfigNode.ArrayNode)
                .elements
                .map { it as ConfigNode.ObjectNode }
                .first { (it.entries["type"] as? ConfigNode.StringNode)?.value == "object" }
        val symbolsObj = rootProps.entries["symbols"] as ConfigNode.ObjectNode
        val sourceRootsObj = rootProps.entries["sourceRoots"] as ConfigNode.ObjectNode
        val appObj = rootProps.entries["app"] as ConfigNode.ObjectNode

        val reposOneOf =
            ((rootProps.entries["repositories"] as ConfigNode.ObjectNode).entries["oneOf"]
                    as ConfigNode.ArrayNode)
                .elements
                .map { it as ConfigNode.ObjectNode }
        val repoArr = reposOneOf.first {
            (it.entries["type"] as? ConfigNode.StringNode)?.value == "array"
        }
        val repoItemObj =
            ((repoArr.entries["items"] as ConfigNode.ObjectNode).entries["oneOf"]
                    as ConfigNode.ArrayNode)
                .elements
                .map { it as ConfigNode.ObjectNode }
                .first { (it.entries["type"] as? ConfigNode.StringNode)?.value == "object" }
        val repoMapObj = reposOneOf.first {
            (it.entries["type"] as? ConfigNode.StringNode)?.value == "object"
        }

        val depsMapObj = rootProps.entries["dependencies"] as ConfigNode.ObjectNode
        val testDepsMapObj = rootProps.entries["testDependencies"] as ConfigNode.ObjectNode
        val overridesMapObj = rootProps.entries["overrides"] as ConfigNode.ObjectNode
        val depValueBranches =
            ((depsMapObj.entries["additionalProperties"] as ConfigNode.ObjectNode).entries["oneOf"]
                    as ConfigNode.ArrayNode)
                .elements
                .map { it as ConfigNode.ObjectNode }
                .filter { (it.entries["type"] as? ConfigNode.StringNode)?.value == "object" }

        val allowed = ManifestLoader.allowedKeysByObject
        val checkedPaths = LinkedHashSet<String>()

        fun checkSingle(path: String, obj: ConfigNode.ObjectNode) {
            checkedPaths += path
            assertClosedObject(path.ifEmpty { "<root>" }, obj, allowed.getValue(path))
        }

        checkSingle("", schemaObj)
        checkSingle("app", appObj)
        checkSingle("crow", crowObj)
        checkSingle("android", androidObj)
        checkSingle("android.splash", androidSplashObj)
        checkSingle("android.media", androidMediaObj)
        checkSingle("android.system", androidSystemObj)
        checkSingle("android.system.foreground", androidSystemForegroundObj)
        checkSingle("android.backup", androidBackupObj)
        checkSingle("android.shortcuts[]", androidShortcutObj)
        checkSingle("android.shares", androidSharesObj)
        checkSingle("android.signing", androidSigningObj)
        checkSingle("routes", routesObj)
        checkSingle("symbols", symbolsObj)
        checkSingle("sourceRoots", sourceRootsObj)
        checkSingle("repositories[]", repoItemObj)

        val flavorsMapObj = rootProps.entries["flavors"] as ConfigNode.ObjectNode
        val flavorObj = flavorsMapObj.entries["additionalProperties"] as ConfigNode.ObjectNode
        val flavorProps = flavorObj.entries["properties"] as ConfigNode.ObjectNode
        val flavorAndroidObj =
            ((flavorProps.entries["android"] as ConfigNode.ObjectNode).entries["anyOf"]
                    as ConfigNode.ArrayNode)
                .elements
                .map { it as ConfigNode.ObjectNode }
                .first { (it.entries["type"] as? ConfigNode.StringNode)?.value == "object" }
        checkSingle("flavors.*", flavorObj)
        checkSingle("flavors.*.android", flavorAndroidObj)

        // Dependency object branches must each close additionalProperties=false, and their union of
        // keys
        // must equal ManifestLoader.allowedKeysByObject["dependencies.*"].
        checkedPaths += "dependencies.*"
        val unionDepObjKeys = LinkedHashSet<String>()
        for (branch in depValueBranches) {
            assertEquals(
                false,
                (branch.entries["additionalProperties"] as? ConfigNode.BoolNode)?.value,
            )
            unionDepObjKeys += objProps(branch)
        }
        assertEquals(allowed.getValue("dependencies.*"), unionDepObjKeys)

        // Ensure every single object key set declared in ManifestLoader was verified.
        assertEquals(
            allowed.keys,
            checkedPaths,
            "Every ManifestLoader object must be checked against exported JSON Schema",
        )

        // User-keyed maps must NOT set additionalProperties=false.
        val configMapObj = rootProps.entries["config"] as ConfigNode.ObjectNode
        for ((name, mapObj) in
            listOf(
                "dependencies" to depsMapObj,
                "testDependencies" to testDepsMapObj,
                "overrides" to overridesMapObj,
                "repositories(table)" to repoMapObj,
                "config" to configMapObj,
                "flavors" to flavorsMapObj,
            )) {
            assertTrue(
                mapObj.entries["additionalProperties"] is ConfigNode.ObjectNode,
                "User-keyed map '$name' must have an object schema for additionalProperties, not false",
            )
        }
    }

    @Test
    fun androidSdkToolsResolvesExactPlatformIncludingMinorVersion() {
        val sdkDir = Files.createTempDirectory("crow-sdk-platforms-").toFile()
        try {
            val jar36 =
                File(sdkDir, "platforms/android-36/android.jar").apply {
                    parentFile.mkdirs()
                    writeBytes(byteArrayOf(1))
                }
            val jar370 =
                File(sdkDir, "platforms/android-37.0/android.jar").apply {
                    parentFile.mkdirs()
                    writeBytes(byteArrayOf(2))
                }
            val jar372 =
                File(sdkDir, "platforms/android-37.2/android.jar").apply {
                    parentFile.mkdirs()
                    writeBytes(byteArrayOf(3))
                }
            val btDir = File(sdkDir, "build-tools/36.0.0").apply { mkdirs() }
            val tools =
                AndroidSdkTools(
                    sdkDir = sdkDir,
                    buildToolsVersion = "36.0.0",
                    buildToolsDir = btDir,
                    aapt2 = File(btDir, "aapt2"),
                    d8Jar = File(btDir, "lib/d8.jar"),
                    apksignerBin = null,
                    apksignerJar = null,
                    adb = null,
                )

            assertEquals(jar36.canonicalFile, tools.androidJar(36).canonicalFile)
            assertEquals(jar370.canonicalFile, tools.androidJar(37, 0).canonicalFile)
            assertEquals(jar372.canonicalFile, tools.androidJar(37, 2).canonicalFile)

            // Minor 5 must NOT fall back to 37.2 or 37.0!
            val ex = assertFailsWith<IllegalStateException> { tools.androidJar(37, 5) }
            assertTrue("android-37.5" in ex.message.orEmpty(), ex.message)
        } finally {
            sdkDir.deleteRecursively()
        }
    }

    @Test
    fun editorAddsDependenciesToJsoncAndToml() {
        val dir = Files.createTempDirectory("crow-edit-manifest-").toFile()
        try {
            val jsoncFile =
                File(dir, "crow.jsonc").apply {
                    writeText(
                        """
                        {
                          "name": "demo",
                          "package": "com.example.demo",
                          "dependencies": {
                            "build.crow:crow-ui": "bom",
                          },
                        }
                        """
                            .trimIndent()
                    )
                }
            val added1 =
                CrowManifestEditor.addDependency(jsoncFile, "crow-query", DependencySpec.Bom())
            assertEquals("build.crow:crow-query", added1)
            val m1 = ManifestLoader.loadFile(jsoncFile).manifest
            assertEquals(DependencySpec.Bom(), m1.dependencies["build.crow:crow-query"])

            val tomlFile =
                File(dir, "crow.toml").apply {
                    writeText(
                        "name = \"demo\"\npackage = \"com.example.demo\"\n\n[dependencies]\n\"build.crow:crow-ui\" = \"bom\"\n"
                    )
                }
            val added2 =
                CrowManifestEditor.addDependency(
                    tomlFile,
                    "org.example:http",
                    DependencySpec.Version("2.1.0"),
                )
            assertEquals("org.example:http", added2)
            val m2 = ManifestLoader.loadFile(tomlFile).manifest
            assertEquals(DependencySpec.Version("2.1.0"), m2.dependencies["org.example:http"])
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun androidSharesSchemaMatchesManifestValidatorErrors() {
        val valid =
            ManifestLoader.parseString(
                """
                {
                  "name": "demo",
                  "package": "com.example.demo",
                  "android": {
                    "shares": {
                      "mimeTypes": ["text/plain", "image/*"],
                      "multipleMimeTypes": ["image/*"],
                      "directShare": ["crow.shortcut.category.TEXT_SHARE_TARGET"]
                    }
                  }
                }
                """
                    .trimIndent(),
                ManifestFormat.Jsonc,
            )
        assertTrue(CrowManifestSchema.validate(valid) is ParseResult.Success)

        val badCases =
            listOf(
                """{ "mimeTypes": [] }""",
                """{ "mimeTypes": ["TEXT/PLAIN"] }""",
                """{ "mimeTypes": ["text/plain", "text/plain"] }""",
                """{ "mimeTypes": ["text/plain"], "multipleMimeTypes": ["*/png"] }""",
                """{ "mimeTypes": ["text/plain"], "directShare": ["9bad"] }""",
                """{ "mimeTypes": ["text/plain"], "directShare": ["a.b", "a.b"] }""",
            )
        for (sharesJson in badCases) {
            val ast =
                JsoncParser.parseObject(
                    """
                    {
                      "name": "demo",
                      "package": "com.example.demo",
                      "android": { "shares": $sharesJson }
                    }
                    """
                        .trimIndent(),
                    "crow.jsonc",
                )
            val decoded = ManifestLoader.decode(ast)
            val validatorErrors =
                ManifestValidator.validate(decoded, ast).filter {
                    it.severity == crow.codegen.manifest.ManifestIssueSeverity.ERROR
                }
            val schemaResult = CrowManifestSchema.validate(decoded)
            assertTrue(
                validatorErrors.isNotEmpty(),
                "Expected ManifestValidator error for $sharesJson",
            )
            assertTrue(
                schemaResult is ParseResult.Failure,
                "Expected CrowManifestSchema error for $sharesJson",
            )
            assertEquals(
                validatorErrors.map { it.pathString to it.code },
                schemaResult.issues.map { it.pathString to it.code },
                "Lockstep mismatch for $sharesJson",
            )
        }
    }
}
