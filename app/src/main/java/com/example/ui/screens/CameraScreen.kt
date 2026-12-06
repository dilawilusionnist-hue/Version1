package com.example.ui.screens

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.hardware.camera2.CaptureRequest
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.util.Size as AndroidSize
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.exifinterface.media.ExifInterface
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.runtime.rememberUpdatedState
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
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.graphics.scale
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.BuildConfig
import com.example.R
import com.example.magic.CardAssetLoader
import com.example.magic.CardDetectionDebugInfo
import com.example.magic.DetectionMode
import com.example.magic.JokerReferenceDetector
import com.example.magic.JokerReferenceManager
import com.example.magic.LiveCardAnalyzer
import com.example.magic.LiveCardAnalyzer.LiveHint
import com.example.magic.MagicPipelineConstants
import com.example.magic.MediaPipeHandSegmenter
import com.example.magic.OpenCvInitializer
import com.example.model.CardReadinessState
import com.example.model.DetectedCardQuad
import com.example.model.GuideBoxNormalized
import com.example.model.PerformanceCardType
import com.example.model.PointF2D
import com.example.ui.theme.ChampagneGold
import com.example.ui.theme.MindPrintPurple
import com.example.ui.theme.MindPrintPurpleBorder
import com.example.ui.theme.MindPrintPurpleBright
import com.example.ui.theme.MutedText
import com.example.ui.theme.ObsidianBg
import com.example.ui.theme.ObsidianBorder
import com.example.ui.theme.ObsidianCard
import com.example.ui.theme.SilverText
import java.io.ByteArrayInputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

private val ZoneRed = Color(0xFFEF4444)
private val ZoneGreen = Color(0xFF22C55E)

data class CapturedCameraPayload(
  val workingBitmap: Bitmap,
  val originalWidth: Int,
  val originalHeight: Int,
  val decodeMs: Long,
  val guideQuad: DetectedCardQuad,
  val previewQuad: DetectedCardQuad? = null,
  val cardType: PerformanceCardType = PerformanceCardType.WHITE_CARD,
)

/**
 * Camera screen with a centered 5:7 RED -> GREEN live feedback zone (70% of screen width),
 * corner brackets, and small center target circle for aligning the spectator card.
 * Supports locked [PerformanceCardType.WHITE_CARD] or [PerformanceCardType.JOKER_CARD] detection.
 * Manual shutter is always usable; when [autoCaptureEnabled] is ON, staying GREEN for 0.5 s
 * automatically triggers the exact same full-resolution capture path.
 */
@Composable
fun CameraScreen(
  cardType: PerformanceCardType = PerformanceCardType.WHITE_CARD,
  autoCaptureEnabled: Boolean = false,
  detectionMode: DetectionMode = DetectionMode.CLASSIC,
  onDetectionModeChanged: (DetectionMode) -> Unit = {},
  onPhotoCaptured: (CapturedCameraPayload) -> Unit,
  onBack: () -> Unit,
) {
  BackHandler { onBack() }

  val context = LocalContext.current
  val haptic = LocalHapticFeedback.current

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

  LaunchedEffect(cardType) {
    if (!hasCameraPermission) {
      permissionLauncher.launch(Manifest.permission.CAMERA)
    }
    // Pre-warm OpenCV, MediaPipe models, 52 Bicycle assets, and Joker features when needed
    withContext(Dispatchers.Default) {
      OpenCvInitializer.ensureLoaded()
      CardAssetLoader.preloadAllInBackground(context)
      MediaPipeHandSegmenter.warmUp(context)
      if (cardType == PerformanceCardType.JOKER_CARD) {
        JokerReferenceManager.ensureReady(context)
      }
    }
  }

  if (!hasCameraPermission) {
    CameraPermissionFallback(
      onRequestPermission = { permissionLauncher.launch(Manifest.permission.CAMERA) },
      onOpenSettings = {
        runCatching {
          val intent =
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
              data = Uri.fromParts("package", context.packageName, null)
            }
          context.startActivity(intent)
        }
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
  var flashMode by remember { mutableIntStateOf(ImageCapture.FLASH_MODE_OFF) }
  var isCapturing by remember { mutableStateOf(false) }
  var captureError by remember { mutableStateOf<String?>(null) }
  var boundCamera by remember { mutableStateOf<Camera?>(null) }
  var tapFocusPoint by remember { mutableStateOf<Offset?>(null) }

  var liveHint by remember { mutableStateOf(LiveHint.CARD_NOT_DETECTED) }
  var customHintText by remember { mutableStateOf<String?>(null) }
  var softHint by remember { mutableStateOf<LiveHint?>(null) }
  var debugInfo by remember(cardType) {
    mutableStateOf(
      CardDetectionDebugInfo(
        mode = if (cardType == PerformanceCardType.JOKER_CARD) DetectionMode.JOKER else detectionMode,
      ),
    )
  }
  var showDebugHud by remember { mutableStateOf(false) }
  var isZoneGreen by remember { mutableStateOf(false) }
  var readySinceMs by remember { mutableLongStateOf(0L) }
  val latestDetectionMode by rememberUpdatedState(detectionMode)
  val latestCardType by rememberUpdatedState(cardType)
  val jokerDetector = remember { JokerReferenceDetector() }

  var viewWidthPxState by remember { mutableFloatStateOf(1f) }
  var viewHeightPxState by remember { mutableFloatStateOf(1f) }
  var frameWidthPxState by remember { mutableFloatStateOf(1f) }
  var frameHeightPxState by remember { mutableFloatStateOf(1f) }

  val lastAnalyzedMs = remember { AtomicLong(0L) }
  val readyQuadHistory = remember { ArrayDeque<DetectedCardQuad>(MagicPipelineConstants.PREVIEW_QUAD_SMOOTH_FRAMES + 1) }
  val mainExecutor = remember(context) { ContextCompat.getMainExecutor(context) }
  val captureScope = androidx.compose.runtime.rememberCoroutineScope()

  val previewView = remember {
    PreviewView(context).apply {
      scaleType = PreviewView.ScaleType.FILL_CENTER
      implementationMode = PreviewView.ImplementationMode.COMPATIBLE
    }
  }

  // Fire ONE subtle haptic click + lock AE/AF/AWB when RED -> GREEN; unlock when leaving GREEN
  var previousGreen by remember { mutableStateOf(false) }
  var autoCaptureFiredForHold by remember { mutableStateOf(false) }
  LaunchedEffect(isZoneGreen, boundCamera, viewWidthPxState, viewHeightPxState) {
    val cam = boundCamera
    if (isZoneGreen && !previousGreen) {
      triggerReadyHaptic(context, haptic)
      if (cam != null && MagicPipelineConstants.ENABLE_AE_AF_LOCK && viewWidthPxState > 1f && viewHeightPxState > 1f) {
        runCatching {
          val centerPt = previewView.meteringPointFactory.createPoint(viewWidthPxState * 0.5f, viewHeightPxState * 0.5f, 0.42f)
          val lockAction =
            FocusMeteringAction.Builder(
              centerPt,
              FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE or FocusMeteringAction.FLAG_AWB,
            )
              .disableAutoCancel()
              .build()
          cam.cameraControl.startFocusAndMetering(lockAction)
        }
      }
    }
    if (!isZoneGreen) {
      autoCaptureFiredForHold = false
      if (previousGreen && cam != null && MagicPipelineConstants.ENABLE_AE_AF_LOCK) {
        runCatching {
          cam.cameraControl.cancelFocusAndMetering()
          val centerPt = previewView.meteringPointFactory.createPoint(viewWidthPxState * 0.5f, viewHeightPxState * 0.5f, 0.42f)
          val contAction =
            FocusMeteringAction.Builder(
              centerPt,
              FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE or FocusMeteringAction.FLAG_AWB,
            )
              .setAutoCancelDuration(3, TimeUnit.SECONDS)
              .build()
          cam.cameraControl.startFocusAndMetering(contAction)
        }
      }
    }
    previousGreen = isZoneGreen
  }

  LaunchedEffect(tapFocusPoint) {
    if (tapFocusPoint != null) {
      delay(900)
      tapFocusPoint = null
    }
  }

  val sharedAspectSelector = remember {
    ResolutionSelector.Builder()
      .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
      .build()
  }
  val captureResolutionSelector = remember {
    ResolutionSelector.Builder()
      .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
      .setResolutionStrategy(
        ResolutionStrategy(
          AndroidSize(2400, 1800),
          ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER,
        ),
      )
      .build()
  }
  val imageCapture = remember {
    val builder =
      ImageCapture.Builder()
        .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
        .setResolutionSelector(captureResolutionSelector)
    applyHardwareStabilization(builder)
    builder.build()
  }
  val imageAnalysis = remember {
    val analysisRes =
      ResolutionSelector.Builder()
        .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
        .setResolutionStrategy(
          ResolutionStrategy(
            AndroidSize(MagicPipelineConstants.PREVIEW_ANALYSIS_MAX_DIM, MagicPipelineConstants.PREVIEW_ANALYSIS_MAX_DIM),
            ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER,
          ),
        )
        .build()
    ImageAnalysis.Builder()
      .setResolutionSelector(analysisRes)
      .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
      .build()
  }

  LaunchedEffect(flashMode) { imageCapture.flashMode = flashMode }

  val performCapture: () -> Unit = {
    if (!isCapturing && !isDisposed.get()) {
      isCapturing = true
      captureError = null
      val mirrorFront = lensFacing == CameraSelector.LENS_FACING_FRONT
      val averagedPreviewSnapshot = LiveCardAnalyzer.averageQuads(readyQuadHistory.toList())
      val vwSnap = viewWidthPxState
      val vhSnap = viewHeightPxState
      val fwSnap = frameWidthPxState
      val fhSnap = frameHeightPxState

      captureScope.launch {
        val decoded =
          withContext(Dispatchers.Default) {
            if (MagicPipelineConstants.ENABLE_BURST_SHARPNESS_SELECT) {
              captureSharpestBurstFrame(
                imageCapture = imageCapture,
                executor = cameraExecutor,
                mirror = mirrorFront,
                burstCount = MagicPipelineConstants.BURST_CAPTURE_COUNT,
                budgetMs = MagicPipelineConstants.BURST_CAPTURE_BUDGET_MS,
              )
            } else {
              captureSingleDecodedFrame(imageCapture, cameraExecutor, mirrorFront)
            }
          }

        if (MagicPipelineConstants.ENABLE_AE_AF_LOCK) {
          runCatching { boundCamera?.cameraControl?.cancelFocusAndMetering() }
        }

        val guideQuad =
          decoded?.let { d ->
            computeGuideQuadOnBitmap(
              bitmapWidth = d.bitmap.width,
              bitmapHeight = d.bitmap.height,
              viewWidth = vwSnap,
              viewHeight = vhSnap,
              frameWidth = fwSnap,
              frameHeight = fhSnap,
            )
          } ?: DetectedCardQuad(
            topLeft = PointF2D(0.15f, 0.22f),
            topRight = PointF2D(0.85f, 0.22f),
            bottomRight = PointF2D(0.85f, 0.78f),
            bottomLeft = PointF2D(0.15f, 0.78f),
          )

        isCapturing = false
        if (decoded != null) {
          onPhotoCaptured(
            CapturedCameraPayload(
              workingBitmap = decoded.bitmap,
              originalWidth = decoded.originalWidth,
              originalHeight = decoded.originalHeight,
              decodeMs = decoded.decodeMs,
              guideQuad = guideQuad,
              previewQuad = averagedPreviewSnapshot,
              cardType = latestCardType,
            ),
          )
        } else {
          captureError = "Capture failed, please try again"
        }
      }
    }
  }

  LaunchedEffect(isZoneGreen, autoCaptureEnabled, isCapturing) {
    if (autoCaptureEnabled && isZoneGreen && !isCapturing && !autoCaptureFiredForHold) {
      delay(MagicPipelineConstants.AUTO_CAPTURE_HOLD_MS)
      if (autoCaptureEnabled && isZoneGreen && !isCapturing && !autoCaptureFiredForHold) {
        autoCaptureFiredForHold = true
        performCapture()
      }
    }
  }

  LaunchedEffect(lensFacing, cardType) {
    liveHint = LiveHint.CARD_NOT_DETECTED
    customHintText = null
    isZoneGreen = false
    readySinceMs = 0L
    readyQuadHistory.clear()
    jokerDetector.resetPreviewSmoothing()

    val providerFuture = ProcessCameraProvider.getInstance(context)
    providerFuture.addListener(
      {
        val cameraProvider =
          try {
            providerFuture.get()
          } catch (_: Exception) {
            captureError = "Camera unavailable on this device"
            return@addListener
          }
        val previewBuilder =
          Preview.Builder()
            .setResolutionSelector(sharedAspectSelector)
        applyHardwareStabilization(previewBuilder)
        val preview =
          previewBuilder
            .build()
            .also { it.surfaceProvider = previewView.surfaceProvider }
        val selector = CameraSelector.Builder().requireLensFacing(lensFacing).build()

        imageAnalysis.setAnalyzer(analysisExecutor) { image ->
          if (isDisposed.get() || isCapturing) {
            image.close()
            return@setAnalyzer
          }
          val now = SystemClock.elapsedRealtime()
          val prev = lastAnalyzedMs.get()
          // 8-10 fps real-time preview analysis
          if (now - prev < MagicPipelineConstants.PREVIEW_ANALYSIS_INTERVAL_MS) {
            image.close()
            return@setAnalyzer
          }
          lastAnalyzedMs.set(now)

          val activeCardType = latestCardType
          val mirror = lensFacing == CameraSelector.LENS_FACING_FRONT

          var jokerCustomTip: String? = null
          val result =
            try {
              when (activeCardType) {
                PerformanceCardType.WHITE_CARD -> {
                  LiveCardAnalyzer.analyzePreviewFrameWithQuad(
                    image = image,
                    mirror = mirror,
                    viewWidth = viewWidthPxState,
                    viewHeight = viewHeightPxState,
                    frameWidth = frameWidthPxState,
                    frameHeight = frameHeightPxState,
                    mode = latestDetectionMode,
                  )
                }

                PerformanceCardType.JOKER_CARD -> {
                  if (!OpenCvInitializer.ensureLoaded()) {
                    LiveCardAnalyzer.LiveAnalysisResult(
                      hint = LiveHint.CARD_NOT_DETECTED,
                      debugInfo = CardDetectionDebugInfo(mode = DetectionMode.JOKER, failingGate = "OPENCV_LOADING"),
                    )
                  } else {
                    val bgr = LiveCardAnalyzer.yuvImageProxyToUprightBgr(image, mirror)
                    if (bgr == null) {
                      jokerCustomTip = "Point camera at the Joker card"
                      LiveCardAnalyzer.LiveAnalysisResult(
                        hint = LiveHint.CARD_NOT_DETECTED,
                        debugInfo = CardDetectionDebugInfo(mode = DetectionMode.JOKER, failingGate = "FRAME_EMPTY"),
                      )
                    } else {
                      try {
                        val imgW = bgr.cols().toFloat().coerceAtLeast(1f)
                        val imgH = bgr.rows().toFloat().coerceAtLeast(1f)
                        val fillScale = max(viewWidthPxState / imgW, viewHeightPxState / imgH).coerceAtLeast(1e-3f)
                        val guideW = ((frameWidthPxState / fillScale) / imgW).coerceIn(0.25f, 0.94f)
                        val guideH = ((frameHeightPxState / fillScale) / imgH).coerceIn(0.25f, 0.94f)
                        val jokerState =
                          jokerDetector.analyzeUprightMat(
                            context = context,
                            bgr = bgr,
                            guideBox = GuideBoxNormalized(0.5f, 0.5f, guideW, guideH),
                            nowMs = now,
                          )
                        jokerCustomTip = jokerState.tipText
                        val mappedHint =
                          when (jokerState.readiness) {
                            CardReadinessState.READY -> LiveHint.READY
                            CardReadinessState.HOLD_STEADY -> LiveHint.HOLD_STRAIGHT
                            CardReadinessState.LOOKING -> LiveHint.CARD_NOT_DETECTED
                          }
                        LiveCardAnalyzer.LiveAnalysisResult(
                          hint = mappedHint,
                          normalizedQuad = jokerState.smoothedQuad,
                          debugInfo = jokerState.diagnostics ?: CardDetectionDebugInfo(mode = DetectionMode.JOKER),
                        )
                      } finally {
                        bgr.release()
                      }
                    }
                  }
                }
              }
            } catch (_: Exception) {
              LiveCardAnalyzer.LiveAnalysisResult(
                hint = LiveHint.CARD_NOT_DETECTED,
                debugInfo =
                  CardDetectionDebugInfo(
                    mode = if (activeCardType == PerformanceCardType.JOKER_CARD) DetectionMode.JOKER else latestDetectionMode,
                    failingGate = "ANALYZER_EXCEPTION",
                  ),
              )
            } finally {
              image.close()
            }

          mainExecutor.execute {
            if (isDisposed.get()) return@execute
            val hint = result.hint
            liveHint = hint
            customHintText = if (activeCardType == PerformanceCardType.JOKER_CARD) jokerCustomTip else null
            softHint =
              if (activeCardType == PerformanceCardType.WHITE_CARD &&
                hint.isReady &&
                latestDetectionMode == DetectionMode.ENHANCED
              ) {
                result.softHint
              } else {
                null
              }
            debugInfo = result.debugInfo
            val ts = SystemClock.elapsedRealtime()
            if (hint.isReady) {
              if (readySinceMs == 0L) {
                readySinceMs = ts
              }
              result.normalizedQuad?.let { q ->
                readyQuadHistory.addLast(q)
                while (readyQuadHistory.size > MagicPipelineConstants.PREVIEW_QUAD_SMOOTH_FRAMES) {
                  readyQuadHistory.removeFirst()
                }
              }
              val requiredHold =
                if (activeCardType == PerformanceCardType.JOKER_CARD) {
                  MagicPipelineConstants.JOKER_READY_HOLD_MS
                } else {
                  MagicPipelineConstants.READY_HOLD_MS
                }
              isZoneGreen = (ts - readySinceMs) >= requiredHold
            } else {
              readySinceMs = 0L
              isZoneGreen = false
              if (hint == LiveHint.CARD_NOT_DETECTED || hint == LiveHint.NOT_ENOUGH_LIGHT) {
                readyQuadHistory.clear()
              }
            }
          }
        }

        try {
          cameraProvider.unbindAll()
          val cam =
            cameraProvider.bindToLifecycle(
              lifecycleOwner,
              selector,
              preview,
              imageCapture,
              imageAnalysis,
            )
          boundCamera = cam
          // Strictly lock 1x optical zoom (disable digital zoom) & kick off centered 5:7 AF/AE/AWB metering
          runCatching {
            cam.cameraControl.setZoomRatio(1f)
            val centerPt = previewView.meteringPointFactory.createPoint(
              viewWidthPxState.coerceAtLeast(2f) * 0.5f,
              viewHeightPxState.coerceAtLeast(2f) * 0.5f,
              0.42f,
            )
            val focusAction =
              FocusMeteringAction.Builder(
                centerPt,
                FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE or FocusMeteringAction.FLAG_AWB,
              )
                .setAutoCancelDuration(3, TimeUnit.SECONDS)
                .build()
            cam.cameraControl.startFocusAndMetering(focusAction)
          }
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

    // Centered 5:7 guide zone (~70% of screen width)
    val maxFrameW = viewW * MagicPipelineConstants.GUIDE_WIDTH_FRACTION
    val maxFrameH = viewH * MagicPipelineConstants.GUIDE_HEIGHT_MAX_FRACTION
    val frameW = min(maxFrameW, maxFrameH * MagicPipelineConstants.CARD_ASPECT_RATIO)
    val frameH = frameW / MagicPipelineConstants.CARD_ASPECT_RATIO

    viewWidthPxState = viewW
    viewHeightPxState = viewH
    frameWidthPxState = frameW
    frameHeightPxState = frameH

    AndroidView(
      factory = { previewView },
      modifier =
        Modifier
          .fillMaxSize()
          .pointerInput(boundCamera) {
            detectTapGestures { offset ->
              tapFocusPoint = offset
              boundCamera?.let { cam ->
                runCatching {
                  val pt = previewView.meteringPointFactory.createPoint(offset.x, offset.y, 0.22f)
                  val action =
                    FocusMeteringAction.Builder(
                      pt,
                      FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE or FocusMeteringAction.FLAG_AWB,
                    )
                      .setAutoCancelDuration(3, TimeUnit.SECONDS)
                      .build()
                  cam.cameraControl.startFocusAndMetering(action)
                }
              }
            }
          },
    )

    // Semi-transparent RED -> GREEN card zone + outside scrim + corner marks + center target circle
    Canvas(modifier = Modifier.fillMaxSize().testTag("camera_framing_overlay")) {
      val left = (size.width - frameW) / 2f
      val top = (size.height - frameH) / 2f
      val right = left + frameW
      val bottom = top + frameH
      val cornerRadiusPx = frameW * 0.056f
      val cr = CornerRadius(cornerRadiusPx, cornerRadiusPx)

      val scrimPath =
        Path().apply {
          fillType = PathFillType.EvenOdd
          addRect(Rect(Offset.Zero, size))
          addRoundRect(RoundRect(rect = Rect(left, top, right, bottom), cornerRadius = cr))
        }
      drawPath(path = scrimPath, color = Color.Black.copy(alpha = 0.42f))

      // Semi-transparent card zone fill
      drawRoundRect(
        color = zoneColor.copy(alpha = if (isZoneGreen) 0.14f else 0.15f),
        topLeft = Offset(left, top),
        size = Size(frameW, frameH),
        cornerRadius = cr,
      )

      // Thin rounded border
      drawRoundRect(
        color = zoneColor.copy(alpha = 0.90f),
        topLeft = Offset(left, top),
        size = Size(frameW, frameH),
        cornerRadius = cr,
        style = Stroke(width = 1.8.dp.toPx()),
      )

      // 4 crisp corner bracket marks
      val markLen = frameW * 0.09f
      val markStroke = 3.2.dp.toPx()
      val bracketColor = zoneColor
      // Top-Left
      drawLine(bracketColor, Offset(left, top + markLen), Offset(left, top), markStroke, StrokeCap.Round)
      drawLine(bracketColor, Offset(left, top), Offset(left + markLen, top), markStroke, StrokeCap.Round)
      // Top-Right
      drawLine(bracketColor, Offset(right - markLen, top), Offset(right, top), markStroke, StrokeCap.Round)
      drawLine(bracketColor, Offset(right, top), Offset(right, top + markLen), markStroke, StrokeCap.Round)
      // Bottom-Right
      drawLine(bracketColor, Offset(right, bottom - markLen), Offset(right, bottom), markStroke, StrokeCap.Round)
      drawLine(bracketColor, Offset(right, bottom), Offset(right - markLen, bottom), markStroke, StrokeCap.Round)
      // Bottom-Left
      drawLine(bracketColor, Offset(left + markLen, bottom), Offset(left, bottom), markStroke, StrokeCap.Round)
      drawLine(bracketColor, Offset(left, bottom), Offset(left, bottom - markLen), markStroke, StrokeCap.Round)

      // Small center target circle for card alignment
      val cx = size.width * 0.5f
      val cy = size.height * 0.5f
      val targetR = frameW * 0.090f
      drawCircle(color = zoneColor.copy(alpha = 0.18f), radius = targetR, center = Offset(cx, cy))
      drawCircle(
        color = zoneColor.copy(alpha = 0.92f),
        radius = targetR,
        center = Offset(cx, cy),
        style = Stroke(width = 1.6.dp.toPx()),
      )
      drawCircle(color = zoneColor.copy(alpha = 0.92f), radius = 2.5.dp.toPx(), center = Offset(cx, cy))

      tapFocusPoint?.let { tap ->
        drawCircle(
          color = ChampagneGold.copy(alpha = 0.92f),
          radius = 28.dp.toPx(),
          center = tap,
          style = Stroke(width = 2.dp.toPx()),
        )
      }
    }

    // Live hint pill above the centered 5:7 zone
    val hintText =
      when {
        isZoneGreen && softHint != null -> "Ready • ${softHint!!.text}"
        isZoneGreen -> "Ready"
        cardType == PerformanceCardType.JOKER_CARD && customHintText != null -> customHintText!!
        liveHint == LiveHint.READY -> "Hold steady..."
        else -> liveHint.text
      }
    val hintOffsetTopDp = with(density) { ((viewH - frameH) / 2f).toDp() } - 48.dp
    Box(
      modifier =
        Modifier
          .fillMaxWidth()
          .padding(top = hintOffsetTopDp.coerceAtLeast(72.dp)),
      contentAlignment = Alignment.Center,
    ) {
      Surface(
        shape = RoundedCornerShape(50),
        color = Color.Black.copy(alpha = 0.68f),
        border = BorderStroke(1.dp, zoneColor.copy(alpha = 0.78f)),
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
          .statusBarsPadding()
          .align(Alignment.TopCenter)
          .padding(horizontal = 20.dp, vertical = 14.dp),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Surface(shape = CircleShape, color = Color.Black.copy(alpha = 0.55f)) {
        IconButton(
          onClick = onBack,
          modifier = Modifier.size(48.dp).testTag("camera_back_button"),
        ) {
          Icon(
            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
            contentDescription = "Back to card selection",
            tint = Color.White,
          )
        }
      }

      Surface(
        shape = RoundedCornerShape(50),
        color =
          if (cardType == PerformanceCardType.JOKER_CARD) {
            MindPrintPurple.copy(alpha = 0.34f)
          } else {
            Color.Black.copy(alpha = 0.58f)
          },
        border =
          BorderStroke(
            1.dp,
            if (cardType == PerformanceCardType.JOKER_CARD) {
              MindPrintPurpleBright.copy(alpha = 0.75f)
            } else {
              Color.White.copy(alpha = 0.32f)
            },
          ),
        modifier = Modifier.testTag("camera_card_type_pill"),
      ) {
        Text(
          text =
            if (cardType == PerformanceCardType.JOKER_CARD) {
              stringResource(R.string.card_type_joker_title)
            } else {
              stringResource(R.string.card_type_white_title)
            },
          color = if (cardType == PerformanceCardType.JOKER_CARD) MindPrintPurpleBright else Color.White,
          fontSize = 12.sp,
          fontWeight = FontWeight.SemiBold,
          modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
        )
      }

      Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Surface(shape = CircleShape, color = Color.Black.copy(alpha = 0.55f)) {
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

        Surface(shape = CircleShape, color = Color.Black.copy(alpha = 0.55f)) {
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

    // Bottom shutter button + subtle build/version stamp
    Column(
      modifier =
        Modifier
          .fillMaxWidth()
          .navigationBarsPadding()
          .align(Alignment.BottomCenter)
          .padding(bottom = 12.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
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

      Spacer(modifier = Modifier.height(10.dp))

      // Subtle version stamp at the bottom of the camera screen (long-press opens hidden Debug HUD)
      Text(
        text = "v${BuildConfig.VERSION_NAME} build ${BuildConfig.VERSION_CODE} ${BuildConfig.BUILD_TIME}",
        color = Color.White.copy(alpha = 0.58f),
        fontSize = 10.sp,
        fontWeight = FontWeight.Normal,
        modifier =
          Modifier
            .pointerInput(Unit) {
              detectTapGestures(
                onLongPress = {
                  haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                  showDebugHud = true
                },
              )
            }
            .padding(horizontal = 16.dp, vertical = 10.dp)
            .testTag("camera_version_stamp"),
      )
    }

    if (showDebugHud) {
      CameraDebugHudOverlay(
        cardType = cardType,
        debugInfo = debugInfo,
        selectedMode = detectionMode,
        onSelectMode = { mode ->
          debugInfo = debugInfo.copy(mode = mode)
          onDetectionModeChanged(mode)
        },
        onDismiss = { showDebugHud = false },
        modifier =
          Modifier
            .align(Alignment.Center)
            .padding(horizontal = 20.dp)
            .testTag("camera_debug_hud"),
      )
    }
  }
}

@Composable
private fun CameraDebugHudOverlay(
  cardType: PerformanceCardType,
  debugInfo: CardDetectionDebugInfo,
  selectedMode: DetectionMode,
  onSelectMode: (DetectionMode) -> Unit,
  onDismiss: () -> Unit,
  modifier: Modifier = Modifier,
) {
  Surface(
    shape = RoundedCornerShape(20.dp),
    color = ObsidianCard.copy(alpha = 0.95f),
    border =
      BorderStroke(
        1.dp,
        if (cardType == PerformanceCardType.JOKER_CARD) {
          MindPrintPurpleBorder
        } else {
          ChampagneGold.copy(alpha = 0.65f)
        },
      ),
    modifier = modifier.widthIn(max = 380.dp).fillMaxWidth(),
  ) {
    Column(
      modifier = Modifier.padding(18.dp),
      verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text(
          text = "Detection Debug HUD",
          style = MaterialTheme.typography.titleMedium,
          color = if (cardType == PerformanceCardType.JOKER_CARD) MindPrintPurpleBright else ChampagneGold,
          fontWeight = FontWeight.SemiBold,
        )
        Text(
          text = "v${BuildConfig.VERSION_NAME}",
          style = MaterialTheme.typography.labelMedium,
          color = MutedText,
          fontFamily = FontFamily.Monospace,
        )
      }

      Column(
        modifier =
          Modifier
            .fillMaxWidth()
            .background(ObsidianBg.copy(alpha = 0.8f), RoundedCornerShape(12.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
      ) {
        DebugMetricLine(
          "Card mode",
          if (cardType == PerformanceCardType.JOKER_CARD) "Joker Card (Locked)" else "White Card (Locked)",
        )
        DebugMetricLine("Threshold", debugInfo.thresholdSummary)
        DebugMetricLine(
          if (cardType == PerformanceCardType.JOKER_CARD) "Inliers" else "Corners found",
          "${debugInfo.cornersFound}",
        )
        DebugMetricLine(
          "Aspect ratio",
          if (debugInfo.aspectRatio > 0f) "%.3f (target 0.714)".format(debugInfo.aspectRatio) else "-",
        )
        DebugMetricLine(
          "Tilt / Skew",
          "%.1f° / %.1f°".format(debugInfo.tiltDeg, debugInfo.skewDeg),
        )
        DebugMetricLine(
          "Area %",
          "%.1f%% guide | %.1f%% frame".format(debugInfo.areaPercentOfGuide, debugInfo.areaPercentOfFrame),
        )
        if (cardType == PerformanceCardType.WHITE_CARD) {
          DebugMetricLine("Blank score", debugInfo.blankScore)
        }
        DebugMetricLine("Failing gate", debugInfo.failingGate)
        if (cardType == PerformanceCardType.WHITE_CARD && selectedMode == DetectionMode.ENHANCED) {
          DebugMetricLine("Soft hint", debugInfo.softAdvisory ?: "none (non-blocking)")
        }
      }

      if (cardType == PerformanceCardType.WHITE_CARD) {
        Spacer(modifier = Modifier.height(4.dp))
        Text(
          text = "White card analyzer (Classic = restored baseline)",
          style = MaterialTheme.typography.labelMedium,
          color = SilverText,
        )
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
          listOf(DetectionMode.CLASSIC, DetectionMode.ENHANCED).forEach { mode ->
            val isSelected = selectedMode == mode
            OutlinedButton(
              onClick = { onSelectMode(mode) },
              border = BorderStroke(1.dp, if (isSelected) ChampagneGold else ObsidianBorder),
              colors =
                ButtonDefaults.outlinedButtonColors(
                  containerColor = if (isSelected) ChampagneGold.copy(alpha = 0.18f) else ObsidianBg,
                  contentColor = if (isSelected) ChampagneGold else SilverText,
                ),
              modifier =
                Modifier
                  .weight(1f)
                  .height(48.dp)
                  .testTag("detection_mode_${mode.name.lowercase()}"),
            ) {
              Text(
                text = if (mode == DetectionMode.CLASSIC) "Classic" else "Enhanced",
                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
              )
            }
          }
        }
        Text(
          text = "In Enhanced mode, extra checks show soft hints only and never block Green or capture.",
          style = MaterialTheme.typography.bodySmall,
          color = MutedText,
        )
      }

      Button(
        onClick = onDismiss,
        colors =
          ButtonDefaults.buttonColors(
            containerColor = if (cardType == PerformanceCardType.JOKER_CARD) MindPrintPurple else ChampagneGold,
            contentColor = if (cardType == PerformanceCardType.JOKER_CARD) Color.White else ObsidianBg,
          ),
        modifier = Modifier.fillMaxWidth().height(48.dp).testTag("debug_hud_close"),
      ) {
        Text("Close", fontWeight = FontWeight.SemiBold)
      }
    }
  }
}

@Composable
private fun DebugMetricLine(label: String, value: String) {
  Row(
    modifier = Modifier.fillMaxWidth(),
    horizontalArrangement = Arrangement.SpaceBetween,
  ) {
    Text(
      text = label,
      color = MutedText,
      fontSize = 11.sp,
      fontFamily = FontFamily.Monospace,
    )
    Text(
      text = value,
      color = SilverText,
      fontSize = 11.sp,
      fontWeight = FontWeight.Medium,
      fontFamily = FontFamily.Monospace,
      textAlign = TextAlign.End,
      modifier = Modifier.padding(start = 8.dp),
    )
  }
}

private fun triggerReadyHaptic(
  context: Context,
  haptic: androidx.compose.ui.hapticfeedback.HapticFeedback,
) {
  val performed =
    runCatching {
      val vibrator =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
          val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
          vm?.defaultVibrator
        } else {
          @Suppress("DEPRECATION")
          context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
      if (vibrator != null && vibrator.hasVibrator()) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
          vibrator.vibrate(VibrationEffect.createOneShot(28L, VibrationEffect.DEFAULT_AMPLITUDE))
        } else {
          @Suppress("DEPRECATION")
          vibrator.vibrate(28L)
        }
        true
      } else {
        false
      }
    }.getOrDefault(false)

  if (!performed) {
    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
  }
}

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
  val normW = ((frameWidth / fillScale) / bmpW).coerceIn(0.15f, 0.94f)
  val normH = ((frameHeight / fillScale) / bmpH).coerceIn(0.15f, 0.94f)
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

private data class DecodedWorkingPhoto(
  val bitmap: Bitmap,
  val originalWidth: Int,
  val originalHeight: Int,
  val decodeMs: Long,
)

/**
 * Decodes the captured JPEG using BitmapFactory.Options.inSampleSize to ~1600 px on the long
 * side for sub-second processing, while preserving oriented original pixel bounds for save-time
 * upscaling if needed.
 */
private fun decodeCapturedWorkingBitmap(image: ImageProxy, mirror: Boolean): DecodedWorkingPhoto? {
  val t0 = System.nanoTime()
  val buffer = image.planes[0].buffer
  val bytes = ByteArray(buffer.remaining())
  buffer.get(bytes)

  val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
  BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
  if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

  val exifOrientation =
    runCatching {
      ExifInterface(ByteArrayInputStream(bytes)).getAttributeInt(
        ExifInterface.TAG_ORIENTATION,
        ExifInterface.ORIENTATION_NORMAL,
      )
    }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

  val rotation =
    if (image.imageInfo.rotationDegrees != 0) {
      image.imageInfo.rotationDegrees
    } else {
      when (exifOrientation) {
        ExifInterface.ORIENTATION_ROTATE_90, ExifInterface.ORIENTATION_TRANSPOSE -> 90
        ExifInterface.ORIENTATION_ROTATE_180, ExifInterface.ORIENTATION_FLIP_VERTICAL -> 180
        ExifInterface.ORIENTATION_ROTATE_270, ExifInterface.ORIENTATION_TRANSVERSE -> 270
        else -> 0
      }
    }
  val exifFlipH =
    image.imageInfo.rotationDegrees == 0 &&
      (exifOrientation == ExifInterface.ORIENTATION_FLIP_HORIZONTAL ||
        exifOrientation == ExifInterface.ORIENTATION_TRANSPOSE ||
        exifOrientation == ExifInterface.ORIENTATION_TRANSVERSE)

  val swapDims = rotation == 90 || rotation == 270
  val origW = if (swapDims) bounds.outHeight else bounds.outWidth
  val origH = if (swapDims) bounds.outWidth else bounds.outHeight

  val targetMax = MagicPipelineConstants.WORKING_PHOTO_MAX_DIM
  var sampleSize = 1
  while (max(bounds.outWidth, bounds.outHeight) / sampleSize >= targetMax * 2) {
    sampleSize *= 2
  }

  var raw: Bitmap? = null
  var attemptSample = sampleSize
  repeat(3) {
    if (raw != null) return@repeat
    val decodeOpts =
      BitmapFactory.Options().apply {
        inSampleSize = attemptSample
        inScaled = false
        inPreferredConfig = Bitmap.Config.ARGB_8888
      }
    raw =
      try {
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
      } catch (_: OutOfMemoryError) {
        attemptSample *= 2
        null
      }
  }
  val decodedRaw = raw ?: return null

  val effectiveMirror = mirror xor exifFlipH
  val matrix = Matrix().apply {
    if (rotation != 0) postRotate(rotation.toFloat())
    if (effectiveMirror) postScale(-1f, 1f)
  }

  val oriented =
    if (rotation != 0 || effectiveMirror) {
      try {
        val transformed = Bitmap.createBitmap(decodedRaw, 0, 0, decodedRaw.width, decodedRaw.height, matrix, true)
        if (transformed != decodedRaw) decodedRaw.recycle()
        transformed
      } catch (_: OutOfMemoryError) {
        decodedRaw
      }
    } else {
      decodedRaw
    }

  val longest = max(oriented.width, oriented.height)
  val working =
    if (longest > targetMax + 120) {
      val scale = targetMax.toFloat() / longest.toFloat()
      val w = (oriented.width * scale).toInt().coerceAtLeast(1)
      val h = (oriented.height * scale).toInt().coerceAtLeast(1)
      try {
        val scaled = oriented.scale(w, h)
        if (scaled != oriented) oriented.recycle()
        scaled
      } catch (_: OutOfMemoryError) {
        oriented
      }
    } else {
      oriented
    }

  val decodeMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
  return DecodedWorkingPhoto(working, origW, origH, decodeMs)
}

@OptIn(ExperimentalCamera2Interop::class)
private fun <T> applyHardwareStabilization(builder: androidx.camera.core.ExtendableBuilder<T>) {
  runCatching {
    Camera2Interop.Extender(builder)
      .setCaptureRequestOption(
        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON,
      )
      .setCaptureRequestOption(
        CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
        CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON,
      )
  }
}

private suspend fun captureSingleDecodedFrame(
  imageCapture: ImageCapture,
  executor: java.util.concurrent.Executor,
  mirror: Boolean,
): DecodedWorkingPhoto? =
  suspendCancellableCoroutine { cont ->
    imageCapture.takePicture(
      executor,
      object : ImageCapture.OnImageCapturedCallback() {
        override fun onCaptureSuccess(image: ImageProxy) {
          val decoded =
            try {
              decodeCapturedWorkingBitmap(image = image, mirror = mirror)
            } finally {
              runCatching { image.close() }
            }
          if (cont.isActive) cont.resume(decoded) else decoded?.bitmap?.recycle()
        }

        override fun onError(exception: ImageCaptureException) {
          if (cont.isActive) cont.resume(null)
        }
      },
    )
  }

/**
 * Rapidly captures up to [burstCount] frames inside [budgetMs] and retains only the frame with
 * the highest center-ROI Laplacian sharpness variance, recycling all other frames immediately.
 * Falls back cleanly to a single frame if burst captures time out or error.
 */
private suspend fun captureSharpestBurstFrame(
  imageCapture: ImageCapture,
  executor: java.util.concurrent.Executor,
  mirror: Boolean,
  burstCount: Int,
  budgetMs: Long,
): DecodedWorkingPhoto? {
  val tStart = SystemClock.elapsedRealtime()
  var best: DecodedWorkingPhoto? = null
  var bestSharpness = -1.0

  for (idx in 0 until burstCount) {
    if (idx > 0 && (SystemClock.elapsedRealtime() - tStart) >= budgetMs) {
      break
    }
    val candidate = captureSingleDecodedFrame(imageCapture, executor, mirror) ?: continue
    val sharpness = measureBitmapCenterLaplacianVariance(candidate.bitmap)
    if (best == null || sharpness > bestSharpness) {
      best?.bitmap?.recycle()
      best = candidate
      bestSharpness = sharpness
    } else {
      candidate.bitmap.recycle()
    }
  }
  return best
}

internal fun measureBitmapCenterLaplacianVariance(bitmap: Bitmap): Double {
  val w = bitmap.width
  val h = bitmap.height
  if (w < 32 || h < 32) return 0.0
  val sw = 180
  val sh = 240
  val x0 = (w * 0.20f).roundToInt().coerceIn(0, w - 2)
  val y0 = (h * 0.20f).roundToInt().coerceIn(0, h - 2)
  val cw = (w * 0.60f).roundToInt().coerceIn(8, w - x0)
  val ch = (h * 0.60f).roundToInt().coerceIn(8, h - y0)

  val stepX = max(1, cw / sw)
  val stepY = max(1, ch / sh)
  val gw = cw / stepX
  val gh = ch / stepY
  if (gw < 8 || gh < 8) return 0.0

  val rowPx = IntArray(cw)
  val luma = DoubleArray(gw * gh)
  for (gy in 0 until gh) {
    bitmap.getPixels(rowPx, 0, cw, x0, y0 + gy * stepY, cw, 1)
    val rowOff = gy * gw
    for (gx in 0 until gw) {
      val c = rowPx[gx * stepX]
      val r = (c ushr 16) and 0xFF
      val g = (c ushr 8) and 0xFF
      val b = c and 0xFF
      luma[rowOff + gx] = 0.299 * r + 0.587 * g + 0.114 * b
    }
  }

  var sum = 0.0
  var sumSq = 0.0
  var n = 0
  for (y in 1 until gh - 1) {
    val row = y * gw
    for (x in 1 until gw - 1) {
      val idx = row + x
      val lap = 4.0 * luma[idx] - luma[idx - 1] - luma[idx + 1] - luma[idx - gw] - luma[idx + gw]
      sum += lap
      sumSq += lap * lap
      n++
    }
  }
  if (n == 0) return 0.0
  val mean = sum / n
  return (sumSq / n) - mean * mean
}
