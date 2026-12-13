package com.example.ui.screens

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.ZoomIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.example.R
import com.example.instagram.FacebookPublishState
import com.example.instagram.InstagramPublishState
import com.example.magic.InspectZoneType
import com.example.magic.RealismReport
import com.example.magic.RealismVerdict
import com.example.model.DetectedCardQuad
import com.example.model.GalleryPhoto
import com.example.model.PipelineTimings
import com.example.model.PointF2D
import com.example.model.ProcessingProgressStage
import com.example.ui.theme.ChampagneGold
import com.example.ui.theme.MindPrintPurple
import com.example.ui.theme.MindPrintPurpleBorder
import com.example.ui.theme.MindPrintPurpleBright
import com.example.ui.theme.MutedText
import com.example.ui.theme.ObsidianBg
import com.example.ui.theme.ObsidianBorder
import com.example.ui.theme.ObsidianCard
import com.example.ui.theme.ObsidianSurface
import com.example.ui.theme.SilverText
import java.io.File
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

@Composable
fun AfterUnlockBackgroundScreen(
  afterUnlockBackgroundPath: String?,
  fallbackLockBackgroundPath: String?,
  onTap: () -> Unit,
  onBackToHome: () -> Unit,
) {
  BackHandler { onBackToHome() }

  val resolvedPath =
    when {
      afterUnlockBackgroundPath != null && File(afterUnlockBackgroundPath).exists() ->
        afterUnlockBackgroundPath
      fallbackLockBackgroundPath != null && File(fallbackLockBackgroundPath).exists() ->
        fallbackLockBackgroundPath
      else -> null
    }

  Box(
    modifier =
      Modifier
        .fillMaxSize()
        .background(Color.Black)
        .pointerInput(resolvedPath) {
          detectTapGestures(onTap = { onTap() })
        }
        .testTag("after_unlock_background_screen"),
  ) {
    if (resolvedPath != null) {
      AsyncImage(
        model = File(resolvedPath),
        contentDescription = "After unlock background",
        contentScale = ContentScale.Crop,
        modifier = Modifier.fillMaxSize(),
      )
    } else {
      Image(
        painter = painterResource(id = R.drawable.img_default_wallpaper),
        contentDescription = "After unlock background",
        contentScale = ContentScale.Crop,
        modifier = Modifier.fillMaxSize(),
      )
    }
  }
}

@Composable
fun DetectingCardScreen(
  progressStage: ProcessingProgressStage,
  subtitle: String = "",
  onCancel: () -> Unit,
) {
  BackHandler { onCancel() }

  val title =
    when (progressStage) {
      ProcessingProgressStage.DETECTING -> stringResource(R.string.detecting_card_title)
      ProcessingProgressStage.REPLACING -> stringResource(R.string.stage_replacing_title)
      ProcessingProgressStage.FINISHING -> stringResource(R.string.stage_finishing_title)
    }

  Box(
    modifier = Modifier.fillMaxSize().background(ObsidianBg).testTag("detecting_card_screen"),
    contentAlignment = Alignment.Center,
  ) {
    Column(
      horizontalAlignment = Alignment.CenterHorizontally,
      modifier = Modifier.padding(32.dp),
    ) {
      CircularProgressIndicator(
        color = ChampagneGold,
        strokeWidth = 3.dp,
        modifier = Modifier.size(44.dp),
      )
      Spacer(modifier = Modifier.height(20.dp))
      Text(
        text = title,
        style = MaterialTheme.typography.titleMedium,
        color = SilverText,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.testTag("processing_stage_label"),
      )
      if (subtitle.isNotBlank()) {
        Spacer(modifier = Modifier.height(6.dp))
        Text(
          text = subtitle,
          style = MaterialTheme.typography.bodyMedium,
          color = MutedText,
          textAlign = TextAlign.Center,
        )
      }
      Spacer(modifier = Modifier.height(14.dp))
      Row(
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        for (step in ProcessingProgressStage.entries) {
          val active = step == progressStage
          val completed = step.ordinal < progressStage.ordinal
          Surface(
            shape = RoundedCornerShape(50),
            color =
              when {
                active -> ChampagneGold.copy(alpha = 0.22f)
                completed -> Color(0xFF22C55E).copy(alpha = 0.16f)
                else -> ObsidianCard
              },
            border =
              BorderStroke(
                width = 1.dp,
                color =
                  when {
                    active -> ChampagneGold
                    completed -> Color(0xFF22C55E).copy(alpha = 0.65f)
                    else -> ObsidianBorder
                  },
              ),
          ) {
            Text(
              text = step.label,
              fontSize = 11.sp,
              fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
              color =
                when {
                  active -> ChampagneGold
                  completed -> Color(0xFF22C55E)
                  else -> MutedText
                },
              modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            )
          }
        }
      }
    }
  }
}

@Composable
fun DetectionFailedScreen(
  message: String,
  statusMessage: String? = null,
  onClearStatus: () -> Unit = {},
  onLongPressDebug: () -> Unit = {},
  onShareDebugPack: () -> Unit = {},
  onAdjustCorners: (() -> Unit)? = null,
  onRetake: () -> Unit,
  onBackToHome: () -> Unit,
) {
  BackHandler { onRetake() }

  var showHiddenDebugShare by remember { mutableStateOf(false) }

  LaunchedEffect(statusMessage) {
    if (statusMessage != null) {
      delay(3000)
      onClearStatus()
    }
  }

  Box(
    modifier =
      Modifier
        .fillMaxSize()
        .background(ObsidianBg)
        .pointerInput(Unit) {
          detectTapGestures(
            onLongPress = {
              showHiddenDebugShare = !showHiddenDebugShare
              onLongPressDebug()
            },
          )
        }
        .padding(24.dp)
        .testTag("detection_failed_screen"),
    contentAlignment = Alignment.Center,
  ) {
    Surface(
      shape = RoundedCornerShape(24.dp),
      color = ObsidianCard,
      border = BorderStroke(1.dp, ObsidianBorder),
      modifier = Modifier.widthIn(max = 420.dp).fillMaxWidth(),
    ) {
      Column(
        modifier = Modifier.padding(26.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
      ) {
        Icon(
          imageVector = Icons.Rounded.ErrorOutline,
          contentDescription = null,
          tint = Color(0xFFEF4444),
          modifier = Modifier.size(46.dp),
        )
        Spacer(modifier = Modifier.height(14.dp))
        Text(
          text = stringResource(R.string.detection_failed_title),
          style = MaterialTheme.typography.titleLarge,
          color = SilverText,
          textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
          text = message,
          style = MaterialTheme.typography.bodyMedium,
          color = MutedText,
          textAlign = TextAlign.Center,
          modifier = Modifier.testTag("detection_failed_message"),
        )
        Spacer(modifier = Modifier.height(24.dp))
        Button(
          onClick = onRetake,
          colors =
            ButtonDefaults.buttonColors(
              containerColor = ChampagneGold,
              contentColor = ObsidianBg,
            ),
          shape = RoundedCornerShape(14.dp),
          modifier = Modifier.fillMaxWidth().height(52.dp).testTag("detection_failed_retake_button"),
        ) {
          Icon(
            imageVector = Icons.Rounded.CameraAlt,
            contentDescription = null,
            modifier = Modifier.size(20.dp),
          )
          Spacer(modifier = Modifier.width(8.dp))
          Text(
            text = stringResource(R.string.action_retake),
            fontWeight = FontWeight.SemiBold,
          )
        }
        Spacer(modifier = Modifier.height(10.dp))
        if (onAdjustCorners != null) {
          OutlinedButton(
            onClick = onAdjustCorners,
            border = BorderStroke(1.dp, ChampagneGold.copy(alpha = 0.6f)),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth().height(50.dp).testTag("detection_failed_adjust_corners_button"),
          ) {
            Icon(
              imageVector = Icons.Rounded.Tune,
              contentDescription = null,
              tint = ChampagneGold,
              modifier = Modifier.size(18.dp),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
              text = stringResource(R.string.manual_corners_adjust_action),
              color = ChampagneGold,
              fontWeight = FontWeight.Medium,
            )
          }
          Spacer(modifier = Modifier.height(10.dp))
        }
        OutlinedButton(
          onClick = onBackToHome,
          border = BorderStroke(1.dp, Color.Transparent),
          modifier = Modifier.fillMaxWidth().height(48.dp).testTag("detection_failed_home_button"),
        ) {
          Text(text = "Home", color = MutedText)
        }
        if (showHiddenDebugShare) {
          Spacer(modifier = Modifier.height(8.dp))
          OutlinedButton(
            onClick = onShareDebugPack,
            border = BorderStroke(1.dp, ChampagneGold.copy(alpha = 0.45f)),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth().height(48.dp).testTag("share_debug_pack_button"),
          ) {
            Icon(
              imageVector = Icons.Rounded.Share,
              contentDescription = stringResource(R.string.share_debug_pack),
              tint = ChampagneGold,
              modifier = Modifier.size(16.dp),
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
              text = stringResource(R.string.share_debug_pack),
              color = ChampagneGold,
              fontSize = 12.sp,
            )
          }
        }
      }
    }

    if (statusMessage != null) {
      Surface(
        shape = RoundedCornerShape(50),
        color = ObsidianCard.copy(alpha = 0.94f),
        border = BorderStroke(1.dp, ChampagneGold.copy(alpha = 0.5f)),
        modifier =
          Modifier
            .align(Alignment.BottomCenter)
            .navigationBarsPadding()
            .padding(bottom = 24.dp)
            .testTag("detection_failed_debug_status"),
      ) {
        Text(
          text = statusMessage,
          color = SilverText,
          fontSize = 12.sp,
          modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
      }
    }
  }
}

/**
 * Interactive 4-corner adjustment fallback screen so card capture never hits a dead-end.
 * Dragging any handle shows a 2.5x zoom loupe in the opposite upper corner for exact placement.
 */
@Composable
fun ManualCornerAdjustScreen(
  captureBitmap: Bitmap,
  initialQuad: DetectedCardQuad,
  reason: String,
  onConfirm: (DetectedCardQuad) -> Unit,
  onRetake: () -> Unit,
  onBackToHome: () -> Unit,
) {
  BackHandler { onRetake() }

  val imageBitmap = remember(captureBitmap) { captureBitmap.asImageBitmap() }
  val photoAspect =
    remember(captureBitmap) {
      (captureBitmap.width.toFloat() / captureBitmap.height.coerceAtLeast(1).toFloat()).coerceIn(0.4f, 2.2f)
    }

  var corners by remember(initialQuad) {
    mutableStateOf(
      listOf(
        initialQuad.topLeft,
        initialQuad.topRight,
        initialQuad.bottomRight,
        initialQuad.bottomLeft,
      ),
    )
  }
  var activeHandleIdx by remember { mutableIntStateOf(-1) }
  var canvasSize by remember { mutableStateOf(IntSize.Zero) }
  var invalidWarning by remember { mutableStateOf(false) }

  val currentQuad =
    remember(corners) {
      DetectedCardQuad(
        topLeft = corners[0],
        topRight = corners[1],
        bottomRight = corners[2],
        bottomLeft = corners[3],
      )
    }

  val cornerLabels = listOf("TL", "TR", "BR", "BL")
  val density = LocalDensity.current
  val handleSizeDp = 48.dp
  val handleHalfPx = with(density) { (handleSizeDp / 2).toPx() }

  Column(
    modifier =
      Modifier
        .fillMaxSize()
        .background(ObsidianBg)
        .statusBarsPadding()
        .navigationBarsPadding()
        .testTag("manual_corner_adjust_screen"),
  ) {
    // Top bar
    Row(
      modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      IconButton(
        onClick = onBackToHome,
        modifier = Modifier.size(48.dp).testTag("manual_corners_back_button"),
      ) {
        Icon(
          imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
          contentDescription = "Back",
          tint = SilverText,
        )
      }
      Column(modifier = Modifier.weight(1f).padding(horizontal = 6.dp)) {
        Text(
          text = stringResource(R.string.manual_corners_title),
          style = MaterialTheme.typography.titleMedium,
          color = SilverText,
          fontWeight = FontWeight.SemiBold,
        )
        Text(
          text = reason.ifBlank { stringResource(R.string.manual_corners_subtitle) },
          style = MaterialTheme.typography.bodySmall,
          color = MutedText,
          maxLines = 2,
        )
      }
      TextButton(
        onClick = {
          corners = listOf(initialQuad.topLeft, initialQuad.topRight, initialQuad.bottomRight, initialQuad.bottomLeft)
          invalidWarning = false
        },
        modifier = Modifier.heightIn(min = 48.dp).testTag("manual_corners_reset_button"),
      ) {
        Icon(
          imageVector = Icons.Rounded.RestartAlt,
          contentDescription = stringResource(R.string.manual_corners_reset),
          tint = ChampagneGold,
          modifier = Modifier.size(18.dp),
        )
        Spacer(modifier = Modifier.width(4.dp))
        Text(text = stringResource(R.string.manual_corners_reset), color = ChampagneGold, fontSize = 13.sp)
      }
    }

    // Center interactive canvas
    Box(
      modifier =
        Modifier
          .weight(1f)
          .fillMaxWidth()
          .padding(horizontal = 14.dp, vertical = 6.dp),
      contentAlignment = Alignment.Center,
    ) {
      Box(
        modifier =
          Modifier
            .aspectRatio(photoAspect)
            .clip(RoundedCornerShape(14.dp))
            .background(Color.Black)
            .onSizeChanged { canvasSize = it },
      ) {
        Image(
          bitmap = imageBitmap,
          contentDescription = stringResource(R.string.manual_corners_title),
          contentScale = ContentScale.FillBounds,
          modifier = Modifier.fillMaxSize(),
        )

        if (canvasSize.width > 0 && canvasSize.height > 0) {
          val wPx = canvasSize.width.toFloat()
          val hPx = canvasSize.height.toFloat()

          Canvas(modifier = Modifier.fillMaxSize()) {
            val pts = corners.map { Offset(it.x * size.width, it.y * size.height) }
            val quadPath = Path().apply {
              moveTo(pts[0].x, pts[0].y)
              lineTo(pts[1].x, pts[1].y)
              lineTo(pts[2].x, pts[2].y)
              lineTo(pts[3].x, pts[3].y)
              close()
            }
            val outerDimPath = Path().apply {
              addRect(androidx.compose.ui.geometry.Rect(0f, 0f, size.width, size.height))
              addPath(quadPath)
              fillType = androidx.compose.ui.graphics.PathFillType.EvenOdd
            }
            drawPath(outerDimPath, color = Color.Black.copy(alpha = 0.42f))
            drawPath(
              path = quadPath,
              color = ChampagneGold,
              style = Stroke(width = 2.6.dp.toPx(), cap = StrokeCap.Round),
            )
            // Subtle crosshair diagonals to verify 5:7 perspective alignment
            drawLine(
              color = ChampagneGold.copy(alpha = 0.32f),
              start = pts[0],
              end = pts[2],
              strokeWidth = 1.dp.toPx(),
              pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 10f)),
            )
            drawLine(
              color = ChampagneGold.copy(alpha = 0.32f),
              start = pts[1],
              end = pts[3],
              strokeWidth = 1.dp.toPx(),
              pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 10f)),
            )
          }

          corners.forEachIndexed { idx, pt ->
            val isDraggingThis = activeHandleIdx == idx
            val cxPx = pt.x * wPx
            val cyPx = pt.y * hPx
            Box(
              modifier =
                Modifier
                  .offset {
                    IntOffset(
                      (cxPx - handleHalfPx).roundToInt(),
                      (cyPx - handleHalfPx).roundToInt(),
                    )
                  }
                  .size(handleSizeDp)
                  .pointerInput(idx, canvasSize) {
                    detectDragGestures(
                      onDragStart = {
                        activeHandleIdx = idx
                        invalidWarning = false
                      },
                      onDragEnd = { activeHandleIdx = -1 },
                      onDragCancel = { activeHandleIdx = -1 },
                      onDrag = { change, dragAmount ->
                        change.consume()
                        val wF = canvasSize.width.coerceAtLeast(1).toFloat()
                        val hF = canvasSize.height.coerceAtLeast(1).toFloat()
                        val updated = corners.toMutableList()
                        val cur = updated[idx]
                        updated[idx] =
                          PointF2D(
                            x = (cur.x + dragAmount.x / wF).coerceIn(0.01f, 0.99f),
                            y = (cur.y + dragAmount.y / hF).coerceIn(0.01f, 0.99f),
                          )
                        corners = updated
                      },
                    )
                  }
                  .testTag("manual_corner_handle_${cornerLabels[idx].lowercase()}"),
              contentAlignment = Alignment.Center,
            ) {
              Box(
                modifier =
                  Modifier
                    .size(if (isDraggingThis) 30.dp else 24.dp)
                    .clip(CircleShape)
                    .background(if (isDraggingThis) ChampagneGold else Color.Black.copy(alpha = 0.72f))
                    .border(
                      width = 2.dp,
                      color = if (isDraggingThis) Color.White else ChampagneGold,
                      shape = CircleShape,
                    ),
                contentAlignment = Alignment.Center,
              ) {
                Text(
                  text = cornerLabels[idx],
                  fontSize = 9.sp,
                  fontWeight = FontWeight.Bold,
                  color = if (isDraggingThis) ObsidianBg else ChampagneGold,
                )
              }
            }
          }

          // Active corner 2.5x zoom loupe on the opposite top side so finger never covers it
          if (activeHandleIdx in 0..3) {
            val activePt = corners[activeHandleIdx]
            val loupeAlign = if (activePt.x < 0.5f) Alignment.TopEnd else Alignment.TopStart
            Box(
              modifier =
                Modifier
                  .align(loupeAlign)
                  .padding(12.dp)
                  .size(104.dp)
                  .clip(CircleShape)
                  .background(ObsidianCard)
                  .border(2.dp, ChampagneGold, CircleShape)
                  .clipToBounds(),
            ) {
              Canvas(modifier = Modifier.fillMaxSize()) {
                val cropHalfW = (captureBitmap.width * 0.10f).roundToInt().coerceIn(24, captureBitmap.width / 2)
                val cropHalfH = (captureBitmap.height * 0.10f).roundToInt().coerceIn(24, captureBitmap.height / 2)
                val cropRadius = minOf(cropHalfW, cropHalfH)
                val px = (activePt.x * captureBitmap.width).roundToInt().coerceIn(0, captureBitmap.width - 1)
                val py = (activePt.y * captureBitmap.height).roundToInt().coerceIn(0, captureBitmap.height - 1)
                val sx0 = (px - cropRadius).coerceIn(0, (captureBitmap.width - cropRadius * 2).coerceAtLeast(0))
                val sy0 = (py - cropRadius).coerceIn(0, (captureBitmap.height - cropRadius * 2).coerceAtLeast(0))
                val sw = (cropRadius * 2).coerceAtMost(captureBitmap.width - sx0).coerceAtLeast(1)
                val sh = (cropRadius * 2).coerceAtMost(captureBitmap.height - sy0).coerceAtLeast(1)
                drawImage(
                  image = imageBitmap,
                  srcOffset = IntOffset(sx0, sy0),
                  srcSize = IntSize(sw, sh),
                  dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()),
                )
                val targetX = ((px - sx0).toFloat() / sw.toFloat()) * size.width
                val targetY = ((py - sy0).toFloat() / sh.toFloat()) * size.height
                drawLine(ChampagneGold, Offset(targetX - 16f, targetY), Offset(targetX + 16f, targetY), strokeWidth = 2f)
                drawLine(ChampagneGold, Offset(targetX, targetY - 16f), Offset(targetX, targetY + 16f), strokeWidth = 2f)
              }
            }
          }
        }
      }
    }

    if (invalidWarning) {
      Text(
        text = stringResource(R.string.manual_corners_invalid_quad),
        color = Color(0xFFEF4444),
        style = MaterialTheme.typography.bodySmall,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp),
      )
    }

    // Bottom actions
    Row(
      modifier =
        Modifier
          .fillMaxWidth()
          .padding(horizontal = 16.dp, vertical = 14.dp),
      horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      OutlinedButton(
        onClick = onRetake,
        border = BorderStroke(1.dp, ObsidianBorder),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.weight(1f).height(52.dp).testTag("manual_corners_retake_button"),
      ) {
        Icon(
          imageVector = Icons.Rounded.CameraAlt,
          contentDescription = null,
          tint = SilverText,
          modifier = Modifier.size(18.dp),
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text(text = stringResource(R.string.action_retake), color = SilverText, fontWeight = FontWeight.Medium)
      }
      Button(
        onClick = {
          if (currentQuad.isValidConvexQuad()) {
            invalidWarning = false
            onConfirm(currentQuad)
          } else {
            invalidWarning = true
          }
        },
        colors = ButtonDefaults.buttonColors(containerColor = ChampagneGold, contentColor = ObsidianBg),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.weight(1.4f).height(52.dp).testTag("manual_corners_confirm_button"),
      ) {
        Icon(
          imageVector = Icons.Rounded.Check,
          contentDescription = null,
          modifier = Modifier.size(20.dp),
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
          text = stringResource(R.string.manual_corners_use_button),
          fontWeight = FontWeight.SemiBold,
        )
      }
    }
  }
}

/**
 * Displays the clean silent captured photo with zero UI clutter while waiting for hardware
 * Volume Down to enter blackout mode.
 */
@Composable
fun ArmedPhotoScreen(
  captureBitmap: Bitmap,
  onBackToHome: () -> Unit,
) {
  BackHandler { onBackToHome() }

  val imageBitmap = remember(captureBitmap) { captureBitmap.asImageBitmap() }

  Box(
    modifier = Modifier.fillMaxSize().background(Color.Black).testTag("armed_photo_screen"),
    contentAlignment = Alignment.Center,
  ) {
    Image(
      bitmap = imageBitmap,
      contentDescription = "Captured photo",
      contentScale = ContentScale.Crop,
      modifier = Modifier.fillMaxSize(),
    )
  }
}

@Composable
fun ResultScreen(
  photo: GalleryPhoto,
  timings: PipelineTimings?,
  statusMessage: String?,
  realismReport: RealismReport? = null,
  minimumScore: Int = 95,
  savedByGate: Boolean = true,
  onlineModeEnabled: Boolean = false,
  postToFacebookPage: Boolean = false,
  instagramConfigured: Boolean = false,
  facebookConfigured: Boolean = false,
  instagramPublishState: InstagramPublishState = InstagramPublishState.Idle,
  facebookPublishState: FacebookPublishState = FacebookPublishState.Idle,
  onClearStatus: () -> Unit,
  onPublishToInstagram: (GalleryPhoto) -> Unit = {},
  onReconnect: () -> Unit = {},
  onOpenFacebookPostUrl: (String) -> Unit = {},
  onShareToInstagramFeed: (GalleryPhoto) -> Unit = {},
  onShareToInstagramStory: (GalleryPhoto) -> Unit = {},
  onShareToFacebook: (GalleryPhoto) -> Unit = {},
  onSaveAndShare: (GalleryPhoto) -> Unit,
  onExportDebugImages: () -> Unit = {},
  onShareDebugPack: () -> Unit = {},
  onRetake: () -> Unit,
  onOpenGallery: () -> Unit,
  onBackToHome: () -> Unit,
) {
  BackHandler { onBackToHome() }

  LaunchedEffect(statusMessage) {
    if (statusMessage != null) {
      delay(2400)
      onClearStatus()
    }
  }

  var scale by remember(photo.id) { mutableFloatStateOf(1f) }
  var offset by remember(photo.id) { mutableStateOf(Offset.Zero) }
  var showControls by remember(photo.id) { mutableStateOf(true) }
  var showHiddenDebugShare by remember(photo.id) { mutableStateOf(false) }
  var showRealismDetails by remember(photo.id) { mutableStateOf(false) }
  var inspectMode by remember(photo.id) { mutableStateOf(false) }
  var flickerEnabled by remember(photo.id) { mutableStateOf(false) }
  var showHeatmap by remember(photo.id) { mutableStateOf(false) }
  var selectedZone by remember(photo.id) { mutableStateOf(InspectZoneType.THUMB_EDGE) }
  var inspectShowOriginal by remember(photo.id) { mutableStateOf(false) }
  var flickerPhaseOriginal by remember(photo.id) { mutableStateOf(false) }

  LaunchedEffect(flickerEnabled, inspectMode) {
    if (flickerEnabled && inspectMode) {
      while (true) {
        delay(145L)
        flickerPhaseOriginal = !flickerPhaseOriginal
      }
    } else {
      flickerPhaseOriginal = false
    }
  }

  val hasOriginal =
    remember(photo.id, photo.originalFilePath) {
      val path = photo.originalFilePath
      path != null && File(path).let { it.exists() && it.length() > 0L }
    }
  var showOriginal by remember(photo.id) { mutableStateOf(false) }
  val displayedFile =
    if ((showOriginal || (inspectMode && flickerEnabled && flickerPhaseOriginal)) && hasOriginal) {
      File(photo.originalFilePath!!)
    } else {
      File(photo.filePath)
    }

  Box(
    modifier =
      Modifier
        .fillMaxSize()
        .background(Color.Black)
        .testTag("result_screen"),
  ) {
    // Full-screen zoomable generated/original photo (single-tap toggles controls)
    Box(
      modifier =
        Modifier
          .fillMaxSize()
          .pointerInput(photo.id) {
            detectTapGestures(
              onTap = { showControls = !showControls },
              onDoubleTap = {
                if (scale > 1.2f) {
                  scale = 1f
                  offset = Offset.Zero
                } else {
                  scale = 2.4f
                }
              },
              onLongPress = {
                showHiddenDebugShare = !showHiddenDebugShare
                onExportDebugImages()
              },
            )
          }
          .pointerInput(photo.id) {
            detectTransformGestures { _, pan, zoom, _ ->
              val next = (scale * zoom).coerceIn(1f, 4f)
              scale = next
              offset = if (next > 1.02f) offset + pan else Offset.Zero
            }
          },
      contentAlignment = Alignment.Center,
    ) {
      AsyncImage(
        model = displayedFile,
        contentDescription =
          if (showOriginal && hasOriginal) "Original captured photo"
          else "Generated trick photo",
        contentScale = ContentScale.Fit,
        modifier =
          Modifier
            .fillMaxSize()
            .graphicsLayer {
              scaleX = scale
              scaleY = scale
              translationX = offset.x
              translationY = offset.y
            },
      )

      val hmBmp = realismReport?.heatmapBitmap
      if (showHeatmap && hmBmp != null && !hmBmp.isRecycled) {
        Image(
          bitmap = hmBmp.asImageBitmap(),
          contentDescription = "Realism Check difference heatmap",
          contentScale = ContentScale.Fit,
          alpha = 0.78f,
          modifier =
            Modifier
              .fillMaxSize()
              .graphicsLayer {
                scaleX = scale
                scaleY = scale
                translationX = offset.x
                translationY = offset.y
              }
              .testTag("result_heatmap_overlay"),
        )
      }
    }

    if (showControls) {
      // Minimal top bar for clean navigation back, Instagram status badge, or full Photos grid
      Row(
        modifier =
          Modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .padding(horizontal = 12.dp, vertical = 10.dp)
            .align(Alignment.TopCenter),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Surface(shape = CircleShape, color = Color.Black.copy(alpha = 0.56f)) {
          IconButton(
            onClick = onBackToHome,
            modifier = Modifier.size(48.dp).testTag("result_back_button"),
          ) {
            Icon(
              imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
              contentDescription = "Back to home",
              tint = Color.White,
            )
          }
        }

        // Realism badge + Details/Inspect + Instagram/Facebook Page status pills
        Column(
          horizontalAlignment = Alignment.CenterHorizontally,
          verticalArrangement = Arrangement.spacedBy(4.dp),
          modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
        ) {
          if (realismReport != null) {
            val verdictColor =
              when (realismReport.verdict) {
                RealismVerdict.GREEN -> Color(0xFF22C55E)
                RealismVerdict.ORANGE -> Color(0xFFF59E0B)
                RealismVerdict.RED -> Color(0xFFEF4444)
              }
            Row(
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
              Surface(
                shape = RoundedCornerShape(50),
                color = ObsidianCard.copy(alpha = 0.92f),
                border = BorderStroke(1.2.dp, verdictColor),
                modifier =
                  Modifier
                    .clickable { showRealismDetails = true }
                    .testTag("result_realism_badge"),
              ) {
                Text(
                  text = "${realismReport.score} · ${realismReport.verdict.name}",
                  color = verdictColor,
                  fontSize = 11.sp,
                  fontWeight = FontWeight.Bold,
                  maxLines = 1,
                  modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                )
              }

              Surface(
                shape = RoundedCornerShape(50),
                color = ObsidianCard.copy(alpha = 0.88f),
                border = BorderStroke(1.dp, ObsidianBorder),
                modifier =
                  Modifier
                    .clickable { showRealismDetails = true }
                    .testTag("result_realism_details_button"),
              ) {
                Text(
                  text = stringResource(R.string.realism_details),
                  color = SilverText,
                  fontSize = 11.sp,
                  fontWeight = FontWeight.Medium,
                  maxLines = 1,
                  modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                )
              }

              Surface(
                shape = RoundedCornerShape(50),
                color =
                  if (inspectMode) ChampagneGold.copy(alpha = 0.25f)
                  else ObsidianCard.copy(alpha = 0.88f),
                border = BorderStroke(1.dp, if (inspectMode) ChampagneGold else ObsidianBorder),
                modifier =
                  Modifier
                    .clickable { inspectMode = !inspectMode }
                    .testTag("result_inspect_button"),
              ) {
                Row(
                  verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.spacedBy(4.dp),
                  modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                ) {
                  Icon(
                    imageVector = Icons.Rounded.ZoomIn,
                    contentDescription = null,
                    tint = if (inspectMode) ChampagneGold else SilverText,
                    modifier = Modifier.size(13.dp),
                  )
                  Text(
                    text = stringResource(R.string.realism_inspect),
                    color = if (inspectMode) ChampagneGold else SilverText,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                  )
                }
              }
            }
          }

          if (!savedByGate && realismReport != null) {
            Surface(
              shape = RoundedCornerShape(50),
              color = Color(0xFFF59E0B).copy(alpha = 0.16f),
              border = BorderStroke(1.dp, Color(0xFFF59E0B).copy(alpha = 0.75f)),
              modifier = Modifier.testTag("result_gate_notice"),
            ) {
              Text(
                text = "Not auto-saved or published (score ${realismReport.score} < min $minimumScore)",
                color = Color(0xFFFCD34D),
                fontSize = 10.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
              )
            }
          }

          when (instagramPublishState) {
            is InstagramPublishState.Publishing -> {
              Surface(
                shape = RoundedCornerShape(50),
                color = ObsidianCard.copy(alpha = 0.88f),
                border = BorderStroke(1.dp, ChampagneGold.copy(alpha = 0.6f)),
                modifier = Modifier.testTag("result_ig_status_pill"),
              ) {
                Row(
                  modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                  verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                  CircularProgressIndicator(
                    color = ChampagneGold,
                    strokeWidth = 2.dp,
                    modifier = Modifier.size(12.dp),
                  )
                  Text(
                    text = "IG · ${instagramPublishState.stepLabel}",
                    color = SilverText,
                    fontSize = 11.sp,
                    maxLines = 1,
                  )
                }
              }
            }
            is InstagramPublishState.Published -> {
              Surface(
                shape = RoundedCornerShape(50),
                color = ObsidianCard.copy(alpha = 0.88f),
                border = BorderStroke(1.dp, Color(0xFF22C55E)),
                modifier = Modifier.testTag("result_ig_status_pill"),
              ) {
                val igLabel =
                  if (instagramPublishState.username.isNotBlank()) "@${instagramPublishState.username}"
                  else "Published"
                Text(
                  text = "IG Published · $igLabel",
                  color = Color(0xFF22C55E),
                  fontSize = 11.sp,
                  fontWeight = FontWeight.SemiBold,
                  maxLines = 1,
                  modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                )
              }
            }
            is InstagramPublishState.Failed -> {
              Surface(
                shape = RoundedCornerShape(50),
                color = ObsidianCard.copy(alpha = 0.90f),
                border = BorderStroke(1.dp, Color(0xFFEF4444).copy(alpha = 0.8f)),
                modifier = Modifier.testTag("result_ig_status_pill"),
              ) {
                Text(
                  text = "IG: ${instagramPublishState.message}",
                  color = Color(0xFFFCA5A5),
                  fontSize = 11.sp,
                  maxLines = 1,
                  modifier = Modifier.widthIn(max = 220.dp).padding(horizontal = 10.dp, vertical = 5.dp),
                )
              }
            }
            is InstagramPublishState.Idle -> Unit
          }

          when (facebookPublishState) {
            is FacebookPublishState.Publishing -> {
              Surface(
                shape = RoundedCornerShape(50),
                color = ObsidianCard.copy(alpha = 0.88f),
                border = BorderStroke(1.dp, Color(0xFF3B82F6).copy(alpha = 0.7f)),
                modifier = Modifier.testTag("result_fb_status_pill"),
              ) {
                Row(
                  modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                  verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                  CircularProgressIndicator(
                    color = Color(0xFF3B82F6),
                    strokeWidth = 2.dp,
                    modifier = Modifier.size(12.dp),
                  )
                  Text(
                    text = "FB · ${facebookPublishState.stepLabel}",
                    color = SilverText,
                    fontSize = 11.sp,
                    maxLines = 1,
                  )
                }
              }
            }
            is FacebookPublishState.Published -> {
              Surface(
                shape = RoundedCornerShape(50),
                color = ObsidianCard.copy(alpha = 0.88f),
                border = BorderStroke(1.dp, Color(0xFF3B82F6)),
                modifier =
                  Modifier
                    .clickable(enabled = facebookPublishState.postUrl.isNotBlank()) {
                      onOpenFacebookPostUrl(facebookPublishState.postUrl)
                    }
                    .testTag("result_fb_status_pill"),
              ) {
                val pageLabel = facebookPublishState.pageName.ifBlank { "Page" }
                Text(
                  text = "FB Published · $pageLabel ↗",
                  color = Color(0xFF93C5FD),
                  fontSize = 11.sp,
                  fontWeight = FontWeight.SemiBold,
                  maxLines = 1,
                  modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                )
              }
            }
            is FacebookPublishState.Failed -> {
              Surface(
                shape = RoundedCornerShape(50),
                color = ObsidianCard.copy(alpha = 0.90f),
                border = BorderStroke(1.dp, Color(0xFFEF4444).copy(alpha = 0.8f)),
                modifier = Modifier.testTag("result_fb_status_pill"),
              ) {
                Text(
                  text = "FB: ${facebookPublishState.message}",
                  color = Color(0xFFFCA5A5),
                  fontSize = 11.sp,
                  maxLines = 1,
                  modifier = Modifier.widthIn(max = 220.dp).padding(horizontal = 10.dp, vertical = 5.dp),
                )
              }
            }
            is FacebookPublishState.Idle -> Unit
          }

          if (instagramPublishState is InstagramPublishState.Idle &&
            facebookPublishState is FacebookPublishState.Idle &&
            !(onlineModeEnabled || postToFacebookPage) &&
            (instagramConfigured || facebookConfigured)
          ) {
            OutlinedButton(
              onClick = { onPublishToInstagram(photo) },
              border = BorderStroke(1.dp, Color(0xFF22C55E).copy(alpha = 0.7f)),
              shape = RoundedCornerShape(50),
              modifier = Modifier.height(48.dp).testTag("result_publish_instagram_button"),
            ) {
              Text(
                text = stringResource(R.string.action_publish_now),
                color = Color(0xFF22C55E),
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
              )
            }
          }
        }

        Surface(shape = CircleShape, color = Color.Black.copy(alpha = 0.56f)) {
          IconButton(
            onClick = onOpenGallery,
            modifier = Modifier.size(48.dp).testTag("result_gallery_button"),
          ) {
            Icon(
              imageVector = Icons.Rounded.PhotoLibrary,
              contentDescription = "Open photos gallery",
              tint = Color.White,
            )
          }
        }
      }
    }

    if (inspectMode && realismReport != null) {
      val crops = realismReport.zoneCrops
      val activeCrop = crops.firstOrNull { it.zone == selectedZone } ?: crops.firstOrNull()
      val effectiveShowOrig =
        if (flickerEnabled) flickerPhaseOriginal else inspectShowOriginal
      Surface(
        shape = RoundedCornerShape(18.dp),
        color = ObsidianSurface.copy(alpha = 0.94f),
        border = BorderStroke(1.dp, ChampagneGold.copy(alpha = 0.55f)),
        modifier =
          Modifier
            .align(Alignment.BottomCenter)
            .navigationBarsPadding()
            .fillMaxWidth(0.94f)
            .widthIn(max = 460.dp)
            .padding(horizontal = 8.dp, vertical = 10.dp)
            .testTag("result_inspect_panel"),
      ) {
        Column(
          modifier = Modifier.verticalScroll(rememberScrollState()).padding(12.dp),
          verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Text(
              text = "3x Inspect · ${activeCrop?.zone?.shortLabel ?: selectedZone.shortLabel}",
              color = SilverText,
              fontWeight = FontWeight.SemiBold,
              fontSize = 13.sp,
            )
            Text(
              text = if (effectiveShowOrig) "ORIGINAL" else "GENERATED",
              color = if (effectiveShowOrig) ChampagneGold else MindPrintPurpleBright,
              fontWeight = FontWeight.Bold,
              fontSize = 11.sp,
              modifier = Modifier.testTag("result_inspect_mode_label"),
            )
          }

          if (crops.isNotEmpty()) {
            LazyRow(
              horizontalArrangement = Arrangement.spacedBy(6.dp),
              modifier = Modifier.fillMaxWidth(),
            ) {
              items(crops, key = { it.zone.name }) { crop ->
                val isSel = crop.zone == (activeCrop?.zone ?: selectedZone)
                Surface(
                  shape = RoundedCornerShape(50),
                  color = if (isSel) ChampagneGold.copy(alpha = 0.24f) else ObsidianCard,
                  border = BorderStroke(1.dp, if (isSel) ChampagneGold else ObsidianBorder),
                  modifier =
                    Modifier
                      .clickable { selectedZone = crop.zone }
                      .testTag("inspect_zone_chip_${crop.zone.name}"),
                ) {
                  Text(
                    text = crop.zone.shortLabel,
                    color = if (isSel) ChampagneGold else MutedText,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                  )
                }
              }
            }
          }

          if (activeCrop != null) {
            val cropBmp = if (effectiveShowOrig) activeCrop.originalCrop else activeCrop.generatedCrop
            if (!cropBmp.isRecycled) {
              Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.Center,
              ) {
                Box(
                  modifier =
                    Modifier
                      .heightIn(max = 170.dp)
                      .aspectRatio(1f, matchHeightConstraintsFirst = true)
                      .clip(RoundedCornerShape(12.dp))
                      .background(Color.Black)
                      .pointerInput(photo.id, activeCrop.zone) {
                        var dragAccum = 0f
                        detectHorizontalDragGestures(
                          onDragStart = { dragAccum = 0f },
                          onHorizontalDrag = { _, dragAmount ->
                            dragAccum += dragAmount
                            if (dragAccum > 28f) {
                              flickerEnabled = false
                              inspectShowOriginal = true
                            } else if (dragAccum < -28f) {
                              flickerEnabled = false
                              inspectShowOriginal = false
                            }
                          },
                        )
                      }
                      .clickable {
                        flickerEnabled = false
                        inspectShowOriginal = !inspectShowOriginal
                      }
                      .testTag("result_inspect_crop_image"),
                ) {
                  Image(
                    bitmap = cropBmp.asImageBitmap(),
                    contentDescription =
                      if (effectiveShowOrig) "3x crop original ${activeCrop.zone.shortLabel}"
                      else "3x crop generated ${activeCrop.zone.shortLabel}",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                  )
                }
              }
            }
          }

          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            OutlinedButton(
              onClick = { flickerEnabled = !flickerEnabled },
              border = BorderStroke(1.dp, if (flickerEnabled) ChampagneGold else ObsidianBorder),
              colors =
                ButtonDefaults.outlinedButtonColors(
                  containerColor = if (flickerEnabled) ChampagneGold.copy(alpha = 0.22f) else ObsidianCard,
                ),
              shape = RoundedCornerShape(10.dp),
              modifier = Modifier.weight(1f).height(44.dp).testTag("result_inspect_flicker_button"),
            ) {
              Text(
                text = stringResource(R.string.realism_flicker),
                color = if (flickerEnabled) ChampagneGold else SilverText,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
              )
            }

            OutlinedButton(
              onClick = { showHeatmap = !showHeatmap },
              border = BorderStroke(1.dp, if (showHeatmap) Color(0xFF38BDF8) else ObsidianBorder),
              colors =
                ButtonDefaults.outlinedButtonColors(
                  containerColor = if (showHeatmap) Color(0xFF38BDF8).copy(alpha = 0.22f) else ObsidianCard,
                ),
              shape = RoundedCornerShape(10.dp),
              modifier = Modifier.weight(1f).height(44.dp).testTag("result_inspect_heatmap_button"),
            ) {
              Text(
                text = stringResource(R.string.realism_heatmap),
                color = if (showHeatmap) Color(0xFF38BDF8) else SilverText,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
              )
            }
          }

          Text(
            text = "Swipe horizontally on crop to compare Original ↔ Generated",
            color = MutedText,
            fontSize = 10.sp,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
          )
        }
      }
    }

    if (statusMessage != null) {
      Surface(
        shape = RoundedCornerShape(50),
        color = ObsidianCard.copy(alpha = 0.92f),
        border = BorderStroke(1.dp, ChampagneGold.copy(alpha = 0.45f)),
        modifier =
          Modifier
            .align(Alignment.BottomCenter)
            .navigationBarsPadding()
            .padding(bottom = if (showControls && !inspectMode) 168.dp else 24.dp),
      ) {
        Text(
          text = statusMessage,
          color = SilverText,
          fontSize = 13.sp,
          modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
      }
    }

    if (showControls && !inspectMode) {
      // Bottom Result Bar: timings strip + manual fallback share strip (Feed / Story / Facebook) + primary row
      Surface(
        color = ObsidianSurface.copy(alpha = 0.92f),
        border = BorderStroke(1.dp, ObsidianBorder),
        modifier = Modifier.fillMaxWidth().align(Alignment.BottomCenter),
      ) {
        Column(
          modifier =
            Modifier
              .fillMaxWidth()
              .navigationBarsPadding()
              .padding(horizontal = 16.dp, vertical = 10.dp),
          horizontalAlignment = Alignment.CenterHorizontally,
        ) {
          if (timings != null) {
            Text(
              text = timings.formatCompact(),
              color = MutedText.copy(alpha = 0.78f),
              fontSize = 10.sp,
              textAlign = TextAlign.Center,
              modifier =
                Modifier
                  .pointerInput(photo.id) {
                    detectTapGestures(
                      onLongPress = {
                        showHiddenDebugShare = !showHiddenDebugShare
                        onExportDebugImages()
                      },
                    )
                  }
                  .padding(bottom = 6.dp)
                  .testTag("result_timings_text"),
            )
          }

          if (showHiddenDebugShare) {
            OutlinedButton(
              onClick = onShareDebugPack,
              border = BorderStroke(1.dp, ChampagneGold.copy(alpha = 0.45f)),
              shape = RoundedCornerShape(10.dp),
              modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp).height(48.dp).testTag("result_share_debug_pack_button"),
            ) {
              Icon(
                imageVector = Icons.Rounded.Share,
                contentDescription = stringResource(R.string.share_debug_pack),
                tint = ChampagneGold,
                modifier = Modifier.size(16.dp),
              )
              Spacer(modifier = Modifier.width(6.dp))
              Text(
                text = stringResource(R.string.share_debug_pack),
                color = ChampagneGold,
                fontSize = 12.sp,
              )
            }
          }

          if (hasOriginal) {
            Row(
              modifier =
                Modifier
                  .fillMaxWidth()
                  .padding(bottom = 8.dp)
                  .testTag("result_compare_toggle"),
              horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
              OutlinedButton(
                onClick = { showOriginal = false },
                border =
                  BorderStroke(
                    1.dp,
                    if (!showOriginal) MindPrintPurpleBright else ObsidianBorder,
                  ),
                colors =
                  ButtonDefaults.outlinedButtonColors(
                    containerColor =
                      if (!showOriginal) MindPrintPurple.copy(alpha = 0.24f) else ObsidianCard,
                  ),
                shape = RoundedCornerShape(12.dp),
                modifier =
                  Modifier
                    .weight(1f)
                    .height(48.dp)
                    .testTag("result_compare_generated_button"),
              ) {
                Text(
                  text = stringResource(R.string.action_view_generated),
                  color = if (!showOriginal) MindPrintPurpleBright else MutedText,
                  fontSize = 12.sp,
                  fontWeight = FontWeight.SemiBold,
                )
              }

              OutlinedButton(
                onClick = { showOriginal = true },
                border =
                  BorderStroke(
                    1.dp,
                    if (showOriginal) ChampagneGold else ObsidianBorder,
                  ),
                colors =
                  ButtonDefaults.outlinedButtonColors(
                    containerColor =
                      if (showOriginal) ChampagneGold.copy(alpha = 0.20f) else ObsidianCard,
                  ),
                shape = RoundedCornerShape(12.dp),
                modifier =
                  Modifier
                    .weight(1f)
                    .height(48.dp)
                    .testTag("result_compare_original_button"),
              ) {
                Text(
                  text = stringResource(R.string.action_view_original),
                  color = if (showOriginal) ChampagneGold else MutedText,
                  fontSize = 12.sp,
                  fontWeight = FontWeight.SemiBold,
                )
              }
            }
          }

          // Fallback manual intent share buttons (Feed, Story, Facebook) always available
          Row(
            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            OutlinedButton(
              onClick = { onShareToInstagramFeed(photo) },
              border = BorderStroke(1.dp, ChampagneGold.copy(alpha = 0.55f)),
              shape = RoundedCornerShape(12.dp),
              modifier = Modifier.weight(1f).height(48.dp).testTag("result_share_ig_feed_button"),
            ) {
              Text(
                text = stringResource(R.string.action_share_feed_short),
                color = ChampagneGold,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
              )
            }

            OutlinedButton(
              onClick = { onShareToInstagramStory(photo) },
              border = BorderStroke(1.dp, ChampagneGold.copy(alpha = 0.55f)),
              shape = RoundedCornerShape(12.dp),
              modifier = Modifier.weight(1f).height(48.dp).testTag("result_share_ig_story_button"),
            ) {
              Text(
                text = stringResource(R.string.action_share_story_short),
                color = ChampagneGold,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
              )
            }

            OutlinedButton(
              onClick = { onShareToFacebook(photo) },
              border = BorderStroke(1.dp, Color(0xFF3B82F6).copy(alpha = 0.65f)),
              shape = RoundedCornerShape(12.dp),
              modifier = Modifier.weight(1f).height(48.dp).testTag("result_share_facebook_button"),
            ) {
              Text(
                text = stringResource(R.string.action_share_facebook_short),
                color = Color(0xFF93C5FD),
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
              )
            }
          }

          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            OutlinedButton(
              onClick = onRetake,
              border = BorderStroke(1.dp, ObsidianBorder),
              shape = RoundedCornerShape(14.dp),
              modifier = Modifier.weight(0.95f).height(52.dp).testTag("result_retake_button"),
            ) {
              Icon(
                imageVector = Icons.Rounded.CameraAlt,
                contentDescription = null,
                tint = SilverText,
                modifier = Modifier.size(17.dp),
              )
              Spacer(modifier = Modifier.width(4.dp))
              Text(
                text = stringResource(R.string.action_retake),
                color = SilverText,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
              )
            }

            val showAutoPublishAction =
              onlineModeEnabled ||
                postToFacebookPage ||
                instagramPublishState is InstagramPublishState.Failed ||
                facebookPublishState is FacebookPublishState.Failed
            if (showAutoPublishAction) {
              val isBusy =
                instagramPublishState is InstagramPublishState.Publishing ||
                  facebookPublishState is FacebookPublishState.Publishing
              val hasAuthExpired =
                (instagramPublishState as? InstagramPublishState.Failed)?.authExpired == true ||
                  (facebookPublishState as? FacebookPublishState.Failed)?.authExpired == true
              val isRetry =
                instagramPublishState is InstagramPublishState.Failed ||
                  facebookPublishState is FacebookPublishState.Failed
              if (hasAuthExpired && !isBusy) {
                OutlinedButton(
                  onClick = onReconnect,
                  border = BorderStroke(1.dp, Color(0xFFEF4444).copy(alpha = 0.85f)),
                  shape = RoundedCornerShape(14.dp),
                  modifier = Modifier.weight(1.05f).height(52.dp).testTag("result_reconnect_button"),
                ) {
                  Text(
                    text = stringResource(R.string.action_reconnect),
                    color = Color(0xFFFCA5A5),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                  )
                }
              } else {
                OutlinedButton(
                  onClick = { onPublishToInstagram(photo) },
                  enabled = !isBusy,
                  border = BorderStroke(1.dp, Color(0xFF22C55E).copy(alpha = 0.7f)),
                  shape = RoundedCornerShape(14.dp),
                  modifier = Modifier.weight(1.05f).height(52.dp).testTag("result_publish_instagram_button"),
                ) {
                  Text(
                    text =
                      if (isRetry) stringResource(R.string.action_retry_instagram)
                      else stringResource(R.string.action_publish_now),
                    color = Color(0xFF22C55E),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                  )
                }
              }
            }

            Button(
              onClick = { onSaveAndShare(photo) },
              colors =
                ButtonDefaults.buttonColors(
                  containerColor = ChampagneGold,
                  contentColor = ObsidianBg,
                ),
              shape = RoundedCornerShape(14.dp),
              modifier = Modifier.weight(1.1f).height(52.dp).testTag("result_save_share_button"),
            ) {
              Icon(
                imageVector = Icons.Rounded.Share,
                contentDescription = null,
                modifier = Modifier.size(17.dp),
              )
              Spacer(modifier = Modifier.width(4.dp))
              Text(
                text = stringResource(R.string.action_save_share),
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
              )
            }
          }
        }
      }
    }

    if (showRealismDetails && realismReport != null) {
      val verdictColor =
        when (realismReport.verdict) {
          RealismVerdict.GREEN -> Color(0xFF22C55E)
          RealismVerdict.ORANGE -> Color(0xFFF59E0B)
          RealismVerdict.RED -> Color(0xFFEF4444)
        }
      AlertDialog(
        onDismissRequest = { showRealismDetails = false },
        containerColor = ObsidianCard,
        title = {
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Text(
              text = stringResource(R.string.realism_checks_title),
              color = SilverText,
              fontWeight = FontWeight.Bold,
              fontSize = 16.sp,
            )
            Surface(
              shape = RoundedCornerShape(50),
              color = verdictColor.copy(alpha = 0.16f),
              border = BorderStroke(1.dp, verdictColor),
            ) {
              Text(
                text = "${realismReport.score}/100 · ${realismReport.verdict.name}",
                color = verdictColor,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
              )
            }
          }
        },
        text = {
          Column(
            modifier =
              Modifier
                .fillMaxWidth()
                .heightIn(max = 260.dp)
                .verticalScroll(rememberScrollState())
                .testTag("result_realism_details_sheet"),
            verticalArrangement = Arrangement.spacedBy(6.dp),
          ) {
            Text(
              text = "Checked in ${realismReport.checkMs} ms · Attempts: ${realismReport.attemptsUsed}",
              color = MutedText,
              fontSize = 11.sp,
            )
            HorizontalDivider(color = ObsidianBorder.copy(alpha = 0.6f))
            realismReport.checks.forEach { item ->
              val passColor = if (item.passed) Color(0xFF22C55E) else Color(0xFFEF4444)
              Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                  modifier = Modifier.fillMaxWidth(),
                  horizontalArrangement = Arrangement.SpaceBetween,
                  verticalAlignment = Alignment.CenterVertically,
                ) {
                  Text(
                    text = "${item.id.code}. ${item.id.displayName}",
                    color = SilverText,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                  )
                  Surface(
                    shape = RoundedCornerShape(50),
                    color = passColor.copy(alpha = 0.14f),
                    border = BorderStroke(1.dp, passColor.copy(alpha = 0.7f)),
                  ) {
                    Text(
                      text = "${if (item.passed) "PASS" else "FAIL"} ${item.score}",
                      color = passColor,
                      fontSize = 10.sp,
                      fontWeight = FontWeight.Bold,
                      modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                    )
                  }
                }
                Text(
                  text = "${item.metricText} — ${item.reason}",
                  color = if (item.passed) MutedText else Color(0xFFFCA5A5),
                  fontSize = 11.sp,
                  modifier = Modifier.padding(top = 2.dp),
                )
              }
            }
          }
        },
        confirmButton = {
          TextButton(onClick = { showRealismDetails = false }) {
            Text("Close", color = ChampagneGold)
          }
        },
      )
    }
  }
}
