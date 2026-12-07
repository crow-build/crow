package crow.agent.android

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Looper
import crow.agent.AgentClock
import crow.agent.DeviceLocation
import crow.agent.LocationBackend
import crow.agent.LocationOutcome
import crow.agent.LocationPrecision
import crow.agent.SystemAgentClock
import java.util.concurrent.Executor
import java.util.function.Consumer
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.round
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Android [LocationBackend] backed strictly by platform [LocationManager] with zero Google Play
 * Services dependency (`RAVEN-R8.md` §6.1).
 *
 * Checks `ACCESS_FINE_LOCATION` / `ACCESS_COARSE_LOCATION` before touching [LocationManager],
 * refuses background calls (foreground-only, no `ACCESS_BACKGROUND_LOCATION`), requests a current
 * fix with a [timeoutMillis] ceiling (default 10 s; `LocationManager.getCurrentLocation` on API
 * 30+, `requestSingleUpdate` on API 26–29), and falls back to the freshest last-known fix if the
 * live fix times out or returns `null`. When only coarse location is granted (for example Android
 * 12+ "Approximate"), [LocationPrecision.Precise] gracefully uses coarse providers and reports the
 * actual accuracy.
 *
 * @param context Any context; the application context is used.
 * @param isForegroundNow Whether the app is currently on screen (e.g. `ProcessHost.isForeground.peek()`).
 * @param io Background dispatcher where location calls run.
 * @param timeoutMillis Maximum time to wait for a fresh fix before falling back to last-known.
 * @param clock Clock used to compute fix age in seconds.
 */
public class AndroidLocationBackend(
    context: Context,
    private val isForegroundNow: () -> Boolean,
    private val io: CoroutineContext = Dispatchers.IO,
    private val timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
    private val clock: AgentClock = SystemAgentClock,
) : LocationBackend {
    init {
        require(timeoutMillis > 0L) { "timeoutMillis must be positive, was $timeoutMillis" }
    }

    private val app: Context = context.applicationContext ?: context

    override suspend fun currentLocation(precision: LocationPrecision): LocationOutcome {
        val hasFine = hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)
        val hasCoarse = hasPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
        if (!hasFine && !hasCoarse) return LocationOutcome.PermissionDenied
        if (!isForegroundNow()) return LocationOutcome.BackgroundNotAllowed

        return withContext(io) {
            val lm =
                app.getSystemService(LocationManager::class.java)
                    ?: return@withContext LocationOutcome.ProvidersDisabled
            val enabled = enabledProviders(lm, precision, hasFine)
            if (enabled.isEmpty()) return@withContext LocationOutcome.ProvidersDisabled

            val live =
                try {
                    requestLiveFix(lm, enabled.first())
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: SecurityException) {
                    return@withContext LocationOutcome.PermissionDenied
                }

            val chosen =
                live?.takeIf(::isFiniteLocation)
                    ?: bestLastKnown(lm, hasFine)
                    ?: return@withContext LocationOutcome.Unavailable

            val approximate = precision == LocationPrecision.Approximate || !hasFine
            LocationOutcome.Available(toDeviceLocation(chosen, approximate))
        }
    }

    private fun hasPermission(permission: String): Boolean =
        runCatching { app.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED }
            .getOrDefault(false)

    private fun enabledProviders(
        lm: LocationManager,
        precision: LocationPrecision,
        hasFine: Boolean,
    ): List<String> {
        val candidates = ArrayList<String>(3)
        if (precision == LocationPrecision.Precise && hasFine) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                candidates += LocationManager.FUSED_PROVIDER
            }
            candidates += LocationManager.GPS_PROVIDER
            candidates += LocationManager.NETWORK_PROVIDER
        } else {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                candidates += LocationManager.FUSED_PROVIDER
            }
            candidates += LocationManager.NETWORK_PROVIDER
            if (hasFine) {
                candidates += LocationManager.GPS_PROVIDER
            }
        }
        return candidates.filter { provider ->
            runCatching { lm.isProviderEnabled(provider) }.getOrDefault(false)
        }
    }

    private suspend fun requestLiveFix(lm: LocationManager, provider: String): Location? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            requestCurrentLocationApi30(lm, provider)
        } else {
            requestSingleUpdateLegacy(lm, provider)
        }

    private suspend fun requestCurrentLocationApi30(
        lm: LocationManager,
        provider: String,
    ): Location? =
        withTimeoutOrNull(timeoutMillis) {
            suspendCancellableCoroutine { cont ->
                val cancel = CancellationSignal()
                cont.invokeOnCancellation { cancel.cancel() }
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        lm.getCurrentLocation(
                            provider,
                            cancel,
                            DIRECT_EXECUTOR,
                            Consumer { loc ->
                                if (cont.isActive) cont.resume(loc)
                            },
                        )
                    } else if (cont.isActive) {
                        cont.resume(null)
                    }
                } catch (se: SecurityException) {
                    if (cont.isActive) cont.resumeWithException(se)
                } catch (_: IllegalArgumentException) {
                    if (cont.isActive) cont.resume(null)
                }
            }
        }

    @Suppress("DEPRECATION") // Fallback for API 26-29 before LocationManager.getCurrentLocation (API 30).
    private suspend fun requestSingleUpdateLegacy(
        lm: LocationManager,
        provider: String,
    ): Location? =
        withTimeoutOrNull(timeoutMillis) {
            suspendCancellableCoroutine { cont ->
                val listener =
                    object : LocationListener {
                        override fun onLocationChanged(location: Location) {
                            if (cont.isActive) cont.resume(location)
                        }

                        @Deprecated("Deprecated in Java")
                        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit

                        override fun onProviderEnabled(provider: String) = Unit

                        override fun onProviderDisabled(provider: String) {
                            if (cont.isActive) cont.resume(null)
                        }
                    }
                cont.invokeOnCancellation {
                    try {
                        lm.removeUpdates(listener)
                    } catch (_: Exception) {
                        // Best-effort cleanup on cancellation or timeout.
                    }
                }
                try {
                    lm.requestSingleUpdate(provider, listener, Looper.getMainLooper())
                } catch (se: SecurityException) {
                    if (cont.isActive) cont.resumeWithException(se)
                } catch (_: IllegalArgumentException) {
                    if (cont.isActive) cont.resume(null)
                }
            }
        }

    private fun bestLastKnown(lm: LocationManager, hasFine: Boolean): Location? {
        val providers = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(LocationManager.FUSED_PROVIDER)
            }
            if (hasFine) {
                add(LocationManager.GPS_PROVIDER)
            }
            add(LocationManager.NETWORK_PROVIDER)
            if (hasFine) {
                add(LocationManager.PASSIVE_PROVIDER)
            }
        }
        var best: Location? = null
        for (provider in providers) {
            val candidate =
                runCatching { lm.getLastKnownLocation(provider) }.getOrNull() ?: continue
            if (!isFiniteLocation(candidate)) continue
            val currentBest = best
            if (
                currentBest == null ||
                    candidate.time > currentBest.time ||
                    (candidate.time == currentBest.time && candidate.accuracy < currentBest.accuracy)
            ) {
                best = candidate
            }
        }
        return best
    }

    private fun toDeviceLocation(loc: Location, approximate: Boolean): DeviceLocation {
        val lat = if (approximate) round3(loc.latitude) else loc.latitude
        val lng = if (approximate) round3(loc.longitude) else loc.longitude
        val accuracy =
            if (loc.hasAccuracy() && loc.accuracy.isFinite() && loc.accuracy >= 0f) {
                loc.accuracy
            } else {
                0f
            }
        val ageSeconds =
            if (loc.time > 0L) {
                ((clock.nowMillis() - loc.time) / 1000L).coerceAtLeast(0L)
            } else {
                0L
            }
        return DeviceLocation(
            latitude = lat,
            longitude = lng,
            accuracyMeters = accuracy,
            ageSeconds = ageSeconds,
            provider = loc.provider,
        )
    }

    public companion object {
        /** Default timeout waiting for a live location fix before falling back to last-known (10 s). */
        public const val DEFAULT_TIMEOUT_MILLIS: Long = 10_000L

        private val DIRECT_EXECUTOR = Executor { runnable -> runnable.run() }

        private fun isFiniteLocation(loc: Location): Boolean =
            loc.latitude.isFinite() && loc.longitude.isFinite()

        private fun round3(value: Double): Double {
            val r = round(value * 1000.0) / 1000.0
            return if (r == -0.0) 0.0 else r
        }
    }
}
