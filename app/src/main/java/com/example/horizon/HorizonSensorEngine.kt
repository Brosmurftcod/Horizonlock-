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
 * running on a dedicated high-priority HandlerThread at SENSOR_DELAY_FASTEST (up to 400-500Hz on
 * Snapdragon 8 Gen 3 / Xiaomi 14).
 *
 * Maintains a timestamped ring buffer so the OpenGL SurfaceProcessor can query exact frame-synced
 * roll compensation with optional latency-lead gyro prediction.
 */
class HorizonSensorEngine(context: Context) : SensorEventListener {

  data class Sample(
    val timestampNs: Long,
    val unwrappedRollRad: Float,
    val gyroZRadPerSec: Float,
    val pitchDeg: Float,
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

  @Volatile private var displayRotationDegrees: Int = 0
  @Volatile private var horizonMode: HorizonMode = HorizonMode.LOCK_360
  @Volatile private var smoothingPreset: SmoothingPreset = SmoothingPreset.ACTION_FAST
  @Volatile private var gyroLeadNs: Long = 16_000_000L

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
  ) {
    this.displayRotationDegrees = displayRotationDeg
    this.horizonMode = mode
    this.smoothingPreset = smoothing
    this.gyroLeadNs = (gyroLeadMs.coerceIn(0f, 40f) * 1_000_000f).toLong()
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
   * Returns the frame-accurate roll angle in radians to compensate for device tilt at
   * [frameTimestampNs] (in SystemClock.elapsedRealtimeNanos / SurfaceTexture timebase),
   * incorporating gyroscope angular-velocity lead prediction.
   */
  fun queryCompensatedRollRad(frameTimestampNs: Long): Float {
    val mode = horizonMode
    if (mode == HorizonMode.OFF) return 0f

    val targetTs = frameTimestampNs + gyroLeadNs

    val rawTargetRoll =
      synchronized(lock) {
        if (sampleCount == 0) {
          0f
        } else if (sampleCount == 1) {
          val s = ringBuffer[(writeIndex - 1 + bufferSize) % bufferSize]!!
          val dt = ((targetTs - s.timestampNs).coerceIn(-40_000_000L, 40_000_000L)) * 1e-9f
          s.unwrappedRollRad + s.gyroZRadPerSec * dt
        } else {
          // Search ring buffer from newest backwards for bracketing samples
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
              older.unwrappedRollRad + t * (newer.unwrappedRollRad - older.unwrappedRollRad)
            }
            older != null -> {
              // Extrapolate slightly forward with gyro angular velocity for ultra-low latency
              val dt = ((targetTs - older.timestampNs).coerceIn(-35_000_000L, 35_000_000L)) * 1e-9f
              older.unwrappedRollRad + older.gyroZRadPerSec * dt
            }
            newer != null -> newer.unwrappedRollRad
            else -> unwrappedRollRad
          }
        }
      }

    return HorizonMath.applyHorizonModeLimit(rawTargetRoll, mode)
  }

  override fun onSensorChanged(event: SensorEvent) {
    val nowNs = event.timestamp
    when (event.sensor.type) {
      Sensor.TYPE_GYROSCOPE_UNCALIBRATED,
      Sensor.TYPE_GYROSCOPE -> {
        val gx = event.values[0]
        val gy = event.values[1]
        val gz = event.values[2]
        // Effective optical-axis angular velocity depends on display rotation only by sign/axis;
        // camera optical Z-axis is always perpendicular to screen plane (-Z out of back, +Z out of front)
        // Wait: for rear camera looking away, clockwise screen rotation = negative gyro Z in Android coords!
        val opticalGyroZ = -gz

        synchronized(lock) {
          if (lastGyroTimestampNs != 0L && hasInitialized) {
            val dt = ((nowNs - lastGyroTimestampNs).coerceIn(0L, 50_000_000L)) * 1e-9f
            // Gyro-integrated prediction between rotation vector updates
            unwrappedRollRad += opticalGyroZ * dt
          }
          latestGyroZ = opticalGyroZ
          lastGyroTimestampNs = nowNs

          // If rotation vector is absent (some stripped emulators), integrate gyro directly
          if (!hasRotationVector) {
            if (!hasInitialized) {
              hasInitialized = true
              unwrappedRollRad = 0f
              smoothedRollRad = 0f
            }
            recordSampleLocked(nowNs, unwrappedRollRad, opticalGyroZ, 0f)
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

          // Apply responsive smoothing without lag spikes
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

          recordSampleLocked(nowNs, smoothedRollRad, latestGyroZ, pitchDeg)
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

        latestTelemetry.set(
          SensorTelemetry(
            rawRollDeg = rawDeg,
            appliedRollDeg = appliedDeg,
            pitchDeg = pitchDeg,
            angularVelocityDegPerSec = Math.toDegrees(latestGyroZ.toDouble()).toFloat(),
            cropScale = latestTelemetry.get().cropScale,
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
  ) {
    ringBuffer[writeIndex] = Sample(timestampNs, rollRad, gyroZ, pitchDeg)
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
