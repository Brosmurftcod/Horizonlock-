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
 * 500Hz Direct Hardware IMU Fusion Engine:
 * - Writes EVERY 500Hz Gyroscope tick directly into the 256-slot circular timestamp buffer for
 *   2ms sub-frame resolution (~4x lower spin lag than RotationVector-only logging).
 * - Uses velocity-adaptive Horizon Roll tracking (instant 1:1 lock during rapid wrist spins, smooth
 *   damping when still).
 * - Cascades Quaternion One-Euro Virtual Gimbal SLERP into a 2nd-order Butterworth Biquad LPF
 *   (-12 dB/oct attenuation) for rock-steady pitch/yaw EIS.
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

  private val bufferSize = 256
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
  private var lastRollUpdateNs = 0L
  private var lastEisFilterNs = 0L

  // SO(3) 3D orientation + One-Euro + 2nd-Order Biquad EIS state
  private var rawQuat: Quat = Quat.IDENTITY
  private var virtualQuat: Quat = Quat.IDENTITY
  private val oneEuroFilter = QuaternionOneEuroFilter()
  private val pitchBiquad = BiquadLowPassFilter()
  private val yawBiquad = BiquadLowPassFilter()
  private var latestEisPitchRad = 0f
  private var latestEisYawRad = 0f

  @Volatile private var displayRotationDegrees: Int = 0
  @Volatile private var horizonMode: HorizonMode = HorizonMode.LOCK_360
  @Volatile private var smoothingPreset: SmoothingPreset = SmoothingPreset.ACTION_FAST
  @Volatile private var gyroLeadNs: Long = 18_000_000L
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

  private var isRecordingSessionLog = false
  private var sessionStartNs = 0L
  private val sessionImuLog = mutableListOf<RecordingImuSample>()

  fun startSessionRecordingLog() {
    synchronized(lock) {
      sessionImuLog.clear()
      sessionStartNs = 0L
      isRecordingSessionLog = true
    }
  }

  fun stopSessionRecordingLog(): List<RecordingImuSample> {
    synchronized(lock) {
      isRecordingSessionLog = false
      return sessionImuLog.toList().also { sessionImuLog.clear() }
    }
  }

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

    val cutoffBoost = if (mirrorCenterLockActive) 1.15f else 1.0f
    oneEuroFilter.updateParams(
      minCutoffHz = eisStrength.minCutoffHz * cutoffBoost,
      beta = eisStrength.beta,
      dCutoffHz = eisStrength.dCutoffHz,
    )
    pitchBiquad.setCutoffHz(eisStrength.biquadCutoffHz * cutoffBoost)
    yawBiquad.setCutoffHz(eisStrength.biquadCutoffHz * cutoffBoost)

    if (!smartEisEnabled) {
      synchronized(lock) {
        latestEisPitchRad = 0f
        latestEisYawRad = 0f
        oneEuroFilter.reset(rawQuat)
        pitchBiquad.reset(0f)
        yawBiquad.reset(0f)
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
        val gx = if (abs(event.values[0]) > 0.0025f) event.values[0] else 0f
        val gy = if (abs(event.values[1]) > 0.0025f) event.values[1] else 0f
        val gz = if (abs(event.values[2]) > 0.0025f) event.values[2] else 0f
        val opticalGyroZ = -gz

        synchronized(lock) {
          if (lastGyroTimestampNs != 0L) {
            val dt = ((nowNs - lastGyroTimestampNs).coerceIn(100_000L, 40_000_000L)) * 1e-9f
            if (hasInitializedRoll) {
              unwrappedRollRad += opticalGyroZ * dt
              updateVelocityAdaptiveRollLocked(nowNs, dt, abs(opticalGyroZ))
            } else if (!hasRotationVector) {
              hasInitializedRoll = true
              unwrappedRollRad = 0f
              smoothedRollRad = 0f
              lastRollUpdateNs = nowNs
            }
            if (hasInitializedQuat) {
              rawQuat = Quat.integrateGyro(rawQuat, gx, gy, gz, dt)
              updateVirtualGimbalAndBiquadEisLocked(nowNs)
            } else if (!hasRotationVector) {
              hasInitializedQuat = true
              rawQuat = Quat.IDENTITY
              virtualQuat = Quat.IDENTITY
              lastEisFilterNs = nowNs
            }
          }
          latestGyroZ = opticalGyroZ
          lastGyroTimestampNs = nowNs

          // Always push 500Hz gyro tick into ring buffer for ultra-low spin latency
          if (hasInitializedRoll) {
            recordSampleLocked(
              nowNs,
              smoothedRollRad,
              opticalGyroZ,
              latestPitchDeg,
              latestEisPitchRad,
              latestEisYawRad,
            )
          }
          if (isRecordingSessionLog) {
            if (sessionStartNs == 0L) sessionStartNs = nowNs
            if (sessionImuLog.size < 45_000) {
              sessionImuLog.add(
                RecordingImuSample(
                  elapsedNs = nowNs - sessionStartNs,
                  unwrappedRollRad = unwrappedRollRad,
                  gyroX = gx,
                  gyroY = gy,
                  gyroZ = gz,
                )
              )
            }
          }
        }
        trackSampleRateAndTelemetry(nowNs)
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

        synchronized(lock) {
          if (!hasInitializedRoll) {
            hasInitializedRoll = true
            unwrappedRollRad = wrappedRoll
            smoothedRollRad = wrappedRoll
            lastRollUpdateNs = nowNs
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
            pitchBiquad.reset(0f)
            yawBiquad.reset(0f)
            lastEisFilterNs = nowNs
          } else {
            rawQuat = Quat.slerp(rawQuat, rvQuat, 0.28f)
          }

          val dtRoll =
            if (lastRollUpdateNs == 0L) 0.005f
            else ((nowNs - lastRollUpdateNs).coerceIn(100_000L, 40_000_000L)) * 1e-9f
          updateVelocityAdaptiveRollLocked(nowNs, dtRoll, abs(latestGyroZ))
          updateVirtualGimbalAndBiquadEisLocked(nowNs)
          latestPitchDeg = pitchDeg

          recordSampleLocked(
            nowNs,
            smoothedRollRad,
            latestGyroZ,
            pitchDeg,
            latestEisPitchRad,
            latestEisYawRad,
          )
        }
        trackSampleRateAndTelemetry(nowNs)
      }
    }
  }

  /**
   * Velocity-adaptive roll tracking: ramps followAlpha smoothly up toward 1.0 during whip-fast
   * left/right wrist spins (> 0.65 rad/s) so horizon lock catches instantaneously without lag.
   */
  private fun updateVelocityAdaptiveRollLocked(nowNs: Long, dtSec: Float, spinSpeedRadPerSec: Float) {
    lastRollUpdateNs = nowNs
    val preset = smoothingPreset
    val diff = unwrappedRollRad - smoothedRollRad
    val maxStep = preset.maxCorrectionRadPerSec * dtSec
    val clampedDiff =
      if (abs(diff) > maxStep && preset == SmoothingPreset.CINEMA_SMOOTH) {
        sign(diff) * maxStep
      } else {
        diff
      }
    val fastSpinBoost = ((spinSpeedRadPerSec - 0.55f) / 1.4f).coerceIn(0f, 1f)
    val effectiveAlpha =
      (preset.followAlpha + fastSpinBoost * (1f - preset.followAlpha)).coerceIn(0.25f, 1f)
    smoothedRollRad += effectiveAlpha * clampedDiff
  }

  private fun updateVirtualGimbalAndBiquadEisLocked(nowNs: Long) {
    if (!smartEisEnabled) {
      latestEisPitchRad = 0f
      latestEisYawRad = 0f
      lastEisFilterNs = nowNs
      return
    }
    val dt =
      if (lastEisFilterNs == 0L) 0.002f
      else ((nowNs - lastEisFilterNs).coerceIn(100_000L, 40_000_000L)) * 1e-9f
    lastEisFilterNs = nowNs

    virtualQuat = oneEuroFilter.filter(rawQuat, dt)
    val (rx, ry, _) = HorizonMath.extractBodyAxisAngleDelta(virtualQuat, rawQuat)

    // Cascade into 2nd-order Butterworth Biquad LPF (-12 dB/oct micro-jitter & step shock filter)
    val smoothRx = pitchBiquad.filter(rx, dt)
    val smoothRy = yawBiquad.filter(ry, dt)

    val (maxPitchRad, maxYawRad) =
      HorizonMath.maxEisAngleForMarginRad(
        horizontalFovDeg = activeHorizontalFovDeg,
        eisMarginUv = eisStrength.cropMarginUv,
      )
    latestEisPitchRad = HorizonMath.softClampShift(smoothRx, maxPitchRad)
    latestEisYawRad = HorizonMath.softClampShift(smoothRy, maxYawRad)
  }

  private fun trackSampleRateAndTelemetry(nowNs: Long) {
    val count = sampleRateCounter.incrementAndGet()
    val elapsedNs = SystemClock.elapsedRealtimeNanos() - rateWindowStartNs
    if (elapsedNs < 50_000_000L && latestTelemetry.get().sensorRateHz > 0) return

    if (elapsedNs >= 500_000_000L) {
      measuredHz = ((count * 1_000_000_000.0) / elapsedNs).toInt().coerceAtLeast(1)
      sampleRateCounter.set(0)
      rateWindowStartNs = SystemClock.elapsedRealtimeNanos()
    }

    val rawRollSnapshot: Float
    val smoothedRollSnapshot: Float
    val pitchSnapshot: Float
    val gyroZSnapshot: Float
    val eisPitchSnapshot: Float
    val eisYawSnapshot: Float
    synchronized(lock) {
      rawRollSnapshot = unwrappedRollRad
      smoothedRollSnapshot = smoothedRollRad
      pitchSnapshot = latestPitchDeg
      gyroZSnapshot = latestGyroZ
      eisPitchSnapshot = latestEisPitchRad
      eisYawSnapshot = latestEisYawRad
    }

    val rawDeg = Math.toDegrees(HorizonMath.wrapToPi(rawRollSnapshot).toDouble()).toFloat()
    val appliedDeg =
      Math.toDegrees(
          HorizonMath.wrapToPi(
              HorizonMath.applyHorizonModeLimit(smoothedRollSnapshot, horizonMode)
            )
            .toDouble()
        )
        .toFloat()

    val (maxPitchBudget, maxYawBudget) =
      HorizonMath.maxEisAngleForMarginRad(
        horizontalFovDeg = activeHorizontalFovDeg,
        eisMarginUv = eisStrength.cropMarginUv,
      )
    val pitchFrac = if (maxPitchBudget > 1e-4f) abs(eisPitchSnapshot) / maxPitchBudget else 0f
    val yawFrac = if (maxYawBudget > 1e-4f) abs(eisYawSnapshot) / maxYawBudget else 0f
    val eisLoad =
      if (smartEisEnabled) {
        (hypot(pitchFrac.toDouble(), yawFrac.toDouble()) * 100.0).toInt().coerceIn(0, 100)
      } else {
        0
      }
    val spinDegPerSec = Math.toDegrees(gyroZSnapshot.toDouble()).toFloat()
    val centered = abs(pitchSnapshot) <= 14f && eisLoad <= 45

    latestTelemetry.set(
      SensorTelemetry(
        rawRollDeg = rawDeg,
        appliedRollDeg = appliedDeg,
        pitchDeg = pitchSnapshot,
        angularVelocityDegPerSec = spinDegPerSec,
        cropScale = latestTelemetry.get().cropScale,
        eisPitchDeg = Math.toDegrees(eisPitchSnapshot.toDouble()).toFloat(),
        eisYawDeg = Math.toDegrees(eisYawSnapshot.toDouble()).toFloat(),
        eisShiftXUv = -(eisYawSnapshot / maxYawBudget.coerceAtLeast(0.01f)) * eisStrength.cropMarginUv,
        eisShiftYUv = -(eisPitchSnapshot / maxPitchBudget.coerceAtLeast(0.01f)) * eisStrength.cropMarginUv,
        eisLoadPercent = eisLoad,
        isCenterAligned = centered,
        sensorRateHz = measuredHz,
        hasGyroscope = hasGyroscope,
        hasRotationVector = hasRotationVector,
      )
    )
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
