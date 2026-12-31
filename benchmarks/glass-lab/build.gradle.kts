plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// The symbols of ComponentsActivity and TabsActivity as fonts, filled and weighted like an app's.
apply(from = rootProject.file("gradle/symbol-fonts.gradle.kts"))

// Glass Lab benchmark app (docs/benchmarks/GLASS.md):
// Compares Crow's Liquid Glass against HooshOne, Kyant's Backdrop, Haze, and Cloudy on the
// same 400-row scrolling scene under six glass surfaces.
android {
    namespace = "crow.bench.glasslab"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }
    defaultConfig {
        applicationId = "crow.bench.glasslab"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1"
    }
    flavorDimensions += "library"
    productFlavors {
        create("crow") {
            dimension = "library"
            applicationIdSuffix = ".crow"
            resValue("string", "app_name", "GlassLab Crow")
        }
        create("hooshone") {
            dimension = "library"
            applicationIdSuffix = ".hooshone"
            resValue("string", "app_name", "GlassLab HooshOne")
        }
        create("kyant") {
            dimension = "library"
            applicationIdSuffix = ".kyant"
            resValue("string", "app_name", "GlassLab Kyant")
        }
        create("haze") {
            dimension = "library"
            applicationIdSuffix = ".haze"
            resValue("string", "app_name", "GlassLab Haze")
        }
        create("cloudy") {
            dimension = "library"
            applicationIdSuffix = ".cloudy"
            resValue("string", "app_name", "GlassLab Cloudy")
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    buildFeatures {
        resValues = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    jvmToolchain(17)
    compilerOptions {
        optIn.add("crow.signals.GeneratedCodeApi")
    }
}

// Only the Crow flavor compiles @Ui code with crow-compiler.
configurations
    .matching {
        it.name.startsWith("kotlinCompilerPluginClasspath") &&
            it.name.contains("Crow", ignoreCase = true)
    }
    .configureEach {
        dependencies.add(project.dependencies.project(":crow-compiler"))
    }

dependencies {
    "crowImplementation"(project(":crow-ui"))
    "crowImplementation"(project(":crow-lens")) // TabsActivity
    "crowImplementation"(project(":crow-symbols"))
    // Satisfies the Compose compiler plugin applied to the module without packaging Compose in
    // Crow's APK.
    "crowCompileOnly"(platform(libs.compose.bom))
    "crowCompileOnly"(libs.compose.runtime)

    // Non-Crow flavors share Compose UI + Foundation + Activity; each pulls only its own glass lib.
    val composeFlavors = listOf("hooshone", "kyant", "haze", "cloudy")
    for (flavor in composeFlavors) {
        val cfg = "${flavor}Implementation"
        add(cfg, platform(libs.compose.bom))
        add(cfg, libs.compose.ui)
        add(cfg, libs.compose.foundation)
        add(cfg, libs.activity)
        add(cfg, "androidx.activity:activity-compose:${libs.versions.activity.get()}")
    }

    // Pinned latest stable versions for glass-lab comparison flavors.
    "kyantImplementation"("io.github.kyant0:backdrop:2.0.1")
    "hazeImplementation"("dev.chrisbanes.haze:haze:2.1.0")
    "hazeImplementation"("dev.chrisbanes.haze:haze-blur:2.1.0")
    "cloudyImplementation"("com.github.skydoves:cloudy:0.7.1")
}
