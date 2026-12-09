plugins {
    alias(libs.plugins.android.library)
    id("crow.publish")
    id("crow.abi")
}

description =
    "Optional Lens design-system styling for Crow agent UI components (AgentMessage, TraceRow, ReasoningBlock, ToolCallRow, TaskCard, ApprovalCard, MessageStatusIndicator)."

android {
    namespace = "crow.lens.agent"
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
    api(project(":crow-agent-ui"))
    api(project(":crow-genui"))
    api(project(":crow-lens"))
    api(project(":crow-markdown"))
    api(project(":crow-symbols"))
    api(project(":crow-ui"))

    testImplementation(project(":crow-ui-test"))
    testImplementation(kotlin("test-junit"))
}

configurations
    .matching { it.name.startsWith("kotlinCompilerPluginClasspath") }
    .configureEach {
        dependencies.add(project.dependencies.project(":crow-compiler"))
    }
