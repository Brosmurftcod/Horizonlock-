package com.example.horizon.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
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
  mirrorFlip: Boolean,
  mirrorCenterLock: Boolean,
  smartEisEnabled: Boolean,
  focusTapOffset: Offset?,
  modifier: Modifier = Modifier,
) {
  val motion = rememberMotionSpecs()
  val focusScale = remember { Animatable(1.35f) }
  val focusAlpha = remember { Animatable(0f) }

  LaunchedEffect(focusTapOffset) {
    if (focusTapOffset != null) {
      focusScale.snapTo(1.38f)
      focusAlpha.snapTo(1f)
      focusScale.animateTo(1.0f, animationSpec = motion.pressSpring())
    } else {
      focusAlpha.animateTo(0f, animationSpec = motion.fluidSpring())
    }
  }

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

      // Mirror Mode: Precision Center-Lock Optical Target Brackets
      if (mirrorFlip && mirrorCenterLock) {
        val targetColor =
          if (telemetry.isCenterAligned) EmeraldLock else HorizonGold
        val boxHalfW = 46.dp.toPx()
        val boxHalfH = 62.dp.toPx()
        val cornerLen = 16.dp.toPx()
        val bracketStroke = 2.2.dp.toPx()

        drawLine(
          color = targetColor.copy(alpha = 0.45f),
          start = Offset(cx, cy - boxHalfH - 12.dp.toPx()),
          end = Offset(cx, cy - boxHalfH + 4.dp.toPx()),
          strokeWidth = 1.4.dp.toPx(),
          cap = StrokeCap.Round,
        )
        drawLine(
          color = targetColor.copy(alpha = 0.45f),
          start = Offset(cx, cy + boxHalfH - 4.dp.toPx()),
          end = Offset(cx, cy + boxHalfH + 12.dp.toPx()),
          strokeWidth = 1.4.dp.toPx(),
          cap = StrokeCap.Round,
        )

        val corners =
          listOf(
            Offset(cx - boxHalfW, cy - boxHalfH) to (1f to 1f),
            Offset(cx + boxHalfW, cy - boxHalfH) to (-1f to 1f),
            Offset(cx - boxHalfW, cy + boxHalfH) to (1f to -1f),
            Offset(cx + boxHalfW, cy + boxHalfH) to (-1f to -1f),
          )
        for ((pt, dir) in corners) {
          drawLine(
            color = targetColor.copy(alpha = 0.92f),
            start = pt,
            end = Offset(pt.x + dir.first * cornerLen, pt.y),
            strokeWidth = bracketStroke,
            cap = StrokeCap.Round,
          )
          drawLine(
            color = targetColor.copy(alpha = 0.92f),
            start = pt,
            end = Offset(pt.x, pt.y + dir.second * cornerLen),
            strokeWidth = bracketStroke,
            cap = StrokeCap.Round,
          )
        }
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
          drawLine(
            color = if (isLocked) HorizonGold.copy(alpha = 0.85f) else lockColor,
            start = Offset(cx, cy - tiltRadius - 6.dp.toPx()),
            end = Offset(cx, cy - tiltRadius + 6.dp.toPx()),
            strokeWidth = 2.5.dp.toPx(),
            cap = StrokeCap.Round,
          )
        }

        if (smartEisEnabled) {
          val eisDotDx = (telemetry.eisShiftXUv * 220f).dp.toPx()
          val eisDotDy = (-telemetry.eisShiftYUv * 220f).dp.toPx()
          drawCircle(
            color = EmeraldLock.copy(alpha = 0.85f),
            radius = 5.dp.toPx(),
            center = Offset(cx + eisDotDx, cy + eisDotDy),
            style = Stroke(width = 1.5.dp.toPx()),
          )
        }

        drawCircle(
          color = lockColor,
          radius = 3.dp.toPx(),
          center = Offset(cx, cy),
        )
      }

      // Tap-to-focus Liquid Glass optical bloom reticle
      if (focusTapOffset != null && focusAlpha.value > 0.01f) {
        val boxRadius = 28.dp.toPx() * focusScale.value
        drawCircle(
          color = CyanTelemetry.copy(alpha = 0.92f * focusAlpha.value),
          radius = boxRadius,
          center = focusTapOffset,
          style = Stroke(width = 1.8.dp.toPx()),
        )
        drawCircle(
          color = Color.White.copy(alpha = 0.25f * focusAlpha.value),
          radius = boxRadius * 0.78f,
          center = focusTapOffset,
          style = Stroke(width = 0.8.dp.toPx()),
        )
        drawCircle(
          color = CyanTelemetry.copy(alpha = 0.30f * focusAlpha.value),
          radius = 5.dp.toPx(),
          center = focusTapOffset,
        )
      }
    }
  }
}
