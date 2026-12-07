package com.example

import com.example.horizon.CropStrategy
import com.example.horizon.HorizonMath
import com.example.horizon.HorizonMode
import kotlin.math.PI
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
    // Row 2 = (0, 1, 0) means world-up aligns with +Y device axis
    val rot = floatArrayOf(1f, 0f, 0f, 0f, 0f, 1f, 0f, 1f, 0f)
    val (rollRad, pitchDeg) = HorizonMath.extractRollAndPitchFromRotationMatrix(rot, 0)
    assertEquals(0f, rollRad, 1e-4f)
    assertEquals(0f, pitchDeg, 1e-3f)
  }

  @Test
  fun inscribedCropScale_withEisMargin_neverExposesBorders() {
    val maxShift = 0.075f
    val scale =
      HorizonMath.computeInscribedCropScale(
        sourceWidth = 1080,
        sourceHeight = 1920,
        targetWidth = 1080,
        targetHeight = 1920,
        rollRad = 0.78f,
        mode = HorizonMode.LOCK_360,
        cropStrategy = CropStrategy.CONSTANT_ACTION,
        maxEisShiftUv = maxShift,
      )
    val baseNoEis =
      HorizonMath.computeInscribedCropScale(
        sourceWidth = 1080,
        sourceHeight = 1920,
        targetWidth = 1080,
        targetHeight = 1920,
        rollRad = 0.78f,
        mode = HorizonMode.LOCK_360,
        cropStrategy = CropStrategy.CONSTANT_ACTION,
      )
    assertTrue("Expected EIS scale > base scale", scale > baseNoEis)
  }

  @Test
  fun softClampShift_staysStrictlyWithinLimit() {
    val maxShift = 0.075f
    assertTrue(HorizonMath.softClampShift(10f, maxShift) <= maxShift)
    assertTrue(HorizonMath.softClampShift(-10f, maxShift) >= -maxShift)
    assertEquals(0f, HorizonMath.softClampShift(0f, maxShift), 1e-6f)
  }
}
