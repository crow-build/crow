package crow.showcase.data

import crow.query.Query
import crow.query.QueryPolicy
import crow.query.query
import java.net.HttpURLConnection
import java.net.URL
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Weather snapshot rendered by the Data & Device studio. */
public data class WeatherReading(
    public val city: String,
    public val temperatureC: String,
    public val summary: String,
)

/** Plain repository boundary for weather fetches so UI stays backend-free and testable with fakes. */
public interface WeatherRepository {
    /** Fetches the current San Francisco reading. */
    public suspend fun fetchSanFrancisco(): WeatherReading
}

/** Pure parser for Open-Meteo's current-conditions JSON payload (plain JVM, zero UI/I/O). */
public fun parseOpenMeteoResponse(statusCode: Int, body: String): WeatherReading {
    val temp = Regex("\"temperature_2m\":([0-9.-]+)").find(body)?.groupValues?.get(1) ?: "?"
    val wind = Regex("\"wind_speed_10m\":([0-9.-]+)").find(body)?.groupValues?.get(1) ?: "?"
    return WeatherReading(
        city = "San Francisco",
        temperatureC = "${temp}°C",
        summary = "Live HTTP $statusCode · SF · Wind ${wind} km/h",
    )
}

/** Real HTTPS [WeatherRepository] backed by Open-Meteo on [Dispatchers.IO]. */
public class OpenMeteoWeatherRepository : WeatherRepository {
    override suspend fun fetchSanFrancisco(): WeatherReading =
        withContext(Dispatchers.IO) {
            val conn =
                URL(
                        "https://api.open-meteo.com/v1/forecast?latitude=37.77&longitude=-122.42&current=temperature_2m,wind_speed_10m"
                    )
                    .openConnection() as HttpURLConnection
            conn.connectTimeout = 4500
            conn.readTimeout = 4500
            try {
                val code = conn.responseCode
                val body = conn.inputStream.bufferedReader().readText()
                parseOpenMeteoResponse(code, body)
            } finally {
                conn.disconnect()
            }
        }
}

/** Deterministic offline [WeatherRepository] used for tests, previews, and Offline Mock mode. */
public class MockWeatherRepository : WeatherRepository {
    override suspend fun fetchSanFrancisco(): WeatherReading =
        WeatherReading(
            city = "San Francisco",
            temperatureC = "21.4°C",
            summary = "Offline Mock · San Francisco · Instant 0 ms",
        )
}

/**
 * Delegates between [live] and [mock] according to [mode] so the showcase's mode switcher works
 * without leaking backend branching into `@Ui`.
 */
public class SwitchingWeatherRepository(
    private val live: WeatherRepository,
    private val mock: WeatherRepository,
    private val mode: () -> DataSourceMode,
) : WeatherRepository {
    override suspend fun fetchSanFrancisco(): WeatherReading =
        when (mode()) {
            DataSourceMode.LiveNetwork -> live.fetchSanFrancisco()
            DataSourceMode.LocalMock -> mock.fetchSanFrancisco()
        }
}

/** Cache key for [WeatherQuery] — includes [repo] and [mode] so each source caches independently. */
public data class WeatherQueryKey(
    public val repo: WeatherRepository,
    public val mode: DataSourceMode,
)

/** Top-level stateless `crow-query` descriptor for San Francisco weather (`APP-STRUCTURE.md` §3). */
public val WeatherQuery: Query<WeatherQueryKey, WeatherReading> =
    query(QueryPolicy(staleTime = 2.minutes, retries = 0)) { key ->
        key.repo.fetchSanFrancisco()
    }
