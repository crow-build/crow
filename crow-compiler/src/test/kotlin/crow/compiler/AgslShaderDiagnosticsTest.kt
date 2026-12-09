package crow.compiler

import crow.compiler.fir.AgslShaderChecker
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** K2 FIR diagnostic tests for build-time AGSL validation (`CR4001`–`CR4005`). */
class AgslShaderDiagnosticsTest {

    /**
     * Minimal `crow.ui` stubs matching the real public signatures of `ShaderBrush`, `ShaderUniforms`,
     * and `Modifier.contentShader` (since `:crow-compiler` is pure JVM and does not depend on
     * Android `:crow-ui`).
     */
    private val uiStubs =
        """
        package crow.ui

        open class Brush
        class SolidColor(val color: Int) : Brush()
        open class Modifier {
            companion object : Modifier()
        }

        class ShaderUniforms {
            val width: Float = 0f
            val height: Float = 0f
            fun float(name: String, value: Float) {}
            fun float2(name: String, x: Float, y: Float) {}
            fun float3(name: String, x: Float, y: Float, z: Float) {}
            fun float4(name: String, x: Float, y: Float, z: Float, w: Float) {}
            fun floatArray(name: String, values: FloatArray) {}
            fun int(name: String, value: Int) {}
            fun int2(name: String, x: Int, y: Int) {}
            fun int3(name: String, x: Int, y: Int, z: Int) {}
            fun int4(name: String, x: Int, y: Int, z: Int, w: Int) {}
            fun intArray(name: String, values: IntArray) {}
            fun color(name: String, argb: Int) {}
        }

        class ShaderBrush(
            val agsl: String,
            val fallback: Brush,
            val uniforms: ShaderUniforms.() -> Unit = {},
        ) : Brush()

        fun Modifier.contentShader(
            agsl: String,
            contentUniform: String = "content",
            uniforms: ShaderUniforms.() -> Unit = {},
        ): Modifier = this
        """
            .trimIndent()

    private fun compile(
        name: String,
        appCode: String,
        extraFiles: Map<String, String> = emptyMap(),
        dependencies: List<TestCompiler.Result> = emptyList(),
    ): TestCompiler.Result {
        val sources = LinkedHashMap<String, String>()
        sources["UiStubs.kt"] = uiStubs
        sources.putAll(extraFiles)
        sources["App.kt"] = appCode
        return TestCompiler.compile(name, sources, dependencies)
    }

    private fun codes(result: TestCompiler.Result): List<String> =
        Regex("""\[(CR4\d{3})]""").findAll(result.messages).map { it.groupValues[1] }.toList()

    @Test
    fun validShaderBrushAndContentShaderWithAllTypedSettersProduceZeroDiagnostics() {
        val result =
            compile(
                "agsl-valid",
                """
                import crow.ui.*

                private const val HEADER = "uniform float2 uRes;\n"
                private val FULL_SHADER =
                    (HEADER +
                        ""${'"'}
                        uniform float uTime;
                        uniform half uScale;
                        uniform float3 uPos;
                        uniform float4 uRect;
                        uniform float4 uRects[4];
                        uniform mat3 uMat;
                        uniform int uMode;
                        uniform int2 uGrid;
                        uniform int3 uTriple;
                        uniform int4 uQuad;
                        uniform int uFlags[2];
                        layout(color) uniform half4 uTint;
                        half4 main(float2 coord) {
                            return uTint;
                        }
                        ""${'"'})
                        .trimIndent()

                private val POST_SHADER =
                    ""${'"'}
                    |uniform shader content;
                    |uniform float uAmount;
                    |half4 main(float2 coord) {
                    |    return content.eval(coord) * uAmount;
                    |}
                    ""${'"'}
                        .trimMargin()

                private val CUSTOM_CONTENT =
                    ""${'"'}
                    >uniform shader src;
                    >vec4 main(vec2 uv) { return src.eval(uv); }
                    ""${'"'}
                        .trimMargin(">")

                fun ok() {
                    ShaderBrush(FULL_SHADER, SolidColor(0)) {
                        float2("uRes", width, height)
                        float("uScale", 1f)
                        float3("uPos", 1f, 2f, 3f)
                        float4("uRect", 0f, 0f, width, height)
                        floatArray("uRects", floatArrayOf(0f))
                        floatArray("uMat", floatArrayOf(1f))
                        int("uMode", 1)
                        int2("uGrid", 2, 3)
                        int3("uTriple", 1, 2, 3)
                        int4("uQuad", 1, 2, 3, 4)
                        intArray("uFlags", intArrayOf(1, 0))
                        color("uTint", 0xFFFFFFFF.toInt())
                    }
                    Modifier.contentShader(POST_SHADER) {
                        float("uAmount", 0.5f)
                    }
                    Modifier.contentShader(CUSTOM_CONTENT, contentUniform = "src")
                }
                """
                    .trimIndent(),
            )
        assertTrue(result.ok, result.messages)
        assertEquals(emptyList(), codes(result), result.messages)
    }

    @Test
    fun cr4001CatchesStructuralErrorsGlslConstructsAndMissingContentUniform() {
        val result =
            compile(
                "agsl-cr4001",
                """
                import crow.ui.*

                fun broken() {
                    // 1. Unclosed brace
                    ShaderBrush("half4 main(float2 c) { return half4(1.0);", SolidColor(0))
                    // 2. Missing main
                    ShaderBrush("uniform float x;", SolidColor(0)) { float("x", 1f) }
                    // 3. GLSL-only void main + gl_FragColor
                    ShaderBrush("void main() { gl_FragColor = vec4(1.0); }", SolidColor(0))
                    // 4. Malformed uniform (missing semicolon): no CR4002 noise for its setters
                    ShaderBrush("uniform float x half4 main(float2 c) { return half4(x); }", SolidColor(0)) {
                        float("y", 1f)
                    }
                    // 5. contentShader missing default `uniform shader content;`
                    Modifier.contentShader("half4 main(float2 c) { return half4(1.0); }")
                    // 6. contentShader with non-shader `content` uniform
                    Modifier.contentShader("uniform float content; half4 main(float2 c) { return half4(content); }") {
                        float("content", 1f)
                    }
                    // 7. contentShader with custom `contentUniform` missing
                    Modifier.contentShader(
                        "uniform shader content; half4 main(float2 c) { return content.eval(c); }",
                        contentUniform = "backdrop",
                    )
                }
                """
                    .trimIndent(),
            )
        assertFalse(result.ok, "CR4001 must fail compilation:\n${result.messages}")
        val found = codes(result)
        assertTrue(found.all { it == "CR4001" || it == "CR4005" }, "Unexpected codes $found:\n${result.messages}")
        assertTrue(found.count { it == "CR4001" } >= 7, "Expected >= 7 CR4001 errors:\n${result.messages}")
        assertTrue("Unclosed '{'" in result.messages, result.messages)
        assertTrue("Missing AGSL entry point" in result.messages, result.messages)
        assertTrue("void main" in result.messages, result.messages)
        assertTrue("gl_FragColor" in result.messages, result.messages)
        assertTrue("expected ';'" in result.messages, result.messages)
        assertTrue("requires 'uniform shader content;'" in result.messages, result.messages)
        assertTrue("found 'float'" in result.messages, result.messages)
        assertTrue("requires 'uniform shader backdrop;'" in result.messages, result.messages)
    }

    @Test
    fun cr4001PointsToExactAgslLineAndColumnInsideTrimIndentLiteral() {
        // Line numbers in App.kt:
        // 1: import crow.ui.*
        // 2:
        // 3: fun test() {
        // 4:     ShaderBrush(
        // 5:         """
        // 6:         uniform float uOk;
        // 7:         uniform bool uBad;
        // 8:         half4 main(float2 c) { return half4(uOk); }
        // 9:         """.trimIndent(),
        // 10:        SolidColor(0),
        // 11:    )
        // 12: }
        val result =
            compile(
                "agsl-loc",
                """
                import crow.ui.*

                fun test() {
                    ShaderBrush(
                        ""${'"'}
                        uniform float uOk;
                        uniform bool uBad;
                        half4 main(float2 c) { return half4(uOk); }
                        ""${'"'}.trimIndent(),
                        SolidColor(0),
                    )
                }
                """
                    .trimIndent(),
            )
        assertFalse(result.ok, result.messages)
        // Line 7 in App.kt has `        uniform bool uBad;` -> `bool` starts at column 17 (1-based).
        assertTrue(
            "App.kt:7:17" in result.messages && "CR4001" in result.messages && "line 2:9" in result.messages,
            "Expected exact Kotlin line:col (App.kt:7:17) and AGSL line:col (line 2:9):\n${result.messages}",
        )
    }

    @Test
    fun cr4002AndCr4003CatchUnknownUniformsAndTypeMismatches() {
        val result =
            compile(
                "agsl-cr4002-cr4003",
                """
                import crow.ui.*

                private const val SHADER =
                    ""${'"'}
                    uniform float uA;
                    uniform float2 uB;
                    uniform half3 uC;
                    uniform float4 uArr[4];
                    uniform int uCount;
                    uniform int2 uGrid;
                    half4 main(float2 c) { return half4(1.0); }
                    ""${'"'}

                fun badUniforms() {
                    ShaderBrush(SHADER, SolidColor(0)) {
                        float("uTypo", 1f)             // CR4002
                        float("uB", 1f)                // CR4003 (float on float2)
                        float2("uA", 1f, 2f)           // CR4003 (float2 on float)
                        color("uC", 0xFF000000.toInt())// CR4003 (color on half3)
                        float4("uArr", 1f, 2f, 3f, 4f) // CR4003 (scalar setter on array[4])
                        float("uCount", 1f)            // CR4003 (float on int)
                        int("uGrid", 1)                // CR4003 (int on int2)
                        intArray("uArr", intArrayOf(1))// CR4003 (intArray on float4[4])
                        floatArray("uGrid", floatArrayOf(1f)) // CR4003 (floatArray on int2)
                    }
                }
                """
                    .trimIndent(),
            )
        assertFalse(result.ok, result.messages)
        val found = codes(result)
        assertEquals(1, found.count { it == "CR4002" }, result.messages)
        assertEquals(8, found.count { it == "CR4003" }, result.messages)
        assertTrue("'uTypo' is not declared" in result.messages, result.messages)
        assertTrue("use 'floatArray(...)'" in result.messages, result.messages)
    }

    @Test
    fun cr4004WarnsOnColorWithoutLayoutColorAndSupportsSuppress() {
        val result =
            compile(
                "agsl-cr4004",
                """
                import crow.ui.*

                private const val PLAIN_COLOR =
                    ""${'"'}
                    uniform half4 uTint;
                    half4 main(float2 c) { return uTint; }
                    ""${'"'}

                fun warns() {
                    ShaderBrush(PLAIN_COLOR, SolidColor(0)) {
                        color("uTint", 0xFF00FF00.toInt())
                    }
                }

                @Suppress("CR4004")
                fun suppressed() {
                    ShaderBrush(PLAIN_COLOR, SolidColor(0)) {
                        color("uTint", 0xFF00FF00.toInt())
                    }
                }
                """
                    .trimIndent(),
            )
        assertTrue(result.ok, "CR4004 must be a warning, not an error:\n${result.messages}")
        assertEquals(listOf("CR4004"), codes(result), result.messages)
    }

    @Test
    fun cr4005WarnsOnUnusedUniformsExcludesUTimeAndContentAndAvoidsFalsePositives() {
        val result =
            compile(
                "agsl-cr4005",
                """
                import crow.ui.*

                private const val TWO_UNIFORMS =
                    ""${'"'}
                    uniform float uTime;
                    uniform float uAlpha;
                    uniform float uUnused;
                    half4 main(float2 c) { return half4(uTime, uAlpha, uUnused, 1.0); }
                    ""${'"'}

                private const val CONTENT_WITH_TIME =
                    ""${'"'}
                    uniform shader content;
                    uniform float uTime;
                    half4 main(float2 c) { return content.eval(c) * uTime; }
                    ""${'"'}

                fun ShaderUniforms.applyCommon() {
                    float("uAlpha", 1f)
                    float("uUnused", 1f)
                }

                fun helper(u: ShaderUniforms) {
                    u.float("uAlpha", 1f)
                    u.float("uUnused", 1f)
                }

                fun checks(dynamicName: String, sharedBlock: ShaderUniforms.() -> Unit) {
                    // 1. Missing uUnused (uTime excluded on ShaderBrush) -> 1 CR4005
                    ShaderBrush(TWO_UNIFORMS, SolidColor(0)) {
                        float("uAlpha", 0.5f)
                    }
                    // 2. Omitted uniforms block on ShaderBrush -> 2 CR4005 (uAlpha, uUnused; uTime excluded)
                    ShaderBrush(TWO_UNIFORMS, SolidColor(0))
                    // 3. contentShader does NOT auto-feed uTime -> 1 CR4005 (content excluded, uTime flagged)
                    Modifier.contentShader(CONTENT_WITH_TIME)

                    // Zero false-positive cases:
                    // 4. Indirect lambda variable
                    ShaderBrush(TWO_UNIFORMS, SolidColor(0), uniforms = sharedBlock)
                    // 5. Dynamic uniform name inside lambda
                    ShaderBrush(TWO_UNIFORMS, SolidColor(0)) {
                        float(dynamicName, 1f)
                    }
                    // 6. Extension helper on ShaderUniforms
                    ShaderBrush(TWO_UNIFORMS, SolidColor(0)) {
                        applyCommon()
                    }
                    // 7. Passing `this` to a helper
                    ShaderBrush(TWO_UNIFORMS, SolidColor(0)) {
                        helper(this)
                    }
                }

                @Suppress("CR4005")
                fun suppressed() {
                    ShaderBrush(TWO_UNIFORMS, SolidColor(0))
                }
                """
                    .trimIndent(),
            )
        assertTrue(result.ok, "CR4005 must be a warning, not an error:\n${result.messages}")
        assertEquals(listOf("CR4005", "CR4005", "CR4005", "CR4005"), codes(result), result.messages)
    }

    @Test
    fun nonConstantSourcesSkipSilentlyAndCrossFileConstValWorks() {
        val result =
            compile(
                "agsl-nonconst-crossfile",
                appCode =
                    """
                    import crow.ui.*

                    fun nonConstant(dynamicAgsl: String, flag: Boolean, name: String) {
                        var mutableAgsl = "not valid agsl {"
                        ShaderBrush(dynamicAgsl, SolidColor(0)) { float("anything", 1f) }
                        ShaderBrush(mutableAgsl, SolidColor(0))
                        ShaderBrush(if (flag) "broken {" else "also broken", SolidColor(0))
                        ShaderBrush("uniform float ${'$'}name; half4 main(float2 c){return half4(1.0);}", SolidColor(0))
                    }

                    fun crossFileConst() {
                        // Cross-file const val with a syntax error: must report CR4001 on call site without crashing.
                        ShaderBrush(OTHER_FILE_BROKEN, SolidColor(0))
                    }
                    """
                        .trimIndent(),
                extraFiles =
                    mapOf(
                        "Shaders.kt" to
                            """
                            package crow.ui
                            const val OTHER_FILE_BROKEN = "uniform float x; half4 main(float2 c) {"
                            """
                                .trimIndent()
                    ),
            )
        assertFalse(result.ok, result.messages)
        assertEquals(listOf("CR4001"), codes(result), result.messages)
        assertTrue("App.kt:" in result.messages && "Unclosed '{'" in result.messages, result.messages)
    }

    @Test
    fun compiledDependencyConstValIsValidated() {
        val dep =
            TestCompiler.compile(
                "agsl-dep",
                mapOf(
                    "DepShaders.kt" to
                        """
                        package dep.shaders
                        const val DEP_SHADER = "uniform float uGain; half4 main(float2 c) { return half4(uGain); }"
                        """
                            .trimIndent()
                ),
            ).assertOk()

        val result =
            compile(
                "agsl-consumer",
                """
                import crow.ui.*
                import dep.shaders.DEP_SHADER

                fun useDep() {
                    ShaderBrush(DEP_SHADER, SolidColor(0)) {
                        float2("uGain", 1f, 2f) // CR4003: float2 on float
                    }
                }
                """
                    .trimIndent(),
                dependencies = listOf(dep),
            )
        assertFalse(result.ok, result.messages)
        assertEquals(listOf("CR4003"), codes(result), result.messages)
    }

    @Test
    fun namedArgsStringTemplatesSameFileValLocationsAndCustomGetterSkip() {
        val result =
            compile(
                "agsl-edge-cases",
                """
                import crow.ui.*

                private const val PART_A = "uniform float uScale;"
                private val SAME_FILE_BAD =
                    ""${'"'}
                    uniform float uGood;
                    uniform bool uBad;
                    half4 main(float2 c) { return half4(uGood); }
                    ""${'"'}.trimIndent()

                private val customGetterAgsl: String
                    get() = "broken {"

                fun edgeCases() {
                    // 1. Reordered named args + constant string template + named setter args -> zero diagnostics.
                    ShaderBrush(
                        fallback = SolidColor(0),
                        agsl = "${'$'}PART_A\nhalf4 main(float2 c) { return half4(uScale); }",
                        uniforms = {
                            float(value = 1f, name = "uScale")
                        },
                    )
                    // 2. Custom getter val -> non-constant, skipped silently.
                    ShaderBrush(customGetterAgsl, SolidColor(0))
                    // 3. Same-file private val with CR4001 -> points at line 7 inside SAME_FILE_BAD.
                    ShaderBrush(SAME_FILE_BAD, SolidColor(0)) {
                        float("uGood", 1f)
                    }
                }
                """
                    .trimIndent(),
            )
        assertFalse(result.ok, result.messages)
        assertEquals(listOf("CR4001"), codes(result), result.messages)
        assertTrue(
            "App.kt:7:" in result.messages && "Unsupported AGSL uniform type 'bool'" in result.messages,
            "Expected CR4001 to point at line 7 inside SAME_FILE_BAD:\n${result.messages}",
        )
    }

    @Test
    fun trimIndentAndTrimMarginOffsetHelpersMatchKotlinStdlib() {
        val rng = Random(0x7413_1001)
        val pieces = listOf(" ", "\t", "a", "x", "|", ">", "uniform", "\n", "\r\n", "")
        repeat(500) {
            val sb = StringBuilder()
            val count = rng.nextInt(0, 40)
            repeat(count) { sb.append(pieces[rng.nextInt(pieces.size)]) }
            val s = sb.toString()
            val input =
                AgslShaderChecker.EvaluatedString(
                    value = s,
                    charOffsets = IntArray(s.length) { it + 100 },
                    baseSource = null,
                )

            val indented = AgslShaderChecker.trimIndentWithOffsets(input)
            assertEquals(s.trimIndent(), indented.value, "trimIndent mismatch for ${s.debugEscaped()}")
            assertEquals(indented.value.length, indented.charOffsets.size)
            for (i in indented.value.indices) {
                val off = indented.charOffsets[i]
                if (off >= 0 && indented.value[i] != '\n') {
                    assertEquals(s[off - 100], indented.value[i])
                }
            }

            val margin = AgslShaderChecker.trimMarginWithOffsets(input, "|")
            assertEquals(s.trimMargin("|"), margin.value, "trimMargin('|') mismatch for ${s.debugEscaped()}")
            assertEquals(margin.value.length, margin.charOffsets.size)

            val customMargin = AgslShaderChecker.trimMarginWithOffsets(input, ">")
            assertEquals(s.trimMargin(">"), customMargin.value, "trimMargin('>') mismatch for ${s.debugEscaped()}")
            assertEquals(customMargin.value.length, customMargin.charOffsets.size)
        }
    }

    private fun String.debugEscaped(): String =
        replace("\r", "\\r").replace("\n", "\\n").replace("\t", "\\t")
}
