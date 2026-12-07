package com.example.horizon.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.view.PreviewView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoFixHigh
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.FlashOff
import androidx.compose.material.icons.rounded.FlashOn
import androidx.compose.material.icons.rounded.Flip
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.ScreenRotation
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.horizon.CameraLensInfo
import com.example.horizon.CameraUiState
import com.example.horizon.CameraViewModel
import com.example.horizon.HorizonMode
import com.example.ui.theme.CockpitOutline
import com.example.ui.theme.CockpitSurface
import com.example.ui.theme.CockpitSurfaceElevated
import com.example.ui.theme.CyanTelemetry
import com.example.ui.theme.EmeraldLock
import com.example.ui.theme.HorizonGold
import com.example.ui.theme.InkPrimary
import com.example.ui.theme.InkSecondary
import com.example.ui.theme.ObsidianBg
import com.example.ui.theme.RecordRed
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

@Composable
fun CameraScreen(viewModel: CameraViewModel) {
  val state by viewModel.uiState.collectAsStateWithLifecycle()
  val context = LocalContext.current
  val lifecycleOwner = LocalLifecycleOwner.current

  val permissionLauncher =
    rememberLauncherForActivityResult(
      contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
      val camGranted = results[Manifest.permission.CAMERA] == true
      val audioGranted = results[Manifest.permission.RECORD_AUDIO] == true
      val activity = context as? Activity
      val permanentlyDenied =
        !camGranted &&
          activity != null &&
          !ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.CAMERA)
      viewModel.onPermissionsUpdated(camGranted, audioGranted, permanentlyDenied)
    }

  LaunchedEffect(Unit) {
    val camGranted =
      ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
        PackageManager.PERMISSION_GRANTED
    val audioGranted =
      ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
        PackageManager.PERMISSION_GRANTED
    if (camGranted) {
      viewModel.onPermissionsUpdated(cameraGranted = true, audioGranted = audioGranted, permanentlyDenied = false)
    } else {
      permissionLauncher.launch(
        arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
      )
    }
  }

  // Keep screen awake during camera capture
  DisposableEffect(Unit) {
    val window = (context as? Activity)?.window
    window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
  }

  // Auto-dismiss status toast banner
  LaunchedEffect(state.statusBanner) {
    if (state.statusBanner != null) {
      delay(3000L)
      viewModel.clearStatusBanner()
    }
  }

  if (!state.hasPermissions) {
    PermissionPromptScreen(
      permanentlyDenied = state.permissionsPermanentlyDenied,
      onRequestPermissions = {
        permissionLauncher.launch(
          arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        )
      },
      onOpenSettings = {
        val intent =
          Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", context.packageName, null)
          }
        context.startActivity(intent)
      },
    )
    return
  }

  var previewViewRef by remember { mutableStateOf<PreviewView?>(null) }
  var focusTapOffset by remember { mutableStateOf<Offset?>(null) }

  LaunchedEffect(focusTapOffset) {
    if (focusTapOffset != null) {
      delay(1400L)
      focusTapOffset = null
    }
  }

  Box(
    modifier = Modifier.fillMaxSize().background(ObsidianBg),
  ) {
    // True 9:16 Vertical Action-Cam Viewport matching Preview + Recorded MP4 1:1
    BoxWithConstraints(
      modifier = Modifier.fillMaxSize(),
      contentAlignment = Alignment.Center,
    ) {
      val viewportModifier =
        if (maxWidth / maxHeight.coerceAtLeast(1.dp) > 9f / 16f) {
          Modifier.fillMaxHeight().aspectRatio(9f / 16f)
        } else {
          Modifier.fillMaxWidth().aspectRatio(9f / 16f)
        }

      Box(
        modifier =
          viewportModifier
            .clip(RoundedCornerShape(14.dp))
            .background(Color.Black),
      ) {
        AndroidView(
          factory = { ctx ->
            PreviewView(ctx).apply {
              implementationMode = PreviewView.ImplementationMode.COMPATIBLE
              scaleType = PreviewView.ScaleType.FILL_CENTER
              var hasBoundOnce = false
              addOnLayoutChangeListener { _, left, top, right, bottom, _, _, _, _ ->
                if (!hasBoundOnce && right - left > 0 && bottom - top > 0) {
                  hasBoundOnce = true
                  display?.let { viewModel.updateDisplayRotation(it.rotation) }
                  viewModel.bindPreview(lifecycleOwner, surfaceProvider, viewPort)
                }
              }
              previewViewRef = this
            }
          },
          update = { pv ->
            pv.display?.let { viewModel.updateDisplayRotation(it.rotation) }
          },
          modifier =
            Modifier.fillMaxSize().pointerInput(Unit) {
              detectTapGestures { offset ->
                val pv = previewViewRef ?: return@detectTapGestures
                focusTapOffset = offset
                val point = pv.meteringPointFactory.createPoint(offset.x, offset.y)
                viewModel.tapToFocus(point)
              }
            },
        )

        // Smooth blackout scrim while closing previous physical lens hardware during switch
        AnimatedVisibility(
          visible = state.isSwitchingLens,
          enter = fadeIn(),
          exit = fadeOut(),
        ) {
          Box(modifier = Modifier.fillMaxSize().background(ObsidianBg.copy(alpha = 0.85f)))
        }

        // Precision Horizon Lock, Mirror Center-Lock & 3-Axis Homography HUD Overlay
        HorizonHudOverlay(
          telemetry = state.telemetry,
          horizonMode = state.horizonMode,
          showRuleOfThirds = state.showRuleOfThirds,
          showHorizonHud = state.showHorizonHud,
          mirrorFlip = state.mirrorFlip,
          mirrorCenterLock = state.mirrorCenterLock,
          smartEisEnabled = state.smartEisEnabled,
          focusTapOffset = focusTapOffset,
        )
      }
    }

    // Top Telemetry Scrim & Action Controls
    TopTelemetryBar(
      state = state,
      onToggleMirror = viewModel::toggleMirrorFlip,
      onToggleSmartEis = viewModel::toggleSmartEis,
      onToggleAntiGhost = viewModel::toggleAntiGhost,
      onToggleAiStabilize = viewModel::toggleAiPostStabilize,
      onToggleHud = viewModel::toggleHorizonHud,
      onToggleTorch = viewModel::toggleTorch,
      onOpenSettings = { viewModel.setShowSettingsSheet(true) },
      modifier = Modifier.align(Alignment.TopCenter),
    )

    // Floating status banner (e.g. "AI Stabilized Saved: HORIZON_AI_...mp4")
    AnimatedVisibility(
      visible = state.statusBanner != null || state.cameraError != null,
      enter = fadeIn(),
      exit = fadeOut(),
      modifier =
        Modifier.align(Alignment.TopCenter)
          .statusBarsPadding()
          .padding(top = 84.dp, start = 20.dp, end = 20.dp),
    ) {
      val msg = state.cameraError ?: state.statusBanner ?: ""
      val isErr = state.cameraError != null
      Box(
        modifier =
          Modifier.clip(RoundedCornerShape(20.dp))
            .background(if (isErr) RecordRed.copy(alpha = 0.88f) else CockpitSurfaceElevated.copy(alpha = 0.92f))
            .border(1.dp, if (isErr) RecordRed else CyanTelemetry.copy(alpha = 0.6f), RoundedCornerShape(20.dp))
            .padding(horizontal = 16.dp, vertical = 8.dp),
      ) {
        Text(
          text = msg,
          style = MaterialTheme.typography.labelMedium,
          color = InkPrimary,
        )
      }
    }

    // Immediate Post-Recording AI Stabilization Progress Overlay
    AnimatedVisibility(
      visible = state.aiStabilization.isActive,
      enter = fadeIn(),
      exit = fadeOut(),
      modifier =
        Modifier.align(Alignment.BottomCenter)
          .navigationBarsPadding()
          .padding(bottom = 228.dp, start = 18.dp, end = 18.dp),
    ) {
      AiStabilizingBanner(
        phaseLabel = state.aiStabilization.phase.label,
        progress = state.aiStabilization.progress,
        onCancel = viewModel::cancelAiStabilization,
      )
    }

    // Bottom Action-Cam Control Deck
    BottomControlDeck(
      state = state,
      onSelectHorizonMode = viewModel::setHorizonMode,
      onSelectLens = viewModel::selectLens,
      onToggleRecording = viewModel::toggleRecording,
      onOpenGallery = { viewModel.setShowGallerySheet(true) },
      onToggleMirror = viewModel::toggleMirrorFlip,
      modifier = Modifier.align(Alignment.BottomCenter),
    )

    if (state.showSettingsSheet) {
      SettingsSheet(
        state = state,
        onDismiss = { viewModel.setShowSettingsSheet(false) },
        onSmoothingSelected = viewModel::setSmoothingPreset,
        onToggleSmartEis = viewModel::toggleSmartEis,
        onEisStrengthSelected = viewModel::setEisStrength,
        onToggleMirrorCenterLock = viewModel::toggleMirrorCenterLock,
        onToggleStrictLensIsolation = viewModel::toggleStrictLensIsolation,
        onToggleAntiGhost = viewModel::toggleAntiGhost,
        onToggleAiStabilize = viewModel::toggleAiPostStabilize,
        onGyroLeadChange = viewModel::setGyroLeadMs,
        onQualitySelected = viewModel::setQualityOption,
        onFpsSelected = viewModel::setFpsOption,
        onToggleSystemEis = viewModel::toggleDisableSystemEis,
        onToggleRuleOfThirds = viewModel::toggleRuleOfThirds,
        onExposureChange = viewModel::setExposureIndex,
      )
    }

    if (state.showGallerySheet) {
      ClipGallerySheet(
        clips = state.recentClips,
        onDismiss = { viewModel.setShowGallerySheet(false) },
        onSelectClip = viewModel::openClipPreview,
      )
    }

    state.previewClip?.let { clip ->
      ClipPlayerOverlay(
        clip = clip,
        onClose = { viewModel.openClipPreview(null) },
      )
    }
  }
}

@Composable
private fun TopTelemetryBar(
  state: CameraUiState,
  onToggleMirror: () -> Unit,
  onToggleSmartEis: () -> Unit,
  onToggleAntiGhost: () -> Unit,
  onToggleAiStabilize: () -> Unit,
  onToggleHud: () -> Unit,
  onToggleTorch: () -> Unit,
  onOpenSettings: () -> Unit,
  modifier: Modifier = Modifier,
) {
  Column(
    modifier =
      modifier
        .fillMaxWidth()
        .background(
          Brush.verticalGradient(
            listOf(Color.Black.copy(alpha = 0.72f), Color.Transparent)
          )
        )
        .statusBarsPadding()
        .padding(horizontal = 16.dp, vertical = 10.dp),
    verticalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    Row(
      modifier = Modifier.fillMaxWidth(),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.SpaceBetween,
    ) {
      // Telemetry / Recording status pill
      Row(
        modifier =
          Modifier.clip(RoundedCornerShape(20.dp))
            .background(
              if (state.isRecording) RecordRed.copy(alpha = 0.24f)
              else CockpitSurface.copy(alpha = 0.78f)
            )
            .border(
              1.dp,
              if (state.isRecording) RecordRed else CockpitOutline,
              RoundedCornerShape(20.dp),
            )
            .padding(horizontal = 12.dp, vertical = 7.dp)
            .semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Box(
          modifier =
            Modifier.size(8.dp)
              .clip(CircleShape)
              .background(if (state.isRecording) RecordRed else CyanTelemetry)
        )
        Text(
          text =
            if (state.isRecording) {
              "REC ${formatDuration(state.recordingDurationMs)} • 9:16"
            } else {
              "9:16 • ${state.qualityOption.shortLabel} • ${state.activeFrameRate.takeIf { it > 0 } ?: state.fpsOption.fps}FPS"
            },
          style = MaterialTheme.typography.labelMedium,
          color = InkPrimary,
        )
      }

      // Quick camera action buttons
      Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        if (state.hasTorch) {
          IconButton(
            onClick = onToggleTorch,
            modifier = Modifier.size(48.dp).testTag("torch_button"),
          ) {
            Icon(
              imageVector = if (state.torchEnabled) Icons.Rounded.FlashOn else Icons.Rounded.FlashOff,
              contentDescription = "Toggle flash torch",
              tint = if (state.torchEnabled) HorizonGold else InkPrimary,
            )
          }
        }
        IconButton(
          onClick = onToggleHud,
          modifier = Modifier.size(48.dp).testTag("hud_toggle_button"),
        ) {
          Icon(
            imageVector = if (state.showHorizonHud) Icons.Rounded.Visibility else Icons.Rounded.VisibilityOff,
            contentDescription = "Toggle horizon HUD",
            tint = if (state.showHorizonHud) CyanTelemetry else InkSecondary,
          )
        }
        IconButton(
          onClick = onToggleMirror,
          modifier = Modifier.size(48.dp).testTag("top_mirror_button"),
        ) {
          Icon(
            imageVector = Icons.Rounded.Flip,
            contentDescription = "Toggle mirror flip",
            tint = if (state.mirrorFlip) CyanTelemetry else InkPrimary,
          )
        }
        IconButton(
          onClick = onOpenSettings,
          modifier = Modifier.size(48.dp).testTag("settings_button"),
        ) {
          Icon(
            imageVector = Icons.Rounded.Tune,
            contentDescription = "Open tuning settings",
            tint = InkPrimary,
          )
        }
      }
    }

    // Sub-row: Live Roll degree & Spin Velocity + Anti-Ghost pill + Smart EIS pill + Mirror indicator
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically,
    ) {
      val rollText =
        String.format(
          Locale.US,
          "%+.1f° • %.0f°/s",
          state.telemetry.rawRollDeg,
          abs(state.telemetry.angularVelocityDegPerSec),
        )
      Text(
        text = rollText,
        style = MaterialTheme.typography.labelSmall,
        color = CyanTelemetry,
      )
      Row(
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Box(
          modifier =
            Modifier.clip(RoundedCornerShape(10.dp))
              .background(
                if (state.aiPostStabilizeEnabled) CyanTelemetry.copy(alpha = 0.22f)
                else CockpitSurface.copy(alpha = 0.65f)
              )
              .border(
                1.dp,
                if (state.aiPostStabilizeEnabled) CyanTelemetry else CockpitOutline,
                RoundedCornerShape(10.dp),
              )
              .clickable(enabled = !state.isRecording && !state.aiStabilization.isActive) {
                onToggleAiStabilize()
              }
              .padding(horizontal = 6.dp, vertical = 4.dp)
              .testTag("quick_ai_stabilize_toggle"),
        ) {
          Text(
            text = if (state.aiPostStabilizeEnabled) "AI AUTO" else "AI OFF",
            style = MaterialTheme.typography.labelSmall,
            color = if (state.aiPostStabilizeEnabled) CyanTelemetry else InkSecondary,
            fontWeight = FontWeight.Bold,
          )
        }
        Box(
          modifier =
            Modifier.clip(RoundedCornerShape(10.dp))
              .background(
                if (state.antiGhostEnabled) HorizonGold.copy(alpha = 0.22f)
                else CockpitSurface.copy(alpha = 0.65f)
              )
              .border(
                1.dp,
                if (state.antiGhostEnabled) HorizonGold else CockpitOutline,
                RoundedCornerShape(10.dp),
              )
              .clickable(enabled = !state.isRecording) { onToggleAntiGhost() }
              .padding(horizontal = 6.dp, vertical = 4.dp)
              .testTag("quick_anti_ghost_toggle"),
        ) {
          Text(
            text = if (state.antiGhostEnabled) "NO-GHOST" else "LOW-LT",
            style = MaterialTheme.typography.labelSmall,
            color = if (state.antiGhostEnabled) HorizonGold else InkSecondary,
            fontWeight = FontWeight.Bold,
          )
        }
        Box(
          modifier =
            Modifier.clip(RoundedCornerShape(10.dp))
              .background(
                if (state.smartEisEnabled) EmeraldLock.copy(alpha = 0.2f)
                else CockpitSurface.copy(alpha = 0.65f)
              )
              .border(
                1.dp,
                if (state.smartEisEnabled) EmeraldLock else CockpitOutline,
                RoundedCornerShape(10.dp),
              )
              .clickable { onToggleSmartEis() }
              .padding(horizontal = 6.dp, vertical = 4.dp)
              .testTag("quick_eis_toggle"),
        ) {
          Text(
            text =
              if (state.smartEisEnabled) {
                String.format(Locale.US, "EIS %.2fx", state.telemetry.cropScale)
              } else {
                String.format(Locale.US, "RAW %.2fx", state.telemetry.cropScale)
              },
            style = MaterialTheme.typography.labelSmall,
            color = if (state.smartEisEnabled) EmeraldLock else InkSecondary,
            fontWeight = FontWeight.Bold,
          )
        }
      }
    }
  }
}

@Composable
private fun AiStabilizingBanner(
  phaseLabel: String,
  progress: Float,
  onCancel: () -> Unit,
) {
  Column(
    modifier =
      Modifier.widthIn(max = 420.dp)
        .fillMaxWidth()
        .clip(RoundedCornerShape(16.dp))
        .background(CockpitSurfaceElevated.copy(alpha = 0.94f))
        .border(1.dp, CyanTelemetry.copy(alpha = 0.7f), RoundedCornerShape(16.dp))
        .padding(horizontal = 14.dp, vertical = 12.dp)
        .testTag("ai_stabilizing_banner"),
    verticalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    Row(
      modifier = Modifier.fillMaxWidth(),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.SpaceBetween,
    ) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.weight(1f),
      ) {
        Icon(
          imageVector = Icons.Rounded.AutoFixHigh,
          contentDescription = null,
          tint = CyanTelemetry,
          modifier = Modifier.size(18.dp),
        )
        Text(
          text = phaseLabel.ifEmpty { "AI Stabilizing Video..." },
          style = MaterialTheme.typography.labelMedium,
          color = InkPrimary,
          fontWeight = FontWeight.Bold,
        )
      }
      Text(
        text = "${(progress * 100f).roundToInt().coerceIn(0, 100)}%",
        style = MaterialTheme.typography.labelMedium,
        color = CyanTelemetry,
        fontWeight = FontWeight.Bold,
      )
      Spacer(modifier = Modifier.size(8.dp))
      Box(
        modifier =
          Modifier.clip(RoundedCornerShape(10.dp))
            .background(CockpitSurface)
            .border(1.dp, CockpitOutline, RoundedCornerShape(10.dp))
            .clickable { onCancel() }
            .padding(horizontal = 10.dp, vertical = 4.dp)
            .testTag("cancel_ai_stabilize_button"),
      ) {
        Text(
          text = "Cancel",
          style = MaterialTheme.typography.labelSmall,
          color = InkSecondary,
          fontWeight = FontWeight.Bold,
        )
      }
    }
    LinearProgressIndicator(
      progress = { progress.coerceIn(0f, 1f) },
      modifier = Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(3.dp)),
      color = CyanTelemetry,
      trackColor = CockpitSurface,
    )
  }
}

@Composable
private fun BottomControlDeck(
  state: CameraUiState,
  onSelectHorizonMode: (HorizonMode) -> Unit,
  onSelectLens: (CameraLensInfo) -> Unit,
  onToggleRecording: () -> Unit,
  onOpenGallery: () -> Unit,
  onToggleMirror: () -> Unit,
  modifier: Modifier = Modifier,
) {
  Column(
    modifier =
      modifier
        .fillMaxWidth()
        .background(
          Brush.verticalGradient(
            listOf(Color.Transparent, Color.Black.copy(alpha = 0.84f))
          )
        )
        .navigationBarsPadding()
        .padding(horizontal = 16.dp, vertical = 14.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    // Horizon Mode Switcher: 360 LOCK | 45 LEVEL | RAW UW
    Row(
      modifier =
        Modifier.widthIn(max = 420.dp)
          .clip(RoundedCornerShape(24.dp))
          .background(CockpitSurface.copy(alpha = 0.86f))
          .border(1.dp, CockpitOutline, RoundedCornerShape(24.dp))
          .padding(4.dp),
      horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
      HorizonMode.entries.forEach { mode ->
        val selected = state.horizonMode == mode
        val bg by animateColorAsState(
          targetValue =
            if (selected) {
              when (mode) {
                HorizonMode.LOCK_360 -> CyanTelemetry
                HorizonMode.LEVEL_45 -> HorizonGold
                HorizonMode.OFF -> CockpitSurfaceElevated
              }
            } else {
              Color.Transparent
            },
          label = "mode_bg",
        )
        val fg =
          if (selected && mode != HorizonMode.OFF) ObsidianBg
          else if (selected) InkPrimary
          else InkSecondary

        Box(
          modifier =
            Modifier.weight(1f)
              .clip(RoundedCornerShape(20.dp))
              .background(bg)
              .clickable { onSelectHorizonMode(mode) }
              .padding(vertical = 10.dp)
              .testTag("mode_${mode.name.lowercase()}"),
          contentAlignment = Alignment.Center,
        ) {
          Text(
            text = mode.shortLabel,
            style = MaterialTheme.typography.labelMedium,
            color = fg,
            fontWeight = FontWeight.Bold,
          )
        }
      }
    }

    // Lens Selector Strip (Defaults to Ultra-Wide 0.6x UW)
    if (state.lenses.isNotEmpty()) {
      Row(
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        state.lenses.forEach { lens ->
          val selected = state.selectedLens == lens
          Box(
            modifier =
              Modifier.clip(RoundedCornerShape(18.dp))
                .background(
                  if (selected) CyanTelemetry.copy(alpha = 0.22f)
                  else CockpitSurface.copy(alpha = 0.72f)
                )
                .border(
                  1.dp,
                  if (selected) CyanTelemetry else CockpitOutline,
                  RoundedCornerShape(18.dp),
                )
                .clickable(enabled = !state.isRecording && !state.isSwitchingLens) { onSelectLens(lens) }
                .padding(horizontal = 14.dp, vertical = 8.dp)
                .testTag("lens_${lens.label.lowercase().replace(" ", "_")}"),
          ) {
            Text(
              text = lens.label,
              style = MaterialTheme.typography.labelMedium,
              color = if (selected) CyanTelemetry else InkPrimary,
              fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            )
          }
        }
      }
    }

    // Primary Shutter Row
    Row(
      modifier = Modifier.fillMaxWidth().widthIn(max = 460.dp).padding(top = 4.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.SpaceEvenly,
    ) {
      // Gallery / Recorded clips
      Box(
        modifier =
          Modifier.size(54.dp)
            .clip(CircleShape)
            .background(CockpitSurfaceElevated.copy(alpha = 0.88f))
            .border(1.dp, CockpitOutline, CircleShape)
            .clickable { onOpenGallery() }
            .testTag("gallery_button"),
        contentAlignment = Alignment.Center,
      ) {
        Icon(
          imageVector = Icons.Rounded.PhotoLibrary,
          contentDescription = "Recorded clips",
          tint = InkPrimary,
        )
      }

      // Record Shutter Button
      val innerRadius by animateDpAsState(
        targetValue = if (state.isRecording) 10.dp else 30.dp,
        animationSpec = spring(),
        label = "shutter_shape",
      )
      val innerSize by animateDpAsState(
        targetValue = if (state.isRecording) 30.dp else 60.dp,
        animationSpec = spring(),
        label = "shutter_size",
      )
      Box(
        modifier =
          Modifier.size(80.dp)
            .clip(CircleShape)
            .border(3.dp, Color.White, CircleShape)
            .clickable(enabled = state.isCameraReady && !state.aiStabilization.isActive) {
              onToggleRecording()
            }
            .testTag("record_button"),
        contentAlignment = Alignment.Center,
      ) {
        Box(
          modifier =
            Modifier.size(innerSize)
              .clip(RoundedCornerShape(innerRadius))
              .background(
                if (state.aiStabilization.isActive) RecordRed.copy(alpha = 0.4f)
                else RecordRed
              )
        )
      }

      // Quick Mirror Shot Toggle (for filming in front of a mirror)
      Box(
        modifier =
          Modifier.size(54.dp)
            .clip(CircleShape)
            .background(
              if (state.mirrorFlip) CyanTelemetry.copy(alpha = 0.22f)
              else CockpitSurfaceElevated.copy(alpha = 0.88f)
            )
            .border(
              1.dp,
              if (state.mirrorFlip) CyanTelemetry else CockpitOutline,
              CircleShape,
            )
            .clickable { onToggleMirror() }
            .testTag("mirror_mode_button"),
        contentAlignment = Alignment.Center,
      ) {
        Icon(
          imageVector = Icons.Rounded.Flip,
          contentDescription = "Mirror shot flip",
          tint = if (state.mirrorFlip) CyanTelemetry else InkPrimary,
        )
      }
    }
  }
}

@Composable
private fun PermissionPromptScreen(
  permanentlyDenied: Boolean,
  onRequestPermissions: () -> Unit,
  onOpenSettings: () -> Unit,
) {
  Surface(
    modifier = Modifier.fillMaxSize(),
    color = ObsidianBg,
  ) {
    Column(
      modifier =
        Modifier.fillMaxSize()
          .padding(28.dp)
          .statusBarsPadding()
          .navigationBarsPadding(),
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.Center,
    ) {
      Box(
        modifier =
          Modifier.size(88.dp)
            .clip(CircleShape)
            .background(CockpitSurfaceElevated)
            .border(1.5.dp, CyanTelemetry, CircleShape),
        contentAlignment = Alignment.Center,
      ) {
        Icon(
          imageVector = Icons.Rounded.ScreenRotation,
          contentDescription = null,
          tint = CyanTelemetry,
          modifier = Modifier.size(42.dp),
        )
      }
      Spacer(modifier = Modifier.height(24.dp))
      Text(
        text = "HorizonCam 360°",
        style = MaterialTheme.typography.headlineSmall,
        color = InkPrimary,
      )
      Spacer(modifier = Modifier.height(10.dp))
      Text(
        text =
          "Hardware GPU & IMU Horizon Lock requires Camera and Microphone access to capture rock-steady ultra-wide video.",
        style = MaterialTheme.typography.bodyLarge,
        color = InkSecondary,
        textAlign = TextAlign.Center,
      )
      Spacer(modifier = Modifier.height(28.dp))
      Button(
        onClick = if (permanentlyDenied) onOpenSettings else onRequestPermissions,
        colors =
          ButtonDefaults.buttonColors(
            containerColor = CyanTelemetry,
            contentColor = ObsidianBg,
          ),
        modifier = Modifier.height(52.dp).testTag("grant_camera_permission_button"),
      ) {
        Icon(imageVector = Icons.Rounded.CameraAlt, contentDescription = null)
        Spacer(modifier = Modifier.size(8.dp))
        Text(
          text = if (permanentlyDenied) "Open App Settings" else "Enable Camera & Audio",
          fontWeight = FontWeight.Bold,
        )
      }
    }
  }
}
