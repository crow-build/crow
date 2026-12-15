package crow.build.daemon

import java.io.File

/**
 * Host memory profile governing `crow-daemon` and forked worker JVM flags, job serialization,
 * checkpoint-before-fork, and idle exit (`docs/proposal/AGENTIC-CLOUD.md §5.4`).
 *
 * Detection reads cgroup v2 `memory.max`, cgroup v1 `memory.limit_in_bytes`, and `/proc/meminfo`
 * `MemTotal`, taking the smallest positive finite value. Hosts at or below
 * [MemoryProfile.SMALL_THRESHOLD_BYTES] (2.5 GiB) select [MemoryProfileKind.SMALL] with two tiers:
 * - [SmallTier.ONE_GIB] (≤ 1.5 GiB)
 * - [SmallTier.TWO_GIB] (> 1.5 GiB and ≤ 2.5 GiB)
 *
 * `CROW_MEMORY_PROFILE` (`small`, `small-1g`, `small-2g`, `standard`) overrides auto-detection.
 */
public enum class MemoryProfileKind {
    STANDARD,
    SMALL,
}

/** Memory tier inside [MemoryProfileKind.SMALL]. */
public enum class SmallTier {
    ONE_GIB,
    TWO_GIB,
}

/** Resolved memory profile and tier for the current daemon or test harness. */
public data class ResolvedMemoryProfile(
    public val kind: MemoryProfileKind,
    public val smallTier: SmallTier? = null,
    public val detectedBytes: Long? = null,
) {
    /** Whether the small-machine budget rules apply. */
    public val isSmall: Boolean
        get() = kind == MemoryProfileKind.SMALL

    /** Stable label (`standard`, `small-1g`, `small-2g`). */
    public val label: String
        get() =
            when (kind) {
                MemoryProfileKind.STANDARD -> "standard"
                MemoryProfileKind.SMALL ->
                    when (smallTier) {
                        SmallTier.ONE_GIB -> "small-1g"
                        SmallTier.TWO_GIB,
                        null -> "small-2g"
                    }
            }
}

/**
 * Memory-profile detection and pinned JVM flag builders shared across `crow-daemon`,
 * `HeadlessWorker`, forked R8, and `bundletool`.
 */
public object MemoryProfile {
    /** 2.5 GiB threshold below or at which the `small` profile activates. */
    public const val SMALL_THRESHOLD_BYTES: Long = 2_684_354_560L // 2560 MiB

    /** 1.5 GiB boundary separating the 1 GiB and 2 GiB tiers inside `small`. */
    public const val ONE_GIB_TIER_THRESHOLD_BYTES: Long = 1_610_612_736L // 1536 MiB

    /** Default idle timeout in `small` profile: 15 minutes. */
    public const val SMALL_DEFAULT_IDLE_MINUTES: Long = 15L

    /** Default idle timeout in `standard` profile: 30 minutes. */
    public const val STANDARD_DEFAULT_IDLE_MINUTES: Long = 30L

    // Sentinels above 1 PiB in cgroup v1 memory.limit_in_bytes indicate "unlimited".
    private const val UNLIMITED_SENTINEL_BYTES: Long = 1L shl 50

    /** Resolves the active profile from system properties, environment, and Linux memory limits. */
    public fun current(): ResolvedMemoryProfile =
        resolve(
            profileOverride =
                System.getProperty("crow.memory.profile")?.takeIf { it.isNotBlank() }
                    ?: System.getenv("CROW_MEMORY_PROFILE")?.takeIf { it.isNotBlank() },
            tierOverride = System.getProperty("crow.memory.tier")?.takeIf { it.isNotBlank() },
            detectedBytes =
                System.getenv("CROW_MEMORY_BYTES")?.toLongOrNull()?.takeIf { it > 0L }
                    ?: detectHostMemoryBytes(),
        )

    /**
     * Pure resolver over explicit override strings and [detectedBytes] for deterministic unit
     * testing.
     */
    public fun resolve(
        profileOverride: String? = null,
        tierOverride: String? = null,
        detectedBytes: Long? = null,
    ): ResolvedMemoryProfile {
        val raw = profileOverride?.trim()?.lowercase()
        return when (raw) {
            "standard",
            "default",
            "off" -> ResolvedMemoryProfile(MemoryProfileKind.STANDARD, null, detectedBytes)
            "small-1g",
            "1g" ->
                ResolvedMemoryProfile(MemoryProfileKind.SMALL, SmallTier.ONE_GIB, detectedBytes)
            "small-2g",
            "2g" ->
                ResolvedMemoryProfile(MemoryProfileKind.SMALL, SmallTier.TWO_GIB, detectedBytes)
            "small" -> {
                val tier =
                    when (tierOverride?.trim()?.lowercase()) {
                        "1g",
                        "small-1g" -> SmallTier.ONE_GIB
                        "2g",
                        "small-2g" -> SmallTier.TWO_GIB
                        else ->
                            if (
                                detectedBytes != null &&
                                    detectedBytes <= ONE_GIB_TIER_THRESHOLD_BYTES
                            ) {
                                SmallTier.ONE_GIB
                            } else {
                                SmallTier.TWO_GIB
                            }
                    }
                ResolvedMemoryProfile(MemoryProfileKind.SMALL, tier, detectedBytes)
            }
            else -> {
                if (detectedBytes != null && detectedBytes in 1L..SMALL_THRESHOLD_BYTES) {
                    val tier =
                        if (detectedBytes <= ONE_GIB_TIER_THRESHOLD_BYTES) {
                            SmallTier.ONE_GIB
                        } else {
                            SmallTier.TWO_GIB
                        }
                    ResolvedMemoryProfile(MemoryProfileKind.SMALL, tier, detectedBytes)
                } else {
                    ResolvedMemoryProfile(MemoryProfileKind.STANDARD, null, detectedBytes)
                }
            }
        }
    }

    /**
     * Detects host/container memory limit in bytes from cgroup v2 `memory.max`, cgroup v1
     * `memory.limit_in_bytes`, and `/proc/meminfo` `MemTotal`, taking the smallest finite value.
     */
    public fun detectHostMemoryBytes(
        cgroupV2File: File = File("/sys/fs/cgroup/memory.max"),
        cgroupV1File: File = File("/sys/fs/cgroup/memory/memory.limit_in_bytes"),
        memInfoFile: File = File("/proc/meminfo"),
    ): Long? {
        val candidates = ArrayList<Long>(3)
        parseCgroupLimit(cgroupV2File)?.let(candidates::add)
        parseCgroupLimit(cgroupV1File)?.let(candidates::add)
        parseMemInfoTotal(memInfoFile)?.let(candidates::add)
        return candidates.minOrNull()
    }

    /** Pinned JVM flags for `crow-daemon` under [profile]. */
    public fun daemonJvmFlags(profile: ResolvedMemoryProfile): List<String> =
        when (profile.kind) {
            MemoryProfileKind.STANDARD -> listOf("-Dcrow.memory.profile=standard")
            MemoryProfileKind.SMALL ->
                when (profile.smallTier) {
                    SmallTier.ONE_GIB ->
                        listOf(
                            "-XX:+UseSerialGC",
                            "-Xmx320m",
                            "-XX:MaxMetaspaceSize=128m",
                            "-XX:ReservedCodeCacheSize=64m",
                            "-Xss512k",
                            "-XX:CICompilerCount=2",
                            "-Dcrow.memory.profile=small",
                            "-Dcrow.memory.tier=1g",
                        )
                    SmallTier.TWO_GIB,
                    null ->
                        listOf(
                            "-XX:+UseSerialGC",
                            "-Xmx512m",
                            "-XX:MaxMetaspaceSize=160m",
                            "-XX:ReservedCodeCacheSize=96m",
                            "-Xss512k",
                            "-XX:CICompilerCount=2",
                            "-Dcrow.memory.profile=small",
                            "-Dcrow.memory.tier=2g",
                        )
                }
        }

    /**
     * Pinned JVM flags for forked worker JVMs (`crow test`, `crow preview`, headless sessions,
     * forked R8 / `bundletool`). Short-lived workers add `-XX:TieredStopAtLevel=1` in `small`
     * mode to avoid C2 code-cache overhead.
     */
    public fun workerJvmFlags(
        profile: ResolvedMemoryProfile,
        shortLived: Boolean,
    ): List<String> =
        when (profile.kind) {
            MemoryProfileKind.STANDARD -> emptyList()
            MemoryProfileKind.SMALL ->
                buildList {
                    when (profile.smallTier) {
                        SmallTier.ONE_GIB -> {
                            add("-XX:+UseSerialGC")
                            add("-Xmx320m")
                            add("-XX:MaxMetaspaceSize=128m")
                            add("-XX:ReservedCodeCacheSize=48m")
                            add("-Xss512k")
                            add("-XX:CICompilerCount=2")
                        }
                        SmallTier.TWO_GIB,
                        null -> {
                            add("-XX:+UseSerialGC")
                            add("-Xmx512m")
                            add("-XX:MaxMetaspaceSize=160m")
                            add("-XX:ReservedCodeCacheSize=64m")
                            add("-Xss512k")
                            add("-XX:CICompilerCount=2")
                        }
                    }
                    if (shortLived) {
                        add("-XX:TieredStopAtLevel=1")
                    }
                    add("-Dcrow.memory.profile=small")
                    add(
                        "-Dcrow.memory.tier=${if (profile.smallTier == SmallTier.ONE_GIB) "1g" else "2g"}"
                    )
                }
        }

    internal fun parseCgroupLimit(file: File): Long? {
        if (!file.isFile) return null
        val text = runCatching { file.readText().trim() }.getOrNull() ?: return null
        if (text.isEmpty() || text.equals("max", ignoreCase = true)) return null
        val value = text.toLongOrNull() ?: return null
        if (value <= 0L || value >= UNLIMITED_SENTINEL_BYTES) return null
        return value
    }

    internal fun parseMemInfoTotal(file: File): Long? {
        if (!file.isFile) return null
        val lines = runCatching { file.readLines() }.getOrNull() ?: return null
        for (line in lines) {
            if (!line.startsWith("MemTotal:")) continue
            val parts = line.substringAfter(':').trim().split(Regex("\\s+"))
            val kb = parts.firstOrNull()?.toLongOrNull() ?: continue
            if (kb > 0L) return kb * 1024L
        }
        return null
    }
}
