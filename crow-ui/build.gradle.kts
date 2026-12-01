plugins {
    alias(libs.plugins.android.library)
    id("crow.publish")
    id("crow.abi")
}

description =
    "Crow UI Android-native retained renderer, layout engine, modifiers, shaders, and headless components."

android {
    namespace = "crow.ui"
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
        optIn.add("crow.ui.node.InternalUiTestApi")
    }
}

dependencies {
    api(project(":crow-signals"))
    api(project(":crow-runtime"))
    api(project(":crow-router"))
    api(project(":crow-image"))
    api(project(":crow-motion"))
    api(project(":crow-store"))

    testImplementation(project(":crow-ui-test"))
    testImplementation(kotlin("test-junit"))
}

configurations
    .matching { it.name.startsWith("kotlinCompilerPluginClasspath") }
    .configureEach {
        dependencies.add(project.dependencies.project(":crow-compiler"))
    }
