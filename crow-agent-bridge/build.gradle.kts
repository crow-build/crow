plugins {
    alias(libs.plugins.android.library)
    id("crow.publish")
    id("crow.abi")
}

description =
    "In-process semantic agent bridge for Crow UI: snapshots, Unicode-aware target resolution, policy gating, read-back, redaction, and audit."

android {
    namespace = "crow.agent.bridge"
    compileSdk = 36
    defaultConfig {
        minSdk = 26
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
    api(project(":crow-ui"))
    api(project(":crow-schema"))
    api(libs.kotlinx.coroutines.core)

    testImplementation("org.robolectric:robolectric:4.18.1")
    testImplementation("androidx.test:core:1.7.0")
    testImplementation(kotlin("test-junit"))
}

configurations
    .matching { it.name.startsWith("kotlinCompilerPluginClasspath") }
    .configureEach {
        dependencies.add(project.dependencies.project(":crow-compiler"))
    }
