plugins {
    alias(libs.plugins.android.application)
}

// E2 (RFC §23.1): the generated catalog, compiled by the Crow compiler plugin.
android {
    namespace = "e2.app"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }
    defaultConfig {
        applicationId = "crow.bench.e2.crow"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1"
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfig = signingConfigs.getByName("debug")
        }
        // Release with R8 optimizations, but names kept so code size can be attributed by package.
        create("measure") {
            initWith(getByName("release"))
            proguardFile("measure.pro")
            matchingFallbacks += listOf("release")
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
