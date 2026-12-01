plugins {
    alias(libs.plugins.android.library)
    id("crow.publish")
    id("crow.abi")
}

description = "Reactive tips with rules, inline tips, and cross-route spotlight tours for Crow."

android {
    namespace = "crow.guide"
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
    api(project(":crow-router"))
    api(libs.kotlinx.coroutines.core)

    testImplementation(project(":crow-ui-test"))
    testImplementation(kotlin("test-junit"))
}

configurations
    .matching { it.name.startsWith("kotlinCompilerPluginClasspath") }
    .configureEach {
        dependencies.add(project.dependencies.project(":crow-compiler"))
    }
