import crow.gradle.GenerateDokkaModuleDocTask
import crow.gradle.dokkaSourceLinkUri
import org.jetbrains.dokka.gradle.engine.parameters.VisibilityModifier

plugins {
    id("org.jetbrains.dokka")
}

val isRoot = project == rootProject
val moduleNameValue = if (isRoot) "Crow" else project.name
val moduleDocFile = layout.buildDirectory.file("generated/dokka/MODULE.md")

val generateDokkaModuleDoc =
    tasks.register<GenerateDokkaModuleDocTask>("generateDokkaModuleDoc") {
        group = "documentation"
        description = "Generates MODULE.md from project metadata for Dokka."
        moduleName.set(moduleNameValue)
        moduleDescription.set(
            if (isRoot) {
                "API reference for Crow's published library modules: fine-grained reactive signals, " +
                    "pure-JVM UI runtime, router, image engine, server-state query cache, reactive store, " +
                    "schema validation, dependency injection, motion, Android Crow UI renderer, headless test " +
                    "harness, zero-Gradle build engine, and optional design-system skins."
            } else {
                "Crow UI framework module: $moduleNameValue."
            }
        )
        if (moduleNameValue == "crow-symbols") {
            extraMarkdown.set(
                """
                ## Generated Material Symbols catalog

                This module also generates **3,893 Material Symbols** in three variable-font styles,
                available as lazy extension properties on `Symbols.Rounded`, `Symbols.Outlined`, and
                `Symbols.Sharp` under the following packages (suppressed from individual API pages to
                keep the reference concise):

                - `crow.symbols.rounded` — Material Symbols Rounded (`Symbols.Rounded.<Name>`)
                - `crow.symbols.outlined` — Material Symbols Outlined (`Symbols.Outlined.<Name>`)
                - `crow.symbols.sharp` — Material Symbols Sharp (`Symbols.Sharp.<Name>`)

                Import any symbol by its PascalCase name (for example,
                `import crow.symbols.rounded.Home` and pass `Symbols.Rounded.Home` to `Icon`).
                Release builds with R8 retain only the symbols your app references. Use
                [KeepSymbols][crow.symbols.KeepSymbols] when looking up symbols dynamically.
                """
                    .trimIndent()
            )
        }
        outputFile.set(moduleDocFile)
    }

if (!isRoot) {
    // Each module sets `description = "..."` after its `plugins {}` block; copy the final string
    // into
    // the task input once evaluated so no Project reference leaks into the configuration cache.
    afterEvaluate {
        val resolvedDescription =
            project.description?.takeIf { it.isNotBlank() }
                ?: "Crow UI framework module: $moduleNameValue."
        generateDokkaModuleDoc.configure {
            moduleDescription.set(resolvedDescription)
        }
    }
}

val moduleDocOutput = generateDokkaModuleDoc.flatMap { it.outputFile }
val dokkaVersion = providers.gradleProperty("crow.version")
val dokkaCustomCss = rootProject.layout.projectDirectory.file("site/dokka/crow-dokka.css")
val dokkaLogoAsset = rootProject.layout.projectDirectory.file("docs/brand/crow-dark.svg")

dokka {
    moduleName.set(moduleNameValue)
    moduleVersion.set(dokkaVersion)

    pluginsConfiguration.html {
        customStyleSheets.from(dokkaCustomCss)
        customAssets.from(dokkaLogoAsset)
    }

    dokkaPublications.html {
        includes.from(moduleDocOutput)
        // A KDoc link Dokka can't resolve renders as plain text in the API reference: fail the
        // build instead of shipping broken links (13 had piled up by 0.1.0-rc.5).
        failOnWarning.set(true)
    }

    if (!isRoot) {
        val sourceRepo = providers.gradleProperty("crow.sourceRepo").orElse("crow-build/crow")
        val sourceBranch = providers.gradleProperty("crow.sourceBranch").orElse("main")
        val moduleRelPath =
            project.projectDir.relativeTo(rootProject.projectDir).invariantSeparatorsPath
        val remoteSourceUri = dokkaSourceLinkUri(sourceRepo, sourceBranch, moduleRelPath)
        val projectDirRef = project.layout.projectDirectory
        val generatedSymbolsDir =
            if (moduleNameValue == "crow-symbols") {
                layout.buildDirectory.dir("generated/symbols")
            } else {
                null
            }

        dokkaSourceSets.configureEach {
            includes.from(moduleDocOutput)
            documentedVisibilities.set(
                setOf(
                    VisibilityModifier.Public,
                    VisibilityModifier.Protected,
                )
            )
            suppressAnnotatedWith.add("kotlin.PublishedApi")

            sourceLink {
                localDirectory.set(projectDirRef)
                remoteUrl.set(remoteSourceUri)
                remoteLineSuffix.set("#L")
            }

            if (generatedSymbolsDir != null) {
                // Skip analyzing and documenting the 11,679 generated Material Symbols getters;
                // they are summarized in MODULE.md above while Symbols and KeepSymbols remain
                // documented.
                suppressedFiles.from(generatedSymbolsDir)
                perPackageOption {
                    matchingRegex.set("""crow\.symbols\.(rounded|outlined|sharp)""")
                    suppress.set(true)
                }
            }
        }
    }
}
