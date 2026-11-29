package com.example.viewmodel

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.MagicRepository
import com.example.model.CardTransform
import com.example.model.GalleryPhoto
import com.example.model.PasscodeParser
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

sealed interface AppDestination {
  data object Home : AppDestination

  data class Performance(val stage: PerformanceStage) : AppDestination

  data object Options : AppDestination

  data class Gallery(
    val fromPerformance: Boolean = false,
    val selectedPhotoId: String? = null,
  ) : AppDestination
}

sealed interface PerformanceStage {
  data object Camera : PerformanceStage

  data class FrameAdjust(
    val captureBitmap: Bitmap,
    val initialTransform: CardTransform = CardTransform(),
  ) : PerformanceStage

  data class Armed(
    val captureBitmap: Bitmap,
    val transform: CardTransform,
  ) : PerformanceStage

  data class Blackout(val transform: CardTransform) : PerformanceStage

  data class FakeLockScreen(val transform: CardTransform) : PerformanceStage

  data object Unlocking : PerformanceStage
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

  private var isProcessingReveal = false

  val isInPerformanceMode: Boolean
    get() =
      _destination.value is AppDestination.Performance ||
        (_destination.value as? AppDestination.Gallery)?.fromPerformance == true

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
    isProcessingReveal = false
    _destination.value = AppDestination.Performance(PerformanceStage.Camera)
  }

  fun openOptions() {
    _destination.value = AppDestination.Options
  }

  fun openGalleryFromOptions(selectedPhotoId: String? = null) {
    _destination.value =
      AppDestination.Gallery(fromPerformance = false, selectedPhotoId = selectedPhotoId)
  }

  fun selectGalleryPhoto(photoId: String?) {
    val current = _destination.value as? AppDestination.Gallery ?: return
    _destination.value = current.copy(selectedPhotoId = photoId)
  }

  fun navigateHome() {
    recycleActiveBitmapsIfAny()
    _pinDigits.value = ""
    _showWrongPinText.value = false
    isProcessingReveal = false
    _destination.value = AppDestination.Home
  }

  fun onPhotoCaptured(bitmap: Bitmap, initialTransform: CardTransform = CardTransform()) {
    _destination.value =
      AppDestination.Performance(PerformanceStage.FrameAdjust(bitmap, initialTransform))
  }

  fun retakePhoto() {
    recycleActiveBitmapsIfAny()
    _destination.value = AppDestination.Performance(PerformanceStage.Camera)
  }

  fun confirmCardFrame(captureBitmap: Bitmap, transform: CardTransform) {
    viewModelScope.launch {
      repository.savePendingCapture(captureBitmap)
      _destination.value =
        AppDestination.Performance(PerformanceStage.Armed(captureBitmap, transform))
    }
  }

  fun onVolumeDownPressed(): Boolean {
    val perf = _destination.value as? AppDestination.Performance ?: return false
    return when (val stage = perf.stage) {
      is PerformanceStage.Armed -> {
        _pinDigits.value = ""
        _showWrongPinText.value = false
        _destination.value = AppDestination.Performance(PerformanceStage.Blackout(stage.transform))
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
      AppDestination.Performance(PerformanceStage.FakeLockScreen(blackout.transform))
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
        // Valid card code: composite card & unlock to gallery
        viewModelScope.launch {
          isProcessingReveal = true
          delay(90) // Brief beat so 4th PIN dot fills visibly
          val createdPhoto = repository.commitPerformanceReveal(lockStage.transform, parsedCard)
          _destination.value = AppDestination.Performance(PerformanceStage.Unlocking)
          delay(290)
          lockStage.transform.let { /* capture cleanup */ }
          _pinDigits.value = ""
          _destination.value =
            AppDestination.Gallery(
              fromPerformance = true,
              selectedPhotoId = null,
            )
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

  fun deleteGalleryPhoto(photoId: String) {
    viewModelScope.launch {
      repository.deleteGalleryPhoto(photoId)
      _statusBanner.value = "Photo removed from app gallery"
    }
  }

  fun clearStatusBanner() {
    _statusBanner.value = null
  }

  private fun recycleActiveBitmapsIfAny() {
    // Bitmaps held in Compose state are reclaimed by GC after state transitions settle.
  }
}
