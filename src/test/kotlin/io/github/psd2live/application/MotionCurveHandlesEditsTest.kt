package io.github.psd2live.application

import io.github.psd2live.core.MotionCurveMath
import io.github.psd2live.core.MotionHandle
import io.github.psd2live.core.MotionInterpolation
import kotlinx.serialization.json.*
import org.umamo.runtime.model.Parameter
import org.umamo.runtime.model.ParameterId
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 验证 motion_put 与 motion_set_key 在省略控制柄时自动生成 Fritsch-Carlson 平滑切线，
 * 并在极值、保持段、循环接缝与显式控制柄场景下保持准确行为。
 */
class MotionCurveHandlesEditsTest {
    private val paramAngle = Parameter(ParameterId("ParamAngleX"), "Angle X", -30f, 30f, 0f)
    private val ranges = mapOf("ParamAngleX" to (-30f..30f))
    private val params = listOf(paramAngle)

    private fun putClip(
        loop: Boolean,
        duration: Float,
        keys: List<JsonObject>,
    ) = WorkspaceSkeletonMotionEdits.motion(
        current = emptyList(),
        request = buildJsonObject {
            put("mode", "put")
            putJsonObject("clip") {
                put("id", "m1")
                put("name", "Test")
                put("loop", loop)
                put("duration", duration)
                putJsonArray("curves") {
                    addJsonObject {
                        put("parameter", "ParamAngleX")
                        put("keys", JsonArray(keys))
                    }
                }
            }
        },
        ranges = ranges,
        skeleton = null,
        parameters = params,
    ).single()

    private fun keyJson(
        time: Float,
        value: Float,
        interp: String? = null,
        inHandle: Pair<Float, Float>? = null,
        outHandle: Pair<Float, Float>? = null,
    ) = buildJsonObject {
        put("time", time)
        put("value", value)
        interp?.let { put("interpolation", it) }
        inHandle?.let { (x, y) -> putJsonArray("in") { add(x); add(y) } }
        outHandle?.let { (x, y) -> putJsonArray("out") { add(x); add(y) } }
    }

    @Test fun motionPutDerivesSmoothIntermediateHandlesAndKeepsEndpointsFlat() {
        val clip = putClip(
            loop = false,
            duration = 2f,
            keys = listOf(keyJson(0f, 0f), keyJson(1f, 10f), keyJson(2f, 20f)),
        )
        val curve = clip.curve("ParamAngleX")!!
        val k0 = curve.keys[0]
        val k1 = curve.keys[1]
        val k2 = curve.keys[2]
        assertEquals(0f, k0.outHandle.y, 1e-4f)
        assertEquals(0f, k2.inHandle.y, 1e-4f)
        assertTrue(k1.inHandle.y < -3f, "intermediate inHandle should carry negative offset for upward slope: ${k1.inHandle}")
        assertTrue(k1.outHandle.y > 3f, "intermediate outHandle should carry positive offset for upward slope: ${k1.outHandle}")
        val leftSlope = MotionCurveMath.slope(curve, 1f, after = false)
        val rightSlope = MotionCurveMath.slope(curve, 1f, after = true)
        assertEquals(10f, leftSlope, 1e-2f)
        assertEquals(10f, rightSlope, 1e-2f)
    }

    @Test fun motionPutKeepsExtremaAndHoldsFlat() {
        val clip = putClip(
            loop = false,
            duration = 4f,
            keys = listOf(
                keyJson(0f, 0f),
                keyJson(1f, 10f),
                keyJson(2f, 10f),
                keyJson(3f, 0f),
                keyJson(4f, 10f),
            ),
        )
        val keys = clip.curve("ParamAngleX")!!.keys
        // Hold ends (t=1, t=2) and local minimum (t=3) must stay flat.
        assertEquals(0f, keys[1].inHandle.y, 1e-4f)
        assertEquals(0f, keys[1].outHandle.y, 1e-4f)
        assertEquals(0f, keys[2].inHandle.y, 1e-4f)
        assertEquals(0f, keys[2].outHandle.y, 1e-4f)
        assertEquals(0f, keys[3].inHandle.y, 1e-4f)
        assertEquals(0f, keys[3].outHandle.y, 1e-4f)
    }

    @Test fun motionPutPreservesExplicitHandlesVerbatimIncludingExplicitFlat() {
        val customOut = 0.4f to 0f
        val customIn = 0.25f to -1.5f
        val clip = putClip(
            loop = false,
            duration = 2f,
            keys = listOf(
                keyJson(0f, 0f),
                keyJson(1f, 10f, inHandle = customIn, outHandle = customOut),
                keyJson(2f, 20f),
            ),
        )
        val mid = clip.curve("ParamAngleX")!!.keys[1]
        assertEquals(MotionHandle(0.25f, -1.5f), mid.inHandle)
        assertEquals(MotionHandle(0.4f, 0f), mid.outHandle)
    }

    @Test fun motionPutRespectsClosedLoopSeamAndSkipsUnclosedLoopEnds() {
        val closed = putClip(
            loop = true,
            duration = 4f,
            keys = listOf(
                keyJson(0f, 0f),
                keyJson(1f, 10f),
                keyJson(2f, 0f),
                keyJson(3f, -10f),
                keyJson(4f, 0f),
            ),
        )
        val closedCurve = closed.curve("ParamAngleX")!!
        assertTrue(closedCurve.keys.first().outHandle.y > 3f, "closed loop start should carry seam slope")
        assertTrue(closedCurve.keys.last().inHandle.y < -3f, "closed loop end should carry matching seam slope")
        assertEquals(0f, closedCurve.keys[1].inHandle.y, 1e-4f)
        assertEquals(0f, closedCurve.keys[3].outHandle.y, 1e-4f)
        val startSlope = MotionCurveMath.slope(closedCurve, 0f, after = true)
        val endSlope = MotionCurveMath.slope(closedCurve, 4f, after = false)
        assertEquals(startSlope, endSlope, 1e-2f)

        val unclosed = putClip(
            loop = true,
            duration = 4f,
            keys = listOf(keyJson(0f, 0f), keyJson(1f, 10f), keyJson(2f, 20f)),
        )
        val unclosedKeys = unclosed.curve("ParamAngleX")!!.keys
        assertEquals(0f, unclosedKeys.first().outHandle.y, 1e-4f)
        assertEquals(0f, unclosedKeys.last().inHandle.y, 1e-4f)
        assertTrue(unclosedKeys[1].outHandle.y > 3f)
    }

    @Test fun motionSetKeySmoothsIncrementalKeysWhilePreservingExplicitHandles() {
        var clips = WorkspaceSkeletonMotionEdits.motion(
            current = emptyList(),
            request = buildJsonObject { put("mode", "create"); put("id", "c1"); put("name", "C1") },
            ranges = ranges,
            skeleton = null,
            parameters = params,
        )
        fun setKey(key: JsonObject) {
            clips = WorkspaceSkeletonMotionEdits.motion(
                current = clips,
                request = buildJsonObject {
                    put("mode", "set_key"); put("id", "c1"); put("parameter", "ParamAngleX"); put("key", key)
                },
                ranges = ranges,
                skeleton = null,
                parameters = params,
            )
        }
        setKey(keyJson(0f, 0f, outHandle = 0.25f to 1.2f))
        setKey(keyJson(1f, 10f))
        setKey(keyJson(2f, 20f))
        val keys = clips.single().curve("ParamAngleX")!!.keys
        assertEquals(MotionHandle(0.25f, 1.2f), keys[0].outHandle)
        assertTrue(keys[1].inHandle.y < -3f && keys[1].outHandle.y > 3f, "neighbor intermediate key should become smooth: ${keys[1]}")
        assertEquals(0f, keys[2].inHandle.y, 1e-4f)
        assertEquals(MotionInterpolation.BEZIER, keys[1].interpolation)
    }
}
