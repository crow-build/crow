package crow.pokedex

import crow.inject.App
import crow.inject.ContributesBinding
import crow.inject.Inject
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** A Pokémon in the list (PokeAPI `pokemon?limit&offset`). */
data class Pokemon(val id: Int, val name: String) {
    val imageUrl: String
        get() =
            PokeApi.apiUrl?.let { "${it}pokemon/$name/image" }
                ?: "https://raw.githubusercontent.com/PokeAPI/sprites/master/sprites/pokemon/other/official-artwork/$id.png"
}

/** Details (PokeAPI `pokemon/{name}`). */
data class PokemonInfo(
    val id: Int,
    val name: String,
    val heightDm: Int,
    val weightHg: Int,
    val types: List<String>,
    val hp: Int,
    val attack: Int,
    val defense: Int,
    val speed: Int,
    val exp: Int,
) {
    val idString: String
        get() = "#%03d".format(id)

    val weightString: String
        get() = "%.1f KG".format(weightHg / 10f)

    val heightString: String
        get() = "%.1f M".format(heightDm / 10f)
}

/**
 * Injectable data source for Pokédex list pages and individual Pokémon details.
 *
 * Keeps UI screens and query descriptors decoupled from [PokeApi] so tests and previews can swap in
 * an in-memory fake via `createGraph<PokedexGraph>(...) { replace<PokemonRepository>(fake) }`.
 */
interface PokemonRepository {
    /** Number of Pokémon requested per page; a shorter page signals the end of pagination. */
    val pageSize: Int

    /** Loads the 0-based page at [index]. */
    suspend fun page(index: Int): List<Pokemon>

    /** Loads full stats and types for the Pokémon named [name]. */
    suspend fun info(name: String): PokemonInfo
}

/** Default [PokemonRepository] backed by [PokeApi], contributed to the [App] scope. */
@ContributesBinding(App::class)
@Inject
class PokeApiRepository : PokemonRepository {
    override val pageSize: Int
        get() = PokeApi.PAGE

    override suspend fun page(index: Int): List<Pokemon> = PokeApi.page(index)

    override suspend fun info(name: String): PokemonInfo = PokeApi.info(name)
}

/**
 * PokeAPI over plain HTTP + org.json (the Compose app uses Retrofit, kotlinx.serialization and
 * Room). Responses are cached on disk, as the Compose app caches them in Room, so later launches
 * don't depend on the network.
 */
object PokeApi {
    const val PAGE = 20

    /** Where responses are cached; set at startup. */
    var cacheDir: java.io.File? = null

    /**
     * Benchmark data source (the `apiUrl` launch extra, as in the AndroidX hero Pokédex): a local
     * server with PokeAPI's endpoints plus `pokemon/<name>/image`, so a comparison never depends
     * on the network. Null uses PokeAPI and its sprites.
     */
    var apiUrl: String? = null

    private val base: String
        get() = apiUrl ?: "https://pokeapi.co/api/v2/"

    suspend fun page(index: Int): List<Pokemon> =
        withContext(Dispatchers.IO) {
            val json = get("${base}pokemon?limit=$PAGE&offset=${index * PAGE}")
            val results = json.getJSONArray("results")
            List(results.length()) { i ->
                val item = results.getJSONObject(i)
                // The benchmark server lists names only; PokeAPI ids end its `url`.
                val id =
                    item.optString("url").trimEnd('/').substringAfterLast('/').toIntOrNull()
                        ?: (index * PAGE + i + 1)
                Pokemon(id, item.getString("name").replaceFirstChar { it.uppercase() })
            }
        }

    suspend fun info(name: String): PokemonInfo {
        return withContext(Dispatchers.IO) {
            val json = get("${base}pokemon/${name.lowercase()}")
            val stats = json.getJSONArray("stats")
            fun stat(key: String): Int {
                for (i in 0 until stats.length()) {
                    val s = stats.getJSONObject(i)
                    if (s.getJSONObject("stat").getString("name") == key)
                        return s.getInt("base_stat")
                }
                return 0
            }
            val types = json.getJSONArray("types")
            PokemonInfo(
                id = json.getInt("id"),
                name = name,
                heightDm = json.getInt("height"),
                weightHg = json.getInt("weight"),
                types =
                    List(types.length()) {
                        types.getJSONObject(it).getJSONObject("type").getString("name")
                    },
                hp = stat("hp"),
                attack = stat("attack"),
                defense = stat("defense"),
                speed = stat("speed"),
                exp = json.optInt("base_experience", 0),
            )
        }
    }

    private fun get(url: String): JSONObject {
        val file = cacheDir?.let {
            java.io.File(it, "api-" + url.hashCode().toUInt().toString(16) + ".json")
        }
        if (file != null && file.isFile) return JSONObject(file.readText())
        val body = download(url)
        file?.let {
            // Unique temp name per write so concurrent requests for the same URL never race on one
            // .tmp file.
            val tmp = java.io.File.createTempFile(it.name + ".", ".tmp", it.parentFile)
            try {
                tmp.writeText(body)
                if (!tmp.renameTo(it)) tmp.delete()
            } catch (t: Throwable) {
                tmp.delete()
                throw t
            }
        }
        return JSONObject(body)
    }

    private fun download(url: String): String {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 15_000
            connection.readTimeout = 15_000
            check(connection.responseCode in 200..299) {
                "HTTP ${connection.responseCode} for $url"
            }
            return connection.inputStream.bufferedReader().readText()
        } finally {
            connection.disconnect()
        }
    }
}
