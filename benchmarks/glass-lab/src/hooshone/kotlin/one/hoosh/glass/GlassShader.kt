// HooshOne glass: the Crow founder's own Compose Liquid Glass, kept here unmodified as a benchmark
// flavor and licensed with Crow under Apache-2.0. The normal radius in `gradRoundedRect` follows
// Kyant's Backdrop (Apache-2.0); see NOTICE.
package one.hoosh.glass

import org.intellij.lang.annotations.Language

/**
 * Liquid Glass in one pass, run after the platform blur on the backdrop under a glass surface:
 *
 * 1. **Shape**: a rounded rectangle (per-corner radii) as a signed distance field; the edge is
 *    antialiased here, so the surface needs no clip path or offscreen copy.
 * 2. **Refraction**: within `refractionHeight` of the edge, the backdrop is sampled further inward
 *    along the edge normal on a circular profile, so content bends at the rim like light through a
 *    lens. `depth` bends the normal toward the centre for a domed look.
 * 3. **Dispersion** (optional variant): red and blue sampled at slightly different refractions.
 * 4. **Vibrancy**: saturation, applied after the blur (a colour matrix commutes with it).
 * 5. **Tint**: mixed over the result.
 * 6. **Specular rim**: a thin line along the edge, lit by the angle between its normal and the
 *    light, added on top.
 *
 * Coordinates are in the glass layer, which is the surface plus `offset` of padding on each side
 * (so the blur has backdrop to read beyond the edge).
 */
@Language("AGSL")
private const val Common =
    """
uniform shader content;

uniform float2 size;
uniform float2 offset;
uniform float4 cornerRadii;
uniform float refractionHeight;
uniform float refractionAmount;
uniform float depth;
uniform float saturation;
layout(color) uniform half4 tint;
layout(color) uniform half4 rimColor;
uniform float rimWidth;
uniform float2 light;

float radiusAt(float2 p, float4 r) {
    if (p.x >= 0.0) return p.y <= 0.0 ? r.y : r.z;
    return p.y <= 0.0 ? r.x : r.w;
}

float sdRoundedRect(float2 p, float2 halfSize, float radius) {
    float2 q = abs(p) - (halfSize - float2(radius));
    return length(max(q, 0.0)) - radius + min(max(q.x, q.y), 0.0);
}

float2 gradRoundedRect(float2 p, float2 halfSize, float radius) {
    float2 q = abs(p) - (halfSize - float2(radius));
    if (q.x >= 0.0 || q.y >= 0.0) return sign(p) * normalize(max(q, 0.0) + 1e-4);
    float gx = step(q.y, q.x);
    return sign(p) * float2(gx, 1.0 - gx);
}

half3 finish(half3 c, float2 normal, float sd) {
    half lum = dot(c, half3(0.2126, 0.7152, 0.0722));
    c = mix(half3(lum), c, half(saturation));
    c = mix(c, tint.rgb, tint.a);
    // The rim: brightest on the edge facing the light and the one opposite it.
    float rim = clamp(1.0 + sd / rimWidth, 0.0, 1.0);
    float lit = abs(dot(normal, light));
    return c + rimColor.rgb * half(rimColor.a * rim * lit);
}
"""

@Language("AGSL")
internal const val LiquidGlassShader =
    Common +
        """
half4 main(float2 coord) {
    float2 halfSize = size * 0.5;
    float2 p = coord - offset - halfSize;
    float radius = min(radiusAt(p, cornerRadii), min(halfSize.x, halfSize.y));
    float sd = sdRoundedRect(p, halfSize, radius);
    float coverage = clamp(0.5 - sd, 0.0, 1.0);
    if (coverage <= 0.0) return half4(0.0);

    float gradRadius = min(radius * 1.5, min(halfSize.x, halfSize.y));
    float2 normal = gradRoundedRect(p, halfSize, gradRadius);
    float2 bend = normalize(normal + depth * normalize(p + 1e-4));
    float inside = min(-sd, refractionHeight);
    float x = 1.0 - inside / refractionHeight;
    float pull = (1.0 - sqrt(max(0.0, 1.0 - x * x))) * refractionAmount;
    half4 c = content.eval(coord - bend * pull);
    return half4(finish(c.rgb, normal, sd), 1.0) * half(coverage);
}
"""

@Language("AGSL")
internal const val LiquidGlassDispersionShader =
    Common +
        """
uniform float dispersion;

half4 main(float2 coord) {
    float2 halfSize = size * 0.5;
    float2 p = coord - offset - halfSize;
    float radius = min(radiusAt(p, cornerRadii), min(halfSize.x, halfSize.y));
    float sd = sdRoundedRect(p, halfSize, radius);
    float coverage = clamp(0.5 - sd, 0.0, 1.0);
    if (coverage <= 0.0) return half4(0.0);

    float gradRadius = min(radius * 1.5, min(halfSize.x, halfSize.y));
    float2 normal = gradRoundedRect(p, halfSize, gradRadius);
    float2 bend = normalize(normal + depth * normalize(p + 1e-4));
    float inside = min(-sd, refractionHeight);
    float x = 1.0 - inside / refractionHeight;
    float pull = (1.0 - sqrt(max(0.0, 1.0 - x * x))) * refractionAmount;
    float spread = pull * dispersion;
    half3 c = half3(
        content.eval(coord - bend * (pull + spread)).r,
        content.eval(coord - bend * pull).g,
        content.eval(coord - bend * (pull - spread)).b
    );
    return half4(finish(c, normal, sd), 1.0) * half(coverage);
}
"""
