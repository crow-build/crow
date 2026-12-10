plugins {
    alias(libs.plugins.android.application)
}

// Streaming markdown benchmark (docs/benchmarks/STREAM.md): frame times while a long assistant
// reply streams into a Lens chat list, the way Raven renders it (crow-lens-agent + crow-markdown).
android {
    namespace = "crow.bench.streammd"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }
    defaultConfig {
        applicationId = "crow.bench.streammd"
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
            // `-PstreamProfile` keeps names so simpleperf profiles read without a mapping file.
            if (providers.gradleProperty("streamProfile").isPresent) proguardFiles("profile.pro")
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
    implementation(project(":crow-lens"))
    implementation(project(":crow-lens-agent"))
    implementation(project(":crow-agent-ui"))
    implementation(project(":crow-markdown"))
    implementation(project(":crow-genui"))
}
