package com.example.horizon.ui

import android.content.Intent
import android.widget.MediaController
import android.widget.VideoView
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.horizon.RecordedClip
import com.example.ui.theme.CyanTelemetry
import com.example.ui.theme.InkPrimary
import com.example.ui.theme.InkSecondary
import com.example.ui.theme.ObsidianBg
import java.util.Locale

/**
 * Spatial-morphing Liquid Glass Clip Gallery panel expanding smoothly from the bottom-left
 * Gallery orb and collapsing back toward its source control.
 */
@Composable
fun ClipGallerySheet(
  visible: Boolean,
  clips: List<RecordedClip>,
  onDismiss: () -> Unit,
  onSelectClip: (RecordedClip) -> Unit,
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
          .background(Color.Black.copy(alpha = 0.44f))
          .clickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = null,
            onClick = onDismiss,
          )
          .statusBarsPadding()
          .navigationBarsPadding()
          .padding(horizontal = 14.dp, vertical = 14.dp),
      contentAlignment = Alignment.BottomCenter,
    ) {
      Column(
        modifier =
          Modifier.animateEnterExit(
              enter =
                scaleIn(
                  initialScale = 0.80f,
                  transformOrigin = TransformOrigin(0.14f, 0.92f),
                  animationSpec = motion.morphSpring(),
                ) + slideInVertically(animationSpec = motion.morphSpring()) { 36 },
              exit =
                scaleOut(
                  targetScale = 0.84f,
                  transformOrigin = TransformOrigin(0.14f, 0.92f),
                  animationSpec = motion.fluidSpring(),
                ) + slideOutVertically(animationSpec = motion.fluidSpring()) { 28 },
            )
            .widthIn(max = 520.dp)
            .fillMaxWidth()
            .heightIn(max = 520.dp)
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
          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
          ) {
            Text(
              text = "RECORDED CLIPS (HORIZONCAM)",
              style = MaterialTheme.typography.titleMedium,
              color = CyanTelemetry,
            )
            LiquidGlassIconButton(
              onClick = onDismiss,
              size = 42.dp,
              modifier = Modifier.testTag("close_gallery_button"),
            ) {
              Icon(
                imageVector = Icons.Rounded.Close,
                contentDescription = "Close gallery",
                tint = InkPrimary,
                modifier = Modifier.size(18.dp),
              )
            }
          }

          if (clips.isEmpty()) {
            Column(
              modifier =
                Modifier.fillMaxWidth()
                  .liquidGlass(shape = RoundedCornerShape(20.dp), tier = GlassTier.CLEAR)
                  .padding(28.dp),
              horizontalAlignment = Alignment.CenterHorizontally,
              verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
              Icon(
                imageVector = Icons.Rounded.Videocam,
                contentDescription = null,
                tint = InkSecondary,
                modifier = Modifier.size(36.dp),
              )
              Text(
                text = "No stabilized videos yet",
                style = MaterialTheme.typography.bodyLarge,
                color = InkPrimary,
              )
              Text(
                text = "Tap the red shutter button to capture 360° horizon-locked footage.",
                style = MaterialTheme.typography.bodyMedium,
                color = InkSecondary,
              )
            }
          } else {
            LazyColumn(
              modifier = Modifier.fillMaxWidth().height(340.dp),
              verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
              items(clips, key = { it.uri.toString() }) { clip ->
                GalleryClipGlassRow(clip = clip, onSelect = { onSelectClip(clip) })
              }
            }
          }
          Spacer(modifier = Modifier.height(4.dp))
        }
      }
    }
}

@Composable
private fun GalleryClipGlassRow(
  clip: RecordedClip,
  onSelect: () -> Unit,
) {
  val motion = rememberMotionSpecs()
  val interactionSource = remember { MutableInteractionSource() }
  val pressed by interactionSource.collectIsPressedAsState()
  val pressScale by
    animateFloatAsState(
      targetValue = if (pressed) 0.96f else 1.0f,
      animationSpec = motion.pressSpring(),
      label = "clip_row_scale",
    )

  Row(
    modifier =
      Modifier.fillMaxWidth()
        .graphicsLayer {
          scaleX = pressScale
          scaleY = pressScale
        }
        .liquidGlass(
          shape = RoundedCornerShape(18.dp),
          tier = GlassTier.CLEAR,
          accentTint = if (clip.isAiStabilized) CyanTelemetry else null,
          isActive = clip.isAiStabilized,
          isPressed = pressed,
        )
        .clickable(
          interactionSource = interactionSource,
          indication = null,
          onClick = onSelect,
        )
        .padding(14.dp)
        .testTag("clip_item_${clip.displayName}"),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(14.dp),
  ) {
    Box(
      modifier =
        Modifier.size(44.dp)
          .liquidGlass(
            shape = CircleShape,
            tier = GlassTier.CLEAR,
            accentTint = CyanTelemetry,
            isActive = true,
          ),
      contentAlignment = Alignment.Center,
    ) {
      Icon(
        imageVector = Icons.Rounded.PlayArrow,
        contentDescription = "Play clip",
        tint = CyanTelemetry,
      )
    }
    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
      Text(
        text = clip.displayName,
        style = MaterialTheme.typography.bodyLarge,
        color = InkPrimary,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
      Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text(
          text = formatDuration(clip.durationMs),
          style = MaterialTheme.typography.labelMedium,
          color = InkSecondary,
        )
        if (clip.isAiStabilized) {
          Box(
            modifier =
              Modifier.liquidGlass(
                  shape = RoundedCornerShape(8.dp),
                  tier = GlassTier.CLEAR,
                  accentTint = CyanTelemetry,
                  isActive = true,
                )
                .padding(horizontal = 7.dp, vertical = 2.dp),
          ) {
            Text(
              text = "AI STABILIZED",
              style = MaterialTheme.typography.labelSmall,
              color = CyanTelemetry,
              fontWeight = FontWeight.Bold,
            )
          }
        }
      }
    }
  }
}

@Composable
fun ClipPlayerOverlay(
  clip: RecordedClip,
  onClose: () -> Unit,
) {
  BackHandler(onBack = onClose)
  val context = LocalContext.current

  Box(
    modifier = Modifier.fillMaxSize().background(ObsidianBg),
  ) {
    AndroidView(
      factory = { ctx ->
        VideoView(ctx).apply {
          setVideoURI(clip.uri)
          val controller = MediaController(ctx)
          controller.setAnchorView(this)
          setMediaController(controller)
          setOnPreparedListener { mp ->
            mp.isLooping = true
            start()
          }
        }
      },
      modifier = Modifier.fillMaxSize().align(Alignment.Center),
    )

    Row(
      modifier =
        Modifier.fillMaxWidth()
          .align(Alignment.TopCenter)
          .statusBarsPadding()
          .padding(horizontal = 14.dp, vertical = 12.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.SpaceBetween,
    ) {
      LiquidGlassIconButton(
        onClick = onClose,
        modifier = Modifier.testTag("close_player_button"),
      ) {
        Icon(
          imageVector = Icons.Rounded.Close,
          contentDescription = "Close player",
          tint = InkPrimary,
        )
      }

      Box(
        modifier =
          Modifier.weight(1f)
            .padding(horizontal = 10.dp)
            .liquidGlass(shape = RoundedCornerShape(20.dp), tier = GlassTier.REGULAR)
            .padding(horizontal = 14.dp, vertical = 9.dp),
        contentAlignment = Alignment.Center,
      ) {
        Text(
          text = clip.displayName,
          style = MaterialTheme.typography.labelMedium,
          color = InkPrimary,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }

      LiquidGlassIconButton(
        onClick = {
          val intent =
            Intent(Intent.ACTION_VIEW).apply {
              setDataAndType(clip.uri, "video/mp4")
              addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
          runCatching { context.startActivity(intent) }
        },
        accentColor = CyanTelemetry,
        isActive = true,
        modifier = Modifier.testTag("open_external_player_button"),
      ) {
        Icon(
          imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
          contentDescription = "Open in gallery",
          tint = CyanTelemetry,
        )
      }
    }
  }
}

fun formatDuration(durationMs: Long): String {
  val totalSec = (durationMs / 1000L).coerceAtLeast(0L)
  val mins = totalSec / 60L
  val secs = totalSec % 60L
  return String.format(Locale.US, "%02d:%02d", mins, secs)
}
