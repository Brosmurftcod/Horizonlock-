package com.example

import com.example.horizon.BiquadLowPassFilter
import com.example.horizon.HorizonMath
import com.example.horizon.HorizonMode
import com.example.horizon.Quat
import com.example.horizon.QuaternionOneEuroFilter
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HorizonMathTest {

  @Test
  fun unwrapAngle_crossesPiBoundarySmoothly() {
    val prev = (PI - 0.05).toFloat()
    val nextWrapped = (-PI + 0.05).toFloat()
    val unwrapped = HorizonMath.unwrapAngle(prev, nextWrapped)
    assertEquals((PI + 0.05).toFloat(), unwrapped, 1e-4f)
  }

  @Test
  fun fixedModeCropScale_level45IsConstantAround145x() {
    val scale =
      HorizonMath.computeFixedModeCropScale(
        sourceWidth = 1080,
        sourceHeight = 1920,
        targetWidth = 1080,
        targetHeight = 1920,
        mode = HorizonMode.LEVEL_45,
        maxEisMarginUv = 0f,
      )
    assertTrue("Expected fixed LEVEL_45 crop ~1.45x, got $scale", scale in 1.42f..1.52f)
  }

  @Test
  fun fixedModeCropScale_lock360CoversFullDiagonalAround204x() {
    val scaleNoEis =
      HorizonMath.computeFixedModeCropScale(
        sourceWidth = 1080,
        sourceHeight = 1920,
        targetWidth = 1080,
        targetHeight = 1920,
        mode = HorizonMode.LOCK_360,
        maxEisMarginUv = 0f,
      )
    assertTrue("Expected 360 lock ~2.04x, got $scaleNoEis", scaleNoEis in 2.02f..2.06f)

    val scaleWithEis =
      HorizonMath.computeFixedModeCropScale(
        sourceWidth = 1080,
        sourceHeight = 1920,
        targetWidth = 1080,
        targetHeight = 1920,
        mode = HorizonMode.LOCK_360,
        maxEisMarginUv = 0.045f,
      )
    assertTrue("Expected 360 lock + EIS ~2.12x, got $scaleWithEis", scaleWithEis in 2.08f..2.18f)
  }

  @Test
  fun fixedModeCropScale_offModeReturnsUnityWithoutEis() {
    val scale =
      HorizonMath.computeFixedModeCropScale(
        sourceWidth = 1080,
        sourceHeight = 1920,
        targetWidth = 1080,
        targetHeight = 1920,
        mode = HorizonMode.OFF,
        maxEisMarginUv = 0f,
      )
    assertEquals(1.0f, scale, 1e-5f)
  }

  @Test
  fun extractRoll_uprightPortraitIsZero() {
    val rot = floatArrayOf(1f, 0f, 0f, 0f, 0f, 1f, 0f, 1f, 0f)
    val (rollRad, pitchDeg) = HorizonMath.extractRollAndPitchFromRotationMatrix(rot, 0)
    assertEquals(0f, rollRad, 1e-4f)
    assertEquals(0f, pitchDeg, 1e-3f)
  }

  @Test
  fun oneEuroQuaternionFilter_smoothsStepAndConvergesCleanly() {
    val filter = QuaternionOneEuroFilter(minCutoffHz = 0.78f, beta = 0.048f, dCutoffHz = 1.0f)
    filter.filter(Quat.IDENTITY, 0.01f)
    val target = Quat.integrateGyro(Quat.IDENTITY, 1.0f, 0.5f, 0f, 0.25f)
    var q = Quat.IDENTITY
    repeat(60) {
      q = filter.filter(target, 0.016f)
    }
    val remaining = HorizonMath.extractBodyAxisAngleDelta(q, target)
    assertTrue(abs(remaining.first) < 0.05f && abs(remaining.second) < 0.05f)
  }

  @Test
  fun biquadLowPassFilter_attenuatesHighFreqJitterAndPassesDcStep() {
    val lpf = BiquadLowPassFilter(cutoffHz = 6.2f)
    lpf.filter(0f, 0.002f)

    // DC step convergence at 500Hz (dt = 0.002s)
    var stepOut = 0f
    repeat(200) {
      stepOut = lpf.filter(1.0f, 0.002f)
    }
    assertTrue("Expected Biquad step response > 0.97, got $stepOut", stepOut > 0.97f)

    // 60Hz jitter rejection at 500Hz
    lpf.reset(0f)
    lpf.filter(0f, 0.002f)
    var maxAbsOutput = 0f
    for (i in 0 until 250) {
      val t = i * 0.002f
      val jitter = sin(2.0 * PI * 60.0 * t).toFloat()
      val y = lpf.filter(jitter, 0.002f)
      if (i > 125) {
        maxAbsOutput = maxOf(maxAbsOutput, abs(y))
      }
    }
    assertTrue("Expected 60Hz jitter attenuated < 0.05, got $maxAbsOutput", maxAbsOutput < 0.05f)
  }

  @Test
  fun homography_fixedLevel45KeepsCornersInsideBoundsWithinNaturalTilt() {
    val corners = arrayOf(0f to 0f, 1f to 0f, 0f to 1f, 1f to 1f)
    val fixedCrop =
      HorizonMath.computeFixedModeCropScale(
        sourceWidth = 1080,
        sourceHeight = 1920,
        targetWidth = 1080,
        targetHeight = 1920,
        mode = HorizonMode.LEVEL_45,
        maxEisMarginUv = 0.045f,
      )
    for (fov in listOf(78f, 112f)) {
      for (deg in listOf(-12f, 0f, 12f)) {
        val roll = Math.toRadians(deg.toDouble()).toFloat()
        val h =
          HorizonMath.buildHomographyRowMajor(
            outWidth = 1080f,
            outHeight = 1920f,
            horizontalFovDeg = fov,
            rollRad = roll,
            pitchRad = 0.025f,
            yawRad = -0.02f,
            cropScale = fixedCrop,
            mirror = false,
          )
        for ((u, v) in corners) {
          val (pu, pv) = HorizonMath.projectUv(h, u, v)
          assertTrue("u out of bounds ($pu) at fov=$fov deg=$deg", pu in 0.0005f..0.9995f)
          assertTrue("v out of bounds ($pv) at fov=$fov deg=$deg", pv in 0.0005f..0.9995f)
        }
      }
    }
  }
}
