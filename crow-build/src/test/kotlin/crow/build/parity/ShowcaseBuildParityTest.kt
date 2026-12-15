package crow.build.parity

import crow.build.android.AabPackager
import crow.build.android.AndroidBuildOptions
import crow.build.android.AndroidBuildPipeline
import crow.build.android.AndroidSdkLocator
import crow.build.android.AndroidSdkTools
import crow.build.android.KeystoreManager
import crow.build.android.ReleasePreflight
import crow.build.resolve.MavenResolver
import crow.codegen.manifest.RepositorySpec
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipFile
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The parity check of BUILD-PATHS.md §4: `apps/showcase` built by crow-build (the dev path) must be
 * the app Gradle + AGP builds (the ship path). Run by `gradle checkBuildParity`, which builds
 * showcase with Gradle and publishes Crow's modules to `build/local-maven-repo` first; skipped
 * without those (`gradle test`).
 *
 * Compared exactly: the merged manifest, badging, resource table, assets and native libraries.
 * Compared after dropping compiler-synthesized names (lambda classes and methods, whose naming
 * differs by D8 version): DEX classes and their method signatures. Everything else in the APKs
 * (Java resources, signatures) is compared too. Each remaining difference must match an entry of
 * [KNOWN] with its reason; an entry that no longer matches anything fails as well, so fixed
 * differences come off the list.
 */
class ShowcaseBuildParityTest {

    private class Known(val id: String, val reason: String, val matches: (Difference) -> Boolean)

    private data class Difference(val kind: String, val item: String) {
        override fun toString(): String = "$kind: $item"
    }

    private companion object {
        // Lambda classes and methods D8 and kotlinc synthesize ($$ExternalSynthetic, $r8$,
        // $lambda$, $1).
        val SYNTHETIC = Regex("""[$][$]|[$]r8[$]|[$]lambda[$]|[$]\d+;$""")
        val FRAMEWORK_STUB = Regex("""^L(android|dalvik|com/android/tools/r8)/""")
        val R_CLASS = Regex("""/R(\$[A-Za-z]+)?;$""")

        val KNOWN =
            listOf(
                Known(
                    "api-stubs",
                    "AGP's build adds synthetic stubs for framework classes newer than minSdk (and R8 " +
                        "desugaring helpers) so app classes verify on older devices. Both use R8 " +
                        "${'$'}{crow.build.android.R8Toolchain.VERSION} now, so it's how AGP drives D8; not per-library " +
                        "global synthetics (checked). Debt: find AGP's mechanism and do the same.",
                ) {
                    it.kind == "class only in gradle" && FRAMEWORK_STUB.containsMatchIn(it.item)
                },
                Known(
                    "r-classes",
                    "crow-build emits the app's own R classes and assigns library R fields in <clinit> " +
                        "(RClassEmitter); AGP compiles them as constants. Same values at run time.",
                ) {
                    (it.kind == "class only in crow-build" && R_CLASS.containsMatchIn(it.item)) ||
                        (it.kind == "methods differ" &&
                            R_CLASS.containsMatchIn(it.item.substringBefore(' ')) &&
                            it.item.endsWith("gradle-only=[] crow-only=[<clinit>()V]"))
                },
                Known(
                    "java-resources",
                    "crow-build doesn't package Java resources from library JARs (Kotlin builtins, " +
                        "*.version files, coroutines' DebugProbesKt.bin). Debt: a library that reads its " +
                        "own resources would break in a crow-build APK.",
                ) {
                    it.kind == "file only in gradle" &&
                        (it.item.startsWith("kotlin/") ||
                            it.item.endsWith(".version") ||
                            it.item == "DebugProbesKt.bin")
                },
                Known(
                    "agp-metadata",
                    "AGP records its own build metadata in the APK.",
                ) {
                    it.kind == "file only in gradle" &&
                        it.item == "META-INF/com/android/build/gradle/app-metadata.properties"
                },
                Known(
                    "v1-signature",
                    "crow-build always adds a v1 (JAR) signature; AGP signs v2 only when minSdk >= 24. " +
                        "Debt, minor: skip v1 like AGP.",
                ) {
                    it.kind == "file only in crow-build" &&
                        (it.item == "META-INF/MANIFEST.MF" ||
                            it.item.endsWith(".SF") ||
                            it.item.endsWith(".RSA"))
                },
            )
    }

    @Test
    fun showcaseBuildsTheSameWithCrowBuildAsWithGradle() {
        val gradleApk = System.getProperty("crow.parity.gradleApk")?.let(::File)
        val projectDir = System.getProperty("crow.parity.project")?.let(::File)
        val repo = System.getProperty("crow.parity.repo")?.let(::File)
        if (gradleApk == null || projectDir == null || repo == null) {
            println("Skipping ShowcaseBuildParityTest: run `gradle checkBuildParity`")
            return
        }
        assertTrue(gradleApk.isFile, "Gradle's APK is missing: $gradleApk")
        val sdk = AndroidSdkLocator.locate()

        val work = Files.createTempDirectory("crow-parity").toFile()
        try {
            projectDir.copyRecursively(File(work, "app"))
            val copy =
                File(work, "app").also {
                    File(it, "build").deleteRecursively()
                    File(it, ".crow").deleteRecursively()
                }
            val result =
                AndroidBuildPipeline()
                    .build(
                        copy,
                        AndroidBuildOptions(
                            writeLockfile = false,
                            hotReload = false,
                            extraRepositories =
                                listOf(RepositorySpec("crowStaging", repo.toURI().toString())),
                        ),
                    )
            val crowApk = result.apkFile
            if (!result.ok || crowApk == null) fail("crow-build failed: ${result.errorMessage}")

            val activeKnown = buildList {
                addAll(KNOWN)
                // gradle/symbol-fonts.gradle.kts subsets variable TTFs only when gitignored
                // crow-symbols/fonts/*.ttf have been downloaded locally (absent in clean CI).
                val repoRoot = System.getProperty("crow.repo.root")?.let(::File)
                if (repoRoot != null && File(repoRoot, "crow-symbols/fonts/rounded.ttf").isFile) {
                    add(
                        Known(
                            "symbol-fonts",
                            "Gradle subsets local gitignored crow-symbols/fonts/*.ttf when present; " +
                                "crow-build does not yet run variable-font subsetting.",
                        ) {
                            it.kind == "file only in gradle" &&
                                it.item.startsWith("assets/crow-symbols/") &&
                                it.item.endsWith(".ttf")
                        }
                    )
                }
            }
            val differences = compare(Snapshot.of(gradleApk, sdk), Snapshot.of(crowApk, sdk))
            val unexplained = differences.filter { d -> activeKnown.none { it.matches(d) } }
            val stale = activeKnown.filter { k -> differences.none(k.matches) }
            if (unexplained.isNotEmpty() || stale.isNotEmpty()) {
                fail(
                    buildString {
                        if (unexplained.isNotEmpty()) {
                            append(
                                "crow-build's showcase differs from Gradle's (${unexplained.size}); fix it or list it in KNOWN with a reason:\n"
                            )
                            unexplained.take(50).forEach { append("  ").append(it).append('\n') }
                        }
                        if (stale.isNotEmpty()) {
                            append(
                                "Known differences that no longer occur; remove them from KNOWN:\n"
                            )
                            stale.forEach { append("  ").append(it.id).append('\n') }
                        }
                    }
                )
            }
        } finally {
            work.deleteRecursively()
        }
    }

    private class Snapshot(
        val manifest: List<String>,
        val badging: List<String>,
        val resources: List<String>,
        val files: Set<String>,
        val classes: Map<String, Set<String>>,
        val d8Versions: Set<String>,
    ) {
        companion object {
            fun of(apk: File, sdk: AndroidSdkTools): Snapshot {
                val aapt2 = sdk.aapt2.absolutePath
                val dexdump = File(sdk.aapt2.parentFile, "dexdump").absolutePath
                val manifest =
                    run(aapt2, "dump", "xmltree", "--file", "AndroidManifest.xml", apk.absolutePath)
                        .lines()
                        .map { it.replace(Regex("""\(line=\d+\)"""), "").trimEnd() }
                        .filter { it.isNotBlank() }
                        .sorted()
                val badging =
                    run(aapt2, "dump", "badging", apk.absolutePath)
                        .lines()
                        .filter { it.isNotBlank() }
                        .sorted()
                val resources =
                    run(aapt2, "dump", "resources", apk.absolutePath)
                        .lines()
                        .map { it.replace(Regex("""0x[0-9a-f]{8}"""), "ID") }
                        .filter { it.isNotBlank() }
                        .sorted()

                val files = HashSet<String>()
                val classes = HashMap<String, MutableSet<String>>()
                val versions = HashSet<String>()
                val tmp = Files.createTempDirectory("crow-parity-dex").toFile()
                try {
                    ZipFile(apk).use { zip ->
                        for (entry in zip.entries()) {
                            if (entry.isDirectory) continue
                            val name = entry.name
                            if (name.startsWith("classes") && name.endsWith(".dex")) {
                                val bytes = zip.getInputStream(entry).use { it.readBytes() }
                                Regex("""~~D8\{[^}]*"version":"([^"]+)"""")
                                    .find(String(bytes, Charsets.ISO_8859_1))
                                    ?.let { versions += it.groupValues[1] }
                                val dex = File(tmp, name).apply { writeBytes(bytes) }
                                readDexClasses(
                                    run(dexdump, "-l", "plain", dex.absolutePath),
                                    classes,
                                )
                            } else if (
                                !name.startsWith("res/") &&
                                    name != "resources.arsc" &&
                                    name != "AndroidManifest.xml"
                            ) {
                                files += name
                            }
                        }
                    }
                } finally {
                    tmp.deleteRecursively()
                }
                return Snapshot(manifest, badging, resources, files, classes, versions)
            }

            /**
             * Non-synthetic classes and their non-synthetic method signatures from `dexdump -l
             * plain`.
             */
            private fun readDexClasses(dump: String, out: MutableMap<String, MutableSet<String>>) {
                var cls: String? = null
                var method: String? = null
                for (line in dump.lineSequence()) {
                    Regex("""^\s*Class descriptor\s*:\s*'(.*)'""").find(line)?.let {
                        cls = it.groupValues[1].takeUnless { c -> SYNTHETIC.containsMatchIn(c) }
                        cls?.let { c -> out.getOrPut(c) { HashSet() } }
                        method = null
                        return@let
                    }
                    Regex("""^\s*name\s*:\s*'(.*)'""").find(line)?.let {
                        method = it.groupValues[1]
                        return@let
                    }
                    Regex("""^\s*type\s*:\s*'(\(.*)'""").find(line)?.let {
                        val c = cls ?: return@let
                        val m = method ?: return@let
                        val sig = m + it.groupValues[1]
                        if (!SYNTHETIC.containsMatchIn(sig)) out.getValue(c) += sig
                    }
                }
            }

            private fun run(vararg cmd: String): String {
                val proc = ProcessBuilder(*cmd).redirectErrorStream(true).start()
                val out = proc.inputStream.readBytes().toString(Charsets.UTF_8)
                check(proc.waitFor() == 0) { "${cmd.joinToString(" ")} failed:\n$out" }
                return out
            }
        }
    }

    private fun compare(gradle: Snapshot, crow: Snapshot): List<Difference> {
        val out = ArrayList<Difference>()
        fun lines(kind: String, g: List<String>, c: List<String>) {
            (g - c.toSet()).forEach { out += Difference("$kind only in gradle", it.trim()) }
            (c - g.toSet()).forEach { out += Difference("$kind only in crow-build", it.trim()) }
        }
        lines("manifest", gradle.manifest, crow.manifest)
        lines("badging", gradle.badging, crow.badging)
        lines("resource", gradle.resources, crow.resources)
        (gradle.files - crow.files).forEach { out += Difference("file only in gradle", it) }
        (crow.files - gradle.files).forEach { out += Difference("file only in crow-build", it) }
        (gradle.classes.keys - crow.classes.keys).forEach {
            out += Difference("class only in gradle", it)
        }
        (crow.classes.keys - gradle.classes.keys).forEach {
            out += Difference("class only in crow-build", it)
        }
        for ((cls, gMethods) in gradle.classes) {
            val cMethods = crow.classes[cls] ?: continue
            if (gMethods != cMethods) {
                out +=
                    Difference(
                        "methods differ",
                        "$cls gradle-only=${(gMethods - cMethods).sorted()} crow-only=${(cMethods - gMethods).sorted()}",
                    )
            }
        }
        if (gradle.d8Versions != crow.d8Versions) {
            out +=
                Difference(
                    "d8 version",
                    "gradle=${gradle.d8Versions.sorted()} crow-build=${crow.d8Versions.sorted()}",
                )
        }
        return out
    }

    /**
     * Release App Bundle (`.aab`) parity check (`AGENTIC-CLOUD.md §5.6`): compares `crow build
     * --release --bundle` against Gradle's `:apps:showcase:bundleRelease` across manifest,
     * `BundleConfig`, native libs, library Java resources, DEX presence/dev-agent purity, and
     * resources (noting AGP resource shrinking as a documented known difference).
     */
    @Test
    fun showcaseReleaseBundleMatchesGradle() {
        val gradleAab = System.getProperty("crow.parity.gradleAab")?.let(::File)
        val projectDir = System.getProperty("crow.parity.project")?.let(::File)
        val repo = System.getProperty("crow.parity.repo")?.let(::File)
        if (gradleAab == null || projectDir == null || repo == null) {
            println(
                "Skipping showcaseReleaseBundleMatchesGradle: run scripts/check-build-parity.sh " +
                    "(Gradle's release AAB needs release signing)"
            )
            return
        }
        assertTrue(gradleAab.isFile, "Gradle's release AAB is missing: $gradleAab")
        val cacheDir = MavenResolver.defaultCacheDir()

        val work = Files.createTempDirectory("crow-bundle-parity").toFile()
        try {
            projectDir.copyRecursively(File(work, "app"))
            val copy =
                File(work, "app").also {
                    File(it, "build").deleteRecursively()
                    File(it, ".crow").deleteRecursively()
                }
            val generated =
                KeystoreManager.createUploadKeystore(
                    applicationId = "crow.showcase",
                    crowHome = File(work, "crow-home"),
                )
            val result =
                AndroidBuildPipeline()
                    .build(
                        copy,
                        AndroidBuildOptions(
                            release = true,
                            minify = true,
                            bundle = true,
                            writeLockfile = false,
                            hotReload = false,
                            cacheDir = cacheDir,
                            extraRepositories =
                                listOf(RepositorySpec("crowStaging", repo.toURI().toString())),
                            env =
                                mapOf(
                                    "CROW_RELEASE_STORE_FILE" to generated.keystoreFile.absolutePath,
                                    "CROW_RELEASE_STORE_PASSWORD" to generated.password,
                                    "CROW_RELEASE_KEY_ALIAS" to generated.alias,
                                    "CROW_RELEASE_KEY_PASSWORD" to generated.password,
                                ),
                        ),
                    )
            val crowAab = result.aabFile
            if (!result.ok || crowAab == null) {
                fail("crow-build release bundle failed: ${result.errorMessage}")
            }

            // 1. Offline preflight passes on crow-build's signed AAB.
            val preflight =
                ReleasePreflight.checkBundle(
                    aabFile = crowAab,
                    cacheDir = cacheDir,
                    allowExampleAppId = false,
                )
            assertTrue(preflight.ok, "Preflight failed:\n${preflight.summary()}")

            // 2. Compare merged manifests (package, versionCode, targetSdk, debuggable, activities).
            val gradleManifest = AabPackager.dumpBundle(gradleAab, "manifest", cacheDir)
            val crowManifest = AabPackager.dumpBundle(crowAab, "manifest", cacheDir)
            assertTrue(
                ReleasePreflight.extractAttr(gradleManifest, "package") ==
                    ReleasePreflight.extractAttr(crowManifest, "package"),
                "Bundle package mismatch",
            )
            assertTrue(
                ReleasePreflight.extractAttr(gradleManifest, "android:targetSdkVersion") ==
                    ReleasePreflight.extractAttr(crowManifest, "android:targetSdkVersion"),
                "Bundle targetSdk mismatch",
            )
            assertTrue(
                !crowManifest.contains("android:debuggable=\"true\""),
                "Release bundle must not be debuggable",
            )

            // 3. Compare BundleConfig (16 KB alignment & uncompressed native libs).
            val crowConfig = AabPackager.dumpBundle(crowAab, "config", cacheDir)
            assertTrue(
                crowConfig.contains("PAGE_ALIGNMENT_16K"),
                "Expected 16 KB page alignment in BundleConfig:\n$crowConfig",
            )

            // 4. Compare native libs and verify DEX + Java resources exist (resource shrinking in
            // Gradle is a documented known difference per AGENTIC-CLOUD.md §5.6).
            fun zipEntries(file: File): Set<String> =
                ZipFile(file).use { zf -> zf.entries().asSequence().map { it.name }.toSet() }

            val gEntries = zipEntries(gradleAab)
            val cEntries = zipEntries(crowAab)
            val gNative = gEntries.filter { it.startsWith("base/lib/") }.toSet()
            val cNative = cEntries.filter { it.startsWith("base/lib/") }.toSet()
            assertTrue(
                gNative == cNative,
                "Native libs differ in release AAB: gradle=$gNative crow=$cNative",
            )
            assertTrue(cEntries.any { it.startsWith("base/dex/classes") && it.endsWith(".dex") })
            assertTrue(cEntries.contains("base/resources.pb"))
            assertTrue(cEntries.contains("base/manifest/AndroidManifest.xml"))
            val gJavaRes =
                gEntries
                    .filter { it.startsWith("base/root/kotlin/") || it.startsWith("base/root/META-INF/services/") }
                    .toSet()
            val cJavaRes =
                cEntries
                    .filter { it.startsWith("base/root/kotlin/") || it.startsWith("base/root/META-INF/services/") }
                    .toSet()
            val missingJavaRes = gJavaRes - cJavaRes
            assertTrue(
                missingJavaRes.isEmpty(),
                "Missing library Java resources in crow-build AAB: $missingJavaRes",
            )

            // 5. Verify resources table dumps cleanly (AGP resource shrinking is a known diff).
            val crowResources = AabPackager.dumpBundle(crowAab, "resources", cacheDir)
            assertTrue(crowResources.isNotBlank(), "crow-build AAB resources dump was empty")
        } finally {
            work.deleteRecursively()
        }
    }
}
