plugins {
    alias(libs.plugins.android.application)
}

// The Pokédex comparison app (benchmarks/pokedex): skydoves' pokedex-compose, rebuilt with Crow.
android {
    namespace = "crow.pokedex"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }
    defaultConfig {
        applicationId = "crow.pokedex"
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
    testOptions {
        unitTests.isIncludeAndroidResources = true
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
    implementation(project(":crow-inject"))
    implementation(project(":crow-ui"))
    implementation(project(":crow-material3"))
    implementation(project(":crow-query"))
    implementation(libs.androidx.palette)
    testImplementation(project(":crow-ui-test"))
    testImplementation(kotlin("test-junit"))
}
