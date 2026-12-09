plugins {
    alias(libs.plugins.android.application)
}

// Right-to-left text cost (docs/benchmarks/TEXT-RTL.md): frame times while 40 single-line labels
// get new text every frame, in Latin, Arabic and Hebrew, and in Latin forced off the fast path.
android {
    namespace = "crow.bench.textrtl"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }
    defaultConfig {
        applicationId = "crow.bench.textrtl"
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
}
