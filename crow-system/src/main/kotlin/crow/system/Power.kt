package crow.system

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import crow.runtime.ProcessHost
import crow.runtime.ProcessKey
import crow.signals.Equality
import crow.signals.Lane
import crow.signals.Read
import crow.signals.effect
import crow.signals.externalSignal
import crow.signals.flush
import crow.signals.runWithOwner
import crow.ui.node.androidContext

/**
 * Android thermal throttling severity reported by [PowerState.thermalStatus] (`RAVEN-R6.md` §§3,
 * 9).
 *
 * Maps the 7 platform `PowerManager.THERMAL_STATUS_*` levels (API 29+) in ascending order of
 * severity. Apps and background hosts read this to back off non-interactive work when the device
 * gets hot (for example, deferring background wakes at [Severe] and pausing background loops at
 * [Critical] and above) while keeping interactive user requests responsive.
 */
public enum class ThermalStatus {
    /** Device is not under thermal throttling (also reported on API 26–28). */
    None,

    /** Light throttling where user experience is not noticeably impacted. */
    Light,

    /** Moderate throttling where user experience is not largely impacted. */
    Moderate,

    /** Severe throttling; defer non-urgent background work. */
    Severe,

    /** Platform has done everything to reduce power; pause background loops until cool. */
    Critical,

    /** Key components are shutting down due to thermal conditions. */
    Emergency,

    /** Device needs to shut down immediately. */
    Shutdown,
}

/**
 * Process-scoped reactive reader for device thermal throttling, battery saver mode, and charging
 * state (`RAVEN-R6.md` §§3, 9), reached via [ProcessHost.power].
 *
 * Use this in background schedulers, sync engines, and always-on agent hosts to adapt background
 * work to device power conditions:
 * - Read [thermalStatus] to defer background wakes at [ThermalStatus.Severe] and pause background
 *   loops at [ThermalStatus.Critical] and above.
 * - Read [isPowerSaveMode] to coalesce flexible recurring background work onto battery-friendly
 *   `Work` jobs.
 * - Read [isCharging] to opportunistically run heavier maintenance work while plugged in.
 */
public interface PowerState {
    /**
     * Current platform thermal status from `PowerManager` on API 29+, updated live via
     * `PowerManager.addThermalStatusListener`. Always [ThermalStatus.None] on API 26–28.
     */
    public val thermalStatus: Read<ThermalStatus>

    /**
     * Whether Android Battery Saver (`PowerManager.isPowerSaveMode`) is currently enabled, updated
     * live on `PowerManager.ACTION_POWER_SAVE_MODE_CHANGED`.
     */
    public val isPowerSaveMode: Read<Boolean>

    /**
     * Whether the device is currently connected to power / charging, updated live on
     * `Intent.ACTION_POWER_CONNECTED` and `Intent.ACTION_POWER_DISCONNECTED`.
     */
    public val isCharging: Read<Boolean>
}

/**
 * [ProcessKey] attaching the single [PowerState] monitor per [ProcessHost].
 *
 * Tests using `TestProcessHost` receive a [FakePower] automatically on first read of
 * [ProcessHost.power], or may pre-install a custom [FakePower] via
 * `process.put(PowerProcessKey, fakePower)`.
 */
public val PowerProcessKey: ProcessKey<PowerState> = ProcessKey("crow.system.power")

/**
 * Process-scoped [PowerState] attached lazily via [PowerProcessKey] (`RAVEN-R6.md` §§3, 9).
 *
 * On an Android `CrowApplication`-hosted [ProcessHost], monitors live `PowerManager` thermal
 * status (API 29+), battery-saver broadcasts, and power connection broadcasts. On a non-Android
 * [ProcessHost] (such as `TestProcessHost`), automatically attaches a [FakePower] unless a test
 * pre-installed one under [PowerProcessKey].
 */
public val ProcessHost.power: PowerState
    get() =
        getOrPut(PowerProcessKey) {
            val ctx = runCatching { androidContext }.getOrNull()
            if (ctx != null) AndroidPower(this, ctx) else FakePower()
        }

/**
 * Deterministic in-memory test double for [PowerState] (`RAVEN-R6.md` §9).
 *
 * Installed automatically by [ProcessHost.power] on non-Android [ProcessHost] instances (such as
 * `TestProcessHost`), or constructible directly and installed via
 * `process.put(PowerProcessKey, fakePower)`.
 *
 * @param initialThermalStatus Initial [thermalStatus] (defaults to [ThermalStatus.None]).
 * @param initialPowerSaveMode Initial [isPowerSaveMode] (defaults to `false`).
 * @param initialCharging Initial [isCharging] (defaults to `false`).
 */
public class FakePower(
    initialThermalStatus: ThermalStatus = ThermalStatus.None,
    initialPowerSaveMode: Boolean = false,
    initialCharging: Boolean = false,
) : PowerState {
    private val thermalSignal =
        externalSignal(
            initial = initialThermalStatus,
            equality = Equality.Structural,
            lane = Lane.Immediate,
        )
    private val powerSaveSignal =
        externalSignal(
            initial = initialPowerSaveMode,
            equality = Equality.Structural,
            lane = Lane.Immediate,
        )
    private val chargingSignal =
        externalSignal(
            initial = initialCharging,
            equality = Equality.Structural,
            lane = Lane.Immediate,
        )

    override val thermalStatus: Read<ThermalStatus>
        get() = thermalSignal

    override val isPowerSaveMode: Read<Boolean>
        get() = powerSaveSignal

    override val isCharging: Read<Boolean>
        get() = chargingSignal

    /** Updates [thermalStatus] reactively. */
    public fun setThermalStatus(status: ThermalStatus) {
        if (thermalSignal.peek() != status) {
            thermalSignal.value = status
        }
    }

    /** Updates [isPowerSaveMode] reactively. */
    public fun setPowerSaveMode(enabled: Boolean) {
        if (powerSaveSignal.peek() != enabled) {
            powerSaveSignal.value = enabled
        }
    }

    /** Updates [isCharging] reactively. */
    public fun setCharging(charging: Boolean) {
        if (chargingSignal.peek() != charging) {
            chargingSignal.value = charging
        }
    }
}

/**
 * Android implementation of [PowerState] backed by `PowerManager`, `BatteryManager`, and protected
 * power broadcasts. Unregisters all listeners when [ProcessHost.owner] disposes.
 */
internal class AndroidPower(
    process: ProcessHost,
    private val context: Context,
    private val sdkInt: Int = Build.VERSION.SDK_INT,
) : PowerState, AutoCloseable {
    @Volatile private var closed: Boolean = process.owner.isDisposed

    private val thermalSignal =
        externalSignal(
            initial = queryThermalStatus(context, sdkInt),
            equality = Equality.Structural,
            lane = Lane.Immediate,
        )
    private val powerSaveSignal =
        externalSignal(
            initial = queryPowerSaveMode(context),
            equality = Equality.Structural,
            lane = Lane.Immediate,
        )
    private val chargingSignal =
        externalSignal(
            initial = queryCharging(context),
            equality = Equality.Structural,
            lane = Lane.Immediate,
        )

    private var powerReceiver: BroadcastReceiver? = null
    private var thermalListener: PowerManager.OnThermalStatusChangedListener? = null

    override val thermalStatus: Read<ThermalStatus>
        get() = thermalSignal

    override val isPowerSaveMode: Read<Boolean>
        get() = powerSaveSignal

    override val isCharging: Read<Boolean>
        get() = chargingSignal

    init {
        if (!closed) {
            var lastForeground = process.isForeground.peek()
            runWithOwner(process.owner) {
                effect({ process.isForeground.value }) { fg, _ ->
                    val wasForeground = lastForeground
                    lastForeground = fg
                    if (fg && !wasForeground) {
                        refreshFromManagers()
                    }
                }
            }

            val receiver =
                object : BroadcastReceiver() {
                    override fun onReceive(context: Context?, intent: Intent?) {
                        if (closed) return
                        when (intent?.action) {
                            PowerManager.ACTION_POWER_SAVE_MODE_CHANGED -> {
                                val next = queryPowerSaveMode(this@AndroidPower.context)
                                if (powerSaveSignal.peek() != next) {
                                    powerSaveSignal.value = next
                                    flush()
                                }
                            }
                            Intent.ACTION_POWER_CONNECTED -> {
                                if (!chargingSignal.peek()) {
                                    chargingSignal.value = true
                                    flush()
                                }
                            }
                            Intent.ACTION_POWER_DISCONNECTED -> {
                                if (chargingSignal.peek()) {
                                    chargingSignal.value = false
                                    flush()
                                }
                            }
                        }
                    }
                }
            val filter =
                IntentFilter().apply {
                    addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
                    addAction(Intent.ACTION_POWER_CONNECTED)
                    addAction(Intent.ACTION_POWER_DISCONNECTED)
                }
            runCatching {
                if (sdkInt >= 33) {
                    context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    @Suppress("UnspecifiedRegisterReceiverFlag")
                    context.registerReceiver(receiver, filter)
                }
                powerReceiver = receiver
            }
                .onFailure { err ->
                    SystemLog.warn(TAG, "Failed to register power state receiver", err)
                }

            if (sdkInt >= Build.VERSION_CODES.Q) {
                val pm = context.getSystemService(PowerManager::class.java)
                if (pm != null) {
                    val listener =
                        PowerManager.OnThermalStatusChangedListener { status ->
                            if (closed) return@OnThermalStatusChangedListener
                            val next = mapThermalStatus(status)
                            if (thermalSignal.peek() != next) {
                                thermalSignal.value = next
                                flush()
                            }
                        }
                    runCatching {
                        pm.addThermalStatusListener(listener)
                        thermalListener = listener
                    }
                        .onFailure { err ->
                            SystemLog.warn(TAG, "Failed to register thermal status listener", err)
                        }
                }
            }
        }
    }

    private fun refreshFromManagers() {
        if (closed) return
        val nextSave = queryPowerSaveMode(context)
        if (powerSaveSignal.peek() != nextSave) {
            powerSaveSignal.value = nextSave
        }
        val nextCharging = queryCharging(context)
        if (chargingSignal.peek() != nextCharging) {
            chargingSignal.value = nextCharging
        }
        if (sdkInt >= Build.VERSION_CODES.Q) {
            val nextThermal = queryThermalStatus(context, sdkInt)
            if (thermalSignal.peek() != nextThermal) {
                thermalSignal.value = nextThermal
            }
        }
    }

    override fun close() {
        closed = true
        val receiver = powerReceiver
        powerReceiver = null
        if (receiver != null) {
            try {
                context.unregisterReceiver(receiver)
            } catch (_: Throwable) {
                // Already unregistered or torn down.
            }
        }
        val listener = thermalListener
        thermalListener = null
        if (listener != null && sdkInt >= Build.VERSION_CODES.Q) {
            try {
                context.getSystemService(PowerManager::class.java)
                    ?.removeThermalStatusListener(listener)
            } catch (_: Throwable) {
                // Already removed or service unavailable.
            }
        }
    }

    internal companion object {
        private const val TAG = "CrowSystemPower"

        internal fun mapThermalStatus(status: Int): ThermalStatus =
            when (status) {
                PowerManager.THERMAL_STATUS_NONE -> ThermalStatus.None
                PowerManager.THERMAL_STATUS_LIGHT -> ThermalStatus.Light
                PowerManager.THERMAL_STATUS_MODERATE -> ThermalStatus.Moderate
                PowerManager.THERMAL_STATUS_SEVERE -> ThermalStatus.Severe
                PowerManager.THERMAL_STATUS_CRITICAL -> ThermalStatus.Critical
                PowerManager.THERMAL_STATUS_EMERGENCY -> ThermalStatus.Emergency
                PowerManager.THERMAL_STATUS_SHUTDOWN -> ThermalStatus.Shutdown
                else ->
                    if (status > PowerManager.THERMAL_STATUS_SHUTDOWN) ThermalStatus.Shutdown
                    else ThermalStatus.None
            }

        internal fun queryThermalStatus(
            context: Context,
            sdkInt: Int = Build.VERSION.SDK_INT,
        ): ThermalStatus {
            if (sdkInt < Build.VERSION_CODES.Q) return ThermalStatus.None
            return runCatching {
                val raw =
                    context.getSystemService(PowerManager::class.java)?.currentThermalStatus
                        ?: return@runCatching ThermalStatus.None
                mapThermalStatus(raw)
            }
                .getOrDefault(ThermalStatus.None)
        }

        internal fun queryPowerSaveMode(context: Context): Boolean =
            runCatching {
                context.getSystemService(PowerManager::class.java)?.isPowerSaveMode ?: false
            }
                .getOrDefault(false)

        internal fun queryCharging(context: Context): Boolean =
            runCatching {
                val bm = context.getSystemService(BatteryManager::class.java)
                if (bm != null) {
                    return@runCatching bm.isCharging
                }
                val sticky =
                    context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                if (sticky == null) return@runCatching false
                val status = sticky.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                val plugged = sticky.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
                status == BatteryManager.BATTERY_STATUS_CHARGING ||
                    status == BatteryManager.BATTERY_STATUS_FULL ||
                    plugged != 0
            }
                .getOrDefault(false)
    }
}
