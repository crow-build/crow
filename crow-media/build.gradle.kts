plugins {
    alias(libs.plugins.android.library)
    id("crow.publish")
    id("crow.abi")
}

description =
    "Declarative audio/video playback, seamless fullscreen, background MediaSession, and Picture-in-Picture for Crow."

android {
    namespace = "crow.media"
    compileSdk = 36
    defaultConfig {
        minSdk = 26
        consumerProguardFiles("consumer-rules.pro")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
}

androidComponents {
    beforeVariants(selector().withBuildType("release")) { variant ->
        variant.hostTests[com.android.build.api.variant.HostTestBuilder.UNIT_TEST_TYPE]?.enable =
            true
    }
}

kotlin {
    explicitApi()
    jvmToolchain(17)
    compilerOptions {
        optIn.add("crow.signals.GeneratedCodeApi")
    }
}

dependencies {
    api(project(":crow-signals"))
    api(project(":crow-runtime"))
    api(project(":crow-motion"))
    api(project(":crow-ui"))
    // Strictly hidden as implementation details behind Crow's signal-native CrowPlayer API (no
    // media3-ui).
    implementation(libs.media3.common)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.session)

    testImplementation(project(":crow-ui-test"))
    testImplementation(kotlin("test-junit"))
}

configurations
    .matching { it.name.startsWith("kotlinCompilerPluginClasspath") }
    .configureEach {
        dependencies.add(project.dependencies.project(":crow-compiler"))
    }
