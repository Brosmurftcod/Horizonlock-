package com.example.horizon.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.unit.dp
import com.example.horizon.HorizonMode
import com.example.horizon.SensorTelemetry
import com.example.ui.theme.CyanTelemetry
import com.example.ui.theme.EmeraldLock
import com.example.ui.theme.HorizonGold
import kotlin.math.abs

@Composable
fun HorizonHudOverlay(
  telemetry: SensorTelemetry,
  horizonMode: HorizonMode,
  showRuleOfThirds: Boolean,
  showHorizonHud: Boolean,
  focusTapOffset: Offset?,
  modifier: Modifier = Modifier,
) {
  Box(modifier = modifier.fillMaxSize()) {
    Canvas(modifier = Modifier.fillMaxSize()) {
      val w = size.width
      val h = size.height
      val cx = w / 2f
      val cy = h / 2f

      if (showRuleOfThirds) {
        val gridColor = Color.White.copy(alpha = 0.14f)
        val stroke = 1.dp.toPx()
        drawLine(gridColor, Offset(w / 3f, 0f), Offset(w / 3f, h), strokeWidth = stroke)
        drawLine(gridColor, Offset(2f * w / 3f, 0f), Offset(2f * w / 3f, h), strokeWidth = stroke)
        drawLine(gridColor, Offset(0f, h / 3f), Offset(w, h / 3f), strokeWidth = stroke)
        drawLine(gridColor, Offset(0f, 2f * h / 3f), Offset(w, 2f * h / 3f), strokeWidth = stroke)
      }

      if (showHorizonHud) {
        val isLocked = horizonMode != HorizonMode.OFF
        val lockColor =
          when {
            horizonMode == HorizonMode.LOCK_360 -> CyanTelemetry
            horizonMode == HorizonMode.LEVEL_45 -> HorizonGold
            abs(telemetry.rawRollDeg) < 1.5f -> EmeraldLock
            else -> Color.White.copy(alpha = 0.7f)
          }

        // Fixed locked-horizon horizontal reference ticks (always level!)
        val innerGap = 24.dp.toPx()
        val wingLen = 44.dp.toPx()
        val fixedStroke = 2.dp.toPx()
        drawLine(
          color = lockColor,
          start = Offset(cx - innerGap - wingLen, cy),
          end = Offset(cx - innerGap, cy),
          strokeWidth = fixedStroke,
          cap = StrokeCap.Round,
        )
        drawLine(
          color = lockColor,
          start = Offset(cx + innerGap, cy),
          end = Offset(cx + innerGap + wingLen, cy),
          strokeWidth = fixedStroke,
          cap = StrokeCap.Round,
        )

        // Subtle physical phone tilt indicator rotating to show how hard the phone is spinning
        // while the actual video horizon remains locked flat
        rotate(degrees = -telemetry.rawRollDeg, pivot = Offset(cx, cy)) {
          val tiltRadius = 56.dp.toPx()
          drawCircle(
            color = Color.White.copy(alpha = 0.18f),
            radius = tiltRadius,
            center = Offset(cx, cy),
            style =
              Stroke(
                width = 1.2.dp.toPx(),
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 10f), 0f),
              ),
          )
          // Top phone-body tick
          drawLine(
            color = if (isLocked) HorizonGold.copy(alpha = 0.85f) else lockColor,
            start = Offset(cx, cy - tiltRadius - 6.dp.toPx()),
            end = Offset(cx, cy - tiltRadius + 6.dp.toPx()),
            strokeWidth = 2.5.dp.toPx(),
            cap = StrokeCap.Round,
          )
        }

        // Center crosshair dot
        drawCircle(
          color = lockColor,
          radius = 3.dp.toPx(),
          center = Offset(cx, cy),
        )
      }

      // Tap-to-focus reticle
      if (focusTapOffset != null) {
        val boxRadius = 28.dp.toPx()
        drawCircle(
          color = CyanTelemetry,
          radius = boxRadius,
          center = focusTapOffset,
          style = Stroke(width = 2.dp.toPx()),
        )
        drawCircle(
          color = CyanTelemetry.copy(alpha = 0.25f),
          radius = 6.dp.toPx(),
          center = focusTapOffset,
        )
      }
    }
  }
}
