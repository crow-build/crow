package crow.agent

import crow.schema.Schemas
import java.io.File
import java.lang.reflect.Modifier
import java.nio.file.Files
import java.util.jar.JarFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Off-device sink catalog test (`RAVEN-R8.md` review decision 2).
 *
 * Builds every [AgentTool] shipped by `crow-agent`, verifies via main-artifact class scanning that
 * no shipped [AgentTool] implementation is missing from the catalog, and enforces that:
 * 1. Every shipped tool has an explicit reviewed [ToolSinkClass] classification (`LocalOnly` vs
 *    `OffDeviceSink`), forcing a deliberate review decision whenever a new tool is added.
 * 2. Every tool classified as [ToolSinkClass.OffDeviceSink] (capable of sending data to any party
 *    other than the configured model provider) has `risk != ToolRisk.ReadOnly` so taint gating
 *    always pauses before data can leave the device.
 */
class ToolSinkCatalogTest {
    internal enum class ToolSinkClass {
        /** Stays strictly on-device (workspace files, local timers, local state). */
        LocalOnly,

        /**
         * Can transmit data to a party other than the configured model provider (OS intents,
         * notification replies, network/browser fetches, image-model prompts, cross-agent relays).
         * Must never be [ToolRisk.ReadOnly].
         */
        OffDeviceSink,
    }

    /**
     * Explicit reviewed classification for every [AgentTool] shipped by `crow-agent`.
     *
     * Adding a new tool to `crow-agent` requires adding it to [buildShippedTools] and classifying
     * it here. Any tool that can send data to a third party outside the configured model provider
     * MUST be [ToolSinkClass.OffDeviceSink] and MUST declare [ToolRisk.SideEffect] or
     * [ToolRisk.Destructive].
     */
    private val reviewedToolSinks: Map<String, ToolSinkClass> =
        linkedMapOf(
            // WorkspaceTools (all confined to the local workspace directory; in-process shell only).
            "read" to ToolSinkClass.LocalOnly,
            "write" to ToolSinkClass.LocalOnly,
            "edit" to ToolSinkClass.LocalOnly,
            "glob" to ToolSinkClass.LocalOnly,
            "grep" to ToolSinkClass.LocalOnly,
            "sh" to ToolSinkClass.LocalOnly,
            // TimerTools (local durable timer store only).
            "set_timer" to ToolSinkClass.LocalOnly,
            "list_timers" to ToolSinkClass.LocalOnly,
            "cancel_timer" to ToolSinkClass.LocalOnly,
            // IntentTools (hand model-chosen text and targets to other apps, RAVEN-R8.md §5).
            "set_alarm" to ToolSinkClass.OffDeviceSink,
            "set_countdown" to ToolSinkClass.OffDeviceSink,
            "insert_calendar_event" to ToolSinkClass.OffDeviceSink,
            "compose_email" to ToolSinkClass.OffDeviceSink,
            "share_text" to ToolSinkClass.OffDeviceSink,
            "dial_number" to ToolSinkClass.OffDeviceSink,
            "open_maps" to ToolSinkClass.OffDeviceSink,
            "open_app" to ToolSinkClass.OffDeviceSink,
            "open_settings" to ToolSinkClass.OffDeviceSink,
            // DeviceDataTools (local phone reads; send nothing off-device themselves, RAVEN-R8.md decision 10A).
            "get_location" to ToolSinkClass.LocalOnly,
            "search_contacts" to ToolSinkClass.LocalOnly,
            "list_calendar_events" to ToolSinkClass.LocalOnly,
            // NotificationTools (reads/triage stay local or use the configured model provider;
            // reply_notification sends an inline reply to another party, RAVEN-R8.md decisions 2 & 3).
            "list_notifications" to ToolSinkClass.LocalOnly,
            "triage_notifications" to ToolSinkClass.LocalOnly,
            "read_notification" to ToolSinkClass.LocalOnly,
            "reply_notification" to ToolSinkClass.OffDeviceSink,
            // InterAgentTools (cross-raven inbox relay, RAVEN-R8.md §7 & decision 2).
            "send_to_raven" to ToolSinkClass.OffDeviceSink,
            // WebSearchTools (the query goes to a search engine, and each search costs money).
            "web_search" to ToolSinkClass.OffDeviceSink,
        )

    private fun buildShippedTools(): List<AgentTool<*>> {
        val dir = Files.createTempDirectory("crow-sink-catalog").toFile().apply { deleteOnExit() }
        val userFile = File(dir, "USER.md").apply { writeText("User notes") }
        val workspace = File(dir, "workspace").apply { mkdirs() }
        val workspaceTools =
            WorkspaceTools(
                root = workspace,
                userFile = userFile,
                canWriteUser = true,
                shell = true,
            ).all()
        val timerTools =
            TimerTools(
                agentId = "catalog-agent",
                store = FileTimerStore(AgentDirectory(dir)),
            ).all()
        val intentTools =
            IntentTools(
                object : IntentBackend {
                    override val isForeground: Boolean = true

                    override suspend fun launch(request: IntentRequest): IntentLaunch = IntentLaunch.Opened()
                }
            ).all()
        val deviceDataTools =
            DeviceDataTools(
                location =
                    object : LocationBackend {
                        override suspend fun currentLocation(precision: LocationPrecision): LocationOutcome =
                            LocationOutcome.Unavailable
                    },
                contacts =
                    object : ContactsBackend {
                        override suspend fun search(query: String, limit: Int): ContactsOutcome =
                            ContactsOutcome.Found(emptyList())
                    },
                calendar =
                    object : CalendarBackend {
                        override suspend fun listEvents(
                            fromMillis: Long,
                            toMillis: Long,
                            limit: Int,
                        ): CalendarOutcome = CalendarOutcome.Found(emptyList())
                    },
            ).all()
        val notificationTools =
            NotificationTools(
                backend =
                    object : NotificationBackend {
                        override suspend fun list(
                            appFilter: String?,
                            sinceMillis: Long?,
                            limit: Int,
                        ): NotificationListOutcome = NotificationListOutcome.Found(emptyList())

                        override suspend fun read(ids: List<String>): NotificationReadOutcome =
                            NotificationReadOutcome.Found(emptyList())

                        override suspend fun reply(id: String, text: String): NotificationReplyOutcome =
                            NotificationReplyOutcome.NotActive
                    }
            ).all()
        val interAgentTools =
            InterAgentTools(
                currentAgentId = "catalog-agent",
                relay = RavenRelay { _, _ -> RavenRelayOutcome.Delivered("Other") },
            ).all()
        val webSearchTools =
            WebSearchTools(OpenRouterWebSearch(apiKeyProvider = { "" }, model = "test/model")).all()
        return workspaceTools + timerTools + intentTools + deviceDataTools + notificationTools + interAgentTools +
            webSearchTools
    }

    @Test
    fun allShippedCrowAgentToolsAreCatalogedAndEveryOffDeviceSinkIsNotReadOnly() {
        val shipped = buildShippedTools()

        // 1. Ensure no concrete AgentTool implementation in crow-agent's main classes was omitted.
        val discoveredClasses = discoverShippedAgentToolClasses()
        val instantiatedClasses = shipped.map { it.javaClass.name }.toSet()
        assertEquals(
            discoveredClasses,
            instantiatedClasses,
            "Every concrete AgentTool class in crow-agent must be instantiated in ToolSinkCatalogTest.buildShippedTools() " +
                "and explicitly classified in reviewedToolSinks.",
        )

        // 2. Enforce exhaustive classification and the off-device sink risk invariant.
        verifySinkCatalog(shipped, reviewedToolSinks)
    }

    @Test
    fun sinkCatalogEnforcementRejectsReadOnlyOffDeviceSinkAndUnclassifiedTools() {
        val emptySchema = Schemas.objectOf<Unit> { construct {} }
        fun stubTool(name: String, risk: ToolRisk): AgentTool<Unit> =
            object : AgentTool<Unit> {
                override val name: String = name
                override val description: String = "Stub $name"
                override val parameters = emptySchema
                override val risk: ToolRisk = risk

                override suspend fun execute(args: Unit, context: ToolCallContext) =
                    ToolExecutionResult("ok", provenance = Provenance.Trusted)
            }

        // An OffDeviceSink marked ReadOnly MUST fail.
        val readOnlySink = stubTool("reply_notification", ToolRisk.ReadOnly)
        val err =
            assertFailsWith<AssertionError> {
                verifySinkCatalog(
                    tools = listOf(readOnlySink),
                    classification = mapOf("reply_notification" to ToolSinkClass.OffDeviceSink),
                )
            }
        assertTrue("reply_notification" in err.message.orEmpty())
        assertTrue("ReadOnly" in err.message.orEmpty())

        // An OffDeviceSink marked SideEffect or Destructive passes.
        verifySinkCatalog(
            tools =
                listOf(
                    stubTool("open_maps", ToolRisk.SideEffect),
                    stubTool("reply_notification", ToolRisk.Destructive),
                ),
            classification =
                mapOf(
                    "open_maps" to ToolSinkClass.OffDeviceSink,
                    "reply_notification" to ToolSinkClass.OffDeviceSink,
                ),
        )

        // An unclassified tool MUST fail (forces a review decision when adding new tools).
        val unreviewed = stubTool("new_mystery_tool", ToolRisk.ReadOnly)
        val unreviewedErr =
            assertFailsWith<AssertionError> {
                verifySinkCatalog(tools = listOf(unreviewed), classification = emptyMap())
            }
        assertTrue("new_mystery_tool" in unreviewedErr.message.orEmpty())
    }

    private fun verifySinkCatalog(
        tools: List<AgentTool<*>>,
        classification: Map<String, ToolSinkClass>,
    ) {
        val byName = LinkedHashMap<String, AgentTool<*>>()
        for (tool in tools) {
            if (tool.name in byName) {
                throw AssertionError("Duplicate tool name in catalog: '${tool.name}'")
            }
            byName[tool.name] = tool
        }

        val unclassified = byName.keys - classification.keys
        if (unclassified.isNotEmpty()) {
            throw AssertionError(
                "Unclassified crow-agent tool(s): $unclassified. " +
                    "Classify each explicitly as LocalOnly or OffDeviceSink in ToolSinkCatalogTest."
            )
        }

        val stale = classification.keys - byName.keys
        if (stale.isNotEmpty()) {
            throw AssertionError(
                "Stale tool classification(s) not present in shipped catalog: $stale."
            )
        }

        val violations = ArrayList<String>()
        for ((name, sinkClass) in classification) {
            val tool = byName.getValue(name)
            if (sinkClass == ToolSinkClass.OffDeviceSink && tool.risk == ToolRisk.ReadOnly) {
                violations +=
                    "Off-device sink tool '$name' has risk=ToolRisk.ReadOnly; " +
                        "every off-device sink must be ToolRisk.SideEffect or ToolRisk.Destructive."
            }
        }
        if (violations.isNotEmpty()) {
            throw AssertionError(violations.joinToString("\n"))
        }
    }

    private fun discoverShippedAgentToolClasses(): Set<String> {
        val location =
            AgentTool::class.java.protectionDomain.codeSource?.location
                ?: error("Could not resolve crow-agent main classes location")
        val root = File(location.toURI())
        val loader = AgentTool::class.java.classLoader
        val classNames = ArrayList<String>()

        if (root.isDirectory) {
            val pkgDir = File(root, "crow/agent")
            if (pkgDir.isDirectory) {
                pkgDir.walkTopDown().filter { it.isFile && it.name.endsWith(".class") }.forEach { f ->
                    val rel = f.relativeTo(root).path.removeSuffix(".class").replace(File.separatorChar, '.')
                    classNames += rel
                }
            }
        } else if (root.isFile && root.name.endsWith(".jar")) {
            JarFile(root).use { jar ->
                val entries = jar.entries()
                while (entries.hasMoreElements()) {
                    val name = entries.nextElement().name
                    if (name.startsWith("crow/agent/") && name.endsWith(".class")) {
                        classNames += name.removeSuffix(".class").replace('/', '.')
                    }
                }
            }
        } else {
            error("Unexpected crow-agent code source: $root")
        }

        val out = LinkedHashSet<String>()
        for (name in classNames) {
            val cls = Class.forName(name, false, loader)
            val mods = cls.modifiers
            if (
                AgentTool::class.java.isAssignableFrom(cls) &&
                    !cls.isInterface &&
                    !Modifier.isAbstract(mods)
            ) {
                out += cls.name
            }
        }
        return out
    }
}
