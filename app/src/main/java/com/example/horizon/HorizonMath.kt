package com.example.horizon

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan
import kotlin.math.tanh

/**
 * Unit quaternion + 3D rotational homography (H = K * R * K^-1) + Quaternion One-Euro filter math
 * for flagship-grade smartphone EIS and minimal-crop 360-degree Horizon Lock.
 */
data class Quat(val w: Float, val x: Float, val y: Float, val z: Float) {

  fun normalized(): Quat {
    val n = sqrt((w * w + x * x + y * y + z * z).toDouble()).toFloat()
    return if (n > 1e-6f) Quat(w / n, x / n, y / n, z / n) else IDENTITY
  }

  fun conjugate(): Quat = Quat(w, -x, -y, -z)

  fun dot(o: Quat): Float = w * o.w + x * o.x + y * o.y + z * o.z

  operator fun times(o: Quat): Quat =
    Quat(
      w = w * o.w - x * o.x - y * o.y - z * o.z,
      x = w * o.x + x * o.w + y * o.z - z * o.y,
      y = w * o.y - x * o.z + y * o.w + z * o.x,
      z = w * o.z + x * o.y - y * o.x + z * o.w,
    )

  companion object {
    val IDENTITY = Quat(1f, 0f, 0f, 0f)

    fun fromRotationVector(values: FloatArray): Quat {
      if (values.size >= 4) {
        return Quat(values[3], values[0], values[1], values[2]).normalized()
      }
      if (values.size >= 3) {
        val x = values[0]
        val y = values[1]
        val z = values[2]
        val sq = x * x + y * y + z * z
        val w = if (sq < 1f) sqrt((1f - sq).toDouble()).toFloat() else 0f
        return Quat(w, x, y, z).normalized()
      }
      return IDENTITY
    }

    fun slerp(a: Quat, bRaw: Quat, tRaw: Float): Quat {
      val t = tRaw.coerceIn(0f, 1f)
      var bx = bRaw.x
      var by = bRaw.y
      var bz = bRaw.z
      var bw = bRaw.w
      var dot = a.w * bw + a.x * bx + a.y * by + a.z * bz
      if (dot < 0f) {
        dot = -dot
        bx = -bx
        by = -by
        bz = -bz
        bw = -bw
      }
      if (dot > 0.9995f) {
        return Quat(
            w = a.w + t * (bw - a.w),
            x = a.x + t * (bx - a.x),
            y = a.y + t * (by - a.y),
            z = a.z + t * (bz - a.z),
          )
          .normalized()
      }
      val theta0 = acos(dot.coerceIn(-1f, 1f).toDouble())
      val theta = theta0 * t
      val sinTheta = sin(theta)
      val sinTheta0 = sin(theta0)
      val s0 = (cos(theta) - dot * sinTheta / sinTheta0).toFloat()
      val s1 = (sinTheta / sinTheta0).toFloat()
      return Quat(
          w = s0 * a.w + s1 * bw,
          x = s0 * a.x + s1 * bx,
          y = s0 * a.y + s1 * by,
          z = s0 * a.z + s1 * bz,
        )
        .normalized()
    }

    fun integrateGyro(q: Quat, gx: Float, gy: Float, gz: Float, dt: Float): Quat {
      if (dt <= 0f) return q
      val omegaMag = sqrt((gx * gx + gy * gy + gz * gz).toDouble()).toFloat()
      if (omegaMag < 1e-6f) return q
      val halfAngle = 0.5f * omegaMag * dt
      val sinHalfOverMag = sin(halfAngle.toDouble()).toFloat() / omegaMag
      val dq =
        Quat(
          w = cos(halfAngle.toDouble()).toFloat(),
          x = gx * sinHalfOverMag,
          y = gy * sinHalfOverMag,
          z = gz * sinHalfOverMag,
        )
      return (q * dq).normalized()
    }
  }
}

/**
 * Speed-adaptive One-Euro filter operating directly on SO(3) unit quaternions using shortest-arc
 * SLERP interpolation. Suppresses micro-jitter when held steady while eliminating elastic lag on fast pans.
 */
class QuaternionOneEuroFilter(
  @Volatile var minCutoffHz: Float = 0.72f,
  @Volatile var beta: Float = 0.042f,
  @Volatile var dCutoffHz: Float = 1.0f,
) {
  private var qPrev: Quat = Quat.IDENTITY
  private var filteredSpeedRadPerSec: Float = 0f
  private var initialized = false

  fun updateParams(minCutoffHz: Float, beta: Float, dCutoffHz: Float) {
    this.minCutoffHz = minCutoffHz.coerceAtLeast(0.05f)
    this.beta = beta.coerceAtLeast(0f)
    this.dCutoffHz = dCutoffHz.coerceAtLeast(0.1f)
  }

  fun reset(q: Quat = Quat.IDENTITY) {
    qPrev = q.normalized()
    filteredSpeedRadPerSec = 0f
    initialized = false
  }

  fun filter(qRawInput: Quat, dtSec: Float): Quat {
    val qRaw = qRawInput.normalized()
    if (!initialized || dtSec <= 0f || dtSec > 0.25f) {
      qPrev = qRaw
      filteredSpeedRadPerSec = 0f
      initialized = true
      return qRaw
    }

    val dotAbs = abs(qPrev.dot(qRaw)).coerceIn(0f, 1f)
    val angleDiff = (2.0 * acos(dotAbs.toDouble())).toFloat()
    val rawSpeed = angleDiff / dtSec

    val alphaD = alpha(dtSec, dCutoffHz)
    filteredSpeedRadPerSec = alphaD * rawSpeed + (1f - alphaD) * filteredSpeedRadPerSec

    val cutoff = minCutoffHz + beta * abs(filteredSpeedRadPerSec)
    val a = alpha(dtSec, cutoff)
    val out = Quat.slerp(qPrev, qRaw, a)
    qPrev = out
    return out
  }

  private fun alpha(dt: Float, cutoffHz: Float): Float {
    val tau = 1f / (HorizonMath.TWO_PI * cutoffHz.coerceAtLeast(0.01f))
    return (dt / (dt + tau)).coerceIn(0f, 1f)
  }
}

object HorizonMath {

  const val TWO_PI = (2.0 * PI).toFloat()
  const val PI_F = PI.toFloat()

  fun extractRollAndPitchFromRotationMatrix(
    rotMatrix: FloatArray,
    displayRotationDegrees: Int,
  ): Pair<Float, Float> {
    val gx = rotMatrix[6]
    val gy = rotMatrix[7]
    val gz = rotMatrix[8].coerceIn(-1f, 1f)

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

  fun unwrapAngle(previousUnwrapped: Float, newWrapped: Float): Float {
    var delta = (newWrapped - previousUnwrapped) % TWO_PI
    if (delta > PI_F) delta -= TWO_PI
    if (delta < -PI_F) delta += TWO_PI
    return previousUnwrapped + delta
  }

  fun wrapToPi(angleRad: Float): Float {
    var a = angleRad % TWO_PI
    if (a > PI_F) a -= TWO_PI
    if (a < -PI_F) a += TWO_PI
    return a
  }

  fun softClampShift(rawShift: Float, maxAbs: Float): Float {
    if (maxAbs <= 0f) return 0f
    val normalized = rawShift / maxAbs
    return tanh(normalized.toDouble()).toFloat() * maxAbs
  }

  /**
   * Computes relative axis-angle rotation vector (rx, ry, rz) in body frame taking [qRef] -> [qRaw].
   */
  fun extractBodyAxisAngleDelta(qRef: Quat, qRaw: Quat): Triple<Float, Float, Float> {
    var delta = qRef.conjugate() * qRaw
    if (delta.w < 0f) {
      delta = Quat(-delta.w, -delta.x, -delta.y, -delta.z)
    }
    val sinHalf = sqrt((delta.x * delta.x + delta.y * delta.y + delta.z * delta.z).toDouble()).toFloat()
    if (sinHalf < 1e-6f) return Triple(0f, 0f, 0f)
    val totalAngle = (2.0 * atan2(sinHalf.toDouble(), delta.w.toDouble())).toFloat()
    val scale = totalAngle / sinHalf
    return Triple(delta.x * scale, delta.y * scale, delta.z * scale)
  }

  /**
   * Computes the exact angular stabilization budget (radians) that fits inside [eisMarginUv]
   * given the camera's horizontal FOV and aspect ratio.
   */
  fun maxEisAngleForMarginRad(
    horizontalFovDeg: Float,
    eisMarginUv: Float,
    outWidth: Float = 1080f,
    outHeight: Float = 1920f,
  ): Pair<Float, Float> {
    val margin = eisMarginUv.coerceIn(0f, 0.14f)
    if (margin <= 0f) return 0f to 0f
    val halfTan = tan(Math.toRadians((horizontalFovDeg.coerceIn(30f, 145f) / 2.0))).toFloat()
    val fu = 0.5f / halfTan
    val fv = fu * (outWidth / outHeight.coerceAtLeast(1f))
    val maxYawRad = atan((margin / fu).toDouble()).toFloat()
    val maxPitchRad = atan((margin / fv).toDouble()).toFloat()
    return maxPitchRad to maxYawRad
  }

  /**
   * Computes the minimum isotropic crop scale (>= 1.0) for Horizon Lock + EIS margin.
   * Under Dynamic Minimal Crop, upright 0° needs only ~1.12x (no excessive 2.4x zoom).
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

    val baseFit = max(tw / sw, th / sh)
    val fittedW = tw / baseFit
    val fittedH = th / baseFit

    val baseHorizonScale =
      when {
        mode == HorizonMode.OFF -> 1.0f
        cropStrategy == CropStrategy.CONSTANT_ACTION -> {
          if (mode == HorizonMode.LOCK_360) {
            val diagonal = sqrt(fittedW * fittedW + fittedH * fittedH)
            val minSourceEdge = minOf(sw, sh)
            (diagonal / minSourceEdge).coerceAtLeast(1.0f)
          } else {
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
   * Builds the exact 3x3 OpenGL column-major Homography matrix:
   *   H = K * (R_y(yawRad) * R_x(pitchRad)) * K^-1 * M_roll_crop_mirror
   * mapping upright normalized output UV [0..1]^2 -> distortion-corrected sensor UV [0..1]^2.
   */
  fun buildHomographyColumnMajor(
    outWidth: Float,
    outHeight: Float,
    horizontalFovDeg: Float,
    rollRad: Float,
    pitchRad: Float,
    yawRad: Float,
    cropScale: Float,
    mirror: Boolean,
  ): FloatArray {
    val rowMajor =
      buildHomographyRowMajor(
        outWidth = outWidth,
        outHeight = outHeight,
        horizontalFovDeg = horizontalFovDeg,
        rollRad = rollRad,
        pitchRad = pitchRad,
        yawRad = yawRad,
        cropScale = cropScale,
        mirror = mirror,
      )
    return toColumnMajor3x3(rowMajor)
  }

  fun buildHomographyRowMajor(
    outWidth: Float,
    outHeight: Float,
    horizontalFovDeg: Float,
    rollRad: Float,
    pitchRad: Float,
    yawRad: Float,
    cropScale: Float,
    mirror: Boolean,
  ): FloatArray {
    val w = outWidth.coerceAtLeast(1f)
    val h = outHeight.coerceAtLeast(1f)
    val halfTan = tan(Math.toRadians((horizontalFovDeg.coerceIn(30f, 145f) / 2.0))).toFloat()
    val fu = 0.5f / halfTan
    val fv = fu * (w / h)

    // K mapping normalized rays [x, y, 1] -> UV [0..1]
    val kMat =
      floatArrayOf(
        fu, 0f, 0.5f,
        0f, fv, 0.5f,
        0f, 0f, 1f,
      )
    // K^-1 mapping UV [0..1] -> normalized rays
    val invK =
      floatArrayOf(
        1f / fu, 0f, -0.5f / fu,
        0f, 1f / fv, -0.5f / fv,
        0f, 0f, 1f,
      )

    // 3D rotation R_eis = R_y(yawRad) * R_x(pitchRad)
    val cx = cos(pitchRad.toDouble()).toFloat()
    val sx = sin(pitchRad.toDouble()).toFloat()
    val cy = cos(yawRad.toDouble()).toFloat()
    val sy = sin(yawRad.toDouble()).toFloat()

    val rxMat =
      floatArrayOf(
        1f, 0f, 0f,
        0f, cx, -sx,
        0f, sx, cx,
      )
    val ryMat =
      floatArrayOf(
        cy, 0f, sy,
        0f, 1f, 0f,
        -sy, 0f, cy,
      )
    val rEis = mul3x3(ryMat, rxMat)
    val hEis = mul3x3(kMat, mul3x3(rEis, invK))

    // Affine roll + dynamic crop + mirror matrix mapping output UV -> centered sensor UV
    val sInv = 1f / cropScale.coerceAtLeast(1f)
    val mSign = if (mirror) -1f else 1f
    val cr = cos(rollRad.toDouble()).toFloat()
    val sr = sin(rollRad.toDouble()).toFloat()

    val a00 = (cr * mSign * sInv)
    val a01 = (-sr * (h / w) * sInv)
    val a02 = 0.5f - 0.5f * a00 - 0.5f * a01

    val a10 = (sr * (w / h) * mSign * sInv)
    val a11 = (cr * sInv)
    val a12 = 0.5f - 0.5f * a10 - 0.5f * a11

    val mRoll =
      floatArrayOf(
        a00, a01, a02,
        a10, a11, a12,
        0f, 0f, 1f,
      )

    return mul3x3(hEis, mRoll)
  }

  /**
   * Projects a normalized UV point [0..1]^2 through a 3x3 row-major homography matrix.
   */
  fun projectUv(rowMajor3x3: FloatArray, u: Float, v: Float): Pair<Float, Float> {
    val tx = rowMajor3x3[0] * u + rowMajor3x3[1] * v + rowMajor3x3[2]
    val ty = rowMajor3x3[3] * u + rowMajor3x3[4] * v + rowMajor3x3[5]
    val tz = (rowMajor3x3[6] * u + rowMajor3x3[7] * v + rowMajor3x3[8]).coerceAtLeast(1e-4f)
    return (tx / tz) to (ty / tz)
  }

  /**
   * Computes minimum extra crop scale correction (near 1.0) so that perspective-warped homography
   * corners never leave [0.002, 0.998]^2 under steep 3D pitch/yaw combined with roll.
   */
  fun computeHomographySafeCropScale(
    outWidth: Float,
    outHeight: Float,
    horizontalFovDeg: Float,
    rollRad: Float,
    pitchRad: Float,
    yawRad: Float,
    initialCropScale: Float,
    mirror: Boolean,
  ): Float {
    var scale = initialCropScale.coerceAtLeast(1f)
    repeat(2) {
      val h =
        buildHomographyRowMajor(
          outWidth,
          outHeight,
          horizontalFovDeg,
          rollRad,
          pitchRad,
          yawRad,
          scale,
          mirror,
        )
      var maxDev = 0f
      val corners = arrayOf(0f to 0f, 1f to 0f, 0f to 1f, 1f to 1f)
      for ((u, v) in corners) {
        val (pu, pv) = projectUv(h, u, v)
        maxDev = max(maxDev, max(abs(pu - 0.5f), abs(pv - 0.5f)))
      }
      if (maxDev <= 0.498f) return scale
      scale *= (maxDev / 0.496f)
    }
    return scale.coerceAtMost(3.2f)
  }

  fun mul3x3(a: FloatArray, b: FloatArray): FloatArray {
    val r = FloatArray(9)
    for (row in 0 until 3) {
      for (col in 0 until 3) {
        r[row * 3 + col] =
          a[row * 3 + 0] * b[0 * 3 + col] +
            a[row * 3 + 1] * b[1 * 3 + col] +
            a[row * 3 + 2] * b[2 * 3 + col]
      }
    }
    return r
  }

  fun toColumnMajor3x3(rowMajor: FloatArray): FloatArray =
    floatArrayOf(
      rowMajor[0], rowMajor[3], rowMajor[6],
      rowMajor[1], rowMajor[4], rowMajor[7],
      rowMajor[2], rowMajor[5], rowMajor[8],
    )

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
