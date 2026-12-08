package crow.build.headless

import crow.build.android.Aapt2Driver
import crow.build.android.AndroidSdkLocator
import crow.build.android.BuildCancellation
import crow.build.android.LibraryManifestInput
import crow.build.android.ManifestMerger
import crow.build.android.RClassEmitter
import crow.build.android.resourcePriorityOrder
import crow.build.resolve.CrowLock
import crow.build.resolve.ResolvedGraph
import crow.codegen.app.AppSource
import crow.codegen.app.CrowAppException
import crow.codegen.app.CrowAssistantResources
import crow.codegen.app.CrowBackupResources
import crow.codegen.app.CrowManifestOptions
import crow.codegen.app.CrowMediaManifestConfig
import crow.codegen.app.CrowSharesManifest
import crow.codegen.app.CrowShortcutsResources
import crow.codegen.app.CrowSystemManifestConfig
import crow.codegen.app.CrowThemeConfig
import crow.codegen.app.CrowThemeResources
import crow.codegen.app.buildSourceManifestOverlayModel
import crow.codegen.app.detectLauncherIcons
import crow.codegen.app.findCrowAppPlanOrNull
import crow.codegen.app.generateCrowAppManifest
import crow.codegen.app.parseSourceManifestApplicationAttributes
import crow.codegen.app.renderCrowManifest
import crow.codegen.manifest.CrowManifest
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Properties
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Compiled and linked Android resources, merged manifest, merged assets, `R.class` jar, and
 * Robolectric configuration directories produced by [TestResourcesBuilder] for headless execution.
 */
public data class TestResourcesBundle(
    public val mergedManifest: File,
    public val resourceApk: File,
    public val rClassesJar: File,
    public val mergedAssetsDir: File,
    /** Classpath directory containing `com/android/tools/test_config.properties`. */
    public val testConfigClasspathDir: File,
    /**
     * Fallback classpath directory containing `robolectric.properties` (`sdk=34`,
     * `graphicsMode=NATIVE`). Placed after `src/test/resources` on the worker classpath so a
     * project's own `robolectric.properties` always wins.
     */
    public val fallbackRobolectricConfigDir: File,
    /** `true` when all outputs were reused unchanged from the content-hash cache. */
    public val cacheHit: Boolean,
)

/**
 * Builds and content-hash caches the Android resource/manifest/asset bundle Robolectric needs
 * outside Gradle (`DX-TESTING-0.1.1.md §2.4`).
 *
 * Outputs live under `<projectDir>/.crow/build/headless/`:
 * - `res/AndroidManifest.xml` — merged app + library manifest
 * - `res/merged-assets/` — merged app + AAR `assets/` (including `crow-symbols` variable fonts)
 * - `res/test-resources.ap_` — `aapt2 link` binary resource APK including merged `assets/`
 * - `res/r-classes.jar` — ASM-synthesized `R.class` for app and library packages
 * - `config/com/android/tools/test_config.properties` — Robolectric `DefaultManifestFactory` config
 * - `fallback-config/robolectric.properties` — default `sdk=34` + `graphicsMode=NATIVE`
 */
public object TestResourcesBuilder {
    private const val CACHE_FORMAT_VERSION: String = "v1"

    /**
     * Builds (or reuses from content-hash cache) the headless Android test resource bundle for
     * [projectDir].
     */
    public fun build(
        projectDir: File,
        manifest: CrowManifest,
        resolved: ResolvedGraph,
        mainSources: List<File>,
        androidSdkDir: File? = null,
        cacheDir: File,
    ): TestResourcesBundle {
        BuildCancellation.checkCancelled()
        val canonicalDir = projectDir.canonicalFile
        val sdkTools =
            AndroidSdkLocator.locate(projectDir = canonicalDir, explicitSdkDir = androidSdkDir)
        val androidJar =
            sdkTools.androidJar(manifest.android.compileSdk, manifest.android.compileSdkMinor)

        val headlessRoot = File(canonicalDir, ".crow/build/headless").apply { mkdirs() }
        val resRoot = File(headlessRoot, "res").apply { mkdirs() }
        val testConfigRoot = File(headlessRoot, "config")
        val fallbackConfigRoot = File(headlessRoot, "fallback-config")

        val mergedManifestFile = File(resRoot, "AndroidManifest.xml")
        val resourceApkFile = File(resRoot, "test-resources.ap_")
        val rTxtFile = File(resRoot, "R.txt")
        val rClassesJar = File(resRoot, "r-classes.jar")
        val mergedAssetsDir = File(resRoot, "merged-assets")
        val testConfigPropsFile =
            File(testConfigRoot, "com/android/tools/test_config.properties")
        val fallbackRoboPropsFile = File(fallbackConfigRoot, "robolectric.properties")
        val fingerprintFile = File(resRoot, "fingerprint.sha256")

        val appId = manifest.resolvedApplicationId
        val appPackage = manifest.packageName.ifBlank { appId }
        val appResDir = resolveAndroidResDir(canonicalDir)
        val appAssetsDir = resolveAndroidAssetsDir(canonicalDir)
        val userManifestFile = resolveUserManifestFile(canonicalDir)
        val userManifestXml = userManifestFile?.readText()

        val generatedManifest =
            buildGeneratedManifestXml(
                canonicalDir = canonicalDir,
                manifest = manifest,
                mainSources = mainSources,
                appResDir = appResDir,
                userManifestXml = userManifestXml,
            )
        val generatedManifestXml = generatedManifest.xml
        val launcherActivityClass = generatedManifest.launcherActivityClass

        val aarsLowestFirst =
            resourcePriorityOrder(resolved.artifacts).mapNotNull { it.unpackedAar }
        val aarsHighestFirst = aarsLowestFirst.asReversed()

        val fingerprint =
            computeFingerprint(
                canonicalDir = canonicalDir,
                manifest = manifest,
                appId = appId,
                appPackage = appPackage,
                userManifestXml = userManifestXml,
                generatedManifestXml = generatedManifestXml,
                aarsLowestFirst = aarsLowestFirst,
                appResDir = appResDir,
                appAssetsDir = appAssetsDir,
                aapt2Bin = sdkTools.aapt2,
                androidJar = androidJar,
            )

        if (
            fingerprintFile.isFile &&
                fingerprintFile.readText().trim() == fingerprint &&
                mergedManifestFile.isFile &&
                resourceApkFile.isFile &&
                rClassesJar.isFile &&
                mergedAssetsDir.isDirectory &&
                testConfigPropsFile.isFile &&
                fallbackRoboPropsFile.isFile
        ) {
            return TestResourcesBundle(
                mergedManifest = mergedManifestFile,
                resourceApk = resourceApkFile,
                rClassesJar = rClassesJar,
                mergedAssetsDir = mergedAssetsDir,
                testConfigClasspathDir = testConfigRoot,
                fallbackRobolectricConfigDir = fallbackConfigRoot,
                cacheHit = true,
            )
        }

        // Remove stale fingerprint before rebuilding so a partial failure can never hit cache.
        if (fingerprintFile.exists()) fingerprintFile.delete()

        // 1. Merge AndroidManifest.xml (app + AARs).
        val libManifests = aarsHighestFirst.mapNotNull { aar ->
            aar.manifestFile?.let { mf ->
                LibraryManifestInput(
                    sourceLabel = "AAR ${aar.coordinate} AndroidManifest.xml",
                    xml = mf.readText(),
                )
            }
        }
        val mergedManifestXml =
            ManifestMerger.mergeWithPackage(
                applicationId = appId,
                packageName = appPackage,
                minSdk = manifest.android.minSdk,
                targetSdk = manifest.android.targetSdk,
                versionCode = manifest.android.versionCode,
                versionName = manifest.resolvedVersionName,
                generatedManifestXml = generatedManifestXml,
                userManifestXml = userManifestXml,
                libraryManifests = libManifests,
                debuggable = true,
            )
        mergedManifestFile.writeText(mergedManifestXml)

        // 2. Merge app + AAR assets/ (highest priority wins: app > dependent AAR > transitive AAR).
        val assetDirsHighestFirst = buildList {
            if (appAssetsDir != null) add(appAssetsDir)
            for (aar in aarsHighestFirst) aar.assetsDir?.let { add(it) }
        }
        mergeAssetDirs(assetDirsHighestFirst, mergedAssetsDir)

        // 3. Compile AAR + Crow theme + backup + app resources and link with merged assets/.
        val aapt2 = Aapt2Driver(sdkTools.aapt2, cacheDir)
        val compiledRes = ArrayList<File>()
        for (aar in aarsLowestFirst) {
            BuildCancellation.checkCancelled()
            aapt2.compileCachedAarRes(aar)?.let { compiledRes += it }
        }

        val splash = manifest.android.splash
        val resolvedSplashIcon =
            if (splash != null) {
                splash.icon ?: manifest.android.icon ?: detectLauncherIcons(appResDir).first
            } else {
                null
            }
        val themeConfig =
            CrowThemeConfig(
                background = manifest.android.background,
                backgroundDark = manifest.android.backgroundDark,
                splash = splash != null,
                splashIcon = resolvedSplashIcon,
                splashIconBackground = splash?.iconBackground,
                splashIconAnimated =
                    CrowThemeResources.isAnimatedVectorIcon(appResDir, resolvedSplashIcon),
            )
        val themeResDir = File(resRoot, "res-crow-theme").apply { deleteRecursively() }
        for ((path, content) in CrowThemeResources.files(themeConfig)) {
            File(themeResDir, path).apply { parentFile.mkdirs() }.writeText(content)
        }
        aapt2.compileResDir(themeResDir, File(resRoot, "res-crow-theme.zip"))?.let {
            compiledRes += it
        }

        manifest.android.backup?.let { backup ->
            val backupResDir = File(resRoot, "res-crow-backup").apply { deleteRecursively() }
            for ((path, content) in CrowBackupResources.files(backup)) {
                File(backupResDir, path).apply { parentFile.mkdirs() }.writeText(content)
            }
            aapt2.compileResDir(backupResDir, File(resRoot, "res-crow-backup.zip"))?.let {
                compiledRes += it
            }
        }
        if (manifest.android.system.assistant) {
            val assistantResDir = File(resRoot, "res-crow-assistant").apply { deleteRecursively() }
            for ((path, content) in CrowAssistantResources.files(true)) {
                File(assistantResDir, path).apply { parentFile.mkdirs() }.writeText(content)
            }
            aapt2.compileResDir(assistantResDir, File(resRoot, "res-crow-assistant.zip"))?.let {
                compiledRes += it
            }
        }
        val hasShortcutsXml =
            manifest.android.shortcuts.isNotEmpty() ||
                (manifest.android.shares?.directShare?.isNotEmpty() == true)
        if (hasShortcutsXml) {
            val shortcutsResDir = File(resRoot, "res-crow-shortcuts").apply { deleteRecursively() }
            val launcherClass =
                requireNotNull(launcherActivityClass) { CrowShortcutsResources.NEEDS_CROW_APP }
            require(!launcherClass.startsWith(".") && '.' in launcherClass) {
                CrowShortcutsResources.NEEDS_QUALIFIED_LAUNCHER_CLASS
            }
            for ((path, content) in
                CrowShortcutsResources.files(
                    shortcuts = manifest.android.shortcuts,
                    applicationId = appId,
                    launcherActivityClass = launcherClass,
                    shares = manifest.android.shares,
                )) {
                File(shortcutsResDir, path).apply { parentFile.mkdirs() }.writeText(content)
            }
            aapt2.compileResDir(shortcutsResDir, File(resRoot, "res-crow-shortcuts.zip"))?.let {
                compiledRes += it
            }
        }

        if (appResDir != null) {
            aapt2.compileResDir(appResDir, File(resRoot, "res-app.zip"))?.let {
                compiledRes += it
            }
        }

        val extraPkgs =
            resolved.unpackedAars.mapNotNull { aar ->
                aar.manifestFile?.let { extractManifestPackage(it.readText()) }
            }
        val linkResult =
            aapt2.link(
                androidJar = androidJar,
                mergedManifest = mergedManifestFile,
                compiledResourceArchives = compiledRes,
                outputApk = resourceApkFile,
                rTxtOut = rTxtFile,
                minSdk = manifest.android.minSdk,
                targetSdk = manifest.android.targetSdk,
                versionCode = manifest.android.versionCode,
                versionName = manifest.resolvedVersionName,
                extraPackages = extraPkgs,
                assetsDirs = listOf(mergedAssetsDir),
            )

        // 4. Emit R.class JAR for app + library packages.
        val libPackagesAndRTxt =
            resolved.unpackedAars.mapNotNull { aar ->
                val mf = aar.manifestFile ?: return@mapNotNull null
                val rTxt = aar.rTxtFile ?: return@mapNotNull null
                val pkg = extractManifestPackage(mf.readText()) ?: return@mapNotNull null
                pkg to rTxt
            }
        RClassEmitter.emitJar(
            appPackage = appPackage,
            appRTxt = linkResult.rTxt,
            outputJar = rClassesJar,
            libraryPackagesAndRTxt = libPackagesAndRTxt,
        )

        // 5. Write com/android/tools/test_config.properties and fallback robolectric.properties.
        testConfigPropsFile.parentFile?.mkdirs()
        val testProps =
            Properties().apply {
                setProperty("android_custom_package", appPackage)
                setProperty("android_merged_manifest", mergedManifestFile.absolutePath)
                setProperty("android_resource_apk", resourceApkFile.absolutePath)
                setProperty("android_merged_assets", mergedAssetsDir.absolutePath)
            }
        testConfigPropsFile.outputStream().use { out ->
            testProps.store(out, "Generated by Crow TestResourcesBuilder for Robolectric")
        }

        fallbackRoboPropsFile.parentFile?.mkdirs()
        fallbackRoboPropsFile.writeText(
            "# Default Crow headless Robolectric configuration (overridden by src/test/resources/robolectric.properties)\n" +
                "sdk=${RobolectricToolchain.DEFAULT_SDK}\n" +
                "graphicsMode=NATIVE\n"
        )

        fingerprintFile.writeText(fingerprint)

        return TestResourcesBundle(
            mergedManifest = mergedManifestFile,
            resourceApk = resourceApkFile,
            rClassesJar = rClassesJar,
            mergedAssetsDir = mergedAssetsDir,
            testConfigClasspathDir = testConfigRoot,
            fallbackRobolectricConfigDir = fallbackConfigRoot,
            cacheHit = false,
        )
    }

    private data class GeneratedManifestResult(
        val xml: String?,
        val launcherActivityClass: String?,
    )

    private fun buildGeneratedManifestXml(
        canonicalDir: File,
        manifest: CrowManifest,
        mainSources: List<File>,
        appResDir: File?,
        userManifestXml: String?,
    ): GeneratedManifestResult {
        val sharesConfig = manifest.android.shares
        val hasShortcutsXml =
            manifest.android.shortcuts.isNotEmpty() ||
                (sharesConfig?.directShare?.isNotEmpty() == true)
        val systemConfig =
            CrowSystemManifestConfig(
                exactAlarms = manifest.android.system.exactAlarms,
                foregroundTypes = manifest.android.system.foreground?.types.orEmpty(),
                specialUseReason = manifest.android.system.foreground?.specialUseReason,
                notificationListener = manifest.android.system.notificationListener,
                assistant = manifest.android.system.assistant,
            )
        val appSources =
            mainSources.mapNotNull { f ->
                val rel = runCatching { f.relativeTo(canonicalDir).path }.getOrNull() ?: return@mapNotNull null
                AppSource(rel.replace(File.separatorChar, '/'), f.readText())
            }
        val crowPlan = findCrowAppPlanOrNull(appSources)
        return when {
            crowPlan != null -> {
                val targetPkg = manifest.packageName.ifBlank { crowPlan.defaultPackageName }
                val (detectedIcon, detectedRoundIcon) = detectLauncherIcons(appResDir)
                val existingAppAttrs = parseSourceManifestApplicationAttributes(userManifestXml)
                val opts =
                    CrowManifestOptions(
                        label = manifest.android.label ?: manifest.name,
                        theme = manifest.android.theme,
                        icon = manifest.android.icon ?: detectedIcon,
                        roundIcon = manifest.android.roundIcon ?: detectedRoundIcon,
                        supportsRtl = manifest.android.supportsRtl,
                        allowBackup = manifest.android.allowBackup,
                        backupRules = manifest.android.backup != null,
                        permissions = manifest.android.permissions,
                        media =
                            CrowMediaManifestConfig(
                                backgroundAudio = manifest.android.media.backgroundAudio,
                                pictureInPicture = manifest.android.media.pictureInPicture,
                            ),
                        system = systemConfig,
                        deepLinks = manifest.android.deepLinks,
                        hasShortcuts = hasShortcutsXml,
                        shares = sharesConfig,
                        queryLauncherApps = manifest.android.queryLauncherApps,
                    )
                val xml =
                    generateCrowAppManifest(
                        plan = crowPlan,
                        targetPackage = targetPkg,
                        options = opts,
                        existingAppAttrs = existingAppAttrs,
                    )
                val launcherClass =
                    crowPlan.app?.let { entry ->
                        if (targetPkg.isBlank()) {
                            if (hasShortcutsXml) {
                                throw CrowAppException(
                                    listOf(CrowShortcutsResources.NEEDS_QUALIFIED_LAUNCHER_CLASS)
                                )
                            }
                            null
                        } else {
                            "$targetPkg.${entry.activityName}"
                        }
                    }
                GeneratedManifestResult(xml = xml, launcherActivityClass = launcherClass)
            }
            userManifestXml != null ->
                GeneratedManifestResult(
                    xml =
                        renderCrowManifest(
                            buildSourceManifestOverlayModel(
                                theme = manifest.android.theme,
                                permissions = manifest.android.permissions,
                                backgroundAudio = manifest.android.media.backgroundAudio,
                                system = systemConfig,
                                existingAppAttrs =
                                    parseSourceManifestApplicationAttributes(userManifestXml),
                                deepLinks = manifest.android.deepLinks,
                                queryLauncherApps = manifest.android.queryLauncherApps,
                                hasShortcuts = hasShortcutsXml,
                                shares = sharesConfig,
                            )
                        ),
                    launcherActivityClass = null,
                )
            sharesConfig != null -> throw CrowAppException(listOf(CrowSharesManifest.NEEDS_CROW_APP))
            hasShortcutsXml -> throw CrowAppException(listOf(CrowShortcutsResources.NEEDS_CROW_APP))
            else -> GeneratedManifestResult(xml = null, launcherActivityClass = null)
        }
    }

    private fun mergeAssetDirs(assetDirsHighestFirst: List<File>, outDir: File) {
        if (outDir.exists()) outDir.deleteRecursively()
        outDir.mkdirs()
        val seen = HashSet<String>()
        for (dir in assetDirsHighestFirst) {
            if (!dir.isDirectory) continue
            dir.walkTopDown()
                .filter { it.isFile && !it.name.startsWith(".") }
                .sortedBy { it.canonicalPath }
                .forEach { file ->
                    val rel = file.relativeTo(dir).path.replace(File.separatorChar, '/')
                    if (seen.add(rel)) {
                        val dest = File(outDir, rel)
                        dest.parentFile?.mkdirs()
                        Files.copy(
                            file.toPath(),
                            dest.toPath(),
                            StandardCopyOption.REPLACE_EXISTING,
                        )
                    }
                }
        }
    }

    private fun computeFingerprint(
        canonicalDir: File,
        manifest: CrowManifest,
        appId: String,
        appPackage: String,
        userManifestXml: String?,
        generatedManifestXml: String?,
        aarsLowestFirst: List<crow.build.resolve.UnpackedAar>,
        appResDir: File?,
        appAssetsDir: File?,
        aapt2Bin: File,
        androidJar: File,
    ): String {
        val md = MessageDigest.getInstance("SHA-256")
        fun feed(s: String) {
            md.update(s.encodeToByteArray())
            md.update(0)
        }
        feed(CACHE_FORMAT_VERSION)
        feed(canonicalDir.canonicalPath)
        feed(appId)
        feed(appPackage)
        feed(manifest.android.toString())
        feed(manifest.resolvedVersionName)
        feed(userManifestXml.orEmpty())
        feed(generatedManifestXml.orEmpty())
        feed("${aapt2Bin.canonicalPath}:${aapt2Bin.length()}:${aapt2Bin.lastModified()}")
        feed("${androidJar.canonicalPath}:${androidJar.length()}")
        for (aar in aarsLowestFirst) {
            feed("aar:${aar.coordinate}:${aar.sha256}")
        }
        feedDirTree("res", appResDir, ::feed)
        feedDirTree("assets", appAssetsDir, ::feed)
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun feedDirTree(label: String, dir: File?, feed: (String) -> Unit) {
        if (dir == null || !dir.isDirectory) {
            feed("$label:none")
            return
        }
        feed("$label:${dir.canonicalPath}")
        dir.walkTopDown()
            .filter { it.isFile && !it.name.startsWith(".") }
            .sortedBy { it.canonicalPath }
            .forEach { f ->
                val rel = f.relativeTo(dir).path.replace(File.separatorChar, '/')
                feed("$label:$rel:${CrowLock.sha256Hex(f)}")
            }
    }

    private fun resolveAndroidResDir(projectDir: File): File? =
        listOf(File(projectDir, "src/main/res"), File(projectDir, "src/res"))
            .firstOrNull { it.isDirectory }

    private fun resolveAndroidAssetsDir(projectDir: File): File? =
        listOf(File(projectDir, "src/main/assets"), File(projectDir, "src/assets"))
            .firstOrNull { it.isDirectory }

    private fun resolveUserManifestFile(projectDir: File): File? =
        listOf(File(projectDir, "src/main/AndroidManifest.xml"), File(projectDir, "AndroidManifest.xml"))
            .firstOrNull { it.isFile }

    private fun extractManifestPackage(xml: String): String? =
        runCatching {
            val dbf =
                DocumentBuilderFactory.newInstance().apply {
                    isNamespaceAware = true
                    runCatching {
                        setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                    }
                }
            dbf.newDocumentBuilder()
                .parse(ByteArrayInputStream(xml.encodeToByteArray()))
                .documentElement
                ?.getAttribute("package")
                ?.takeIf { it.isNotBlank() }
        }
            .getOrNull()
}
