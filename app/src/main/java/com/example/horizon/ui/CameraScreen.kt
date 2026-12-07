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
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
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
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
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
import androidx.compose.material.icons.rounded.WbSunny
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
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
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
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
import com.example.ui.theme.CyanTelemetry
import com.example.ui.theme.EmeraldLock
import com.example.ui.theme.GlassSpecularHighlight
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
  val motion = rememberMotionSpecs()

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
      viewModel.onPermissionsUpdated(
        cameraGranted = true,
        audioGranted = audioGranted,
        permanentlyDenied = false,
      )
    } else {
      permissionLauncher.launch(
        arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
      )
    }
  }

  DisposableEffect(Unit) {
    val window = (context as? Activity)?.window
    window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
  }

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
  var showInlineEvControl by remember { mutableStateOf(false) }

  LaunchedEffect(focusTapOffset) {
    if (focusTapOffset != null) {
      delay(2600L)
      focusTapOffset = null
      showInlineEvControl = false
    }
  }

  Box(modifier = Modifier.fillMaxSize().background(ObsidianBg)) {
    // True 9:16 Action-Cam Viewfinder kept completely independent of decorative UI animations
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
            .clip(RoundedCornerShape(18.dp))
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
                showInlineEvControl = true
                val point = pv.meteringPointFactory.createPoint(offset.x, offset.y)
                viewModel.tapToFocus(point)
              }
            },
        )

        // Smooth optical glass scrim during genuine physical sensor switch teardown
        AnimatedVisibility(
          visible = state.isSwitchingLens,
          enter = fadeIn(motion.fluidSpring()),
          exit = fadeOut(motion.fluidSpring()),
        ) {
          Box(modifier = Modifier.fillMaxSize().background(ObsidianBg.copy(alpha = 0.82f)))
        }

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

    // Floating Top Liquid Glass Telemetry Bar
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

    // Floating Liquid Glass Status Toast (springs gently down from telemetry capsule)
    AnimatedVisibility(
      visible = state.statusBanner != null || state.cameraError != null,
      enter =
        fadeIn(motion.fluidSpring()) +
          scaleIn(initialScale = 0.90f, animationSpec = motion.morphSpring()) +
          slideInVertically(animationSpec = motion.morphSpring()) { -it / 2 },
      exit =
        fadeOut(motion.fluidSpring()) +
          scaleOut(targetScale = 0.92f, animationSpec = motion.fluidSpring()),
      modifier =
        Modifier.align(Alignment.TopCenter)
          .statusBarsPadding()
          .padding(top = 104.dp, start = 20.dp, end = 20.dp),
    ) {
      val msg = state.cameraError ?: state.statusBanner ?: ""
      val isErr = state.cameraError != null
      Box(
        modifier =
          Modifier.liquidGlass(
              shape = RoundedCornerShape(22.dp),
              tier = GlassTier.REGULAR,
              accentTint = if (isErr) RecordRed else CyanTelemetry,
              isActive = true,
            )
            .padding(horizontal = 16.dp, vertical = 9.dp),
      ) {
        Text(
          text = msg,
          style = MaterialTheme.typography.labelMedium,
          color = InkPrimary,
        )
      }
    }

    // Inline Fluid Exposure Control connected to Tap-to-Focus
    AnimatedVisibility(
      visible =
        showInlineEvControl &&
          state.exposureRange.first < state.exposureRange.last &&
          !state.aiStabilization.isActive,
      enter =
        fadeIn(motion.fluidSpring()) +
          scaleIn(initialScale = 0.88f, animationSpec = motion.morphSpring()),
      exit = fadeOut(motion.fluidSpring()) + scaleOut(targetScale = 0.90f),
      modifier =
        Modifier.align(Alignment.CenterEnd)
          .padding(end = 16.dp),
    ) {
      InlineGlassExposureControl(
        exposureIndex = state.exposureIndex,
        range = state.exposureRange,
        onExposureChange = { idx ->
          showInlineEvControl = true
          viewModel.setExposureIndex(idx)
        },
      )
    }

    // Immediate Post-Recording AI Stabilization Liquid Glass Card
    AnimatedVisibility(
      visible = state.aiStabilization.isActive,
      enter =
        fadeIn(motion.fluidSpring()) +
          scaleIn(
            initialScale = 0.88f,
            transformOrigin = TransformOrigin(0.5f, 0.9f),
            animationSpec = motion.morphSpring(),
          ) +
          slideInVertically(animationSpec = motion.morphSpring()) { it / 3 },
      exit =
        fadeOut(motion.fluidSpring()) +
          scaleOut(targetScale = 0.92f, animationSpec = motion.fluidSpring()),
      modifier =
        Modifier.align(Alignment.BottomCenter)
          .navigationBarsPadding()
          .padding(bottom = 242.dp, start = 18.dp, end = 18.dp),
    ) {
      AiStabilizingBanner(
        phaseLabel = state.aiStabilization.phase.label,
        progress = state.aiStabilization.progress,
        onCancel = viewModel::cancelAiStabilization,
      )
    }

    // Bottom Liquid Glass Control Deck (NO mirror flip button next to record button!)
    BottomControlDeck(
      state = state,
      onSelectHorizonMode = viewModel::setHorizonMode,
      onSelectLens = viewModel::selectLens,
      onToggleRecording = viewModel::toggleRecording,
      onOpenGallery = { viewModel.setShowGallerySheet(true) },
      modifier = Modifier.align(Alignment.BottomCenter),
    )

    // Spatial-Morphing Liquid Glass Settings Overlay (expands from top-right Settings orb)
    SettingsSheet(
      visible = state.showSettingsSheet,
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

    // Spatial-Morphing Liquid Glass Gallery Overlay (expands from bottom-left Gallery orb)
    ClipGallerySheet(
      visible = state.showGallerySheet,
      clips = state.recentClips,
      onDismiss = { viewModel.setShowGallerySheet(false) },
      onSelectClip = viewModel::openClipPreview,
    )

    AnimatedVisibility(
      visible = state.previewClip != null,
      enter =
        fadeIn(motion.fluidSpring()) +
          scaleIn(initialScale = 0.92f, animationSpec = motion.morphSpring()),
      exit =
        fadeOut(motion.fluidSpring()) +
          scaleOut(targetScale = 0.94f, animationSpec = motion.fluidSpring()),
    ) {
      state.previewClip?.let { clip ->
        ClipPlayerOverlay(
          clip = clip,
          onClose = { viewModel.openClipPreview(null) },
        )
      }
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
            listOf(Color.Black.copy(alpha = 0.56f), Color.Transparent)
          )
        )
        .statusBarsPadding()
        .padding(horizontal = 14.dp, vertical = 10.dp),
    verticalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    Row(
      modifier = Modifier.fillMaxWidth(),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.SpaceBetween,
    ) {
      // Translucent Liquid Glass Status Pill
      Row(
        modifier =
          Modifier.liquidGlass(
              shape = RoundedCornerShape(22.dp),
              tier = GlassTier.CLEAR,
              accentTint = if (state.isRecording) RecordRed else null,
              isActive = state.isRecording,
            )
            .padding(horizontal = 12.dp, vertical = 8.dp)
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

      // Floating Clear Glass Action Orbs
      Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        if (state.hasTorch) {
          LiquidGlassIconButton(
            onClick = onToggleTorch,
            isActive = state.torchEnabled,
            accentColor = HorizonGold,
            modifier = Modifier.testTag("torch_button"),
          ) {
            Icon(
              imageVector = if (state.torchEnabled) Icons.Rounded.FlashOn else Icons.Rounded.FlashOff,
              contentDescription = "Toggle flash torch",
              tint = if (state.torchEnabled) HorizonGold else InkPrimary,
              modifier = Modifier.size(20.dp),
            )
          }
        }
        LiquidGlassIconButton(
          onClick = onToggleHud,
          isActive = state.showHorizonHud,
          accentColor = CyanTelemetry,
          modifier = Modifier.testTag("hud_toggle_button"),
        ) {
          Icon(
            imageVector = if (state.showHorizonHud) Icons.Rounded.Visibility else Icons.Rounded.VisibilityOff,
            contentDescription = "Toggle horizon HUD",
            tint = if (state.showHorizonHud) CyanTelemetry else InkSecondary,
            modifier = Modifier.size(20.dp),
          )
        }
        LiquidGlassIconButton(
          onClick = onToggleMirror,
          isActive = state.mirrorFlip,
          accentColor = CyanTelemetry,
          modifier = Modifier.testTag("top_mirror_button"),
        ) {
          Icon(
            imageVector = Icons.Rounded.Flip,
            contentDescription = "Toggle mirror flip",
            tint = if (state.mirrorFlip) CyanTelemetry else InkPrimary,
            modifier = Modifier.size(20.dp),
          )
        }
        LiquidGlassIconButton(
          onClick = onOpenSettings,
          isActive = state.showSettingsSheet,
          accentColor = CyanTelemetry,
          modifier = Modifier.testTag("settings_button"),
        ) {
          Icon(
            imageVector = Icons.Rounded.Tune,
            contentDescription = "Open tuning settings",
            tint = InkPrimary,
            modifier = Modifier.size(20.dp),
          )
        }
      }
    }

    // Floating Clear Glass Micro-Pills Sub-row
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
      Box(
        modifier =
          Modifier.liquidGlass(shape = RoundedCornerShape(12.dp), tier = GlassTier.CLEAR)
            .padding(horizontal = 9.dp, vertical = 4.dp)
      ) {
        Text(
          text = rollText,
          style = MaterialTheme.typography.labelSmall,
          color = CyanTelemetry,
        )
      }

      Row(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        LiquidGlassPill(
          onClick = onToggleAiStabilize,
          enabled = !state.isRecording && !state.aiStabilization.isActive,
          isActive = state.aiPostStabilizeEnabled,
          accentColor = CyanTelemetry,
          cornerRadius = 12.dp,
          modifier = Modifier.testTag("quick_ai_stabilize_toggle"),
        ) {
          Text(
            text = if (state.aiPostStabilizeEnabled) "AI AUTO" else "AI OFF",
            style = MaterialTheme.typography.labelSmall,
            color = if (state.aiPostStabilizeEnabled) CyanTelemetry else InkSecondary,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
          )
        }

        LiquidGlassPill(
          onClick = onToggleAntiGhost,
          enabled = !state.isRecording,
          isActive = state.antiGhostEnabled,
          accentColor = HorizonGold,
          cornerRadius = 12.dp,
          modifier = Modifier.testTag("quick_anti_ghost_toggle"),
        ) {
          Text(
            text = if (state.antiGhostEnabled) "NO-GHOST" else "LOW-LT",
            style = MaterialTheme.typography.labelSmall,
            color = if (state.antiGhostEnabled) HorizonGold else InkSecondary,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
          )
        }

        LiquidGlassPill(
          onClick = onToggleSmartEis,
          isActive = state.smartEisEnabled,
          accentColor = EmeraldLock,
          cornerRadius = 12.dp,
          modifier = Modifier.testTag("quick_eis_toggle"),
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
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
          )
        }
      }
    }
  }
}

@Composable
private fun InlineGlassExposureControl(
  exposureIndex: Int,
  range: IntRange,
  onExposureChange: (Int) -> Unit,
) {
  Column(
    modifier =
      Modifier.width(56.dp)
        .liquidGlass(
          shape = RoundedCornerShape(24.dp),
          tier = GlassTier.REGULAR,
          accentTint = HorizonGold,
          isActive = exposureIndex != 0,
        )
        .padding(horizontal = 8.dp, vertical = 12.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.spacedBy(6.dp),
  ) {
    Icon(
      imageVector = Icons.Rounded.WbSunny,
      contentDescription = "Exposure level",
      tint = HorizonGold,
      modifier = Modifier.size(16.dp),
    )
    Text(
      text = String.format(Locale.US, "%+d", exposureIndex),
      style = MaterialTheme.typography.labelSmall,
      color = InkPrimary,
      fontWeight = FontWeight.Bold,
    )
    Box(
      modifier = Modifier.height(132.dp).width(44.dp),
      contentAlignment = Alignment.Center,
    ) {
      Slider(
        value = exposureIndex.toFloat(),
        onValueChange = { onExposureChange(it.roundToInt()) },
        valueRange = range.first.toFloat()..range.last.toFloat(),
        modifier = Modifier.requiredWidth(124.dp).graphicsLayer { rotationZ = -90f },
        colors =
          SliderDefaults.colors(
            thumbColor = HorizonGold,
            activeTrackColor = HorizonGold,
            inactiveTrackColor = InkSecondary.copy(alpha = 0.25f),
          ),
      )
    }
  }
}

@Composable
private fun AiStabilizingBanner(
  phaseLabel: String,
  progress: Float,
  onCancel: () -> Unit,
) {
  val motion = rememberMotionSpecs()
  val smoothProgress by
    animateFloatAsState(
      targetValue = progress.coerceIn(0f, 1f),
      animationSpec = motion.fluidSpring(),
      label = "ai_progress_fluid",
    )

  Column(
    modifier =
      Modifier.widthIn(max = 420.dp)
        .fillMaxWidth()
        .liquidGlass(
          shape = RoundedCornerShape(22.dp),
          tier = GlassTier.REGULAR,
          accentTint = CyanTelemetry,
          isActive = true,
          shadowElevation = 18.dp,
        )
        .padding(horizontal = 16.dp, vertical = 14.dp)
        .testTag("ai_stabilizing_banner"),
    verticalArrangement = Arrangement.spacedBy(10.dp),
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
        text = "${(smoothProgress * 100f).roundToInt().coerceIn(0, 100)}%",
        style = MaterialTheme.typography.labelMedium,
        color = CyanTelemetry,
        fontWeight = FontWeight.Bold,
      )
      Spacer(modifier = Modifier.size(10.dp))
      LiquidGlassPill(
        onClick = onCancel,
        cornerRadius = 12.dp,
        modifier = Modifier.testTag("cancel_ai_stabilize_button"),
      ) {
        Text(
          text = "Cancel",
          style = MaterialTheme.typography.labelSmall,
          color = InkSecondary,
          fontWeight = FontWeight.Bold,
          modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
        )
      }
    }
    LinearProgressIndicator(
      progress = { smoothProgress },
      modifier = Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(3.dp)),
      color = CyanTelemetry,
      trackColor = GlassSpecularHighlight.copy(alpha = 0.14f),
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
  modifier: Modifier = Modifier,
) {
  val motion = rememberMotionSpecs()

  Column(
    modifier =
      modifier
        .fillMaxWidth()
        .background(
          Brush.verticalGradient(
            listOf(Color.Transparent, Color.Black.copy(alpha = 0.72f))
          )
        )
        .navigationBarsPadding()
        .padding(horizontal = 16.dp, vertical = 14.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    // Fluid Sliding Liquid Glass Mode Switcher: 360 LOCK | 45 LEVEL | RAW UW
    SlidingLiquidGlassTrack(
      items = HorizonMode.entries,
      selectedItem = state.horizonMode,
      onSelect = onSelectHorizonMode,
      modifier = Modifier.widthIn(max = 390.dp),
      height = 42.dp,
      cornerRadius = 21.dp,
      accentForItem = { mode ->
        when (mode) {
          HorizonMode.LOCK_360 -> CyanTelemetry
          HorizonMode.LEVEL_45 -> HorizonGold
          HorizonMode.OFF -> InkPrimary
        }
      },
      itemTag = { mode -> "mode_${mode.name.lowercase()}" },
    ) { mode, selected ->
      val textColor by
        animateColorAsState(
          targetValue =
            if (selected) {
              when (mode) {
                HorizonMode.LOCK_360 -> CyanTelemetry
                HorizonMode.LEVEL_45 -> HorizonGold
                HorizonMode.OFF -> InkPrimary
              }
            } else {
              InkSecondary
            },
          animationSpec = motion.fluidSpring(),
          label = "mode_fg",
        )
      Text(
        text = mode.shortLabel,
        style = MaterialTheme.typography.labelMedium,
        color = textColor,
        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
      )
    }

    // Fluid Gliding Lens Selector Track (strict physical isolation on selection)
    if (state.lenses.isNotEmpty()) {
      val trackWidth = (state.lenses.size * 76).dp.coerceIn(140.dp, 340.dp)
      SlidingLiquidGlassTrack(
        items = state.lenses,
        selectedItem = state.selectedLens,
        onSelect = onSelectLens,
        enabled = !state.isRecording && !state.isSwitchingLens,
        modifier = Modifier.width(trackWidth),
        height = 38.dp,
        cornerRadius = 19.dp,
        accentForItem = { CyanTelemetry },
        itemTag = { lens -> "lens_${lens.label.lowercase().replace(" ", "_")}" },
      ) { lens, selected ->
        val fg by
          animateColorAsState(
            targetValue = if (selected) CyanTelemetry else InkPrimary.copy(alpha = 0.78f),
            animationSpec = motion.fluidSpring(),
            label = "lens_fg",
          )
        Text(
          text = lens.label,
          style = MaterialTheme.typography.labelMedium,
          color = fg,
          fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
        )
      }
    }

    // Primary Shutter Row — Gallery Orb at Start, Crystal Shutter Dead-Center (no flip button beside it!)
    Box(
      modifier = Modifier.fillMaxWidth().widthIn(max = 420.dp).padding(top = 4.dp),
    ) {
      // Gallery Liquid Glass Orb with subtle clip count badge
      Box(modifier = Modifier.align(Alignment.CenterStart).padding(start = 12.dp)) {
        LiquidGlassIconButton(
          onClick = onOpenGallery,
          size = 54.dp,
          isActive = state.recentClips.isNotEmpty(),
          accentColor = CyanTelemetry,
          modifier = Modifier.testTag("gallery_button"),
        ) {
          AnimatedContent(
            targetState = state.recentClips.firstOrNull()?.isAiStabilized == true,
            transitionSpec = {
              (fadeIn(motion.fluidSpring()) + scaleIn(initialScale = 0.85f)) togetherWith
                (fadeOut(motion.fluidSpring()) + scaleOut(targetScale = 0.85f))
            },
            label = "gallery_icon_transition",
          ) { hasAiClip ->
            Icon(
              imageVector = Icons.Rounded.PhotoLibrary,
              contentDescription = "Recorded clips",
              tint = if (hasAiClip) CyanTelemetry else InkPrimary,
            )
          }
        }
      }

      // Organic Crystal Liquid Glass Record Shutter Button
      LiquidGlassShutterButton(
        isRecording = state.isRecording,
        enabled = state.isCameraReady && !state.aiStabilization.isActive,
        busy = state.aiStabilization.isActive,
        onClick = onToggleRecording,
        modifier = Modifier.align(Alignment.Center),
      )
    }
  }
}

@Composable
private fun LiquidGlassShutterButton(
  isRecording: Boolean,
  enabled: Boolean,
  busy: Boolean,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val motion = rememberMotionSpecs()
  val interactionSource = remember { MutableInteractionSource() }
  val pressed by interactionSource.collectIsPressedAsState()

  val outerScale by
    animateFloatAsState(
      targetValue =
        when {
          pressed && enabled -> 0.91f
          isRecording -> 1.05f
          else -> 1.0f
        },
      animationSpec = motion.pressSpring(),
      label = "shutter_outer_scale",
    )

  val innerCorner by
    animateDpAsState(
      targetValue = if (isRecording) 10.dp else 31.dp,
      animationSpec = motion.morphSpring(),
      label = "shutter_corner",
    )
  val innerSize by
    animateDpAsState(
      targetValue = if (isRecording) 30.dp else 60.dp,
      animationSpec = motion.morphSpring(),
      label = "shutter_size",
    )

  Box(
    modifier =
      modifier
        .size(84.dp)
        .graphicsLayer {
          scaleX = outerScale
          scaleY = outerScale
        }
        .liquidGlass(
          shape = CircleShape,
          tier = GlassTier.CLEAR,
          accentTint = if (isRecording) RecordRed else Color.White,
          isActive = isRecording || pressed,
          isPressed = pressed,
          shadowElevation = 14.dp,
        )
        .border(
          width = 2.4.dp,
          color = if (isRecording) RecordRed.copy(alpha = 0.9f) else Color.White.copy(alpha = 0.92f),
          shape = CircleShape,
        )
        .clickable(
          interactionSource = interactionSource,
          indication = null,
          enabled = enabled,
          onClick = onClick,
        )
        .testTag("record_button"),
    contentAlignment = Alignment.Center,
  ) {
    Box(
      modifier =
        Modifier.size(innerSize)
          .clip(RoundedCornerShape(innerCorner))
          .background(
            Brush.verticalGradient(
              listOf(
                if (busy) RecordRed.copy(alpha = 0.38f) else Color(0xFFFF5248),
                if (busy) RecordRed.copy(alpha = 0.30f) else RecordRed,
              )
            )
          )
          .border(
            width = 0.8.dp,
            color = Color.White.copy(alpha = 0.35f),
            shape = RoundedCornerShape(innerCorner),
          )
    )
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
      Column(
        modifier =
          Modifier.widthIn(max = 420.dp)
            .fillMaxWidth()
            .liquidGlass(
              shape = RoundedCornerShape(28.dp),
              tier = GlassTier.REGULAR,
              accentTint = CyanTelemetry,
              isActive = true,
            )
            .padding(28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
      ) {
        Box(
          modifier =
            Modifier.size(84.dp)
              .liquidGlass(
                shape = CircleShape,
                tier = GlassTier.CLEAR,
                accentTint = CyanTelemetry,
                isActive = true,
              ),
          contentAlignment = Alignment.Center,
        ) {
          Icon(
            imageVector = Icons.Rounded.ScreenRotation,
            contentDescription = null,
            tint = CyanTelemetry,
            modifier = Modifier.size(40.dp),
          )
        }
        Spacer(modifier = Modifier.height(22.dp))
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
        Spacer(modifier = Modifier.height(26.dp))
        Button(
          onClick = if (permanentlyDenied) onOpenSettings else onRequestPermissions,
          colors =
            ButtonDefaults.buttonColors(
              containerColor = CyanTelemetry,
              contentColor = ObsidianBg,
            ),
          shape = RoundedCornerShape(18.dp),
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
}
