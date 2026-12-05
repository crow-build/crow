package crow.daemon

import crow.build.daemon.CrowDaemonConfig
import crow.build.daemon.CrowDaemonServer
import crow.build.daemon.DaemonDiscovery
import crow.build.live.LoopbackHostValidator
import crow.build.lsp.CrowLspServer
import crow.build.mcp.CrowMcpServer
import crow.build.templates.ProjectScaffolder
import java.io.File
import kotlin.system.exitProcess

/**
 * JVM entry point (`crow.daemon.CrowDaemonMain`) hosting the unified persistent `crow-daemon`,
 * stdio MCP server (`--mcp`), and stdio Crow Language Server (`--lsp`) driven by the native `crow`
 * CLI (`crow-cli/`), editors, DevTools, and coding agents (`BUILD.md`).
 */
public object CrowDaemonMain {
    internal enum class Mode {
        DAEMON,
        MCP,
        LSP,
    }

    internal data class ParsedArgs(
        val mode: Mode,
        val crowHome: File,
        val idleTimeoutMs: Long,
        val forceTcp: Boolean,
        val projectDir: File,
        val host: String,
        val port: Int,
    )

    internal class CliUsageException(message: String) : IllegalArgumentException(message)

    internal fun parseArgs(args: Array<String>): ParsedArgs {
        var crowHome = DaemonDiscovery.defaultCrowHome()
        var idleTimeoutMs = CrowDaemonConfig.defaultIdleTimeoutMs()
        var forceTcp = DaemonDiscovery.isWindows
        var mcpMode = false
        var lspMode = false
        var projectDir = File(".")
        var host = "127.0.0.1"
        var port = 19876

        var sawTcp = false
        var sawIdleMinutes = false
        var sawCrowHome = false
        var sawHost = false
        var sawPort = false
        var sawProject = false

        fun parsePort(raw: String): Int {
            val p =
                raw.toIntOrNull()
                    ?: throw CliUsageException("Invalid --port '$raw' (expected 1..65535)")
            if (p !in 1..65535) {
                throw CliUsageException("Invalid --port '$raw' (expected 1..65535)")
            }
            return p
        }

        fun parseIdleMinutes(raw: String): Long {
            val maxMinutes = Long.MAX_VALUE / 60_000L
            val v =
                raw.toLongOrNull()
                    ?: throw CliUsageException("Invalid --idle-minutes '$raw' (expected 1..$maxMinutes)")
            if (v < 1L || v > maxMinutes) {
                throw CliUsageException("Invalid --idle-minutes '$raw' (expected 1..$maxMinutes)")
            }
            return v * 60_000L
        }

        fun requireNonEmpty(flag: String, value: String?): String {
            if (value.isNullOrBlank()) {
                throw CliUsageException("Missing value for $flag")
            }
            return value
        }

        var i = 0
        while (i < args.size) {
            when (val tok = args[i]) {
                "--mcp" -> mcpMode = true
                "--lsp" -> lspMode = true
                "--tcp" -> {
                    forceTcp = true
                    sawTcp = true
                }
                "--project" -> {
                    projectDir = File(requireNonEmpty("--project", args.getOrNull(++i)))
                    sawProject = true
                }
                "--host" -> {
                    host = requireNonEmpty("--host", args.getOrNull(++i))
                    sawHost = true
                }
                "--port" -> {
                    port = parsePort(requireNonEmpty("--port", args.getOrNull(++i)))
                    sawPort = true
                }
                "--crow-home" -> {
                    crowHome = File(requireNonEmpty("--crow-home", args.getOrNull(++i)))
                    sawCrowHome = true
                }
                "--idle-minutes" -> {
                    idleTimeoutMs =
                        parseIdleMinutes(requireNonEmpty("--idle-minutes", args.getOrNull(++i)))
                    sawIdleMinutes = true
                }
                else ->
                    when {
                        tok.startsWith("--crow-home=") -> {
                            crowHome =
                                File(requireNonEmpty("--crow-home", tok.substringAfter("=")))
                            sawCrowHome = true
                        }
                        tok.startsWith("--idle-minutes=") -> {
                            idleTimeoutMs =
                                parseIdleMinutes(
                                    requireNonEmpty("--idle-minutes", tok.substringAfter("="))
                                )
                            sawIdleMinutes = true
                        }
                        tok.startsWith("--project=") -> {
                            projectDir =
                                File(requireNonEmpty("--project", tok.substringAfter("=")))
                            sawProject = true
                        }
                        tok.startsWith("--host=") -> {
                            host = requireNonEmpty("--host", tok.substringAfter("="))
                            sawHost = true
                        }
                        tok.startsWith("--port=") -> {
                            port = parsePort(requireNonEmpty("--port", tok.substringAfter("=")))
                            sawPort = true
                        }
                        else -> throw CliUsageException("Unknown argument '$tok'")
                    }
            }
            i++
        }

        if (mcpMode && lspMode) {
            throw CliUsageException("Conflicting modes: cannot pass both --mcp and --lsp")
        }

        val mode =
            when {
                lspMode -> Mode.LSP
                mcpMode -> Mode.MCP
                else -> Mode.DAEMON
            }

        when (mode) {
            Mode.DAEMON -> {
                if (sawHost || sawPort || sawProject) {
                    throw CliUsageException(
                        "--project, --host, and --port are only valid with --mcp or --lsp"
                    )
                }
            }
            Mode.LSP -> {
                if (sawHost || sawPort || sawTcp || sawIdleMinutes || sawCrowHome) {
                    throw CliUsageException(
                        "--host, --port, --tcp, --idle-minutes, and --crow-home are not valid with --lsp"
                    )
                }
            }
            Mode.MCP -> {
                if (sawTcp || sawIdleMinutes || sawCrowHome) {
                    throw CliUsageException(
                        "--tcp, --idle-minutes, and --crow-home are not valid with --mcp"
                    )
                }
                host =
                    try {
                        LoopbackHostValidator.normalizeAndRequireLoopback(host)
                    } catch (e: IllegalArgumentException) {
                        throw CliUsageException(e.message ?: "Invalid --host '$host'")
                    }
            }
        }

        return ParsedArgs(
            mode = mode,
            crowHome = crowHome,
            idleTimeoutMs = idleTimeoutMs,
            forceTcp = forceTcp,
            projectDir = projectDir,
            host = host,
            port = port,
        )
    }

    /** Launches `crow-daemon`, stdio MCP (`--mcp`), or stdio LSP (`--lsp`) blocking until exit. */
    @JvmStatic
    public fun main(args: Array<String>) {
        val opts =
            try {
                parseArgs(args)
            } catch (e: CliUsageException) {
                System.err.println("error: ${e.message}")
                exitProcess(2)
            }

        when (opts.mode) {
            Mode.LSP -> {
                val code =
                    CrowLspServer(
                            defaultWorkspaceDir = opts.projectDir,
                            asyncDiagnostics = true,
                        )
                        .serveStdio()
                // Exit explicitly: threads left behind by analyzed or tested user code must not
                // keep a closed session's JVM alive (lsp-mcp review #12).
                exitProcess(code)
            }
            Mode.MCP -> {
                CrowMcpServer(
                        defaultProjectDir = opts.projectDir,
                        defaultHost = opts.host,
                        defaultPort = opts.port,
                    )
                    .use { it.serveStdio() }
                // crow_test runs user @Test code in this JVM; a non-daemon thread it started would
                // keep the process alive forever after the client disconnects (lsp-mcp review #12).
                exitProcess(0)
            }
            Mode.DAEMON -> {
                val baseConfig =
                    CrowDaemonConfig(
                        crowHome = opts.crowHome,
                        idleTimeoutMs = opts.idleTimeoutMs,
                        forceTcp = opts.forceTcp,
                    )
                val server =
                    CrowDaemonServer(
                        baseConfig.copy(
                            projectScaffolder = { params ->
                                ProjectScaffolder.handleRpc(
                                    params,
                                    crowVersion = baseConfig.crowVersion,
                                )
                            }
                        )
                    )
                Runtime.getRuntime().addShutdownHook(Thread { server.stop() })
                server.startBlocking { info ->
                    println("CROW_DAEMON_READY:${info.transport}:${info.endpoint}:pid=${info.pid}")
                    System.out.flush()
                }
            }
        }
    }
}
