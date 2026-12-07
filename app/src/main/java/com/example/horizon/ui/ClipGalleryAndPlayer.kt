package com.example.horizon.ui

import android.content.Intent
import android.widget.MediaController
import android.widget.VideoView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.horizon.RecordedClip
import com.example.ui.theme.CockpitOutline
import com.example.ui.theme.CockpitSurface
import com.example.ui.theme.CockpitSurfaceElevated
import com.example.ui.theme.CyanTelemetry
import com.example.ui.theme.InkPrimary
import com.example.ui.theme.InkSecondary
import com.example.ui.theme.ObsidianBg
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ClipGallerySheet(
  clips: List<RecordedClip>,
  onDismiss: () -> Unit,
  onSelectClip: (RecordedClip) -> Unit,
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
          .padding(horizontal = 20.dp)
          .navigationBarsPadding()
          .padding(bottom = 24.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Text(
        text = "RECORDED CLIPS (MOVIES/HORIZONCAM)",
        style = MaterialTheme.typography.titleMedium,
        color = CyanTelemetry,
      )

      if (clips.isEmpty()) {
        Column(
          modifier =
            Modifier.fillMaxWidth()
              .clip(RoundedCornerShape(16.dp))
              .background(CockpitSurfaceElevated)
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
            text = "Tap the red record button to capture 360° horizon-locked footage.",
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
            Row(
              modifier =
                Modifier.fillMaxWidth()
                  .clip(RoundedCornerShape(14.dp))
                  .background(CockpitSurfaceElevated)
                  .border(1.dp, CockpitOutline, RoundedCornerShape(14.dp))
                  .clickable { onSelectClip(clip) }
                  .padding(14.dp)
                  .testTag("clip_item_${clip.displayName}"),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
              Box(
                modifier =
                  Modifier.size(44.dp)
                    .clip(CircleShape)
                    .background(CyanTelemetry.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center,
              ) {
                Icon(
                  imageVector = Icons.Rounded.PlayArrow,
                  contentDescription = "Play clip",
                  tint = CyanTelemetry,
                )
              }
              Column(modifier = Modifier.weight(1f)) {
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
                    Text(
                      text = "AI STABILIZED",
                      style = MaterialTheme.typography.labelSmall,
                      color = CyanTelemetry,
                      modifier =
                        Modifier.clip(RoundedCornerShape(6.dp))
                          .background(CyanTelemetry.copy(alpha = 0.16f))
                          .border(1.dp, CyanTelemetry.copy(alpha = 0.5f), RoundedCornerShape(6.dp))
                          .padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                  }
                }
              }
            }
          }
        }
      }
      Spacer(modifier = Modifier.height(8.dp))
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
          .background(Color.Black.copy(alpha = 0.55f))
          .padding(horizontal = 12.dp, vertical = 10.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.SpaceBetween,
    ) {
      IconButton(
        onClick = onClose,
        modifier = Modifier.testTag("close_player_button"),
      ) {
        Icon(
          imageVector = Icons.Rounded.Close,
          contentDescription = "Close player",
          tint = Color.White,
        )
      }
      Text(
        text = clip.displayName,
        style = MaterialTheme.typography.labelMedium,
        color = Color.White,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
      )
      IconButton(
        onClick = {
          val intent =
            Intent(Intent.ACTION_VIEW).apply {
              setDataAndType(clip.uri, "video/mp4")
              addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
          runCatching { context.startActivity(intent) }
        },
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
