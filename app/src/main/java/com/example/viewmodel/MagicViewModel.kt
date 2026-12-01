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
import com.example.magic.BlankCardProcessor
import com.example.magic.CardAssetLoader
import com.example.magic.CardAssetValidator
import com.example.magic.PipelineVerifier
import com.example.model.GalleryPhoto
import com.example.model.PasscodeParser
import com.example.model.PipelineTimings
import com.example.model.PlayingCard
import com.example.model.ProcessingProgressStage
import com.example.ui.screens.CapturedCameraPayload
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

  private val _destination = MutableStateFlow<AppDestination>(AppDestination.Home)
  val destination: StateFlow<AppDestination> = _destination.asStateFlow()

  val galleryPhotos: StateFlow<List<GalleryPhoto>> = repository.galleryPhotos

  val lockBackgroundPath: StateFlow<String?> =
    repository.lockBackgroundPath.stateIn(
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

  private val _pendingInstagramSharePhoto = MutableStateFlow<GalleryPhoto?>(null)
  val pendingInstagramSharePhoto: StateFlow<GalleryPhoto?> =
    _pendingInstagramSharePhoto.asStateFlow()

  private val _assetValidationSummary =
    MutableStateFlow<CardAssetValidator.DeckValidationSummary?>(null)
  val assetValidationSummary: StateFlow<CardAssetValidator.DeckValidationSummary?> =
    _assetValidationSummary.asStateFlow()

  private val _all52TestState = MutableStateFlow(All52ProgressState())
  val all52TestState: StateFlow<All52ProgressState> = _all52TestState.asStateFlow()

  private var isProcessingReveal = false
  private var didStartupPreload = false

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
    CardAssetLoader.preloadAllInBackground(getApplication())
    if (BuildConfig.DEBUG) {
      viewModelScope.launch(Dispatchers.IO) {
        _assetValidationSummary.value = CardAssetValidator.validateAllInDebug(getApplication())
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

  fun openPerformance() {
    _pinDigits.value = ""
    _showWrongPinText.value = false
    _statusBanner.value = null
    isProcessingReveal = false
    _destination.value = AppDestination.Performance(PerformanceStage.Camera)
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
    _destination.value =
      AppDestination.Performance(PerformanceStage.Detecting(ProcessingProgressStage.DETECTING))
    viewModelScope.launch {
      val outcome =
        withContext(Dispatchers.Default) {
          BlankCardProcessor.locateAndVerifyDetailed(
            source = payload.workingBitmap,
            guideQuad = payload.guideQuad,
            previewQuad = payload.previewQuad,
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
    isProcessingReveal = false
    _destination.value = AppDestination.Performance(PerformanceStage.Camera)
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
        // Immediately pre-decode the chosen card on background thread as soon as selected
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

          // Auto-save ONLY the final processed photo in background without delaying ResultScreen or timings
          val finalPhoto = commitResult.photo
          if (finalPhoto != null && autoSaveToGallery.value) {
            launchAutoSaveToGallery(finalPhoto)
          }

          _destination.value =
            AppDestination.Performance(
              PerformanceStage.Unlocking(commitResult.photo, commitResult.timings),
            )
          delay(270)
          _pinDigits.value = ""
          _destination.value =
            if (commitResult.photo != null) {
              AppDestination.Performance(
                PerformanceStage.Result(commitResult.photo, commitResult.timings),
              )
            } else {
              AppDestination.Gallery(fromPerformance = true, selectedPhotoId = null)
            }
          if (finalPhoto != null && onlineModeEnabled.value) {
            _pendingInstagramSharePhoto.value = finalPhoto
          }
          isProcessingReveal = false
        }
      }
    }
  }

  fun consumePendingInstagramShare(): GalleryPhoto? {
    val photo = _pendingInstagramSharePhoto.value
    _pendingInstagramSharePhoto.value = null
    return photo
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
        if (ok) "Lock screen background updated" else "Could not load selected image"
    }
  }

  fun resetLockBackground() {
    viewModelScope.launch {
      repository.resetLockBackground()
      _statusBanner.value = "Restored default lock screen wallpaper"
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
