package com.example.horizon

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure math utilities for 360-degree action-cam horizon lock, continuous phase unwrapping,
 * 3-axis EIS safety margins, and zero-black-border inscribed rectangle crop calculation.
 */
object HorizonMath {

  const val TWO_PI = (2.0 * PI).toFloat()
  const val PI_F = PI.toFloat()

  /**
   * Extracts roll (radians) and pitch (degrees) from a 3x3 row-major Android rotation matrix
   * produced by SensorManager.getRotationMatrixFromVector (world = R * device).
   *
   * Row 2 (indices 6, 7, 8) is the world-up unit vector expressed in device coordinates:
   * (gx, gy, gz).
   * - Portrait upright: (0, 1, 0) -> roll = 0
   * - Rotated 90 deg CCW (landscape-left): (1, 0, 0) -> roll = +PI/2
   * - Upside down portrait: (0, -1, 0) -> roll = +-PI
   */
  fun extractRollAndPitchFromRotationMatrix(
    rotMatrix: FloatArray,
    displayRotationDegrees: Int,
  ): Pair<Float, Float> {
    val gx = rotMatrix[6]
    val gy = rotMatrix[7]
    val gz = rotMatrix[8].coerceIn(-1f, 1f)

    // Rotate (gx, gy) by display rotation so roll=0 always aligns with current UI top
    val (rx, ry) =
      when (((displayRotationDegrees % 360) + 360) % 360) {
        90 -> gy to -gx
        180 -> -gx to -gy
        270 -> -gy to gx
        else -> gx to gy
      }

    val planarMag = hypot(rx.toDouble(), ry.toDouble()).toFloat()
    val rollRad =
      if (planarMag > 0.05f) {
        atan2(rx, ry)
      } else {
        0f
      }
    val pitchDeg = Math.toDegrees(atan2(gz.toDouble(), planarMag.toDouble())).toFloat()
    return rollRad to pitchDeg
  }

  /**
   * Unwraps a wrapped angle in [-PI, PI] relative to a continuous reference angle so 360-degree
   * rotations never suffer +/-180 deg discontinuity jumps.
   */
  fun unwrapAngle(previousUnwrapped: Float, newWrapped: Float): Float {
    var delta = (newWrapped - previousUnwrapped) % TWO_PI
    if (delta > PI_F) delta -= TWO_PI
    if (delta < -PI_F) delta += TWO_PI
    return previousUnwrapped + delta
  }

  /**
   * Normalizes an arbitrary angle in radians into [-PI, PI].
   */
  fun wrapToPi(angleRad: Float): Float {
    var a = angleRad % TWO_PI
    if (a > PI_F) a -= TWO_PI
    if (a < -PI_F) a += TWO_PI
    return a
  }

  /**
   * Soft-clamps a signed shift into [-maxAbs, +maxAbs] using a smooth saturation curve so rapid
   * bumps never hit a hard mechanical stop.
   */
  fun softClampShift(rawShift: Float, maxAbs: Float): Float {
    if (maxAbs <= 0f) return 0f
    val normalized = rawShift / maxAbs
    val saturated = kotlin.math.tanh(normalized.toDouble()).toFloat()
    return saturated * maxAbs
  }

  /**
   * Computes the minimum isotropic zoom scale (>= 1.0) required so that a rotated target rectangle
   * of size (targetW, targetH) remains strictly inside the source sensor frame (sourceW, sourceH)
   * with zero black borders even under maximum 3-axis EIS pitch/yaw translation shifts.
   */
  fun computeInscribedCropScale(
    sourceWidth: Int,
    sourceHeight: Int,
    targetWidth: Int,
    targetHeight: Int,
    rollRad: Float,
    mode: HorizonMode,
    cropStrategy: CropStrategy,
    maxEisShiftUv: Float = 0f,
  ): Float {
    if (sourceWidth <= 0 || sourceHeight <= 0 || targetWidth <= 0 || targetHeight <= 0) {
      return 1.0f
    }

    val eisMargin = maxEisShiftUv.coerceIn(0f, 0.14f)
    if (mode == HorizonMode.OFF && eisMargin <= 0f) {
      return 1.0f
    }

    val sw = sourceWidth.toFloat()
    val sh = sourceHeight.toFloat()
    val tw = targetWidth.toFloat()
    val th = targetHeight.toFloat()

    // Base fit scale mapping target rectangle inside source rectangle at 0 degrees
    val baseFit = max(tw / sw, th / sh)
    val fittedW = tw / baseFit
    val fittedH = th / baseFit

    val baseHorizonScale =
      when {
        mode == HorizonMode.OFF -> 1.0f
        cropStrategy == CropStrategy.CONSTANT_ACTION -> {
          if (mode == HorizonMode.LOCK_360) {
            // Exact worst-case over all 360 degrees: diagonal of fitted target fits min(sw, sh)
            val diagonal = sqrt(fittedW * fittedW + fittedH * fittedH)
            val minSourceEdge = minOf(sw, sh)
            (diagonal / minSourceEdge).coerceAtLeast(1.0f)
          } else {
            // 45-degree leveling mode: worst-case up to 45 degrees
            val maxAngle = Math.toRadians(45.0).toFloat()
            val c = cos(maxAngle)
            val s = sin(maxAngle)
            val reqW = fittedW * c + fittedH * s
            val reqH = fittedW * s + fittedH * c
            max(reqW / sw, reqH / sh).coerceAtLeast(1.0f)
          }
        }
        else -> {
          val c = abs(cos(rollRad))
          val s = abs(sin(rollRad))
          val reqW = fittedW * c + fittedH * s
          val reqH = fittedW * s + fittedH * c
          max(reqW / sw, reqH / sh).coerceAtLeast(1.0f)
        }
      }

    return if (eisMargin > 0f) {
      (baseHorizonScale / (1f - 2f * eisMargin)).coerceAtLeast(1.0f)
    } else {
      baseHorizonScale
    }
  }

  /**
   * Computes the target compensation roll angle (radians) based on the active HorizonMode.
   * In LEVEL_45 mode, clamps lock to +/-45 degrees cleanly.
   */
  fun applyHorizonModeLimit(unwrappedRollRad: Float, mode: HorizonMode): Float {
    return when (mode) {
      HorizonMode.OFF -> 0f
      HorizonMode.LOCK_360 -> unwrappedRollRad
      HorizonMode.LEVEL_45 -> {
        val wrapped = wrapToPi(unwrappedRollRad)
        val limit = Math.toRadians(45.0).toFloat()
        wrapped.coerceIn(-limit, limit)
      }
    }
  }
}
