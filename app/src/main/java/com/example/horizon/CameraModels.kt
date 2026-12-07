package com.example.horizon

import android.net.Uri
import android.util.Size

enum class HorizonMode(val label: String, val shortLabel: String) {
  LOCK_360("360° Horizon Lock", "360° LOCK"),
  LEVEL_45("45° Horizon Level", "45° LEVEL"),
  OFF("Stabilization Off", "RAW UW"),
}

enum class SmoothingPreset(
  val label: String,
  val followAlpha: Float,
  val maxCorrectionRadPerSec: Float,
) {
  ACTION_FAST("Action Fast", followAlpha = 0.90f, maxCorrectionRadPerSec = 42f),
  BALANCED("Balanced Sport", followAlpha = 0.68f, maxCorrectionRadPerSec = 28f),
  CINEMA_SMOOTH("Cinema Smooth", followAlpha = 0.40f, maxCorrectionRadPerSec = 16f),
}

/**
 * Calibrated Quaternion One-Euro filter + homography margin profiles modeled on flagship
 * stabilization curves (Light Walk ~1.10x, Action Steady ~1.12x, Max Action ~1.16x upright).
 */
enum class EisStrength(
  val label: String,
  val shortLabel: String,
  val minCutoffHz: Float,
  val beta: Float,
  val dCutoffHz: Float,
  val cropMarginUv: Float,
) {
  LIGHT(
    label = "Light Wide (~1.10x)",
    shortLabel = "1.10x",
    minCutoffHz = 1.45f,
    beta = 0.075f,
    dCutoffHz = 1.0f,
    cropMarginUv = 0.045f,
  ),
  BALANCED(
    label = "Action Steady (~1.12x)",
    shortLabel = "1.12x",
    minCutoffHz = 0.72f,
    beta = 0.042f,
    dCutoffHz = 1.0f,
    cropMarginUv = 0.055f,
  ),
  ACTION_MAX(
    label = "Cinema Lock (~1.16x)",
    shortLabel = "1.16x",
    minCutoffHz = 0.42f,
    beta = 0.025f,
    dCutoffHz = 1.0f,
    cropMarginUv = 0.068f,
  ),
}

enum class CropStrategy(val label: String) {
  DYNAMIC_MAX_FOV("Dynamic Minimal (~1.12x)"),
  CONSTANT_ACTION("Constant 360° (Zero Breathing)"),
}

enum class VideoQualityOption(val label: String, val shortLabel: String) {
  FHD_1080("1080p Full HD", "1080P"),
  UHD_4K("4K UHD", "4K"),
}

enum class TargetFpsOption(val fps: Int, val label: String) {
  FPS_30(30, "30 FPS"),
  FPS_60(60, "60 FPS"),
}

data class CameraLensInfo(
  val id: String,
  val label: String,
  val focalLengthMm: Float,
  val horizontalFovDeg: Float,
  val isFront: Boolean,
  val isUltraWide: Boolean,
  val logicalZoomRatio: Float = 1.0f,
  val isPhysicalSensor: Boolean = true,
  val minZoomRatio: Float = 1.0f,
  val maxZoomRatio: Float = 1.0f,
  val supports4k: Boolean = true,
  val supports60Fps: Boolean = true,
)

data class SensorTelemetry(
  val rawRollDeg: Float = 0f,
  val appliedRollDeg: Float = 0f,
  val pitchDeg: Float = 0f,
  val angularVelocityDegPerSec: Float = 0f,
  val cropScale: Float = 1.12f,
  val eisPitchDeg: Float = 0f,
  val eisYawDeg: Float = 0f,
  val eisShiftXUv: Float = 0f,
  val eisShiftYUv: Float = 0f,
  val eisLoadPercent: Int = 0,
  val isCenterAligned: Boolean = true,
  val sensorRateHz: Int = 0,
  val hasGyroscope: Boolean = false,
  val hasRotationVector: Boolean = false,
)

data class RecordedClip(
  val uri: Uri,
  val displayName: String,
  val durationMs: Long,
  val timestampMs: Long,
)

data class CameraUiState(
  val hasPermissions: Boolean = false,
  val permissionsPermanentlyDenied: Boolean = false,
  val lenses: List<CameraLensInfo> = emptyList(),
  val selectedLens: CameraLensInfo? = null,
  val horizonMode: HorizonMode = HorizonMode.LOCK_360,
  val smoothingPreset: SmoothingPreset = SmoothingPreset.ACTION_FAST,
  val smartEisEnabled: Boolean = true,
  val eisStrength: EisStrength = EisStrength.BALANCED,
  val mirrorCenterLock: Boolean = true,
  val strictLensIsolation: Boolean = true,
  val cropStrategy: CropStrategy = CropStrategy.DYNAMIC_MAX_FOV,
  val qualityOption: VideoQualityOption = VideoQualityOption.FHD_1080,
  val fpsOption: TargetFpsOption = TargetFpsOption.FPS_60,
  val gyroLeadMs: Float = 12f,
  val mirrorFlip: Boolean = false,
  val showHorizonHud: Boolean = true,
  val showRuleOfThirds: Boolean = true,
  val disableSystemEis: Boolean = true,
  val torchEnabled: Boolean = false,
  val hasTorch: Boolean = false,
  val exposureIndex: Int = 0,
  val exposureRange: IntRange = 0..0,
  val isRecording: Boolean = false,
  val recordingDurationMs: Long = 0L,
  val isCameraReady: Boolean = false,
  val isSwitchingLens: Boolean = false,
  val cameraError: String? = null,
  val statusBanner: String? = null,
  val activeFrameRate: Int = 0,
  val activeResolution: Size = Size(1080, 1920),
  val telemetry: SensorTelemetry = SensorTelemetry(),
  val recentClips: List<RecordedClip> = emptyList(),
  val previewClip: RecordedClip? = null,
  val showSettingsSheet: Boolean = false,
  val showGallerySheet: Boolean = false,
  val deviceModelLabel: String = android.os.Build.MODEL ?: "Android",
)
