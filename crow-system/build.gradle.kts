plugins {
    alias(libs.plugins.android.library)
    id("crow.publish")
    id("crow.abi")
}

description =
    "Notifications, background work, exact alarms, foreground work, and process-level permission status for Crow."

android {
    namespace = "crow.system"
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
}

dependencies {
    api(project(":crow-signals"))
    api(project(":crow-runtime"))
    api(project(":crow-router"))
    // ShortcutIcon.Symbol takes a crow.ui.VectorSymbol.
    api(project(":crow-ui"))
    implementation(libs.kotlinx.coroutines.core)

    testImplementation(project(":crow-runtime-test"))
    testImplementation("org.robolectric:robolectric:4.18.1")
    testImplementation(kotlin("test-junit"))
}
