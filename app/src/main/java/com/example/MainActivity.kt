package com.example

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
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
import com.example.data.MagicRepository
import com.example.instagram.InstagramPublishState
import com.example.model.GalleryPhoto
import com.example.ui.screens.AfterUnlockBackgroundScreen
import com.example.ui.screens.ArmedPhotoScreen
import com.example.ui.screens.BlackoutScreen
import com.example.ui.screens.CameraScreen
import com.example.ui.screens.CapturedCameraPayload
import com.example.ui.screens.CardAssetGalleryScreen
import com.example.ui.screens.DetectingCardScreen
import com.example.ui.screens.DetectionFailedScreen
import com.example.ui.screens.FakeLockScreen
import com.example.ui.screens.GalleryScreen
import com.example.ui.screens.HomeScreen
import com.example.ui.screens.OptionsScreen
import com.example.ui.screens.PerformanceSourceChoiceScreen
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
    viewModel.onAppStart()
    intent?.data?.let { uri -> viewModel.handleInstagramOAuthCallback(uri) }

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

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    setIntent(intent)
    intent.data?.let { uri -> viewModel.handleInstagramOAuthCallback(uri) }
  }

  override fun dispatchKeyEvent(event: KeyEvent): Boolean {
    if (event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN && viewModel.shouldInterceptVolumeDown) {
      if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
        viewModel.onVolumeDownPressed()
      }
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
  val afterUnlockBackgroundPath by viewModel.afterUnlockBackgroundPath.collectAsStateWithLifecycle()
  val lastPerformancePhotoId by viewModel.lastPerformancePhotoId.collectAsStateWithLifecycle()
  val hasRequestedInitialPermissions by
    viewModel.hasRequestedInitialPermissions.collectAsStateWithLifecycle()
  val autoCaptureEnabled by viewModel.autoCaptureEnabled.collectAsStateWithLifecycle()
  val autoSaveToGallery by viewModel.autoSaveToGallery.collectAsStateWithLifecycle()
  val onlineModeEnabled by viewModel.onlineModeEnabled.collectAsStateWithLifecycle()
  val instagramShareTarget by viewModel.instagramShareTarget.collectAsStateWithLifecycle()
  val instagramProfileLink by viewModel.instagramProfileLink.collectAsStateWithLifecycle()
  val instagramAuthSession by viewModel.instagramAuthSession.collectAsStateWithLifecycle()
  val instagramAuthInProgress by viewModel.instagramAuthInProgress.collectAsStateWithLifecycle()
  val pendingInstagramOAuthUri by viewModel.pendingInstagramOAuthUri.collectAsStateWithLifecycle()
  val instagramPublishState by viewModel.instagramPublishState.collectAsStateWithLifecycle()
  val pendingLegacySavePhoto by viewModel.pendingLegacyGallerySavePhoto.collectAsStateWithLifecycle()
  val pinDigits by viewModel.pinDigits.collectAsStateWithLifecycle()
  val wrongPinShakeTrigger by viewModel.wrongPinShakeTrigger.collectAsStateWithLifecycle()
  val showWrongPinText by viewModel.showWrongPinText.collectAsStateWithLifecycle()
  val statusBanner by viewModel.statusBanner.collectAsStateWithLifecycle()
  val assetValidationSummary by viewModel.assetValidationSummary.collectAsStateWithLifecycle()
  val all52State by viewModel.all52TestState.collectAsStateWithLifecycle()

  val cameraPermissionLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
      viewModel.markInitialPermissionsRequested()
    }

  val legacyStoragePermissionLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
      viewModel.onLegacyStoragePermissionResult(granted)
    }

  val performanceGalleryPicker =
    rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
      if (uri != null) {
        viewModel.onGalleryPhotoPicked(uri)
      }
    }

  LaunchedEffect(pendingLegacySavePhoto) {
    if (pendingLegacySavePhoto != null && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
      legacyStoragePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
    }
  }

  LaunchedEffect(pendingInstagramOAuthUri) {
    val oauthUri = pendingInstagramOAuthUri ?: return@LaunchedEffect
    viewModel.consumePendingInstagramOAuthUri()
    val authIntent =
      Intent(Intent.ACTION_VIEW, oauthUri).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      }
    try {
      context.startActivity(authIntent)
    } catch (_: ActivityNotFoundException) {
      viewModel.showStatusMessage("No browser found to open Instagram sign-in")
    }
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
          onlineModeEnabled = onlineModeEnabled,
          onToggleOnlineMode = { enabled -> viewModel.setOnlineModeEnabled(enabled) },
          onPerformanceClick = { viewModel.openPerformance() },
          onOptionsClick = { viewModel.openOptions() },
          onOpenAssetGallery = { viewModel.openAssetGallery() },
        )
      }

      is AppDestination.AssetGallery -> {
        CardAssetGalleryScreen(
          summary = assetValidationSummary,
          all52State = all52State,
          statusMessage = statusBanner,
          onClearStatus = { viewModel.clearStatusBanner() },
          onExportReport = { viewModel.exportAll52Report() },
          onRerunAll52Test = { viewModel.runAll52PipelineTest() },
          onBack = { viewModel.navigateHome() },
        )
      }

      is AppDestination.Options -> {
        OptionsScreen(
          lockBackgroundPath = lockBackgroundPath,
          afterUnlockBackgroundPath = afterUnlockBackgroundPath,
          galleryPhotos = galleryPhotos,
          lastPerformancePhotoId = lastPerformancePhotoId,
          autoCaptureEnabled = autoCaptureEnabled,
          autoSaveToGallery = autoSaveToGallery,
          onlineModeEnabled = onlineModeEnabled,
          instagramShareTarget = instagramShareTarget,
          instagramProfileLink = instagramProfileLink,
          instagramSession = instagramAuthSession,
          instagramAuthInProgress = instagramAuthInProgress,
          isInstagramOAuthConfigured = viewModel.isInstagramOAuthConfigured,
          isInstagramImageHostConfigured = viewModel.isInstagramImageHostConfigured,
          statusBanner = statusBanner,
          onClearStatusBanner = { viewModel.clearStatusBanner() },
          onPickLockBackground = { uri -> viewModel.setLockBackground(uri) },
          onResetLockBackground = { viewModel.resetLockBackground() },
          onPickAfterUnlockBackground = { uri -> viewModel.setAfterUnlockBackground(uri) },
          onResetAfterUnlockBackground = { viewModel.resetAfterUnlockBackground() },
          onAddGalleryPhotos = { uris -> viewModel.addOlderGalleryPhotos(uris) },
          onOpenGallery = { viewModel.openGalleryFromOptions() },
          onToggleAutoCapture = { enabled -> viewModel.setAutoCaptureEnabled(enabled) },
          onToggleAutoSaveToGallery = { enabled -> viewModel.setAutoSaveToGallery(enabled) },
          onToggleOnlineMode = { enabled -> viewModel.setOnlineModeEnabled(enabled) },
          onSelectInstagramTarget = { target -> viewModel.setInstagramShareTarget(target) },
          onUpdateInstagramProfileLink = { link -> viewModel.setInstagramProfileLink(link) },
          onConnectInstagram = { viewModel.beginInstagramOAuthConnect() },
          onDisconnectInstagram = { viewModel.disconnectInstagram() },
          onOpenInstagramProfile = { raw ->
            openInstagramProfile(
              context = context,
              rawLink = raw,
              onInvalidLink = {
                viewModel.showStatusMessage("Enter your Instagram @username or link first")
              },
            )
          },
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
          afterUnlockBackgroundPath = afterUnlockBackgroundPath,
          instagramConnected = instagramAuthSession != null && !instagramAuthSession!!.isExpired(),
          instagramPublishState = instagramPublishState,
          galleryPhotos = galleryPhotos,
          autoCaptureEnabled = autoCaptureEnabled,
          pinDigits = pinDigits,
          wrongPinShakeTrigger = wrongPinShakeTrigger,
          showWrongPinText = showWrongPinText,
          statusBanner = statusBanner,
          onClearStatusBanner = { viewModel.clearStatusBanner() },
          onTakeCamera = { viewModel.openCameraFromChoice() },
          onTakeFromGallery = {
            performanceGalleryPicker.launch(
              PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
            )
          },
          onPhotoCaptured = { payload -> viewModel.onPhotoCaptured(payload) },
          onRetake = { viewModel.retakePhoto() },
          onBlackScreenTap = { viewModel.onBlackScreenTapped() },
          onPinDigitPress = { digit -> viewModel.onPinDigitPressed(digit) },
          onPinBackspace = { viewModel.onPinBackspace() },
          onAfterUnlockBackgroundTap = { viewModel.onAfterUnlockBackgroundTapped() },
          onPublishToInstagram = { photo -> viewModel.triggerManualInstagramPublish(photo) },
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
  afterUnlockBackgroundPath: String?,
  instagramConnected: Boolean,
  instagramPublishState: InstagramPublishState,
  galleryPhotos: List<GalleryPhoto>,
  autoCaptureEnabled: Boolean,
  pinDigits: String,
  wrongPinShakeTrigger: Int,
  showWrongPinText: Boolean,
  statusBanner: String?,
  onClearStatusBanner: () -> Unit,
  onTakeCamera: () -> Unit,
  onTakeFromGallery: () -> Unit,
  onPhotoCaptured: (CapturedCameraPayload) -> Unit,
  onRetake: () -> Unit,
  onBlackScreenTap: () -> Unit,
  onPinDigitPress: (Char) -> Unit,
  onPinBackspace: () -> Unit,
  onAfterUnlockBackgroundTap: () -> Unit,
  onPublishToInstagram: (GalleryPhoto) -> Unit,
  onSaveAndShare: (GalleryPhoto) -> Unit,
  onExportDebugImages: () -> Unit,
  onOpenGallery: () -> Unit,
  onBackToHome: () -> Unit,
) {
  Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
    when (stage) {
      is PerformanceStage.SourceChoice -> {
        PerformanceSourceChoiceScreen(
          onTakeCamera = onTakeCamera,
          onTakeFromGallery = onTakeFromGallery,
          onBackToHome = onBackToHome,
        )
      }

      is PerformanceStage.Camera -> {
        CameraScreen(
          autoCaptureEnabled = autoCaptureEnabled,
          onPhotoCaptured = onPhotoCaptured,
          onBack = onBackToHome,
        )
      }

      is PerformanceStage.Detecting -> {
        DetectingCardScreen(
          progressStage = stage.progressStage,
          onCancel = onRetake,
        )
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
        val processing = stage as? PerformanceStage.ProcessingReveal
        if (unlocking) {
          val unlockPhoto = stage.photo
          if (unlockPhoto != null) {
            // Strict reveal gate: ALWAYS show the configured AfterUnlockBackground behind the
            // sliding lock screen in BOTH Offline and Online modes so Result never flashes.
            AfterUnlockBackgroundScreen(
              afterUnlockBackgroundPath = afterUnlockBackgroundPath,
              fallbackLockBackgroundPath = lockBackgroundPath,
              onTap = onAfterUnlockBackgroundTap,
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
        if (processing != null) {
          DetectingCardScreen(
            progressStage = processing.progressStage,
            onCancel = {},
          )
        }
      }

      is PerformanceStage.AfterUnlockBackground -> {
        AfterUnlockBackgroundScreen(
          afterUnlockBackgroundPath = afterUnlockBackgroundPath,
          fallbackLockBackgroundPath = lockBackgroundPath,
          onTap = onAfterUnlockBackgroundTap,
          onBackToHome = onBackToHome,
        )
      }

      is PerformanceStage.Result -> {
        ResultScreen(
          photo = stage.photo,
          timings = stage.timings,
          statusMessage = statusBanner,
          instagramConnected = instagramConnected,
          instagramPublishState = instagramPublishState,
          onClearStatus = onClearStatusBanner,
          onPublishToInstagram = onPublishToInstagram,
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

private const val INSTAGRAM_PACKAGE = "com.instagram.android"

private fun openInstagramProfile(
  context: Context,
  rawLink: String,
  onInvalidLink: () -> Unit,
) {
  val url = MagicRepository.normalizeInstagramUrl(rawLink)
  if (url == null) {
    onInvalidLink()
    return
  }
  val uri = Uri.parse(url)
  val igIntent =
    Intent(Intent.ACTION_VIEW, uri).apply {
      setPackage(INSTAGRAM_PACKAGE)
      addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
  try {
    context.startActivity(igIntent)
  } catch (_: ActivityNotFoundException) {
    val webIntent =
      Intent(Intent.ACTION_VIEW, uri).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      }
    runCatching { context.startActivity(webIntent) }
  }
}
