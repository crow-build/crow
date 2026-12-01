package crow.store

/**
 * Reflection-free encoder and decoder bridging a Kotlin type [T] to the string representation
 * stored by [ReactiveStore].
 */
public interface StoreCodec<T> {
    /** Serializes [value] into a lossless string payload. */
    public fun encode(value: T): String

    /** Deserializes a previously encoded [raw] payload back into [T]. */
    public fun decode(raw: String): T
}

/**
 * Built-in reflection-free [StoreCodec] implementations and length-prefixed record framing helpers.
 *
 * Length-prefixed framing ([packFields] / [unpackFields]) preserves arbitrary UTF-8 strings
 * (including newlines, commas, colons, quotes, and empty strings) with zero escaping ambiguity and
 * zero external serialization library dependencies.
 */
public object StoreCodecs {
    /** Identity codec for [String] values. */
    public val StringCodec: StoreCodec<String> =
        object : StoreCodec<String> {
            override fun encode(value: String): String = value

            override fun decode(raw: String): String = raw
        }

    /** Codec for [Int] values. */
    public val IntCodec: StoreCodec<Int> =
        object : StoreCodec<Int> {
            override fun encode(value: Int): String = value.toString()

            override fun decode(raw: String): Int = raw.toInt()
        }

    /** Codec for [Long] values. */
    public val LongCodec: StoreCodec<Long> =
        object : StoreCodec<Long> {
            override fun encode(value: Long): String = value.toString()

            override fun decode(raw: String): Long = raw.toLong()
        }

    /** Codec for [Float] values. */
    public val FloatCodec: StoreCodec<Float> =
        object : StoreCodec<Float> {
            override fun encode(value: Float): String = value.toString()

            override fun decode(raw: String): Float = raw.toFloat()
        }

    /** Codec for [Double] values. */
    public val DoubleCodec: StoreCodec<Double> =
        object : StoreCodec<Double> {
            override fun encode(value: Double): String = value.toString()

            override fun decode(raw: String): Double = raw.toDouble()
        }

    /** Codec for [Boolean] values (`"1"` / `"0"`). */
    public val BooleanCodec: StoreCodec<Boolean> =
        object : StoreCodec<Boolean> {
            override fun encode(value: Boolean): String = if (value) "1" else "0"

            override fun decode(raw: String): Boolean =
                when (raw) {
                    "1",
                    "true" -> true
                    "0",
                    "false" -> false
                    else -> throw IllegalArgumentException("Invalid Boolean payload: '$raw'")
                }
        }

    /**
     * Codec for an [Enum] type by entry name, falling back to [fallback] when an unknown name is
     * read.
     */
    public fun <E : Enum<E>> enum(entries: List<E>, fallback: E): StoreCodec<E> =
        object : StoreCodec<E> {
            private val byName = entries.associateBy { it.name }

            override fun encode(value: E): String = value.name

            override fun decode(raw: String): E = byName[raw] ?: fallback
        }

    /** Wraps [element] in a lossless length-prefixed [List] codec. */
    public fun <T> list(element: StoreCodec<T>): StoreCodec<List<T>> =
        object : StoreCodec<List<T>> {
            override fun encode(value: List<T>): String =
                packFields(value.map { element.encode(it) })

            override fun decode(raw: String): List<T> = unpackFields(raw).map { element.decode(it) }
        }

    /** Wraps [inner] so `null` is distinguishable from empty strings. */
    public fun <T : Any> nullable(inner: StoreCodec<T>): StoreCodec<T?> =
        object : StoreCodec<T?> {
            override fun encode(value: T?): String =
                if (value == null) "N" else "V:${inner.encode(value)}"

            override fun decode(raw: String): T? =
                when {
                    raw == "N" -> null
                    raw.startsWith("V:") -> inner.decode(raw.substring(2))
                    else -> throw IllegalArgumentException("Invalid nullable payload")
                }
        }

    /**
     * Encodes an ordered list of string [fields] using length-prefixed framing (`<len>:<text>`).
     * Ideal for writing compact, zero-reflection codecs for custom data classes.
     */
    public fun packFields(fields: List<String>): String = buildString {
        append(fields.size)
        append('|')
        for (f in fields) {
            append(f.length)
            append(':')
            append(f)
        }
    }

    /** Decodes a payload produced by [packFields] back into its exact list of strings. */
    public fun unpackFields(raw: String): List<String> {
        if (raw.isEmpty()) return emptyList()
        val bar = raw.indexOf('|')
        require(bar > 0) { "Malformed packed fields header" }
        val count = raw.substring(0, bar).toInt()
        val out = ArrayList<String>(count)
        var pos = bar + 1
        repeat(count) {
            val colon = raw.indexOf(':', pos)
            require(colon > pos) { "Malformed field length at offset $pos" }
            val len = raw.substring(pos, colon).toInt()
            val start = colon + 1
            val end = start + len
            require(end <= raw.length) { "Truncated field at offset $start (need $len chars)" }
            out.add(raw.substring(start, end))
            pos = end
        }
        return out
    }
}
