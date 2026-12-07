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
  ACTION_FAST("Whip-Spin Fast", followAlpha = 1.0f, maxCorrectionRadPerSec = 65f),
  BALANCED("Balanced Sport", followAlpha = 0.80f, maxCorrectionRadPerSec = 36f),
  CINEMA_SMOOTH("Cinema Smooth", followAlpha = 0.50f, maxCorrectionRadPerSec = 20f),
}

/**
 * Calibrated Quaternion One-Euro + 2nd-Order Butterworth Biquad stabilization profiles with compact
 * fixed margins so EIS stays steady without bloated cropping.
 */
enum class EisStrength(
  val label: String,
  val shortLabel: String,
  val minCutoffHz: Float,
  val beta: Float,
  val dCutoffHz: Float,
  val biquadCutoffHz: Float,
  val cropMarginUv: Float,
) {
  LIGHT(
    label = "Light Sport",
    shortLabel = "LIGHT",
    minCutoffHz = 1.50f,
    beta = 0.085f,
    dCutoffHz = 1.0f,
    biquadCutoffHz = 9.0f,
    cropMarginUv = 0.032f,
  ),
  BALANCED(
    label = "Action Steady",
    shortLabel = "STEADY",
    minCutoffHz = 0.78f,
    beta = 0.048f,
    dCutoffHz = 1.0f,
    biquadCutoffHz = 6.2f,
    cropMarginUv = 0.045f,
  ),
  ACTION_MAX(
    label = "Gimbal Lock Max",
    shortLabel = "MAX",
    minCutoffHz = 0.45f,
    beta = 0.030f,
    dCutoffHz = 1.0f,
    biquadCutoffHz = 4.4f,
    cropMarginUv = 0.058f,
  ),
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
  val cropScale: Float = 2.04f,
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

enum class AiStabilizePhase(val label: String) {
  IDLE(""),
  ANALYZING_MOTION("AI Analyzing Optical Flow..."),
  SOLVING_PATH("Solving Zero-Phase Cinema Path..."),
  RENDERING_VIDEO("Rendering AI Stabilized Video..."),
}

data class AiStabilizationProgress(
  val isActive: Boolean = false,
  val phase: AiStabilizePhase = AiStabilizePhase.IDLE,
  val progress: Float = 0f,
  val clipName: String = "",
)

data class RecordedClip(
  val uri: Uri,
  val displayName: String,
  val durationMs: Long,
  val timestampMs: Long,
  val isAiStabilized: Boolean = displayName.startsWith("HORIZON_AI_"),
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
  val antiGhostEnabled: Boolean = true,
  val aiPostStabilizeEnabled: Boolean = true,
  val mirrorCenterLock: Boolean = true,
  val strictLensIsolation: Boolean = true,
  val qualityOption: VideoQualityOption = VideoQualityOption.FHD_1080,
  val fpsOption: TargetFpsOption = TargetFpsOption.FPS_60,
  val gyroLeadMs: Float = 18f,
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
  val aiStabilization: AiStabilizationProgress = AiStabilizationProgress(),
  val previewClip: RecordedClip? = null,
  val showSettingsSheet: Boolean = false,
  val showGallerySheet: Boolean = false,
  val deviceModelLabel: String = android.os.Build.MODEL ?: "Android",
)
