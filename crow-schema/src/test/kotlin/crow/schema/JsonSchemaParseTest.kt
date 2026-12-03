package crow.schema

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JsonSchemaParseTest {

    private enum class Priority {
        Low,
        Medium,
        High,
    }

    private data class ToolCall(
        val id: String,
        val retries: Int,
        val dryRun: Boolean,
        val note: String?,
        val priority: Priority,
        val tags: List<String>,
        val metadata: Map<String, Int>,
        val payload: JsonValue,
    )

    private sealed interface StepAction {
        val type: String

        data class Press(val item: String?) : StepAction {
            override val type: String = "press"
        }

        data class SetText(val text: String, val submit: Boolean) : StepAction {
            override val type: String = "setText"
        }
    }

    private data class Step(val target: String, val action: StepAction)

    private data class ActRequest(val version: Int, val steps: List<Step>)

    @Test
    fun parsesAllRfc8259TypesAndUnicodeEscapes() {
        val json =
            """
            {
              "nullVal": null,
              "boolT": true,
              "boolF": false,
              "int": -42,
              "negZero": -0,
              "bigLong": 9223372036854775807,
              "minLong": -9223372036854775808,
              "sciInt": 1e3,
              "floatVal": 3.14159,
              "sciNeg": -2.5E-2,
              "escapes": "quote:\" slash:\\ solidus:\/ bs:\b ff:\f nl:\n cr:\r tab:\t bmp:\u0041 persian:\u0627 emoji:\uD83D\uDE00",
              "arr": [1, "two", {"nested": []}]
            }
            """.trimIndent()

        val result = JsonParser.parse(json)
        assertTrue(result.isSuccess, "Expected success, got ${result.formatErrors()}")
        val obj = result.getOrThrow() as JsonValue.Obj
        assertEquals(JsonValue.Null, obj["nullVal"])
        assertEquals(JsonValue.Bool(true), obj["boolT"])
        assertEquals(JsonValue.Bool(false), obj["boolF"])
        assertEquals(-42, (obj["int"] as JsonValue.Number).asIntOrNull())
        assertEquals(0, (obj["negZero"] as JsonValue.Number).asIntOrNull())
        assertEquals(Long.MAX_VALUE, (obj["bigLong"] as JsonValue.Number).asLongOrNull())
        assertEquals(Long.MIN_VALUE, (obj["minLong"] as JsonValue.Number).asLongOrNull())
        assertEquals(1000, (obj["sciInt"] as JsonValue.Number).asIntOrNull())
        assertEquals(3.14159, (obj["floatVal"] as JsonValue.Number).asDoubleOrNull())
        assertEquals(-0.025, (obj["sciNeg"] as JsonValue.Number).asDoubleOrNull())
        assertEquals(
            "quote:\" slash:\\ solidus:/ bs:\b ff:\u000C nl:\n cr:\r tab:\t bmp:A persian:ا emoji:😀",
            (obj["escapes"] as JsonValue.Str).value,
        )
        val arr = obj["arr"] as JsonValue.Arr
        assertEquals(3, arr.elements.size)
    }

    @Test
    fun rejectsMalformedJsonWithLineAndColumnNumbers() {
        val cases =
            listOf(
                "" to "line 1, column 1",
                "   \n  " to "line 2, column 3",
                "123 456" to "line 1, column 5",
                "01" to "line 1, column 1",
                "-01" to "line 1, column 1",
                "+1" to "line 1, column 1",
                "1." to "line 1, column 3",
                ".5" to "line 1, column 1",
                "1e" to "line 1, column 3",
                "1e+" to "line 1, column 4",
                "True" to "line 1, column 1",
                "NaN" to "line 1, column 1",
                "Infinity" to "line 1, column 1",
                "[1,]" to "line 1, column 4",
                "[,1]" to "line 1, column 2",
                "[1,,2]" to "line 1, column 4",
                """{"a":1,}""" to "line 1, column 8",
                "{a:1}" to "line 1, column 2",
                "{'a':1}" to "line 1, column 2",
                """{"a" 1}""" to "line 1, column 6",
                "\"unterminated" to "line 1, column 1",
                "\"bad\nnewline\"" to "line 1, column 5",
                "\"bad\tchar\"" to "line 1, column 5",
                "\"bad\\x20\"" to "line 1, column 5",
                "\"bad\\u123G\"" to "line 1, column 10",
                "\"bad\\u12\"" to "line 1, column 5",
                "\"\\uD800\"" to "unpaired high surrogate",
                "\"\\uD800\\u0041\"" to "expected low surrogate",
                "\"\\uDC00\"" to "unpaired low surrogate",
                "[\n  1,\n  bad\n]" to "line 3, column 3",
                "{\r\n  \"a\": 1,\r\n  \"b\": tru\r\n}" to "line 3, column 8",
            )

        for ((input, expectedFragment) in cases) {
            val res = JsonParser.parse(input)
            assertFalse(res.isSuccess, "Expected failure for input: $input")
            val msg = res.firstError.orEmpty()
            assertTrue(
                msg.contains(expectedFragment),
                "For input <$input>, expected '$expectedFragment' in '$msg'",
            )
            assertEquals("invalid_json", res.issuesOrEmpty.single().code)
        }
    }

    @Test
    fun rejectsDuplicateKeysByDefaultAndAllowsWhenOptedIn() {
        val dupJson = """{"role":"user","role":"admin"}"""
        val strict = JsonParser.parse(dupJson)
        assertFalse(strict.isSuccess)
        assertEquals("duplicate_key", strict.issuesOrEmpty.single().code)
        assertEquals("$.role", strict.issuesOrEmpty.single().jsonPath)

        val permissive = JsonParser.parse(dupJson, JsonParseOptions(allowDuplicateKeys = true))
        assertTrue(permissive.isSuccess)
        val obj = permissive.getOrThrow() as JsonValue.Obj
        assertEquals(JsonValue.Str("admin"), obj["role"])
    }

    @Test
    fun enforcesDepthCapAndHandlesAdversarialInputsWithoutExceptions() {
        // Exact depth boundary.
        val depth4 = "[[[[1]]]]"
        assertTrue(JsonParser.parse(depth4, JsonParseOptions(maxDepth = 4)).isSuccess)
        val tooDeep = JsonParser.parse(depth4, JsonParseOptions(maxDepth = 3))
        assertFalse(tooDeep.isSuccess)
        assertEquals("max_depth_exceeded", tooDeep.issuesOrEmpty.single().code)

        // 10,000 nested arrays and objects must fail cleanly without StackOverflowError.
        val deepArrays = "[".repeat(10_000) + "1" + "]".repeat(10_000)
        val deepArrRes = Schemas.json().safeParseJson(deepArrays)
        assertFalse(deepArrRes.isSuccess)
        assertEquals("max_depth_exceeded", deepArrRes.issuesOrEmpty.single().code)

        val deepObjects = """{"a":""" .repeat(10_000) + "1" + "}".repeat(10_000)
        val deepObjRes = Schemas.json().safeParseJson(deepObjects)
        assertFalse(deepObjRes.isSuccess)
        assertEquals("max_depth_exceeded", deepObjRes.issuesOrEmpty.single().code)

        // Adversarial huge exponents must fail quickly without OOM or exception.
        val hugeExp = "1e99999999"
        assertFalse(Schemas.int().safeParseJson(hugeExp).isSuccess)
        assertFalse(Schemas.long().safeParseJson(hugeExp).isSuccess)
        assertFalse(Schemas.double().safeParseJson(hugeExp).isSuccess)

        val absurdExp = "1e999999999999999999999999999"
        assertFalse(Schemas.int().safeParseJson(absurdExp).isSuccess)
        assertFalse(Schemas.long().safeParseJson(absurdExp).isSuccess)
        assertFalse(Schemas.double().safeParseJson(absurdExp).isSuccess)

        // Random fuzzed inputs never throw uncaught exceptions.
        val rng = Random(20261203)
        val alphabet = "{}[]\":,0123456789-+.eEtruefalsn\\/\b\n\r\t\u0000abcXYZ"
        repeat(500) {
            val len = rng.nextInt(0, 80)
            val s = buildString(len) { repeat(len) { append(alphabet[rng.nextInt(alphabet.length)]) } }
            // Must return ParseResult without throwing.
            Schemas.json().safeParseJson(s)
        }
    }

    @Test
    fun propertyRoundTripPreservesArbitraryJsonValues() {
        val rng = Random(42)

        fun randomJson(depth: Int): JsonValue {
            val kind = if (depth >= 4) rng.nextInt(4) else rng.nextInt(6)
            return when (kind) {
                0 -> JsonValue.Null
                1 -> JsonValue.Bool(rng.nextBoolean())
                2 ->
                    when (rng.nextInt(3)) {
                        0 -> JsonValue.Number.of(rng.nextInt(-100_000, 100_000))
                        1 -> JsonValue.Number.of(rng.nextLong())
                        else -> JsonValue.Number.of((rng.nextInt(-10_000, 10_000)) / 100.0)
                    }
                3 -> {
                    val samples = listOf("", "hello", "a\"b\\c\nd\te\u0001", "سلام", "😀🎉", "a/b")
                    JsonValue.Str(samples[rng.nextInt(samples.size)] + rng.nextInt(100))
                }
                4 -> {
                    val count = rng.nextInt(0, 5)
                    JsonValue.Arr(List(count) { randomJson(depth + 1) })
                }
                else -> {
                    val count = rng.nextInt(0, 5)
                    val map = LinkedHashMap<String, JsonValue>()
                    repeat(count) { idx -> map["k_${idx}_${rng.nextInt(10)}"] = randomJson(depth + 1) }
                    JsonValue.Obj(map)
                }
            }
        }

        repeat(200) {
            val original = randomJson(0)
            val serialized = original.toJsonString()
            val reparsed = JsonParser.parse(serialized)
            assertTrue(reparsed.isSuccess, "Failed to reparse $serialized: ${reparsed.formatErrors()}")
            assertEquals(original, reparsed.getOrThrow())
        }
    }

    @Test
    fun decodesAllSchemaCombinatorsDefaultsTransformsLiteralsAndObjects() {
        val schema =
            Schemas.objectOf<ToolCall> {
                field("id", ToolCall::id, Schemas.string().trim().nonBlank().transform { it.uppercase() })
                field("retries", ToolCall::retries, Schemas.int().inRange(0..5).default(2))
                field("dryRun", ToolCall::dryRun, Schemas.boolean().default(false))
                field("note", ToolCall::note, Schemas.string().max(20).nullable(), required = false)
                field("priority", ToolCall::priority, Schemas.enumOf(Priority.entries))
                field("tags", ToolCall::tags, Schemas.list(Schemas.string().trim()).min(1).unique())
                field(
                    "metadata",
                    ToolCall::metadata,
                    Schemas.map(Schemas.int().nonNegative(), keySchema = Schemas.string().trim()),
                )
                field("payload", ToolCall::payload, Schemas.json())
                construct { m ->
                    @Suppress("UNCHECKED_CAST")
                    ToolCall(
                        id = m["id"] as String,
                        retries = m["retries"] as Int,
                        dryRun = m["dryRun"] as Boolean,
                        note = m["note"] as String?,
                        priority = m["priority"] as Priority,
                        tags = m["tags"] as List<String>,
                        metadata = m["metadata"] as Map<String, Int>,
                        payload = m["payload"] as JsonValue,
                    )
                }
            }

        // Defaults fill omitted retries & dryRun; optional nullable note becomes null; transforms apply.
        val minimalJson =
            """
            {
              "id": "  job-1  ",
              "priority": "High",
              "tags": [" alpha ", "beta"],
              "metadata": {" count ": 3},
              "payload": {"freeform": [1, true, null]}
            }
            """.trimIndent()

        val parsed = schema.parseJson(minimalJson)
        assertEquals("JOB-1", parsed.id)
        assertEquals(2, parsed.retries)
        assertEquals(false, parsed.dryRun)
        assertNull(parsed.note)
        assertEquals(Priority.High, parsed.priority)
        assertEquals(listOf("alpha", "beta"), parsed.tags)
        assertEquals(mapOf("count" to 3), parsed.metadata)
        assertTrue(parsed.payload is JsonValue.Obj)

        // JSON Schema reflects default values and omits defaulted fields from required.
        val jsonSchema = schema.toJsonSchema()
        assertTrue(jsonSchema.contains("\"default\":2"))
        assertTrue(jsonSchema.contains("\"default\":false"))
        assertFalse(jsonSchema.contains("\"required\":[") && jsonSchema.substringAfter("\"required\":[").substringBefore("]").contains("\"retries\""))

        // Explicit values override defaults.
        val explicitJson =
            """
            {
              "id": "ok",
              "retries": 4.0,
              "dryRun": true,
              "note": "hello",
              "priority": "Low",
              "tags": ["x"],
              "metadata": {},
              "payload": null
            }
            """.trimIndent()
        val explicit = schema.parseJson(explicitJson)
        assertEquals(4, explicit.retries)
        assertEquals(true, explicit.dryRun)
        assertEquals("hello", explicit.note)
        assertEquals(JsonValue.Null, explicit.payload)
    }

    @Test
    fun reportsActionableModelFriendlyErrorsForUnionsUnknownKeysAndConstraints() {
        val actionSchema =
            Schemas.discriminatedUnion(
                discriminatorName = "type",
                discriminatorOf = StepAction::type,
                branches =
                    mapOf(
                        "press" to
                            Schemas.objectOf<StepAction.Press> {
                                field("item", StepAction.Press::item, Schemas.string().nonBlank().nullable(), required = false)
                                construct { m -> StepAction.Press(m["item"] as String?) }
                            },
                        "setText" to
                            Schemas.objectOf<StepAction.SetText> {
                                field("text", StepAction.SetText::text, Schemas.string().nonBlank())
                                field("submit", StepAction.SetText::submit, Schemas.boolean().default(false))
                                construct { m ->
                                    StepAction.SetText(
                                        text = m["text"] as String,
                                        submit = m["submit"] as Boolean,
                                    )
                                }
                            },
                    ),
            )

        val stepSchema =
            Schemas.objectOf<Step> {
                field("target", Step::target, Schemas.string().nonBlank())
                field("action", Step::action, actionSchema)
                construct { m -> Step(m["target"] as String, m["action"] as StepAction) }
            }

        val requestSchema =
            Schemas.objectOf<ActRequest> {
                field("version", ActRequest::version, Schemas.literal(1))
                field("steps", ActRequest::steps, Schemas.list(stepSchema).nonEmpty())
                construct { m ->
                    @Suppress("UNCHECKED_CAST")
                    ActRequest(m["version"] as Int, m["steps"] as List<Step>)
                }
            }

        // Valid request with discriminated union variants.
        val ok =
            requestSchema.parseJson(
                """
                {
                  "version": 1,
                  "steps": [
                    {"target": "Email", "action": {"type": "setText", "text": "a@example.com"}},
                    {"target": "Submit", "action": {"type": "press"}}
                  ]
                }
                """.trimIndent()
            )
        assertEquals(1, ok.version)
        assertEquals(StepAction.SetText("a@example.com", submit = false), ok.steps[0].action)
        assertEquals(StepAction.Press(null), ok.steps[1].action)

        // Multiple model mistakes in one payload: wrong literal, unknown key, bad discriminator, type mismatch.
        val broken =
            requestSchema.safeParseJson(
                """
                {
                  "version": 2,
                  "extraKey": true,
                  "steps": [
                    {"target": "Email", "action": {"type": "setText", "text": 123, "submt": true}},
                    {"target": "Go", "action": {"type": "tap"}}
                  ]
                }
                """.trimIndent()
            )
        assertFalse(broken.isSuccess)
        val formatted = broken.formatErrors()
        assertNotNull(formatted)
        assertTrue(formatted.contains("$.version: Expected exact value 1, got integer (2)"), formatted)
        assertTrue(formatted.contains("$.extraKey: Unknown field 'extraKey'. Allowed fields: version, steps"), formatted)
        assertTrue(formatted.contains("$.steps[0].action.text: Expected string, got integer (123)"), formatted)
        assertTrue(formatted.contains("$.steps[0].action.submt: Unknown field 'submt'. Allowed fields: text, submit"), formatted)
        assertTrue(
            formatted.contains("$.steps[1].action.type: Unsupported type string (\"tap\"); expected one of: \"press\", \"setText\""),
            formatted,
        )

        // allowUnknownFields option ignores extra keys cleanly.
        val withUnknown =
            requestSchema.safeParseJson(
                """{"version": 1, "ignored": 99, "steps": [{"target": "OK", "action": {"type": "press", "other": 1}}]}""",
                JsonParseOptions(allowUnknownFields = true),
            )
        assertTrue(withUnknown.isSuccess, withUnknown.formatErrors())
    }

    @Test
    fun primitiveTypeAndRangeMismatchesAreClearAndStrict() {
        // IntSchema rejects string, float, bool, null, and 64-bit overflow.
        assertEquals("invalid_type", Schemas.int().safeParseJson("\"42\"").issuesOrEmpty.single().code)
        val floatAsInt = Schemas.int().safeParseJson("3.14")
        assertEquals("invalid_type", floatAsInt.issuesOrEmpty.single().code)
        assertTrue(floatAsInt.firstError.orEmpty().contains("whole number"))

        val overflowInt = Schemas.int().safeParseJson("9999999999")
        assertEquals("out_of_range", overflowInt.issuesOrEmpty.single().code)
        assertTrue(overflowInt.firstError.orEmpty().contains("32-bit"))

        // LongSchema handles exact 64-bit bounds and rejects overflow.
        assertEquals(Long.MAX_VALUE, Schemas.long().parseJson("9223372036854775807"))
        assertEquals("out_of_range", Schemas.long().safeParseJson("9223372036854775808").issuesOrEmpty.single().code)

        // DoubleSchema accepts ints and floats, rejects non-finite overflow and strings.
        assertEquals(42.0, Schemas.double().parseJson("42"))
        assertEquals("invalid_number", Schemas.double().safeParseJson("1e500").issuesOrEmpty.single().code)
        assertEquals("invalid_type", Schemas.double().safeParseJson("\"3.14\"").issuesOrEmpty.single().code)

        // BooleanSchema mustBeTrue and strict type check.
        assertEquals("must_be_true", Schemas.boolean().mustBeTrue().safeParseJson("false").issuesOrEmpty.single().code)
        assertEquals("invalid_type", Schemas.boolean().safeParseJson("1").issuesOrEmpty.single().code)

        // EnumSchema lists allowed values on invalid input.
        val badEnum = Schemas.enumOf(Priority.entries).safeParseJson("\"Urgent\"")
        assertEquals("invalid_enum", badEnum.issuesOrEmpty.single().code)
        assertTrue(badEnum.firstError.orEmpty().contains("Low, Medium, High"))

        // Literals for String, Long, Boolean.
        assertEquals("ok", Schemas.literal("ok").parseJson("\"ok\""))
        assertFalse(Schemas.literal("ok").safeParseJson("\"no\"").isSuccess)
        assertEquals(99L, Schemas.literal(99L).parseJson("99"))
        assertEquals(true, Schemas.literal(true).parseJson("true"))
        assertFalse(Schemas.literal(true).safeParseJson("false").isSuccess)

        // ObjectSchema without construct fails loudly as a developer error.
        val noCtor =
            Schemas.objectOf<Pair<String, Int>> {
                field("first", Pair<String, Int>::first, Schemas.string())
            }
        assertFailsWith<IllegalStateException> { noCtor.safeParseJson("""{"first":"a"}""") }

        // ObjectSchema with allowUnknownFields() ignores unknown keys even under default strict options.
        val openObj =
            Schemas.objectOf<String> {
                allowUnknownFields()
                field("name", { it }, Schemas.string())
                construct { it["name"] as String }
            }
        assertEquals("crow", openObj.parseJson("""{"name":"crow","extra":123}"""))
    }

    @Test
    fun runsRefinementsStringConstraintsRequiredNullableAndJsonSchemaValidity() {
        data class Account(
            val email: String,
            val website: String,
            val id: String,
            val role: String,
            val password: String,
            val confirm: String,
            val bio: String?,
        )

        val accountSchema =
            Schemas.objectOf<Account> {
                field("email", Account::email, Schemas.string().trim().email())
                field("website", Account::website, Schemas.string().url())
                field("id", Account::id, Schemas.string().uuid())
                field("role", Account::role, Schemas.string().oneOf("user", "admin"))
                field("password", Account::password, Schemas.string().min(8).matches(Regex(".*[0-9].*"), "Must contain a digit"))
                field("confirm", Account::confirm, Schemas.string())
                field("bio", Account::bio, Schemas.string().max(10).nullable()) // required = true, nullable
                refine("confirm", code = "password_mismatch", message = "Passwords must match") {
                    it.password == it.confirm
                }
                construct { m ->
                    Account(
                        email = m["email"] as String,
                        website = m["website"] as String,
                        id = m["id"] as String,
                        role = m["role"] as String,
                        password = m["password"] as String,
                        confirm = m["confirm"] as String,
                        bio = m["bio"] as String?,
                    )
                }
            }

        // Required nullable field missing -> fails with required; explicit null -> passes.
        val missingBio =
            accountSchema.safeParseJson(
                """
                {
                  "email": "a@example.com",
                  "website": "https://crow.build",
                  "id": "550e8400-e29b-41d4-a716-446655440000",
                  "role": "admin",
                  "password": "password1",
                  "confirm": "password1"
                }
                """.trimIndent()
            )
        assertFalse(missingBio.isSuccess)
        assertEquals("$.bio", missingBio.issuesOrEmpty.single().jsonPath)
        assertEquals("required", missingBio.issuesOrEmpty.single().code)

        // Cross-field refinement runs after fields decode cleanly.
        val mismatch =
            accountSchema.safeParseJson(
                """
                {
                  "email": "a@example.com",
                  "website": "https://crow.build",
                  "id": "550e8400-e29b-41d4-a716-446655440000",
                  "role": "admin",
                  "password": "password1",
                  "confirm": "different1",
                  "bio": null
                }
                """.trimIndent()
            )
        assertFalse(mismatch.isSuccess)
        assertEquals("$.confirm", mismatch.issuesOrEmpty.single().jsonPath)
        assertEquals("password_mismatch", mismatch.issuesOrEmpty.single().code)

        // Multiple string constraint failures all report with paths.
        val badStrings =
            accountSchema.safeParseJson(
                """
                {
                  "email": "nope",
                  "website": "ftp://bad",
                  "id": "not-uuid",
                  "role": "root",
                  "password": "short",
                  "confirm": "short",
                  "bio": "01234567890"
                }
                """.trimIndent()
            )
        assertFalse(badStrings.isSuccess)
        val codes = badStrings.issuesOrEmpty.map { it.jsonPath to it.code }
        assertTrue(("$.email" to "invalid_email") in codes)
        assertTrue(("$.website" to "invalid_url") in codes)
        assertTrue(("$.id" to "invalid_uuid") in codes)
        assertTrue(("$.role" to "invalid_enum") in codes)
        assertTrue(("$.password" to "too_small") in codes)
        assertTrue(("$.password" to "invalid_regex") in codes)
        assertTrue(("$.bio" to "too_big") in codes)

        // Top-level refine + describe + JsonValue overload + valid JSON Schema export.
        val evenSchema =
            Schemas.int()
                .describe("An even integer")
                .refine(code = "odd", message = "Must be even") { it % 2 == 0 }
        assertEquals(8, evenSchema.parseJson(JsonValue.Number.of(8)))
        assertEquals("odd", evenSchema.safeParseJson("7").issuesOrEmpty.single().code)

        // Exported JSON Schemas for json(), described json(), literals, and objects are all valid JSON.
        for (doc in listOf(
            Schemas.json().toJsonSchema(),
            Schemas.json().describe("Any payload").toJsonSchema(),
            Schemas.literal("card").toJsonSchema(),
            accountSchema.toJsonSchema(),
        )) {
            assertTrue(JsonParser.parse(doc).isSuccess, "Exported JSON Schema is invalid JSON: $doc")
        }
    }
}
