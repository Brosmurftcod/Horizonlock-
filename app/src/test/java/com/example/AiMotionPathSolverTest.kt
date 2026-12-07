package com.example

import com.example.horizon.AiMotionPathSolver
import com.example.horizon.FrameMotionObservation
import com.example.horizon.HorizonMath
import com.example.horizon.RecordingImuSample
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AiMotionPathSolverTest {

  @Test
  fun estimateRobustOpticalMotion_recoversBackgroundShiftIgnoringOutlierBlock() {
    val w = 96
    val h = 160
    fun samplePattern(fx: Double, fy: Double): Int {
      val v =
        128.0 +
          50.0 * sin(fx * 0.42 + fy * 0.17) +
          38.0 * cos(fx * 0.19 - fy * 0.37) +
          22.0 * sin(fx * 0.85) * cos(fy * 0.72)
      return v.toInt().coerceIn(0, 255)
    }

    val prev = ByteArray(w * h)
    val curr = ByteArray(w * h)
    val shiftPxX = 3.0
    val shiftPxY = -2.0

    for (y in 0 until h) {
      for (x in 0 until w) {
        prev[y * w + x] = samplePattern(x.toDouble(), y.toDouble()).toByte()
        // Feature at (px, py) moves to (px + shiftPxX, py + shiftPxY):
        // I_curr(x, y) = I_prev(x - shiftPxX, y - shiftPxY)
        curr[y * w + x] = samplePattern(x - shiftPxX, y - shiftPxY).toByte()
      }
    }

    // Corrupt center patch with an intense moving foreground subject shifting in opposite direction
    for (y in (h * 0.42).toInt()..(h * 0.58).toInt()) {
      for (x in (w * 0.40).toInt()..(w * 0.60).toInt()) {
        curr[y * w + x] = samplePattern(x + 8.0, y - 6.0).toByte()
      }
    }

    val obs = AiMotionPathSolver.estimateRobustOpticalMotion(prev, curr, w, h, ptsUs = 33_333L)
    assertTrue("Expected confident fit, got ${obs.confidence}", obs.confidence >= 0.5f)
    assertEquals((shiftPxX / w).toFloat(), obs.flowXUv, 0.008f)
    assertEquals((shiftPxY / h).toFloat(), obs.flowYUv, 0.008f)
  }

  @Test
  fun solveOptimalTrajectory_eliminatesWalkingBounceWithZeroBlackBorders() {
    val frameCount = 90
    val obs =
      List(frameCount) { i ->
        val sign = if (i % 2 == 0) 1f else -1f
        val dY = sign * 0.018f
        val dX = sin(i * 0.4).toFloat() * 0.005f
        FrameMotionObservation(
          ptsUs = i * 33_333L,
          flowXUv = dX,
          flowYUv = dY,
          flowRollRad = sign * 0.004f,
          confidence = 0.95f,
          imuAngularSpeedRadPerSec = 0.25f,
        )
      }

    val solved =
      AiMotionPathSolver.solveOptimalTrajectory(
        observations = obs,
        outWidth = 1080,
        outHeight = 1920,
        maxShiftMarginUv = 0.062f,
      )
    assertEquals(frameCount, solved.size)

    // Verify constant crop scale across entire clip
    val expectedCrop = solved[0].cropScale
    assertTrue("Expected compact AI crop in [1.02, 1.24], got $expectedCrop", expectedCrop in 1.02f..1.24f)

    // Verify stabilized content path suppresses alternating ±0.018 bounce jitter significantly
    var cumY = 0f
    val stabilizedCenterY = FloatArray(frameCount)
    for (i in 0 until frameCount) {
      cumY += obs[i].flowYUv
      assertEquals(expectedCrop, solved[i].cropScale, 1e-5f)
      // Warped center coordinate cancels residual oscillation around smooth path
      stabilizedCenterY[i] = cumY - solved[i].shiftYUv
    }
    var stepSum = 0f
    for (i in 1 until frameCount) {
      stepSum += abs(stabilizedCenterY[i] - stabilizedCenterY[i - 1])
    }
    val avgStabilizedStep = stepSum / (frameCount - 1)
    assertTrue("Expected walking bounce reduced < 0.006 UV/frame, got $avgStabilizedStep", avgStabilizedStep < 0.006f)

    // Verify zero black borders on all 4 corners for every frame
    val corners = arrayOf(0f to 0f, 1f to 0f, 0f to 1f, 1f to 1f)
    for (i in 0 until frameCount) {
      val colMajor = AiMotionPathSolver.buildPostWarpHomographyColumnMajor(1080f, 1920f, solved[i])
      val rowMajor =
        floatArrayOf(
          colMajor[0], colMajor[3], colMajor[6],
          colMajor[1], colMajor[4], colMajor[7],
          colMajor[2], colMajor[5], colMajor[8],
        )
      for ((u, v) in corners) {
        val (pu, pv) = HorizonMath.projectUv(rowMajor, u, v)
        assertTrue("u out of bounds ($pu) at frame $i", pu in 0.0f..1.0f)
        assertTrue("v out of bounds ($pv) at frame $i", pv in 0.0f..1.0f)
      }
    }
  }

  @Test
  fun lookupImuAngularSpeed_returnsMagnitudeAtTimestamp() {
    val log =
      listOf(
        RecordingImuSample(0L, 0f, 0f, 0f, 0f),
        RecordingImuSample(10_000_000L, 0.1f, 3f, 4f, 0f),
        RecordingImuSample(20_000_000L, 0.2f, 0f, 0f, 1f),
      )
    val speed = AiMotionPathSolver.lookupImuAngularSpeed(log, 9_500_000L)
    assertEquals(5.0f, speed, 1e-3f)
  }
}
