package crow.raven.models

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * A chat model OpenRouter offers (`GET /api/v1/models`), with what the picker shows and filters on.
 * Prices are US dollars per million tokens; `null` when OpenRouter can't say (a router model whose
 * price depends on where it routes).
 */
public data class OpenRouterModel(
    public val id: String,
    public val name: String,
    public val contextLength: Int,
    public val promptPerMillion: Double?,
    public val completionPerMillion: Double?,
    /** Takes OpenRouter's `tools` parameter: Chat offers every reply its image tool. */
    public val tools: Boolean,
    /** Takes `reasoning`: the effort setting applies. */
    public val reasoning: Boolean,
    /** Takes pictures, or `null` in a list stored before Raven kept this (the next refresh says). */
    public val images: Boolean? = null,
) {
    /**
     * The id's prefix, `anthropic` in `anthropic/claude-opus-5.5` (and in an alias's
     * `~anthropic/…`).
     */
    public val provider: String
        get() = id.substringBefore('/').removePrefix("~")
}

/** Reading OpenRouter's model list, and Chat's compact copy of it in the store. */
internal object OpenRouterModels {
    /**
     * The text models in OpenRouter's response, in its order (newest first). Entries missing an id
     * or a name are skipped rather than failing the list.
     *
     * @throws JSONException when [json] isn't a model list at all.
     */
    fun parseResponse(json: String): List<OpenRouterModel> {
        val data = JSONObject(json).getJSONArray("data")
        val out = ArrayList<OpenRouterModel>(data.length())
        for (i in 0 until data.length()) {
            val m = data.optJSONObject(i) ?: continue
            val id = m.optString("id").takeIf { it.isNotBlank() } ?: continue
            val outputs = m.optJSONObject("architecture")?.optJSONArray("output_modalities")
            if (outputs != null && !outputs.contains("text")) continue
            val inputs = m.optJSONObject("architecture")?.optJSONArray("input_modalities")
            val params = m.optJSONArray("supported_parameters")
            val pricing = m.optJSONObject("pricing")
            out +=
                OpenRouterModel(
                    id = id,
                    name = m.optString("name").takeIf { it.isNotBlank() } ?: id,
                    contextLength = m.optInt("context_length", 0),
                    promptPerMillion = pricing.perMillion("prompt"),
                    completionPerMillion = pricing.perMillion("completion"),
                    tools = params?.contains("tools") == true,
                    reasoning = params?.contains("reasoning") == true,
                    images = inputs?.contains("image"),
                )
        }
        return out
    }

    /** [models] as the compact JSON Chat keeps in its store. */
    fun encode(models: List<OpenRouterModel>): String {
        val array = JSONArray()
        for (m in models) {
            array.put(
                JSONObject()
                    .put("id", m.id)
                    .put("name", m.name)
                    .put("ctx", m.contextLength)
                    .putOpt("in", m.promptPerMillion)
                    .putOpt("out", m.completionPerMillion)
                    .put("tools", m.tools)
                    .put("reasoning", m.reasoning)
                    .putOpt("images", m.images)
            )
        }
        return array.toString()
    }

    /**
     * What [encode] wrote; empty for an empty or unreadable copy (the next refresh replaces it).
     */
    fun decode(text: String): List<OpenRouterModel> {
        if (text.isEmpty()) return emptyList()
        return try {
            val array = JSONArray(text)
            List(array.length()) { i ->
                val m = array.getJSONObject(i)
                OpenRouterModel(
                    id = m.getString("id"),
                    name = m.getString("name"),
                    contextLength = m.optInt("ctx", 0),
                    promptPerMillion = if (m.has("in")) m.getDouble("in") else null,
                    completionPerMillion = if (m.has("out")) m.getDouble("out") else null,
                    tools = m.optBoolean("tools"),
                    reasoning = m.optBoolean("reasoning"),
                    images = if (m.has("images")) m.getBoolean("images") else null,
                )
            }
        } catch (_: JSONException) {
            emptyList()
        }
    }

    /** OpenRouter prices per token as decimal strings; a negative price means "varies". */
    private fun JSONObject?.perMillion(key: String): Double? {
        val perToken = this?.optString(key)?.toDoubleOrNull() ?: return null
        return if (perToken < 0) null else perToken * 1_000_000
    }

    private fun JSONArray.contains(value: String): Boolean =
        (0 until length()).any { optString(it) == value }
}
