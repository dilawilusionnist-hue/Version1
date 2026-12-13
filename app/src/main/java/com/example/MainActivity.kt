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
import androidx.core.net.toUri
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.MagicRepository
import com.example.instagram.FacebookPublishState
import com.example.instagram.InstagramPublishState
import com.example.magic.DetectionMode
import com.example.model.DetectedCardQuad
import com.example.model.GalleryPhoto
import com.example.model.PerformanceCardType
import com.example.ui.screens.AfterUnlockBackgroundScreen
import com.example.ui.screens.ArmedPhotoScreen
import com.example.ui.screens.BlackoutScreen
import com.example.ui.screens.CameraScreen
import com.example.ui.screens.CapturedCameraPayload
import com.example.ui.screens.CardAssetGalleryScreen
import com.example.ui.screens.CardSelectionScreen
import com.example.ui.screens.DetectingCardScreen
import com.example.ui.screens.DetectionFailedScreen
import com.example.ui.screens.FakeLockScreen
import com.example.ui.screens.GalleryScreen
import com.example.ui.screens.GuidePasscodeDialog
import com.example.ui.screens.GuideScreen
import com.example.ui.screens.HomeScreen
import com.example.ui.screens.ManualCornerAdjustScreen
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
    viewModel.onAppStart()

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

  override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
    if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN && viewModel.shouldInterceptVolumeDown) {
      if ((event?.repeatCount ?: 0) == 0) {
        viewModel.onVolumeDownPressed()
      }
      return true
    }
    return super.onKeyDown(keyCode, event)
  }

  override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
    if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN && viewModel.shouldInterceptVolumeDown) {
      return true
    }
    return super.onKeyUp(keyCode, event)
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
  val postToFacebookPage by viewModel.postToFacebookPage.collectAsStateWithLifecycle()
  val instagramShareTarget by viewModel.instagramShareTarget.collectAsStateWithLifecycle()
  val instagramProfileLink by viewModel.instagramProfileLink.collectAsStateWithLifecycle()
  val instagramSettings by viewModel.instagramSettings.collectAsStateWithLifecycle()
  val instagramTestResult by viewModel.instagramTestResult.collectAsStateWithLifecycle()
  val cloudinaryTestResult by viewModel.cloudinaryTestResult.collectAsStateWithLifecycle()
  val instagramSaveConfirmation by viewModel.instagramSaveConfirmation.collectAsStateWithLifecycle()
  val instagramPublishState by viewModel.instagramPublishState.collectAsStateWithLifecycle()
  val facebookTestResult by viewModel.facebookTestResult.collectAsStateWithLifecycle()
  val facebookSaveConfirmation by viewModel.facebookSaveConfirmation.collectAsStateWithLifecycle()
  val facebookPublishState by viewModel.facebookPublishState.collectAsStateWithLifecycle()
  val showHomeGuideIcon by viewModel.showHomeGuideIcon.collectAsStateWithLifecycle()
  val protectGuideWithPasscode by viewModel.protectGuideWithPasscode.collectAsStateWithLifecycle()
  val guideDontShowAgain by viewModel.guideDontShowAgain.collectAsStateWithLifecycle()
  val guideLanguage by viewModel.guideLanguage.collectAsStateWithLifecycle()
  val showGuidePasscodePrompt by viewModel.showGuidePasscodePrompt.collectAsStateWithLifecycle()
  val pendingLegacySavePhoto by viewModel.pendingLegacyGallerySavePhoto.collectAsStateWithLifecycle()
  val pinDigits by viewModel.pinDigits.collectAsStateWithLifecycle()
  val wrongPinShakeTrigger by viewModel.wrongPinShakeTrigger.collectAsStateWithLifecycle()
  val showWrongPinText by viewModel.showWrongPinText.collectAsStateWithLifecycle()
  val statusBanner by viewModel.statusBanner.collectAsStateWithLifecycle()
  val assetValidationSummary by viewModel.assetValidationSummary.collectAsStateWithLifecycle()
  val all52State by viewModel.all52TestState.collectAsStateWithLifecycle()
  val detectionMode by viewModel.detectionMode.collectAsStateWithLifecycle()
  val realismCueEnabled by viewModel.realismCueEnabled.collectAsStateWithLifecycle()
  val realismMinScore by viewModel.realismMinScore.collectAsStateWithLifecycle()

  val cameraPermissionLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
      viewModel.markInitialPermissionsRequested()
    }

  val notificationPermissionLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }

  val legacyStoragePermissionLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
      viewModel.onLegacyStoragePermissionResult(granted)
    }

  LaunchedEffect(pendingLegacySavePhoto) {
    if (pendingLegacySavePhoto != null && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
      legacyStoragePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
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

  val requestPostNotificationsIfNeeded: () -> Unit = {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      val granted =
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
          PackageManager.PERMISSION_GRANTED
      if (!granted) {
        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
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
          showGuideIcon = showHomeGuideIcon,
          onToggleOnlineMode = { enabled ->
            viewModel.setOnlineModeEnabled(enabled)
            if (enabled) requestPostNotificationsIfNeeded()
          },
          onPerformanceClick = { viewModel.openPerformance() },
          onOptionsClick = { viewModel.openOptions() },
          onOpenAssetGallery = { viewModel.openAssetGallery() },
          onOpenGuide = { viewModel.openGuide(fromOptions = false) },
        )
      }

      is AppDestination.Guide -> {
        GuideScreen(
          language = guideLanguage,
          showDontShowAgainOption = dest.isAutoLaunch,
          dontShowAgainChecked = guideDontShowAgain,
          onToggleDontShowAgain = { viewModel.setGuideDontShowAgain(it) },
          onSelectLanguage = { viewModel.setGuideLanguage(it) },
          onClose = { viewModel.closeGuide() },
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
          postToFacebookPage = postToFacebookPage,
          showHomeGuideIcon = showHomeGuideIcon,
          protectGuideWithPasscode = protectGuideWithPasscode,
          instagramShareTarget = instagramShareTarget,
          instagramProfileLink = instagramProfileLink,
          instagramSettings = instagramSettings,
          instagramTestResult = instagramTestResult,
          cloudinaryTestResult = cloudinaryTestResult,
          instagramSaveConfirmation = instagramSaveConfirmation,
          facebookTestResult = facebookTestResult,
          facebookSaveConfirmation = facebookSaveConfirmation,
          statusBanner = statusBanner,
          onClearStatusBanner = { viewModel.clearStatusBanner() },
          onOpenGuide = { viewModel.openGuide(fromOptions = true) },
          onToggleShowHomeGuideIcon = { viewModel.setShowHomeGuideIcon(it) },
          onToggleProtectGuideWithPasscode = { viewModel.setProtectGuideWithPasscode(it) },
          onPickLockBackground = { uri -> viewModel.setLockBackground(uri) },
          onResetLockBackground = { viewModel.resetLockBackground() },
          onPickAfterUnlockBackground = { uri -> viewModel.setAfterUnlockBackground(uri) },
          onResetAfterUnlockBackground = { viewModel.resetAfterUnlockBackground() },
          onAddGalleryPhotos = { uris -> viewModel.addOlderGalleryPhotos(uris) },
          onOpenGallery = { viewModel.openGalleryFromOptions() },
          onToggleAutoCapture = { enabled -> viewModel.setAutoCaptureEnabled(enabled) },
          onToggleAutoSaveToGallery = { enabled -> viewModel.setAutoSaveToGallery(enabled) },
          onToggleOnlineMode = { enabled ->
            viewModel.setOnlineModeEnabled(enabled)
            if (enabled) requestPostNotificationsIfNeeded()
          },
          onTogglePostToFacebookPage = { enabled ->
            viewModel.setPostToFacebookPage(enabled)
            if (enabled) requestPostNotificationsIfNeeded()
          },
          realismCueEnabled = realismCueEnabled,
          realismMinScore = realismMinScore,
          onToggleRealismCue = { enabled -> viewModel.setRealismCueEnabled(enabled) },
          onChangeRealismMinScore = { score -> viewModel.setRealismMinScore(score) },
          onSaveInstagramSettings = { userId, token, cloud, preset, caption, explicitSave ->
            viewModel.saveInstagramPublishingSettings(userId, token, cloud, preset, caption, explicitSave)
          },
          onSaveFacebookSettings = { pageId, pageToken, explicitSave ->
            viewModel.saveFacebookPublishingSettings(pageId, pageToken, explicitSave)
          },
          onTestInstagram = { viewModel.testInstagramConnection() },
          onValidateInstagramToken = { viewModel.validateInstagramTokenNow() },
          onRefreshInstagramToken = { viewModel.refreshInstagramTokenNow() },
          onSelectGraphApiVersion = { version -> viewModel.setGraphApiVersion(version) },
          onTestFacebook = { viewModel.testFacebookConnection() },
          onTestCloudinary = { viewModel.testCloudinaryUpload() },
          onClearInstagramCredentials = { viewModel.clearInstagramCredentials() },
          onSelectInstagramTarget = { target -> viewModel.setInstagramShareTarget(target) },
          onUpdateInstagramProfileLink = { link -> viewModel.setInstagramProfileLink(link) },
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
          onlineModeEnabled = onlineModeEnabled,
          postToFacebookPage = postToFacebookPage,
          instagramConfigured = instagramSettings.isInstagramConfigured && !instagramSettings.isExpired(),
          facebookConfigured = instagramSettings.isFacebookConfigured && !instagramSettings.isFacebookExpired(),
          instagramPublishState = instagramPublishState,
          facebookPublishState = facebookPublishState,
          galleryPhotos = galleryPhotos,
          autoCaptureEnabled = autoCaptureEnabled,
          detectionMode = detectionMode,
          realismMinScore = realismMinScore,
          pinDigits = pinDigits,
          wrongPinShakeTrigger = wrongPinShakeTrigger,
          showWrongPinText = showWrongPinText,
          statusBanner = statusBanner,
          onClearStatusBanner = { viewModel.clearStatusBanner() },
          onSelectCardType = { type -> viewModel.selectPerformanceCardType(type) },
          onStartCameraWithCardType = { type -> viewModel.startCameraWithCardType(type) },
          onReturnToCardSelection = { viewModel.returnToCardSelection() },
          onDetectionModeChanged = { mode -> viewModel.setDetectionMode(mode) },
          onPhotoCaptured = { payload -> viewModel.onPhotoCaptured(payload) },
          onConfirmManualCorners = { quad -> viewModel.confirmManualCorners(quad) },
          onAdjustCornersFromFailure = { viewModel.openManualAdjustFromFailure() },
          onRetake = { viewModel.retakePhoto() },
          onBlackScreenTap = { viewModel.onBlackScreenTapped() },
          onPinDigitPress = { digit -> viewModel.onPinDigitPressed(digit) },
          onPinBackspace = { viewModel.onPinBackspace() },
          onAfterUnlockBackgroundTap = { viewModel.onAfterUnlockBackgroundTapped() },
          onPublishToInstagram = { photo -> viewModel.triggerManualSocialPublish(photo) },
          onReconnectSocial = {
            viewModel.openOptionsForReconnect("Session expired or revoked — paste a fresh token and tap Test")
          },
          onOpenFacebookPostUrl = { postUrl ->
            openExternalUrl(context, postUrl) { msg -> viewModel.showStatusMessage(msg) }
          },
          onShareToInstagramFeed = { photo ->
            viewModel.preparePhotoForSharing(photo) { shareUri ->
              shareToInstagramFeed(context, shareUri) { msg ->
                viewModel.showStatusMessage(msg)
              }
            }
          },
          onShareToInstagramStory = { photo ->
            viewModel.preparePhotoForSharing(photo) { shareUri ->
              shareToInstagramStory(context, shareUri) { msg ->
                viewModel.showStatusMessage(msg)
              }
            }
          },
          onShareToFacebook = { photo ->
            viewModel.preparePhotoForSharing(photo) { shareUri ->
              shareToFacebook(context, shareUri) { msg ->
                viewModel.showStatusMessage(msg)
              }
            }
          },
          onSaveAndShare = { photo ->
            viewModel.saveAndSharePhoto(photo) { shareUri ->
              val shareIntent =
                Intent(Intent.ACTION_SEND).apply {
                  type = "image/jpeg"
                  putExtra(Intent.EXTRA_STREAM, shareUri)
                  addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
              runCatching {
                context.startActivity(Intent.createChooser(shareIntent, "Share Photo"))
              }.onFailure {
                viewModel.showStatusMessage("No app available to share photo")
              }
            }
          },
          onExportDebugImages = { viewModel.exportDebugPipelineImages() },
          onShareDebugPack = {
            viewModel.shareDebugPack { zipUri ->
              val zipIntent =
                Intent(Intent.ACTION_SEND).apply {
                  type = "application/zip"
                  putExtra(Intent.EXTRA_STREAM, zipUri)
                  addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
              runCatching {
                context.startActivity(
                  Intent.createChooser(zipIntent, context.getString(R.string.debug_pack_share_chooser)),
                )
              }.onFailure {
                viewModel.showStatusMessage(context.getString(R.string.debug_pack_no_app))
              }
            }
          },
          onOpenGallery = { viewModel.openGalleryFromResult() },
          onBackToHome = { viewModel.navigateHome() },
        )
      }
    }

    if (showGuidePasscodePrompt) {
      GuidePasscodeDialog(
        onUnlocked = { viewModel.onGuidePasscodeUnlocked() },
        onDismiss = { viewModel.dismissGuidePasscodePrompt() },
      )
    }
  }
}

@Composable
private fun PerformanceFlowHost(
  stage: PerformanceStage,
  lockBackgroundPath: String?,
  afterUnlockBackgroundPath: String?,
  onlineModeEnabled: Boolean,
  postToFacebookPage: Boolean,
  instagramConfigured: Boolean,
  facebookConfigured: Boolean,
  instagramPublishState: InstagramPublishState,
  facebookPublishState: FacebookPublishState,
  galleryPhotos: List<GalleryPhoto>,
  autoCaptureEnabled: Boolean,
  detectionMode: DetectionMode,
  realismMinScore: Int = 95,
  pinDigits: String,
  wrongPinShakeTrigger: Int,
  showWrongPinText: Boolean,
  statusBanner: String?,
  onClearStatusBanner: () -> Unit,
  onSelectCardType: (PerformanceCardType) -> Unit,
  onStartCameraWithCardType: (PerformanceCardType) -> Unit,
  onReturnToCardSelection: () -> Unit,
  onDetectionModeChanged: (DetectionMode) -> Unit,
  onPhotoCaptured: (CapturedCameraPayload) -> Unit,
  onConfirmManualCorners: (DetectedCardQuad) -> Unit = {},
  onAdjustCornersFromFailure: () -> Unit = {},
  onRetake: () -> Unit,
  onBlackScreenTap: () -> Unit,
  onPinDigitPress: (Char) -> Unit,
  onPinBackspace: () -> Unit,
  onAfterUnlockBackgroundTap: () -> Unit,
  onPublishToInstagram: (GalleryPhoto) -> Unit,
  onReconnectSocial: () -> Unit,
  onOpenFacebookPostUrl: (String) -> Unit,
  onShareToInstagramFeed: (GalleryPhoto) -> Unit,
  onShareToInstagramStory: (GalleryPhoto) -> Unit,
  onShareToFacebook: (GalleryPhoto) -> Unit,
  onSaveAndShare: (GalleryPhoto) -> Unit,
  onExportDebugImages: () -> Unit = {},
  onShareDebugPack: () -> Unit = {},
  onOpenGallery: () -> Unit,
  onBackToHome: () -> Unit,
) {
  Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
    when (stage) {
      is PerformanceStage.SelectCardType -> {
        CardSelectionScreen(
          selectedType = stage.selectedType,
          onSelectType = onSelectCardType,
          onContinueToCamera = onStartCameraWithCardType,
          onBack = onBackToHome,
        )
      }

      is PerformanceStage.Camera -> {
        CameraScreen(
          cardType = stage.cardType,
          autoCaptureEnabled = autoCaptureEnabled,
          detectionMode = detectionMode,
          onDetectionModeChanged = onDetectionModeChanged,
          onPhotoCaptured = onPhotoCaptured,
          onBack = onReturnToCardSelection,
        )
      }

      is PerformanceStage.Detecting -> {
        DetectingCardScreen(
          progressStage = stage.progressStage,
          onCancel = onRetake,
        )
      }

      is PerformanceStage.ManualCornerAdjust -> {
        ManualCornerAdjustScreen(
          captureBitmap = stage.captureBitmap,
          initialQuad = stage.initialQuad,
          reason = stage.reason,
          onConfirm = onConfirmManualCorners,
          onRetake = onRetake,
          onBackToHome = onBackToHome,
        )
      }

      is PerformanceStage.DetectionFailed -> {
        DetectionFailedScreen(
          message = stage.message,
          statusMessage = statusBanner,
          onClearStatus = onClearStatusBanner,
          onLongPressDebug = onExportDebugImages,
          onShareDebugPack = onShareDebugPack,
          onAdjustCorners = if (stage.canAdjustCorners) onAdjustCornersFromFailure else null,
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
          realismReport = stage.realismReport,
          minimumScore = realismMinScore,
          savedByGate = stage.savedByGate,
          onlineModeEnabled = onlineModeEnabled,
          postToFacebookPage = postToFacebookPage,
          instagramConfigured = instagramConfigured,
          facebookConfigured = facebookConfigured,
          instagramPublishState = instagramPublishState,
          facebookPublishState = facebookPublishState,
          onClearStatus = onClearStatusBanner,
          onPublishToInstagram = onPublishToInstagram,
          onReconnect = onReconnectSocial,
          onOpenFacebookPostUrl = onOpenFacebookPostUrl,
          onShareToInstagramFeed = onShareToInstagramFeed,
          onShareToInstagramStory = onShareToInstagramStory,
          onShareToFacebook = onShareToFacebook,
          onSaveAndShare = onSaveAndShare,
          onExportDebugImages = onExportDebugImages,
          onShareDebugPack = onShareDebugPack,
          onRetake = onRetake,
          onOpenGallery = onOpenGallery,
          onBackToHome = onBackToHome,
        )
      }
    }
  }
}

private const val INSTAGRAM_PACKAGE = "com.instagram.android"
private const val FACEBOOK_PACKAGE = "com.facebook.katana"
private const val FACEBOOK_LITE_PACKAGE = "com.facebook.lite"

private fun shareToInstagramFeed(
  context: Context,
  imageUri: Uri,
  onFallbackMessage: (String) -> Unit,
) {
  val feedIntent =
    Intent(Intent.ACTION_SEND).apply {
      type = "image/jpeg"
      putExtra(Intent.EXTRA_STREAM, imageUri)
      setPackage(INSTAGRAM_PACKAGE)
      addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
  try {
    context.startActivity(feedIntent)
  } catch (_: ActivityNotFoundException) {
    val chooser =
      Intent(Intent.ACTION_SEND).apply {
        type = "image/jpeg"
        putExtra(Intent.EXTRA_STREAM, imageUri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
      }
    onFallbackMessage(context.getString(R.string.instagram_not_installed))
    runCatching {
      context.startActivity(Intent.createChooser(chooser, "Share to Instagram"))
    }
  }
}

private fun shareToInstagramStory(
  context: Context,
  imageUri: Uri,
  onFallbackMessage: (String) -> Unit,
) {
  val storyIntent =
    Intent("com.instagram.share.ADD_TO_STORY").apply {
      setDataAndType(imageUri, "image/jpeg")
      putExtra("interactive_asset_uri", imageUri)
      putExtra("top_background_color", "#0A0A0D")
      putExtra("bottom_background_color", "#0A0A0D")
      setPackage(INSTAGRAM_PACKAGE)
      addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
  runCatching {
    context.grantUriPermission(
      INSTAGRAM_PACKAGE,
      imageUri,
      Intent.FLAG_GRANT_READ_URI_PERMISSION,
    )
  }
  try {
    context.startActivity(storyIntent)
  } catch (_: ActivityNotFoundException) {
    val chooser =
      Intent(Intent.ACTION_SEND).apply {
        type = "image/jpeg"
        putExtra(Intent.EXTRA_STREAM, imageUri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
      }
    onFallbackMessage(context.getString(R.string.instagram_not_installed))
    runCatching {
      context.startActivity(Intent.createChooser(chooser, "Share Story"))
    }
  }
}

private fun shareToFacebook(
  context: Context,
  imageUri: Uri,
  onFallbackMessage: (String) -> Unit,
) {
  for (pkg in listOf(FACEBOOK_PACKAGE, FACEBOOK_LITE_PACKAGE)) {
    val fbIntent =
      Intent(Intent.ACTION_SEND).apply {
        type = "image/jpeg"
        putExtra(Intent.EXTRA_STREAM, imageUri)
        setPackage(pkg)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
      }
    try {
      context.startActivity(fbIntent)
      return
    } catch (_: ActivityNotFoundException) {
      // Try next Facebook package or fall back to chooser
    }
  }
  val chooser =
    Intent(Intent.ACTION_SEND).apply {
      type = "image/jpeg"
      putExtra(Intent.EXTRA_STREAM, imageUri)
      addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
  onFallbackMessage(context.getString(R.string.facebook_not_installed))
  runCatching {
    context.startActivity(Intent.createChooser(chooser, "Share to Facebook"))
  }
}

private fun openExternalUrl(
  context: Context,
  url: String,
  onError: (String) -> Unit,
) {
  val uri = runCatching { url.toUri() }.getOrNull()
  if (uri == null) {
    onError("Invalid post URL")
    return
  }
  runCatching {
    context.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
  }.onFailure {
    onError("Could not open browser for post")
  }
}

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
  val uri = url.toUri()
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
