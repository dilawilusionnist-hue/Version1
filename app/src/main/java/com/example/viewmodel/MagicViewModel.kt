package com.example.viewmodel

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import android.util.Log
import androidx.core.graphics.scale
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.ExistingWorkPolicy
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.example.BuildConfig
import com.example.R
import com.example.data.InstagramShareTarget
import com.example.data.MagicRepository
import com.example.guide.GuideLanguage
import com.example.instagram.FacebookPublishState
import com.example.instagram.InstagramApiResult
import com.example.instagram.InstagramConnectionTestResult
import com.example.instagram.InstagramGraphApiClient
import com.example.instagram.InstagramPublishState
import com.example.instagram.InstagramPublishWorker
import com.example.instagram.InstagramSettings
import com.example.instagram.SecureInstagramTokenStore
import com.example.instagram.sanitizeCredentialField
import com.example.instagram.sanitizeInstagramToken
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface AppDestination {
  data object Home : AppDestination

  data class Performance(val stage: PerformanceStage) : AppDestination

  data object Options : AppDestination

  data class Guide(val isAutoLaunch: Boolean = false) : AppDestination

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
  private val instagramApi = InstagramGraphApiClient()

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

  val postToFacebookPage: StateFlow<Boolean> =
    repository.postToFacebookPage.stateIn(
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

  val showHomeGuideIcon: StateFlow<Boolean> =
    repository.showHomeGuideIcon.stateIn(
      scope = viewModelScope,
      started = SharingStarted.Eagerly,
      initialValue = true,
    )

  val protectGuideWithPasscode: StateFlow<Boolean> =
    repository.protectGuideWithPasscode.stateIn(
      scope = viewModelScope,
      started = SharingStarted.Eagerly,
      initialValue = false,
    )

  val guideDontShowAgain: StateFlow<Boolean> =
    repository.guideDontShowAgain.stateIn(
      scope = viewModelScope,
      started = SharingStarted.Eagerly,
      initialValue = false,
    )

  val guideLanguage: StateFlow<GuideLanguage> =
    repository.guideLanguageCode
      .map { GuideLanguage.fromCode(it) }
      .stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = GuideLanguage.defaultForDevice(),
      )

  val instagramSettings: StateFlow<InstagramSettings> = instagramTokenStore.settingsFlow

  private val _instagramTestResult =
    MutableStateFlow<InstagramConnectionTestResult>(InstagramConnectionTestResult.Idle)
  val instagramTestResult: StateFlow<InstagramConnectionTestResult> =
    _instagramTestResult.asStateFlow()

  private val _cloudinaryTestResult =
    MutableStateFlow<InstagramConnectionTestResult>(InstagramConnectionTestResult.Idle)
  val cloudinaryTestResult: StateFlow<InstagramConnectionTestResult> =
    _cloudinaryTestResult.asStateFlow()

  private val _instagramSaveConfirmation = MutableStateFlow<String?>(null)
  val instagramSaveConfirmation: StateFlow<String?> = _instagramSaveConfirmation.asStateFlow()

  private val _instagramPublishState =
    MutableStateFlow<InstagramPublishState>(InstagramPublishState.Idle)
  val instagramPublishState: StateFlow<InstagramPublishState> = _instagramPublishState.asStateFlow()

  private val _facebookTestResult =
    MutableStateFlow<InstagramConnectionTestResult>(InstagramConnectionTestResult.Idle)
  val facebookTestResult: StateFlow<InstagramConnectionTestResult> = _facebookTestResult.asStateFlow()

  private val _facebookSaveConfirmation = MutableStateFlow<String?>(null)
  val facebookSaveConfirmation: StateFlow<String?> = _facebookSaveConfirmation.asStateFlow()

  private val _facebookPublishState =
    MutableStateFlow<FacebookPublishState>(FacebookPublishState.Idle)
  val facebookPublishState: StateFlow<FacebookPublishState> = _facebookPublishState.asStateFlow()

  private val _showGuidePasscodePrompt = MutableStateFlow(false)
  val showGuidePasscodePrompt: StateFlow<Boolean> = _showGuidePasscodePrompt.asStateFlow()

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

  private data class GalleryDebugSnapshot(
    val decodedBitmap: Bitmap?,
    val attemptedQuad: DetectedCardQuad?,
    val failingStage: String,
    val debugNotes: String,
  )

  private var isProcessingReveal = false
  private var didStartupPreload = false
  private var lastSourceFromGallery = false
  private var workObserverJob: Job? = null
  private var guideReturnDestination: AppDestination = AppDestination.Home
  private var galleryDebugSnapshot: GalleryDebugSnapshot? = null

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
    InstagramPublishWorker.ensureNotificationChannel(appCtx)
    viewModelScope.launch(Dispatchers.IO) {
      runCatching { repository.cleanupStaleTempFiles() }
      runCatching { OpenCvInitializer.ensureLoaded() }
      runCatching { MediaPipeHandSegmenter.warmUp(appCtx) }
      if (BuildConfig.DEBUG) {
        _assetValidationSummary.value = CardAssetValidator.validateAllInDebug(appCtx)
      }
    }
    // Open Introduction guide once automatically on first launch unless "Don't show again" was checked
    viewModelScope.launch {
      val dontShow = repository.guideDontShowAgain.first()
      if (!dontShow && _destination.value is AppDestination.Home) {
        guideReturnDestination = AppDestination.Home
        _destination.value = AppDestination.Guide(isAutoLaunch = true)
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

  fun setPostToFacebookPage(enabled: Boolean) {
    viewModelScope.launch { repository.setPostToFacebookPage(enabled) }
  }

  fun setInstagramShareTarget(target: InstagramShareTarget) {
    viewModelScope.launch { repository.setInstagramShareTarget(target) }
  }

  fun setInstagramProfileLink(link: String) {
    viewModelScope.launch { repository.setInstagramProfileLink(link) }
  }

  fun setShowHomeGuideIcon(show: Boolean) {
    viewModelScope.launch { repository.setShowHomeGuideIcon(show) }
  }

  fun setProtectGuideWithPasscode(protect: Boolean) {
    viewModelScope.launch { repository.setProtectGuideWithPasscode(protect) }
  }

  fun setGuideDontShowAgain(dontShow: Boolean) {
    viewModelScope.launch { repository.setGuideDontShowAgain(dontShow) }
  }

  fun setGuideLanguage(lang: GuideLanguage) {
    viewModelScope.launch { repository.setGuideLanguageCode(lang.code) }
  }

  fun openGuide(fromOptions: Boolean = false) {
    guideReturnDestination = if (fromOptions) AppDestination.Options else AppDestination.Home
    if (protectGuideWithPasscode.value) {
      _showGuidePasscodePrompt.value = true
    } else {
      _destination.value = AppDestination.Guide(isAutoLaunch = false)
    }
  }

  fun onGuidePasscodeUnlocked() {
    _showGuidePasscodePrompt.value = false
    _destination.value = AppDestination.Guide(isAutoLaunch = false)
  }

  fun dismissGuidePasscodePrompt() {
    _showGuidePasscodePrompt.value = false
  }

  fun closeGuide() {
    _destination.value = guideReturnDestination
  }

  fun saveInstagramPublishingSettings(
    instagramUserId: String,
    instagramAccessToken: String,
    cloudinaryCloudName: String,
    cloudinaryUploadPreset: String,
    defaultCaption: String,
    explicitSave: Boolean = false,
  ) {
    val saved =
      instagramTokenStore.saveSettings(
        instagramUserId = instagramUserId,
        instagramAccessToken = instagramAccessToken,
        cloudinaryCloudName = cloudinaryCloudName,
        cloudinaryUploadPreset = cloudinaryUploadPreset,
        defaultCaption = defaultCaption,
      )
    val tokenLen = saved.instagramAccessToken.length
    val lengthSummary =
      if (tokenLen > 0) "Token saved: $tokenLen chars"
      else "Access token field is empty"
    _instagramSaveConfirmation.value = lengthSummary
    if (explicitSave) {
      _instagramTestResult.value = InstagramConnectionTestResult.Idle
      _statusBanner.value = "Saved ($lengthSummary)"
    }
  }

  fun saveFacebookPublishingSettings(
    facebookPageId: String,
    facebookPageAccessToken: String,
    explicitSave: Boolean = false,
  ) {
    val cur = instagramTokenStore.getSettings()
    val saved =
      instagramTokenStore.saveSettings(
        instagramUserId = cur.instagramUserId,
        instagramAccessToken = cur.instagramAccessToken,
        cloudinaryCloudName = cur.cloudinaryCloudName,
        cloudinaryUploadPreset = cur.cloudinaryUploadPreset,
        defaultCaption = cur.defaultCaption,
        facebookPageId = sanitizeCredentialField(facebookPageId),
        facebookPageAccessToken = sanitizeInstagramToken(facebookPageAccessToken),
      )
    val tokenLen = saved.facebookPageAccessToken.length
    val lengthSummary =
      if (tokenLen > 0) "FB Token saved: $tokenLen chars"
      else "Facebook Page Access Token field is empty"
    _facebookSaveConfirmation.value = lengthSummary
    if (explicitSave) {
      _facebookTestResult.value = InstagramConnectionTestResult.Idle
      _statusBanner.value = "Saved ($lengthSummary)"
    }
  }

  fun testInstagramConnection() {
    // Always read directly from saved EncryptedSharedPreferences credentials, never from stale UI drafts
    val saved = instagramTokenStore.getSettings()
    val token = sanitizeInstagramToken(saved.instagramAccessToken)
    if (token.isEmpty()) {
      val msg = "Access token field is empty"
      _instagramTestResult.value = InstagramConnectionTestResult.Failure(message = msg)
      _statusBanner.value = msg
      return
    }
    _instagramTestResult.value = InstagramConnectionTestResult.Testing
    viewModelScope.launch {
      when (val res = instagramApi.testInstagramConnection(token)) {
        is InstagramApiResult.Success -> {
          val info = res.data
          val acctType = info.accountType.ifBlank { "Instagram" }
          val displayUser = info.username.ifBlank { info.userId }
          instagramTokenStore.updateVerifiedProfile(
            userId = info.userId,
            username = info.username,
            accountType = acctType,
          )
          if (instagramProfileLink.value.isBlank() && info.username.isNotBlank()) {
            repository.setInstagramProfileLink("@${info.username}")
          }
          val msg = "@$displayUser - $acctType"
          _instagramTestResult.value = InstagramConnectionTestResult.Success(msg)
          _statusBanner.value = "Instagram connected: @$displayUser"
        }
        is InstagramApiResult.Failure -> {
          _instagramTestResult.value =
            InstagramConnectionTestResult.Failure(
              message = res.message,
              rawDetail = res.rawDetail,
            )
          _statusBanner.value = res.message
        }
      }
    }
  }

  fun testFacebookConnection() {
    val saved = instagramTokenStore.getSettings()
    val pageId = sanitizeCredentialField(saved.facebookPageId)
    val token = sanitizeInstagramToken(saved.facebookPageAccessToken)
    if (pageId.isEmpty()) {
      val msg = "Facebook Page ID field is empty"
      _facebookTestResult.value = InstagramConnectionTestResult.Failure(message = msg)
      _statusBanner.value = msg
      return
    }
    if (token.isEmpty()) {
      val msg = "Facebook Page Access Token field is empty"
      _facebookTestResult.value = InstagramConnectionTestResult.Failure(message = msg)
      _statusBanner.value = msg
      return
    }
    _facebookTestResult.value = InstagramConnectionTestResult.Testing
    viewModelScope.launch {
      when (val res = instagramApi.testFacebookPageConnection(pageId, token)) {
        is InstagramApiResult.Success -> {
          val info = res.data
          instagramTokenStore.updateVerifiedFacebookPage(
            pageId = info.pageId,
            pageName = info.name,
          )
          _facebookTestResult.value =
            InstagramConnectionTestResult.Success("Connected (${info.name})")
          _statusBanner.value = "Facebook Page connected: ${info.name}"
        }
        is InstagramApiResult.Failure -> {
          _facebookTestResult.value =
            InstagramConnectionTestResult.Failure(
              message = res.message,
              rawDetail = res.rawDetail,
            )
          _statusBanner.value = res.message
        }
      }
    }
  }

  fun testCloudinaryUpload() {
    // Always read directly from saved EncryptedSharedPreferences credentials
    val saved = instagramTokenStore.getSettings()
    _cloudinaryTestResult.value = InstagramConnectionTestResult.Testing
    viewModelScope.launch {
      val res =
        instagramApi.testCloudinaryUpload(
          cloudName = saved.cloudinaryCloudName,
          uploadPreset = saved.cloudinaryUploadPreset,
          cacheDir = getApplication<Application>().cacheDir,
        )
      when (res) {
        is InstagramApiResult.Success -> {
          _cloudinaryTestResult.value = InstagramConnectionTestResult.Success("OK — upload succeeded")
          _statusBanner.value = "Cloudinary test: OK"
        }
        is InstagramApiResult.Failure -> {
          _cloudinaryTestResult.value =
            InstagramConnectionTestResult.Failure(
              message = res.message,
              rawDetail = res.rawDetail,
            )
          _statusBanner.value = res.message
        }
      }
    }
  }

  fun clearInstagramCredentials() {
    instagramTokenStore.clearAll()
    _instagramTestResult.value = InstagramConnectionTestResult.Idle
    _cloudinaryTestResult.value = InstagramConnectionTestResult.Idle
    _instagramSaveConfirmation.value = null
    _instagramPublishState.value = InstagramPublishState.Idle
    _facebookTestResult.value = InstagramConnectionTestResult.Idle
    _facebookSaveConfirmation.value = null
    _facebookPublishState.value = FacebookPublishState.Idle
    _statusBanner.value = "Cleared Instagram & Facebook publishing settings"
  }

  fun openPerformance() {
    _pinDigits.value = ""
    _showWrongPinText.value = false
    _statusBanner.value = null
    _instagramPublishState.value = InstagramPublishState.Idle
    _facebookPublishState.value = FacebookPublishState.Idle
    isProcessingReveal = false
    lastSourceFromGallery = false
    clearGalleryDebugSnapshot()
    _destination.value = AppDestination.Performance(PerformanceStage.SourceChoice)
  }

  fun openCameraFromChoice() {
    lastSourceFromGallery = false
    clearGalleryDebugSnapshot()
    _destination.value = AppDestination.Performance(PerformanceStage.Camera)
  }

  fun onGalleryPhotoPicked(uri: Uri) {
    lastSourceFromGallery = true
    _statusBanner.value = null
    _destination.value =
      AppDestination.Performance(PerformanceStage.Detecting(ProcessingProgressStage.DETECTING))
    viewModelScope.launch {
      when (val decodeOutcome = repository.decodePickedPhotoForPerformance(uri)) {
        is MagicRepository.GalleryDecodeResult.Failure -> {
          Log.w("GalleryFlow", "Gallery decode failed: stage=${decodeOutcome.stage}")
          updateGalleryDebugSnapshot(
            source = null,
            attemptedQuad = null,
            failingStage = decodeOutcome.stage,
            debugNotes = "uri_decode_failed",
          )
          _destination.value =
            AppDestination.Performance(PerformanceStage.DetectionFailed(decodeOutcome.userMessage))
        }

        is MagicRepository.GalleryDecodeResult.Success -> {
          val locateOutcome =
            withContext(Dispatchers.Default) {
              BlankCardProcessor.locateForGallery(decodeOutcome.bitmap)
            }
          updateGalleryDebugSnapshot(
            source = decodeOutcome.bitmap,
            attemptedQuad = locateOutcome.attemptedQuad,
            failingStage = locateOutcome.failingStage,
            debugNotes = locateOutcome.debugSummary,
          )
          val verified = locateOutcome.target
          if (verified == null) {
            Log.w("GalleryFlow", "Gallery detect failed: stage=${locateOutcome.failingStage}")
            decodeOutcome.bitmap.recycle()
            val resId =
              when (locateOutcome.failure) {
                BlankCardProcessor.GalleryLocateFailure.TOO_SMALL -> R.string.gallery_error_too_small
                BlankCardProcessor.GalleryLocateFailure.TOO_DARK_OR_BLURRY ->
                  R.string.gallery_error_dark_or_blurry
                BlankCardProcessor.GalleryLocateFailure.NOT_FOUND, null ->
                  R.string.gallery_error_card_not_found
              }
            val msg = getApplication<Application>().getString(resId)
            _destination.value = AppDestination.Performance(PerformanceStage.DetectionFailed(msg))
          } else {
            repository.savePendingCapture(decodeOutcome.bitmap)
            _destination.value =
              AppDestination.Performance(
                PerformanceStage.Armed(
                  captureBitmap = decodeOutcome.bitmap,
                  target = verified,
                  originalWidth = decodeOutcome.originalWidth,
                  originalHeight = decodeOutcome.originalHeight,
                  decodeMs = decodeOutcome.decodeMs,
                ),
              )
          }
        }
      }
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
    _instagramTestResult.value = InstagramConnectionTestResult.Idle
    _cloudinaryTestResult.value = InstagramConnectionTestResult.Idle
    _facebookTestResult.value = InstagramConnectionTestResult.Idle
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
    clearGalleryDebugSnapshot()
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
    _statusBanner.value = null
    _instagramPublishState.value = InstagramPublishState.Idle
    _facebookPublishState.value = FacebookPublishState.Idle
    isProcessingReveal = false
    clearGalleryDebugSnapshot()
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

          if (finalPhoto != null && (onlineModeEnabled.value || postToFacebookPage.value)) {
            enqueueSocialPublish(
              photo = finalPhoto,
              publishInstagram = onlineModeEnabled.value,
              publishFacebook = postToFacebookPage.value,
            )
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
    triggerManualSocialPublish(photo)
  }

  fun triggerManualSocialPublish(photo: GalleryPhoto) {
    val settings = instagramTokenStore.getSettings()
    val igEnabled = onlineModeEnabled.value
    val fbEnabled = postToFacebookPage.value
    val pubIg =
      when {
        igEnabled || fbEnabled -> igEnabled
        settings.hasInstagramCredentials -> true
        else -> !settings.hasFacebookCredentials
      }
    val pubFb =
      when {
        igEnabled || fbEnabled -> fbEnabled
        else -> settings.hasFacebookCredentials
      }
    enqueueSocialPublish(
      photo = photo,
      publishInstagram = pubIg,
      publishFacebook = pubFb,
    )
  }

  private fun enqueueSocialPublish(
    photo: GalleryPhoto,
    publishInstagram: Boolean,
    publishFacebook: Boolean,
  ) {
    if (!publishInstagram && !publishFacebook) return
    val settings = instagramTokenStore.getSettings()

    var runIg = publishInstagram
    var runFb = publishFacebook

    if (runIg) {
      when {
        !settings.hasInstagramCredentials -> {
          _instagramPublishState.value =
            InstagramPublishState.Failed(
              message = "Enter Instagram Access Token in Options",
              missingConfig = true,
            )
          runIg = false
        }
        !settings.hasCloudinaryCredentials -> {
          _instagramPublishState.value =
            InstagramPublishState.Failed(
              message = "Enter Cloudinary Cloud Name & Preset in Options",
              missingConfig = true,
            )
          runIg = false
        }
        settings.isExpired() -> {
          _instagramPublishState.value =
            InstagramPublishState.Failed(
              message = InstagramGraphApiClient.TOKEN_EXPIRED_USER_MESSAGE,
              authExpired = true,
            )
          runIg = false
        }
      }
    } else {
      _instagramPublishState.value = InstagramPublishState.Idle
    }

    if (runFb) {
      when {
        !settings.hasFacebookCredentials -> {
          _facebookPublishState.value =
            FacebookPublishState.Failed(
              message = "Enter Facebook Page ID & Token in Options",
              missingConfig = true,
            )
          runFb = false
        }
        !settings.hasCloudinaryCredentials -> {
          _facebookPublishState.value =
            FacebookPublishState.Failed(
              message = "Enter Cloudinary Cloud Name & Preset in Options",
              missingConfig = true,
            )
          runFb = false
        }
      }
    } else {
      _facebookPublishState.value = FacebookPublishState.Idle
    }

    if (!runIg && !runFb) return

    val target = instagramShareTarget.value
    val request =
      InstagramPublishWorker.buildWorkRequest(
        imagePath = photo.filePath,
        target = target,
        publishInstagram = runIg,
        publishFacebook = runFb,
      )
    val wm = WorkManager.getInstance(getApplication())
    wm.enqueueUniqueWork(
      "mindprint_social_publish_${photo.id}",
      ExistingWorkPolicy.REPLACE,
      request,
    )
    if (runIg) _instagramPublishState.value = InstagramPublishState.Publishing("Queued for Instagram")
    if (runFb) _facebookPublishState.value = FacebookPublishState.Publishing("Queued for Facebook")

    workObserverJob?.cancel()
    workObserverJob =
      viewModelScope.launch {
        wm.getWorkInfoByIdFlow(request.id).collect { info ->
          if (info == null) return@collect
          when (info.state) {
            WorkInfo.State.ENQUEUED -> {
              if (runIg) _instagramPublishState.value = InstagramPublishState.Publishing("Waiting for network…")
              if (runFb) _facebookPublishState.value = FacebookPublishState.Publishing("Waiting for network…")
            }
            WorkInfo.State.RUNNING -> {
              val step =
                info.progress.getString(InstagramPublishWorker.KEY_PROGRESS_STEP)
                  ?: "Uploading & publishing…"
              if (runIg) _instagramPublishState.value = InstagramPublishState.Publishing(step)
              if (runFb) _facebookPublishState.value = FacebookPublishState.Publishing(step)
            }
            WorkInfo.State.SUCCEEDED,
            WorkInfo.State.FAILED,
            WorkInfo.State.CANCELLED -> {
              val out = info.outputData
              val igRequested = out.getBoolean(InstagramPublishWorker.KEY_IG_REQUESTED, runIg)
              val fbRequested = out.getBoolean(InstagramPublishWorker.KEY_FB_REQUESTED, runFb)
              val bannerParts = mutableListOf<String>()

              if (runIg && igRequested) {
                val igOk = out.getBoolean(InstagramPublishWorker.KEY_IG_SUCCEEDED, false)
                if (igOk) {
                  val mediaId = out.getString(InstagramPublishWorker.KEY_MEDIA_ID).orEmpty()
                  val uname = out.getString(InstagramPublishWorker.KEY_USERNAME).orEmpty()
                  _instagramPublishState.value =
                    InstagramPublishState.Published(
                      mediaId = mediaId,
                      target = target,
                      username = uname,
                    )
                  bannerParts +=
                    if (uname.isNotBlank()) "Instagram: @$uname" else "Instagram: Published"
                } else {
                  val err = out.getString(InstagramPublishWorker.KEY_IG_ERROR) ?: "Instagram publish failed"
                  val rawErr = out.getString(InstagramPublishWorker.KEY_IG_RAW_ERROR)
                  val expired = out.getBoolean(InstagramPublishWorker.KEY_IG_AUTH_EXPIRED, false)
                  val missing = out.getBoolean(InstagramPublishWorker.KEY_IG_MISSING_CONFIG, false)
                  _instagramPublishState.value =
                    InstagramPublishState.Failed(
                      message = err,
                      rawDetail = rawErr,
                      authExpired = expired,
                      missingConfig = missing,
                    )
                  bannerParts += "Instagram: $err"
                }
              }

              if (runFb && fbRequested) {
                val fbOk = out.getBoolean(InstagramPublishWorker.KEY_FB_SUCCEEDED, false)
                if (fbOk) {
                  val postId = out.getString(InstagramPublishWorker.KEY_FB_POST_ID).orEmpty()
                  val postUrl = out.getString(InstagramPublishWorker.KEY_FB_POST_URL).orEmpty()
                  val pageName = out.getString(InstagramPublishWorker.KEY_FB_PAGE_NAME).orEmpty()
                  _facebookPublishState.value =
                    FacebookPublishState.Published(
                      postId = postId,
                      postUrl = postUrl,
                      pageName = pageName,
                    )
                  bannerParts +=
                    if (pageName.isNotBlank()) "Facebook: $pageName" else "Facebook: Published"
                } else {
                  val err = out.getString(InstagramPublishWorker.KEY_FB_ERROR) ?: "Facebook publish failed"
                  val rawErr = out.getString(InstagramPublishWorker.KEY_FB_RAW_ERROR)
                  val expired = out.getBoolean(InstagramPublishWorker.KEY_FB_AUTH_EXPIRED, false)
                  val missing = out.getBoolean(InstagramPublishWorker.KEY_FB_MISSING_CONFIG, false)
                  _facebookPublishState.value =
                    FacebookPublishState.Failed(
                      message = err,
                      rawDetail = rawErr,
                      authExpired = expired,
                      missingConfig = missing,
                    )
                  bannerParts += "Facebook: $err"
                }
              }

              if (bannerParts.isNotEmpty()) {
                _statusBanner.value = bannerParts.joinToString(" · ")
              }
              instagramTokenStore.reload()
            }
            WorkInfo.State.BLOCKED -> {
              if (runIg) _instagramPublishState.value = InstagramPublishState.Publishing("Waiting to publish…")
              if (runFb) _facebookPublishState.value = FacebookPublishState.Publishing("Waiting to publish…")
            }
          }
        }
      }
  }

  fun preparePhotoForSharing(
    photo: GalleryPhoto,
    onReady: (Uri) -> Unit,
  ) {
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
        onReady(uri)
      } else {
        _statusBanner.value = "Could not share photo"
      }
    }
  }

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
    preparePhotoForSharing(photo, onShareReady)
  }

  fun exportDebugPipelineImages() {
    viewModelScope.launch {
      val snap = galleryDebugSnapshot
      if (snap != null) {
        repository.saveGalleryDebugArtifacts(
          decodedBitmap = snap.decodedBitmap,
          attemptedQuad = snap.attemptedQuad,
          failingStage = snap.failingStage,
          debugNotes = snap.debugNotes,
        )
      }
      val (count, path) = repository.inspectDebugPipelineFiles()
      _statusBanner.value =
        when {
          snap != null && count > 0 ->
            "Saved debug ($count files, stage=${snap.failingStage}) in $path"
          count > 0 -> "$count debug files stored in app private folder ($path)"
          else -> "No debug pipeline images available"
        }
    }
  }

  private fun updateGalleryDebugSnapshot(
    source: Bitmap?,
    attemptedQuad: DetectedCardQuad?,
    failingStage: String,
    debugNotes: String,
  ) {
    val prev = galleryDebugSnapshot
    val copy =
      if (source != null && !source.isRecycled) {
        val longest = maxOf(source.width, source.height).coerceAtLeast(1)
        val scale = if (longest > 1200) 1200f / longest.toFloat() else 1f
        val dw = (source.width * scale).toInt().coerceAtLeast(1)
        val dh = (source.height * scale).toInt().coerceAtLeast(1)
        runCatching {
          if (scale < 1f) source.scale(dw, dh) else source.copy(Bitmap.Config.ARGB_8888, false)
        }.getOrNull()
      } else {
        null
      }
    prev?.decodedBitmap?.let { if (!it.isRecycled && it !== copy) it.recycle() }
    galleryDebugSnapshot =
      GalleryDebugSnapshot(
        decodedBitmap = copy,
        attemptedQuad = attemptedQuad,
        failingStage = failingStage,
        debugNotes = debugNotes,
      )
  }

  private fun clearGalleryDebugSnapshot() {
    val prev = galleryDebugSnapshot
    galleryDebugSnapshot = null
    prev?.decodedBitmap?.let { if (!it.isRecycled) it.recycle() }
  }

  override fun onCleared() {
    clearGalleryDebugSnapshot()
    super.onCleared()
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
