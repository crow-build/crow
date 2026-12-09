plugins {
    alias(libs.plugins.android.application)
}

// Splash measurement (docs/benchmarks/SPLASH.md): benchmarks/splash-crow's app on AndroidX
// core-splashscreen instead of Crow's splash. Same icon, background, hold and first screen.
android {
    namespace = "crow.bench.splash"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }
    defaultConfig {
        applicationId = "crow.bench.splash.androidx"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1"
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    jvmToolchain(17)
}

configurations
    .matching { it.name.startsWith("kotlinCompilerPluginClasspath") }
    .configureEach {
        dependencies.add(project.dependencies.project(":crow-compiler"))
    }

dependencies {
    implementation(project(":crow-ui"))
    implementation(libs.core.splashscreen)
}
