package crow.ui.node

import android.graphics.RuntimeShader

private val uniform = Regex("""uniform (?:float|half)([234]?) (\w+)(?:\[(\d+)])?;""")

/**
 * One of [GlassShaders] in the Skia that Robolectric draws with, which is older than any phone's:
 * it knows no color qualifier (plain vectors do) and no `eval()`. Every uniform starts at zero,
 * which that Skia doesn't promise; a test sets the ones it is about.
 */
internal fun glassShader(source: String): RuntimeShader {
    val plain = source.replace("layout(color) ", "").replace("content.eval(", "sample(content, ")
    val shader = RuntimeShader(plain)
    for (match in uniform.findAll(plain)) {
        val (width, name, count) = match.destructured
        val floats = (width.toIntOrNull() ?: 1) * (count.toIntOrNull() ?: 1)
        shader.setFloatUniform(name, FloatArray(floats))
    }
    return shader
}
