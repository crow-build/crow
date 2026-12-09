package crow.live

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class WarmK2CompilerAndProtocolTest {
    @Test
    fun extractsCrowDiagnosticCodesFromCompilerMessages() {
        assertEquals(
            "CR1001",
            WarmK2Compiler.extractDiagnosticCode("[CR1001] Reactive read in one-time val"),
        )
        assertEquals(
            "CR2004",
            WarmK2Compiler.extractDiagnosticCode("  [CR2004] Cycle detected in @AppGraph"),
        )
        assertNull(WarmK2Compiler.extractDiagnosticCode("Unresolved reference: foo"))
    }

    @Test
    fun liveProtocolConstantsAreDistinct() {
        val commands =
            listOf(
                LiveProtocol.CMD_DUMP_TREE,
                LiveProtocol.CMD_SNAPSHOT_PNG,
                LiveProtocol.CMD_INSPECT_TREE,
                LiveProtocol.CMD_HIT_TEST,
                LiveProtocol.CMD_INSPECT_GRAPH,
                LiveProtocol.CMD_TRACE_CAPTURE,
                LiveProtocol.CMD_ACT,
                LiveProtocol.CMD_SEMANTIC_SNAPSHOT,
                LiveProtocol.CMD_SEMANTIC_QUERY,
                LiveProtocol.CMD_SEMANTIC_ACT,
            )
        val events =
            listOf(
                LiveProtocol.EVT_TREE_DUMP,
                LiveProtocol.EVT_SNAPSHOT_OK,
                LiveProtocol.EVT_INSPECT_TREE,
                LiveProtocol.EVT_HIT_TEST,
                LiveProtocol.EVT_INSPECT_GRAPH,
                LiveProtocol.EVT_TRACE_DATA,
                LiveProtocol.EVT_ACT_RESULT,
                LiveProtocol.EVT_SEMANTIC_SNAPSHOT,
                LiveProtocol.EVT_SEMANTIC_QUERY,
                LiveProtocol.EVT_SEMANTIC_ACT_RESULT,
            )
        assertEquals(commands.size, commands.toSet().size)
        assertEquals(events.size, events.toSet().size)
    }
}
