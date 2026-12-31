package crow.gradle

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.gradle.api.GradleException

class SiteCounterArtifactTest {
    @Test
    fun parsesFusedTextAndBackgroundBranchesFromK2Ir() {
        val sampleIr =
            """
            FILE fqName:crow.site.counter fileName:/tmp/Counter.kt
              FUN name:Counter visibility:public modality:FINAL returnType:kotlin.Unit
                BLOCK_BODY
                  CLASS CLASS name:Local modality:FINAL visibility:local superTypes:[crow.signals.LocalGraph]
                    FIELD name:count type:kotlin.Int visibility:public
                    FIELD name:t0 type:crow.ui.node.TextNode? visibility:public
                    FUN name:update visibility:public modality:FINAL returnType:kotlin.Unit
                      VALUE_PARAMETER INSTANCE_RECEIVER kind:DispatchReceiver name:<this> index:0 type:crow.site.counter.Counter.Local
                      VALUE_PARAMETER kind:Regular name:mask index:1 type:kotlin.Long
                      BLOCK_BODY
                        WHEN type=kotlin.Unit origin=null
                          BRANCH
                            if: CALL 'public final fun not (): kotlin.Boolean [operator] declared in kotlin.Boolean' type=kotlin.Boolean origin=EXCLEQ
                              ARG <this>: CALL 'public final fun EQEQ (arg0: kotlin.Any?, arg1: kotlin.Any?): kotlin.Boolean declared in kotlin.internal.ir' type=kotlin.Boolean origin=EXCLEQ
                                ARG arg0: CALL 'public final fun and (other: kotlin.Long): kotlin.Long [infix] declared in kotlin.Long' type=kotlin.Long origin=null
                                  ARG <this>: GET_VAR 'mask: kotlin.Long' type=kotlin.Long origin=null
                                  ARG other: CONST Long type=kotlin.Long value=1
                                ARG arg1: CONST Long type=kotlin.Long value=0
                            then: BLOCK type=kotlin.Unit origin=null
                              VAR IR_TEMPORARY_VARIABLE name:tmp0 type:crow.ui.node.TextNode? [val]
                                GET_FIELD 'FIELD name:t0 type:crow.ui.node.TextNode? visibility:public' type=crow.ui.node.TextNode? origin=null
                              WHEN type=kotlin.Unit origin=null
                                BRANCH
                                  if: CONST Boolean type=kotlin.Boolean value=true
                                  then: CALL 'public abstract fun apply (slot: kotlin.Int, value: T of crow.signals.Bindable): kotlin.Unit declared in crow.signals.Bindable' type=kotlin.Unit origin=null
                                    ARG slot: CONST Int type=kotlin.Int value=0
                                    ARG value: STRING_CONCATENATION type=kotlin.String
                                      CONST String type=kotlin.String value="Count: "
                                      CALL 'public final fun get${'$'}count (): kotlin.Int declared in crow.site.counter.Counter.Local' type=kotlin.Int origin=null
            """.trimIndent()

        val parsed = CounterIrParser.parse(sampleIr)
        assertEquals(2, parsed.fields.size)
        assertEquals(1, parsed.branches.size)
        val b = parsed.branches.single()
        assertEquals("count", b.signalName)
        assertEquals(1L, b.mask)
        assertEquals("t0", b.targetField)
        assertEquals("apply", b.applyMethod)
        assertEquals(0, b.slot)
        assertEquals("Layout", b.renderPhase)
        assertTrue(parsed.renderedKotlinLines.any { it.branchSignal == "count" && it.text.contains("t0?.apply(0") })
    }

    @Test
    fun aSurfaceHandleIsNamedByTheApplierThatReturnedIt() {
        val branch = CounterIrParser.parse(surfaceIr("fuseBackground")).branches.single()
        assertEquals("accent", branch.signalName)
        assertEquals("applyInt", branch.applyMethod)
        assertEquals("LNode.setBackgroundColor(value) -> invalidateDraw()", branch.nodePropertySet)
        assertEquals("Draw only", branch.renderPhase)
    }

    @Test
    fun aHandleFromAnotherApplierIsNotCalledABackground() {
        val e = assertFailsWith<GradleException> { CounterIrParser.parse(surfaceIr("fuseBorder")) }
        assertTrue("fuseBorder" in e.message.orEmpty(), e.message)
    }

    /** A graph whose one binding goes through the handle [applier] returned. */
    private fun surfaceIr(applier: String): String =
        """
        FILE fqName:crow.site.counter fileName:/tmp/Counter.kt
          FUN name:Counter visibility:public modality:FINAL returnType:kotlin.Unit
            BLOCK_BODY
              CLASS CLASS name:Local modality:FINAL visibility:local superTypes:[crow.signals.LocalGraph]
                FIELD name:t1 type:crow.signals.IntBindable? visibility:public
                FUN name:update visibility:public modality:FINAL returnType:kotlin.Unit
                  BLOCK_BODY
                    WHEN type=kotlin.Unit origin=null
                      BRANCH
                        if: CONST Long type=kotlin.Long value=2
                        then: BLOCK type=kotlin.Unit origin=null
                          VAR IR_TEMPORARY_VARIABLE name:tmp1 type:crow.signals.IntBindable? [val]
                            GET_FIELD 'FIELD name:t1 type:crow.signals.IntBindable? visibility:public' type=crow.signals.IntBindable? origin=null
                          CALL 'public abstract fun applyInt (slot: kotlin.Int, value: kotlin.Int): kotlin.Unit declared in crow.signals.IntBindable' type=kotlin.Unit origin=null
                            ARG slot: CONST Int type=kotlin.Int value=0
                            ARG value: CALL 'public final fun get${'$'}accent (): kotlin.Int declared in crow.site.counter.Counter.Local' type=kotlin.Int origin=null
              VAR IR_TEMPORARY_VARIABLE name:tmp0_applied type:crow.signals.IntBindable [val]
                CALL 'internal final fun fuseOther (node: crow.ui.node.LNode): crow.signals.IntBindable declared in crow.ui' type=crow.signals.IntBindable origin=null
              VAR IR_TEMPORARY_VARIABLE name:tmp0_applied type:crow.signals.IntBindable [val]
                CALL 'internal final fun $applier (node: crow.ui.node.LNode): crow.signals.IntBindable declared in crow.ui' type=crow.signals.IntBindable origin=null
              SET_FIELD 'FIELD name:t1 type:crow.signals.IntBindable? visibility:public' type=kotlin.Unit origin=null
                value: GET_VAR 'val tmp0_applied: crow.signals.IntBindable [val]' type=crow.signals.IntBindable origin=null
        """
            .trimIndent()

    @Test
    fun rejectsIrWithoutLocalGraph() {
        assertFailsWith<GradleException> { CounterIrParser.parse("FILE fqName:empty") }
    }
}
