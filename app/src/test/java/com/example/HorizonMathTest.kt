package com.example

import com.example.horizon.CropStrategy
import com.example.horizon.HorizonMath
import com.example.horizon.HorizonMode
import com.example.horizon.Quat
import com.example.horizon.QuaternionOneEuroFilter
import kotlin.math.PI
import kotlin.math.abs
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
  fun dynamicMinimalCrop_uprightIsAround112x() {
    val scale =
      HorizonMath.computeInscribedCropScale(
        sourceWidth = 1080,
        sourceHeight = 1920,
        targetWidth = 1080,
        targetHeight = 1920,
        rollRad = 0f,
        mode = HorizonMode.LOCK_360,
        cropStrategy = CropStrategy.DYNAMIC_MAX_FOV,
        maxEisShiftUv = 0.055f,
      )
    assertTrue("Expected ~1.12x minimal upright crop, got $scale", scale in 1.10f..1.15f)
  }

  @Test
  fun inscribedCropScale_zeroBlackBordersAtAll360Angles() {
    val scale =
      HorizonMath.computeInscribedCropScale(
        sourceWidth = 1080,
        sourceHeight = 1920,
        targetWidth = 1080,
        targetHeight = 1920,
        rollRad = (PI / 4.0).toFloat(),
        mode = HorizonMode.LOCK_360,
        cropStrategy = CropStrategy.CONSTANT_ACTION,
      )
    assertTrue("Expected crop >= 2.0 for 9:16 360 lock, got $scale", scale >= 2.0f)
  }

  @Test
  fun inscribedCropScale_offModeReturnsUnity() {
    val scale =
      HorizonMath.computeInscribedCropScale(
        sourceWidth = 1080,
        sourceHeight = 1920,
        targetWidth = 1080,
        targetHeight = 1920,
        rollRad = 1.2f,
        mode = HorizonMode.OFF,
        cropStrategy = CropStrategy.CONSTANT_ACTION,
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
    val filter = QuaternionOneEuroFilter(minCutoffHz = 0.72f, beta = 0.042f, dCutoffHz = 1.0f)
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
  fun homographySafeCrop_keepsCornersInsideBoundsForWideAndMainFov() {
    val corners = arrayOf(0f to 0f, 1f to 0f, 0f to 1f, 1f to 1f)
    for (fov in listOf(78f, 112f)) {
      for (deg in listOf(0f, 15f, 45f, 90f, 135f, 180f)) {
        val roll = Math.toRadians(deg.toDouble()).toFloat()
        val base =
          HorizonMath.computeInscribedCropScale(
            sourceWidth = 1080,
            sourceHeight = 1920,
            targetWidth = 1080,
            targetHeight = 1920,
            rollRad = roll,
            mode = HorizonMode.LOCK_360,
            cropStrategy = CropStrategy.DYNAMIC_MAX_FOV,
            maxEisShiftUv = 0.055f,
          )
        val safe =
          HorizonMath.computeHomographySafeCropScale(
            outWidth = 1080f,
            outHeight = 1920f,
            horizontalFovDeg = fov,
            rollRad = roll,
            pitchRad = 0.06f,
            yawRad = -0.05f,
            initialCropScale = base,
            mirror = false,
          )
        val h =
          HorizonMath.buildHomographyRowMajor(
            outWidth = 1080f,
            outHeight = 1920f,
            horizontalFovDeg = fov,
            rollRad = roll,
            pitchRad = 0.06f,
            yawRad = -0.05f,
            cropScale = safe,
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
