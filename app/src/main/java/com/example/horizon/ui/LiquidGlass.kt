package com.example.horizon.ui

import android.provider.Settings
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.example.ui.theme.GlassClearActiveFill
import com.example.ui.theme.GlassClearFill
import com.example.ui.theme.GlassElevatedFill
import com.example.ui.theme.GlassRegularFill
import com.example.ui.theme.GlassSpecularDim
import com.example.ui.theme.GlassSpecularHighlight
import com.example.ui.theme.GlassSpecularSoft
import com.example.ui.theme.GlassTopReflection

enum class GlassTier {
  CLEAR,
  REGULAR,
  ELEVATED,
}

@Immutable
data class MotionSpecs(val reducedMotion: Boolean) {
  fun <T> fluidSpring(): FiniteAnimationSpec<T> =
    if (reducedMotion) snap()
    else spring(dampingRatio = 0.78f, stiffness = 420f)

  fun <T> capsuleSpring(): FiniteAnimationSpec<T> =
    if (reducedMotion) snap()
    else spring(dampingRatio = 0.72f, stiffness = 470f)

  fun <T> pressSpring(): FiniteAnimationSpec<T> =
    if (reducedMotion) snap()
    else spring(dampingRatio = 0.65f, stiffness = 560f)

  fun <T> morphSpring(): FiniteAnimationSpec<T> =
    if (reducedMotion) snap()
    else spring(dampingRatio = 0.82f, stiffness = 380f)

  fun morphSizeSpring(): FiniteAnimationSpec<IntSize> =
    if (reducedMotion) snap()
    else spring(dampingRatio = 0.80f, stiffness = 400f)
}

@Composable
fun rememberMotionSpecs(): MotionSpecs {
  val context = LocalContext.current
  val reduced =
    remember(context) {
      val scale =
        runCatching {
          Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1.0f,
          )
        }.getOrDefault(1.0f)
      scale <= 0.05f
    }
  return remember(reduced) { MotionSpecs(reduced) }
}

/**
 * Core Liquid Glass surface modifier applying:
 * - Adaptive translucent smoked base fill (Clear / Regular / Elevated)
 * - Soft ambient depth shadow
 * - Optical top internal light refraction gradient
 * - Crisp diagonal Fresnel edge specular reflection that brightens interactively
 */
@Composable
fun Modifier.liquidGlass(
  shape: Shape = RoundedCornerShape(22.dp),
  tier: GlassTier = GlassTier.CLEAR,
  accentTint: Color? = null,
  isActive: Boolean = false,
  isPressed: Boolean = false,
  shadowElevation: Dp = if (tier == GlassTier.CLEAR) 6.dp else 14.dp,
): Modifier {
  val baseFill =
    when {
      accentTint != null && isActive -> accentTint.copy(alpha = if (tier == GlassTier.CLEAR) 0.24f else 0.28f)
      isActive -> GlassClearActiveFill
      tier == GlassTier.CLEAR -> GlassClearFill
      tier == GlassTier.REGULAR -> GlassRegularFill
      else -> GlassElevatedFill
    }

  val animatedFill by
    animateColorAsState(
      targetValue =
        if (isPressed) baseFill.copy(alpha = (baseFill.alpha + 0.14f).coerceAtMost(0.92f))
        else baseFill,
      animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
      label = "glass_fill",
    )

  val rimAlphaBoost =
    when {
      isPressed -> 1.45f
      isActive -> 1.2f
      else -> 1.0f
    }
  val topBorderColor =
    if (accentTint != null && isActive) {
      accentTint.copy(alpha = (0.72f * rimAlphaBoost).coerceAtMost(1f))
    } else {
      GlassSpecularHighlight.copy(alpha = (GlassSpecularHighlight.alpha * rimAlphaBoost).coerceAtMost(0.92f))
    }
  val midBorderColor =
    if (accentTint != null && isActive) accentTint.copy(alpha = 0.24f) else GlassSpecularSoft
  val bottomBorderColor = GlassSpecularDim

  val sheenAlpha = if (isPressed) 0.28f else if (isActive) 0.22f else 0.14f

  return this
    .shadow(
      elevation = shadowElevation,
      shape = shape,
      ambientColor = Color.Black.copy(alpha = 0.45f),
      spotColor = Color.Black.copy(alpha = 0.55f),
    )
    .clip(shape)
    .background(animatedFill)
    .drawWithContent {
      drawContent()
      // Subtle top optical specular reflection sheen mimicking curved liquid glass meniscus
      drawRect(
        brush =
          Brush.verticalGradient(
            0.0f to GlassTopReflection.copy(alpha = sheenAlpha),
            0.42f to Color.Transparent,
            0.88f to Color.Transparent,
            1.0f to Color.White.copy(alpha = 0.05f),
          )
      )
    }
    .border(
      width = 0.9.dp,
      brush =
        Brush.linearGradient(
          colors = listOf(topBorderColor, midBorderColor, bottomBorderColor),
          start = Offset.Zero,
          end = Offset(400f, 400f),
        ),
      shape = shape,
    )
}

/**
 * Interactive Clear Glass circular icon button with organic spring compression & lift.
 */
@Composable
fun LiquidGlassIconButton(
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
  enabled: Boolean = true,
  isActive: Boolean = false,
  accentColor: Color? = null,
  size: Dp = 48.dp,
  content: @Composable BoxScope.() -> Unit,
) {
  val motion = rememberMotionSpecs()
  val interactionSource = remember { MutableInteractionSource() }
  val pressed by interactionSource.collectIsPressedAsState()

  val scale by
    animateFloatAsState(
      targetValue =
        when {
          !enabled -> 0.96f
          pressed -> 0.89f
          isActive -> 1.03f
          else -> 1f
        },
      animationSpec = motion.pressSpring(),
      label = "glass_icon_scale",
    )

  Box(
    modifier =
      modifier
        .size(size)
        .minimumInteractiveComponentSize()
        .graphicsLayer {
          scaleX = scale
          scaleY = scale
          alpha = if (enabled) 1f else 0.48f
        }
        .liquidGlass(
          shape = CircleShape,
          tier = GlassTier.CLEAR,
          accentTint = accentColor,
          isActive = isActive,
          isPressed = pressed,
        )
        .clickable(
          interactionSource = interactionSource,
          indication = null,
          enabled = enabled,
          role = Role.Button,
          onClick = onClick,
        ),
    contentAlignment = Alignment.Center,
    content = content,
  )
}

/**
 * Interactive Clear Glass floating pill with responsive spring scaling & specular glow.
 */
@Composable
fun LiquidGlassPill(
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
  enabled: Boolean = true,
  isActive: Boolean = false,
  accentColor: Color? = null,
  tier: GlassTier = GlassTier.CLEAR,
  cornerRadius: Dp = 14.dp,
  content: @Composable BoxScope.() -> Unit,
) {
  val motion = rememberMotionSpecs()
  val interactionSource = remember { MutableInteractionSource() }
  val pressed by interactionSource.collectIsPressedAsState()

  val scale by
    animateFloatAsState(
      targetValue =
        when {
          !enabled -> 0.98f
          pressed -> 0.93f
          else -> 1f
        },
      animationSpec = motion.pressSpring(),
      label = "glass_pill_scale",
    )

  Box(
    modifier =
      modifier
        .graphicsLayer {
          scaleX = scale
          scaleY = scale
          alpha = if (enabled) 1f else 0.52f
        }
        .liquidGlass(
          shape = RoundedCornerShape(cornerRadius),
          tier = tier,
          accentTint = accentColor,
          isActive = isActive,
          isPressed = pressed,
        )
        .clickable(
          interactionSource = interactionSource,
          indication = null,
          enabled = enabled,
          role = Role.Button,
          onClick = onClick,
        ),
    contentAlignment = Alignment.Center,
    content = content,
  )
}

/**
 * Continuous gliding Liquid Glass capsule selector track.
 * The active indicator smoothly slides and stretches between items using spring physics.
 */
@Composable
fun <T> SlidingLiquidGlassTrack(
  items: List<T>,
  selectedItem: T?,
  onSelect: (T) -> Unit,
  modifier: Modifier = Modifier,
  enabled: Boolean = true,
  height: Dp = 40.dp,
  cornerRadius: Dp = 20.dp,
  accentForItem: (T) -> Color,
  itemTag: (T) -> String,
  itemContent: @Composable (item: T, selected: Boolean) -> Unit,
) {
  if (items.isEmpty()) return
  val motion = rememberMotionSpecs()
  val selectedIndex = items.indexOf(selectedItem).coerceAtLeast(0)

  BoxWithConstraints(
    modifier =
      modifier
        .fillMaxWidth()
        .height(height)
        .liquidGlass(
          shape = RoundedCornerShape(cornerRadius),
          tier = GlassTier.REGULAR,
          shadowElevation = 10.dp,
        )
        .padding(3.dp)
  ) {
    val slotWidth = maxWidth / items.size.coerceAtLeast(1)
    val indicatorOffset by
      animateDpAsState(
        targetValue = slotWidth * selectedIndex,
        animationSpec = motion.capsuleSpring(),
        label = "sliding_capsule_x",
      )
    val activeColor = accentForItem(items[selectedIndex])
    val indicatorTint by
      animateColorAsState(
        targetValue = activeColor,
        animationSpec = motion.fluidSpring(),
        label = "sliding_capsule_color",
      )

    // Gliding Liquid Glass active pill
    Box(
      modifier =
        Modifier.offset(x = indicatorOffset)
          .width(slotWidth)
          .fillMaxHeight()
          .liquidGlass(
            shape = RoundedCornerShape((cornerRadius - 3.dp).coerceAtLeast(8.dp)),
            tier = GlassTier.CLEAR,
            accentTint = indicatorTint,
            isActive = true,
            shadowElevation = 4.dp,
          )
    )

    Row(
      modifier = Modifier.fillMaxWidth().fillMaxHeight(),
      horizontalArrangement = Arrangement.SpaceEvenly,
      verticalAlignment = Alignment.CenterVertically,
    ) {
      items.forEach { item ->
        val isSelected = item == selectedItem
        val interactionSource = remember { MutableInteractionSource() }
        val pressed by interactionSource.collectIsPressedAsState()
        val pressScale by
          animateFloatAsState(
            targetValue = if (pressed) 0.93f else if (isSelected) 1.02f else 1.0f,
            animationSpec = motion.pressSpring(),
            label = "track_item_scale",
          )

        Box(
          modifier =
            Modifier.weight(1f)
              .fillMaxHeight()
              .graphicsLayer {
                scaleX = pressScale
                scaleY = pressScale
              }
              .clip(RoundedCornerShape((cornerRadius - 3.dp).coerceAtLeast(8.dp)))
              .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                onClick = { onSelect(item) },
              )
              .let { mod ->
                val tag = itemTag(item)
                if (tag.isNotEmpty()) mod.testTag(tag) else mod
              },
          contentAlignment = Alignment.Center,
        ) {
          itemContent(item, isSelected)
        }
      }
    }
  }
}
