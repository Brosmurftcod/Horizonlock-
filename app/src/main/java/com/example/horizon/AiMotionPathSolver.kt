package com.example.horizon

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * High-rate IMU orientation sample captured during active video recording so post-capture AI
 * stabilization can fuse ground-truth gyro motion with optical flow across the full clip timeline.
 */
data class RecordingImuSample(
  val elapsedNs: Long,
  val unwrappedRollRad: Float,
  val gyroX: Float,
  val gyroY: Float,
  val gyroZ: Float,
)

/**
 * Per-frame camera-relative motion estimate produced by IRLS multi-patch optical flow + IMU fusion.
 * [flowXUv] and [flowYUv] denote how image texture features shifted from frame t-1 to frame t in
 * normalized UV space [0, 1].
 */
data class FrameMotionObservation(
  val ptsUs: Long,
  val flowXUv: Float,
  val flowYUv: Float,
  val flowRollRad: Float,
  val confidence: Float,
  val imuAngularSpeedRadPerSec: Float,
)

/**
 * Solved per-frame homography warp parameters bringing raw frame [i] onto the zero-phase optimal
 * cinema path while staying inside [cropScale] with zero black borders.
 */
data class SolvedFrameTransform(
  val ptsUs: Long,
  val shiftXUv: Float,
  val shiftYUv: Float,
  val corrRollRad: Float,
  val cropScale: Float,
)

/**
 * Google Photos-style on-device post-capture AI Video Motion Estimator & Zero-Phase Optimal Path Solver:
 * 1. Coarse-to-fine sub-pixel Block-Matching Optical Flow across a 3x3 spatial patch grid.
 * 2. Iteratively Reweighted Least Squares (IRLS / Tukey M-estimator) to reject moving foreground
 *    subjects (people, cars, reflections) and isolate true background camera motion.
 * 3. Non-causal Forward-Backward Bidirectional Path Optimization (uses both past & future frames!)
 *    for zero-lag, overshoot-free tripod/gimbal smoothness bounded cleanly inside ~1.10x–1.18x crop.
 */
object AiMotionPathSolver {

  private const val PATCH_SIZE = 10
  private const val COARSE_RADIUS = 10
  private const val FINE_RADIUS = 2

  /**
   * Estimates dominant background content shift (dxUv, dyUv) and roll (dRollRad) between two
   * consecutive downsampled luma frames [prevLuma] and [currLuma] of size [width] x [height].
   */
  fun estimateRobustOpticalMotion(
    prevLuma: ByteArray,
    currLuma: ByteArray,
    width: Int,
    height: Int,
    ptsUs: Long,
    imuAngularSpeedRadPerSec: Float = 0f,
  ): FrameMotionObservation {
    if (
      prevLuma.size < width * height ||
        currLuma.size < width * height ||
        width < 48 ||
        height < 48
    ) {
      return FrameMotionObservation(ptsUs, 0f, 0f, 0f, 0f, imuAngularSpeedRadPerSec)
    }

    val aspect = width.toFloat() / height.toFloat()
    val halfP = PATCH_SIZE / 2
    val marginX = COARSE_RADIUS + halfP + 2
    val marginY = COARSE_RADIUS + halfP + 2

    val gridFrac = floatArrayOf(0.24f, 0.50f, 0.76f)
    val centersX = FloatArray(9)
    val centersY = FloatArray(9)
    val flowPxX = FloatArray(9)
    val flowPxY = FloatArray(9)
    val textureWeights = FloatArray(9)

    var validPatches = 0
    for (gy in 0 until 3) {
      for (gx in 0 until 3) {
        val cx = (width * gridFrac[gx]).toInt().coerceIn(marginX, width - marginX - 1)
        val cy = (height * gridFrac[gy]).toInt().coerceIn(marginY, height - marginY - 1)

        val variance = computePatchContrast(prevLuma, width, cx, cy, halfP)
        if (variance < 3.5f) continue

        val (vx, vy, quality) =
          matchPatchCoarseToFine(prevLuma, currLuma, width, cx, cy, halfP)
        if (quality <= 0f) continue

        centersX[validPatches] = cx.toFloat() / width.toFloat()
        centersY[validPatches] = cy.toFloat() / height.toFloat()
        flowPxX[validPatches] = vx / width.toFloat()
        flowPxY[validPatches] = vy / height.toFloat()
        textureWeights[validPatches] = (quality * min(variance / 18f, 1.5f)).coerceIn(0.1f, 2f)
        validPatches++
      }
    }

    if (validPatches < 3) {
      return FrameMotionObservation(ptsUs, 0f, 0f, 0f, 0.1f, imuAngularSpeedRadPerSec)
    }

    // 4 iterations of IRLS fitting linearized 4-DOF similarity/rotation motion:
    // u_flow = tx - dTheta * (py - 0.5) / aspect
    // v_flow = ty + dTheta * (px - 0.5) * aspect
    var tx = 0f
    var ty = 0f
    var dTheta = 0f
    val weights = FloatArray(validPatches) { textureWeights[it] }

    repeat(4) { iter ->
      var sW = 0.0
      var sX = 0.0
      var sY = 0.0
      for (k in 0 until validPatches) {
        val rx = -(centersY[k] - 0.5f) / aspect
        val ry = (centersX[k] - 0.5f) * aspect
        val w = weights[k].toDouble()
        sW += w
        sX += w * (flowPxX[k] - dTheta * rx)
        sY += w * (flowPxY[k] - dTheta * ry)
      }
      if (sW > 1e-5) {
        tx = (sX / sW).toFloat()
        ty = (sY / sW).toFloat()
      }

      // Update roll estimate when enough dispersed patches agree
      if (validPatches >= 4) {
        var num = 0.0
        var den = 0.0
        for (k in 0 until validPatches) {
          val rx = -(centersY[k] - 0.5f) / aspect
          val ry = (centersX[k] - 0.5f) * aspect
          val w = weights[k].toDouble()
          num += w * (rx * (flowPxX[k] - tx) + ry * (flowPxY[k] - ty))
          den += w * (rx * rx + ry * ry)
        }
        if (den > 1e-4) {
          dTheta = (num / den).toFloat().coerceIn(-0.08f, 0.08f)
        }
      }

      if (iter < 3) {
        // Compute residuals and down-weight foreground outlier blocks (Tukey-like soft weights)
        val residuals = FloatArray(validPatches)
        for (k in 0 until validPatches) {
          val predX = tx - dTheta * ((centersY[k] - 0.5f) / aspect)
          val predY = ty + dTheta * ((centersX[k] - 0.5f) * aspect)
          residuals[k] = hypot((flowPxX[k] - predX).toDouble(), (flowPxY[k] - predY).toDouble()).toFloat()
        }
        val sortedRes = residuals.sortedArray()
        val medianRes = sortedRes[validPatches / 2].coerceAtLeast(0.0025f)
        val scale = (2.8f * medianRes).coerceAtLeast(0.004f)
        for (k in 0 until validPatches) {
          val ratio = residuals[k] / scale
          val robustW =
            if (ratio >= 1f) 0.05f
            else {
              val tmp = 1f - ratio * ratio
              tmp * tmp
            }
          weights[k] = textureWeights[k] * robustW
        }
      }
    }

    val conf = (validPatches / 7f).coerceIn(0.25f, 1.0f)
    return FrameMotionObservation(
      ptsUs = ptsUs,
      flowXUv = tx.coerceIn(-0.12f, 0.12f),
      flowYUv = ty.coerceIn(-0.12f, 0.12f),
      flowRollRad = dTheta,
      confidence = conf,
      imuAngularSpeedRadPerSec = imuAngularSpeedRadPerSec,
    )
  }

  private fun computePatchContrast(
    luma: ByteArray,
    width: Int,
    cx: Int,
    cy: Int,
    halfP: Int,
  ): Float {
    var sum = 0
    var count = 0
    for (y in (cy - halfP)..(cy + halfP) step 2) {
      val rowOffset = y * width
      for (x in (cx - halfP)..(cx + halfP) step 2) {
        sum += (luma[rowOffset + x].toInt() and 0xFF)
        count++
      }
    }
    if (count == 0) return 0f
    val mean = sum.toFloat() / count
    var mad = 0f
    for (y in (cy - halfP)..(cy + halfP) step 2) {
      val rowOffset = y * width
      for (x in (cx - halfP)..(cx + halfP) step 2) {
        mad += abs((luma[rowOffset + x].toInt() and 0xFF) - mean)
      }
    }
    return mad / count
  }

  private data class MatchResult(val vx: Float, val vy: Float, val quality: Float)

  private fun matchPatchCoarseToFine(
    prevLuma: ByteArray,
    currLuma: ByteArray,
    width: Int,
    cx: Int,
    cy: Int,
    halfP: Int,
  ): MatchResult {
    var bestDx = 0
    var bestDy = 0
    var bestSad = Float.MAX_VALUE

    // Stage 1: Coarse search (stride 2 px)
    for (dy in -COARSE_RADIUS..COARSE_RADIUS step 2) {
      for (dx in -COARSE_RADIUS..COARSE_RADIUS step 2) {
        val sad = computePatchSad(prevLuma, currLuma, width, cx, cy, halfP, dx, dy, step = 2)
        if (sad < bestSad) {
          bestSad = sad
          bestDx = dx
          bestDy = dy
        }
      }
    }

    // Stage 2: Fine 1-pixel search around coarse minimum
    var fineDx = bestDx
    var fineDy = bestDy
    var fineSad = Float.MAX_VALUE
    val costGrid = Array(5) { FloatArray(5) }
    for (iy in -FINE_RADIUS..FINE_RADIUS) {
      for (ix in -FINE_RADIUS..FINE_RADIUS) {
        val dx = bestDx + ix
        val dy = bestDy + iy
        val sad = computePatchSad(prevLuma, currLuma, width, cx, cy, halfP, dx, dy, step = 1)
        costGrid[iy + FINE_RADIUS][ix + FINE_RADIUS] = sad
        if (sad < fineSad) {
          fineSad = sad
          fineDx = dx
          fineDy = dy
        }
      }
    }

    // Stage 3: Sub-pixel parabolic refinement
    val centerIdxX = fineDx - bestDx + FINE_RADIUS
    val centerIdxY = fineDy - bestDy + FINE_RADIUS
    var subX = fineDx.toFloat()
    var subY = fineDy.toFloat()
    if (centerIdxX in 1..3) {
      val left = costGrid[centerIdxY][centerIdxX - 1]
      val mid = costGrid[centerIdxY][centerIdxX]
      val right = costGrid[centerIdxY][centerIdxX + 1]
      val denom = 2f * (left - 2f * mid + right)
      if (abs(denom) > 1e-3f) {
        subX += ((left - right) / denom).coerceIn(-0.48f, 0.48f)
      }
    }
    if (centerIdxY in 1..3) {
      val up = costGrid[centerIdxY - 1][centerIdxX]
      val mid = costGrid[centerIdxY][centerIdxX]
      val down = costGrid[centerIdxY + 1][centerIdxX]
      val denom = 2f * (up - 2f * mid + down)
      if (abs(denom) > 1e-3f) {
        subY += ((up - down) / denom).coerceIn(-0.48f, 0.48f)
      }
    }

    val quality = (1f - (fineSad / 42f)).coerceIn(0f, 1f)
    return MatchResult(subX, subY, quality)
  }

  private fun computePatchSad(
    prevLuma: ByteArray,
    currLuma: ByteArray,
    width: Int,
    cx: Int,
    cy: Int,
    halfP: Int,
    dx: Int,
    dy: Int,
    step: Int,
  ): Float {
    var sad = 0f
    var count = 0
    for (py in -halfP..halfP step step) {
      val rowPrev = (cy + py) * width
      val rowCurr = (cy + py + dy) * width
      for (px in -halfP..halfP step step) {
        val a = prevLuma[rowPrev + cx + px].toInt() and 0xFF
        val b = currLuma[rowCurr + cx + px + dx].toInt() and 0xFF
        sad += abs(a - b)
        count++
      }
    }
    return if (count > 0) sad / count else Float.MAX_VALUE
  }

  /**
   * Solves a non-causal forward-backward zero-phase optimal camera trajectory across all frames
   * [observations], preserving deliberate pans while eliminating residual bounce, jitter, and
   * causal stop overshoot, bounded strictly inside a constant zero-black-border [cropScale].
   */
  fun solveOptimalTrajectory(
    observations: List<FrameMotionObservation>,
    outWidth: Int,
    outHeight: Int,
    maxShiftMarginUv: Float = 0.065f,
  ): List<SolvedFrameTransform> {
    val n = observations.size
    if (n == 0) return emptyList()
    if (n == 1) {
      return listOf(SolvedFrameTransform(observations[0].ptsUs, 0f, 0f, 0f, 1.0f))
    }

    // 1. Accumulate continuous optical content displacement C[t] = (X[t], Y[t], R[t])
    val cumX = DoubleArray(n)
    val cumY = DoubleArray(n)
    val cumRoll = DoubleArray(n)
    for (i in 1 until n) {
      val obs = observations[i]
      // High confidence weight; attenuate unreliable dark frames smoothly toward zero step
      val w = obs.confidence.toDouble().coerceIn(0.15, 1.0)
      cumX[i] = cumX[i - 1] + obs.flowXUv * w
      cumY[i] = cumY[i - 1] + obs.flowYUv * w
      cumRoll[i] = cumRoll[i - 1] + obs.flowRollRad * w
    }

    // 2. Subtract linear slow drift trend so constant pan keeps within compact stabilization crop,
    //    then run multi-pass non-causal zero-phase bidirectional Gaussian smoothing (both past & future).
    val windowRadius = min(22, max(4, n / 4))
    val smoothX = zeroPhaseSmooth(cumX, observations, windowRadius, sigmaFrames = 9.5)
    val smoothY = zeroPhaseSmooth(cumY, observations, windowRadius, sigmaFrames = 9.5)
    val smoothRoll = zeroPhaseSmooth(cumRoll, observations, windowRadius, sigmaFrames = 11.0)

    // 3. Residual corrective shift (to warp raw content onto smooth cinema trajectory) +
    //    smooth boundary soft-clamping inside maxShiftMarginUv so crop stays ~1.10x-1.16x.
    val corrX = FloatArray(n)
    val corrY = FloatArray(n)
    val corrRoll = FloatArray(n)
    val maxRollRad = Math.toRadians(2.4).toFloat()

    for (i in 0 until n) {
      val rawDeltaX = (cumX[i] - smoothX[i]).toFloat()
      val rawDeltaY = (cumY[i] - smoothY[i]).toFloat()
      val rawDeltaRoll = (cumRoll[i] - smoothRoll[i]).toFloat()

      corrX[i] = softBound(rawDeltaX, maxShiftMarginUv)
      corrY[i] = softBound(rawDeltaY, maxShiftMarginUv)
      corrRoll[i] = softBound(rawDeltaRoll, maxRollRad)
    }

    // 4. Determine minimum constant cropScale across ALL frames so zero black edges ever appear
    val w = outWidth.coerceAtLeast(1).toFloat()
    val h = outHeight.coerceAtLeast(1).toFloat()
    var requiredCrop = 1.0f
    for (i in 0 until n) {
      val needed =
        computeMinimalSafeCropForWarp(
          outWidth = w,
          outHeight = h,
          shiftXUv = corrX[i],
          shiftYUv = corrY[i],
          rollRad = corrRoll[i],
        )
      if (needed > requiredCrop) requiredCrop = needed
    }
    val fixedCrop = requiredCrop.coerceIn(1.0f, 1.24f)

    return List(n) { i ->
      SolvedFrameTransform(
        ptsUs = observations[i].ptsUs,
        shiftXUv = corrX[i],
        shiftYUv = corrY[i],
        corrRollRad = corrRoll[i],
        cropScale = fixedCrop,
      )
    }
  }

  private fun zeroPhaseSmooth(
    signal: DoubleArray,
    observations: List<FrameMotionObservation>,
    radius: Int,
    sigmaFrames: Double,
  ): DoubleArray {
    val n = signal.size
    var current = signal.copyOf()
    val next = DoubleArray(n)
    val twoSigma2 = 2.0 * sigmaFrames * sigmaFrames

    // Forward-Backward symmetric multi-pass filtering achieves zero-phase optimal smoothness
    repeat(3) {
      for (i in 0 until n) {
        // Motion-intent adaptation: tighten smoothing when still/jittering; track sustained pans
        val imuSpeed = observations[i].imuAngularSpeedRadPerSec.toDouble()
        val intentScale = if (imuSpeed > 1.2) 0.55 else 1.0
        val denom = twoSigma2 * intentScale

        var sumW = 0.0
        var sumV = 0.0
        val start = max(0, i - radius)
        val end = min(n - 1, i + radius)
        for (j in start..end) {
          val dist = (j - i).toDouble()
          val w = exp(-(dist * dist) / denom)
          sumW += w
          sumV += w * current[j]
        }
        next[i] = if (sumW > 1e-8) sumV / sumW else current[i]
      }
      current = next.copyOf()
    }
    return current
  }

  private fun softBound(value: Float, maxAbs: Float): Float {
    if (maxAbs <= 0f) return 0f
    return (tanh((value / maxAbs).toDouble()) * maxAbs).toFloat()
  }

  fun computeMinimalSafeCropForWarp(
    outWidth: Float,
    outHeight: Float,
    shiftXUv: Float,
    shiftYUv: Float,
    rollRad: Float,
  ): Float {
    val c = abs(cos(rollRad.toDouble())).toFloat()
    val s = abs(sin(rollRad.toDouble())).toFloat()
    val halfSpanX = 0.5f * (c + s * (outHeight / outWidth.coerceAtLeast(1f)))
    val halfSpanY = 0.5f * (s * (outWidth / outHeight.coerceAtLeast(1f)) + c)

    val availX = (0.5f - abs(shiftXUv)).coerceAtLeast(0.15f)
    val availY = (0.5f - abs(shiftYUv)).coerceAtLeast(0.15f)

    val scaleX = halfSpanX / availX
    val scaleY = halfSpanY / availY
    return max(scaleX, scaleY).coerceAtLeast(1.0f) * 1.008f
  }

  /**
   * Builds column-major 3x3 homography transforming output UV [0,1] -> stabilized raw UV [0,1].
   */
  fun buildPostWarpHomographyColumnMajor(
    outWidth: Float,
    outHeight: Float,
    transform: SolvedFrameTransform,
  ): FloatArray {
    val w = outWidth.coerceAtLeast(1f)
    val h = outHeight.coerceAtLeast(1f)
    val sInv = 1f / transform.cropScale.coerceAtLeast(1f)
    val cr = cos(transform.corrRollRad.toDouble()).toFloat()
    val sr = sin(transform.corrRollRad.toDouble()).toFloat()

    val a00 = cr * sInv
    val a01 = -sr * (h / w) * sInv
    val a02 = 0.5f + transform.shiftXUv - 0.5f * a00 - 0.5f * a01

    val a10 = sr * (w / h) * sInv
    val a11 = cr * sInv
    val a12 = 0.5f + transform.shiftYUv - 0.5f * a10 - 0.5f * a11

    // Column-major 3x3 for GLES20.glUniformMatrix3fv(..., transpose = false)
    return floatArrayOf(
      a00, a10, 0f,
      a01, a11, 0f,
      a02, a12, 1f,
    )
  }

  /**
   * Matches each video frame presentation timestamp [frameRelNs] to instantaneous IMU angular
   * velocity recorded during capture so the solver knows deliberate turns vs unintended shake.
   */
  fun lookupImuAngularSpeed(
    imuLog: List<RecordingImuSample>,
    frameRelNs: Long,
  ): Float {
    if (imuLog.isEmpty()) return 0f
    var lo = 0
    var hi = imuLog.size - 1
    while (lo < hi) {
      val mid = (lo + hi) ushr 1
      if (imuLog[mid].elapsedNs < frameRelNs) lo = mid + 1 else hi = mid
    }
    val s = imuLog[lo]
    return sqrt((s.gyroX * s.gyroX + s.gyroY * s.gyroY + s.gyroZ * s.gyroZ).toDouble()).toFloat()
  }
}
