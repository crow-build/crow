package crow.ui

/** How a gradient extends beyond its start and end bounds. */
public enum class TileMode {
    /** Repeats the edge color outside the gradient bounds. */
    Clamp,

    /** Repeats the gradient pattern from the beginning. */
    Repeat,

    /** Repeats the gradient pattern, mirroring every other cycle. */
    Mirror,
}

/**
 * Describes how a surface, shape, or text is filled: a [SolidColor], a [LinearGradient], a
 * [RadialGradient], a [SweepGradient], or a platform shader brush (such as Android AGSL
 * [ShaderBrush]).
 *
 * A brush is a lightweight description, never a mutable platform shader. Each node that draws a
 * brush caches its own platform shader on first draw, so two nodes sharing the same [Brush]
 * instance never race on sizes or uniforms.
 */
public sealed class Brush {
    /** Factory methods for constructing solid and gradient [Brush]es. */
    public companion object {
        /** A brush that fills with a single ARGB [color]. */
        public fun solid(color: Int): SolidColor = SolidColor(color)

        /**
         * A linear gradient across [colors] from ([startX], [startY]) to ([endX], [endY]) in local
         * px; [Float.POSITIVE_INFINITY] resolves to the drawing area's width or height.
         */
        public fun linearGradient(
            colors: List<Int>,
            stops: List<Float>? = null,
            startX: Float = 0f,
            startY: Float = 0f,
            endX: Float = Float.POSITIVE_INFINITY,
            endY: Float = Float.POSITIVE_INFINITY,
            tileMode: TileMode = TileMode.Clamp,
        ): LinearGradient = LinearGradient(colors, stops, startX, startY, endX, endY, tileMode)

        /** A top-to-bottom linear gradient across [colors]. */
        public fun verticalGradient(
            colors: List<Int>,
            stops: List<Float>? = null,
            startY: Float = 0f,
            endY: Float = Float.POSITIVE_INFINITY,
            tileMode: TileMode = TileMode.Clamp,
        ): LinearGradient =
            LinearGradient(
                colors,
                stops,
                startX = 0f,
                startY = startY,
                endX = 0f,
                endY = endY,
                tileMode = tileMode,
            )

        /** A left-to-right linear gradient across [colors]. */
        public fun horizontalGradient(
            colors: List<Int>,
            stops: List<Float>? = null,
            startX: Float = 0f,
            endX: Float = Float.POSITIVE_INFINITY,
            tileMode: TileMode = TileMode.Clamp,
        ): LinearGradient =
            LinearGradient(
                colors,
                stops,
                startX = startX,
                startY = 0f,
                endX = endX,
                endY = 0f,
                tileMode = tileMode,
            )

        /**
         * A radial gradient across [colors] centered at ([centerX], [centerY]) with [radius] in
         * local px; [Float.NaN] defaults to the center and half the longer side of the area.
         */
        public fun radialGradient(
            colors: List<Int>,
            stops: List<Float>? = null,
            centerX: Float = Float.NaN,
            centerY: Float = Float.NaN,
            radius: Float = Float.NaN,
            tileMode: TileMode = TileMode.Clamp,
        ): RadialGradient = RadialGradient(colors, stops, centerX, centerY, radius, tileMode)

        /**
         * A sweep (angular) gradient across [colors] around ([centerX], [centerY]) in local px;
         * [Float.NaN] defaults to the center of the drawing area.
         */
        public fun sweepGradient(
            colors: List<Int>,
            stops: List<Float>? = null,
            centerX: Float = Float.NaN,
            centerY: Float = Float.NaN,
        ): SweepGradient = SweepGradient(colors, stops, centerX, centerY)
    }
}

/**
 * A [Brush] that paints a single ARGB `color`.
 *
 * @param color ARGB fill or stroke color.
 */
public class SolidColor(public val color: Int) : Brush() {
    override fun equals(other: Any?): Boolean = other is SolidColor && color == other.color

    override fun hashCode(): Int = color

    override fun toString(): String =
        "SolidColor(0x${color.toUInt().toString(16).padStart(8, '0')})"
}

/**
 * A linear gradient [Brush] across `colors` (at least two) with optional normalized `stops` in
 * `0f..1f`. Coordinates are in the drawing area's local px; [Float.POSITIVE_INFINITY] (the default
 * for `endX` and `endY`) resolves to the area's width or height.
 *
 * @param colors Ordered ARGB color stops (minimum 2).
 * @param stops Optional normalized positions in `0f..1f` matching `colors.size`, or `null` for even
 *   spacing.
 * @param startX Starting X coordinate in local px (non-finite resolves to width).
 * @param startY Starting Y coordinate in local px (non-finite resolves to height).
 * @param endX Ending X coordinate in local px (non-finite resolves to width).
 * @param endY Ending Y coordinate in local px (non-finite resolves to height).
 * @param tileMode Behavior outside the gradient endpoints.
 */
public class LinearGradient(
    public val colors: List<Int>,
    public val stops: List<Float>? = null,
    public val startX: Float = 0f,
    public val startY: Float = 0f,
    public val endX: Float = Float.POSITIVE_INFINITY,
    public val endY: Float = Float.POSITIVE_INFINITY,
    public val tileMode: TileMode = TileMode.Clamp,
) : Brush() {
    init {
        require(colors.size >= 2) { "LinearGradient needs at least 2 colors, got ${colors.size}" }
        require(stops == null || stops.size == colors.size) {
            "LinearGradient stops (${stops?.size}) must match colors (${colors.size})"
        }
    }

    internal val colorArray: IntArray = colors.toIntArray()
    internal val stopArray: FloatArray? = stops?.toFloatArray()
    internal val dependsOnSize: Boolean =
        !startX.isFinite() || !startY.isFinite() || !endX.isFinite() || !endY.isFinite()

    override fun equals(other: Any?): Boolean =
        other is LinearGradient &&
            colors == other.colors &&
            stops == other.stops &&
            startX == other.startX &&
            startY == other.startY &&
            endX == other.endX &&
            endY == other.endY &&
            tileMode == other.tileMode

    override fun hashCode(): Int {
        var r = colors.hashCode()
        r = 31 * r + (stops?.hashCode() ?: 0)
        r = 31 * r + startX.hashCode()
        r = 31 * r + startY.hashCode()
        r = 31 * r + endX.hashCode()
        r = 31 * r + endY.hashCode()
        r = 31 * r + tileMode.hashCode()
        return r
    }

    override fun toString(): String = "LinearGradient(colors=${colors.size}, tileMode=$tileMode)"
}

/**
 * A radial gradient [Brush] across `colors` (at least two) with optional normalized `stops` in
 * `0f..1f`. Coordinates are in the drawing area's local px; [Float.NaN] (the default) centers the
 * gradient in the drawing area with a radius of half the longer side.
 *
 * @param colors Ordered ARGB color stops (minimum 2).
 * @param stops Optional normalized positions in `0f..1f` matching `colors.size`, or `null` for even
 *   spacing.
 * @param centerX Center X in local px, or [Float.NaN] for horizontal center.
 * @param centerY Center Y in local px, or [Float.NaN] for vertical center.
 * @param radius Gradient radius in px, or [Float.NaN] for half the longer dimension.
 * @param tileMode Behavior outside `radius`.
 */
public class RadialGradient(
    public val colors: List<Int>,
    public val stops: List<Float>? = null,
    public val centerX: Float = Float.NaN,
    public val centerY: Float = Float.NaN,
    public val radius: Float = Float.NaN,
    public val tileMode: TileMode = TileMode.Clamp,
) : Brush() {
    init {
        require(colors.size >= 2) { "RadialGradient needs at least 2 colors, got ${colors.size}" }
        require(stops == null || stops.size == colors.size) {
            "RadialGradient stops (${stops?.size}) must match colors (${colors.size})"
        }
    }

    internal val colorArray: IntArray = colors.toIntArray()
    internal val stopArray: FloatArray? = stops?.toFloatArray()
    internal val dependsOnSize: Boolean =
        !centerX.isFinite() || !centerY.isFinite() || !radius.isFinite()

    override fun equals(other: Any?): Boolean =
        other is RadialGradient &&
            colors == other.colors &&
            stops == other.stops &&
            centerX.equals(other.centerX) &&
            centerY.equals(other.centerY) &&
            radius.equals(other.radius) &&
            tileMode == other.tileMode

    override fun hashCode(): Int {
        var r = colors.hashCode()
        r = 31 * r + (stops?.hashCode() ?: 0)
        r = 31 * r + centerX.hashCode()
        r = 31 * r + centerY.hashCode()
        r = 31 * r + radius.hashCode()
        r = 31 * r + tileMode.hashCode()
        return r
    }

    override fun toString(): String = "RadialGradient(colors=${colors.size}, tileMode=$tileMode)"
}

/**
 * A sweep (angular) gradient [Brush] across `colors` (at least two) with optional normalized
 * `stops` in `0f..1f`, sweeping clockwise from 3 o'clock around ([centerX], [centerY]) in the
 * drawing area's local px. [Float.NaN] (the default) centers the gradient in the drawing area.
 *
 * @param colors Ordered ARGB color stops (minimum 2).
 * @param stops Optional normalized positions in `0f..1f` matching `colors.size`, or `null` for even
 *   spacing.
 * @param centerX Center X in local px, or [Float.NaN] for horizontal center.
 * @param centerY Center Y in local px, or [Float.NaN] for vertical center.
 */
public class SweepGradient(
    public val colors: List<Int>,
    public val stops: List<Float>? = null,
    public val centerX: Float = Float.NaN,
    public val centerY: Float = Float.NaN,
) : Brush() {
    init {
        require(colors.size >= 2) { "SweepGradient needs at least 2 colors, got ${colors.size}" }
        require(stops == null || stops.size == colors.size) {
            "SweepGradient stops (${stops?.size}) must match colors (${colors.size})"
        }
    }

    internal val colorArray: IntArray = colors.toIntArray()
    internal val stopArray: FloatArray? = stops?.toFloatArray()
    internal val dependsOnSize: Boolean = !centerX.isFinite() || !centerY.isFinite()

    override fun equals(other: Any?): Boolean =
        other is SweepGradient &&
            colors == other.colors &&
            stops == other.stops &&
            centerX.equals(other.centerX) &&
            centerY.equals(other.centerY)

    override fun hashCode(): Int {
        var r = colors.hashCode()
        r = 31 * r + (stops?.hashCode() ?: 0)
        r = 31 * r + centerX.hashCode()
        r = 31 * r + centerY.hashCode()
        return r
    }

    override fun toString(): String = "SweepGradient(colors=${colors.size})"
}

/**
 * Receiver for a [ShaderBrush]'s `uniforms` block, running inside the node's tracked draw pass on
 * platforms supporting runtime shaders (Android API 33+). Any signal or animation read here
 * re-records only this node when it changes.
 */
public class ShaderUniforms internal constructor() {
    /** The drawing area's width in px. */
    public var width: Float = 0f
        internal set

    /** The drawing area's height in px. */
    public var height: Float = 0f
        internal set

    // Typed as Any? so pre-API 33 ART never resolves android.graphics.RuntimeShader on this class.
    internal var runtimeShader: Any? = null

    /** Sets a `uniform float` (or `uniform half`) named [name] to [value]. */
    public fun float(name: String, value: Float) {
        val s =
            runtimeShader
                ?: error("ShaderUniforms can only be used inside a ShaderBrush uniforms block")
        setPlatformShaderFloat(s, name, value)
    }

    /** Sets a `uniform float2` (or `uniform half2`) named [name] to ([x], [y]). */
    public fun float2(name: String, x: Float, y: Float) {
        val s =
            runtimeShader
                ?: error("ShaderUniforms can only be used inside a ShaderBrush uniforms block")
        setPlatformShaderFloat2(s, name, x, y)
    }

    /** Sets a `uniform float3` (or `uniform half3`) named [name] to ([x], [y], [z]). */
    public fun float3(name: String, x: Float, y: Float, z: Float) {
        val s =
            runtimeShader
                ?: error("ShaderUniforms can only be used inside a ShaderBrush uniforms block")
        setPlatformShaderFloat3(s, name, x, y, z)
    }

    /** Sets a `uniform float4` (or `uniform half4`) named [name] to ([x], [y], [z], [w]). */
    public fun float4(name: String, x: Float, y: Float, z: Float, w: Float) {
        val s =
            runtimeShader
                ?: error("ShaderUniforms can only be used inside a ShaderBrush uniforms block")
        setPlatformShaderFloat4(s, name, x, y, z, w)
    }

    /**
     * Sets a float/half uniform array or matrix (such as `uniform float4 rects[8]` or
     * `uniform float3x3 transform`) named [name] to [values].
     */
    public fun floatArray(name: String, values: FloatArray) {
        val s =
            runtimeShader
                ?: error("ShaderUniforms can only be used inside a ShaderBrush uniforms block")
        setPlatformShaderFloatArray(s, name, values)
    }

    /** Sets a `uniform int` (or `uniform short`) named [name] to [value]. */
    public fun int(name: String, value: Int) {
        val s =
            runtimeShader
                ?: error("ShaderUniforms can only be used inside a ShaderBrush uniforms block")
        setPlatformShaderInt(s, name, value)
    }

    /** Sets a `uniform int2` (or `uniform short2`) named [name] to ([x], [y]). */
    public fun int2(name: String, x: Int, y: Int) {
        val s =
            runtimeShader
                ?: error("ShaderUniforms can only be used inside a ShaderBrush uniforms block")
        setPlatformShaderInt2(s, name, x, y)
    }

    /** Sets a `uniform int3` (or `uniform short3`) named [name] to ([x], [y], [z]). */
    public fun int3(name: String, x: Int, y: Int, z: Int) {
        val s =
            runtimeShader
                ?: error("ShaderUniforms can only be used inside a ShaderBrush uniforms block")
        setPlatformShaderInt3(s, name, x, y, z)
    }

    /** Sets a `uniform int4` (or `uniform short4`) named [name] to ([x], [y], [z], [w]). */
    public fun int4(name: String, x: Int, y: Int, z: Int, w: Int) {
        val s =
            runtimeShader
                ?: error("ShaderUniforms can only be used inside a ShaderBrush uniforms block")
        setPlatformShaderInt4(s, name, x, y, z, w)
    }

    /**
     * Sets an int/short uniform array (such as `uniform int flags[4]` or `uniform int2 pts[4]`)
     * named [name] to [values].
     */
    public fun intArray(name: String, values: IntArray) {
        val s =
            runtimeShader
                ?: error("ShaderUniforms can only be used inside a ShaderBrush uniforms block")
        setPlatformShaderIntArray(s, name, values)
    }

    /**
     * Sets a color uniform (`layout(color) uniform half4` or `float4`) named [name] to the ARGB
     * color [argb].
     */
    public fun color(name: String, argb: Int) {
        val s =
            runtimeShader
                ?: error("ShaderUniforms can only be used inside a ShaderBrush uniforms block")
        setPlatformShaderColor(s, name, argb)
    }
}

/**
 * A fragment shader [Brush] (AGSL on Android API 33+ hardware-accelerated canvases, RFC §8.4);
 * below API 33 or on software canvases, `fallback` draws instead.
 *
 * Each node that draws this brush compiles and caches its own shader keyed by [ShaderBrush]
 * instance identity, so allocate a [ShaderBrush] once (outside draw blocks) and share it safely
 * across nodes of different sizes without racing on uniforms.
 *
 * The `uniforms` block runs inside the node's tracked draw pass on the UI thread: signals or
 * animations read in it re-record only that node (no re-measure, no remount). If `agsl` declares
 * `uniform float uTime` (or `uniform half uTime`), Crow UI feeds elapsed seconds from
 * `crow-motion`'s clock while the node is visible and active, and pauses frame requests
 * automatically when hidden, dormant, or detached.
 *
 * @param agsl AGSL shader source code.
 * @param fallback [Brush] drawn below API 33 or on non-hardware-accelerated canvases.
 * @param uniforms Tracked draw-phase block configuring shader uniforms before each draw.
 */
public class ShaderBrush(
    public val agsl: String,
    public val fallback: Brush,
    public val uniforms: ShaderUniforms.() -> Unit = {},
) : Brush() {
    /** Whether [agsl] declares a `uTime` uniform driven automatically by `crow-motion`'s clock. */
    internal val hasTimeUniform: Boolean = declaresTimeUniform(agsl)

    internal companion object {
        private val COMMENT_REGEX = Regex("""//[^\n]*|/\*[\s\S]*?\*/""")
        private val TIME_UNIFORM_REGEX = Regex("""\buniform\s+(?:float|half)\s+uTime\b""")

        internal fun declaresTimeUniform(agsl: String): Boolean =
            TIME_UNIFORM_REGEX.containsMatchIn(COMMENT_REGEX.replace(agsl, " "))
    }
}
