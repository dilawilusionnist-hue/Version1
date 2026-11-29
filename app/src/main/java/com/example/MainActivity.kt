package com.example

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.model.DetectedCardQuad
import com.example.model.GalleryPhoto
import com.example.ui.screens.ArmedPhotoScreen
import com.example.ui.screens.BlackoutScreen
import com.example.ui.screens.CameraScreen
import com.example.ui.screens.CardAssetGalleryScreen
import com.example.ui.screens.DetectingCardScreen
import com.example.ui.screens.DetectionFailedScreen
import com.example.ui.screens.FakeLockScreen
import com.example.ui.screens.GalleryScreen
import com.example.ui.screens.HomeScreen
import com.example.ui.screens.OptionsScreen
import com.example.ui.screens.ResultScreen
import com.example.ui.theme.ArcanaTheme
import com.example.ui.theme.ObsidianBg
import com.example.viewmodel.AppDestination
import com.example.viewmodel.MagicViewModel
import com.example.viewmodel.PerformanceStage

class MainActivity : ComponentActivity() {

  private val viewModel: MagicViewModel by viewModels()

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge(
      statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
      navigationBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
    )
    WindowCompat.setDecorFitsSystemWindows(window, false)
    viewModel.validateCardAssetsOnStartup()

    setContent {
      ArcanaTheme {
        ArcanaAppRoot(
          viewModel = viewModel,
          onPerformanceModeChanged = { inPerformance ->
            applyPerformanceWindowFlags(inPerformance)
          },
        )
      }
    }
  }

  override fun dispatchKeyEvent(event: KeyEvent): Boolean {
    if (event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN && viewModel.shouldInterceptVolumeDown) {
      if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
        viewModel.onVolumeDownPressed()
      }
      // Consume both ACTION_DOWN and ACTION_UP so the system volume UI never appears
      return true
    }
    return super.dispatchKeyEvent(event)
  }

  private fun applyPerformanceWindowFlags(inPerformance: Boolean) {
    val controller = WindowInsetsControllerCompat(window, window.decorView)
    if (inPerformance) {
      window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
      controller.systemBarsBehavior =
        WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
      controller.hide(WindowInsetsCompat.Type.systemBars())
    } else {
      window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
      controller.show(WindowInsetsCompat.Type.systemBars())
    }
  }
}

@Composable
private fun ArcanaAppRoot(
  viewModel: MagicViewModel,
  onPerformanceModeChanged: (Boolean) -> Unit,
) {
  val context = LocalContext.current
  val destination by viewModel.destination.collectAsStateWithLifecycle()
  val galleryPhotos by viewModel.galleryPhotos.collectAsStateWithLifecycle()
  val lockBackgroundPath by viewModel.lockBackgroundPath.collectAsStateWithLifecycle()
  val lastPerformancePhotoId by viewModel.lastPerformancePhotoId.collectAsStateWithLifecycle()
  val hasRequestedInitialPermissions by
    viewModel.hasRequestedInitialPermissions.collectAsStateWithLifecycle()
  val pinDigits by viewModel.pinDigits.collectAsStateWithLifecycle()
  val wrongPinShakeTrigger by viewModel.wrongPinShakeTrigger.collectAsStateWithLifecycle()
  val showWrongPinText by viewModel.showWrongPinText.collectAsStateWithLifecycle()
  val statusBanner by viewModel.statusBanner.collectAsStateWithLifecycle()
  val assetValidationSummary by viewModel.assetValidationSummary.collectAsStateWithLifecycle()

  // Request camera permission cleanly on first launch
  val cameraPermissionLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
      viewModel.markInitialPermissionsRequested()
    }

  LaunchedEffect(hasRequestedInitialPermissions) {
    if (!hasRequestedInitialPermissions) {
      val granted =
        ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
          PackageManager.PERMISSION_GRANTED
      if (!granted) {
        cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
      } else {
        viewModel.markInitialPermissionsRequested()
      }
    }
  }

  val isImmersivePerformance =
    when (val dest = destination) {
      is AppDestination.Performance -> dest.stage !is PerformanceStage.Result
      is AppDestination.Gallery -> dest.fromPerformance
      else -> false
    }

  DisposableEffect(isImmersivePerformance) {
    onPerformanceModeChanged(isImmersivePerformance)
    onDispose { }
  }

  Box(modifier = Modifier.fillMaxSize().background(ObsidianBg)) {
    when (val dest = destination) {
      is AppDestination.Home -> {
        HomeScreen(
          onPerformanceClick = { viewModel.openPerformance() },
          onOptionsClick = { viewModel.openOptions() },
          onOpenAssetGallery = { viewModel.openAssetGallery() },
        )
      }

      is AppDestination.AssetGallery -> {
        CardAssetGalleryScreen(
          summary = assetValidationSummary,
          onBack = { viewModel.navigateHome() },
        )
      }

      is AppDestination.Options -> {
        OptionsScreen(
          lockBackgroundPath = lockBackgroundPath,
          galleryPhotos = galleryPhotos,
          lastPerformancePhotoId = lastPerformancePhotoId,
          statusBanner = statusBanner,
          onClearStatusBanner = { viewModel.clearStatusBanner() },
          onPickLockBackground = { uri -> viewModel.setLockBackground(uri) },
          onResetLockBackground = { viewModel.resetLockBackground() },
          onAddGalleryPhotos = { uris -> viewModel.addOlderGalleryPhotos(uris) },
          onOpenGallery = { viewModel.openGalleryFromOptions() },
          onResetLastPerformancePhoto = { viewModel.resetAndDeleteLastPerformancePhoto() },
          onBack = { viewModel.navigateHome() },
        )
      }

      is AppDestination.Gallery -> {
        GalleryScreen(
          photos = galleryPhotos,
          selectedPhotoId = dest.selectedPhotoId,
          isImmersivePerformance = dest.fromPerformance,
          onSelectPhoto = { photoId -> viewModel.selectGalleryPhoto(photoId) },
          onBackToHome = { viewModel.navigateHome() },
        )
      }

      is AppDestination.Performance -> {
        PerformanceFlowHost(
          stage = dest.stage,
          lockBackgroundPath = lockBackgroundPath,
          galleryPhotos = galleryPhotos,
          pinDigits = pinDigits,
          wrongPinShakeTrigger = wrongPinShakeTrigger,
          showWrongPinText = showWrongPinText,
          statusBanner = statusBanner,
          onClearStatusBanner = { viewModel.clearStatusBanner() },
          onPhotoCaptured = { bmp, guideQuad -> viewModel.onPhotoCaptured(bmp, guideQuad) },
          onRetake = { viewModel.retakePhoto() },
          onBlackScreenTap = { viewModel.onBlackScreenTapped() },
          onPinDigitPress = { digit -> viewModel.onPinDigitPressed(digit) },
          onPinBackspace = { viewModel.onPinBackspace() },
          onSaveAndShare = { photo ->
            viewModel.saveAndSharePhoto(photo) { shareUri ->
              val shareIntent =
                Intent(Intent.ACTION_SEND).apply {
                  type = "image/jpeg"
                  putExtra(Intent.EXTRA_STREAM, shareUri)
                  addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
              context.startActivity(Intent.createChooser(shareIntent, "Share Photo"))
            }
          },
          onExportDebugImages = { viewModel.exportDebugPipelineImages() },
          onOpenGallery = { viewModel.openGalleryFromResult() },
          onBackToHome = { viewModel.navigateHome() },
        )
      }
    }
  }
}

@Composable
private fun PerformanceFlowHost(
  stage: PerformanceStage,
  lockBackgroundPath: String?,
  galleryPhotos: List<GalleryPhoto>,
  pinDigits: String,
  wrongPinShakeTrigger: Int,
  showWrongPinText: Boolean,
  statusBanner: String?,
  onClearStatusBanner: () -> Unit,
  onPhotoCaptured: (Bitmap, DetectedCardQuad) -> Unit,
  onRetake: () -> Unit,
  onBlackScreenTap: () -> Unit,
  onPinDigitPress: (Char) -> Unit,
  onPinBackspace: () -> Unit,
  onSaveAndShare: (GalleryPhoto) -> Unit,
  onExportDebugImages: () -> Unit,
  onOpenGallery: () -> Unit,
  onBackToHome: () -> Unit,
) {
  Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
    when (stage) {
      is PerformanceStage.Camera -> {
        CameraScreen(
          onPhotoCaptured = onPhotoCaptured,
          onBack = onBackToHome,
        )
      }

      is PerformanceStage.Detecting -> {
        DetectingCardScreen(onCancel = onRetake)
      }

      is PerformanceStage.DetectionFailed -> {
        DetectionFailedScreen(
          message = stage.message,
          onRetake = onRetake,
          onBackToHome = onBackToHome,
        )
      }

      is PerformanceStage.Armed -> {
        ArmedPhotoScreen(
          captureBitmap = stage.captureBitmap,
          onBackToHome = onBackToHome,
        )
      }

      is PerformanceStage.Blackout -> {
        BlackoutScreen(onTap = onBlackScreenTap)
      }

      is PerformanceStage.FakeLockScreen,
      is PerformanceStage.ProcessingReveal,
      is PerformanceStage.Unlocking -> {
        val unlocking = stage is PerformanceStage.Unlocking
        val processing = stage is PerformanceStage.ProcessingReveal
        if (unlocking) {
          val unlockPhoto = stage.photo
          if (unlockPhoto != null) {
            ResultScreen(
              photo = unlockPhoto,
              statusMessage = statusBanner,
              onClearStatus = onClearStatusBanner,
              onSaveAndShare = onSaveAndShare,
              onExportDebugImages = onExportDebugImages,
              onRetake = onRetake,
              onOpenGallery = onOpenGallery,
              onBackToHome = onBackToHome,
            )
          } else {
            GalleryScreen(
              photos = galleryPhotos,
              selectedPhotoId = null,
              isImmersivePerformance = true,
              onSelectPhoto = {},
              onBackToHome = onBackToHome,
            )
          }
        }
        FakeLockScreen(
          lockBackgroundPath = lockBackgroundPath,
          pinDigits = pinDigits,
          wrongPinShakeTrigger = wrongPinShakeTrigger,
          showWrongPinText = showWrongPinText,
          isUnlocking = unlocking,
          onDigitPress = onPinDigitPress,
          onBackspace = onPinBackspace,
        )
        if (processing) {
          DetectingCardScreen(
            title = stringResource(R.string.processing_reveal_title),
            subtitle = "",
            onCancel = {},
          )
        }
      }

      is PerformanceStage.Result -> {
        ResultScreen(
          photo = stage.photo,
          statusMessage = statusBanner,
          onClearStatus = onClearStatusBanner,
          onSaveAndShare = onSaveAndShare,
          onExportDebugImages = onExportDebugImages,
          onRetake = onRetake,
          onOpenGallery = onOpenGallery,
          onBackToHome = onBackToHome,
        )
      }
    }
  }
}
