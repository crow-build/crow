plugins {
    `java-platform`
    id("crow.publish")
}

description = "Bill of Materials (BOM) aligning versions across all Crow library modules."

val crowVersion = providers.gradleProperty("crow.version").orElse("0.1.0").get()

dependencies {
    constraints {
        api("build.crow:crow-codegen:$crowVersion")
        api(project(":crow-signals"))
        api(project(":crow-compiler"))
        api(project(":crow-runtime"))
        api(project(":crow-runtime-test"))
        api(project(":crow-router"))
        api(project(":crow-image"))
        api(project(":crow-query"))
        api(project(":crow-store"))
        api(project(":crow-state"))
        api(project(":crow-color"))
        api(project(":crow-schema"))
        api(project(":crow-inject"))
        api(project(":crow-motion"))
        api(project(":crow-ui"))
        api(project(":crow-agent"))
        api(project(":crow-agent-android"))
        api(project(":crow-agent-bridge"))
        api(project(":crow-agent-ui"))
        api(project(":crow-ui-test"))
        api(project(":crow-build"))
        api(project(":crow-live"))
        api(project(":crow-live-android"))
        api(project(":crow-guide"))
        api(project(":crow-markdown"))
        api(project(":crow-genui"))
        api(project(":crow-media"))
        api(project(":crow-system"))
        api(project(":crow-material3"))
        api(project(":crow-lens"))
        api(project(":crow-lens-agent"))
        api(project(":crow-symbols"))
    }
}
