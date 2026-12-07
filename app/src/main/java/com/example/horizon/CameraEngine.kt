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
import android.util.Size
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraFilter
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.ViewPort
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.atan

/**
 * Manages CameraX lifecycle binding, Xiaomi 14 ultra-wide lens discovery, Camera2Interop
 * low-latency / EIS-off / 60fps configuration, and MediaStore MP4 recording routed through
 * [HorizonSurfaceProcessor].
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
    val backCandidates = mutableListOf<CameraLensInfo>()
    val frontCandidates = mutableListOf<CameraLensInfo>()

    for (info in provider.availableCameraInfos) {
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
        // If logical multi-camera supports zooming out (< 0.75x) AND has no separate wider lens yet,
        // add a virtual 0.6x Ultra-Wide selector entry targeting its minZoomRatio (Xiaomi HyperOS pattern)
        val isPhysicalUltraWide = hfov >= 92f || minFocal <= 2.9f
        backCandidates.add(
          CameraLensInfo(
            id = camId,
            label = if (isPhysicalUltraWide) "0.6x UW" else "1.0x",
            focalLengthMm = minFocal,
            horizontalFovDeg = hfov,
            isFront = false,
            isUltraWide = isPhysicalUltraWide,
            logicalZoomRatio = 1.0f,
            minZoomRatio = minZoom,
            maxZoomRatio = maxZoom,
            supports4k = supports4k,
            supports60Fps = supports60Fps,
          )
        )

        if (minZoom <= 0.75f && !isPhysicalUltraWide) {
          val ratioStr = String.format(Locale.US, "%.1fx UW", minZoom)
          backCandidates.add(
            CameraLensInfo(
              id = camId,
              label = ratioStr,
              focalLengthMm = minFocal * minZoom,
              horizontalFovDeg = (hfov / minZoom).coerceAtMost(128f),
              isFront = false,
              isUltraWide = true,
              logicalZoomRatio = minZoom,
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
            minZoomRatio = minZoom,
            maxZoomRatio = maxZoom,
            supports4k = supports4k,
            supports60Fps = supports60Fps,
          )
        )
      }
    }

    // De-duplicate and sort widest ultra-wide first, then main, then tele, then front
    val sortedBack =
      backCandidates
        .distinctBy { "${it.id}_${it.logicalZoomRatio}" }
        .sortedByDescending { it.horizontalFovDeg }
        .mapIndexed { idx, lens ->
          when {
            lens.isUltraWide -> lens
            idx == 0 && backCandidates.size > 1 ->
              lens.copy(isUltraWide = true, label = "0.6x UW")
            lens.focalLengthMm > 8f -> lens.copy(label = "3.2x")
            else -> lens.copy(label = "1.0x")
          }
        }

    return sortedBack + frontCandidates.take(1)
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
    onBound: (hasTorch: Boolean, exposureRange: IntRange, exposureIndex: Int, activeRes: Size) -> Unit,
    onError: (String) -> Unit,
  ) {
    val provider = cameraProvider ?: return
    try {
      provider.unbindAll()

      val cameraSelector =
        CameraSelector.Builder()
          .addCameraFilter(
            CameraFilter { cameraInfos ->
              val match =
                cameraInfos.filter { info ->
                  Camera2CameraInfo.from(info).cameraId == lens.id
                }
              if (match.isNotEmpty()) match else cameraInfos.take(1)
            }
          )
          .build()

      // Resolve best FPS range available on this specific camera lens
      val targetCameraInfo =
        provider.availableCameraInfos.firstOrNull {
          Camera2CameraInfo.from(it).cameraId == lens.id
        } ?: provider.availableCameraInfos.firstOrNull()

      val bestFpsRange = chooseFpsRange(targetCameraInfo, fpsOption.fps)

      val previewBuilder = Preview.Builder()
      applyCamera2Tuning(previewBuilder, bestFpsRange, disableSystemEis)
      val preview = previewBuilder.build().also { it.setSurfaceProvider(surfaceProvider) }
      previewUseCase = preview

      val desiredQuality =
        when (qualityOption) {
          VideoQualityOption.UHD_4K ->
            if (lens.supports4k) Quality.UHD else Quality.FHD
          VideoQualityOption.FHD_1080 -> Quality.FHD
        }

      val qualitySelector =
        QualitySelector.from(
          desiredQuality,
          FallbackStrategy.higherQualityOrLowerThan(Quality.FHD),
        )

      val recorder = Recorder.Builder().setQualitySelector(qualitySelector).build()
      val videoBuilder = VideoCapture.Builder(recorder)
      applyCamera2Tuning(videoBuilder, bestFpsRange, disableSystemEis)
      val videoCap = videoBuilder.build()
      videoCapture = videoCap

      val effect =
        surfaceProcessor.createCameraEffect { throwable ->
          Log.e(TAG, "CameraEffect error", throwable)
        }

      val useCaseGroupBuilder =
        UseCaseGroup.Builder()
          .addUseCase(preview)
          .addUseCase(videoCap)
          .addEffect(effect)

      if (viewPort != null) {
        useCaseGroupBuilder.setViewPort(viewPort)
      }

      val camera =
        provider.bindToLifecycle(
          lifecycleOwner,
          cameraSelector,
          useCaseGroupBuilder.build(),
        )
      boundCamera = camera

      // Engage Xiaomi 14 / logical multi-camera 0.6x Ultra-Wide zoom ratio if needed
      if (lens.logicalZoomRatio != 1.0f) {
        camera.cameraControl.setZoomRatio(lens.logicalZoomRatio)
      }

      val expState = camera.cameraInfo.exposureState
      val expRange =
        if (expState.isExposureCompensationSupported) {
          expState.exposureCompensationRange.lower..expState.exposureCompensationRange.upper
        } else {
          0..0
        }
      val resolvedSize =
        if (desiredQuality == Quality.UHD) Size(3840, 2160) else Size(1920, 1080)

      onBound(
        camera.cameraInfo.hasFlashUnit(),
        expRange,
        expState.exposureCompensationIndex,
        resolvedSize,
      )
    } catch (e: Exception) {
      Log.e(TAG, "bindCamera failed", e)
      onError(e.message ?: "Failed to bind camera")
    }
  }

  @OptIn(ExperimentalCamera2Interop::class)
  private fun chooseFpsRange(cameraInfo: CameraInfo?, desiredFps: Int): Range<Int>? {
    if (cameraInfo == null) return null
    val c2Info = Camera2CameraInfo.from(cameraInfo)
    val ranges =
      c2Info.getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
        ?: return null
    val exact = ranges.firstOrNull { it.lower == desiredFps && it.upper == desiredFps }
    if (exact != null) return exact
    val upTo = ranges.filter { it.upper == desiredFps }.maxByOrNull { it.lower }
    if (upTo != null) return upTo
    return ranges.filter { it.upper <= desiredFps }.maxWithOrNull(
      compareBy<Range<Int>> { it.upper }.thenBy { it.lower }
    )
  }

  @OptIn(ExperimentalCamera2Interop::class)
  private fun <T> applyCamera2Tuning(
    extendable: androidx.camera.core.ExtendableBuilder<T>,
    fpsRange: Range<Int>?,
    disableSystemEis: Boolean,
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
    cameraProvider?.unbindAll()
    surfaceProcessor.release()
  }
}
