package com.example.horizon

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import android.util.Range
import android.util.Rational
import android.util.Size
import android.view.Surface
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.AspectRatio
import androidx.camera.core.Camera
import androidx.camera.core.CameraFilter
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.ViewPort
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.Observer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.math.atan
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Manages CameraX lifecycle binding, discrete Xiaomi 14 ultra-wide lens discovery, strict
 * previous-camera teardown before lens switching, Camera2Interop low-latency / 60fps tuning,
 * and MediaStore MP4 recording routed through [HorizonSurfaceProcessor].
 */
class CameraEngine(
  private val context: Context,
  private val surfaceProcessor: HorizonSurfaceProcessor,
) {
  companion object {
    private const val TAG = "CameraEngine"
  }

  private var cameraProvider: ProcessCameraProvider? = null
  private var boundCamera: Camera? = null
  private var boundLensId: String? = null
  private var previewUseCase: Preview? = null
  private var videoCapture: VideoCapture<Recorder>? = null
  private var activeRecording: Recording? = null

  private var frameCounter = 0
  private var fpsWindowStartMs = System.currentTimeMillis()
  @Volatile var measuredPreviewFps: Int = 0
    private set

  init {
    surfaceProcessor.onFrameProcessed = { _ ->
      frameCounter++
      val now = System.currentTimeMillis()
      val elapsed = now - fpsWindowStartMs
      if (elapsed >= 1000L) {
        measuredPreviewFps = ((frameCounter * 1000.0) / elapsed).toInt().coerceAtLeast(1)
        frameCounter = 0
        fpsWindowStartMs = now
      }
    }
  }

  fun initializeProvider(onReady: (List<CameraLensInfo>) -> Unit, onError: (String) -> Unit) {
    val future = ProcessCameraProvider.getInstance(context)
    future.addListener(
      {
        try {
          val provider = future.get()
          cameraProvider = provider
          val lenses = discoverLenses(provider)
          onReady(lenses)
        } catch (e: Exception) {
          Log.e(TAG, "Failed to initialize ProcessCameraProvider", e)
          onError(e.message ?: "Camera initialization failed")
        }
      },
      ContextCompat.getMainExecutor(context),
    )
  }

  @OptIn(ExperimentalCamera2Interop::class)
  private fun discoverLenses(provider: ProcessCameraProvider): List<CameraLensInfo> {
    val physicalBackCandidates = mutableListOf<CameraLensInfo>()
    val logicalZoomFallbackCandidates = mutableListOf<CameraLensInfo>()
    val frontCandidates = mutableListOf<CameraLensInfo>()

    for (info in provider.availableCameraInfos) {
      runCatching {
        val c2Info = Camera2CameraInfo.from(info)
        val camId = c2Info.cameraId
        val facing = c2Info.getCameraCharacteristic(CameraCharacteristics.LENS_FACING)
        val focalLengths =
          c2Info.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
        val physicalSize =
          c2Info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val fpsRanges =
          c2Info.getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)

        val minFocal = focalLengths?.minOrNull() ?: 4.2f
        val hfov =
          if (physicalSize != null && physicalSize.width > 0f && minFocal > 0f) {
            Math.toDegrees(2.0 * atan((physicalSize.width / (2.0 * minFocal)))).toFloat()
          } else {
            72f
          }

        val zoomState = info.zoomState.value
        val minZoom = zoomState?.minZoomRatio ?: 1.0f
        val maxZoom = zoomState?.maxZoomRatio ?: 1.0f

        val videoCapabilities = Recorder.getVideoCapabilities(info)
        val supportedQualities =
          videoCapabilities.getSupportedQualities(androidx.camera.core.DynamicRange.SDR)
        val supports4k = supportedQualities.contains(Quality.UHD)
        val supports60Fps = fpsRanges?.any { it.upper >= 60 } == true

        if (facing == CameraCharacteristics.LENS_FACING_BACK) {
          val isPhysicalUltraWide = hfov >= 92f || minFocal <= 2.9f
          physicalBackCandidates.add(
            CameraLensInfo(
              id = camId,
              label = if (isPhysicalUltraWide) "0.6x UW" else "1.0x",
              focalLengthMm = minFocal,
              horizontalFovDeg = hfov,
              isFront = false,
              isUltraWide = isPhysicalUltraWide,
              logicalZoomRatio = 1.0f,
              isPhysicalSensor = true,
              minZoomRatio = minZoom,
              maxZoomRatio = maxZoom,
              supports4k = supports4k,
              supports60Fps = supports60Fps,
            )
          )

          // Prepare logical zoom UW entry only as a fallback when no physical UW sensor is exposed
          if (minZoom <= 0.75f && !isPhysicalUltraWide) {
            val ratioStr = String.format(Locale.US, "%.1fx UW", minZoom)
            logicalZoomFallbackCandidates.add(
              CameraLensInfo(
                id = camId,
                label = ratioStr,
                focalLengthMm = minFocal * minZoom,
                horizontalFovDeg = (hfov / minZoom).coerceAtMost(128f),
                isFront = false,
                isUltraWide = true,
                logicalZoomRatio = minZoom,
                isPhysicalSensor = false,
                minZoomRatio = minZoom,
                maxZoomRatio = maxZoom,
                supports4k = supports4k,
                supports60Fps = supports60Fps,
              )
            )
          }
        } else if (facing == CameraCharacteristics.LENS_FACING_FRONT) {
          frontCandidates.add(
            CameraLensInfo(
              id = camId,
              label = "Front",
              focalLengthMm = minFocal,
              horizontalFovDeg = hfov,
              isFront = true,
              isUltraWide = false,
              logicalZoomRatio = 1.0f,
              isPhysicalSensor = true,
              minZoomRatio = minZoom,
              maxZoomRatio = maxZoom,
              supports4k = supports4k,
              supports60Fps = supports60Fps,
            )
          )
        }
      }.onFailure { err ->
        Log.w(TAG, "Skipped camera lens due to capability read error", err)
      }
    }

    val hasDiscretePhysicalUw = physicalBackCandidates.any { it.isUltraWide }
    val combinedBack =
      if (hasDiscretePhysicalUw) {
        // Avoid duplicating UW with logical main camera 0.6x zoom so the main lens truly closes in UW
        physicalBackCandidates
      } else {
        physicalBackCandidates + logicalZoomFallbackCandidates
      }

    // De-duplicate and sort widest ultra-wide first, then main, then tele, then front
    val sortedBack =
      combinedBack
        .distinctBy { "${it.id}_${it.logicalZoomRatio}" }
        .sortedByDescending { it.horizontalFovDeg }
        .mapIndexed { idx, lens ->
          when {
            lens.isUltraWide -> lens
            idx == 0 && combinedBack.size > 1 ->
              lens.copy(isUltraWide = true, label = "0.6x UW")
            lens.focalLengthMm > 8f -> lens.copy(label = "3.2x")
            else -> lens.copy(label = "1.0x")
          }
        }

    return sortedBack + frontCandidates.take(1)
  }

  /**
   * Explicitly closes active Preview, VideoCapture, and CameraX bindings so the previously active
   * lens sensor powers down completely before opening a different lens.
   */
  fun unbindAllCameras() {
    runCatching { boundCamera?.cameraControl?.enableTorch(false) }
    boundCamera = null
    boundLensId = null
    previewUseCase?.setSurfaceProvider(null)
    previewUseCase = null
    videoCapture = null
    measuredPreviewFps = 0
    cameraProvider?.unbindAll()
    surfaceProcessor.closeActiveStreams()
  }

  /**
   * Unbinds the current camera and suspends until CameraX reports [CameraState.Type.CLOSED],
   * ensuring the previous physical lens sensor is genuinely shut down before switching cameras.
   */
  suspend fun teardownAndAwaitClosed(timeoutMs: Long = 650L) {
    val previousCamera = boundCamera
    unbindAllCameras()
    if (previousCamera != null) {
      val stateLiveData = previousCamera.cameraInfo.cameraState
      if (stateLiveData.value?.type != CameraState.Type.CLOSED) {
        withTimeoutOrNull(timeoutMs) {
          suspendCancellableCoroutine<Unit> { cont ->
            val observer =
              object : Observer<CameraState> {
                override fun onChanged(value: CameraState) {
                  if (value.type == CameraState.Type.CLOSED) {
                    stateLiveData.removeObserver(this)
                    if (cont.isActive) cont.resume(Unit)
                  }
                }
              }
            stateLiveData.observeForever(observer)
            cont.invokeOnCancellation { stateLiveData.removeObserver(observer) }
          }
        }
      }
      // Small HAL settle margin so vendor multi-cam ISP releases V4L2 node cleanly
      delay(45L)
    }
  }

  @OptIn(ExperimentalCamera2Interop::class)
  fun bindCamera(
    lifecycleOwner: LifecycleOwner,
    lens: CameraLensInfo,
    surfaceProvider: Preview.SurfaceProvider,
    viewPort: ViewPort?,
    qualityOption: VideoQualityOption,
    fpsOption: TargetFpsOption,
    disableSystemEis: Boolean,
    antiGhostEnabled: Boolean,
    strictLensIsolation: Boolean,
    onBound: (
      hasTorch: Boolean,
      exposureRange: IntRange,
      exposureIndex: Int,
      activeRes: Size,
      fallbackNote: String?,
    ) -> Unit,
    onError: (String) -> Unit,
  ) {
    val provider = cameraProvider ?: return
    val cameraSelector =
      CameraSelector.Builder()
        .addCameraFilter(
          CameraFilter { cameraInfos ->
            val match =
              cameraInfos.filter { info ->
                Camera2CameraInfo.from(info).cameraId == lens.id
              }
            if (match.isNotEmpty()) match.take(1) else cameraInfos.take(1)
          }
        )
        .build()

    val targetCameraInfo =
      provider.availableCameraInfos.firstOrNull {
        Camera2CameraInfo.from(it).cameraId == lens.id
      } ?: provider.availableCameraInfos.firstOrNull()

    val bestFpsRange = chooseFpsRange(targetCameraInfo, fpsOption.fps, lockMinFps = antiGhostEnabled)
    val desiredQuality =
      when (qualityOption) {
        VideoQualityOption.UHD_4K ->
          if (lens.supports4k) Quality.UHD else Quality.FHD
        VideoQualityOption.FHD_1080 -> Quality.FHD
      }
    val resolvedSize =
      if (desiredQuality == Quality.UHD) Size(2160, 3840) else Size(1080, 1920)
    val portraitResSelector =
      ResolutionSelector.Builder()
        .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
        .build()
    val effectiveViewPort =
      viewPort
        ?: ViewPort.Builder(Rational(9, 16), Surface.ROTATION_0)
          .setScaleType(ViewPort.FILL_CENTER)
          .build()

    data class BindAttempt(
      val useGpuEffect: Boolean,
      val useCamera2Tuning: Boolean,
      val fallbackNote: String?,
    )

    val attempts =
      listOf(
        BindAttempt(useGpuEffect = true, useCamera2Tuning = true, fallbackNote = null),
        BindAttempt(useGpuEffect = true, useCamera2Tuning = false, fallbackNote = null),
        BindAttempt(
          useGpuEffect = false,
          useCamera2Tuning = false,
          fallbackNote = "Standard Camera Fallback (GPU effect unsupported on this lens)",
        ),
      )

    var lastException: Exception? = null
    for (attempt in attempts) {
      try {
        if (strictLensIsolation || boundLensId != lens.id) {
          unbindAllCameras()
        } else {
          provider.unbindAll()
        }

        val previewBuilder =
          Preview.Builder()
            .setResolutionSelector(portraitResSelector)
            .setTargetRotation(Surface.ROTATION_0)
        if (attempt.useCamera2Tuning) {
          applyCamera2Tuning(
            extendable = previewBuilder,
            cameraInfo = targetCameraInfo,
            fpsRange = bestFpsRange,
            disableSystemEis = disableSystemEis,
            antiGhostEnabled = antiGhostEnabled,
          )
        }
        val preview = previewBuilder.build().also { it.setSurfaceProvider(surfaceProvider) }
        previewUseCase = preview

        val qualitySelector =
          QualitySelector.from(
            desiredQuality,
            FallbackStrategy.higherQualityOrLowerThan(Quality.FHD),
          )

        val recorder =
          Recorder.Builder()
            .setQualitySelector(qualitySelector)
            .setAspectRatio(AspectRatio.RATIO_16_9)
            .build()
        val videoBuilder =
          VideoCapture.Builder(recorder).setTargetRotation(Surface.ROTATION_0)
        if (attempt.useCamera2Tuning) {
          applyCamera2Tuning(
            extendable = videoBuilder,
            cameraInfo = targetCameraInfo,
            fpsRange = bestFpsRange,
            disableSystemEis = disableSystemEis,
            antiGhostEnabled = antiGhostEnabled,
          )
        }
        val videoCap = videoBuilder.build()
        videoCapture = videoCap

        val useCaseGroupBuilder =
          UseCaseGroup.Builder()
            .addUseCase(preview)
            .addUseCase(videoCap)

        var effectAttached = false
        if (attempt.useGpuEffect) {
          val effect =
            surfaceProcessor.createCameraEffect { throwable ->
              Log.e(TAG, "CameraEffect runtime error", throwable)
            }
          if (effect != null) {
            useCaseGroupBuilder.addEffect(effect)
            effectAttached = true
          }
        }

        useCaseGroupBuilder.setViewPort(effectiveViewPort)

        val camera =
          provider.bindToLifecycle(
            lifecycleOwner,
            cameraSelector,
            useCaseGroupBuilder.build(),
          )
        boundCamera = camera
        boundLensId = lens.id

        if (!lens.isPhysicalSensor && lens.logicalZoomRatio != 1.0f) {
          runCatching { camera.cameraControl.setZoomRatio(lens.logicalZoomRatio) }
        }

        val expState = camera.cameraInfo.exposureState
        val expRange =
          if (expState.isExposureCompensationSupported) {
            expState.exposureCompensationRange.lower..expState.exposureCompensationRange.upper
          } else {
            0..0
          }
        val note =
          if (!effectAttached && attempt.useGpuEffect) {
            "Standard Camera Fallback (OpenGL unavailable)"
          } else {
            attempt.fallbackNote
          }

        onBound(
          camera.cameraInfo.hasFlashUnit(),
          expRange,
          expState.exposureCompensationIndex,
          resolvedSize,
          note,
        )
        return
      } catch (e: Exception) {
        lastException = e
        Log.w(TAG, "bindCamera attempt failed (gpu=${attempt.useGpuEffect}, c2=${attempt.useCamera2Tuning})", e)
      }
    }

    onError(lastException?.message ?: "Failed to bind camera")
  }

  @OptIn(ExperimentalCamera2Interop::class)
  private fun chooseFpsRange(
    cameraInfo: CameraInfo?,
    desiredFps: Int,
    lockMinFps: Boolean,
  ): Range<Int>? {
    if (cameraInfo == null) return null
    val c2Info = Camera2CameraInfo.from(cameraInfo)
    val ranges =
      c2Info.getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
        ?: return null
    if (lockMinFps) {
      val exact = ranges.firstOrNull { it.lower == desiredFps && it.upper == desiredFps }
      if (exact != null) return exact
      val tightUpper = ranges.filter { it.upper == desiredFps }.maxByOrNull { it.lower }
      if (tightUpper != null) return tightUpper
    } else {
      val flexible =
        ranges.filter { it.upper == desiredFps && it.lower < desiredFps }.minByOrNull { it.lower }
      if (flexible != null) return flexible
      val exact = ranges.firstOrNull { it.lower == desiredFps && it.upper == desiredFps }
      if (exact != null) return exact
    }
    return ranges.filter { it.upper <= desiredFps }.maxWithOrNull(
      compareBy<Range<Int>> { it.upper }.thenBy { it.lower }
    )
  }

  @OptIn(ExperimentalCamera2Interop::class)
  private fun <T> applyCamera2Tuning(
    extendable: androidx.camera.core.ExtendableBuilder<T>,
    cameraInfo: CameraInfo?,
    fpsRange: Range<Int>?,
    disableSystemEis: Boolean,
    antiGhostEnabled: Boolean,
  ) {
    val ext = Camera2Interop.Extender(extendable)
    if (fpsRange != null) {
      ext.setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
    }
    if (disableSystemEis) {
      ext.setCaptureRequestOption(
        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
        CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF,
      )
    }
    if (antiGhostEnabled && cameraInfo != null) {
      val c2Info = Camera2CameraInfo.from(cameraInfo)
      val nrModes =
        c2Info.getCameraCharacteristic(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)
      if (nrModes?.contains(CameraMetadata.NOISE_REDUCTION_MODE_FAST) == true) {
        ext.setCaptureRequestOption(
          CaptureRequest.NOISE_REDUCTION_MODE,
          CameraMetadata.NOISE_REDUCTION_MODE_FAST,
        )
      } else if (nrModes?.contains(CameraMetadata.NOISE_REDUCTION_MODE_OFF) == true) {
        ext.setCaptureRequestOption(
          CaptureRequest.NOISE_REDUCTION_MODE,
          CameraMetadata.NOISE_REDUCTION_MODE_OFF,
        )
      }

      val edgeModes =
        c2Info.getCameraCharacteristic(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)
      if (edgeModes?.contains(CameraMetadata.EDGE_MODE_FAST) == true) {
        ext.setCaptureRequestOption(
          CaptureRequest.EDGE_MODE,
          CameraMetadata.EDGE_MODE_FAST,
        )
      }
    }
  }

  fun setTorch(enabled: Boolean) {
    boundCamera?.cameraControl?.enableTorch(enabled)
  }

  fun setExposureIndex(index: Int) {
    boundCamera?.cameraControl?.setExposureCompensationIndex(index)
  }

  fun tapToFocus(meteringPoint: androidx.camera.core.MeteringPoint) {
    val action =
      FocusMeteringAction.Builder(
          meteringPoint,
          FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE,
        )
        .setAutoCancelDuration(4, TimeUnit.SECONDS)
        .build()
    boundCamera?.cameraControl?.startFocusAndMetering(action)
  }

  @SuppressLint("MissingPermission")
  fun startRecording(
    hasAudioPermission: Boolean,
    onStarted: () -> Unit,
    onDurationUpdate: (Long) -> Unit,
    onFinalized: (RecordedClip?) -> Unit,
    onError: (String) -> Unit,
  ) {
    val videoCap = videoCapture
    if (videoCap == null) {
      onError("Video pipeline is not ready")
      return
    }
    if (activeRecording != null) return

    val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
    val fileName = "HORIZON_$timestamp"
    val contentValues =
      ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
        put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
          put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/HorizonCam")
        }
      }

    val mediaStoreOutput =
      MediaStoreOutputOptions.Builder(
          context.contentResolver,
          MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
        )
        .setContentValues(contentValues)
        .build()

    var pending = videoCap.output.prepareRecording(context, mediaStoreOutput)
    if (hasAudioPermission) {
      pending = pending.withAudioEnabled()
    }

    activeRecording =
      pending.start(ContextCompat.getMainExecutor(context)) { event ->
        when (event) {
          is VideoRecordEvent.Start -> onStarted()
          is VideoRecordEvent.Status -> {
            val ms = event.recordingStats.recordedDurationNanos / 1_000_000L
            onDurationUpdate(ms)
          }
          is VideoRecordEvent.Finalize -> {
            val finishedRecording = activeRecording
            activeRecording = null
            if (!event.hasError()) {
              val uri: Uri = event.outputResults.outputUri
              val durMs = event.recordingStats.recordedDurationNanos / 1_000_000L
              onFinalized(
                RecordedClip(
                  uri = uri,
                  displayName = "$fileName.mp4",
                  durationMs = durMs,
                  timestampMs = System.currentTimeMillis(),
                )
              )
            } else {
              finishedRecording?.close()
              onError("Recording error (${event.error})")
            }
          }
        }
      }
  }

  fun stopRecording() {
    activeRecording?.stop()
  }

  fun querySavedClips(): List<RecordedClip> {
    val clips = mutableListOf<RecordedClip>()
    val projection =
      arrayOf(
        MediaStore.Video.Media._ID,
        MediaStore.Video.Media.DISPLAY_NAME,
        MediaStore.Video.Media.DURATION,
        MediaStore.Video.Media.DATE_ADDED,
      )
    val selection =
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        "${MediaStore.Video.Media.RELATIVE_PATH} LIKE ?"
      } else {
        "${MediaStore.Video.Media.DISPLAY_NAME} LIKE ?"
      }
    val selectionArgs =
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        arrayOf("%HorizonCam%")
      } else {
        arrayOf("HORIZON_%")
      }
    val sortOrder = "${MediaStore.Video.Media.DATE_ADDED} DESC"

    try {
      context.contentResolver.query(
        MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
        projection,
        selection,
        selectionArgs,
        sortOrder,
      )?.use { cursor ->
        val idCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
        val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
        val durCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION)
        val dateCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_ADDED)
        while (cursor.moveToNext() && clips.size < 25) {
          val id = cursor.getLong(idCol)
          val uri =
            Uri.withAppendedPath(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id.toString())
          clips.add(
            RecordedClip(
              uri = uri,
              displayName = cursor.getString(nameCol) ?: "HORIZON.mp4",
              durationMs = cursor.getLong(durCol),
              timestampMs = cursor.getLong(dateCol) * 1000L,
            )
          )
        }
      }
    } catch (e: Exception) {
      Log.w(TAG, "Unable to query MediaStore clips", e)
    }
    return clips
  }

  fun release() {
    activeRecording?.stop()
    activeRecording = null
    unbindAllCameras()
    surfaceProcessor.release()
  }
}
