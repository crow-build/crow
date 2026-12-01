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
    /** Launches `crow-daemon`, stdio MCP (`--mcp`), or stdio LSP (`--lsp`) blocking until exit. */
    @JvmStatic
    public fun main(args: Array<String>) {
        var crowHome = DaemonDiscovery.defaultCrowHome()
        var idleTimeoutMs = CrowDaemonConfig.defaultIdleTimeoutMs()
        var forceTcp = DaemonDiscovery.isWindows
        var mcpMode = false
        var lspMode = false
        var mcpProjectDir = File(".")
        var mcpHost = "127.0.0.1"
        var mcpPort = 19876

        var i = 0
        while (i < args.size) {
            when (val tok = args[i]) {
                "--mcp" -> mcpMode = true
                "--lsp" -> lspMode = true
                "--project" -> {
                    val v = args.getOrNull(++i) ?: error("Missing value for --project")
                    mcpProjectDir = File(v)
                }
                "--host" -> {
                    mcpHost = args.getOrNull(++i) ?: error("Missing value for --host")
                }
                "--port" -> {
                    val p = args.getOrNull(++i)?.toIntOrNull()
                    require(p != null && p in 1..65535) { "Invalid --port (expected 1..65535)" }
                    mcpPort = p
                }
                "--crow-home" -> {
                    val v = args.getOrNull(++i) ?: error("Missing value for --crow-home")
                    crowHome = File(v)
                }
                "--idle-minutes" -> {
                    val v = args.getOrNull(++i)?.toLongOrNull() ?: error("Invalid --idle-minutes")
                    idleTimeoutMs = v.coerceAtLeast(1L) * 60_000L
                }
                "--tcp" -> forceTcp = true
                else ->
                    if (tok.startsWith("--crow-home=")) {
                        crowHome = File(tok.substringAfter("="))
                    } else if (tok.startsWith("--idle-minutes=")) {
                        val v =
                            tok.substringAfter("=").toLongOrNull()
                                ?: error("Invalid --idle-minutes")
                        idleTimeoutMs = v.coerceAtLeast(1L) * 60_000L
                    } else if (tok.startsWith("--project=")) {
                        mcpProjectDir = File(tok.substringAfter("="))
                    } else if (tok.startsWith("--host=")) {
                        mcpHost = tok.substringAfter("=")
                    } else if (tok.startsWith("--port=")) {
                        val p = tok.substringAfter("=").toIntOrNull()
                        require(p != null && p in 1..65535) { "Invalid --port (expected 1..65535)" }
                        mcpPort = p
                    }
            }
            i++
        }

        if (lspMode) {
            val code =
                CrowLspServer(
                        defaultWorkspaceDir = mcpProjectDir,
                        asyncDiagnostics = true,
                    )
                    .serveStdio()
            // Exit explicitly: threads left behind by analyzed or tested user code must not keep a
            // closed session's JVM alive (lsp-mcp review #12).
            exitProcess(code)
        }

        if (mcpMode) {
            val validatedHost = LoopbackHostValidator.normalizeAndRequireLoopback(mcpHost)
            CrowMcpServer(
                    defaultProjectDir = mcpProjectDir,
                    defaultHost = validatedHost,
                    defaultPort = mcpPort,
                )
                .use { it.serveStdio() }
            // crow_test runs user @Test code in this JVM; a non-daemon thread it started would keep
            // the process alive forever after the client disconnects (lsp-mcp review #12).
            exitProcess(0)
        }

        val baseConfig =
            CrowDaemonConfig(
                crowHome = crowHome,
                idleTimeoutMs = idleTimeoutMs,
                forceTcp = forceTcp,
            )
        val server =
            CrowDaemonServer(
                baseConfig.copy(
                    projectScaffolder = { params ->
                        ProjectScaffolder.handleRpc(params, crowVersion = baseConfig.crowVersion)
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
