package com.example.ui.screens

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Cameraswitch
import androidx.compose.material.icons.rounded.FlashAuto
import androidx.compose.material.icons.rounded.FlashOff
import androidx.compose.material.icons.rounded.FlashOn
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.R
import com.example.model.DetectedCardQuad
import com.example.ui.theme.ChampagneGold
import com.example.ui.theme.MutedText
import com.example.ui.theme.ObsidianBg
import com.example.ui.theme.ObsidianBorder
import com.example.ui.theme.ObsidianCard
import com.example.ui.theme.SilverText
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private val FrameDetectedGreen = Color(0xFF22C55E)
private val FrameSearchingRed = Color(0xFFEF4444)

private enum class CardFrameStatus {
  NONE,
  PARTIAL,
  STABILIZING,
  LOCKED_GREEN,
}

@Composable
fun CameraScreen(
  onPhotoCaptured: (Bitmap) -> Unit,
  onBack: () -> Unit,
) {
  BackHandler { onBack() }

  val context = LocalContext.current
  var hasCameraPermission by remember {
    mutableStateOf(
      ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
        PackageManager.PERMISSION_GRANTED,
    )
  }

  val permissionLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
      hasCameraPermission = granted
    }

  LaunchedEffect(Unit) {
    if (!hasCameraPermission) {
      permissionLauncher.launch(Manifest.permission.CAMERA)
    }
  }

  if (!hasCameraPermission) {
    CameraPermissionFallback(
      onRequestPermission = { permissionLauncher.launch(Manifest.permission.CAMERA) },
      onOpenSettings = {
        val intent =
          Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", context.packageName, null)
          }
        context.startActivity(intent)
      },
      onBack = onBack,
    )
    return
  }

  val lifecycleOwner = LocalLifecycleOwner.current
  val cameraExecutor = remember { Executors.newSingleThreadExecutor() }
  val analysisExecutor = remember { Executors.newSingleThreadExecutor() }
  DisposableEffect(Unit) {
    onDispose {
      cameraExecutor.shutdown()
      analysisExecutor.shutdown()
    }
  }

  var lensFacing by remember { mutableIntStateOf(CameraSelector.LENS_FACING_BACK) }
  var flashMode by remember { mutableIntStateOf(ImageCapture.FLASH_MODE_AUTO) }
  var isCapturing by remember { mutableStateOf(false) }
  var autoCaptureTriggered by remember { mutableStateOf(false) }
  var captureError by remember { mutableStateOf<String?>(null) }
  var frameStatus by remember { mutableStateOf(CardFrameStatus.NONE) }

  // Screen & centered 40%-width 5:7 framing box dimensions
  var viewWidthPxState by remember { mutableFloatStateOf(1f) }
  var viewHeightPxState by remember { mutableFloatStateOf(1f) }
  var frameWidthPxState by remember { mutableFloatStateOf(1f) }
  var frameHeightPxState by remember { mutableFloatStateOf(1f) }

  val previewView = remember {
    PreviewView(context).apply {
      scaleType = PreviewView.ScaleType.FILL_CENTER
      implementationMode = PreviewView.ImplementationMode.COMPATIBLE
    }
  }
  val imageCapture = remember {
    ImageCapture.Builder()
      .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
      .build()
  }
  val imageAnalysis = remember {
    ImageAnalysis.Builder()
      .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
      .build()
  }

  fun performCapture() {
    if (isCapturing) return
    isCapturing = true
    captureError = null
    imageCapture.takePicture(
      cameraExecutor,
      object : ImageCapture.OnImageCapturedCallback() {
        override fun onCaptureSuccess(image: ImageProxy) {
          val bitmap =
            imageProxyToBitmap(
              image,
              mirror = lensFacing == CameraSelector.LENS_FACING_FRONT,
            )
          image.close()

          ContextCompat.getMainExecutor(context).execute {
            isCapturing = false
            if (bitmap != null) {
              onPhotoCaptured(bitmap)
            } else {
              autoCaptureTriggered = false
              captureError = "Failed to decode captured photo"
            }
          }
        }

        override fun onError(exception: ImageCaptureException) {
          ContextCompat.getMainExecutor(context).execute {
            isCapturing = false
            autoCaptureTriggered = false
            captureError = "Capture failed, please try again"
          }
        }
      },
    )
  }

  val cardDetector = remember {
    CardFrameDetector(
      getFrameRatios = {
        val vw = viewWidthPxState.coerceAtLeast(1f)
        val vh = viewHeightPxState.coerceAtLeast(1f)
        Pair(
          (frameWidthPxState / vw).coerceIn(0.15f, 0.90f),
          (frameHeightPxState / vh).coerceIn(0.15f, 0.90f),
        )
      },
      getPreviewAspect = {
        viewWidthPxState.coerceAtLeast(1f) / viewHeightPxState.coerceAtLeast(1f)
      },
      onStatusChanged = { newStatus ->
        ContextCompat.getMainExecutor(context).execute {
          frameStatus = newStatus
          if (newStatus == CardFrameStatus.LOCKED_GREEN && !autoCaptureTriggered && !isCapturing) {
            autoCaptureTriggered = true
            performCapture()
          }
        }
      },
    )
  }

  LaunchedEffect(flashMode) { imageCapture.flashMode = flashMode }

  LaunchedEffect(lensFacing) {
    frameStatus = CardFrameStatus.NONE
    autoCaptureTriggered = false
    cardDetector.reset()
    val providerFuture = ProcessCameraProvider.getInstance(context)
    providerFuture.addListener(
      {
        val cameraProvider = providerFuture.get()
        val preview =
          Preview.Builder().build().also { it.surfaceProvider = previewView.surfaceProvider }
        imageAnalysis.setAnalyzer(analysisExecutor, cardDetector)
        val selector = CameraSelector.Builder().requireLensFacing(lensFacing).build()
        try {
          cameraProvider.unbindAll()
          cameraProvider.bindToLifecycle(
            lifecycleOwner,
            selector,
            preview,
            imageCapture,
            imageAnalysis,
          )
        } catch (_: Exception) {
          captureError = "Camera unavailable on this device"
        }
      },
      ContextCompat.getMainExecutor(context),
    )
  }

  val isGreenState = frameStatus == CardFrameStatus.LOCKED_GREEN
  val targetBorderColor =
    when (frameStatus) {
      CardFrameStatus.LOCKED_GREEN -> FrameDetectedGreen
      CardFrameStatus.PARTIAL -> FrameSearchingRed.copy(alpha = 0.92f)
      CardFrameStatus.STABILIZING -> Color.White.copy(alpha = 0.96f)
      CardFrameStatus.NONE -> Color.White.copy(alpha = 0.88f)
    }

  val frameBorderColor by
    animateColorAsState(
      targetValue = targetBorderColor,
      animationSpec = tween(durationMillis = 160),
      label = "frame_border_color",
    )

  BoxWithConstraints(modifier = Modifier.fillMaxSize().background(Color.Black)) {
    val density = LocalDensity.current
    val viewW = with(density) { maxWidth.toPx() }
    val viewH = with(density) { maxHeight.toPx() }

    // Centered 40% screen width poker-card frame with exact 5:7 (2.5 x 3.5 inch) ratio
    val maxFrameW = viewW * 0.40f
    val maxFrameH = viewH * 0.48f
    val frameW = min(maxFrameW, maxFrameH * DetectedCardQuad.CARD_ASPECT_RATIO)
    val frameH = frameW / DetectedCardQuad.CARD_ASPECT_RATIO

    viewWidthPxState = viewW
    viewHeightPxState = viewH
    frameWidthPxState = frameW
    frameHeightPxState = frameH

    AndroidView(
      factory = { previewView },
      modifier = Modifier.fillMaxSize(),
    )

    // Darkened outside area + crisp 40%-width 5:7 rounded card framing overlay
    Canvas(modifier = Modifier.fillMaxSize().testTag("camera_framing_overlay")) {
      val left = (size.width - frameW) / 2f
      val top = (size.height - frameH) / 2f
      val cornerRadiusPx = frameW * 0.072f
      val cr = CornerRadius(cornerRadiusPx, cornerRadiusPx)

      val scrimPath =
        Path().apply {
          fillType = PathFillType.EvenOdd
          addRect(Rect(Offset.Zero, size))
          addRoundRect(
            RoundRect(
              rect = Rect(left, top, left + frameW, top + frameH),
              cornerRadius = cr,
            ),
          )
        }
      drawPath(path = scrimPath, color = Color.Black.copy(alpha = 0.52f))

      if (isGreenState) {
        drawRoundRect(
          color = FrameDetectedGreen.copy(alpha = 0.14f),
          topLeft = Offset(left, top),
          size = Size(frameW, frameH),
          cornerRadius = cr,
        )
      }

      drawRoundRect(
        color = frameBorderColor,
        topLeft = Offset(left, top),
        size = Size(frameW, frameH),
        cornerRadius = cr,
        style = Stroke(width = (if (isGreenState) 3.2.dp else 2.2.dp).toPx()),
      )
    }

    // Hint text directly above the centered 5:7 card frame
    val hintOffsetTopDp = with(density) { ((viewH - frameH) / 2f).toDp() } - 48.dp
    Box(
      modifier =
        Modifier
          .fillMaxWidth()
          .padding(top = hintOffsetTopDp.coerceAtLeast(80.dp)),
      contentAlignment = Alignment.Center,
    ) {
      Surface(
        shape = RoundedCornerShape(50),
        color =
          when (frameStatus) {
            CardFrameStatus.LOCKED_GREEN -> FrameDetectedGreen.copy(alpha = 0.24f)
            CardFrameStatus.PARTIAL -> FrameSearchingRed.copy(alpha = 0.22f)
            else -> Color.Black.copy(alpha = 0.58f)
          },
        border =
          BorderStroke(
            width = 1.dp,
            color =
              when (frameStatus) {
                CardFrameStatus.LOCKED_GREEN -> FrameDetectedGreen.copy(alpha = 0.85f)
                CardFrameStatus.PARTIAL -> FrameSearchingRed.copy(alpha = 0.78f)
                else -> Color.White.copy(alpha = 0.24f)
              },
          ),
      ) {
        Text(
          text =
            when (frameStatus) {
              CardFrameStatus.LOCKED_GREEN -> stringResource(R.string.camera_card_detected)
              CardFrameStatus.STABILIZING -> stringResource(R.string.camera_card_stabilizing)
              else -> stringResource(R.string.camera_frame_hint)
            },
          color = if (isGreenState) Color(0xFFD1FAE5) else Color.White,
          fontSize = 13.sp,
          fontWeight = FontWeight.Medium,
          modifier =
            Modifier
              .padding(horizontal = 16.dp, vertical = 7.dp)
              .testTag("camera_framing_hint"),
        )
      }
    }

    // Top controls bar
    Row(
      modifier =
        Modifier
          .fillMaxWidth()
          .align(Alignment.TopCenter)
          .padding(horizontal = 20.dp, vertical = 24.dp),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Surface(
        shape = CircleShape,
        color = Color.Black.copy(alpha = 0.55f),
      ) {
        IconButton(
          onClick = onBack,
          modifier = Modifier.size(48.dp).testTag("camera_back_button"),
        ) {
          Icon(
            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
            contentDescription = "Back to home",
            tint = Color.White,
          )
        }
      }

      Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Surface(
          shape = CircleShape,
          color = Color.Black.copy(alpha = 0.55f),
        ) {
          IconButton(
            onClick = {
              flashMode =
                when (flashMode) {
                  ImageCapture.FLASH_MODE_AUTO -> ImageCapture.FLASH_MODE_ON
                  ImageCapture.FLASH_MODE_ON -> ImageCapture.FLASH_MODE_OFF
                  else -> ImageCapture.FLASH_MODE_AUTO
                }
            },
            modifier = Modifier.size(48.dp).testTag("camera_flash_button"),
          ) {
            Icon(
              imageVector =
                when (flashMode) {
                  ImageCapture.FLASH_MODE_ON -> Icons.Rounded.FlashOn
                  ImageCapture.FLASH_MODE_OFF -> Icons.Rounded.FlashOff
                  else -> Icons.Rounded.FlashAuto
                },
              contentDescription = "Toggle flash",
              tint = if (flashMode == ImageCapture.FLASH_MODE_ON) ChampagneGold else Color.White,
            )
          }
        }

        Surface(
          shape = CircleShape,
          color = Color.Black.copy(alpha = 0.55f),
        ) {
          IconButton(
            onClick = {
              lensFacing =
                if (lensFacing == CameraSelector.LENS_FACING_BACK) {
                  CameraSelector.LENS_FACING_FRONT
                } else {
                  CameraSelector.LENS_FACING_BACK
                }
            },
            modifier = Modifier.size(48.dp).testTag("camera_flip_button"),
          ) {
            Icon(
              imageVector = Icons.Rounded.Cameraswitch,
              contentDescription = "Switch camera",
              tint = Color.White,
            )
          }
        }
      }
    }

    if (captureError != null) {
      Surface(
        color = ObsidianCard.copy(alpha = 0.9f),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.align(Alignment.Center).padding(24.dp),
      ) {
        Text(
          text = captureError ?: "",
          style = MaterialTheme.typography.bodyLarge,
          color = SilverText,
          modifier = Modifier.padding(16.dp),
        )
      }
    }

    // Bottom manual shutter button (always available as manual fallback)
    Box(
      modifier =
        Modifier
          .fillMaxWidth()
          .align(Alignment.BottomCenter)
          .padding(bottom = 36.dp),
      contentAlignment = Alignment.Center,
    ) {
      Box(
        modifier =
          Modifier
            .size(82.dp)
            .clip(CircleShape)
            .border(3.dp, if (isGreenState) FrameDetectedGreen else Color.White, CircleShape)
            .padding(6.dp)
            .clip(CircleShape)
            .background(if (isCapturing) ChampagneGold.copy(alpha = 0.7f) else Color.White)
            .clickable(enabled = !isCapturing) {
              autoCaptureTriggered = true
              performCapture()
            }
            .testTag("camera_shutter_button"),
        contentAlignment = Alignment.Center,
      ) {
        if (isCapturing) {
          CircularProgressIndicator(
            color = ObsidianBg,
            strokeWidth = 2.5.dp,
            modifier = Modifier.size(28.dp),
          )
        }
      }
    }
  }
}

/**
 * Real-time playing-card verifier inside the centered 40%-width 5:7 ROI.
 * Checks bright neutral cardstock, 4 rectangular edges/corners matching 5:7 proportions,
 * and continuous stability (~500ms) before reporting LOCKED_GREEN for auto-capture.
 */
private class CardFrameDetector(
  private val getFrameRatios: () -> Pair<Float, Float>,
  private val getPreviewAspect: () -> Float,
  private val onStatusChanged: (CardFrameStatus) -> Unit,
) : ImageAnalysis.Analyzer {

  private var validSinceMs = 0L
  private var lastInnerMean = -1f
  private var missStreak = 0
  private var lastEmitted = CardFrameStatus.NONE

  fun reset() {
    validSinceMs = 0L
    lastInnerMean = -1f
    missStreak = 0
    lastEmitted = CardFrameStatus.NONE
  }

  override fun analyze(image: ImageProxy) {
    try {
      val yPlane = image.planes.firstOrNull() ?: return
      val yBuf = yPlane.buffer
      val yRowStride = yPlane.rowStride
      val yPixStride = yPlane.pixelStride
      val rawW = image.width
      val rawH = image.height
      val rotation = image.imageInfo.rotationDegrees

      val rotW = if (rotation == 90 || rotation == 270) rawH else rawW
      val rotH = if (rotation == 90 || rotation == 270) rawW else rawH

      val (frameRatioW, frameRatioH) = getFrameRatios()
      val viewAspect = getPreviewAspect()
      val imgAspect = rotW.toFloat() / rotH.toFloat().coerceAtLeast(1f)

      val visibleNormW: Float
      val visibleNormH: Float
      if (imgAspect > viewAspect) {
        visibleNormH = 1f
        visibleNormW = viewAspect / imgAspect
      } else {
        visibleNormW = 1f
        visibleNormH = imgAspect / viewAspect
      }

      // Expanded ROI margin (1.28x) around the 40% frame to verify outer background vs card
      val roiNormW = (frameRatioW * visibleNormW * 1.28f).coerceIn(0.14f, 0.94f)
      val roiNormH = (frameRatioH * visibleNormH * 1.28f).coerceIn(0.14f, 0.94f)
      val roiLeft = (0.5f - roiNormW / 2f) * rotW
      val roiTop = (0.5f - roiNormH / 2f) * rotH
      val roiW = roiNormW * rotW
      val roiH = roiNormH * rotH

      val gridW = 35
      val gridH = 49
      val grid = FloatArray(gridW * gridH)

      for (gy in 0 until gridH) {
        val ry = roiTop + ((gy + 0.5f) / gridH) * roiH
        for (gx in 0 until gridW) {
          val rx = roiLeft + ((gx + 0.5f) / gridW) * roiW
          val (sx, sy) =
            when (rotation) {
              90 -> Pair(ry, rawH - 1f - rx)
              180 -> Pair(rawW - 1f - rx, rawH - 1f - ry)
              270 -> Pair(rawW - 1f - ry, rx)
              else -> Pair(rx, ry)
            }
          val px = sx.roundToInt().coerceIn(0, rawW - 1)
          val py = sy.roundToInt().coerceIn(0, rawH - 1)
          val idx = py * yRowStride + px * yPixStride
          grid[gy * gridW + gx] = (yBuf.get(idx).toInt() and 0xFF).toFloat()
        }
      }

      // Inner 5:7 rectangle occupies roughly gx in [4..30], gy in [5..43]
      var innerSum = 0f
      var innerBrightCount = 0
      var innerTotal = 0
      var outerSum = 0f
      var outerCount = 0

      for (gy in 0 until gridH) {
        for (gx in 0 until gridW) {
          val v = grid[gy * gridW + gx]
          if (gx in 6..28 && gy in 7..41) {
            innerSum += v
            innerTotal++
            if (v >= 115f) innerBrightCount++
          } else if (gx <= 2 || gx >= 32 || gy <= 3 || gy >= 45) {
            outerSum += v
            outerCount++
          }
        }
      }

      val innerMean = innerSum / max(1, innerTotal)
      val outerMean = outerSum / max(1, outerCount)
      val brightFraction = innerBrightCount.toFloat() / max(1, innerTotal)
      val whiteContrast = innerMean - outerMean

      // Verify 4 sides (contour & 5:7 proportion bounds)
      var leftEdge = 0f
      var rightEdge = 0f
      for (gy in 9..39) {
        leftEdge += abs(grid[gy * gridW + 5] - grid[gy * gridW + 2])
        rightEdge += abs(grid[gy * gridW + 29] - grid[gy * gridW + 32])
      }
      leftEdge /= 31f
      rightEdge /= 31f

      var topEdge = 0f
      var bottomEdge = 0f
      for (gx in 8..26) {
        topEdge += abs(grid[6 * gridW + gx] - grid[3 * gridW + gx])
        bottomEdge += abs(grid[42 * gridW + gx] - grid[45 * gridW + gx])
      }
      topEdge /= 19f
      bottomEdge /= 19f

      // Check 4 corners have sharp outward transitions (distinguishes whole card from cropped wall)
      val tlCorner = abs(grid[8 * gridW + 7] - grid[3 * gridW + 2])
      val trCorner = abs(grid[8 * gridW + 27] - grid[3 * gridW + 32])
      val blCorner = abs(grid[40 * gridW + 7] - grid[45 * gridW + 2])
      val brCorner = abs(grid[40 * gridW + 27] - grid[45 * gridW + 32])
      val cornersPresent = listOf(tlCorner, trCorner, blCorner, brCorner).count { it >= 16f }

      val sideEdgesPresent = listOf(leftEdge, rightEdge, topEdge, bottomEdge).count { it >= 15f }
      val isWhiteCard = innerMean >= 108f && brightFraction >= 0.45f && whiteContrast >= 14f

      val validCardNow = isWhiteCard && sideEdgesPresent >= 3 && cornersPresent >= 3
      val partialSignal = !validCardNow && (sideEdgesPresent >= 2 || whiteContrast >= 12f)

      val now = SystemClock.elapsedRealtime()
      val nextStatus: CardFrameStatus
      if (validCardNow) {
        missStreak = 0
        val movedTooMuch = lastInnerMean >= 0f && abs(innerMean - lastInnerMean) > 16f
        lastInnerMean = innerMean

        if (validSinceMs == 0L || movedTooMuch) {
          validSinceMs = now
        }
        val elapsed = now - validSinceMs
        nextStatus =
          if (elapsed >= STABILITY_DURATION_MS) CardFrameStatus.LOCKED_GREEN
          else CardFrameStatus.STABILIZING
      } else {
        missStreak++
        if (missStreak >= 3) {
          validSinceMs = 0L
          lastInnerMean = -1f
        }
        nextStatus =
          if (validSinceMs > 0L && missStreak < 3) CardFrameStatus.STABILIZING
          else if (partialSignal) CardFrameStatus.PARTIAL
          else CardFrameStatus.NONE
      }

      if (nextStatus != lastEmitted) {
        lastEmitted = nextStatus
        onStatusChanged(nextStatus)
      }
    } finally {
      image.close()
    }
  }

  companion object {
    private const val STABILITY_DURATION_MS = 500L
  }
}

@Composable
private fun CameraPermissionFallback(
  onRequestPermission: () -> Unit,
  onOpenSettings: () -> Unit,
  onBack: () -> Unit,
) {
  Box(
    modifier = Modifier.fillMaxSize().background(ObsidianBg).padding(24.dp),
    contentAlignment = Alignment.Center,
  ) {
    Surface(
      shape = RoundedCornerShape(24.dp),
      color = ObsidianCard,
      border = BorderStroke(1.dp, ObsidianBorder),
      modifier = Modifier.widthIn(max = 420.dp).fillMaxWidth(),
    ) {
      Column(
        modifier = Modifier.padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
      ) {
        Icon(
          imageVector = Icons.Rounded.PhotoCamera,
          contentDescription = null,
          tint = ChampagneGold,
          modifier = Modifier.size(44.dp),
        )
        Spacer(modifier = Modifier.height(16.dp))
        Text(
          text = stringResource(R.string.camera_permission_title),
          style = MaterialTheme.typography.titleLarge,
          color = SilverText,
          textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
          text = stringResource(R.string.camera_permission_body),
          style = MaterialTheme.typography.bodyMedium,
          color = MutedText,
          textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(24.dp))
        Button(
          onClick = onRequestPermission,
          colors = ButtonDefaults.buttonColors(containerColor = ChampagneGold, contentColor = ObsidianBg),
          modifier = Modifier.fillMaxWidth().height(48.dp).testTag("grant_camera_button"),
        ) {
          Text(stringResource(R.string.grant_permission))
        }
        Spacer(modifier = Modifier.height(10.dp))
        OutlinedButton(
          onClick = onOpenSettings,
          border = BorderStroke(1.dp, ObsidianBorder),
          modifier = Modifier.fillMaxWidth().height(48.dp),
        ) {
          Text("Open Settings", color = SilverText)
        }
        Spacer(modifier = Modifier.height(8.dp))
        OutlinedButton(
          onClick = onBack,
          border = BorderStroke(1.dp, Color.Transparent),
          modifier = Modifier.fillMaxWidth().height(48.dp),
        ) {
          Text("Back", color = MutedText)
        }
      }
    }
  }
}

private fun imageProxyToBitmap(image: ImageProxy, mirror: Boolean): Bitmap? {
  val buffer = image.planes[0].buffer
  val bytes = ByteArray(buffer.remaining())
  buffer.get(bytes)
  val raw = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null

  val rotation = image.imageInfo.rotationDegrees.toFloat()
  val matrix = Matrix().apply {
    if (rotation != 0f) postRotate(rotation)
    if (mirror) postScale(-1f, 1f)
  }

  val oriented =
    if (rotation != 0f || mirror) {
      val transformed = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
      if (transformed != raw) raw.recycle()
      transformed
    } else {
      raw
    }

  val maxDim = 2048
  val longest = maxOf(oriented.width, oriented.height)
  return if (longest > maxDim) {
    val scale = maxDim.toFloat() / longest.toFloat()
    val w = (oriented.width * scale).toInt().coerceAtLeast(1)
    val h = (oriented.height * scale).toInt().coerceAtLeast(1)
    val scaled = Bitmap.createScaledBitmap(oriented, w, h, true)
    if (scaled != oriented) oriented.recycle()
    scaled
  } else {
    oriented
  }
}
