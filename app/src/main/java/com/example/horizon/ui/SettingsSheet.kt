package com.example.horizon.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.horizon.CameraUiState
import com.example.horizon.CropStrategy
import com.example.horizon.SmoothingPreset
import com.example.horizon.TargetFpsOption
import com.example.horizon.VideoQualityOption
import com.example.ui.theme.CockpitOutline
import com.example.ui.theme.CockpitSurface
import com.example.ui.theme.CockpitSurfaceElevated
import com.example.ui.theme.CyanTelemetry
import com.example.ui.theme.EmeraldLock
import com.example.ui.theme.HorizonGold
import com.example.ui.theme.InkPrimary
import com.example.ui.theme.InkSecondary
import java.util.Locale
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SettingsSheet(
  state: CameraUiState,
  onDismiss: () -> Unit,
  onSmoothingSelected: (SmoothingPreset) -> Unit,
  onCropStrategySelected: (CropStrategy) -> Unit,
  onGyroLeadChange: (Float) -> Unit,
  onQualitySelected: (VideoQualityOption) -> Unit,
  onFpsSelected: (TargetFpsOption) -> Unit,
  onToggleSystemEis: () -> Unit,
  onToggleRuleOfThirds: () -> Unit,
  onExposureChange: (Int) -> Unit,
) {
  val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
  ModalBottomSheet(
    onDismissRequest = onDismiss,
    sheetState = sheetState,
    containerColor = CockpitSurface,
    contentColor = InkPrimary,
  ) {
    Column(
      modifier =
        Modifier.fillMaxWidth()
          .verticalScroll(rememberScrollState())
          .padding(horizontal = 20.dp)
          .navigationBarsPadding()
          .padding(bottom = 24.dp),
      verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
      Text(
        text = "HORIZON LOCK & HARDWARE TUNING",
        style = MaterialTheme.typography.titleMedium,
        color = CyanTelemetry,
      )

      // Smoothing response
      SectionHeader("IMU RESPONSE PROFILE")
      FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        SmoothingPreset.entries.forEach { preset ->
          val selected = state.smoothingPreset == preset
          FilterChip(
            selected = selected,
            onClick = { onSmoothingSelected(preset) },
            label = { Text(preset.label) },
            modifier = Modifier.testTag("smoothing_${preset.name.lowercase()}"),
            colors =
              FilterChipDefaults.filterChipColors(
                selectedContainerColor = CyanTelemetry.copy(alpha = 0.2f),
                selectedLabelColor = CyanTelemetry,
              ),
          )
        }
      }

      // Crop Strategy
      SectionHeader("CROP GEOMETRY")
      FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        CropStrategy.entries.forEach { strategy ->
          val selected = state.cropStrategy == strategy
          FilterChip(
            selected = selected,
            onClick = { onCropStrategySelected(strategy) },
            label = { Text(strategy.label) },
            modifier = Modifier.testTag("crop_${strategy.name.lowercase()}"),
            colors =
              FilterChipDefaults.filterChipColors(
                selectedContainerColor = CyanTelemetry.copy(alpha = 0.2f),
                selectedLabelColor = CyanTelemetry,
              ),
          )
        }
      }

      // Gyro Lead Prediction Slider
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
            ),
        )
        Text(
          text =
            "Compensates camera sensor readout & ISP latency during rapid wrist spins in front of a mirror.",
          style = MaterialTheme.typography.bodyMedium,
          color = InkSecondary,
        )
      }

      // Resolution & FPS
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
      ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
          SectionHeader("RESOLUTION")
          Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            VideoQualityOption.entries.forEach { opt ->
              val enabled = !state.isRecording && (opt != VideoQualityOption.UHD_4K || state.selectedLens?.supports4k == true)
              FilterChip(
                selected = state.qualityOption == opt,
                enabled = enabled,
                onClick = { onQualitySelected(opt) },
                label = { Text(opt.shortLabel) },
                modifier = Modifier.testTag("quality_${opt.shortLabel.lowercase()}"),
              )
            }
          }
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
          SectionHeader("FRAME RATE")
          Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TargetFpsOption.entries.forEach { opt ->
              val enabled = !state.isRecording && (opt != TargetFpsOption.FPS_60 || state.selectedLens?.supports60Fps == true)
              FilterChip(
                selected = state.fpsOption == opt,
                enabled = enabled,
                onClick = { onFpsSelected(opt) },
                label = { Text("${opt.fps}") },
                modifier = Modifier.testTag("fps_${opt.fps}"),
              )
            }
          }
        }
      }

      // Exposure compensation
      if (state.exposureRange.first < state.exposureRange.last) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
          ) {
            SectionHeader("EXPOSURE (EV)")
            Text(
              text = "${state.exposureIndex}",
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
              ),
          )
        }
      }

      HorizontalDivider(color = CockpitOutline)

      // Toggles
      ToggleSettingRow(
        title = "Anti-Jelly Sync (Disable System EIS)",
        subtitle = "Recommended on Xiaomi 14 so HyperOS EIS does not fight GPU 360° Horizon Lock.",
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

      // Hardware Diagnostics Card
      Column(
        modifier =
          Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(CockpitSurfaceElevated)
            .border(1.dp, CockpitOutline, RoundedCornerShape(14.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
      ) {
        Text(
          text = "HARDWARE ACCELERATION DIAGNOSTICS",
          style = MaterialTheme.typography.labelMedium,
          color = EmeraldLock,
        )
        DiagnosticLine("Device", state.deviceModelLabel)
        DiagnosticLine(
          "Active Lens",
          state.selectedLens?.let {
            "${it.label} (${String.format(Locale.US, "%.1fmm • %.0f° FOV", it.focalLengthMm, it.horizontalFovDeg)})"
          } ?: "Detecting...",
        )
        DiagnosticLine(
          "IMU Sensors",
          "RotVec=${if (state.telemetry.hasRotationVector) "ON" else "NO"} • Gyro=${if (state.telemetry.hasGyroscope) "ON" else "NO"} (${state.telemetry.sensorRateHz} Hz)",
        )
        DiagnosticLine(
          "GPU Pipeline",
          "GLES 2.0 SurfaceProcessor • Crop ${String.format(Locale.US, "%.2fx", state.telemetry.cropScale)}",
        )
      }

      Spacer(modifier = Modifier.height(8.dp))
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
          checkedThumbColor = CockpitSurface,
          checkedTrackColor = CyanTelemetry,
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
