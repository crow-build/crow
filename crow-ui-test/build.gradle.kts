plugins {
    alias(libs.plugins.android.library)
    id("crow.publish")
    id("crow.abi")
}

description =
    "Headless Robolectric test harness, deterministic frame stepping, and PNG rendering for Crow UI."

// Shared headless test harness for Crow UI modules and apps: mounts @Ui screens in a real
// CrowView under Robolectric with deterministic frame stepping, tree dumps, PNG rendering
// and scripted input. Consumed as `testImplementation(project(":crow-ui-test"))`.
android {
    namespace = "crow.ui.testing"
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

// AGP 9 disables release unit tests by default; enable them so :crow-ui-test:testReleaseUnitTest
// works.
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
    api(project(":crow-runtime-test"))
    api(project(":crow-ui"))
    api(project(":crow-agent-bridge"))
    implementation(libs.kotlinx.coroutines.core)
    api("org.robolectric:robolectric:4.18.1")
    api("androidx.test:core:1.7.0")

    testImplementation(kotlin("test-junit"))
}

// `headless(..., content: @Ui () -> Unit)` lowers its @Ui lambda parameter with the Crow
// compiler plugin so cross-module tests call the transformed signature.
configurations
    .matching { it.name.startsWith("kotlinCompilerPluginClasspath") }
    .configureEach {
        dependencies.add(project.dependencies.project(":crow-compiler"))
    }
