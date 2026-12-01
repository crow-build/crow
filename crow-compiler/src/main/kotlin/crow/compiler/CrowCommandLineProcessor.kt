package crow.compiler

import org.jetbrains.kotlin.compiler.plugin.AbstractCliOption
import org.jetbrains.kotlin.compiler.plugin.CliOption
import org.jetbrains.kotlin.compiler.plugin.CommandLineProcessor
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.config.CompilerConfigurationKey

internal object CrowConfigKeys {
    val HOT_RELOAD: CompilerConfigurationKey<Boolean> =
        CompilerConfigurationKey.create("crow.hotReload")
}

/**
 * CLI option processor for the Crow compiler plugin.
 *
 * Supports `-P plugin:build.crow:hotReload=true` to emit dev-only hot-reload shells, visibility
 * widening, and declaration-keyed state hooks (completely disabled in release builds for zero
 * overhead).
 */
@OptIn(ExperimentalCompilerApi::class)
public class CrowCommandLineProcessor : CommandLineProcessor {
    override val pluginId: String = "build.crow"

    override val pluginOptions: Collection<AbstractCliOption> =
        listOf(
            CliOption(
                optionName = "hotReload",
                valueDescription = "<true|false>",
                description =
                    "Enable dev-mode Crow Live hot-reload shells and declaration-keyed state hooks.",
                required = false,
                allowMultipleOccurrences = false,
            )
        )

    override fun processOption(
        option: AbstractCliOption,
        value: String,
        configuration: CompilerConfiguration,
    ) {
        when (option.optionName) {
            "hotReload" -> configuration.put(CrowConfigKeys.HOT_RELOAD, value.toBoolean())
        }
    }
}
