import java.io.ByteArrayOutputStream
import java.net.URI
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

plugins {
    alias(libs.plugins.android.library)
    id("crow.publish")
    id("crow.abi")
}

description = "Typed Material Symbols vector and variable-font catalog for Crow."

apply(from = rootProject.file("gradle/symbol-fonts.gradle.kts"))

abstract class GenerateSymbols : DefaultTask() {
    @get:InputDirectory abstract val dataDir: DirectoryProperty

    @get:InputFile abstract val codepoints: RegularFileProperty

    @get:InputFile abstract val autoMirroredFile: RegularFileProperty

    @get:OutputDirectory abstract val outputDir: DirectoryProperty

    @TaskAction
    fun generate() {
        val out = outputDir.get().asFile
        out.deleteRecursively()
        val glyphs =
            codepoints
                .get()
                .asFile
                .readLines()
                .filter { it.isNotBlank() }
                .associate { line ->
                    val (name, hex) = line.trim().split(' ')
                    name to hex
                }
        val autoMirrored =
            autoMirroredFile
                .get()
                .asFile
                .readLines()
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith('#') }
                .toHashSet()
        for (style in listOf("Rounded", "Outlined", "Sharp")) {
            val lower = style.lowercase()
            val file = dataDir.get().file("$lower.txt.gz").asFile
            val lines =
                GZIPInputStream(file.inputStream()).bufferedReader().readLines().filter {
                    it.isNotBlank()
                }
            val used = HashSet<String>()
            val byInitial = lines.groupBy { line ->
                line.first().let { if (it.isDigit()) '0' else it.uppercaseChar() }
            }
            for ((initial, group) in byInitial) {
                val name = if (initial == '0') "Digits" else initial.toString()
                val dir = File(out, "crow/symbols/$lower").apply { mkdirs() }
                val sb = StringBuilder()
                sb.append(
                    "// Generated from crow-symbols/data/$lower.txt.gz by :crow-symbols:generateSymbols. Do not edit.\n"
                )
                sb.append(
                    "@file:kotlin.jvm.JvmName(\"$style$name\")\n@file:Suppress(\"ObjectPropertyName\", \"unused\")\n\n"
                )
                sb.append(
                    "package crow.symbols.$lower\n\nimport crow.symbols.Symbols\nimport crow.ui.SymbolGlyph\nimport crow.ui.VectorSymbol\nimport crow.ui.vectorSymbol\n\n"
                )
                sb.append("private const val FONT = \"crow-symbols/$lower.ttf\"\n\n")
                for (line in group) {
                    val tab = line.indexOf('\t')
                    val raw = line.substring(0, tab)
                    val data = line.substring(tab + 1)
                    var id =
                        raw.split('_').joinToString("") { part ->
                            part.replaceFirstChar { it.uppercaseChar() }
                        }
                    if (id.first().isDigit()) id = "_$id"
                    while (!used.add(id)) id += "_"
                    val field = "s$id"
                    sb.append("private var $field: VectorSymbol? = null\n\n")
                    sb.append("/** Material Symbols $style \"$raw\". */\n")
                    sb.append("public val Symbols.$style.$id: VectorSymbol\n")
                    val glyph = glyphs[raw]?.let { "SymbolGlyph(FONT, 0x$it)" } ?: "null"
                    val mirroredArg = if (raw in autoMirrored) ", autoMirrored = true" else ""
                    sb.append(
                        "    get() = $field ?: vectorSymbol(\"$raw\", \"$data\", 960f, $glyph$mirroredArg).also { $field = it }\n\n"
                    )
                }
                File(dir, "$style$name.kt").writeText(sb.toString())
            }
        }
    }
}

val generateSymbols =
    tasks.register<GenerateSymbols>("generateSymbols") {
        dataDir.set(layout.projectDirectory.dir("data"))
        codepoints.set(layout.projectDirectory.file("data/codepoints.txt"))
        autoMirroredFile.set(layout.projectDirectory.file("data/auto_mirrored.txt"))
        outputDir.set(layout.buildDirectory.dir("generated/symbols"))
    }

android {
    namespace = "crow.symbols"
    compileSdk = 36
    defaultConfig {
        minSdk = 26
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

androidComponents {
    beforeVariants(selector().withBuildType("release")) { variant ->
        variant.hostTests[com.android.build.api.variant.HostTestBuilder.UNIT_TEST_TYPE]?.enable =
            true
    }
    onVariants(selector().all()) { variant ->
        variant.sources.kotlin?.addGeneratedSourceDirectory(
            generateSymbols,
            GenerateSymbols::outputDir,
        )
    }
}

kotlin {
    explicitApi()
    jvmToolchain(17)
}

dependencies {
    api(project(":crow-ui"))
    testImplementation(kotlin("test-junit"))
}

val downloadSymbolFonts =
    tasks.register("downloadSymbolFonts") {
        group = "build setup"
        description =
            "Downloads the Material Symbols variable fonts into crow-symbols/fonts (checked against SHA256SUMS)"
        val dir = layout.projectDirectory.dir("fonts").asFile
        doLast {
            val sums =
                File(dir, "SHA256SUMS")
                    .readLines()
                    .filter { it.isNotBlank() }
                    .associate { line ->
                        val parts = line.trim().split(Regex("\\s+"))
                        parts[1] to parts[0]
                    }
            val names =
                mapOf(
                    "rounded.ttf" to "Rounded",
                    "outlined.ttf" to "Outlined",
                    "sharp.ttf" to "Sharp",
                )
            for ((file, style) in names) {
                val target = File(dir, file)
                fun sha(f: File): String =
                    MessageDigest.getInstance("SHA-256").digest(f.readBytes()).joinToString("") {
                        "%02x".format(it)
                    }
                if (target.isFile && sha(target) == sums[file]) continue
                val url =
                    URI(
                            "https://raw.githubusercontent.com/google/material-design-icons/master/variablefont/MaterialSymbols$style%5BFILL,GRAD,opsz,wght%5D.ttf"
                        )
                        .toURL()
                val tmp = File(dir, "$file.part")
                url.openStream().use { input -> tmp.outputStream().use { input.copyTo(it) } }
                val got = sha(tmp)
                if (got != sums[file]) {
                    tmp.delete()
                    throw GradleException(
                        "$file: SHA-256 $got doesn't match SHA256SUMS (${sums[file]}); upstream changed: review and update the sums"
                    )
                }
                tmp.renameTo(target)
            }
        }
    }

abstract class PrepareScannerFixtures : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val compiledClasses: ConfigurableFileCollection

    @get:OutputDirectory abstract val outputDir: DirectoryProperty

    @TaskAction
    fun prepare() {
        val out = outputDir.get().asFile
        out.deleteRecursively()
        val appDir = File(out, "app-classes").apply { mkdirs() }
        val jarEntries = ArrayList<Pair<String, ByteArray>>()
        val aarEntries = ArrayList<Pair<String, ByteArray>>()

        for (root in compiledClasses.files) {
            if (!root.isDirectory) continue
            root
                .walkTopDown()
                .filter { it.isFile && it.extension == "class" }
                .forEach { file ->
                    val rel = file.relativeTo(root).invariantSeparatorsPath
                    if (!rel.startsWith("crow/symbols/fixtures/")) return@forEach
                    val bytes = file.readBytes()
                    when {
                        rel.contains("LibraryJarFixture") -> jarEntries += rel to bytes
                        rel.contains("LibraryAarFixture") -> aarEntries += rel to bytes
                        else -> {
                            val dest = File(appDir, rel)
                            dest.parentFile.mkdirs()
                            dest.writeBytes(bytes)
                        }
                    }
                }
        }
        require(jarEntries.isNotEmpty()) {
            "LibraryJarFixture.class not found in compiled test classes"
        }
        require(aarEntries.isNotEmpty()) {
            "LibraryAarFixture.class not found in compiled test classes"
        }

        fun zipBytes(entries: List<Pair<String, ByteArray>>): ByteArray {
            val bos = ByteArrayOutputStream()
            ZipOutputStream(bos).use { zos ->
                for ((name, bytes) in entries) {
                    zos.putNextEntry(ZipEntry(name))
                    zos.write(bytes)
                    zos.closeEntry()
                }
            }
            return bos.toByteArray()
        }

        File(out, "library-fixture.jar").writeBytes(zipBytes(jarEntries))
        File(out, "library-fixture.aar")
            .writeBytes(zipBytes(listOf("classes.jar" to zipBytes(aarEntries))))
    }
}

abstract class ScannerTestArgs : CommandLineArgumentProvider {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val scanResult: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val codepoints: RegularFileProperty

    override fun asArguments(): Iterable<String> =
        listOf(
            "-Dcrow.symbols.scanResult=${scanResult.get().asFile.absolutePath}",
            "-Dcrow.symbols.codepoints=${codepoints.get().asFile.absolutePath}",
        )
}

val prepareScannerFixtures =
    tasks.register<PrepareScannerFixtures>("prepareScannerFixtures") {
        compiledClasses.from(tasks.matching { it.name == "compileReleaseUnitTestKotlin" })
        outputDir.set(layout.buildDirectory.dir("scanner-fixtures"))
    }

@Suppress("UNCHECKED_CAST")
val scanTaskClass =
    extensions.extraProperties["scanSymbolBytecodeTaskClass"] as Class<out DefaultTask>
val scanScannerFixtures =
    tasks.register("scanScannerFixtures", scanTaskClass) {
        dependsOn(prepareScannerFixtures)
        val fixturesDir = prepareScannerFixtures.flatMap { it.outputDir }
        val cp = javaClass.getMethod("getClasspath").invoke(this) as ConfigurableFileCollection
        cp.from(fixturesDir.map { it.dir("app-classes") })
        cp.from(fixturesDir.map { it.file("library-fixture.jar") })
        cp.from(fixturesDir.map { it.file("library-fixture.aar") })
        val codepointsProp =
            javaClass.getMethod("getCodepoints").invoke(this) as RegularFileProperty
        codepointsProp.set(layout.projectDirectory.file("data/codepoints.txt"))
        @Suppress("UNCHECKED_CAST")
        val keptProp = javaClass.getMethod("getKeptSymbols").invoke(this) as ListProperty<String>
        keptProp.set(listOf("rounded:music_note", "outlined:Palette"))
        val outProp = javaClass.getMethod("getOutputFile").invoke(this) as RegularFileProperty
        outProp.set(layout.buildDirectory.file("scanner-test/scanned.txt"))
    }

tasks
    .withType<Test>()
    .matching { it.name == "testReleaseUnitTest" || it.name == "testDebugUnitTest" }
    .configureEach {
        dependsOn(scanScannerFixtures)
        val args =
            objects.newInstance<ScannerTestArgs>().apply {
                scanResult.set(layout.buildDirectory.file("scanner-test/scanned.txt"))
                codepoints.set(layout.projectDirectory.file("data/codepoints.txt"))
            }
        jvmArgumentProviders.add(args)
    }
