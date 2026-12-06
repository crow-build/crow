package crow.bench.streammd

/** Earlier turns shown above the streaming reply, as in a real conversation. */
internal val History: List<Pair<Boolean, String>> =
    listOf(
        true to "Can you help me plan a weekend trip to Lisbon?",
        false to
            "Sure. Lisbon is very walkable, so plan around **neighbourhoods**:\n\n" +
                "1. **Alfama** on the first morning, before the crowds.\n" +
                "2. **Belém** for the monastery and the tower.\n" +
                "3. **LX Factory** on Sunday afternoon.\n\n" +
                "Bring comfortable shoes: the hills are steep.",
        true to "Nice. Now explain how I'd fetch the weather for each day in Kotlin.",
    )

/**
 * A long reply with every block type a model commonly streams: headings, paragraphs with inline
 * styles, nested lists, a table, quotes, and several code fences.
 */
internal val Reply: String = buildString {
    append("Here's a small, testable way to do it with coroutines and a plain HTTP client.\n\n")
    append("## 1. Model the response\n\n")
    append(
        "Keep the network types apart from what the screen shows. A `DailyForecast` holds only " +
            "what you need, and the parser turns the API's JSON into it. That way a change in the " +
            "API touches **one** function, not every screen.\n\n"
    )
    append(
        "```kotlin\n" +
            "data class DailyForecast(\n" +
            "    val date: LocalDate,\n" +
            "    val highC: Double,\n" +
            "    val lowC: Double,\n" +
            "    val rainChance: Int,\n" +
            "    val summary: String,\n" +
            ")\n\n" +
            "fun parseForecast(json: JSONObject): List<DailyForecast> {\n" +
            "    val daily = json.getJSONObject(\"daily\")\n" +
            "    val days = daily.getJSONArray(\"time\")\n" +
            "    return (0 until days.length()).map { i ->\n" +
            "        DailyForecast(\n" +
            "            date = LocalDate.parse(days.getString(i)),\n" +
            "            highC = daily.getJSONArray(\"temperature_2m_max\").getDouble(i),\n" +
            "            lowC = daily.getJSONArray(\"temperature_2m_min\").getDouble(i),\n" +
            "            rainChance = daily.getJSONArray(\"precipitation_probability_max\").getInt(i),\n" +
            "            summary = describe(daily.getJSONArray(\"weather_code\").getInt(i)),\n" +
            "        )\n" +
            "    }\n" +
            "}\n" +
            "```\n\n"
    )
    append("## 2. Fetch off the main thread\n\n")
    append(
        "Network calls must never block the UI thread. Wrap the call in `withContext(Dispatchers.IO)` " +
            "and let the caller decide *when* to fetch:\n\n"
    )
    append(
        "```kotlin\n" +
            "class WeatherRepository(private val client: HttpClient) {\n" +
            "    suspend fun forecast(lat: Double, lon: Double): List<DailyForecast> =\n" +
            "        withContext(Dispatchers.IO) {\n" +
            "            val url = \"https://api.open-meteo.com/v1/forecast?latitude=\$lat\" +\n" +
            "                \"&longitude=\$lon&daily=temperature_2m_max,temperature_2m_min,\" +\n" +
            "                \"precipitation_probability_max,weather_code&timezone=auto\"\n" +
            "            parseForecast(JSONObject(client.get(url)))\n" +
            "        }\n" +
            "}\n" +
            "```\n\n"
    )
    append("A few things worth knowing:\n\n")
    append("- **Timeouts:** set both connect and read timeouts; mobile networks stall.\n")
    append("- **Caching:** a forecast changes slowly, so cache it for about an hour.\n")
    append("  - Key the cache by rounded coordinates, so nearby points share it.\n")
    append("  - Keep the last good answer for when the phone is offline.\n")
    append("- **Errors:** turn exceptions into a value the screen can show, not a crash.\n\n")
    append("## 3. Your three days\n\n")
    append("For Lisbon (38.72, -9.14), the call returns something like this:\n\n")
    append("| Day | High | Low | Rain | Summary |\n")
    append("|---|---:|---:|---:|---|\n")
    append("| Friday | 21 °C | 14 °C | 10% | Sunny spells |\n")
    append("| Saturday | 19 °C | 13 °C | 45% | Showers in the afternoon |\n")
    append("| Sunday | 22 °C | 15 °C | 5% | Clear |\n\n")
    append(
        "> **Tip:** put Belém on Sunday. It's the clearest day and most of it is outdoors, " +
            "while Saturday's showers suit the tiled interiors of the Museu do Azulejo.\n\n"
    )
    append("## 4. Show it on screen\n\n")
    append(
        "Load once when the screen opens and keep the result in state. The screen reads three " +
            "cases: *loading*, *data*, and *failed*:\n\n"
    )
    append(
        "```kotlin\n" +
            "sealed interface ForecastState {\n" +
            "    data object Loading : ForecastState\n" +
            "    data class Ready(val days: List<DailyForecast>) : ForecastState\n" +
            "    data class Failed(val message: String) : ForecastState\n" +
            "}\n\n" +
            "suspend fun load(repo: WeatherRepository): ForecastState =\n" +
            "    try {\n" +
            "        ForecastState.Ready(repo.forecast(38.72, -9.14).take(3))\n" +
            "    } catch (e: IOException) {\n" +
            "        ForecastState.Failed(\"No connection. Showing the last forecast.\")\n" +
            "    }\n" +
            "```\n\n"
    )
    append("## 5. Test it without the network\n\n")
    append(
        "Because `parseForecast` takes a `JSONObject`, a test can feed it a saved response and " +
            "check the result. No phone, no network, and it runs in milliseconds:\n\n"
    )
    append(
        "```kotlin\n" +
            "@Test\n" +
            "fun parsesThreeDays() {\n" +
            "    val json = JSONObject(readResource(\"lisbon.json\"))\n" +
            "    val days = parseForecast(json)\n" +
            "    assertEquals(3, days.size)\n" +
            "    assertEquals(21.0, days[0].highC)\n" +
            "}\n" +
            "```\n\n"
    )
    append("### Summary\n\n")
    append("1. Model only what the screen needs.\n")
    append("2. Fetch on `Dispatchers.IO`, with timeouts and a cache.\n")
    append("3. Turn failures into state, and test the parser with saved JSON.\n\n")
    append("Want me to add a widget that shows today's forecast on the home screen?")
}
