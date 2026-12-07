package com.example.horizon

import android.app.Application
import android.view.Surface
import androidx.camera.core.MeteringPoint
import androidx.camera.core.Preview
import androidx.camera.core.ViewPort
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

class CameraViewModel(application: Application) : AndroidViewModel(application) {

  private val sensorEngine = HorizonSensorEngine(application)
  private val surfaceProcessor = HorizonSurfaceProcessor(sensorEngine)
  private val cameraEngine = CameraEngine(application, surfaceProcessor)
  private val aiStabilizer = AiVideoStabilizer(application)

  private val _uiState = MutableStateFlow(CameraUiState())
  val uiState: StateFlow<CameraUiState> = _uiState.asStateFlow()

  private var displayRotationDegrees = 0
  private var lastBoundSurfaceProvider: Preview.SurfaceProvider? = null
  private var lastBoundViewPort: ViewPort? = null
  private var lastLifecycleOwner: LifecycleOwner? = null
  private var hasAudioPermission = false
  private var lensSwitchJob: Job? = null
  private var aiJob: Job? = null
  private val aiCancelFlag = AtomicBoolean(false)

  init {
    sensorEngine.start()
    syncProcessorConfig()

    // Poll IMU telemetry & FPS smoothly at ~30Hz for HUD gauges without burdening GL thread
    viewModelScope.launch {
      while (isActive) {
        val telemetry = sensorEngine.getTelemetry()
        val fps = cameraEngine.measuredPreviewFps
        _uiState.update { state ->
          state.copy(
            telemetry = telemetry,
            activeFrameRate = fps,
          )
        }
        delay(33L)
      }
    }
  }

  fun onPermissionsUpdated(cameraGranted: Boolean, audioGranted: Boolean, permanentlyDenied: Boolean) {
    hasAudioPermission = audioGranted
    val wasGranted = _uiState.value.hasPermissions
    _uiState.update {
      it.copy(
        hasPermissions = cameraGranted,
        permissionsPermanentlyDenied = permanentlyDenied,
      )
    }
    if (cameraGranted && !wasGranted) {
      loadCameraProvider()
      refreshSavedClips()
    }
  }

  fun refreshSavedClips() {
    viewModelScope.launch {
      val clips = cameraEngine.querySavedClips()
      _uiState.update { it.copy(recentClips = clips) }
    }
  }

  fun updateDisplayRotation(surfaceRotation: Int) {
    displayRotationDegrees =
      when (surfaceRotation) {
        Surface.ROTATION_90 -> 90
        Surface.ROTATION_180 -> 180
        Surface.ROTATION_270 -> 270
        else -> 0
      }
    syncProcessorConfig()
  }

  private fun loadCameraProvider() {
    cameraEngine.initializeProvider(
      onReady = { lenses ->
        val defaultLens =
          lenses.firstOrNull { !it.isFront && it.isUltraWide }
            ?: lenses.firstOrNull { !it.isFront }
            ?: lenses.firstOrNull()
        _uiState.update {
          it.copy(
            lenses = lenses,
            selectedLens = defaultLens,
            cameraError = null,
          )
        }
        rebindIfPossible()
      },
      onError = { err ->
        _uiState.update { it.copy(cameraError = err) }
      },
    )
  }

  fun bindPreview(
    lifecycleOwner: LifecycleOwner,
    surfaceProvider: Preview.SurfaceProvider,
    viewPort: ViewPort?,
  ) {
    lastLifecycleOwner = lifecycleOwner
    lastBoundSurfaceProvider = surfaceProvider
    lastBoundViewPort = viewPort
    rebindIfPossible()
  }

  private fun rebindIfPossible() {
    val state = _uiState.value
    val owner = lastLifecycleOwner ?: return
    val provider = lastBoundSurfaceProvider ?: return
    val lens = state.selectedLens ?: return
    if (!state.hasPermissions || state.isRecording) return

    syncProcessorConfig()
    cameraEngine.bindCamera(
      lifecycleOwner = owner,
      lens = lens,
      surfaceProvider = provider,
      viewPort = lastBoundViewPort,
      qualityOption = state.qualityOption,
      fpsOption = state.fpsOption,
      disableSystemEis = state.disableSystemEis,
      antiGhostEnabled = state.antiGhostEnabled,
      strictLensIsolation = state.strictLensIsolation,
      onBound = { hasTorch, expRange, expIndex, activeRes, fallbackNote ->
        _uiState.update {
          it.copy(
            isCameraReady = true,
            isSwitchingLens = false,
            hasTorch = hasTorch,
            torchEnabled = false,
            exposureRange = expRange,
            exposureIndex = expIndex,
            activeResolution = activeRes,
            cameraError = null,
            statusBanner = fallbackNote ?: it.statusBanner,
          )
        }
      },
      onError = { err ->
        _uiState.update {
          it.copy(
            cameraError = err,
            isCameraReady = false,
            isSwitchingLens = false,
          )
        }
      },
    )
  }

  fun selectLens(lens: CameraLensInfo) {
    val current = _uiState.value
    if (current.isRecording || current.selectedLens == lens) return

    lensSwitchJob?.cancel()
    _uiState.update {
      it.copy(
        selectedLens = lens,
        isSwitchingLens = true,
        isCameraReady = false,
        torchEnabled = false,
      )
    }

    if (current.strictLensIsolation) {
      // Explicitly close previous sensor stream before opening target lens
      cameraEngine.unbindAllCameras()
      lensSwitchJob =
        viewModelScope.launch {
          delay(75L)
          rebindIfPossible()
        }
    } else {
      rebindIfPossible()
    }
  }

  fun setHorizonMode(mode: HorizonMode) {
    _uiState.update { it.copy(horizonMode = mode) }
    syncProcessorConfig()
  }

  fun cycleHorizonMode() {
    val next =
      when (_uiState.value.horizonMode) {
        HorizonMode.LOCK_360 -> HorizonMode.LEVEL_45
        HorizonMode.LEVEL_45 -> HorizonMode.OFF
        HorizonMode.OFF -> HorizonMode.LOCK_360
      }
    setHorizonMode(next)
  }

  fun setSmoothingPreset(preset: SmoothingPreset) {
    _uiState.update { it.copy(smoothingPreset = preset) }
    syncProcessorConfig()
  }

  fun toggleSmartEis() {
    _uiState.update { it.copy(smartEisEnabled = !it.smartEisEnabled) }
    syncProcessorConfig()
  }

  fun setEisStrength(strength: EisStrength) {
    _uiState.update { it.copy(eisStrength = strength, smartEisEnabled = true) }
    syncProcessorConfig()
  }

  fun toggleMirrorCenterLock() {
    _uiState.update { it.copy(mirrorCenterLock = !it.mirrorCenterLock) }
    syncProcessorConfig()
  }

  fun toggleStrictLensIsolation() {
    if (_uiState.value.isRecording) return
    _uiState.update { it.copy(strictLensIsolation = !it.strictLensIsolation) }
    rebindIfPossible()
  }

  fun toggleAntiGhost() {
    if (_uiState.value.isRecording) return
    val next = !_uiState.value.antiGhostEnabled
    _uiState.update {
      it.copy(
        antiGhostEnabled = next,
        statusBanner =
          if (next) "Anti-Ghost ON: Fast Shutter + Off TNR"
          else "Anti-Ghost OFF: Low-Light Bright AE",
      )
    }
    rebindIfPossible()
  }

  fun toggleAiPostStabilize() {
    if (_uiState.value.isRecording || _uiState.value.aiStabilization.isActive) return
    val next = !_uiState.value.aiPostStabilizeEnabled
    _uiState.update {
      it.copy(
        aiPostStabilizeEnabled = next,
        statusBanner =
          if (next) "Post-Capture AI Stabilize ON (Auto after stop)"
          else "Post-Capture AI Stabilize OFF",
      )
    }
  }

  fun cancelAiStabilization() {
    aiCancelFlag.set(true)
    aiJob?.cancel()
    aiJob = null
    _uiState.update {
      it.copy(
        aiStabilization = AiStabilizationProgress(),
        statusBanner = "Cancelled AI stabilization (kept original clip)",
      )
    }
  }

  fun setGyroLeadMs(ms: Float) {
    _uiState.update { it.copy(gyroLeadMs = ms) }
    syncProcessorConfig()
  }

  fun toggleMirrorFlip() {
    _uiState.update { it.copy(mirrorFlip = !it.mirrorFlip) }
    syncProcessorConfig()
  }

  fun toggleHorizonHud() {
    _uiState.update { it.copy(showHorizonHud = !it.showHorizonHud) }
  }

  fun toggleRuleOfThirds() {
    _uiState.update { it.copy(showRuleOfThirds = !it.showRuleOfThirds) }
  }

  fun toggleDisableSystemEis() {
    if (_uiState.value.isRecording) return
    _uiState.update { it.copy(disableSystemEis = !it.disableSystemEis) }
    rebindIfPossible()
  }

  fun setQualityOption(option: VideoQualityOption) {
    if (_uiState.value.isRecording || _uiState.value.qualityOption == option) return
    _uiState.update { it.copy(qualityOption = option) }
    rebindIfPossible()
  }

  fun setFpsOption(option: TargetFpsOption) {
    if (_uiState.value.isRecording || _uiState.value.fpsOption == option) return
    _uiState.update { it.copy(fpsOption = option) }
    rebindIfPossible()
  }

  fun toggleTorch() {
    if (!_uiState.value.hasTorch) return
    val next = !_uiState.value.torchEnabled
    cameraEngine.setTorch(next)
    _uiState.update { it.copy(torchEnabled = next) }
  }

  fun setExposureIndex(index: Int) {
    cameraEngine.setExposureIndex(index)
    _uiState.update { it.copy(exposureIndex = index) }
  }

  fun tapToFocus(point: MeteringPoint) {
    cameraEngine.tapToFocus(point)
  }

  fun toggleRecording() {
    if (_uiState.value.isRecording) {
      cameraEngine.stopRecording()
      return
    }
    if (_uiState.value.aiStabilization.isActive) return

    cameraEngine.startRecording(
      hasAudioPermission = hasAudioPermission,
      onStarted = {
        sensorEngine.startSessionRecordingLog()
        _uiState.update {
          it.copy(isRecording = true, recordingDurationMs = 0L, statusBanner = null)
        }
      },
      onDurationUpdate = { ms ->
        _uiState.update { it.copy(recordingDurationMs = ms) }
      },
      onFinalized = { clip ->
        val imuSession = sensorEngine.stopSessionRecordingLog()
        if (clip != null && _uiState.value.aiPostStabilizeEnabled) {
          _uiState.update {
            it.copy(
              isRecording = false,
              recordingDurationMs = 0L,
            )
          }
          startPostRecordingAiStabilization(clip, imuSession)
        } else {
          _uiState.update { state ->
            val updated = if (clip != null) listOf(clip) + state.recentClips else state.recentClips
            state.copy(
              isRecording = false,
              recordingDurationMs = 0L,
              recentClips = updated,
              statusBanner = clip?.let { "Saved ${it.displayName}" },
            )
          }
        }
      },
      onError = { msg ->
        sensorEngine.stopSessionRecordingLog()
        _uiState.update {
          it.copy(isRecording = false, recordingDurationMs = 0L, statusBanner = msg)
        }
      },
    )
  }

  private fun startPostRecordingAiStabilization(
    rawClip: RecordedClip,
    imuSession: List<RecordingImuSample>,
  ) {
    aiJob?.cancel()
    aiCancelFlag.set(false)
    _uiState.update {
      it.copy(
        aiStabilization =
          AiStabilizationProgress(
            isActive = true,
            phase = AiStabilizePhase.ANALYZING_MOTION,
            progress = 0.02f,
            clipName = rawClip.displayName,
          )
      )
    }

    aiJob =
      viewModelScope.launch {
        val stabilizedClip =
          withContext(Dispatchers.Default) {
            aiStabilizer.stabilizeClip(
              rawClip = rawClip,
              imuLog = imuSession,
              cancelled = aiCancelFlag,
            ) { phase, fraction ->
              _uiState.update { state ->
                if (!state.aiStabilization.isActive) state
                else {
                  state.copy(
                    aiStabilization =
                      state.aiStabilization.copy(phase = phase, progress = fraction)
                  )
                }
              }
            }
          }

        val finalClip = stabilizedClip ?: rawClip
        val updatedClips =
          withContext(Dispatchers.IO) {
            val queried = cameraEngine.querySavedClips()
            if (queried.any { it.uri == finalClip.uri }) queried
            else listOf(finalClip) + queried
          }

        _uiState.update { state ->
          state.copy(
            recentClips = updatedClips,
            aiStabilization = AiStabilizationProgress(),
            statusBanner =
              when {
                stabilizedClip != null -> "AI Stabilized Saved: ${stabilizedClip.displayName}"
                aiCancelFlag.get() -> "Kept original clip: ${rawClip.displayName}"
                else -> "Saved ${rawClip.displayName}"
              },
          )
        }
      }
  }

  fun setShowSettingsSheet(show: Boolean) {
    _uiState.update { it.copy(showSettingsSheet = show) }
  }

  fun setShowGallerySheet(show: Boolean) {
    if (show) refreshSavedClips()
    _uiState.update { it.copy(showGallerySheet = show) }
  }

  fun openClipPreview(clip: RecordedClip?) {
    _uiState.update { it.copy(previewClip = clip, showGallerySheet = false) }
  }

  fun clearStatusBanner() {
    _uiState.update { it.copy(statusBanner = null) }
  }

  private fun syncProcessorConfig() {
    val s = _uiState.value
    val mirrorLockActive = s.mirrorFlip && s.mirrorCenterLock
    val lensFovDeg = s.selectedLens?.horizontalFovDeg ?: 105f
    sensorEngine.updateConfig(
      displayRotationDeg = displayRotationDegrees,
      mode = s.horizonMode,
      smoothing = s.smoothingPreset,
      gyroLeadMs = s.gyroLeadMs,
      smartEisEnabled = s.smartEisEnabled,
      eisStrength = s.eisStrength,
      activeHorizontalFovDeg = lensFovDeg,
      mirrorCenterLockActive = mirrorLockActive,
    )
    surfaceProcessor.updateProcessingOptions(
      mode = s.horizonMode,
      smartEisEnabled = s.smartEisEnabled,
      mirrorFlip = s.mirrorFlip,
      isFrontCamera = s.selectedLens?.isFront == true,
      horizontalFovDeg = lensFovDeg,
    )
  }

  override fun onCleared() {
    super.onCleared()
    aiCancelFlag.set(true)
    aiJob?.cancel()
    lensSwitchJob?.cancel()
    sensorEngine.stop()
    cameraEngine.release()
  }
}
