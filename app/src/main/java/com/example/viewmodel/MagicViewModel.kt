package com.example.viewmodel

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.BuildConfig
import com.example.R
import com.example.data.MagicRepository
import com.example.magic.AceOfDiamondsProcessor
import com.example.magic.CardAssetValidator
import com.example.model.DetectedCardQuad
import com.example.model.GalleryPhoto
import com.example.model.PasscodeParser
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

  data object Detecting : PerformanceStage

  data class DetectionFailed(val message: String) : PerformanceStage

  data class Armed(
    val captureBitmap: Bitmap,
    val target: AceOfDiamondsProcessor.VerifiedAceTarget,
  ) : PerformanceStage

  data class Blackout(val target: AceOfDiamondsProcessor.VerifiedAceTarget) : PerformanceStage

  data class FakeLockScreen(val target: AceOfDiamondsProcessor.VerifiedAceTarget) : PerformanceStage

  data object ProcessingReveal : PerformanceStage

  data class Unlocking(val photo: GalleryPhoto?) : PerformanceStage

  data class Result(val photo: GalleryPhoto) : PerformanceStage
}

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

  private val _pinDigits = MutableStateFlow("")
  val pinDigits: StateFlow<String> = _pinDigits.asStateFlow()

  private val _wrongPinShakeTrigger = MutableStateFlow(0)
  val wrongPinShakeTrigger: StateFlow<Int> = _wrongPinShakeTrigger.asStateFlow()

  private val _showWrongPinText = MutableStateFlow(false)
  val showWrongPinText: StateFlow<Boolean> = _showWrongPinText.asStateFlow()

  private val _statusBanner = MutableStateFlow<String?>(null)
  val statusBanner: StateFlow<String?> = _statusBanner.asStateFlow()

  private val _assetValidationSummary =
    MutableStateFlow<CardAssetValidator.DeckValidationSummary?>(null)
  val assetValidationSummary: StateFlow<CardAssetValidator.DeckValidationSummary?> =
    _assetValidationSummary.asStateFlow()

  private var isProcessingReveal = false
  private var didStartupAssetValidation = false

  val shouldInterceptVolumeDown: Boolean
    get() {
      val perf = _destination.value as? AppDestination.Performance ?: return false
      return perf.stage is PerformanceStage.Armed ||
        perf.stage is PerformanceStage.Blackout ||
        perf.stage is PerformanceStage.FakeLockScreen
    }

  fun markInitialPermissionsRequested() {
    viewModelScope.launch { repository.markInitialPermissionsRequested() }
  }

  fun openPerformance() {
    _pinDigits.value = ""
    _showWrongPinText.value = false
    _statusBanner.value = null
    isProcessingReveal = false
    _destination.value = AppDestination.Performance(PerformanceStage.Camera)
  }

  fun validateCardAssetsOnStartup() {
    if (!BuildConfig.DEBUG || didStartupAssetValidation) return
    didStartupAssetValidation = true
    viewModelScope.launch(Dispatchers.IO) {
      val summary = CardAssetValidator.validateAllInDebug(getApplication())
      _assetValidationSummary.value = summary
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

  fun onPhotoCaptured(bitmap: Bitmap, guideQuad: DetectedCardQuad) {
    _destination.value = AppDestination.Performance(PerformanceStage.Detecting)
    viewModelScope.launch {
      val verified =
        withContext(Dispatchers.Default) {
          AceOfDiamondsProcessor.locateAndVerify(bitmap, guideQuad)
        }
      if (verified == null) {
        bitmap.recycle()
        val msg = getApplication<Application>().getString(R.string.detection_failed_body)
        _destination.value = AppDestination.Performance(PerformanceStage.DetectionFailed(msg))
      } else {
        repository.savePendingCapture(bitmap)
        _destination.value = AppDestination.Performance(PerformanceStage.Armed(bitmap, verified))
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
        _destination.value = AppDestination.Performance(PerformanceStage.Blackout(stage.target))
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
      AppDestination.Performance(PerformanceStage.FakeLockScreen(blackout.target))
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
        // Invalid code: behaves identically to a normal wrong PIN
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
        // Valid card code: composite card & unlock to Result screen
        viewModelScope.launch {
          isProcessingReveal = true
          delay(90)
          _destination.value = AppDestination.Performance(PerformanceStage.ProcessingReveal)
          val createdPhoto = repository.commitPerformanceReveal(lockStage.target, parsedCard)
          _destination.value = AppDestination.Performance(PerformanceStage.Unlocking(createdPhoto))
          delay(290)
          _pinDigits.value = ""
          _destination.value =
            if (createdPhoto != null) {
              AppDestination.Performance(PerformanceStage.Result(createdPhoto))
            } else {
              AppDestination.Gallery(fromPerformance = true, selectedPhotoId = null)
            }
          isProcessingReveal = false
        }
      }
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
      val saved = repository.savePhotoToDevicePictures(photo.filePath)
      if (saved) {
        _statusBanner.value = "Saved to Pictures/Arcana"
      }
      val uri = runCatching { repository.getShareableUri(photo.filePath) }.getOrNull()
      if (uri != null) {
        onShareReady(uri)
      } else if (!saved) {
        _statusBanner.value = "Could not share photo"
      }
    }
  }

  fun exportDebugPipelineImages() {
    viewModelScope.launch {
      val count = repository.saveDebugImagesToDevicePictures()
      _statusBanner.value =
        if (count > 0) "Saved $count debug images to Pictures/ArcanaDebug"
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
