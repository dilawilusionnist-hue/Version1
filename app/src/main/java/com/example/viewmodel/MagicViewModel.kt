package com.example.viewmodel

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.BuildConfig
import com.example.R
import com.example.data.InstagramShareTarget
import com.example.data.MagicRepository
import com.example.instagram.InstagramApiResult
import com.example.instagram.InstagramAuthSession
import com.example.instagram.InstagramErrorCode
import com.example.instagram.InstagramGraphApiClient
import com.example.instagram.InstagramOAuthConfig
import com.example.instagram.InstagramPublishState
import com.example.instagram.SecureInstagramTokenStore
import com.example.magic.BlankCardProcessor
import com.example.magic.CardAssetLoader
import com.example.magic.CardAssetValidator
import com.example.magic.MediaPipeHandSegmenter
import com.example.magic.OpenCvInitializer
import com.example.magic.PipelineVerifier
import com.example.model.DetectedCardQuad
import com.example.model.GalleryPhoto
import com.example.model.PasscodeParser
import com.example.model.PipelineTimings
import com.example.model.PlayingCard
import com.example.model.PointF2D
import com.example.model.ProcessingProgressStage
import com.example.ui.screens.CapturedCameraPayload
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface AppDestination {
  data object Home : AppDestination

  data class Performance(val stage: PerformanceStage) : AppDestination

  data object Options : AppDestination

  data class Gallery(
    val fromPerformance: Boolean = false,
    val selectedPhotoId: String? = null,
  ) : AppDestination

  data object AssetGallery : AppDestination
}

sealed interface PerformanceStage {
  data object SourceChoice : PerformanceStage

  data object Camera : PerformanceStage

  data class Detecting(val progressStage: ProcessingProgressStage = ProcessingProgressStage.DETECTING) :
    PerformanceStage

  data class DetectionFailed(val message: String) : PerformanceStage

  data class Armed(
    val captureBitmap: Bitmap,
    val target: BlankCardProcessor.VerifiedBlankCardTarget,
    val originalWidth: Int,
    val originalHeight: Int,
    val decodeMs: Long,
  ) : PerformanceStage

  data class Blackout(
    val target: BlankCardProcessor.VerifiedBlankCardTarget,
    val originalWidth: Int,
    val originalHeight: Int,
    val decodeMs: Long,
  ) : PerformanceStage

  data class FakeLockScreen(
    val target: BlankCardProcessor.VerifiedBlankCardTarget,
    val originalWidth: Int,
    val originalHeight: Int,
    val decodeMs: Long,
  ) : PerformanceStage

  data class ProcessingReveal(
    val progressStage: ProcessingProgressStage = ProcessingProgressStage.REPLACING,
  ) : PerformanceStage

  data class Unlocking(val photo: GalleryPhoto?, val timings: PipelineTimings? = null) : PerformanceStage

  data class AfterUnlockBackground(val photo: GalleryPhoto, val timings: PipelineTimings? = null) :
    PerformanceStage

  data class Result(val photo: GalleryPhoto, val timings: PipelineTimings? = null) : PerformanceStage
}

data class All52ProgressState(
  val isRunning: Boolean = false,
  val completedCount: Int = 0,
  val currentCard: PlayingCard? = null,
  val report: PipelineVerifier.All52VerificationReport? = null,
)

class MagicViewModel(application: Application) : AndroidViewModel(application) {

  private val repository = MagicRepository(application.applicationContext)
  private val instagramTokenStore = SecureInstagramTokenStore(application.applicationContext)
  private val instagramConfig = InstagramOAuthConfig()
  private val instagramApi = InstagramGraphApiClient(config = instagramConfig)

  private val _destination = MutableStateFlow<AppDestination>(AppDestination.Home)
  val destination: StateFlow<AppDestination> = _destination.asStateFlow()

  val galleryPhotos: StateFlow<List<GalleryPhoto>> = repository.galleryPhotos

  val lockBackgroundPath: StateFlow<String?> =
    repository.lockBackgroundPath.stateIn(
      scope = viewModelScope,
      started = SharingStarted.WhileSubscribed(5_000),
      initialValue = null,
    )

  val afterUnlockBackgroundPath: StateFlow<String?> =
    repository.afterUnlockBackgroundPath.stateIn(
      scope = viewModelScope,
      started = SharingStarted.WhileSubscribed(5_000),
      initialValue = null,
    )

  val lastPerformancePhotoId: StateFlow<String?> =
    repository.lastPerformancePhotoId.stateIn(
      scope = viewModelScope,
      started = SharingStarted.WhileSubscribed(5_000),
      initialValue = null,
    )

  val hasRequestedInitialPermissions: StateFlow<Boolean> =
    repository.hasRequestedInitialPermissions.stateIn(
      scope = viewModelScope,
      started = SharingStarted.WhileSubscribed(5_000),
      initialValue = true,
    )

  val autoCaptureEnabled: StateFlow<Boolean> =
    repository.autoCaptureEnabled.stateIn(
      scope = viewModelScope,
      started = SharingStarted.Eagerly,
      initialValue = false,
    )

  val autoSaveToGallery: StateFlow<Boolean> =
    repository.autoSaveToGallery.stateIn(
      scope = viewModelScope,
      started = SharingStarted.Eagerly,
      initialValue = true,
    )

  val onlineModeEnabled: StateFlow<Boolean> =
    repository.onlineModeEnabled.stateIn(
      scope = viewModelScope,
      started = SharingStarted.Eagerly,
      initialValue = false,
    )

  val instagramShareTarget: StateFlow<InstagramShareTarget> =
    repository.instagramShareTarget.stateIn(
      scope = viewModelScope,
      started = SharingStarted.Eagerly,
      initialValue = InstagramShareTarget.FEED,
    )

  val instagramProfileLink: StateFlow<String> =
    repository.instagramProfileLink.stateIn(
      scope = viewModelScope,
      started = SharingStarted.Eagerly,
      initialValue = "",
    )

  val instagramAuthSession: StateFlow<InstagramAuthSession?> =
    instagramTokenStore.sessionFlow.stateIn(
      scope = viewModelScope,
      started = SharingStarted.Eagerly,
      initialValue = null,
    )

  private val _instagramAuthInProgress = MutableStateFlow(false)
  val instagramAuthInProgress: StateFlow<Boolean> = _instagramAuthInProgress.asStateFlow()

  private val _pendingInstagramOAuthUri = MutableStateFlow<Uri?>(null)
  val pendingInstagramOAuthUri: StateFlow<Uri?> = _pendingInstagramOAuthUri.asStateFlow()

  private val _instagramPublishState =
    MutableStateFlow<InstagramPublishState>(InstagramPublishState.Idle)
  val instagramPublishState: StateFlow<InstagramPublishState> = _instagramPublishState.asStateFlow()

  val isInstagramOAuthConfigured: Boolean
    get() = instagramConfig.isOAuthConfigured

  val isInstagramImageHostConfigured: Boolean
    get() = instagramConfig.isImageHostConfigured

  private val _pinDigits = MutableStateFlow("")
  val pinDigits: StateFlow<String> = _pinDigits.asStateFlow()

  private val _wrongPinShakeTrigger = MutableStateFlow(0)
  val wrongPinShakeTrigger: StateFlow<Int> = _wrongPinShakeTrigger.asStateFlow()

  private val _showWrongPinText = MutableStateFlow(false)
  val showWrongPinText: StateFlow<Boolean> = _showWrongPinText.asStateFlow()

  private val _statusBanner = MutableStateFlow<String?>(null)
  val statusBanner: StateFlow<String?> = _statusBanner.asStateFlow()

  private val _pendingLegacyGallerySavePhoto = MutableStateFlow<GalleryPhoto?>(null)
  val pendingLegacyGallerySavePhoto: StateFlow<GalleryPhoto?> =
    _pendingLegacyGallerySavePhoto.asStateFlow()

  private val _assetValidationSummary =
    MutableStateFlow<CardAssetValidator.DeckValidationSummary?>(null)
  val assetValidationSummary: StateFlow<CardAssetValidator.DeckValidationSummary?> =
    _assetValidationSummary.asStateFlow()

  private val _all52TestState = MutableStateFlow(All52ProgressState())
  val all52TestState: StateFlow<All52ProgressState> = _all52TestState.asStateFlow()

  private var isProcessingReveal = false
  private var didStartupPreload = false
  private var lastSourceFromGallery = false

  val shouldInterceptVolumeDown: Boolean
    get() {
      val perf = _destination.value as? AppDestination.Performance ?: return false
      return perf.stage is PerformanceStage.Armed ||
        perf.stage is PerformanceStage.Blackout ||
        perf.stage is PerformanceStage.FakeLockScreen
    }

  fun onAppStart() {
    if (didStartupPreload) return
    didStartupPreload = true
    val appCtx = getApplication<Application>()
    CardAssetLoader.preloadAllInBackground(appCtx)
    viewModelScope.launch(Dispatchers.IO) {
      runCatching { OpenCvInitializer.ensureLoaded() }
      runCatching { MediaPipeHandSegmenter.warmUp(appCtx) }
      if (BuildConfig.DEBUG) {
        _assetValidationSummary.value = CardAssetValidator.validateAllInDebug(appCtx)
      }
    }
  }

  fun markInitialPermissionsRequested() {
    viewModelScope.launch { repository.markInitialPermissionsRequested() }
  }

  fun setAutoCaptureEnabled(enabled: Boolean) {
    viewModelScope.launch { repository.setAutoCaptureEnabled(enabled) }
  }

  fun setAutoSaveToGallery(enabled: Boolean) {
    viewModelScope.launch { repository.setAutoSaveToGallery(enabled) }
  }

  fun setOnlineModeEnabled(enabled: Boolean) {
    viewModelScope.launch { repository.setOnlineModeEnabled(enabled) }
  }

  fun setInstagramShareTarget(target: InstagramShareTarget) {
    viewModelScope.launch { repository.setInstagramShareTarget(target) }
  }

  fun setInstagramProfileLink(link: String) {
    viewModelScope.launch { repository.setInstagramProfileLink(link) }
  }

  fun beginInstagramOAuthConnect() {
    if (!instagramConfig.isOAuthConfigured) {
      _statusBanner.value =
        "Set INSTAGRAM_APP_ID and INSTAGRAM_APP_SECRET in Secrets to sign in with Instagram"
      return
    }
    viewModelScope.launch {
      val state = instagramTokenStore.createAndStoreOAuthState()
      val uri = instagramApi.buildAuthorizeUri(state)
      if (uri != null) {
        _instagramAuthInProgress.value = true
        _pendingInstagramOAuthUri.value = uri
      } else {
        _statusBanner.value = "Could not build Instagram authorization URL"
      }
    }
  }

  fun consumePendingInstagramOAuthUri() {
    _pendingInstagramOAuthUri.value = null
  }

  fun handleInstagramOAuthCallback(callbackUri: Uri) {
    val scheme = callbackUri.scheme.orEmpty()
    val host = callbackUri.host.orEmpty()
    val expectedUri = Uri.parse(instagramConfig.redirectUri)
    if (!scheme.equals(expectedUri.scheme, ignoreCase = true) ||
      (expectedUri.host != null && !host.equals(expectedUri.host, ignoreCase = true))
    ) {
      return
    }

    viewModelScope.launch {
      _instagramAuthInProgress.value = true
      try {
        val expectedState = instagramTokenStore.consumePendingOAuthState()
        val parsed = instagramApi.parseOAuthCallback(callbackUri, expectedState)
        if (parsed.code == null) {
          _statusBanner.value = parsed.errorMessage ?: "Instagram connection failed"
          return@launch
        }

        when (val result = instagramApi.exchangeCodeForSession(parsed.code)) {
          is InstagramApiResult.Success -> {
            val saved = instagramTokenStore.saveSession(result.data)
            if (saved) {
              if (instagramProfileLink.value.isBlank() && result.data.username.isNotBlank()) {
                repository.setInstagramProfileLink("@${result.data.username}")
              }
              _statusBanner.value = "Connected Instagram: @${result.data.username}"
            } else {
              _statusBanner.value = "Could not securely store Instagram session"
            }
          }
          is InstagramApiResult.Failure -> {
            _statusBanner.value = result.message
          }
        }
      } finally {
        _instagramAuthInProgress.value = false
      }
    }
  }

  fun disconnectInstagram() {
    viewModelScope.launch {
      instagramTokenStore.clearSession()
      _instagramPublishState.value = InstagramPublishState.Idle
      _statusBanner.value = "Disconnected Instagram account"
    }
  }

  fun openPerformance() {
    _pinDigits.value = ""
    _showWrongPinText.value = false
    _statusBanner.value = null
    _instagramPublishState.value = InstagramPublishState.Idle
    isProcessingReveal = false
    lastSourceFromGallery = false
    _destination.value = AppDestination.Performance(PerformanceStage.SourceChoice)
  }

  fun openCameraFromChoice() {
    lastSourceFromGallery = false
    _destination.value = AppDestination.Performance(PerformanceStage.Camera)
  }

  fun onGalleryPhotoPicked(uri: Uri) {
    lastSourceFromGallery = true
    _destination.value =
      AppDestination.Performance(PerformanceStage.Detecting(ProcessingProgressStage.DETECTING))
    viewModelScope.launch {
      val decoded = repository.decodePickedPhotoForPerformance(uri)
      if (decoded == null) {
        _destination.value =
          AppDestination.Performance(
            PerformanceStage.DetectionFailed("Could not read selected gallery image"),
          )
        return@launch
      }
      val bmpW = decoded.bitmap.width.toFloat().coerceAtLeast(1f)
      val bmpH = decoded.bitmap.height.toFloat().coerceAtLeast(1f)
      val normH = (0.70f * (bmpW / bmpH) / DetectedCardQuad.CARD_ASPECT_RATIO).coerceIn(0.28f, 0.88f)
      val normW = (normH * DetectedCardQuad.CARD_ASPECT_RATIO * (bmpH / bmpW)).coerceIn(0.24f, 0.88f)
      val guideQuad =
        DetectedCardQuad(
          topLeft = PointF2D(0.5f - normW * 0.5f, 0.5f - normH * 0.5f),
          topRight = PointF2D(0.5f + normW * 0.5f, 0.5f - normH * 0.5f),
          bottomRight = PointF2D(0.5f + normW * 0.5f, 0.5f + normH * 0.5f),
          bottomLeft = PointF2D(0.5f - normW * 0.5f, 0.5f + normH * 0.5f),
        )
      onPhotoCaptured(
        CapturedCameraPayload(
          workingBitmap = decoded.bitmap,
          originalWidth = decoded.originalWidth,
          originalHeight = decoded.originalHeight,
          decodeMs = decoded.decodeMs,
          guideQuad = guideQuad,
          previewQuad = null,
          fromGallery = true,
        ),
      )
    }
  }

  fun openAssetGallery() {
    _statusBanner.value = null
    _destination.value = AppDestination.AssetGallery
    if (_assetValidationSummary.value == null) {
      viewModelScope.launch(Dispatchers.IO) {
        _assetValidationSummary.value = CardAssetValidator.validateAll(getApplication())
      }
    }
    if (_all52TestState.value.report == null && !_all52TestState.value.isRunning) {
      runAll52PipelineTest()
    }
  }

  fun runAll52PipelineTest() {
    if (_all52TestState.value.isRunning) return
    _all52TestState.value = All52ProgressState(isRunning = true, completedCount = 0)
    viewModelScope.launch {
      val report =
        PipelineVerifier.runAll52Verification(getApplication()) { completed, card ->
          _all52TestState.value =
            _all52TestState.value.copy(
              isRunning = true,
              completedCount = completed,
              currentCard = card,
            )
        }
      _all52TestState.value =
        All52ProgressState(
          isRunning = false,
          completedCount = PlayingCard.ALL_DECK.size,
          currentCard = null,
          report = report,
        )
    }
  }

  fun exportAll52Report() {
    val report = _all52TestState.value.report ?: return
    viewModelScope.launch {
      val saved = runCatching { repository.exportAll52Report(report) }.getOrNull()
      _statusBanner.value =
        if (saved != null) "Exported private report: ${saved.absolutePath}"
        else "Could not export verification report"
    }
  }

  fun openOptions() {
    _statusBanner.value = null
    _destination.value = AppDestination.Options
  }

  fun openGalleryFromOptions(selectedPhotoId: String? = null) {
    _destination.value =
      AppDestination.Gallery(fromPerformance = false, selectedPhotoId = selectedPhotoId)
  }

  fun openGalleryFromResult() {
    _destination.value =
      AppDestination.Gallery(fromPerformance = true, selectedPhotoId = null)
  }

  fun selectGalleryPhoto(photoId: String?) {
    val current = _destination.value as? AppDestination.Gallery ?: return
    _destination.value = current.copy(selectedPhotoId = photoId)
  }

  fun navigateHome() {
    _pinDigits.value = ""
    _showWrongPinText.value = false
    _statusBanner.value = null
    isProcessingReveal = false
    _destination.value = AppDestination.Home
  }

  fun onPhotoCaptured(payload: CapturedCameraPayload) {
    lastSourceFromGallery = payload.fromGallery
    _destination.value =
      AppDestination.Performance(PerformanceStage.Detecting(ProcessingProgressStage.DETECTING))
    viewModelScope.launch {
      val outcome =
        withContext(Dispatchers.Default) {
          BlankCardProcessor.locateAndVerifyDetailed(
            source = payload.workingBitmap,
            guideQuad = payload.guideQuad,
            previewQuad = payload.previewQuad,
            allowFullFrameSearch = payload.fromGallery,
          )
        }
      val verified = outcome.target
      if (verified == null) {
        payload.workingBitmap.recycle()
        val resId =
          if (outcome.lowEdgeConfidence) R.string.detection_failed_low_edge_confidence
          else R.string.detection_failed_body
        val msg = getApplication<Application>().getString(resId)
        _destination.value = AppDestination.Performance(PerformanceStage.DetectionFailed(msg))
      } else {
        repository.savePendingCapture(payload.workingBitmap)
        _destination.value =
          AppDestination.Performance(
            PerformanceStage.Armed(
              captureBitmap = payload.workingBitmap,
              target = verified,
              originalWidth = payload.originalWidth,
              originalHeight = payload.originalHeight,
              decodeMs = payload.decodeMs,
            ),
          )
      }
    }
  }

  fun retakePhoto() {
    _pinDigits.value = ""
    _showWrongPinText.value = false
    _instagramPublishState.value = InstagramPublishState.Idle
    isProcessingReveal = false
    val nextStage =
      if (lastSourceFromGallery) PerformanceStage.SourceChoice else PerformanceStage.Camera
    _destination.value = AppDestination.Performance(nextStage)
  }

  fun onVolumeDownPressed(): Boolean {
    val perf = _destination.value as? AppDestination.Performance ?: return false
    return when (val stage = perf.stage) {
      is PerformanceStage.Armed -> {
        _pinDigits.value = ""
        _showWrongPinText.value = false
        _destination.value =
          AppDestination.Performance(
            PerformanceStage.Blackout(
              target = stage.target,
              originalWidth = stage.originalWidth,
              originalHeight = stage.originalHeight,
              decodeMs = stage.decodeMs,
            ),
          )
        true
      }
      is PerformanceStage.Blackout,
      is PerformanceStage.FakeLockScreen -> true
      else -> false
    }
  }

  fun onBlackScreenTapped() {
    val perf = _destination.value as? AppDestination.Performance ?: return
    val blackout = perf.stage as? PerformanceStage.Blackout ?: return
    _pinDigits.value = ""
    _showWrongPinText.value = false
    _destination.value =
      AppDestination.Performance(
        PerformanceStage.FakeLockScreen(
          target = blackout.target,
          originalWidth = blackout.originalWidth,
          originalHeight = blackout.originalHeight,
          decodeMs = blackout.decodeMs,
        ),
      )
  }

  fun onPinDigitPressed(digit: Char) {
    if (isProcessingReveal) return
    val perf = _destination.value as? AppDestination.Performance ?: return
    val lockStage = perf.stage as? PerformanceStage.FakeLockScreen ?: return

    val current = _pinDigits.value
    if (current.length >= 4) return

    _showWrongPinText.value = false
    val updated = current + digit
    _pinDigits.value = updated

    if (updated.length == 4) {
      val parsedCard = PasscodeParser.parse(updated)
      if (parsedCard == null) {
        viewModelScope.launch {
          isProcessingReveal = true
          delay(90)
          _wrongPinShakeTrigger.value += 1
          _showWrongPinText.value = true
          delay(420)
          _pinDigits.value = ""
          isProcessingReveal = false
        }
      } else {
        // Pre-decode card bitmap right away on background thread
        CardAssetLoader.preDecodeCardAsync(getApplication(), parsedCard)
        viewModelScope.launch {
          isProcessingReveal = true
          delay(70)
          _destination.value =
            AppDestination.Performance(
              PerformanceStage.ProcessingReveal(ProcessingProgressStage.REPLACING),
            )
          val commitResult =
            repository.commitPerformanceReveal(
              target = lockStage.target,
              card = parsedCard,
              origWidth = lockStage.originalWidth,
              origHeight = lockStage.originalHeight,
              decodeMs = lockStage.decodeMs,
              onStageChanged = { stage ->
                val cur = _destination.value as? AppDestination.Performance
                if (cur?.stage is PerformanceStage.ProcessingReveal) {
                  _destination.value =
                    AppDestination.Performance(PerformanceStage.ProcessingReveal(stage))
                }
              },
            )

          val finalPhoto = commitResult.photo
          if (finalPhoto != null && autoSaveToGallery.value) {
            launchAutoSaveToGallery(finalPhoto)
          }

          // When Online Mode is active, immediately publish silently in the background
          // while ALWAYS displaying the clean AfterUnlockBackground first.
          if (finalPhoto != null && onlineModeEnabled.value) {
            publishPhotoToInstagramInBackground(finalPhoto)
          }

          _destination.value =
            AppDestination.Performance(
              PerformanceStage.Unlocking(commitResult.photo, commitResult.timings),
            )
          delay(270)
          _pinDigits.value = ""
          if (commitResult.photo == null) {
            _destination.value =
              AppDestination.Gallery(fromPerformance = true, selectedPhotoId = null)
          } else {
            // Strict reveal rule: ALWAYS show the configured AfterUnlockBackground after PIN unlock
            // (in both Offline and Online modes) until the user taps the screen to reveal Result.
            _destination.value =
              AppDestination.Performance(
                PerformanceStage.AfterUnlockBackground(commitResult.photo, commitResult.timings),
              )
          }
          isProcessingReveal = false
        }
      }
    }
  }

  fun onAfterUnlockBackgroundTapped() {
    val perf = _destination.value as? AppDestination.Performance ?: return
    val afterStage = perf.stage as? PerformanceStage.AfterUnlockBackground ?: return
    _destination.value =
      AppDestination.Performance(PerformanceStage.Result(afterStage.photo, afterStage.timings))
  }

  fun triggerManualInstagramPublish(photo: GalleryPhoto) {
    publishPhotoToInstagramInBackground(photo)
  }

  private fun publishPhotoToInstagramInBackground(photo: GalleryPhoto) {
    if (_instagramPublishState.value is InstagramPublishState.Publishing) return
    viewModelScope.launch {
      val session = instagramTokenStore.getSession()
      if (session == null) {
        _instagramPublishState.value =
          InstagramPublishState.Failed(
            message = "Instagram not connected — connect your account in Options",
            authExpired = true,
            missingConfig = !instagramConfig.isOAuthConfigured,
          )
        return@launch
      }
      if (session.isExpired()) {
        _instagramPublishState.value =
          InstagramPublishState.Failed(
            message = "Instagram session expired — reconnect in Options",
            authExpired = true,
          )
        return@launch
      }
      if (!instagramConfig.isImageHostConfigured) {
        _instagramPublishState.value =
          InstagramPublishState.Failed(
            message = "Configure Cloudinary or ImgBB image host in Secrets to publish photos",
            missingConfig = true,
          )
        return@launch
      }

      val target = instagramShareTarget.value
      _instagramPublishState.value = InstagramPublishState.Publishing("Preparing Instagram upload")
      val result =
        instagramApi.publishImage(
          session = session,
          imageFile = File(photo.filePath),
          target = target,
          onProgress = { step ->
            _instagramPublishState.value = InstagramPublishState.Publishing(step)
          },
        )

      when (result) {
        is InstagramApiResult.Success -> {
          instagramTokenStore.saveSession(result.data.updatedSession)
          _instagramPublishState.value =
            InstagramPublishState.Published(
              mediaId = result.data.mediaId,
              target = target,
              username = result.data.updatedSession.username,
            )
          _statusBanner.value = "Published to @${result.data.updatedSession.username}"
        }
        is InstagramApiResult.Failure -> {
          if (result.code == InstagramErrorCode.TOKEN_EXPIRED) {
            instagramTokenStore.clearSession()
          }
          _instagramPublishState.value =
            InstagramPublishState.Failed(
              message = result.message,
              authExpired =
                result.code == InstagramErrorCode.TOKEN_EXPIRED ||
                  result.code == InstagramErrorCode.MISSING_PERMISSIONS,
              missingConfig =
                result.code == InstagramErrorCode.MISSING_IMAGE_HOST ||
                  result.code == InstagramErrorCode.MISSING_OAUTH_CREDENTIALS,
            )
        }
      }
    }
  }

  fun getShareablePhotoUri(filePath: String): Uri? =
    runCatching { repository.getShareableUri(filePath) }.getOrNull()

  fun showStatusMessage(message: String) {
    _statusBanner.value = message
  }

  private fun launchAutoSaveToGallery(photo: GalleryPhoto) {
    viewModelScope.launch(Dispatchers.IO) {
      val outcome =
        repository.savePhotoToDevicePictures(
          photoId = photo.id,
          filePath = photo.filePath,
          timestampMillis = photo.timestampMillis,
        )
      when {
        outcome.success -> {
          _statusBanner.value = getApplication<Application>().getString(R.string.saved_to_gallery)
        }
        outcome.requiresStoragePermission -> {
          _pendingLegacyGallerySavePhoto.value = photo
        }
        else -> {
          _statusBanner.value = outcome.errorMessage ?: "Could not save to gallery"
        }
      }
    }
  }

  fun onLegacyStoragePermissionResult(granted: Boolean) {
    val pending = _pendingLegacyGallerySavePhoto.value
    _pendingLegacyGallerySavePhoto.value = null
    if (pending == null) return
    if (granted) {
      launchAutoSaveToGallery(pending)
    } else {
      _statusBanner.value = "Storage permission denied — photo kept inside app gallery"
    }
  }

  fun onPinBackspace() {
    if (isProcessingReveal) return
    val current = _pinDigits.value
    if (current.isNotEmpty()) {
      _pinDigits.value = current.dropLast(1)
      _showWrongPinText.value = false
    }
  }

  fun saveAndSharePhoto(photo: GalleryPhoto, onShareReady: (Uri) -> Unit) {
    viewModelScope.launch {
      if (!repository.hasAlreadySavedToGallery(photo.id)) {
        val outcome =
          repository.savePhotoToDevicePictures(
            photoId = photo.id,
            filePath = photo.filePath,
            timestampMillis = photo.timestampMillis,
          )
        if (outcome.success && !outcome.alreadySaved) {
          _statusBanner.value = getApplication<Application>().getString(R.string.saved_to_gallery)
        } else if (outcome.requiresStoragePermission) {
          _pendingLegacyGallerySavePhoto.value = photo
        } else if (!outcome.success && outcome.errorMessage != null) {
          _statusBanner.value = outcome.errorMessage
        }
      }
      val uri = runCatching { repository.getShareableUri(photo.filePath) }.getOrNull()
      if (uri != null) {
        onShareReady(uri)
      } else {
        _statusBanner.value = "Could not share photo"
      }
    }
  }

  fun exportDebugPipelineImages() {
    viewModelScope.launch {
      val (count, path) = repository.inspectDebugPipelineFiles()
      _statusBanner.value =
        if (count > 0) "$count debug PNGs stored in app private folder ($path)"
        else "No debug pipeline images available"
    }
  }

  fun setLockBackground(uri: Uri) {
    viewModelScope.launch {
      val ok = repository.setLockBackground(uri)
      _statusBanner.value =
        if (ok) "Unlock screen background updated" else "Could not load selected image"
    }
  }

  fun resetLockBackground() {
    viewModelScope.launch {
      repository.resetLockBackground()
      _statusBanner.value = "Restored default unlock screen wallpaper"
    }
  }

  fun setAfterUnlockBackground(uri: Uri) {
    viewModelScope.launch {
      val ok = repository.setAfterUnlockBackground(uri)
      _statusBanner.value =
        if (ok) "After unlock background updated" else "Could not load selected image"
    }
  }

  fun resetAfterUnlockBackground() {
    viewModelScope.launch {
      repository.resetAfterUnlockBackground()
      _statusBanner.value = "Restored default after-unlock background"
    }
  }

  fun addOlderGalleryPhotos(uris: List<Uri>) {
    viewModelScope.launch {
      val count = repository.addOlderGalleryPhotos(uris)
      _statusBanner.value =
        if (count > 0) "Added $count photo${if (count == 1) "" else "s"} to app gallery"
        else "No photos were added"
    }
  }

  fun resetAndDeleteLastPerformancePhoto() {
    viewModelScope.launch {
      val deleted = repository.resetAndDeleteLastPerformancePhoto()
      _statusBanner.value =
        if (deleted) "Deleted last performance photo & reset state"
        else "No recent performance photo to delete"
    }
  }

  fun clearStatusBanner() {
    _statusBanner.value = null
  }
}
