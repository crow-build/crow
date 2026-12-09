package crow.compiler

import crow.compiler.fir.AgslValidator
import java.io.File
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Unit and property/fuzz tests for [AgslValidator]. */
class AgslValidatorTest {

    @Test
    fun parsesValidUniformsArraysAndMainVariants() {
        val shader =
            """
            // Commented out: uniform float ignored; #version 300 es; gl_FragColor;
            /* Block comment with { [ ( unbalanced delimiters and uniform badType x; */
            uniform float uTime;
            uniform half uAlpha, uBeta;
            uniform float2 uRes;
            uniform float4 rects[8];
            uniform float4[4] radii;
            layout(color) uniform half4 uTint;
            uniform int2 uGrid;
            uniform mat3 uTransform;
            uniform shader content;

            struct Helper { float v; };
            const float PI = 3.14159;

            half4 main(in float2 coord) {
                return content.eval(coord) * uTint;
            }
            """
                .trimIndent()

        val result = AgslValidator.validate(shader)
        assertEquals(emptyList(), result.errors, "Unexpected errors: ${result.errors}")
        assertFalse(result.hasMalformedUniform)
        assertEquals(
            setOf("uTime", "uAlpha", "uBeta", "uRes", "rects", "radii", "uTint", "uGrid", "uTransform", "content"),
            result.uniforms.keys,
        )
        assertTrue(result.uniforms.getValue("rects").isArray)
        assertEquals(8, result.uniforms.getValue("rects").arraySize)
        assertTrue(result.uniforms.getValue("radii").isArray)
        assertEquals(4, result.uniforms.getValue("radii").arraySize)
        assertTrue(result.uniforms.getValue("uTint").hasColorLayout)
        assertFalse(result.uniforms.getValue("uRes").hasColorLayout)

        // vec4 main(vec2 uv) and unnamed parameter forms are also valid AGSL.
        assertEquals(emptyList(), AgslValidator.validate("vec4 main(vec2 uv) { return vec4(1.0); }").errors)
        assertEquals(emptyList(), AgslValidator.validate("float4 main(float2) { return float4(1.0); }").errors)
        // A RuntimeShader's coordinate is a float2: half2 and float3 parameters are rejected.
        for (param in listOf("half2 c", "float3 c")) {
            assertTrue(
                AgslValidator.validate("half4 main($param) { return half4(1.0); }").errors.any {
                    "single 'float2'" in it.message
                },
                param,
            )
        }
    }

    @Test
    fun detectsUnbalancedDelimitersAndUnclosedBlockCommentsWithAccurateLines() {
        val unclosedBrace =
            """
            uniform float a;
            half4 main(float2 c) {
                return half4(1.0);
            """
                .trimIndent()
        val r1 = AgslValidator.validate(unclosedBrace)
        assertTrue(r1.errors.any { "Unclosed '{'" in it.message && it.line == 2 }, "${r1.errors}")

        val mismatched =
            """
            half4 main(float2 c) {
                return half4(1.0];
            }
            """
                .trimIndent()
        val r2 = AgslValidator.validate(mismatched)
        assertTrue(r2.errors.any { "Mismatched ']'" in it.message && it.line == 2 }, "${r2.errors}")

        val unclosedComment =
            """
            half4 main(float2 c) {
                /* oops never closed
                return half4(1.0);
            }
            """
                .trimIndent()
        val r3 = AgslValidator.validate(unclosedComment)
        assertTrue(r3.errors.any { "Unclosed block comment" in it.message && it.line == 2 }, "${r3.errors}")
    }

    @Test
    fun detectsMissingOrInvalidMainAndGlslOnlyConstructs() {
        assertTrue(
            AgslValidator.validate("uniform float u;").errors.any { "Missing AGSL entry point" in it.message }
        )
        assertTrue(
            AgslValidator.validate("void main() { gl_FragColor = vec4(1.0); }").errors.let { errs ->
                errs.any { "void main" in it.message } && errs.any { "gl_FragColor" in it.message }
            }
        )
        assertTrue(
            AgslValidator.validate("half4 main() { return half4(1.0); }").errors.any {
                "single 'float2'" in it.message
            }
        )
        assertTrue(
            AgslValidator.validate("float main(float2 c) { return 1.0; }").errors.any {
                "Invalid AGSL main() return type" in it.message
            }
        )
        val glsl =
            """
            #version 300 es
            precision highp float;
            varying vec2 vUv;
            uniform sampler2D uTex;
            half4 main(float2 coord) {
                return half4(texture2D(uTex, gl_FragCoord.xy));
            }
            """
                .trimIndent()
        val errs = AgslValidator.validate(glsl).errors.map { it.message }
        assertTrue(errs.any { "#version" in it }, "$errs")
        assertTrue(errs.any { "precision" in it }, "$errs")
        assertTrue(errs.any { "varying" in it }, "$errs")
        assertTrue(errs.any { "sampler2D" in it }, "$errs")
        assertTrue(errs.any { "texture2D" in it }, "$errs")
        assertTrue(errs.any { "gl_FragCoord" in it }, "$errs")
    }

    @Test
    fun detectsMalformedUniformDeclarations() {
        val missingSemi =
            """
            uniform float uA
            uniform float uB;
            half4 main(float2 c) { return half4(uA, uB, 0.0, 1.0); }
            """
                .trimIndent()
        val r1 = AgslValidator.validate(missingSemi)
        assertTrue(r1.hasMalformedUniform)
        assertTrue(r1.errors.any { "expected ';'" in it.message && it.line == 1 }, "${r1.errors}")
        assertTrue("uB" in r1.uniforms, "Parser should recover and parse subsequent uniform uB")

        val badType =
            """
            uniform bool uFlag;
            half4 main(float2 c) { return half4(1.0); }
            """
                .trimIndent()
        assertTrue(AgslValidator.validate(badType).errors.any { "Unsupported AGSL uniform type 'bool'" in it.message })

        val initialized =
            """
            uniform float uScale = 1.0;
            half4 main(float2 c) { return half4(uScale); }
            """
                .trimIndent()
        assertTrue(AgslValidator.validate(initialized).errors.any { "cannot have an initializer" in it.message })

        val duplicate =
            """
            uniform float uScale;
            uniform float uScale;
            half4 main(float2 c) { return half4(uScale); }
            """
                .trimIndent()
        assertTrue(AgslValidator.validate(duplicate).errors.any { "Duplicate AGSL uniform" in it.message })
    }

    @Test
    fun allExistingRepositoryShadersValidateWithZeroErrors() {
        val repoRoot = File("..").canonicalFile
        val shaderFiles =
            listOf(
                File(repoRoot, "apps/showcase/src/main/kotlin/crow/showcase/glass/GlassShaderStudio.kt"),
                File(repoRoot, "benchmarks/e1/src/main/kotlin/crow/bench/e1/DemoScreen.kt"),
                File(repoRoot, "crow-ui/src/main/kotlin/crow/ui/node/GlassEngine.kt"),
                File(repoRoot, "crow-ui/src/test/kotlin/crow/ui/node/ShaderTest.kt"),
                File(repoRoot, "crow-ui/src/test/kotlin/crow/ui/node/TextBrushAndShimmerTest.kt"),
            )

        // Extract every triple-quoted string containing `half4 main(` (plus GlassEngine's Field + Liquid/Shadow).
        val tripleQuoteRegex = Regex("\"\"\"([\\s\\S]*?)\"\"\"")
        var checkedCount = 0
        for (file in shaderFiles) {
            assertTrue(file.isFile, "Missing repo shader file: ${file.absolutePath}")
            val text = file.readText()
            val matches = tripleQuoteRegex.findAll(text).map { it.groupValues[1] }.toList()
            for (raw in matches) {
                if ("half4 main(" in raw || "vec4 main(" in raw) {
                    val result = AgslValidator.validate(raw)
                    assertEquals(
                        emptyList(),
                        result.errors,
                        "Unexpected AGSL error in ${file.name}:\n${result.errors}\n--- source ---\n$raw",
                    )
                    checkedCount++
                }
            }
        }
        assertTrue(checkedCount >= 10, "Expected to validate at least 10 repo shaders, got $checkedCount")
    }

    @Test
    fun fuzzTokenizerAndValidatorNeverCrashAndPreserveOffsetInvariants() {
        val alphabet =
            "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789_ \t\r\n{}()[]/*;#,.=+-<>!\"'\\@\u00E9\u4E2D"
        val snippets =
            listOf(
                "uniform ",
                "layout(color) ",
                "half4 ",
                "float2 ",
                "main(",
                "/* ",
                " */",
                "// ",
                "#version ",
                "precision ",
                "varying ",
                "rects[8]",
                "0x1f",
                "1e-4",
                "1e+",
                ";",
                ",",
                "{",
                "}",
                "(",
                ")",
                "[",
                "]",
                "\n",
                "\r\n",
            )
        val rng = Random(0xC00A651)

        // Pure random character streams (1,000 seeds).
        repeat(1_000) {
            val len = rng.nextInt(0, 200)
            val sb = StringBuilder(len)
            repeat(len) { sb.append(alphabet[rng.nextInt(alphabet.length)]) }
            verifyInvariants(sb.toString())
        }

        // Token-soup / mutation streams targeting parser state transitions (1,000 seeds).
        repeat(1_000) {
            val parts = rng.nextInt(1, 30)
            val sb = StringBuilder()
            repeat(parts) { sb.append(snippets[rng.nextInt(snippets.size)]) }
            verifyInvariants(sb.toString())
        }
    }

    private fun verifyInvariants(source: String) {
        val tokResult = AgslValidator.tokenize(source)
        var prevEnd = 0
        for (tok in tokResult.tokens) {
            assertTrue(tok.startOffset >= prevEnd, "Tokens must be non-overlapping and ordered")
            assertTrue(tok.endOffset > tok.startOffset, "Tokens must be non-empty")
            assertTrue(tok.endOffset <= source.length, "Token endOffset out of bounds")
            assertEquals(source.substring(tok.startOffset, tok.endOffset), tok.text)
            assertTrue(tok.line >= 1 && tok.column >= 1)
            prevEnd = tok.endOffset
        }

        val valResult = AgslValidator.validate(source)
        for (err in valResult.errors) {
            assertTrue(err.startOffset in 0..source.length, "Error startOffset out of bounds: $err")
            assertTrue(err.endOffset in err.startOffset..source.length, "Error endOffset out of bounds: $err")
            assertTrue(err.line >= 1 && err.column >= 1, "Error line/col must be >= 1: $err")
        }
        for (u in valResult.uniforms.values) {
            assertTrue(u.nameStartOffset in 0 until source.length)
            assertTrue(u.nameEndOffset in (u.nameStartOffset + 1)..source.length)
            assertEquals(u.name, source.substring(u.nameStartOffset, u.nameEndOffset))
        }
    }
}
