package crow.schema

import crow.runtime.LocalSavedState
import crow.runtime.SavedCodec
import crow.runtime.SavedStateRegistry
import crow.runtime.savedState
import crow.signals.Disposable
import crow.signals.effect
import crow.signals.flush
import crow.signals.root
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CrowSchemaTest {

    private data class Signup(
        val email: String,
        val age: Int,
        val tags: List<String>,
        val password: String,
        val confirmPassword: String,
    )

    private sealed interface PaymentMethod {
        val kind: String

        data class Card(val last4: String) : PaymentMethod {
            override val kind: String = "card"
        }

        data class Cash(val currency: String) : PaymentMethod {
            override val kind: String = "cash"
        }
    }

    @Test
    fun typedObjectListCoercionDiscriminatedUnionAndJsonSchemaExport() {
        val signupSchema =
            Schemas.objectOf<Signup> {
                field("email", Signup::email, Schemas.string().trim().email())
                field("age", Signup::age, Schemas.int().inRange(13..120))
                field(
                    "tags",
                    Signup::tags,
                    Schemas.list(Schemas.string().nonBlank()).min(1).unique(),
                )
                field("password", Signup::password, Schemas.string().min(8))
                refine(
                    "confirmPassword",
                    code = "password_mismatch",
                    message = "Passwords must match",
                ) {
                    it.password == it.confirmPassword
                }
            }

        val bad =
            Signup(
                email = "not-an-email",
                age = 10,
                tags = listOf("coffee", "coffee"),
                password = "short",
                confirmPassword = "other",
            )
        val res = signupSchema.safeParse(bad)
        assertFalse(res.isSuccess)
        val paths = res.issuesOrEmpty.map { it.pathString to it.code }
        assertTrue(("email" to "invalid_email") in paths)
        assertTrue(("age" to "out_of_range") in paths)
        assertTrue(("tags[1]" to "duplicate") in paths)
        assertTrue(("password" to "too_small") in paths)
        assertTrue(("confirmPassword" to "password_mismatch") in paths)
        assertFailsWith<SchemaValidationException> { signupSchema.parse(bad) }

        val good =
            Signup(
                "  alice@example.com ",
                29,
                listOf("pour-over", "espresso"),
                "supersecret",
                "supersecret",
            )
        assertTrue(signupSchema.safeParse(good).isSuccess)

        // JSON Schema Draft 2020-12 export contains structure, format, bounds, and required keys.
        val json = signupSchema.toJsonSchema()
        assertTrue(json.contains("https://json-schema.org/draft/2020-12/schema"))
        assertTrue(json.contains("\"format\":\"email\""))
        assertTrue(json.contains("\"minimum\":13"))
        assertTrue(json.contains("\"maximum\":120"))
        assertTrue(json.contains("\"uniqueItems\":true"))

        // Coercing string -> int schema.
        val doseSchema = Schemas.coerceInt(Schemas.int().inRange(5..100))
        assertEquals(18, doseSchema.parse("  18 "))
        assertFalse(doseSchema.safeParse("abc").isSuccess)
        assertFalse(doseSchema.safeParse("200").isSuccess)

        // Discriminated union schema.
        val paymentSchema =
            Schemas.discriminatedUnion(
                discriminatorName = "kind",
                discriminatorOf = PaymentMethod::kind,
                branches =
                    mapOf(
                        "card" to
                            Schemas.objectOf<PaymentMethod.Card> {
                                field(
                                    "last4",
                                    PaymentMethod.Card::last4,
                                    Schemas.string().length(4),
                                )
                            },
                        "cash" to
                            Schemas.objectOf<PaymentMethod.Cash> {
                                field(
                                    "currency",
                                    PaymentMethod.Cash::currency,
                                    Schemas.string().length(3),
                                )
                            },
                    ),
            )
        assertTrue(paymentSchema.safeParse(PaymentMethod.Card("4242")).isSuccess)
        assertFalse(paymentSchema.safeParse(PaymentMethod.Card("42")).isSuccess)
    }

    @Test
    fun reactiveFormSupportsFineGrainedSignalsCrossFieldRulesAndAsyncRaceCancellation() {
        val form = FormState(mode = ValidationMode.OnTouched)

        val pendingCallbacks = ArrayList<Pair<String, (String?) -> Unit>>()
        val cancelledValues = ArrayList<String>()
        val username =
            form.field(
                name = "username",
                initial = "",
                schema = Schemas.string().trim().min(3),
                asyncValidator =
                    AsyncFieldValidator { candidate, onResult ->
                        pendingCallbacks += candidate to onResult
                        Disposable { cancelledValues += candidate }
                    },
            )
        val password = form.field("password", "", Schemas.string().min(6))
        val confirm = form.field("confirm", "", Schemas.string().nonBlank())
        form.crossField("confirm", "Passwords must match") {
            password.value.value == confirm.value.value
        }

        val usernameErrors = mutableListOf<String?>()
        val passwordErrors = mutableListOf<String?>()
        val dispose = root { d ->
            effect({ username.error.value }) { e, _ -> usernameErrors += e }
            effect({ password.error.value }) { e, _ -> passwordErrors += e }
            d
        }
        flush()

        // OnTouched: silent before blur/submit even though empty is invalid.
        assertEquals(listOf<String?>(null), usernameErrors)
        assertEquals(listOf<String?>(null), passwordErrors)
        assertFalse(form.isDirty.value)

        // Typing into username does NOT wake password observer.
        username.setValue("al")
        flush()
        assertEquals(listOf<String?>(null), usernameErrors)
        assertEquals(
            listOf<String?>(null),
            passwordErrors,
            "unrelated field error observer must not fire",
        )
        assertTrue(form.isDirty.value)

        // Blurring username reveals its error live.
        username.onBlur()
        flush()
        assertNotNull(username.error.value)
        assertEquals(1, passwordErrors.size)

        // Async race cancellation: "taken" starts check #1, then user types "alice" (check #2)
        // before check #1 resolves -> check #1 is disposed and its stale callback is ignored!
        username.setValue("taken")
        assertTrue(username.validating.value)
        assertTrue(form.isValidating.value)
        username.setValue("alice")
        assertEquals(listOf("taken"), cancelledValues)
        assertEquals(2, pendingCallbacks.size)

        // Stale check #1 resolves with an error -> MUST be ignored!
        pendingCallbacks[0].second("Username already taken")
        flush()
        assertTrue(username.validating.value)
        assertNull(username.error.value)

        // Check #2 resolves valid -> username clears validating & becomes valid!
        pendingCallbacks[1].second(null)
        flush()
        assertFalse(username.validating.value)
        assertTrue(username.valid.value)

        // Cross-field mismatch attaches error directly onto confirm after submit attempt.
        password.setValue("hunter2")
        confirm.setValue("wrong")
        var submitted = 0
        assertFalse(form.submit { submitted++ })
        assertEquals(0, submitted)
        assertEquals("Passwords must match", confirm.error.value)

        // Fixing confirm clears error and allows submit to succeed.
        confirm.setValue("hunter2")
        flush()
        assertNull(confirm.error.value)
        assertTrue(form.submit { submitted++ })
        assertEquals(1, submitted)

        // Reset restores clean untouched state.
        form.reset()
        flush()
        assertEquals("", username.value.value)
        assertFalse(form.isDirty.value)
        assertEquals(0, form.submitCount.value)
        assertNull(confirm.error.value)

        dispose()
        form.dispose()
    }

    private enum class Role {
        Guest,
        Member,
        Admin,
    }

    private data class Profile(
        val email: String,
        val role: Role,
        val scores: List<Int>,
        val bio: String?,
    )

    @Test
    fun schemaToSaverRoundTripsObjectsUnionsAndFallsBackOnInvalidRestoredData() {
        val profileSchema =
            Schemas.objectOf<Profile> {
                field("email", Profile::email, Schemas.string().trim().email())
                field("role", Profile::role, Schemas.enumOf(Role.entries))
                field("scores", Profile::scores, Schemas.list(Schemas.int().inRange(0..100)))
                field("bio", Profile::bio, Schemas.string().max(100).nullable())
                construct { map ->
                    @Suppress("UNCHECKED_CAST")
                    Profile(
                        email = map["email"] as String,
                        role = map["role"] as Role,
                        scores = map["scores"] as List<Int>,
                        bio = map["bio"] as String?,
                    )
                }
            }
        val profileSaver = profileSchema.toSaver()

        val reg1 = SavedStateRegistry()
        val d1 = root { d ->
            LocalSavedState(reg1) {
                val state =
                    savedState(
                        key = "profile",
                        initial = Profile("a@b.co", Role.Guest, listOf(10), null),
                        saver = profileSaver,
                    )
                state.value = Profile("  alice@example.com  ", Role.Admin, listOf(95, 100), "hello")
            }
            d
        }
        val bytes = reg1.save()
        d1()

        // Restore into a new registry -> email normalized, enum/list/nullable restored cleanly.
        val reg2 = SavedStateRegistry(restored = bytes)
        val d2 = root { d ->
            LocalSavedState(reg2) {
                val restored =
                    savedState(
                        key = "profile",
                        initial = Profile("fallback@b.co", Role.Guest, emptyList(), null),
                        saver = profileSaver,
                    )
                assertEquals(
                    Profile("alice@example.com", Role.Admin, listOf(95, 100), "hello"),
                    restored.value,
                )
            }
            d
        }
        d2()

        // Corrupt / schema-violating restored payload triggers SchemaValidationException and falls
        // back cleanly.
        val invalidBytes =
            mapOf(
                "profile" to
                    SavedCodec.encode(
                        mapOf(
                            "email" to "not-an-email",
                            "role" to "Admin",
                            "scores" to listOf(999),
                            "bio" to null,
                        )
                    )
            )
        val reg3 = SavedStateRegistry(restored = invalidBytes)
        val d3 = root { d ->
            LocalSavedState(reg3) {
                val fallback = Profile("fallback@b.co", Role.Guest, emptyList(), null)
                val restored = savedState("profile", fallback, profileSaver)
                assertEquals(fallback, restored.value)
            }
            d
        }
        d3()

        // Discriminated union toSaver() round-trips through SavedCodec.
        val paymentSchema =
            Schemas.discriminatedUnion(
                discriminatorName = "kind",
                discriminatorOf = PaymentMethod::kind,
                branches =
                    mapOf(
                        "card" to
                            Schemas.objectOf<PaymentMethod.Card> {
                                field(
                                    "last4",
                                    PaymentMethod.Card::last4,
                                    Schemas.string().length(4),
                                )
                                construct { m -> PaymentMethod.Card(m["last4"] as String) }
                            },
                        "cash" to
                            Schemas.objectOf<PaymentMethod.Cash> {
                                field(
                                    "currency",
                                    PaymentMethod.Cash::currency,
                                    Schemas.string().length(3),
                                )
                                construct { m -> PaymentMethod.Cash(m["currency"] as String) }
                            },
                    ),
            )
        val paymentSaver = paymentSchema.toSaver()
        val encodedCard = SavedCodec.encode(paymentSaver.save(PaymentMethod.Card("4242")))
        assertEquals(
            PaymentMethod.Card("4242"),
            paymentSaver.restore(SavedCodec.decode(encodedCard)),
        )

        // Explicit encode/decode overload validates on both save and restore.
        val explicitSaver =
            Schemas.int()
                .inRange(1..10)
                .toSaver(
                    encode = { it.toString() },
                    decode = { (it as String).toInt() },
                )
        assertEquals("7", explicitSaver.save(7))
        assertEquals(7, explicitSaver.restore("7"))
        assertFailsWith<SchemaValidationException> { explicitSaver.restore("99") }
    }

    private data class ServiceConfig(
        val port: Int,
        val env: Map<String, String>,
    )

    @Test
    fun mapSchemaValidatesKeysValuesBoundsPathsAndNormalization() {
        val depSchema =
            Schemas.map(
                    valueSchema = Schemas.string().trim().nonBlank(),
                    keySchema =
                        Schemas.string().trim().lowercase().matches(Regex("^[a-z0-9._-]+$")),
                )
                .minProperties(1)
                .maxProperties(3)

        // Valid map normalizes both keys and values while preserving insertion order.
        val parsed =
            depSchema.parse(
                linkedMapOf(
                    "  Crow-UI " to " 0.1.0 ",
                    "crow-lens" to "bom",
                )
            )
        assertEquals(linkedMapOf("crow-ui" to "0.1.0", "crow-lens" to "bom"), parsed)
        assertEquals(listOf("crow-ui", "crow-lens"), parsed.keys.toList())

        // minProperties / nonEmpty failure.
        val emptyRes = depSchema.safeParse(emptyMap())
        assertFalse(emptyRes.isSuccess)
        assertEquals(
            listOf("" to "too_small"),
            emptyRes.issuesOrEmpty.map { it.pathString to it.code },
        )

        val nonEmptyMap = Schemas.map(Schemas.int()).nonEmpty()
        assertFalse(nonEmptyMap.safeParse(emptyMap()).isSuccess)
        assertTrue(nonEmptyMap.safeParse(mapOf("a" to 1)).isSuccess)

        // maxProperties failure.
        val tooManyRes = depSchema.safeParse(mapOf("a" to "1", "b" to "2", "c" to "3", "d" to "4"))
        assertFalse(tooManyRes.isSuccess)
        assertEquals(
            listOf("" to "too_big"),
            tooManyRes.issuesOrEmpty.map { it.pathString to it.code },
        )

        // Negative bounds are rejected eagerly.
        assertFailsWith<IllegalArgumentException> { Schemas.map(Schemas.int()).minProperties(-1) }
        assertFailsWith<IllegalArgumentException> { Schemas.map(Schemas.int()).maxProperties(-1) }

        // Key and value errors on the same entry both surface with structured paths.
        val badEntryRes =
            depSchema.safeParse(
                linkedMapOf(
                    "good" to "1.0",
                    "BAD KEY!" to "   ",
                )
            )
        assertFalse(badEntryRes.isSuccess)
        val issuePairs = badEntryRes.issuesOrEmpty.map { it.pathString to it.code }
        assertTrue(("BAD KEY!" to "invalid_regex") in issuePairs)
        assertTrue(("BAD KEY!" to "required") in issuePairs)

        // Duplicate keys produced by key normalization report a duplicate error.
        val dupRes = depSchema.safeParse(linkedMapOf("Foo" to "1", " foo " to "2"))
        assertFalse(dupRes.isSuccess)
        assertEquals(
            listOf("foo" to "duplicate"),
            dupRes.issuesOrEmpty.map { it.pathString to it.code },
        )

        // Nested object + map + list error paths compose cleanly.
        val serviceSchema =
            Schemas.objectOf<ServiceConfig> {
                field("port", ServiceConfig::port, Schemas.int().inRange(1..65535))
                field(
                    "env",
                    ServiceConfig::env,
                    Schemas.map(
                        Schemas.string().nonBlank(),
                        keySchema = Schemas.string().matches(Regex("^[A-Z_]+$")),
                    ),
                )
            }
        val nestedBad =
            serviceSchema.safeParse(
                ServiceConfig(port = 8080, env = linkedMapOf("OK_KEY" to "yes", "bad_key" to ""))
            )
        assertFalse(nestedBad.isSuccess)
        val nestedPairs = nestedBad.issuesOrEmpty.map { it.pathString to it.code }
        assertTrue(("env.bad_key" to "invalid_regex") in nestedPairs)
        assertTrue(("env.bad_key" to "required") in nestedPairs)

        val nestedListMap = Schemas.map(Schemas.list(Schemas.int().positive()))
        val nestedListRes = nestedListMap.safeParse(mapOf("scores" to listOf(5, -2)))
        assertFalse(nestedListRes.isSuccess)
        assertEquals(
            listOf("scores[1]" to "too_small"),
            nestedListRes.issuesOrEmpty.map { it.pathString to it.code },
        )

        // Nullable value schema preserves null entries.
        val nullableMapSchema = Schemas.map(Schemas.string().trim().nullable())
        assertEquals(
            linkedMapOf<String, String?>("present" to "hi", "absent" to null),
            nullableMapSchema.parse(linkedMapOf("present" to " hi ", "absent" to null)),
        )
    }

    @Test
    fun mapSchemaExportsDraft202012JsonSchema() {
        // Default key schema stays concise with no redundant propertyNames.
        val basic = Schemas.map(Schemas.int().min(0)).toJsonSchema()
        assertEquals(
            """{"${'$'}schema":"https://json-schema.org/draft/2020-12/schema","type":"object","additionalProperties":{"type":"integer","minimum":0}}""",
            basic,
        )

        // Explicit unconstrained Schemas.string() also omits redundant propertyNames.
        val explicitDefault =
            Schemas.map(Schemas.boolean(), keySchema = Schemas.string()).toJsonSchema()
        assertEquals(
            """{"${'$'}schema":"https://json-schema.org/draft/2020-12/schema","type":"object","additionalProperties":{"type":"boolean"}}""",
            explicitDefault,
        )

        // Constrained keySchema + minProperties + maxProperties emit Draft 2020-12 keywords.
        val constrained =
            Schemas.map(
                    valueSchema = Schemas.string().nonBlank(),
                    keySchema = Schemas.string().matches(Regex("^[a-z]+$")),
                )
                .minProperties(1)
                .maxProperties(5)
                .toJsonSchema()
        assertEquals(
            """{"${'$'}schema":"https://json-schema.org/draft/2020-12/schema","type":"object","additionalProperties":{"type":"string","minLength":1},"propertyNames":{"type":"string","pattern":"^[a-z]+$"},"minProperties":1,"maxProperties":5}""",
            constrained,
        )

        // Described key schema is preserved in propertyNames.
        val describedKey =
            Schemas.map(
                    valueSchema = Schemas.string(),
                    keySchema = Schemas.string().describe("Maven artifact coordinate"),
                )
                .toJsonSchema()
        assertTrue(
            describedKey.contains(
                """"propertyNames":{"type":"string","description":"Maven artifact coordinate"}"""
            )
        )

        // Works with describe() and nullable().
        val describedNullable =
            Schemas.map(Schemas.int()).describe("Counts").nullable().toJsonSchema()
        assertTrue(
            describedNullable.contains(
                """"anyOf":[{"type":"object","additionalProperties":{"type":"integer"},"description":"Counts"},{"type":"null"}]"""
            )
        )
    }

    @Test
    fun mapSchemaToSaverRoundTripsAndValidatesRestoredMaps() {
        val mapSchema =
            Schemas.map(
                    valueSchema = Schemas.int().inRange(0..100),
                    keySchema = Schemas.string().trim().matches(Regex("^[a-z]+$")),
                )
                .minProperties(1)
                .maxProperties(3)
        val saver = mapSchema.toSaver()

        // Round-trip through SavedCodec normalizes keys and preserves values.
        val encoded = SavedCodec.encode(saver.save(linkedMapOf(" alpha " to 42, "beta" to 100)))
        val decoded = saver.restore(SavedCodec.decode(encoded))
        assertEquals(linkedMapOf("alpha" to 42, "beta" to 100), decoded)

        // Nested map of objects with construct { ... } round-trips cleanly.
        val nestedSchema =
            Schemas.map(
                Schemas.objectOf<ServiceConfig> {
                    field("port", ServiceConfig::port, Schemas.int().inRange(1..65535))
                    field("env", ServiceConfig::env, Schemas.map(Schemas.string().trim()))
                    construct { m ->
                        @Suppress("UNCHECKED_CAST")
                        ServiceConfig(
                            port = m["port"] as Int,
                            env = m["env"] as Map<String, String>,
                        )
                    }
                }
            )
        val nestedSaver = nestedSchema.toSaver()
        val services = linkedMapOf("api" to ServiceConfig(8080, linkedMapOf("MODE" to " prod ")))
        val restoredServices =
            nestedSaver.restore(SavedCodec.decode(SavedCodec.encode(nestedSaver.save(services))))
        assertEquals(
            linkedMapOf("api" to ServiceConfig(8080, linkedMapOf("MODE" to "prod"))),
            restoredServices,
        )

        // Nullable values round-trip through encodeSavable/decodeSavable.
        val nullableSaver = Schemas.map(Schemas.string().nullable()).toSaver()
        val withNull = linkedMapOf<String, String?>("k1" to "v1", "k2" to null)
        assertEquals(
            withNull,
            nullableSaver.restore(
                SavedCodec.decode(SavedCodec.encode(nullableSaver.save(withNull)))
            ),
        )

        // Non-Map payload fails with invalid_type.
        val notMapEx = assertFailsWith<SchemaValidationException> { saver.restore("not-a-map") }
        assertEquals("invalid_type", notMapEx.issues.single().code)

        // Non-String key in Map<*, *> payload fails with invalid_type and structured path.
        val badKeyTypeEx =
            assertFailsWith<SchemaValidationException> { saver.restore(mapOf(123 to 10)) }
        assertEquals(
            listOf("123" to "invalid_type"),
            badKeyTypeEx.issues.map { it.pathString to it.code },
        )

        // Invalid key + invalid value + minProperties / maxProperties in restored Map<*, *> report
        // structured paths.
        val badRestoredEx =
            assertFailsWith<SchemaValidationException> {
                saver.restore(mapOf("BAD!" to 999))
            }
        val restoredPairs = badRestoredEx.issues.map { it.pathString to it.code }
        assertTrue(("BAD!" to "invalid_regex") in restoredPairs)
        assertTrue(("BAD!" to "out_of_range") in restoredPairs)

        // SavedStateRegistry falls back cleanly when restored map violates schema.
        val reg =
            SavedStateRegistry(
                restored = mapOf("scores" to SavedCodec.encode(mapOf("alpha" to 999)))
            )
        val d = root { dispose ->
            LocalSavedState(reg) {
                val fallback = mapOf("default" to 1)
                val state = savedState("scores", fallback, saver)
                assertEquals(fallback, state.value)
            }
            dispose
        }
        d()
    }
}
