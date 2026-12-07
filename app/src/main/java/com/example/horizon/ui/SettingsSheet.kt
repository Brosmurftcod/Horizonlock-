package com.example.horizon.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.horizon.CameraUiState
import com.example.horizon.EisStrength
import com.example.horizon.SmoothingPreset
import com.example.horizon.TargetFpsOption
import com.example.horizon.VideoQualityOption
import com.example.ui.theme.CyanTelemetry
import com.example.ui.theme.EmeraldLock
import com.example.ui.theme.GlassSpecularHighlight
import com.example.ui.theme.GlassSpecularSoft
import com.example.ui.theme.HorizonGold
import com.example.ui.theme.InkPrimary
import com.example.ui.theme.InkSecondary
import com.example.ui.theme.ObsidianBg
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Spatial-morphing Liquid Glass Tuning Surface that expands organically out from the top-right
 * Settings glass orb and dismisses smoothly back in the same direction.
 */
@Composable
fun SettingsSheet(
  visible: Boolean,
  state: CameraUiState,
  onDismiss: () -> Unit,
  onSmoothingSelected: (SmoothingPreset) -> Unit,
  onToggleSmartEis: () -> Unit,
  onEisStrengthSelected: (EisStrength) -> Unit,
  onToggleMirrorCenterLock: () -> Unit,
  onToggleStrictLensIsolation: () -> Unit,
  onToggleAntiGhost: () -> Unit,
  onToggleAiStabilize: () -> Unit,
  onGyroLeadChange: (Float) -> Unit,
  onQualitySelected: (VideoQualityOption) -> Unit,
  onFpsSelected: (TargetFpsOption) -> Unit,
  onToggleSystemEis: () -> Unit,
  onToggleRuleOfThirds: () -> Unit,
  onExposureChange: (Int) -> Unit,
) {
  BackHandler(enabled = visible, onBack = onDismiss)
  val motion = rememberMotionSpecs()

  AnimatedVisibility(
    visible = visible,
    enter = fadeIn(motion.fluidSpring()),
    exit = fadeOut(motion.fluidSpring()),
  ) {
    Box(
      modifier =
        Modifier.fillMaxSize()
          .background(Color.Black.copy(alpha = 0.42f))
          .clickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = null,
            onClick = onDismiss,
          )
          .statusBarsPadding()
          .navigationBarsPadding()
          .padding(horizontal = 14.dp, vertical = 14.dp),
      contentAlignment = Alignment.TopCenter,
    ) {
      Column(
        modifier =
          Modifier.animateEnterExit(
              enter =
                scaleIn(
                  initialScale = 0.80f,
                  transformOrigin = TransformOrigin(0.92f, 0.05f),
                  animationSpec = motion.morphSpring(),
                ) + slideInVertically(animationSpec = motion.morphSpring()) { -36 },
              exit =
                scaleOut(
                  targetScale = 0.84f,
                  transformOrigin = TransformOrigin(0.92f, 0.05f),
                  animationSpec = motion.fluidSpring(),
                ) + slideOutVertically(animationSpec = motion.fluidSpring()) { -28 },
            )
            .widthIn(max = 520.dp)
            .fillMaxWidth()
            .heightIn(max = 680.dp)
            .liquidGlass(
              shape = RoundedCornerShape(28.dp),
              tier = GlassTier.ELEVATED,
              shadowElevation = 24.dp,
            )
            .clickable(
              interactionSource = remember { MutableInteractionSource() },
              indication = null,
              onClick = {},
            )
            .padding(horizontal = 18.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
      ) {
          // Header with tactile Close glass orb
          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
          ) {
            Text(
              text = "HORIZON & AI TUNING",
              style = MaterialTheme.typography.titleMedium,
              color = CyanTelemetry,
            )
            LiquidGlassIconButton(
              onClick = onDismiss,
              size = 42.dp,
              modifier = Modifier.testTag("close_settings_button"),
            ) {
              Icon(
                imageVector = Icons.Rounded.Close,
                contentDescription = "Close tuning settings",
                tint = InkPrimary,
                modifier = Modifier.size(18.dp),
              )
            }
          }

          Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp),
          ) {
            ToggleSettingRow(
              title = "Smart 3-Axis GPU EIS",
              subtitle = "Absorbs walking footsteps & hand tremor across pitch/yaw using live 500Hz gyro fusion.",
              checked = state.smartEisEnabled,
              enabled = true,
              testTag = "toggle_smart_eis",
              onToggle = onToggleSmartEis,
            )

            AnimatedVisibility(visible = state.smartEisEnabled) {
              Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionHeader("3-AXIS EIS DAMPING STRENGTH")
                SlidingLiquidGlassTrack(
                  items = EisStrength.entries,
                  selectedItem = state.eisStrength,
                  onSelect = onEisStrengthSelected,
                  height = 38.dp,
                  cornerRadius = 19.dp,
                  accentForItem = { EmeraldLock },
                  itemTag = { "eis_${it.name.lowercase()}" },
                ) { strength, selected ->
                  Text(
                    text = strength.shortLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (selected) EmeraldLock else InkSecondary,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                  )
                }
              }
            }

            ToggleSettingRow(
              title = "Mirror Center-Lock Framing",
              subtitle = "Locks camera centered in mirror mode with faster optical recentering & target guide.",
              checked = state.mirrorCenterLock,
              enabled = true,
              testTag = "toggle_mirror_center_lock",
              onToggle = onToggleMirrorCenterLock,
            )

            ToggleSettingRow(
              title = "Strict Single-Lens Isolation",
              subtitle = "Closes inactive physical camera sensor completely before switching lenses.",
              checked = state.strictLensIsolation,
              enabled = !state.isRecording,
              testTag = "toggle_strict_lens",
              onToggle = onToggleStrictLensIsolation,
            )

            HorizontalDivider(color = GlassSpecularSoft)

            SectionHeader("IMU HORIZON RESPONSE PROFILE")
            SlidingLiquidGlassTrack(
              items = SmoothingPreset.entries,
              selectedItem = state.smoothingPreset,
              onSelect = onSmoothingSelected,
              height = 38.dp,
              cornerRadius = 19.dp,
              accentForItem = { CyanTelemetry },
              itemTag = { "smoothing_${it.name.lowercase()}" },
            ) { preset, selected ->
              Text(
                text =
                  when (preset) {
                    SmoothingPreset.ACTION_FAST -> "Whip Fast"
                    SmoothingPreset.BALANCED -> "Sport"
                    SmoothingPreset.CINEMA_SMOOTH -> "Cinema"
                  },
                style = MaterialTheme.typography.labelMedium,
                color = if (selected) CyanTelemetry else InkSecondary,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
              )
            }

            ToggleSettingRow(
              title = "Anti-Ghost Fast Shutter",
              subtitle = "Locks fast shutter floor & disables multi-frame temporal denoise to eliminate motion trails on quick spins.",
              checked = state.antiGhostEnabled,
              enabled = !state.isRecording,
              testTag = "toggle_anti_ghost",
              onToggle = onToggleAntiGhost,
            )

            ToggleSettingRow(
              title = "Post-Capture AI Stabilizer (Google Photos Style)",
              subtitle = "Analyzes optical flow + zero-phase lookahead path immediately after stopping video to render cinema stability.",
              checked = state.aiPostStabilizeEnabled,
              enabled = !state.isRecording && !state.aiStabilization.isActive,
              testTag = "toggle_ai_post_stabilize",
              onToggle = onToggleAiStabilize,
            )

            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
              Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
              ) {
                SectionHeader("GYRO LEAD PREDICTION (ISP SYNC)")
                Text(
                  text = "+${state.gyroLeadMs.roundToInt()} ms",
                  style = MaterialTheme.typography.labelMedium,
                  color = CyanTelemetry,
                )
              }
              Slider(
                value = state.gyroLeadMs,
                onValueChange = onGyroLeadChange,
                valueRange = 0f..35f,
                modifier = Modifier.testTag("gyro_lead_slider"),
                colors =
                  SliderDefaults.colors(
                    thumbColor = CyanTelemetry,
                    activeTrackColor = CyanTelemetry,
                    inactiveTrackColor = GlassSpecularHighlight.copy(alpha = 0.16f),
                  ),
              )
              Text(
                text =
                  "Compensates camera sensor readout & ISP latency during rapid wrist spins.",
                style = MaterialTheme.typography.bodyMedium,
                color = InkSecondary,
              )
            }

            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
              Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionHeader("RESOLUTION")
                SlidingLiquidGlassTrack(
                  items = VideoQualityOption.entries,
                  selectedItem = state.qualityOption,
                  onSelect = { opt ->
                    if (!state.isRecording && (opt != VideoQualityOption.UHD_4K || state.selectedLens?.supports4k == true)) {
                      onQualitySelected(opt)
                    }
                  },
                  enabled = !state.isRecording,
                  height = 36.dp,
                  cornerRadius = 18.dp,
                  accentForItem = { CyanTelemetry },
                  itemTag = { "quality_${it.shortLabel.lowercase()}" },
                ) { opt, selected ->
                  val supported = opt != VideoQualityOption.UHD_4K || state.selectedLens?.supports4k == true
                  Text(
                    text = opt.shortLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color =
                      when {
                        !supported -> InkSecondary.copy(alpha = 0.35f)
                        selected -> CyanTelemetry
                        else -> InkSecondary
                      },
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                  )
                }
              }

              Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionHeader("FRAME RATE")
                SlidingLiquidGlassTrack(
                  items = TargetFpsOption.entries,
                  selectedItem = state.fpsOption,
                  onSelect = { opt ->
                    if (!state.isRecording && (opt != TargetFpsOption.FPS_60 || state.selectedLens?.supports60Fps == true)) {
                      onFpsSelected(opt)
                    }
                  },
                  enabled = !state.isRecording,
                  height = 36.dp,
                  cornerRadius = 18.dp,
                  accentForItem = { CyanTelemetry },
                  itemTag = { "fps_${it.fps}" },
                ) { opt, selected ->
                  val supported = opt != TargetFpsOption.FPS_60 || state.selectedLens?.supports60Fps == true
                  Text(
                    text = "${opt.fps}",
                    style = MaterialTheme.typography.labelMedium,
                    color =
                      when {
                        !supported -> InkSecondary.copy(alpha = 0.35f)
                        selected -> CyanTelemetry
                        else -> InkSecondary
                      },
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                  )
                }
              }
            }

            if (state.exposureRange.first < state.exposureRange.last) {
              Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                  modifier = Modifier.fillMaxWidth(),
                  horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                  SectionHeader("EXPOSURE (EV)")
                  Text(
                    text = String.format(Locale.US, "%+d", state.exposureIndex),
                    style = MaterialTheme.typography.labelMedium,
                    color = HorizonGold,
                  )
                }
                Slider(
                  value = state.exposureIndex.toFloat(),
                  onValueChange = { onExposureChange(it.roundToInt()) },
                  valueRange = state.exposureRange.first.toFloat()..state.exposureRange.last.toFloat(),
                  colors =
                    SliderDefaults.colors(
                      thumbColor = HorizonGold,
                      activeTrackColor = HorizonGold,
                      inactiveTrackColor = GlassSpecularHighlight.copy(alpha = 0.16f),
                    ),
                )
              }
            }

            HorizontalDivider(color = GlassSpecularSoft)

            ToggleSettingRow(
              title = "Anti-Jelly Sync (Disable System EIS)",
              subtitle = "Prevents vendor EIS from fighting GPU 360° + 3-Axis EIS.",
              checked = state.disableSystemEis,
              enabled = !state.isRecording,
              testTag = "toggle_anti_jelly",
              onToggle = onToggleSystemEis,
            )

            ToggleSettingRow(
              title = "Rule-of-Thirds Grid",
              subtitle = "Overlay subtle framing lines on the viewfinder.",
              checked = state.showRuleOfThirds,
              enabled = true,
              testTag = "toggle_grid",
              onToggle = onToggleRuleOfThirds,
            )

            // Liquid Glass Diagnostics Card
            Column(
              modifier =
                Modifier.fillMaxWidth()
                  .liquidGlass(
                    shape = RoundedCornerShape(18.dp),
                    tier = GlassTier.CLEAR,
                    accentTint = EmeraldLock,
                    isActive = true,
                  )
                  .padding(14.dp),
              verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
              Text(
                text = "HARDWARE ACCELERATION DIAGNOSTICS",
                style = MaterialTheme.typography.labelMedium,
                color = EmeraldLock,
              )
              DiagnosticLine("Device", "${state.deviceModelLabel} (Portrait Locked)")
              DiagnosticLine(
                "Active Lens",
                state.selectedLens?.let {
                  val modeTag = if (it.isPhysicalSensor) "Physical ID ${it.id}" else "Logical ${it.id}"
                  "${it.label} [$modeTag • ${String.format(Locale.US, "%.1fmm", it.focalLengthMm)}]"
                } ?: "Detecting...",
              )
              DiagnosticLine(
                "IMU Sensors",
                "RotVec=${if (state.telemetry.hasRotationVector) "ON" else "NO"} • Gyro=${if (state.telemetry.hasGyroscope) "ON" else "NO"} (${state.telemetry.sensorRateHz} Hz)",
              )
              DiagnosticLine(
                "GPU 3-Axis EIS",
                if (state.smartEisEnabled) {
                  "${state.eisStrength.shortLabel} (${state.telemetry.eisLoadPercent}% load) • Fixed ${String.format(Locale.US, "%.2fx", state.telemetry.cropScale)}"
                } else {
                  "OFF • Fixed ${String.format(Locale.US, "%.2fx", state.telemetry.cropScale)}"
                },
              )
              DiagnosticLine(
                "ISP Anti-Ghost",
                if (state.antiGhostEnabled) "ON (Fast Shutter + No TNR)" else "OFF (Bright Low-Light AE)",
              )
              DiagnosticLine(
                "Post AI Engine",
                if (state.aiPostStabilizeEnabled) "AUTO ON STOP (IRLS Flow + Zero-Phase)" else "OFF",
              )
            }

            Spacer(modifier = Modifier.height(6.dp))
          }
        }
      }
    }
}

@Composable
private fun SectionHeader(title: String) {
  Text(
    text = title,
    style = MaterialTheme.typography.labelMedium,
    color = InkSecondary,
    fontWeight = FontWeight.Bold,
  )
}

@Composable
private fun ToggleSettingRow(
  title: String,
  subtitle: String,
  checked: Boolean,
  enabled: Boolean,
  testTag: String,
  onToggle: () -> Unit,
) {
  Row(
    modifier = Modifier.fillMaxWidth(),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.SpaceBetween,
  ) {
    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
      Text(text = title, style = MaterialTheme.typography.bodyLarge, color = InkPrimary)
      Text(text = subtitle, style = MaterialTheme.typography.bodyMedium, color = InkSecondary)
    }
    Switch(
      checked = checked,
      onCheckedChange = { onToggle() },
      enabled = enabled,
      modifier = Modifier.testTag(testTag),
      colors =
        SwitchDefaults.colors(
          checkedThumbColor = ObsidianBg,
          checkedTrackColor = CyanTelemetry,
          uncheckedThumbColor = InkSecondary,
          uncheckedTrackColor = GlassSpecularHighlight.copy(alpha = 0.14f),
          uncheckedBorderColor = GlassSpecularSoft,
        ),
    )
  }
}

@Composable
private fun DiagnosticLine(label: String, value: String) {
  Row(
    modifier = Modifier.fillMaxWidth(),
    horizontalArrangement = Arrangement.SpaceBetween,
  ) {
    Text(text = label, style = MaterialTheme.typography.labelSmall, color = InkSecondary)
    Text(text = value, style = MaterialTheme.typography.labelSmall, color = InkPrimary)
  }
}
