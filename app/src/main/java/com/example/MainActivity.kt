package com.example

import android.Manifest
import android.content.pm.PackageManager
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
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.ui.screens.BlackoutScreen
import com.example.ui.screens.CameraScreen
import com.example.ui.screens.CardAdjustScreen
import com.example.ui.screens.FakeLockScreen
import com.example.ui.screens.GalleryScreen
import com.example.ui.screens.HomeScreen
import com.example.ui.screens.OptionsScreen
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

  val isInPerformance =
    destination is AppDestination.Performance ||
      (destination as? AppDestination.Gallery)?.fromPerformance == true

  DisposableEffect(isInPerformance) {
    onPerformanceModeChanged(isInPerformance)
    onDispose { }
  }

  Box(modifier = Modifier.fillMaxSize().background(ObsidianBg)) {
    when (val dest = destination) {
      is AppDestination.Home -> {
        HomeScreen(
          onPerformanceClick = { viewModel.openPerformance() },
          onOptionsClick = { viewModel.openOptions() },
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
          onPhotoCaptured = { bmp, transform -> viewModel.onPhotoCaptured(bmp, transform) },
          onRetake = { viewModel.retakePhoto() },
          onConfirmFrame = { bmp, transform -> viewModel.confirmCardFrame(bmp, transform) },
          onBlackScreenTap = { viewModel.onBlackScreenTapped() },
          onPinDigitPress = { digit -> viewModel.onPinDigitPressed(digit) },
          onPinBackspace = { viewModel.onPinBackspace() },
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
  galleryPhotos: List<com.example.model.GalleryPhoto>,
  pinDigits: String,
  wrongPinShakeTrigger: Int,
  showWrongPinText: Boolean,
  onPhotoCaptured: (android.graphics.Bitmap, com.example.model.CardTransform) -> Unit,
  onRetake: () -> Unit,
  onConfirmFrame: (android.graphics.Bitmap, com.example.model.CardTransform) -> Unit,
  onBlackScreenTap: () -> Unit,
  onPinDigitPress: (Char) -> Unit,
  onPinBackspace: () -> Unit,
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

      is PerformanceStage.FrameAdjust -> {
        CardAdjustScreen(
          captureBitmap = stage.captureBitmap,
          isArmed = false,
          initialTransform = stage.initialTransform,
          onRetake = onRetake,
          onConfirm = { transform -> onConfirmFrame(stage.captureBitmap, transform) },
          onBackFromArmed = onBackToHome,
        )
      }

      is PerformanceStage.Armed -> {
        CardAdjustScreen(
          captureBitmap = stage.captureBitmap,
          isArmed = true,
          initialTransform = stage.transform,
          onRetake = onRetake,
          onConfirm = {},
          onBackFromArmed = onBackToHome,
        )
      }

      is PerformanceStage.Blackout -> {
        BlackoutScreen(onTap = onBlackScreenTap)
      }

      is PerformanceStage.FakeLockScreen,
      is PerformanceStage.Unlocking -> {
        val unlocking = stage is PerformanceStage.Unlocking
        if (unlocking) {
          // Render the unlocked Gallery underneath while the FakeLockScreen slides up
          GalleryScreen(
            photos = galleryPhotos,
            selectedPhotoId = null,
            isImmersivePerformance = true,
            onSelectPhoto = {},
            onBackToHome = onBackToHome,
          )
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
      }
    }
  }
}
