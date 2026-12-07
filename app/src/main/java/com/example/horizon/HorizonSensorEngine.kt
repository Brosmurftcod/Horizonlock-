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
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.sign

/**
 * High-frequency hardware IMU fusion engine (Game Rotation Vector + Uncalibrated/Calibrated Gyroscope)
 * running on a dedicated high-priority HandlerThread at SENSOR_DELAY_FASTEST (up to 400-500Hz on
 * Snapdragon 8 Gen 3 / Xiaomi 14).
 *
 * Computes BOTH:
 * 1) Frame-synced 360-degree Roll compensation with latency lead prediction.
 * 2) Smart 3-Axis Pitch/Yaw EIS translation offsets using a motion-adaptive high-pass washout
 *    integrator plus Mirror Center-Lock recentering damping.
 */
class HorizonSensorEngine(context: Context) : SensorEventListener {

  data class Sample(
    val timestampNs: Long,
    val unwrappedRollRad: Float,
    val gyroZRadPerSec: Float,
    val pitchDeg: Float,
    val eisShiftXUv: Float,
    val eisShiftYUv: Float,
  )

  data class CompensationFrame(
    val rollRad: Float,
    val eisShiftXUv: Float,
    val eisShiftYUv: Float,
    val maxEisShiftUv: Float,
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

  private var hasInitialized = false
  private var unwrappedRollRad = 0f
  private var smoothedRollRad = 0f
  private var latestPitchDeg = 0f
  private var latestGyroZ = 0f
  private var lastGyroTimestampNs = 0L
  private var lastUpdateNs = 0L

  // 3-Axis EIS pitch/yaw high-pass tremor state (radians of residual shake)
  private var eisYawAngleRad = 0f
  private var eisPitchAngleRad = 0f
  private var latestEisShiftXUv = 0f
  private var latestEisShiftYUv = 0f

  @Volatile private var displayRotationDegrees: Int = 0
  @Volatile private var horizonMode: HorizonMode = HorizonMode.LOCK_360
  @Volatile private var smoothingPreset: SmoothingPreset = SmoothingPreset.ACTION_FAST
  @Volatile private var gyroLeadNs: Long = 16_000_000L
  @Volatile private var smartEisEnabled: Boolean = true
  @Volatile private var eisStrength: EisStrength = EisStrength.ACTION_MAX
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
    eisStrength: EisStrength = EisStrength.ACTION_MAX,
    mirrorCenterLockActive: Boolean = false,
  ) {
    this.displayRotationDegrees = displayRotationDeg
    this.horizonMode = mode
    this.smoothingPreset = smoothing
    this.gyroLeadNs = (gyroLeadMs.coerceIn(0f, 40f) * 1_000_000f).toLong()
    this.smartEisEnabled = smartEisEnabled
    this.eisStrength = eisStrength
    this.mirrorCenterLockActive = mirrorCenterLockActive
    if (!smartEisEnabled) {
      synchronized(lock) {
        eisYawAngleRad = 0f
        eisPitchAngleRad = 0f
        latestEisShiftXUv = 0f
        latestEisShiftYUv = 0f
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
   * Returns frame-synced 360-degree roll plus Smart 3-axis EIS pitch/yaw translation shifts
   * interpolated at [frameTimestampNs].
   */
  fun queryCompensatedFrame(frameTimestampNs: Long): CompensationFrame {
    val mode = horizonMode
    val eisEnabled = smartEisEnabled
    val strength = eisStrength
    val maxMargin = if (eisEnabled) strength.maxShiftUv else 0f

    if (mode == HorizonMode.OFF && !eisEnabled) {
      return CompensationFrame(0f, 0f, 0f, 0f)
    }

    val targetTs = frameTimestampNs + gyroLeadNs

    var rollRaw = 0f
    var shiftX = 0f
    var shiftY = 0f

    synchronized(lock) {
      if (sampleCount == 0) {
        rollRaw = 0f
        shiftX = 0f
        shiftY = 0f
      } else if (sampleCount == 1) {
        val s = ringBuffer[(writeIndex - 1 + bufferSize) % bufferSize]!!
        val dt = ((targetTs - s.timestampNs).coerceIn(-40_000_000L, 40_000_000L)) * 1e-9f
        rollRaw = s.unwrappedRollRad + s.gyroZRadPerSec * dt
        shiftX = s.eisShiftXUv
        shiftY = s.eisShiftYUv
      } else {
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
        when {
          older != null && newer != null && newer.timestampNs > older.timestampNs -> {
            val t =
              ((targetTs - older.timestampNs).toDouble() /
                  (newer.timestampNs - older.timestampNs).toDouble())
                .toFloat()
                .coerceIn(0f, 1f)
            rollRaw = older.unwrappedRollRad + t * (newer.unwrappedRollRad - older.unwrappedRollRad)
            shiftX = older.eisShiftXUv + t * (newer.eisShiftXUv - older.eisShiftXUv)
            shiftY = older.eisShiftYUv + t * (newer.eisShiftYUv - older.eisShiftYUv)
          }
          older != null -> {
            val dt = ((targetTs - older.timestampNs).coerceIn(-35_000_000L, 35_000_000L)) * 1e-9f
            rollRaw = older.unwrappedRollRad + older.gyroZRadPerSec * dt
            shiftX = older.eisShiftXUv
            shiftY = older.eisShiftYUv
          }
          newer != null -> {
            rollRaw = newer.unwrappedRollRad
            shiftX = newer.eisShiftXUv
            shiftY = newer.eisShiftYUv
          }
          else -> {
            rollRaw = unwrappedRollRad
            shiftX = latestEisShiftXUv
            shiftY = latestEisShiftYUv
          }
        }
      }
    }

    val appliedRoll = HorizonMath.applyHorizonModeLimit(rollRaw, mode)
    return if (eisEnabled) {
      CompensationFrame(
        rollRad = appliedRoll,
        eisShiftXUv = shiftX.coerceIn(-maxMargin, maxMargin),
        eisShiftYUv = shiftY.coerceIn(-maxMargin, maxMargin),
        maxEisShiftUv = maxMargin,
      )
    } else {
      CompensationFrame(
        rollRad = appliedRoll,
        eisShiftXUv = 0f,
        eisShiftYUv = 0f,
        maxEisShiftUv = 0f,
      )
    }
  }

  fun queryCompensatedRollRad(frameTimestampNs: Long): Float =
    queryCompensatedFrame(frameTimestampNs).rollRad

  override fun onSensorChanged(event: SensorEvent) {
    val nowNs = event.timestamp
    when (event.sensor.type) {
      Sensor.TYPE_GYROSCOPE_UNCALIBRATED,
      Sensor.TYPE_GYROSCOPE -> {
        val gx = event.values[0]
        val gy = event.values[1]
        val gz = event.values[2]
        // Rear optical Z-axis rotation is inverted wrt Android +Z out-of-screen gyro
        val opticalGyroZ = -gz

        synchronized(lock) {
          if (lastGyroTimestampNs != 0L && hasInitialized) {
            val dt = ((nowNs - lastGyroTimestampNs).coerceIn(0L, 50_000_000L)) * 1e-9f
            unwrappedRollRad += opticalGyroZ * dt

            if (smartEisEnabled) {
              val strength = eisStrength
              // Adaptive pan washout: deliberate fast pans (> 1.15 rad/s) wash out quicker so frame doesn't slam margins;
              // Mirror Center Lock adds stronger recentering damping to hold phone dead-center in reflection.
              val motionSpeed = hypot(gx.toDouble(), gy.toDouble()).toFloat()
              val panFactor = if (motionSpeed > 1.15f) 0.45f else 1.0f
              val mirrorFactor = if (mirrorCenterLockActive) 0.55f else 1.0f
              val tau = (strength.washoutTauSec * panFactor * mirrorFactor).coerceAtLeast(0.08f)
              val decay = exp((-dt / tau).toDouble()).toFloat()

              val filteredGx = if (abs(gx) > 0.004f) gx else 0f
              val filteredGy = if (abs(gy) > 0.004f) gy else 0f

              eisPitchAngleRad = eisPitchAngleRad * decay + filteredGx * dt
              eisYawAngleRad = eisYawAngleRad * decay + filteredGy * dt

              val maxShift = strength.maxShiftUv
              val gain = strength.gainUvPerRad
              latestEisShiftXUv = HorizonMath.softClampShift(eisYawAngleRad * gain, maxShift)
              latestEisShiftYUv = HorizonMath.softClampShift(-eisPitchAngleRad * gain, maxShift)
            } else {
              eisPitchAngleRad = 0f
              eisYawAngleRad = 0f
              latestEisShiftXUv = 0f
              latestEisShiftYUv = 0f
            }
          }
          latestGyroZ = opticalGyroZ
          lastGyroTimestampNs = nowNs

          if (!hasRotationVector) {
            if (!hasInitialized) {
              hasInitialized = true
              unwrappedRollRad = 0f
              smoothedRollRad = 0f
            }
            recordSampleLocked(
              nowNs,
              unwrappedRollRad,
              opticalGyroZ,
              0f,
              latestEisShiftXUv,
              latestEisShiftYUv,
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

        val shiftXSnapshot: Float
        val shiftYSnapshot: Float
        synchronized(lock) {
          if (!hasInitialized) {
            hasInitialized = true
            unwrappedRollRad = wrappedRoll
            smoothedRollRad = wrappedRoll
          } else {
            val unwrappedTarget = HorizonMath.unwrapAngle(unwrappedRollRad, wrappedRoll)
            // Near zenith/nadir (phone pointing straight up/down), trust gyro over atan2
            val gravityTrust = ((planarMag - 0.08f) / 0.25f).coerceIn(0.02f, 1.0f)
            unwrappedRollRad += gravityTrust * (unwrappedTarget - unwrappedRollRad)
          }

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

          shiftXSnapshot = latestEisShiftXUv
          shiftYSnapshot = latestEisShiftYUv
          recordSampleLocked(
            nowNs,
            smoothedRollRad,
            latestGyroZ,
            pitchDeg,
            shiftXSnapshot,
            shiftYSnapshot,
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

        val maxUv = eisStrength.maxShiftUv.coerceAtLeast(0.001f)
        val eisLoad =
          if (smartEisEnabled) {
            ((hypot(shiftXSnapshot.toDouble(), shiftYSnapshot.toDouble()) / maxUv) * 100.0)
              .toInt()
              .coerceIn(0, 100)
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
            eisShiftXUv = shiftXSnapshot,
            eisShiftYUv = shiftYSnapshot,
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

  private fun recordSampleLocked(
    timestampNs: Long,
    rollRad: Float,
    gyroZ: Float,
    pitchDeg: Float,
    eisShiftXUv: Float,
    eisShiftYUv: Float,
  ) {
    ringBuffer[writeIndex] =
      Sample(timestampNs, rollRad, gyroZ, pitchDeg, eisShiftXUv, eisShiftYUv)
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
