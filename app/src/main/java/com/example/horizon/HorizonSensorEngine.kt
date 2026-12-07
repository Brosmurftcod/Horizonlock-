package com.example.horizon

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sign

/**
 * High-frequency hardware IMU fusion engine (Game Rotation Vector + Uncalibrated/Calibrated Gyroscope)
 * running on a dedicated high-priority HandlerThread at SENSOR_DELAY_FASTEST (up to 400-500Hz).
 *
 * Dual-domain stabilization architecture:
 * 1) Roll Lock: Preserves exact unwrapped 360-degree Horizon Lock with zero jump across +/-180 deg.
 * 2) Smart 3D EIS: Maintains a fused SO(3) orientation quaternion q_raw smoothed via a speed-adaptive
 *    Quaternion One-Euro SLERP filter into virtual gimbal q_virtual, outputting calibrated pitch/yaw
 *    angular delta (radians) synced per lens FOV for 3x3 GPU rotational homography (K * R * K^-1).
 */
class HorizonSensorEngine(context: Context) : SensorEventListener {

  data class Sample(
    val timestampNs: Long,
    val unwrappedRollRad: Float,
    val gyroZRadPerSec: Float,
    val pitchDeg: Float,
    val eisPitchRad: Float,
    val eisYawRad: Float,
  )

  data class CompensationFrame(
    val rollRad: Float,
    val eisPitchRad: Float,
    val eisYawRad: Float,
    val maxEisMarginUv: Float,
  )

  private val sensorManager =
    context.getSystemService(Context.SENSOR_SERVICE) as SensorManager

  private val rotationSensor: Sensor? =
    sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
      ?: sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)

  private val gyroSensor: Sensor? =
    sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE_UNCALIBRATED)
      ?: sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)

  val hasGyroscope: Boolean = gyroSensor != null
  val hasRotationVector: Boolean = rotationSensor != null

  private var sensorThread: HandlerThread? = null
  private var sensorHandler: Handler? = null

  private val rotationMatrix = FloatArray(9)
  private val lock = Any()

  private val bufferSize = 128
  private val ringBuffer = Array<Sample?>(bufferSize) { null }
  private var writeIndex = 0
  private var sampleCount = 0

  private var hasInitializedRoll = false
  private var hasInitializedQuat = false
  private var unwrappedRollRad = 0f
  private var smoothedRollRad = 0f
  private var latestPitchDeg = 0f
  private var latestGyroZ = 0f
  private var lastGyroTimestampNs = 0L
  private var lastUpdateNs = 0L
  private var lastEisFilterNs = 0L

  // SO(3) 3D orientation + One-Euro virtual gimbal state
  private var rawQuat: Quat = Quat.IDENTITY
  private var virtualQuat: Quat = Quat.IDENTITY
  private val oneEuroFilter = QuaternionOneEuroFilter()
  private var latestEisPitchRad = 0f
  private var latestEisYawRad = 0f

  @Volatile private var displayRotationDegrees: Int = 0
  @Volatile private var horizonMode: HorizonMode = HorizonMode.LOCK_360
  @Volatile private var smoothingPreset: SmoothingPreset = SmoothingPreset.ACTION_FAST
  @Volatile private var gyroLeadNs: Long = 12_000_000L
  @Volatile private var smartEisEnabled: Boolean = true
  @Volatile private var eisStrength: EisStrength = EisStrength.BALANCED
  @Volatile private var activeHorizontalFovDeg: Float = 105f
  @Volatile private var mirrorCenterLockActive: Boolean = false

  private val sampleRateCounter = AtomicInteger(0)
  private var rateWindowStartNs = 0L
  @Volatile private var measuredHz: Int = 0

  private val latestTelemetry =
    AtomicReference(
      SensorTelemetry(
        hasGyroscope = hasGyroscope,
        hasRotationVector = hasRotationVector,
      )
    )

  fun updateConfig(
    displayRotationDeg: Int,
    mode: HorizonMode,
    smoothing: SmoothingPreset,
    gyroLeadMs: Float,
    smartEisEnabled: Boolean = true,
    eisStrength: EisStrength = EisStrength.BALANCED,
    activeHorizontalFovDeg: Float = 105f,
    mirrorCenterLockActive: Boolean = false,
  ) {
    this.displayRotationDegrees = displayRotationDeg
    this.horizonMode = mode
    this.smoothingPreset = smoothing
    this.gyroLeadNs = (gyroLeadMs.coerceIn(0f, 35f) * 1_000_000f).toLong()
    this.smartEisEnabled = smartEisEnabled
    this.eisStrength = eisStrength
    this.activeHorizontalFovDeg = activeHorizontalFovDeg.coerceIn(30f, 145f)
    this.mirrorCenterLockActive = mirrorCenterLockActive

    // Update adaptive One-Euro cutoff; mirror center-lock tightens responsiveness slightly
    val cutoffBoost = if (mirrorCenterLockActive) 1.15f else 1.0f
    oneEuroFilter.updateParams(
      minCutoffHz = eisStrength.minCutoffHz * cutoffBoost,
      beta = eisStrength.beta,
      dCutoffHz = eisStrength.dCutoffHz,
    )

    if (!smartEisEnabled) {
      synchronized(lock) {
        latestEisPitchRad = 0f
        latestEisYawRad = 0f
        oneEuroFilter.reset(rawQuat)
      }
    }
  }

  fun start() {
    if (sensorThread != null) return
    val thread =
      HandlerThread("HorizonIMUThread", android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY).apply {
        start()
      }
    sensorThread = thread
    val handler = Handler(thread.looper)
    sensorHandler = handler
    rateWindowStartNs = SystemClock.elapsedRealtimeNanos()

    rotationSensor?.let { registerSensorSafely(it, handler) }
    gyroSensor?.let { registerSensorSafely(it, handler) }
  }

  private fun registerSensorSafely(sensor: Sensor, handler: Handler) {
    try {
      sensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_FASTEST, handler)
    } catch (_: SecurityException) {
      runCatching {
        sensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME, handler)
      }
    } catch (_: Exception) {
      // Ignore unsupported sensor registration on stripped devices/emulators
    }
  }

  fun stop() {
    sensorManager.unregisterListener(this)
    sensorThread?.quitSafely()
    sensorThread = null
    sensorHandler = null
  }

  fun getTelemetry(): SensorTelemetry = latestTelemetry.get()

  /**
   * Returns frame-synced Horizon Roll (with ISP latency lead) + One-Euro smoothed 3D Pitch/Yaw
   * EIS deltas (without noisy positive lead extrapolation) interpolated at [frameTimestampNs].
   */
  fun queryCompensatedFrame(frameTimestampNs: Long): CompensationFrame {
    val mode = horizonMode
    val eisEnabled = smartEisEnabled
    val strength = eisStrength
    val maxMargin = if (eisEnabled) strength.cropMarginUv else 0f

    if (mode == HorizonMode.OFF && !eisEnabled) {
      return CompensationFrame(0f, 0f, 0f, 0f)
    }

    val rollTargetTs = frameTimestampNs + gyroLeadNs
    var rollRaw = 0f
    var pitchOut = 0f
    var yawOut = 0f

    synchronized(lock) {
      rollRaw = queryInterpolatedRollLocked(rollTargetTs)
      if (eisEnabled) {
        val (p, y) = queryInterpolatedPitchYawLocked(frameTimestampNs)
        pitchOut = p
        yawOut = y
      }
    }

    val appliedRoll = HorizonMath.applyHorizonModeLimit(rollRaw, mode)
    return if (eisEnabled) {
      CompensationFrame(
        rollRad = appliedRoll,
        eisPitchRad = pitchOut,
        eisYawRad = yawOut,
        maxEisMarginUv = maxMargin,
      )
    } else {
      CompensationFrame(
        rollRad = appliedRoll,
        eisPitchRad = 0f,
        eisYawRad = 0f,
        maxEisMarginUv = 0f,
      )
    }
  }

  private fun queryInterpolatedRollLocked(targetTs: Long): Float {
    if (sampleCount == 0) return 0f
    if (sampleCount == 1) {
      val s = ringBuffer[(writeIndex - 1 + bufferSize) % bufferSize]!!
      val dt = ((targetTs - s.timestampNs).coerceIn(-35_000_000L, 35_000_000L)) * 1e-9f
      return s.unwrappedRollRad + s.gyroZRadPerSec * dt
    }
    var newer: Sample? = null
    var older: Sample? = null
    for (i in 0 until sampleCount) {
      val idx = (writeIndex - 1 - i + bufferSize) % bufferSize
      val s = ringBuffer[idx] ?: break
      if (s.timestampNs >= targetTs) {
        newer = s
      } else {
        older = s
        break
      }
    }
    return when {
      older != null && newer != null && newer.timestampNs > older.timestampNs -> {
        val t =
          ((targetTs - older.timestampNs).toDouble() /
              (newer.timestampNs - older.timestampNs).toDouble())
            .toFloat()
            .coerceIn(0f, 1f)
        older.unwrappedRollRad + t * (newer.unwrappedRollRad - older.unwrappedRollRad)
      }
      older != null -> {
        val dt = ((targetTs - older.timestampNs).coerceIn(-30_000_000L, 30_000_000L)) * 1e-9f
        older.unwrappedRollRad + older.gyroZRadPerSec * dt
      }
      newer != null -> newer.unwrappedRollRad
      else -> unwrappedRollRad
    }
  }

  private fun queryInterpolatedPitchYawLocked(targetTs: Long): Pair<Float, Float> {
    if (sampleCount == 0) return 0f to 0f
    if (sampleCount == 1) {
      val s = ringBuffer[(writeIndex - 1 + bufferSize) % bufferSize]!!
      return s.eisPitchRad to s.eisYawRad
    }
    var newer: Sample? = null
    var older: Sample? = null
    for (i in 0 until sampleCount) {
      val idx = (writeIndex - 1 - i + bufferSize) % bufferSize
      val s = ringBuffer[idx] ?: break
      if (s.timestampNs >= targetTs) {
        newer = s
      } else {
        older = s
        break
      }
    }
    return when {
      older != null && newer != null && newer.timestampNs > older.timestampNs -> {
        val t =
          ((targetTs - older.timestampNs).toDouble() /
              (newer.timestampNs - older.timestampNs).toDouble())
            .toFloat()
            .coerceIn(0f, 1f)
        val p = older.eisPitchRad + t * (newer.eisPitchRad - older.eisPitchRad)
        val y = older.eisYawRad + t * (newer.eisYawRad - older.eisYawRad)
        p to y
      }
      older != null -> older.eisPitchRad to older.eisYawRad
      newer != null -> newer.eisPitchRad to newer.eisYawRad
      else -> latestEisPitchRad to latestEisYawRad
    }
  }

  fun queryCompensatedRollRad(frameTimestampNs: Long): Float =
    queryCompensatedFrame(frameTimestampNs).rollRad

  override fun onSensorChanged(event: SensorEvent) {
    val nowNs = event.timestamp
    when (event.sensor.type) {
      Sensor.TYPE_GYROSCOPE_UNCALIBRATED,
      Sensor.TYPE_GYROSCOPE -> {
        val gx = if (abs(event.values[0]) > 0.003f) event.values[0] else 0f
        val gy = if (abs(event.values[1]) > 0.003f) event.values[1] else 0f
        val gz = if (abs(event.values[2]) > 0.003f) event.values[2] else 0f
        val opticalGyroZ = -gz

        synchronized(lock) {
          if (lastGyroTimestampNs != 0L) {
            val dt = ((nowNs - lastGyroTimestampNs).coerceIn(0L, 40_000_000L)) * 1e-9f
            if (hasInitializedRoll) {
              unwrappedRollRad += opticalGyroZ * dt
            }
            if (hasInitializedQuat) {
              rawQuat = Quat.integrateGyro(rawQuat, gx, gy, gz, dt)
              updateVirtualGimbalAndEisLocked(nowNs)
            } else if (!hasRotationVector) {
              hasInitializedQuat = true
              rawQuat = Quat.IDENTITY
              virtualQuat = Quat.IDENTITY
              lastEisFilterNs = nowNs
            }
          }
          latestGyroZ = opticalGyroZ
          lastGyroTimestampNs = nowNs

          if (!hasRotationVector) {
            if (!hasInitializedRoll) {
              hasInitializedRoll = true
              unwrappedRollRad = 0f
              smoothedRollRad = 0f
            }
            recordSampleLocked(
              nowNs,
              unwrappedRollRad,
              opticalGyroZ,
              0f,
              latestEisPitchRad,
              latestEisYawRad,
            )
          }
        }
      }
      Sensor.TYPE_GAME_ROTATION_VECTOR,
      Sensor.TYPE_ROTATION_VECTOR -> {
        SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
        val (wrappedRoll, pitchDeg) =
          HorizonMath.extractRollAndPitchFromRotationMatrix(
            rotationMatrix,
            displayRotationDegrees,
          )
        val planarMag = hypot(rotationMatrix[6].toDouble(), rotationMatrix[7].toDouble()).toFloat()
        val rvQuat = Quat.fromRotationVector(event.values)

        val pitchRadSnapshot: Float
        val yawRadSnapshot: Float
        synchronized(lock) {
          if (!hasInitializedRoll) {
            hasInitializedRoll = true
            unwrappedRollRad = wrappedRoll
            smoothedRollRad = wrappedRoll
          } else {
            val unwrappedTarget = HorizonMath.unwrapAngle(unwrappedRollRad, wrappedRoll)
            val gravityTrust = ((planarMag - 0.08f) / 0.25f).coerceIn(0.02f, 1.0f)
            unwrappedRollRad += gravityTrust * (unwrappedTarget - unwrappedRollRad)
          }

          if (!hasInitializedQuat) {
            hasInitializedQuat = true
            rawQuat = rvQuat
            virtualQuat = rvQuat
            oneEuroFilter.reset(rvQuat)
            lastEisFilterNs = nowNs
          } else {
            // Complementary drift lock: trust high-rate gyro for short intervals while anchoring cleanly to RotationVector
            rawQuat = Quat.slerp(rawQuat, rvQuat, 0.35f)
          }
          updateVirtualGimbalAndEisLocked(nowNs)

          val dtSec =
            if (lastUpdateNs == 0L) 0.005f
            else ((nowNs - lastUpdateNs).coerceIn(100_000L, 50_000_000L)) * 1e-9f
          lastUpdateNs = nowNs

          val preset = smoothingPreset
          val diff = unwrappedRollRad - smoothedRollRad
          val maxStep = preset.maxCorrectionRadPerSec * dtSec
          val clampedDiff =
            if (abs(diff) > maxStep && preset == SmoothingPreset.CINEMA_SMOOTH) {
              sign(diff) * maxStep
            } else {
              diff
            }
          smoothedRollRad += preset.followAlpha * clampedDiff
          latestPitchDeg = pitchDeg

          pitchRadSnapshot = latestEisPitchRad
          yawRadSnapshot = latestEisYawRad
          recordSampleLocked(
            nowNs,
            smoothedRollRad,
            latestGyroZ,
            pitchDeg,
            pitchRadSnapshot,
            yawRadSnapshot,
          )
        }

        // Measure effective IMU Hz rate
        val count = sampleRateCounter.incrementAndGet()
        val elapsedNs = SystemClock.elapsedRealtimeNanos() - rateWindowStartNs
        if (elapsedNs >= 500_000_000L) {
          measuredHz = ((count * 1_000_000_000.0) / elapsedNs).toInt().coerceAtLeast(1)
          sampleRateCounter.set(0)
          rateWindowStartNs = SystemClock.elapsedRealtimeNanos()
        }

        val rawDeg = Math.toDegrees(HorizonMath.wrapToPi(unwrappedRollRad).toDouble()).toFloat()
        val appliedDeg =
          Math.toDegrees(
              HorizonMath.wrapToPi(
                  HorizonMath.applyHorizonModeLimit(smoothedRollRad, horizonMode)
                )
                .toDouble()
            )
            .toFloat()

        val (maxPitchBudget, maxYawBudget) =
          HorizonMath.maxEisAngleForMarginRad(
            horizontalFovDeg = activeHorizontalFovDeg,
            eisMarginUv = eisStrength.cropMarginUv,
          )
        val pitchFrac =
          if (maxPitchBudget > 1e-4f) abs(pitchRadSnapshot) / maxPitchBudget else 0f
        val yawFrac = if (maxYawBudget > 1e-4f) abs(yawRadSnapshot) / maxYawBudget else 0f
        val eisLoad =
          if (smartEisEnabled) {
            (hypot(pitchFrac.toDouble(), yawFrac.toDouble()) * 100.0).toInt().coerceIn(0, 100)
          } else {
            0
          }
        val spinDegPerSec = Math.toDegrees(latestGyroZ.toDouble()).toFloat()
        val centered = abs(pitchDeg) <= 14f && eisLoad <= 45

        latestTelemetry.set(
          SensorTelemetry(
            rawRollDeg = rawDeg,
            appliedRollDeg = appliedDeg,
            pitchDeg = pitchDeg,
            angularVelocityDegPerSec = spinDegPerSec,
            cropScale = latestTelemetry.get().cropScale,
            eisPitchDeg = Math.toDegrees(pitchRadSnapshot.toDouble()).toFloat(),
            eisYawDeg = Math.toDegrees(yawRadSnapshot.toDouble()).toFloat(),
            eisShiftXUv = -(yawRadSnapshot / maxYawBudget.coerceAtLeast(0.01f)) * eisStrength.cropMarginUv,
            eisShiftYUv = -(pitchRadSnapshot / maxPitchBudget.coerceAtLeast(0.01f)) * eisStrength.cropMarginUv,
            eisLoadPercent = eisLoad,
            isCenterAligned = centered,
            sensorRateHz = measuredHz,
            hasGyroscope = hasGyroscope,
            hasRotationVector = hasRotationVector,
          )
        )
      }
    }
  }

  private fun updateVirtualGimbalAndEisLocked(nowNs: Long) {
    if (!smartEisEnabled) {
      latestEisPitchRad = 0f
      latestEisYawRad = 0f
      lastEisFilterNs = nowNs
      return
    }
    val dt =
      if (lastEisFilterNs == 0L) 0.0025f
      else ((nowNs - lastEisFilterNs).coerceIn(100_000L, 40_000_000L)) * 1e-9f
    lastEisFilterNs = nowNs

    virtualQuat = oneEuroFilter.filter(rawQuat, dt)
    val (rx, ry, _) = HorizonMath.extractBodyAxisAngleDelta(virtualQuat, rawQuat)

    val (maxPitchRad, maxYawRad) =
      HorizonMath.maxEisAngleForMarginRad(
        horizontalFovDeg = activeHorizontalFovDeg,
        eisMarginUv = eisStrength.cropMarginUv,
      )
    latestEisPitchRad = HorizonMath.softClampShift(rx, maxPitchRad)
    latestEisYawRad = HorizonMath.softClampShift(ry, maxYawRad)
  }

  private fun recordSampleLocked(
    timestampNs: Long,
    rollRad: Float,
    gyroZ: Float,
    pitchDeg: Float,
    eisPitchRad: Float,
    eisYawRad: Float,
  ) {
    ringBuffer[writeIndex] =
      Sample(timestampNs, rollRad, gyroZ, pitchDeg, eisPitchRad, eisYawRad)
    writeIndex = (writeIndex + 1) % bufferSize
    if (sampleCount < bufferSize) sampleCount++
  }

  fun updateLatestCropScale(scale: Float) {
    val cur = latestTelemetry.get()
    if (abs(cur.cropScale - scale) > 0.005f) {
      latestTelemetry.set(cur.copy(cropScale = scale))
    }
  }

  override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
