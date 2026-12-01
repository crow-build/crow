plugins {
    alias(libs.plugins.kotlin.jvm)
    id("crow.publish")
    id("crow.abi")
}

description =
    "Perceptual color math (OKLab/OKLCH), WCAG/APCA contrast solver, tonal palettes, and artwork palette extraction for Crow."

kotlin {
    explicitApi()
    jvmToolchain(17)
}

dependencies {
    testImplementation(kotlin("test"))
}
