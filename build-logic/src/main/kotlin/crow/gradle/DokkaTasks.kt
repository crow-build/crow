package crow.gradle

import java.net.URI
import org.gradle.api.DefaultTask
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction

/**
 * Generates a Dokka module-documentation Markdown file (`# Module <name>`) from Gradle project
 * metadata so every module in the aggregated multi-module reference carries its description without
 * duplicating per-module Markdown files across the repository.
 */
@CacheableTask
abstract class GenerateDokkaModuleDocTask : DefaultTask() {
    @get:Input abstract val moduleName: Property<String>

    @get:Input abstract val moduleDescription: Property<String>

    @get:Input @get:Optional abstract val extraMarkdown: Property<String>

    @get:OutputFile abstract val outputFile: RegularFileProperty

    @TaskAction
    fun generate() {
        val file = outputFile.get().asFile
        file.parentFile.mkdirs()
        val body = buildString {
            appendLine("# Module ${moduleName.get()}")
            appendLine()
            appendLine(moduleDescription.get().trim())
            val extra = extraMarkdown.orNull?.trim()
            if (!extra.isNullOrEmpty()) {
                appendLine()
                appendLine(extra)
            }
        }
        file.writeText(body)
    }
}

/**
 * Builds a configuration-cache-safe source-link [URI] provider without capturing a Gradle script
 * instance in a lambda closure.
 */
public fun dokkaSourceLinkUri(
    sourceRepo: Provider<String>,
    sourceBranch: Provider<String>,
    moduleRelPath: String,
): Provider<URI> =
    sourceRepo.zip(sourceBranch) { repo, branch ->
        val cleanRepo = repo.trim().trim('/')
        val cleanBranch = branch.trim().trim('/')
        val cleanRel = moduleRelPath.trim('/')
        URI("https://github.com/$cleanRepo/tree/$cleanBranch/$cleanRel")
    }
