package crow.live

/**
 * Framed binary IPC protocol constants shared between `crow` CLI, `crow-daemon`, DevTools, and
 * Android `CrowDevAgent` over loopback TCP (`127.0.0.1:19876` via `adb forward`).
 */
public object LiveProtocol {
    // Client -> Android CrowDevAgent
    public const val CMD_RELOAD: Int = 2
    public const val CMD_HOT_RESTART: Int = 3
    public const val CMD_SNAPSHOT_PNG: Int = 7
    public const val CMD_DUMP_TREE: Int = 8
    public const val CMD_QUIT: Int = 9
    public const val CMD_INSPECT_TREE: Int = 10
    public const val CMD_HIT_TEST: Int = 11
    public const val CMD_INSPECT_GRAPH: Int = 12
    public const val CMD_TRACE_CAPTURE: Int = 13
    public const val CMD_ACT: Int = 14
    public const val CMD_SEMANTIC_SNAPSHOT: Int = 15
    public const val CMD_SEMANTIC_QUERY: Int = 16
    public const val CMD_SEMANTIC_ACT: Int = 17
    public const val CMD_RELOAD_CLASSES: Int = 18

    /**
     * New values for literals of running components, on the hot reload connection: answered like a
     * delta DEX, with a length and a JSON report. An older agent closes the connection instead.
     */
    public const val CMD_APPLY_LITERALS: Int = 19

    // Android CrowDevAgent -> Client
    public const val EVT_STATUS: Int = 102
    public const val EVT_TREE_DUMP: Int = 103
    public const val EVT_SNAPSHOT_OK: Int = 104
    public const val EVT_INSPECT_TREE: Int = 105
    public const val EVT_HIT_TEST: Int = 106
    public const val EVT_INSPECT_GRAPH: Int = 107
    public const val EVT_TRACE_DATA: Int = 108
    public const val EVT_ACT_RESULT: Int = 109
    public const val EVT_SEMANTIC_SNAPSHOT: Int = 110
    public const val EVT_SEMANTIC_QUERY: Int = 111
    public const val EVT_SEMANTIC_ACT_RESULT: Int = 112
    public const val EVT_RELOAD_CLASSES_RESULT: Int = 113
}
