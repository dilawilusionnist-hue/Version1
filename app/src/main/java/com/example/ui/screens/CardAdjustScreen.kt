package com.example.ui.screens

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.model.CardTransform
import com.example.ui.theme.ChampagneGold
import com.example.ui.theme.MutedText
import com.example.ui.theme.ObsidianBg
import com.example.ui.theme.ObsidianBorder
import com.example.ui.theme.ObsidianCard
import com.example.ui.theme.SilverText
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Displays the captured photo. When [isArmed] is false, overlays the draggable, resizable,
 * rotatable playing-card frame for quick alignment. Once confirmed ([isArmed] = true), the frame
 * disappears immediately and the clean photo waits silently for hardware Volume Down.
 */
@Composable
fun CardAdjustScreen(
  captureBitmap: Bitmap,
  isArmed: Boolean,
  initialTransform: CardTransform = CardTransform(),
  onRetake: () -> Unit,
  onConfirm: (CardTransform) -> Unit,
  onBackFromArmed: () -> Unit,
) {
  BackHandler {
    if (isArmed) onBackFromArmed() else onRetake()
  }

  val imageBitmap = remember(captureBitmap) { captureBitmap.asImageBitmap() }

  var centerX by remember(captureBitmap, initialTransform) { mutableFloatStateOf(initialTransform.centerX) }
  var centerY by remember(captureBitmap, initialTransform) { mutableFloatStateOf(initialTransform.centerY) }
  var widthNorm by remember(captureBitmap, initialTransform) { mutableFloatStateOf(initialTransform.widthNorm) }
  var rotationDegrees by remember(captureBitmap, initialTransform) { mutableFloatStateOf(initialTransform.rotationDegrees) }

  Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
    // Photo canvas + exact 1:1 normalized coordinate frame
    BoxWithConstraints(
      modifier = Modifier.fillMaxSize(),
      contentAlignment = Alignment.Center,
    ) {
      val density = LocalDensity.current
      val containerWidthPx = with(density) { maxWidth.toPx() }
      val containerHeightPx = with(density) { maxHeight.toPx() }

      val bmpW = captureBitmap.width.toFloat().coerceAtLeast(1f)
      val bmpH = captureBitmap.height.toFloat().coerceAtLeast(1f)
      val fitScale = min(containerWidthPx / bmpW, containerHeightPx / bmpH)
      val renderedWidthPx = bmpW * fitScale
      val renderedHeightPx = bmpH * fitScale

      val renderedWidthDp = with(density) { renderedWidthPx.toDp() }
      val renderedHeightDp = with(density) { renderedHeightPx.toDp() }

      Box(
        modifier =
          Modifier
            .size(width = renderedWidthDp, height = renderedHeightDp)
            .then(
              if (!isArmed) {
                Modifier.pointerInput(renderedWidthPx, renderedHeightPx) {
                  detectTransformGestures { _, pan, zoom, rotation ->
                    centerX = (centerX + pan.x / renderedWidthPx).coerceIn(0.05f, 0.95f)
                    centerY = (centerY + pan.y / renderedHeightPx).coerceIn(0.05f, 0.95f)
                    widthNorm = (widthNorm * zoom).coerceIn(0.09f, 0.85f)
                    rotationDegrees = (rotationDegrees + rotation) % 360f
                  }
                }
              } else {
                Modifier
              },
            ),
      ) {
        Image(
          bitmap = imageBitmap,
          contentDescription = "Captured spectator photo",
          contentScale = ContentScale.Fit,
          modifier = Modifier.fillMaxSize(),
        )

        if (!isArmed) {
          val cardWidthPx = widthNorm * renderedWidthPx
          val cardHeightPx = cardWidthPx / CardTransform.CARD_ASPECT_RATIO
          val cardWidthDp = with(density) { cardWidthPx.toDp() }
          val cardHeightDp = with(density) { cardHeightPx.toDp() }

          val offsetX = (centerX * renderedWidthPx - cardWidthPx / 2f).roundToInt()
          val offsetY = (centerY * renderedHeightPx - cardHeightPx / 2f).roundToInt()

          Box(
            modifier =
              Modifier
                .offset { IntOffset(offsetX, offsetY) }
                .size(width = cardWidthDp, height = cardHeightDp)
                .graphicsLayer { rotationZ = rotationDegrees }
                .testTag("card_alignment_frame"),
          ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
              val corner = size.width * 0.065f
              // Subtle translucent fill
              drawRoundRect(
                color = ChampagneGold.copy(alpha = 0.14f),
                cornerRadius = CornerRadius(corner, corner),
              )
              // Main frame outline
              drawRoundRect(
                color = ChampagneGold,
                cornerRadius = CornerRadius(corner, corner),
                style = Stroke(width = 2.5.dp.toPx()),
              )
              // Crisp inner guide border
              val inset = 5.dp.toPx()
              drawRoundRect(
                color = Color.White.copy(alpha = 0.45f),
                topLeft = Offset(inset, inset),
                size = Size(size.width - inset * 2f, size.height - inset * 2f),
                cornerRadius = CornerRadius(corner * 0.7f, corner * 0.7f),
                style = Stroke(width = 1.dp.toPx()),
              )
              // Small center crosshair
              val cx = size.width / 2f
              val cy = size.height / 2f
              val arm = 8.dp.toPx()
              drawLine(
                color = ChampagneGold.copy(alpha = 0.8f),
                start = Offset(cx - arm, cy),
                end = Offset(cx + arm, cy),
                strokeWidth = 1.5.dp.toPx(),
              )
              drawLine(
                color = ChampagneGold.copy(alpha = 0.8f),
                start = Offset(cx, cy - arm),
                end = Offset(cx, cy + arm),
                strokeWidth = 1.5.dp.toPx(),
              )
            }
          }
        }
      }
    }

    // Adjustment controls dock (disappears completely once confirmed / armed)
    if (!isArmed) {
      Surface(
        shape = RoundedCornerShape(22.dp),
        color = ObsidianCard.copy(alpha = 0.90f),
        border = BorderStroke(1.dp, ObsidianBorder),
        modifier =
          Modifier
            .align(Alignment.BottomCenter)
            .padding(horizontal = 16.dp, vertical = 20.dp)
            .widthIn(max = 520.dp)
            .fillMaxWidth(),
      ) {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
          Text(
            text = "Drag, pinch & twist frame over the card",
            style = MaterialTheme.typography.bodyMedium,
            color = MutedText,
          )
          Spacer(modifier = Modifier.height(6.dp))

          // Fine one-handed Size slider
          Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
              text = "Size",
              style = MaterialTheme.typography.labelSmall,
              color = SilverText,
              modifier = Modifier.width(46.dp),
            )
            Slider(
              value = widthNorm,
              onValueChange = { widthNorm = it },
              valueRange = 0.09f..0.75f,
              colors =
                SliderDefaults.colors(
                  thumbColor = ChampagneGold,
                  activeTrackColor = ChampagneGold,
                  inactiveTrackColor = ObsidianBorder,
                ),
              modifier = Modifier.weight(1f).height(34.dp),
            )
          }

          // Fine one-handed Angle slider
          Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
              text = "Angle",
              style = MaterialTheme.typography.labelSmall,
              color = SilverText,
              modifier = Modifier.width(46.dp),
            )
            Slider(
              value = ((rotationDegrees + 180f) % 360f + 360f) % 360f - 180f,
              onValueChange = { rotationDegrees = it },
              valueRange = -180f..180f,
              colors =
                SliderDefaults.colors(
                  thumbColor = ChampagneGold,
                  activeTrackColor = ChampagneGold,
                  inactiveTrackColor = ObsidianBorder,
                ),
              modifier = Modifier.weight(1f).height(34.dp),
            )
          }

          Spacer(modifier = Modifier.height(8.dp))

          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
          ) {
            OutlinedButton(
              onClick = onRetake,
              border = BorderStroke(1.dp, ObsidianBorder),
              modifier = Modifier.weight(1f).height(48.dp).testTag("frame_retake_button"),
            ) {
              Icon(
                imageVector = Icons.Rounded.Refresh,
                contentDescription = null,
                tint = SilverText,
                modifier = Modifier.size(18.dp),
              )
              Spacer(modifier = Modifier.width(6.dp))
              Text(stringResource(R.string.retake_photo), color = SilverText)
            }

            Button(
              onClick = {
                onConfirm(
                  CardTransform(
                    centerX = centerX,
                    centerY = centerY,
                    widthNorm = widthNorm,
                    rotationDegrees = rotationDegrees,
                  ),
                )
              },
              colors =
                ButtonDefaults.buttonColors(
                  containerColor = ChampagneGold,
                  contentColor = ObsidianBg,
                ),
              modifier = Modifier.weight(1f).height(48.dp).testTag("frame_confirm_button"),
            ) {
              Icon(
                imageVector = Icons.Rounded.Check,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
              )
              Spacer(modifier = Modifier.width(6.dp))
              Text(stringResource(R.string.confirm_frame))
            }
          }
        }
      }
    }
  }
}
