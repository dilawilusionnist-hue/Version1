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
import androidx.compose.runtime.mutableLongStateOf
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
import com.example.magic.LiveCardAnalyzer
import com.example.magic.LiveCardAnalyzer.LiveHint
import com.example.model.DetectedCardQuad
import com.example.model.PointF2D
import com.example.ui.theme.ChampagneGold
import com.example.ui.theme.MutedText
import com.example.ui.theme.ObsidianBg
import com.example.ui.theme.ObsidianBorder
import com.example.ui.theme.ObsidianCard
import com.example.ui.theme.SilverText
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min

private val ZoneRed = Color(0xFFEF4444)
private val ZoneGreen = Color(0xFF22C55E)

/**
 * Manual-capture camera screen with a centered 5:7 RED -> GREEN live feedback zone (~40% width)
 * and a center circle target for the Ace of Diamonds.
 * Photos are taken strictly when the user presses the shutter button (full-resolution capture).
 */
@Composable
fun CameraScreen(
  onPhotoCaptured: (Bitmap, DetectedCardQuad) -> Unit,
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
  val isDisposed = remember { AtomicBoolean(false) }

  DisposableEffect(Unit) {
    onDispose {
      isDisposed.set(true)
      cameraExecutor.shutdown()
      analysisExecutor.shutdown()
    }
  }

  var lensFacing by remember { mutableIntStateOf(CameraSelector.LENS_FACING_BACK) }
  var flashMode by remember { mutableIntStateOf(ImageCapture.FLASH_MODE_AUTO) }
  var isCapturing by remember { mutableStateOf(false) }
  var captureError by remember { mutableStateOf<String?>(null) }

  var liveHint by remember { mutableStateOf(LiveHint.CARD_NOT_DETECTED) }
  var isZoneGreen by remember { mutableStateOf(false) }
  var readySinceMs by remember { mutableLongStateOf(0L) }

  var viewWidthPxState by remember { mutableFloatStateOf(1f) }
  var viewHeightPxState by remember { mutableFloatStateOf(1f) }
  var frameWidthPxState by remember { mutableFloatStateOf(1f) }
  var frameHeightPxState by remember { mutableFloatStateOf(1f) }

  val lastAnalyzedMs = remember { AtomicLong(0L) }
  val mainExecutor = remember(context) { ContextCompat.getMainExecutor(context) }

  val previewView = remember {
    PreviewView(context).apply {
      scaleType = PreviewView.ScaleType.FILL_CENTER
      implementationMode = PreviewView.ImplementationMode.COMPATIBLE
    }
  }
  val imageCapture = remember {
    ImageCapture.Builder()
      .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
      .build()
  }
  val imageAnalysis = remember {
    ImageAnalysis.Builder()
      .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
      .build()
  }

  LaunchedEffect(flashMode) { imageCapture.flashMode = flashMode }

  LaunchedEffect(lensFacing) {
    liveHint = LiveHint.CARD_NOT_DETECTED
    isZoneGreen = false
    readySinceMs = 0L

    val providerFuture = ProcessCameraProvider.getInstance(context)
    providerFuture.addListener(
      {
        val cameraProvider = providerFuture.get()
        val preview =
          Preview.Builder().build().also { it.surfaceProvider = previewView.surfaceProvider }
        val selector = CameraSelector.Builder().requireLensFacing(lensFacing).build()

        imageAnalysis.setAnalyzer(analysisExecutor) { image ->
          if (isDisposed.get() || isCapturing) {
            image.close()
            return@setAnalyzer
          }
          val now = SystemClock.elapsedRealtime()
          val prev = lastAnalyzedMs.get()
          // Run ImageAnalysis at ~7 fps (within 5-10 fps)
          if (now - prev < 135L) {
            image.close()
            return@setAnalyzer
          }
          lastAnalyzedMs.set(now)

          val hint =
            try {
              LiveCardAnalyzer.analyzePreviewFrame(
                image = image,
                mirror = lensFacing == CameraSelector.LENS_FACING_FRONT,
                viewWidth = viewWidthPxState,
                viewHeight = viewHeightPxState,
                frameWidth = frameWidthPxState,
                frameHeight = frameHeightPxState,
              )
            } catch (_: Exception) {
              LiveHint.CARD_NOT_DETECTED
            } finally {
              image.close()
            }

          mainExecutor.execute {
            if (isDisposed.get()) return@execute
            liveHint = hint
            val ts = SystemClock.elapsedRealtime()
            if (hint == LiveHint.READY) {
              if (readySinceMs == 0L) {
                readySinceMs = ts
              }
              isZoneGreen = (ts - readySinceMs) >= 300L
            } else {
              readySinceMs = 0L
              isZoneGreen = false
            }
          }
        }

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
      mainExecutor,
    )
  }

  val zoneColor by animateColorAsState(
    targetValue = if (isZoneGreen) ZoneGreen else ZoneRed,
    animationSpec = tween(durationMillis = 160),
    label = "zone_feedback_color",
  )

  BoxWithConstraints(modifier = Modifier.fillMaxSize().background(Color.Black)) {
    val density = LocalDensity.current
    val viewW = with(density) { maxWidth.toPx() }
    val viewH = with(density) { maxHeight.toPx() }

    // Centered 5:7 guide zone (~40% of screen width)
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

    // Semi-transparent RED -> GREEN card zone + outside scrim + center diamond circle target
    Canvas(modifier = Modifier.fillMaxSize().testTag("camera_framing_overlay")) {
      val left = (size.width - frameW) / 2f
      val top = (size.height - frameH) / 2f
      val cornerRadiusPx = frameW * 0.068f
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
      drawPath(path = scrimPath, color = Color.Black.copy(alpha = 0.42f))

      // Semi-transparent card zone fill
      drawRoundRect(
        color = zoneColor.copy(alpha = if (isZoneGreen) 0.14f else 0.16f),
        topLeft = Offset(left, top),
        size = Size(frameW, frameH),
        cornerRadius = cr,
      )

      // Thin rounded border
      drawRoundRect(
        color = zoneColor.copy(alpha = 0.92f),
        topLeft = Offset(left, top),
        size = Size(frameW, frameH),
        cornerRadius = cr,
        style = Stroke(width = 2.dp.toPx()),
      )

      // Small circle target on zone center (align with central diamond of Ace of Diamonds)
      val cx = size.width * 0.5f
      val cy = size.height * 0.5f
      val targetR = frameW * 0.105f
      drawCircle(
        color = zoneColor.copy(alpha = 0.22f),
        radius = targetR,
        center = Offset(cx, cy),
      )
      drawCircle(
        color = zoneColor.copy(alpha = 0.90f),
        radius = targetR,
        center = Offset(cx, cy),
        style = Stroke(width = 1.6.dp.toPx()),
      )
      drawCircle(
        color = zoneColor.copy(alpha = 0.90f),
        radius = 2.5.dp.toPx(),
        center = Offset(cx, cy),
      )
    }

    // Live hint pill above the centered 5:7 zone
    val hintText = if (isZoneGreen) "Ready" else if (liveHint == LiveHint.READY) "Hold steady..." else liveHint.text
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
        color = Color.Black.copy(alpha = 0.68f),
        border = BorderStroke(width = 1.dp, color = zoneColor.copy(alpha = 0.78f)),
      ) {
        Text(
          text = hintText,
          color = if (isZoneGreen) ZoneGreen else Color.White,
          fontSize = 13.sp,
          fontWeight = FontWeight.SemiBold,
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

    // Bottom shutter button (always usable, manual capture ONLY, full-res processing)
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
            .border(3.dp, if (isZoneGreen) ZoneGreen else Color.White, CircleShape)
            .padding(6.dp)
            .clip(CircleShape)
            .background(if (isCapturing) ChampagneGold.copy(alpha = 0.7f) else Color.White)
            .clickable(enabled = !isCapturing) {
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

                    val guideQuad =
                      bitmap?.let { bmp ->
                        computeGuideQuadOnBitmap(
                          bitmapWidth = bmp.width,
                          bitmapHeight = bmp.height,
                          viewWidth = viewWidthPxState,
                          viewHeight = viewHeightPxState,
                          frameWidth = frameWidthPxState,
                          frameHeight = frameHeightPxState,
                        )
                      } ?: DetectedCardQuad(
                        topLeft = PointF2D(0.30f, 0.25f),
                        topRight = PointF2D(0.70f, 0.25f),
                        bottomRight = PointF2D(0.70f, 0.75f),
                        bottomLeft = PointF2D(0.30f, 0.75f),
                      )

                    mainExecutor.execute {
                      isCapturing = false
                      if (bitmap != null) {
                        onPhotoCaptured(bitmap, guideQuad)
                      } else {
                        captureError = "Failed to decode captured photo"
                      }
                    }
                  }

                  override fun onError(exception: ImageCaptureException) {
                    mainExecutor.execute {
                      isCapturing = false
                      captureError = "Capture failed, please try again"
                    }
                  }
                },
              )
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
 * Maps the centered 5:7 screen guide rectangle into exact normalized [0..1] bitmap coordinates
 * under PreviewView.ScaleType.FILL_CENTER.
 */
private fun computeGuideQuadOnBitmap(
  bitmapWidth: Int,
  bitmapHeight: Int,
  viewWidth: Float,
  viewHeight: Float,
  frameWidth: Float,
  frameHeight: Float,
): DetectedCardQuad {
  val bmpW = bitmapWidth.toFloat().coerceAtLeast(1f)
  val bmpH = bitmapHeight.toFloat().coerceAtLeast(1f)
  val vw = viewWidth.coerceAtLeast(1f)
  val vh = viewHeight.coerceAtLeast(1f)
  val fillScale = max(vw / bmpW, vh / bmpH)
  val normW = ((frameWidth / fillScale) / bmpW).coerceIn(0.15f, 0.90f)
  val normH = ((frameHeight / fillScale) / bmpH).coerceIn(0.15f, 0.90f)
  val left = (0.5f - normW * 0.5f).coerceIn(0f, 1f)
  val right = (0.5f + normW * 0.5f).coerceIn(0f, 1f)
  val top = (0.5f - normH * 0.5f).coerceIn(0f, 1f)
  val bottom = (0.5f + normH * 0.5f).coerceIn(0f, 1f)
  return DetectedCardQuad(
    topLeft = PointF2D(left, top),
    topRight = PointF2D(right, top),
    bottomRight = PointF2D(right, bottom),
    bottomLeft = PointF2D(left, bottom),
  )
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

/**
 * Decodes full-resolution ImageCapture JPEG (capped at 4096px longest side only to prevent OOM
 * on extreme 50MP+ binned sensors while preserving native camera sharpness).
 */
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

  val maxDim = 4096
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
