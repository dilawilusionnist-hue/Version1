package com.example.viewmodel

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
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
import com.example.instagram.InstagramErrorCode
import com.example.instagram.InstagramGraphApiClient
import com.example.instagram.InstagramPublishState
import com.example.instagram.InstagramPublishWorker
import com.example.instagram.InstagramSettings
import com.example.instagram.InstagramTokenType
import com.example.instagram.SecureInstagramTokenStore
import com.example.instagram.sanitizeCredentialField
import com.example.instagram.sanitizeInstagramToken
import com.example.magic.BlankCardProcessor
import com.example.magic.CardAssetLoader
import com.example.magic.CardAssetValidator
import com.example.magic.DetectionMode
import com.example.magic.HapticCueHelper
import com.example.magic.JokerCardProcessor
import com.example.magic.MagicPipelineConstants
import com.example.magic.MediaPipeHandSegmenter
import com.example.magic.OpenCvInitializer
import com.example.magic.PipelineVerifier
import com.example.magic.RealismReport
import com.example.model.DetectedCardQuad
import com.example.model.GalleryPhoto
import com.example.model.PasscodeParser
import com.example.model.PerformanceCardType
import com.example.model.PipelineTimings
import com.example.model.PlayingCard
import com.example.model.PointF2D
import com.example.model.ProcessingProgressStage
import com.example.model.VerifiedCardTarget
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
  data class SelectCardType(val selectedType: PerformanceCardType = PerformanceCardType.WHITE_CARD) :
    PerformanceStage

  data class Camera(val cardType: PerformanceCardType = PerformanceCardType.WHITE_CARD) :
    PerformanceStage

  data class Detecting(
    val progressStage: ProcessingProgressStage = ProcessingProgressStage.DETECTING,
    val cardType: PerformanceCardType = PerformanceCardType.WHITE_CARD,
  ) : PerformanceStage

  data class DetectionFailed(
    val message: String,
    val cardType: PerformanceCardType = PerformanceCardType.WHITE_CARD,
    val canAdjustCorners: Boolean = false,
  ) : PerformanceStage

  data class ManualCornerAdjust(
    val captureBitmap: Bitmap,
    val initialQuad: DetectedCardQuad,
    val cardType: PerformanceCardType,
    val originalWidth: Int,
    val originalHeight: Int,
    val decodeMs: Long,
    val reason: String,
  ) : PerformanceStage

  data class Armed(
    val captureBitmap: Bitmap,
    val target: VerifiedCardTarget,
    val cardType: PerformanceCardType,
    val originalWidth: Int,
    val originalHeight: Int,
    val decodeMs: Long,
  ) : PerformanceStage

  data class Blackout(
    val target: VerifiedCardTarget,
    val cardType: PerformanceCardType,
    val originalWidth: Int,
    val originalHeight: Int,
    val decodeMs: Long,
  ) : PerformanceStage

  data class FakeLockScreen(
    val target: VerifiedCardTarget,
    val cardType: PerformanceCardType,
    val originalWidth: Int,
    val originalHeight: Int,
    val decodeMs: Long,
  ) : PerformanceStage

  data class ProcessingReveal(
    val progressStage: ProcessingProgressStage = ProcessingProgressStage.REPLACING,
    val cardType: PerformanceCardType = PerformanceCardType.WHITE_CARD,
  ) : PerformanceStage

  data class Unlocking(
    val photo: GalleryPhoto?,
    val timings: PipelineTimings? = null,
    val cardType: PerformanceCardType = PerformanceCardType.WHITE_CARD,
    val realismReport: RealismReport? = null,
    val savedByGate: Boolean = true,
  ) : PerformanceStage

  data class AfterUnlockBackground(
    val photo: GalleryPhoto,
    val timings: PipelineTimings? = null,
    val cardType: PerformanceCardType = PerformanceCardType.WHITE_CARD,
    val realismReport: RealismReport? = null,
    val savedByGate: Boolean = true,
  ) : PerformanceStage

  data class Result(
    val photo: GalleryPhoto,
    val timings: PipelineTimings? = null,
    val cardType: PerformanceCardType = PerformanceCardType.WHITE_CARD,
    val realismReport: RealismReport? = null,
    val savedByGate: Boolean = true,
  ) : PerformanceStage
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

  val detectionMode: StateFlow<DetectionMode> =
    repository.detectionMode.stateIn(
      scope = viewModelScope,
      started = SharingStarted.Eagerly,
      initialValue = DetectionMode.CLASSIC,
    )

  val realismCueEnabled: StateFlow<Boolean> =
    repository.realismCueEnabled.stateIn(
      scope = viewModelScope,
      started = SharingStarted.Eagerly,
      initialValue = false,
    )

  val realismMinScore: StateFlow<Int> =
    repository.realismMinScore.stateIn(
      scope = viewModelScope,
      started = SharingStarted.Eagerly,
      initialValue = 95,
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

  private var isProcessingReveal = false
  private var didStartupPreload = false
  private var workObserverJob: Job? = null
  private var guideReturnDestination: AppDestination = AppDestination.Home
  private var activePerformanceCardType: PerformanceCardType = PerformanceCardType.WHITE_CARD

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

  fun setDetectionMode(mode: DetectionMode) {
    viewModelScope.launch { repository.setDetectionMode(mode) }
  }

  fun setRealismCueEnabled(enabled: Boolean) {
    viewModelScope.launch { repository.setRealismCueEnabled(enabled) }
  }

  fun setRealismMinScore(score: Int) {
    viewModelScope.launch { repository.setRealismMinScore(score) }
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
    graphApiVersion: String = instagramTokenStore.getSettings().graphApiVersion,
  ) {
    val saved =
      instagramTokenStore.saveSettings(
        instagramUserId = instagramUserId,
        instagramAccessToken = instagramAccessToken,
        cloudinaryCloudName = cloudinaryCloudName,
        cloudinaryUploadPreset = cloudinaryUploadPreset,
        defaultCaption = defaultCaption,
        graphApiVersion = graphApiVersion,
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
        graphApiVersion = cur.graphApiVersion,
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
      when (
        val res =
          instagramApi.testInstagramConnection(
            accessToken = token,
            instagramUserId = saved.instagramUserId,
            graphApiVersion = saved.graphApiVersion,
          )
      ) {
        is InstagramApiResult.Success -> {
          val info = res.data
          val acctType = info.accountType.ifBlank { "Instagram" }
          val displayUser = info.username.ifBlank { info.userId }
          val validation = info.tokenValidation
          instagramTokenStore.updateVerifiedProfile(
            userId = info.userId,
            username = info.username,
            accountType = acctType,
          )
          instagramTokenStore.updateInstagramTokenValidation(
            isValid = true,
            expiresAtEpochMs = validation?.expiresAtEpochMs,
            neverExpires = validation?.neverExpires == true,
            expiryVerified = validation != null && !validation.debugUnavailableRequiresAppToken,
            tokenKind =
              validation?.tokenKind?.ifBlank { null }
                ?: if (saved.tokenType == InstagramTokenType.FACEBOOK_LOGIN) "USER" else "INSTAGRAM_LOGIN",
          )
          if (instagramProfileLink.value.isBlank() && info.username.isNotBlank()) {
            repository.setInstagramProfileLink("@${info.username}")
          }
          val msg = "@$displayUser - $acctType (${saved.graphApiVersion})"
          _instagramTestResult.value = InstagramConnectionTestResult.Success(msg)
          _statusBanner.value = "Instagram connected: @$displayUser"
        }
        is InstagramApiResult.Failure -> {
          val authExpired =
            res.code == InstagramErrorCode.TOKEN_EXPIRED ||
              res.code == InstagramErrorCode.INVALID_TOKEN
          if (authExpired) {
            instagramTokenStore.updateInstagramTokenValidation(
              isValid = false,
              expiresAtEpochMs = res.expiresAtEpochMs,
              neverExpires = false,
              expiryVerified = res.expiresAtEpochMs != null,
              tokenKind = res.tokenKind.orEmpty(),
              errorMessage = res.message,
            )
          }
          _instagramTestResult.value =
            InstagramConnectionTestResult.Failure(
              message = res.message,
              rawDetail = res.rawDetail,
              authExpired = authExpired,
            )
          _statusBanner.value = res.message
        }
      }
    }
  }

  fun setGraphApiVersion(version: String) {
    val cur = instagramTokenStore.getSettings()
    val saved =
      instagramTokenStore.saveSettings(
        instagramUserId = cur.instagramUserId,
        instagramAccessToken = cur.instagramAccessToken,
        cloudinaryCloudName = cur.cloudinaryCloudName,
        cloudinaryUploadPreset = cur.cloudinaryUploadPreset,
        defaultCaption = cur.defaultCaption,
        facebookPageId = cur.facebookPageId,
        facebookPageAccessToken = cur.facebookPageAccessToken,
        graphApiVersion = version,
      )
    _statusBanner.value = "Graph API version set to ${saved.graphApiVersion}"
  }

  fun validateInstagramTokenNow() {
    val saved = instagramTokenStore.getSettings()
    if (sanitizeInstagramToken(saved.instagramAccessToken).isEmpty()) {
      val msg = "Access token field is empty"
      _instagramTestResult.value = InstagramConnectionTestResult.Failure(message = msg)
      _statusBanner.value = msg
      return
    }
    _instagramTestResult.value = InstagramConnectionTestResult.Testing
    viewModelScope.launch {
      when (val res = instagramApi.validateAndPrepareInstagramToken(saved)) {
        is InstagramApiResult.Success -> {
          val outcome = res.data
          val updated =
            if (outcome.refreshed) {
              instagramTokenStore.updateRefreshedToken(
                newToken = outcome.updatedSettings.instagramAccessToken,
                addedAtEpochMs = outcome.updatedSettings.tokenAddedAtEpochMs,
                expiresAtEpochMs = outcome.updatedSettings.tokenExpiresAtEpochMs,
              )
            } else {
              val v = outcome.validation
              instagramTokenStore.updateInstagramTokenValidation(
                isValid = true,
                expiresAtEpochMs = v?.expiresAtEpochMs,
                neverExpires = v?.neverExpires == true,
                expiryVerified = v != null && !v.debugUnavailableRequiresAppToken,
                tokenKind = v?.tokenKind.orEmpty(),
              )
            }
          val statusDesc =
            when {
              outcome.refreshed -> "Token refreshed (${updated.daysRemaining()} days remaining)"
              updated.tokenNeverExpires -> "Valid via ${updated.graphApiVersion} · Never expires"
              updated.tokenExpiryVerifiedByMeta && updated.effectiveExpiresAtEpochMs > 0L ->
                "Valid via ${updated.graphApiVersion} · ${updated.daysRemaining()} days remaining"
              else -> "Token valid (${updated.graphApiVersion})"
            }
          _instagramTestResult.value = InstagramConnectionTestResult.Success(statusDesc)
          _statusBanner.value = statusDesc
        }
        is InstagramApiResult.Failure -> {
          val authExpired =
            res.code == InstagramErrorCode.TOKEN_EXPIRED ||
              res.code == InstagramErrorCode.INVALID_TOKEN
          if (authExpired) {
            instagramTokenStore.updateInstagramTokenValidation(
              isValid = false,
              expiresAtEpochMs = res.expiresAtEpochMs,
              neverExpires = false,
              expiryVerified = res.expiresAtEpochMs != null,
              tokenKind = res.tokenKind.orEmpty(),
              errorMessage = res.message,
            )
          }
          _instagramTestResult.value =
            InstagramConnectionTestResult.Failure(
              message = res.message,
              rawDetail = res.rawDetail,
              authExpired = authExpired,
            )
          _statusBanner.value = res.message
        }
      }
    }
  }

  fun refreshInstagramTokenNow() {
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
      when (val res = instagramApi.refreshTokenNow(saved)) {
        is InstagramApiResult.Success -> {
          val updated = res.data
          instagramTokenStore.updateRefreshedToken(
            newToken = updated.instagramAccessToken,
            addedAtEpochMs = updated.tokenAddedAtEpochMs,
            expiresAtEpochMs = updated.tokenExpiresAtEpochMs,
          )
          val daysLeft = updated.daysRemaining()
          val msg = "Token refreshed (${updated.instagramAccessToken.length} chars · $daysLeft days remaining)"
          _instagramSaveConfirmation.value = "Token saved: ${updated.instagramAccessToken.length} chars"
          _instagramTestResult.value = InstagramConnectionTestResult.Success(msg)
          _statusBanner.value = msg
        }
        is InstagramApiResult.Failure -> {
          val authExpired =
            res.code == InstagramErrorCode.TOKEN_EXPIRED ||
              res.code == InstagramErrorCode.INVALID_TOKEN
          if (authExpired) {
            instagramTokenStore.updateInstagramTokenValidation(
              isValid = false,
              expiresAtEpochMs = res.expiresAtEpochMs,
              neverExpires = false,
              expiryVerified = res.expiresAtEpochMs != null,
              tokenKind = res.tokenKind.orEmpty(),
              errorMessage = res.message,
            )
          }
          _instagramTestResult.value =
            InstagramConnectionTestResult.Failure(
              message = res.message,
              rawDetail = res.rawDetail,
              authExpired = authExpired,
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
      when (
        val res =
          instagramApi.testFacebookPageConnection(
            pageId = pageId,
            pageAccessToken = token,
            graphApiVersion = saved.graphApiVersion,
          )
      ) {
        is InstagramApiResult.Success -> {
          val info = res.data
          val validation = info.tokenValidation
          instagramTokenStore.updateVerifiedFacebookPage(
            pageId = info.pageId,
            pageName = info.name,
            resolvedPageAccessToken = info.resolvedPageAccessToken,
          )
          instagramTokenStore.updateFacebookTokenValidation(
            isValid = true,
            expiresAtEpochMs = validation?.expiresAtEpochMs,
            neverExpires = validation?.neverExpires == true,
            expiryVerified = validation != null && !validation.debugUnavailableRequiresAppToken,
            tokenKind =
              if (!info.resolvedPageAccessToken.isNullOrBlank()) "PAGE"
              else validation?.tokenKind.orEmpty(),
          )
          if (!info.resolvedPageAccessToken.isNullOrBlank()) {
            _facebookSaveConfirmation.value =
              "Page Access Token resolved (${info.resolvedPageAccessToken.length} chars)"
          }
          _facebookTestResult.value =
            InstagramConnectionTestResult.Success("Connected (${info.name} · ${saved.graphApiVersion})")
          _statusBanner.value = "Facebook Page connected: ${info.name}"
        }
        is InstagramApiResult.Failure -> {
          val authExpired =
            res.code == InstagramErrorCode.TOKEN_EXPIRED ||
              res.code == InstagramErrorCode.INVALID_TOKEN
          if (authExpired) {
            instagramTokenStore.updateFacebookTokenValidation(
              isValid = false,
              expiresAtEpochMs = res.expiresAtEpochMs,
              neverExpires = false,
              expiryVerified = res.expiresAtEpochMs != null,
              tokenKind = res.tokenKind.orEmpty(),
              errorMessage = res.message,
            )
          }
          _facebookTestResult.value =
            InstagramConnectionTestResult.Failure(
              message = res.message,
              rawDetail = res.rawDetail,
              authExpired = authExpired,
            )
          _statusBanner.value = res.message
        }
      }
    }
  }

  fun openOptionsForReconnect(reason: String = "Reconnect your expired Meta token and tap Test") {
    _instagramTestResult.value = InstagramConnectionTestResult.Idle
    _cloudinaryTestResult.value = InstagramConnectionTestResult.Idle
    _facebookTestResult.value = InstagramConnectionTestResult.Idle
    _statusBanner.value = reason
    _destination.value = AppDestination.Options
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
    _destination.value =
      AppDestination.Performance(PerformanceStage.SelectCardType(activePerformanceCardType))
  }

  fun selectPerformanceCardType(cardType: PerformanceCardType) {
    activePerformanceCardType = cardType
    val perf = _destination.value as? AppDestination.Performance ?: return
    if (perf.stage is PerformanceStage.SelectCardType) {
      _destination.value = AppDestination.Performance(PerformanceStage.SelectCardType(cardType))
    }
  }

  fun startCameraWithCardType(cardType: PerformanceCardType) {
    activePerformanceCardType = cardType
    _pinDigits.value = ""
    _showWrongPinText.value = false
    _statusBanner.value = null
    _instagramPublishState.value = InstagramPublishState.Idle
    _facebookPublishState.value = FacebookPublishState.Idle
    isProcessingReveal = false
    _destination.value = AppDestination.Performance(PerformanceStage.Camera(cardType))
  }

  fun returnToCardSelection() {
    _pinDigits.value = ""
    _showWrongPinText.value = false
    _statusBanner.value = null
    isProcessingReveal = false
    _destination.value =
      AppDestination.Performance(PerformanceStage.SelectCardType(activePerformanceCardType))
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

  private var lastArmedAdjustState: PerformanceStage.ManualCornerAdjust? = null

  fun navigateHome() {
    _pinDigits.value = ""
    _showWrongPinText.value = false
    _statusBanner.value = null
    lastArmedAdjustState = null
    isProcessingReveal = false
    _destination.value = AppDestination.Home
  }

  fun onPhotoCaptured(payload: CapturedCameraPayload) {
    val lockedType = payload.cardType
    activePerformanceCardType = lockedType
    _destination.value =
      AppDestination.Performance(
        PerformanceStage.Detecting(ProcessingProgressStage.DETECTING, cardType = lockedType),
      )
    viewModelScope.launch {
      when (lockedType) {
        PerformanceCardType.WHITE_CARD -> {
          val outcome =
            withContext(Dispatchers.Default) {
              BlankCardProcessor.locateAndVerifyDetailed(
                source = payload.workingBitmap,
                guideQuad = payload.guideQuad,
                previewQuad = payload.previewQuad,
                mode = detectionMode.value,
              )
            }
          val verified = outcome.target
          if (verified == null) {
            val fallbackQuad =
              (outcome.fallbackQuad ?: payload.previewQuad ?: payload.guideQuad)
                .takeIf { it.isValidConvexQuad() }
                ?: payload.guideQuad
            val reason =
              when {
                outcome.lowEdgeConfidence ->
                  getApplication<Application>().getString(R.string.detection_failed_low_edge_confidence)
                !outcome.failureReason.isNullOrBlank() -> outcome.failureReason
                else -> getApplication<Application>().getString(R.string.manual_corners_default_reason)
              }
            val adjustStage =
              PerformanceStage.ManualCornerAdjust(
                captureBitmap = payload.workingBitmap,
                initialQuad = fallbackQuad,
                cardType = lockedType,
                originalWidth = payload.originalWidth,
                originalHeight = payload.originalHeight,
                decodeMs = payload.decodeMs,
                reason = reason,
              )
            lastArmedAdjustState = adjustStage
            _destination.value = AppDestination.Performance(adjustStage)
          } else {
            lastArmedAdjustState =
              PerformanceStage.ManualCornerAdjust(
                captureBitmap = payload.workingBitmap,
                initialQuad = verified.quad,
                cardType = lockedType,
                originalWidth = payload.originalWidth,
                originalHeight = payload.originalHeight,
                decodeMs = payload.decodeMs,
                reason = getApplication<Application>().getString(R.string.manual_corners_default_reason),
              )
            repository.savePendingCapture(payload.workingBitmap)
            _destination.value =
              AppDestination.Performance(
                PerformanceStage.Armed(
                  captureBitmap = payload.workingBitmap,
                  target = VerifiedCardTarget.WhiteCard(verified),
                  cardType = lockedType,
                  originalWidth = payload.originalWidth,
                  originalHeight = payload.originalHeight,
                  decodeMs = payload.decodeMs,
                ),
              )
          }
        }

        PerformanceCardType.JOKER_CARD -> {
          val outcome =
            withContext(Dispatchers.Default) {
              JokerCardProcessor.locateAndVerify(
                context = getApplication(),
                source = payload.workingBitmap,
                previewQuad = payload.previewQuad,
              )
            }
          val verified = outcome.target
          if (verified == null) {
            val fallbackQuad =
              (outcome.fallbackQuad ?: payload.previewQuad ?: payload.guideQuad)
                .takeIf { it.isValidConvexQuad() }
                ?: payload.guideQuad
            val reason =
              listOfNotNull(outcome.failureReason, outcome.failureTip)
                .filter { it.isNotBlank() }
                .joinToString(" ")
                .ifBlank { getApplication<Application>().getString(R.string.manual_corners_default_reason) }
            val adjustStage =
              PerformanceStage.ManualCornerAdjust(
                captureBitmap = payload.workingBitmap,
                initialQuad = fallbackQuad,
                cardType = lockedType,
                originalWidth = payload.originalWidth,
                originalHeight = payload.originalHeight,
                decodeMs = payload.decodeMs,
                reason = reason,
              )
            lastArmedAdjustState = adjustStage
            _destination.value = AppDestination.Performance(adjustStage)
          } else {
            lastArmedAdjustState =
              PerformanceStage.ManualCornerAdjust(
                captureBitmap = payload.workingBitmap,
                initialQuad = verified.quad,
                cardType = lockedType,
                originalWidth = payload.originalWidth,
                originalHeight = payload.originalHeight,
                decodeMs = payload.decodeMs,
                reason = getApplication<Application>().getString(R.string.manual_corners_default_reason),
              )
            repository.savePendingCapture(payload.workingBitmap)
            _destination.value =
              AppDestination.Performance(
                PerformanceStage.Armed(
                  captureBitmap = payload.workingBitmap,
                  target = VerifiedCardTarget.JokerCard(verified),
                  cardType = lockedType,
                  originalWidth = payload.originalWidth,
                  originalHeight = payload.originalHeight,
                  decodeMs = payload.decodeMs,
                ),
              )
          }
        }
      }
    }
  }

  fun confirmManualCorners(adjustedQuad: DetectedCardQuad) {
    val perf = _destination.value as? AppDestination.Performance ?: return
    val adjust = perf.stage as? PerformanceStage.ManualCornerAdjust ?: return
    val imgW = adjust.captureBitmap.width.coerceAtLeast(1).toFloat()
    val imgH = adjust.captureBitmap.height.coerceAtLeast(1).toFloat()
    val orderedPx =
      DetectedCardQuad.orderPortraitQuad(
        listOf(
          PointF2D(adjustedQuad.topLeft.x * imgW, adjustedQuad.topLeft.y * imgH),
          PointF2D(adjustedQuad.topRight.x * imgW, adjustedQuad.topRight.y * imgH),
          PointF2D(adjustedQuad.bottomRight.x * imgW, adjustedQuad.bottomRight.y * imgH),
          PointF2D(adjustedQuad.bottomLeft.x * imgW, adjustedQuad.bottomLeft.y * imgH),
        ),
      )
    val clamped =
      DetectedCardQuad(
        topLeft = PointF2D((orderedPx.topLeft.x / imgW).coerceIn(0.01f, 0.99f), (orderedPx.topLeft.y / imgH).coerceIn(0.01f, 0.99f)),
        topRight = PointF2D((orderedPx.topRight.x / imgW).coerceIn(0.01f, 0.99f), (orderedPx.topRight.y / imgH).coerceIn(0.01f, 0.99f)),
        bottomRight = PointF2D((orderedPx.bottomRight.x / imgW).coerceIn(0.01f, 0.99f), (orderedPx.bottomRight.y / imgH).coerceIn(0.01f, 0.99f)),
        bottomLeft = PointF2D((orderedPx.bottomLeft.x / imgW).coerceIn(0.01f, 0.99f), (orderedPx.bottomLeft.y / imgH).coerceIn(0.01f, 0.99f)),
      )
    lastArmedAdjustState = adjust.copy(initialQuad = clamped)
    viewModelScope.launch {
      repository.savePendingCapture(adjust.captureBitmap)
      val verifiedTarget: VerifiedCardTarget =
        when (adjust.cardType) {
          PerformanceCardType.WHITE_CARD ->
            VerifiedCardTarget.WhiteCard(
              BlankCardProcessor.VerifiedBlankCardTarget(
                quad = clamped,
                refinedFromContour = true,
                detectMs = 1L,
                edgeConfidence = 1.0f,
                previewSeedQuad = clamped,
                realRefQuad = clamped,
                maskProvenance = "manual_4_corners",
                reconstructedFromPartialEdges = true,
              ),
            )
          PerformanceCardType.JOKER_CARD ->
            VerifiedCardTarget.JokerCard(
              JokerCardProcessor.VerifiedJokerTarget(
                quad = clamped,
                homographyRefToImg = DoubleArray(9),
                inlierCount = MagicPipelineConstants.JOKER_MIN_INLIERS,
                refinedEdgesCount = 4,
                detectMs = 1L,
                previewSeedQuad = clamped,
                realRefQuad = clamped,
              ),
            )
        }
      _destination.value =
        AppDestination.Performance(
          PerformanceStage.Armed(
            captureBitmap = adjust.captureBitmap,
            target = verifiedTarget,
            cardType = adjust.cardType,
            originalWidth = adjust.originalWidth,
            originalHeight = adjust.originalHeight,
            decodeMs = adjust.decodeMs,
          ),
        )
    }
  }

  fun openManualAdjustFromFailure() {
    val saved = lastArmedAdjustState ?: return
    if (saved.captureBitmap.isRecycled) return
    _pinDigits.value = ""
    _showWrongPinText.value = false
    _statusBanner.value = null
    isProcessingReveal = false
    _destination.value = AppDestination.Performance(saved)
  }

  fun retakePhoto() {
    val currentStage = (_destination.value as? AppDestination.Performance)?.stage
    val lockedType =
      when (currentStage) {
        is PerformanceStage.Camera -> currentStage.cardType
        is PerformanceStage.Detecting -> currentStage.cardType
        is PerformanceStage.ManualCornerAdjust -> currentStage.cardType
        is PerformanceStage.DetectionFailed -> currentStage.cardType
        is PerformanceStage.Armed -> currentStage.cardType
        is PerformanceStage.Blackout -> currentStage.cardType
        is PerformanceStage.FakeLockScreen -> currentStage.cardType
        is PerformanceStage.ProcessingReveal -> currentStage.cardType
        is PerformanceStage.Unlocking -> currentStage.cardType
        is PerformanceStage.AfterUnlockBackground -> currentStage.cardType
        is PerformanceStage.Result -> currentStage.cardType
        is PerformanceStage.SelectCardType,
        null -> activePerformanceCardType
      }
    activePerformanceCardType = lockedType
    lastArmedAdjustState = null
    _pinDigits.value = ""
    _showWrongPinText.value = false
    _statusBanner.value = null
    _instagramPublishState.value = InstagramPublishState.Idle
    _facebookPublishState.value = FacebookPublishState.Idle
    isProcessingReveal = false
    _destination.value = AppDestination.Performance(PerformanceStage.Camera(lockedType))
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
              cardType = stage.cardType,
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
          cardType = blackout.cardType,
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
          val lockedType = lockStage.cardType
          _destination.value =
            AppDestination.Performance(
              PerformanceStage.ProcessingReveal(ProcessingProgressStage.REPLACING, lockedType),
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
                    AppDestination.Performance(PerformanceStage.ProcessingReveal(stage, lockedType))
                }
              },
              minimumScore = realismMinScore.value,
            )

          if (realismCueEnabled.value) {
            commitResult.realismReport?.let { rep ->
              HapticCueHelper.playRealismCue(getApplication(), rep.verdict)
            }
          }

          val finalPhoto = commitResult.photo
          if (finalPhoto == null || !commitResult.passedReview) {
            _pinDigits.value = ""
            val failMsg =
              commitResult.failureReason?.takeIf { it.isNotBlank() }
                ?: getApplication<Application>().getString(R.string.generation_review_failed)
            val canAdjust = lastArmedAdjustState?.let { !it.captureBitmap.isRecycled } == true
            _destination.value =
              AppDestination.Performance(
                PerformanceStage.DetectionFailed(
                  message = failMsg,
                  cardType = lockedType,
                  canAdjustCorners = canAdjust,
                ),
              )
            isProcessingReveal = false
            return@launch
          }
          lastArmedAdjustState = null

          if (commitResult.savedToGallery) {
            if (autoSaveToGallery.value) {
              launchAutoSaveToGallery(finalPhoto)
            }
            if (onlineModeEnabled.value || postToFacebookPage.value) {
              enqueueSocialPublish(
                photo = finalPhoto,
                publishInstagram = onlineModeEnabled.value,
                publishFacebook = postToFacebookPage.value,
              )
            }
          }

          _destination.value =
            AppDestination.Performance(
              PerformanceStage.Unlocking(
                photo = finalPhoto,
                timings = commitResult.timings,
                cardType = lockedType,
                realismReport = commitResult.realismReport,
                savedByGate = commitResult.savedToGallery,
              ),
            )
          delay(270)
          _pinDigits.value = ""
          _destination.value =
            AppDestination.Performance(
              PerformanceStage.AfterUnlockBackground(
                photo = finalPhoto,
                timings = commitResult.timings,
                cardType = lockedType,
                realismReport = commitResult.realismReport,
                savedByGate = commitResult.savedToGallery,
              ),
            )
          isProcessingReveal = false
        }
      }
    }
  }

  fun onAfterUnlockBackgroundTapped() {
    val perf = _destination.value as? AppDestination.Performance ?: return
    val afterStage = perf.stage as? PerformanceStage.AfterUnlockBackground ?: return
    _destination.value =
      AppDestination.Performance(
        PerformanceStage.Result(
          photo = afterStage.photo,
          timings = afterStage.timings,
          cardType = afterStage.cardType,
          realismReport = afterStage.realismReport,
          savedByGate = afterStage.savedByGate,
        ),
      )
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
        settings.isFacebookExpired() -> {
          _facebookPublishState.value =
            FacebookPublishState.Failed(
              message = InstagramGraphApiClient.FACEBOOK_TOKEN_EXPIRED_USER_MESSAGE,
              authExpired = true,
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
      val (count, path) = repository.inspectDebugPipelineFiles()
      _statusBanner.value =
        if (count > 0) "$count debug files stored in app private folder ($path)"
        else "No debug pipeline images available"
    }
  }

  fun shareDebugPack(onShareUri: (Uri) -> Unit) {
    viewModelScope.launch {
      val uri = repository.buildDebugPackShareUri()
      if (uri != null) {
        onShareUri(uri)
      } else {
        _statusBanner.value = getApplication<Application>().getString(R.string.debug_pack_empty)
      }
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
