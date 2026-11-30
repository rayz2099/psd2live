package io.github.psd2live.application

import io.github.psd2live.core.*
import kotlinx.serialization.json.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 验证手动 physics_put 的默认归一化幅值、PhysicsResponse 对非水平/单侧输入的激励、
 * physics_fit 对低占比输出的标定能力以及 response 诊断输出契约。
 */
class PhysicsPutAndFitCalibrationTest {
    private val ranges = mapOf(
        "ParamAngleX" to PhysicsEngine.Range(-30f, 30f, 0f),
        "ParamAngleY" to PhysicsEngine.Range(-30f, 30f, 0f),
        "ParamAngleZ" to PhysicsEngine.Range(-30f, 30f, 0f),
        "ParamBodyAngleX" to PhysicsEngine.Range(-10f, 10f, 0f),
        "ParamBodyAngleZ" to PhysicsEngine.Range(-10f, 10f, 0f),
        "ParamEyeLOpen" to PhysicsEngine.Range(0f, 1f, 1f),
        "ParamBreath" to PhysicsEngine.Range(0f, 1f, 0f),
        "ParamNormIn" to PhysicsEngine.Range(-1f, 1f, 0f),
        "ParamNormOut" to PhysicsEngine.Range(-1f, 1f, 0f),
        "ParamWideOut" to PhysicsEngine.Range(-30f, 30f, 0f),
    )

    @Test fun physicsPutTemplateUsesWideAngleNormalizationAndProducesVisibleMotion() {
        val req = PhysicsAuthoring.request(
            groups = emptyList(),
            arguments = buildJsonObject {
                put("id", "ManualHair")
                putJsonArray("inputs") {
                    addJsonObject { put("parameter", "ParamNormIn"); put("weight", 100); put("type", "angle") }
                }
                putJsonArray("outputs") {
                    addJsonObject { put("parameter", "ParamNormOut"); put("vertex", 1) }
                }
            },
            available = ranges.keys,
        )
        val edit = req.edit!!
        assertEquals(-30f, edit.normalization.angleMin)
        assertEquals(30f, edit.normalization.angleMax)

        val trace = PhysicsResponse.trace(edit, ranges)
        val reach = trace.reach.getValue(0)
        val p2p = trace.peakToPeak.getValue("ParamNormOut")
        assertTrue(reach > 0.4f, "default physics_put on [-1, 1] should produce clear swing, got reach=$reach")
        assertTrue(p2p > 0.4f, "default physics_put peak-to-peak should be visible, got p2p=$p2p")
    }

    @Test fun physicsResponseExcitesVerticalTiltEyeAndZeroOneInputs() {
        val cases = listOf(
            "ParamAngleY" to PhysicsSourceType.X,
            "ParamAngleZ" to PhysicsSourceType.ANGLE,
            "ParamEyeLOpen" to PhysicsSourceType.X,
            "ParamBreath" to PhysicsSourceType.ANGLE,
        )
        for ((inputParam, sourceType) in cases) {
            val edit = RigPhysicsEdit(
                id = "G_$inputParam",
                name = "G_$inputParam",
                inputs = listOf(PhysicsInput(inputParam, 100f, sourceType)),
                outputs = listOf(PhysicsOutput("ParamNormOut", 1, 1f)),
                segments = listOf(PhysicsSegment(10f, 0.9f, 0.9f, 1.2f)),
                normalization = PhysicsNormalization(angleMin = -30f, angleMax = 30f),
            )
            val trace = PhysicsResponse.trace(edit, ranges)
            val reach = trace.reach.getValue(0)
            assertTrue(reach > 0.1f, "PhysicsResponse.trace must excite $inputParam ($sourceType), got reach=$reach")
        }
    }

    @Test fun fitScalesRescuesLowReachOutputsAndResponseReportFlagsLowAmplitude() {
        val weak = RigPhysicsEdit(
            id = "WeakWide",
            name = "WeakWide",
            inputs = listOf(PhysicsInput("ParamAngleZ", 100f, PhysicsSourceType.ANGLE)),
            outputs = listOf(PhysicsOutput("ParamWideOut", 1, 1f)),
            segments = listOf(PhysicsSegment(10f, 0.9f, 0.9f, 1.2f)),
            normalization = PhysicsNormalization(angleMin = -10f, angleMax = 10f),
        )
        val beforeTrace = PhysicsResponse.trace(weak, ranges)
        val beforeReach = beforeTrace.reach.getValue(0)
        assertTrue(beforeReach in 0.001f..0.01f, "expected sub-1% reach before fit, got $beforeReach")

        val beforeReport = WorkspacePhysicsEdits.responseReport(weak, ranges, 60)
        val beforeResp = beforeReport.getValue("response").jsonObject
        val lowAmp = beforeResp.getValue("low_amplitude_outputs").jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("ParamWideOut"), lowAmp)
        assertTrue("note" in beforeResp)

        val fitted = PhysicsAuthoring.fitScales(weak, beforeTrace.reach, target = 1f)
        assertTrue(fitted.outputs.single().scale > 50f, "fitScales must scale up sub-1% reach output: ${fitted.outputs}")
        val afterTrace = PhysicsResponse.trace(fitted, ranges)
        assertEquals(1f, afterTrace.reach.getValue(0), 0.05f)

        val afterReport = WorkspacePhysicsEdits.responseReport(fitted, ranges, 60)
        val afterResp = afterReport.getValue("response").jsonObject
        assertTrue("low_amplitude_outputs" !in afterResp, "calibrated physics should not flag low amplitude: $afterResp")

        // 校验诊断字段严格满足 physics_put / physics_fit 结果契约，防止运行时结果校验拒收。
        val putPayload = buildJsonObject {
            put("project_id", "p1"); put("state", "s1"); put("history_node_id", "h1")
            put("revision", "r1"); put("applied", true)
            put("response", afterResp)
        }
        val putSchema = requireNotNull(WorkspaceAuthoringResultSchemas.forOperation("physics_put"))
        val fitSchema = requireNotNull(WorkspaceAuthoringResultSchemas.forOperation("physics_fit"))
        validateWorkspaceResult("physics_put", putSchema, putPayload)
        validateWorkspaceResult("physics_fit", fitSchema, putPayload)
    }
}
