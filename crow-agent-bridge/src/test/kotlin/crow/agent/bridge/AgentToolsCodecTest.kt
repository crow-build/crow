package crow.agent.bridge

import crow.schema.JsonParser
import crow.schema.JsonValue
import crow.schema.ParseResult
import crow.ui.ChangeOrigin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class AgentToolsCodecTest {

    @Test
    fun exportedToolSchemasAreValidDraft202012JsonWithAllActionsAndKinds() {
        for (raw in listOf(
            AgentToolsCodec.snapshotJsonSchema,
            AgentToolsCodec.queryJsonSchema,
            AgentToolsCodec.actJsonSchema,
        )) {
            val parsed = JsonParser.parse(raw).getOrThrow()
            val obj = assertIs<JsonValue.Obj>(parsed)
            assertEquals(
                JsonValue.Str("https://json-schema.org/draft/2020-12/schema"),
                obj["\$schema"],
            )
        }

        // agent_query includes every AgentKind serial name in its enum
        for (kind in AgentKind.entries) {
            assertTrue(
                "\"${kind.serialName}\"" in AgentToolsCodec.queryJsonSchema,
                "Missing kind ${kind.serialName} in query schema",
            )
        }

        // agent_act includes every action discriminator (including waitUntil), every AgentKey, and every AgentOp
        val expectedActions =
            listOf(
                "press",
                "longPress",
                "doublePress",
                "setChecked",
                "setText",
                "setNumber",
                "setRange",
                "select",
                "expand",
                "collapse",
                "dismiss",
                "scrollTo",
                "perform",
                "back",
                "expect",
                "waitUntil",
            )
        for (act in expectedActions) {
            assertTrue(
                "\"const\":\"$act\"" in AgentToolsCodec.actJsonSchema,
                "Missing action $act in act schema",
            )
        }
        for (key in AgentKey.entries) {
            assertTrue(
                "\"${key.serialName}\"" in AgentToolsCodec.actJsonSchema,
                "Missing key ${key.serialName} in act schema",
            )
        }
        for (op in AgentOp.entries) {
            assertTrue(
                "\"${op.symbol}\"" in AgentToolsCodec.actJsonSchema,
                "Missing op ${op.symbol} in act schema",
            )
        }
    }

    @Test
    fun parsesAllValidToolArgumentsAndDefaults() {
        val snapDefault = AgentToolsCodec.parseSnapshotArgs("{}").getOrThrow()
        assertEquals(0, snapDefault.from)
        val snapPaged = AgentToolsCodec.parseSnapshotArgs("""{"from":100}""").getOrThrow()
        assertEquals(100, snapPaged.from)

        val queryAll =
            AgentToolsCodec.parseQueryArgs(
                    """{"text":"Gain","within":"Mixer","kind":"slider","from":2}"""
                )
                .getOrThrow()
        assertEquals("Gain", queryAll.text)
        assertEquals("Mixer", queryAll.within)
        assertEquals("slider", queryAll.kind)
        assertEquals(2, queryAll.from)

        val actArgs =
            AgentToolsCodec.parseActArgs(
                    """
                    {
                      "steps": [
                        {"action": "press", "target": "Reset"},
                        {"action": "press", "target": "Row 1", "item": "Delete"},
                        {"action": "longPress", "target": "Card"},
                        {"action": "doublePress", "target": "Card"},
                        {"action": "setChecked", "target": "Mute", "checked": true},
                        {"action": "setText", "target": "Name", "text": "Atlas"},
                        {"action": "setText", "target": "Search", "text": "dub", "submit": true},
                        {"action": "setNumber", "target": "Crossfader", "value": 0.5},
                        {"action": "setRange", "target": "Band", "start": 10, "end": 90.5},
                        {"action": "select", "target": "Tabs", "item": "Presets"},
                        {"action": "expand", "target": "Advanced"},
                        {"action": "collapse", "target": "Advanced"},
                        {"action": "dismiss", "target": "kind:sheet"},
                        {"action": "scrollTo", "target": "Presets", "item": "Late Night"},
                        {"action": "perform", "target": "Card", "name": "Archive"},
                        {"action": "back"},
                        {"action": "expect", "target": "Crossfader", "key": "value", "value": 0.5},
                        {"action": "expect", "target": "Mute", "key": "checked", "value": true},
                        {"action": "expect", "target": "Error", "key": "error", "value": null}
                      ]
                    }
                    """
                        .trimIndent()
                )
                .getOrThrow()

        assertEquals(19, actArgs.steps.size)
        assertEquals(AgentStep("Reset", AgentAction.Press(null)), actArgs.steps[0])
        assertEquals(AgentStep("Row 1", AgentAction.Press("Delete")), actArgs.steps[1])
        assertEquals(AgentStep("Mute", AgentAction.SetChecked(true)), actArgs.steps[4])
        assertEquals(AgentStep("Name", AgentAction.SetText("Atlas", submit = false)), actArgs.steps[5])
        assertEquals(AgentStep("Search", AgentAction.SetText("dub", submit = true)), actArgs.steps[6])
        assertEquals(AgentStep("Crossfader", AgentAction.SetNumber(0.5)), actArgs.steps[7])
        assertEquals(AgentStep("Band", AgentAction.SetRange(10.0, 90.5)), actArgs.steps[8])
        assertEquals(AgentStep("", AgentAction.Back), actArgs.steps[15])
        assertEquals(
            AgentStep("Crossfader", AgentAction.Expect(AgentKey.Value, AgentValue.Number(0.5))),
            actArgs.steps[16],
        )
        assertEquals(
            AgentStep("Error", AgentAction.Expect(AgentKey.Error, AgentValue.Null)),
            actArgs.steps[18],
        )

        // Leading waitUntil steps (all 7 operators, wait-then-act and wait-only)
        val waitThenAct =
            AgentToolsCodec.parseActArgs(
                    """
                    {
                      "steps": [
                        {"action": "waitUntil", "target": "Crossfader", "key": "value", "op": ">=", "value": 0.75},
                        {"action": "waitUntil", "target": "Status", "key": "value", "op": "contains", "value": "Ready"},
                        {"action": "waitUntil", "target": "Mute", "key": "checked", "op": "==", "value": false},
                        {"action": "waitUntil", "target": "Error", "key": "error", "op": "!=", "value": null},
                        {"action": "waitUntil", "target": "Gain", "key": "value", "op": "<", "value": 90},
                        {"action": "waitUntil", "target": "Gain", "key": "value", "op": "<=", "value": 90},
                        {"action": "waitUntil", "target": "Gain", "key": "value", "op": ">", "value": 10},
                        {"action": "press", "target": "Start"}
                      ]
                    }
                    """
                        .trimIndent()
                )
                .getOrThrow()
        assertEquals(8, waitThenAct.steps.size)
        assertEquals(
            AgentStep(
                "Crossfader",
                AgentAction.WaitUntil(AgentKey.Value, AgentOp.Ge, AgentValue.Number(0.75)),
            ),
            waitThenAct.steps[0],
        )
        assertEquals(
            AgentStep(
                "Status",
                AgentAction.WaitUntil(AgentKey.Value, AgentOp.Contains, AgentValue.Text("Ready")),
            ),
            waitThenAct.steps[1],
        )
        assertEquals(AgentStep("Start", AgentAction.Press(null)), waitThenAct.steps[7])

        val waitOnly =
            AgentToolsCodec.parseActArgs(
                    """{"steps":[{"action":"waitUntil","target":"Crossfader","key":"value","op":">=","value":1.0}]}"""
                )
                .getOrThrow()
        assertEquals(1, waitOnly.steps.size)
    }

    @Test
    fun rejectsBadJsonUnknownFieldsWrongTypesAndBadRangesWithLocatedErrors() {
        // Malformed JSON
        val badSyntax = assertIs<ParseResult.Failure>(AgentToolsCodec.parseSnapshotArgs("{bad"))
        assertTrue(badSyntax.formatErrors().orEmpty().contains("line 1"))

        // Negative or fractional pagination offset
        val negFrom = assertIs<ParseResult.Failure>(AgentToolsCodec.parseSnapshotArgs("""{"from":-1}"""))
        assertEquals("$.from", negFrom.issues.first().jsonPath)
        val fracFrom = assertIs<ParseResult.Failure>(AgentToolsCodec.parseSnapshotArgs("""{"from":1.5}"""))
        assertEquals("$.from", fracFrom.issues.first().jsonPath)

        // Unknown top-level field
        val extraTop = assertIs<ParseResult.Failure>(AgentToolsCodec.parseSnapshotArgs("""{"bogus":1}"""))
        assertEquals("$.bogus", extraTop.issues.first().jsonPath)

        // Duplicate keys rejected
        val dupKey =
            assertIs<ParseResult.Failure>(
                AgentToolsCodec.parseQueryArgs("""{"text":"a","text":"b"}""")
            )
        assertEquals("duplicate_key", dupKey.issues.first().code)

        // Invalid kind in query
        val badKind = assertIs<ParseResult.Failure>(AgentToolsCodec.parseQueryArgs("""{"kind":"widget"}"""))
        assertEquals("$.kind", badKind.issues.first().jsonPath)

        // Empty steps rejected
        val emptySteps = assertIs<ParseResult.Failure>(AgentToolsCodec.parseActArgs("""{"steps":[]}"""))
        assertEquals("$.steps", emptySteps.issues.first().jsonPath)

        // Unknown action discriminated cleanly at step index
        val badAction =
            assertIs<ParseResult.Failure>(
                AgentToolsCodec.parseActArgs("""{"steps":[{"action":"tap","target":"OK"}]}""")
            )
        assertEquals("$.steps[0].action", badAction.issues.first().jsonPath)

        // Wrong argument type on nested step field
        val badType =
            assertIs<ParseResult.Failure>(
                AgentToolsCodec.parseActArgs(
                    """{"steps":[{"action":"press","target":"OK"},{"action":"setNumber","target":"Gain","value":"loud"}]}"""
                )
            )
        assertEquals("$.steps[1].value", badType.issues.first().jsonPath)

        // Unknown key inside a step
        val extraStepKey =
            assertIs<ParseResult.Failure>(
                AgentToolsCodec.parseActArgs(
                    """{"steps":[{"action":"setChecked","target":"Mute","checked":true,"extra":1}]}"""
                )
            )
        assertEquals("$.steps[0].extra", extraStepKey.issues.first().jsonPath)

        // Range start > end rejected at $.steps[0].start
        val badRange =
            assertIs<ParseResult.Failure>(
                AgentToolsCodec.parseActArgs(
                    """{"steps":[{"action":"setRange","target":"EQ","start":80,"end":20}]}"""
                )
            )
        assertEquals("$.steps[0].start", badRange.issues.first().jsonPath)

        // Expect with non-scalar object value rejected at $.steps[0].value
        val badExpectVal =
            assertIs<ParseResult.Failure>(
                AgentToolsCodec.parseActArgs(
                    """{"steps":[{"action":"expect","target":"X","key":"value","value":{"nested":1}}]}"""
                )
            )
        assertEquals("$.steps[0].value", badExpectVal.issues.first().jsonPath)

        // waitUntil validation: unknown op, bad value type for numeric/contains, extra field, mid-act position
        val badWaitOp =
            assertIs<ParseResult.Failure>(
                AgentToolsCodec.parseActArgs(
                    """{"steps":[{"action":"waitUntil","target":"Gain","key":"value","op":"~=","value":1}]}"""
                )
            )
        assertEquals("$.steps[0].op", badWaitOp.issues.first().jsonPath)

        val badWaitNumeric =
            assertIs<ParseResult.Failure>(
                AgentToolsCodec.parseActArgs(
                    """{"steps":[{"action":"waitUntil","target":"Gain","key":"value","op":">=","value":"high"}]}"""
                )
            )
        assertEquals("$.steps[0].value", badWaitNumeric.issues.first().jsonPath)

        val badWaitContains =
            assertIs<ParseResult.Failure>(
                AgentToolsCodec.parseActArgs(
                    """{"steps":[{"action":"waitUntil","target":"Status","key":"value","op":"contains","value":42}]}"""
                )
            )
        assertEquals("$.steps[0].value", badWaitContains.issues.first().jsonPath)

        val extraWaitField =
            assertIs<ParseResult.Failure>(
                AgentToolsCodec.parseActArgs(
                    """{"steps":[{"action":"waitUntil","target":"Gain","key":"value","op":">=","value":1,"timeout":500}]}"""
                )
            )
        assertEquals("$.steps[0].timeout", extraWaitField.issues.first().jsonPath)

        val midActWait =
            assertIs<ParseResult.Failure>(
                AgentToolsCodec.parseActArgs(
                    """{"steps":[{"action":"press","target":"Go"},{"action":"waitUntil","target":"Gain","key":"value","op":">=","value":0.5}]}"""
                )
            )
        assertEquals("$.steps[1].action", midActWait.issues.first().jsonPath)
        assertEquals("invalid_wait_position", midActWait.issues.first().code)

        // Validation error JSON envelope has ok=false, no source:"screen", and structured issues
        val encodedErr = AgentToolsCodec.encodeValidationFailure(badType)
        val parsedErr = assertIs<JsonValue.Obj>(JsonParser.parse(encodedErr).getOrThrow())
        assertEquals(JsonValue.Bool(false), parsedErr["ok"])
        assertEquals(null, parsedErr["source"])
        val errObj = assertIs<JsonValue.Obj>(parsedErr["error"])
        val issuesArr = assertIs<JsonValue.Arr>(errObj["issues"])
        assertEquals(1, issuesArr.elements.size)
        val firstIssue = assertIs<JsonValue.Obj>(issuesArr.elements[0])
        assertEquals(JsonValue.Str("$.steps[1].value"), firstIssue["path"])
    }

    @Test
    fun encodesSnapshotAndActResultJsonEnvelopesAccurately() {
        val snap =
            AgentSnapshot(
                components =
                    listOf(
                        AgentComponent(
                            ref = "c5",
                            kind = AgentKind.Slider,
                            label = "Crossfader",
                            row = null,
                            section = "Master",
                            value = AgentValue.Number(0.5),
                            min = 0.0,
                            max = 1.0,
                            step = 0.0,
                            actions = listOf("setNumber"),
                        )
                    ),
                more = 100,
                total = 120,
            )
        val snapJson = AgentToolsCodec.encodeSnapshot(snap)
        val snapObj = assertIs<JsonValue.Obj>(JsonParser.parse(snapJson).getOrThrow())
        assertEquals(JsonValue.Bool(true), snapObj["ok"])
        assertEquals(JsonValue.Str("screen"), snapObj["source"])
        assertEquals(JsonValue.Number.of(100), snapObj["more"])
        assertEquals(JsonValue.Number.of(120), snapObj["total"])
        val compObj = assertIs<JsonValue.Obj>(assertIs<JsonValue.Arr>(snapObj["components"]).elements[0])
        assertEquals(JsonValue.Str("c5"), compObj["ref"])
        assertEquals(JsonValue.Str("slider"), compObj["kind"])
        assertEquals(JsonValue.Str("Crossfader"), compObj["label"])

        val actRes =
            AgentActResult(
                ok = false,
                results = listOf(AgentStepResult(0, "Mute", "c2", ok = false, message = "disabled")),
                changes =
                    listOf(
                        AgentChange(
                            ref = "c5",
                            label = "Crossfader",
                            kind = AgentKind.Slider,
                            key = AgentKey.Value,
                            before = AgentValue.Number(0.0),
                            after = AgentValue.Number(0.5),
                            origin = ChangeOrigin.Agent,
                        )
                    ),
                error = AgentError(step = 0, message = "disabled", notRun = 2),
            )
        val actJson = AgentToolsCodec.encodeActResult(actRes)
        val actObj = assertIs<JsonValue.Obj>(JsonParser.parse(actJson).getOrThrow())
        assertEquals(JsonValue.Bool(false), actObj["ok"])
        assertEquals(JsonValue.Str("screen"), actObj["source"])
        val errObj = assertIs<JsonValue.Obj>(actObj["error"])
        assertEquals(JsonValue.Number.of(0), errObj["step"])
        assertEquals(JsonValue.Str("disabled"), errObj["message"])
        assertEquals(JsonValue.Number.of(2), errObj["notRun"])
        val changeObj = assertIs<JsonValue.Obj>(assertIs<JsonValue.Arr>(actObj["changes"]).elements[0])
        assertEquals(JsonValue.Str("screen"), changeObj["source"])
        assertEquals(JsonValue.Str("agent"), changeObj["origin"])
        assertNotNull(changeObj["before"])
    }
}
