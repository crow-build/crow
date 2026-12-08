plugins {
    alias(libs.plugins.android.library)
    id("crow.publish")
    id("crow.abi")
}

description =
    "Android-hosted always-on agent runtime for Crow: per-agent durable queues, foreground service management, crash/force-stop recovery, and thermal power gating."

android {
    namespace = "crow.agent.android"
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
}

dependencies {
    api(project(":crow-agent"))
    api(project(":crow-store"))
    api(project(":crow-system"))
    api(project(":crow-signals"))
    api(project(":crow-runtime"))
    implementation(libs.kotlinx.coroutines.core)

    testImplementation(project(":crow-runtime-test"))
    testImplementation(project(":crow-ui"))
    testImplementation("org.robolectric:robolectric:4.18.1")
    testImplementation(kotlin("test-junit"))
}
