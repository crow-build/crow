plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    // File-based routing for the routes demo: src/main/routes becomes Routes and its table.
    id("build.crow.routes")
}

crowRoutes {
    packageName = "crow.bench.e1.routes"
}

// Material Symbols' variable fonts, subset to the symbols this app uses (docs/proposal/ICONS.md).
apply(from = rootProject.file("gradle/symbol-fonts.gradle.kts"))

android {
    namespace = "crow.bench.e1"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }
    defaultConfig {
        applicationId = "crow.bench.e1"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1"
    }
    flavorDimensions += "composer"
    productFlavors {
        // Compose's default gap-buffer slot table.
        create("gap") { dimension = "composer" }
        // Compose's link-table composer, which can only be enabled through R8 in release builds.
        create("link") {
            dimension = "composer"
            applicationIdSuffix = ".link"
            proguardFile("link-table.pro")
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
}

kotlin {
    jvmToolchain(17)
    compilerOptions {
        optIn.add("crow.signals.GeneratedCodeApi")
    }
}

// The "crow-compiled" screens are Crow source compiled by the Crow compiler plugin.
configurations
    .matching { it.name.startsWith("kotlinCompilerPluginClasspath") }
    .configureEach {
        dependencies.add(project.dependencies.project(":crow-compiler"))
    }

dependencies {
    implementation(project(":crow-ui"))
    implementation(project(":crow-inject")) // the file-routes demo's Screen holder
    implementation(project(":crow-material3")) // the optional design system, for the demo
    implementation(project(":crow-lens")) // the optional Liquid Glass design system, for the demo
    implementation(project(":crow-symbols"))
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.activity)
    implementation(libs.activity.compose)
    testImplementation(project(":crow-ui-test"))
    testImplementation(kotlin("test-junit"))
}

abstract class HeadlessRenderArgs : CommandLineArgumentProvider {
    @get:Input abstract val screen: Property<String>

    @get:Input abstract val outDir: Property<String>

    @get:Input @get:Optional abstract val widthDp: Property<String>

    @get:Input @get:Optional abstract val heightDp: Property<String>

    @get:Input @get:Optional abstract val density: Property<String>

    @get:Input @get:Optional abstract val frames: Property<String>

    override fun asArguments(): Iterable<String> = buildList {
        add("-Dcrow.headless.screen=${screen.get()}")
        add("-Dcrow.headless.outDir=${outDir.get()}")
        widthDp.orNull?.let { add("-Dcrow.headless.widthDp=$it") }
        heightDp.orNull?.let { add("-Dcrow.headless.heightDp=$it") }
        density.orNull?.let { add("-Dcrow.headless.density=$it") }
        frames.orNull?.let { add("-Dcrow.headless.frames=$it") }
    }
}

// Render a named demo screen (e.g. -Pscreen=gallery) to PNG + semantic tree dump without a device.
val headlessRender =
    tasks.register<Test>("headlessRender") {
        group = "verification"
        description =
            "Renders a named DemoScreen (-Pscreen=gallery|home|detail|form|feed) to PNG and a semantic tree dump without a device."
        val args =
            objects.newInstance<HeadlessRenderArgs>().apply {
                screen.set(providers.gradleProperty("screen").orElse("gallery"))
                outDir.set(
                    providers
                        .gradleProperty("outDir")
                        .orElse(
                            layout.buildDirectory.dir("headless").map { it.asFile.absolutePath }
                        )
                )
                widthDp.set(providers.gradleProperty("widthDp"))
                heightDp.set(providers.gradleProperty("heightDp"))
                density.set(providers.gradleProperty("density"))
                frames.set(providers.gradleProperty("frames"))
            }
        jvmArgumentProviders.add(args)
        filter {
            includeTestsMatching("crow.bench.e1.HeadlessScreenRenderer.renderScreen")
        }
        testLogging {
            showStandardStreams = true
        }
        outputs.upToDateWhen { false }
    }

afterEvaluate {
    val unitTest = tasks.named<Test>("testGapDebugUnitTest").get()
    headlessRender.configure {
        dependsOn(unitTest.taskDependencies.getDependencies(unitTest))
        classpath = unitTest.classpath
        testClassesDirs = unitTest.testClassesDirs
        workingDir = unitTest.workingDir
        if (unitTest.javaLauncher.isPresent) {
            javaLauncher.set(unitTest.javaLauncher)
        }
        systemProperties.putAll(unitTest.systemProperties)
        jvmArgs(unitTest.jvmArgs.orEmpty())
        unitTest.jvmArgumentProviders.forEach { provider ->
            if (provider !is HeadlessRenderArgs) {
                jvmArgumentProviders.add(provider)
            }
        }
    }
}
