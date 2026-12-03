package com.example.data

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.graphics.scale
import androidx.datastore.core.DataStore
import androidx.exifinterface.media.ExifInterface
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.R
import com.example.magic.BlankCardProcessor
import com.example.magic.MagicPipelineConstants
import com.example.magic.PipelineVerifier
import com.example.model.DetectedCardQuad
import com.example.model.GalleryPhoto
import com.example.model.PipelineTimings
import com.example.model.PlayingCard
import com.example.model.ProcessingProgressStage
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "arcana_prefs")

enum class InstagramShareTarget {
  FEED,
  STORY,
}

class MagicRepository(private val context: Context) {

  data class PerformanceCommitResult(
    val photo: GalleryPhoto?,
    val timings: PipelineTimings?,
  )

  data class GallerySaveOutcome(
    val success: Boolean,
    val alreadySaved: Boolean = false,
    val requiresStoragePermission: Boolean = false,
    val savedDisplayName: String? = null,
    val savedUri: Uri? = null,
    val errorMessage: String? = null,
  )

  sealed interface GalleryDecodeResult {
    data class Success(
      val bitmap: Bitmap,
      val originalWidth: Int,
      val originalHeight: Int,
      val decodeMs: Long,
    ) : GalleryDecodeResult

    data class Failure(
      val stage: String,
      val userMessage: String,
    ) : GalleryDecodeResult
  }

  private val galleryDir: File = File(context.filesDir, "gallery").apply { mkdirs() }
  private val lockBgFile: File = File(context.filesDir, "lock_background.jpg")
  private val afterUnlockBgFile: File = File(context.filesDir, "after_unlock_background.jpg")
  private val pendingCaptureFile: File = File(context.filesDir, "pending_capture.jpg")
  // Debug pipeline PNGs & reports stay strictly in app-private storage (NEVER public MediaStore gallery)
  private val debugPipelineDir: File = File(context.filesDir, "debug_pipeline").apply { mkdirs() }
  private val reportsDir: File = File(context.filesDir, "reports").apply { mkdirs() }
  private val savedGalleryRecords = ConcurrentHashMap<String, Uri>()

  private val _galleryPhotos = MutableStateFlow<List<GalleryPhoto>>(emptyList())
  val galleryPhotos: StateFlow<List<GalleryPhoto>> = _galleryPhotos.asStateFlow()

  val lockBackgroundPath: Flow<String?> =
    context.dataStore.data.map { prefs ->
      val path = prefs[KEY_LOCK_BG_PATH]
      if (isValidImageFile(path)) path else null
    }

  val afterUnlockBackgroundPath: Flow<String?> =
    context.dataStore.data.map { prefs ->
      val path = prefs[KEY_AFTER_UNLOCK_BG_PATH]
      if (isValidImageFile(path)) path else null
    }

  val lastPerformancePhotoId: Flow<String?> =
    context.dataStore.data.map { prefs -> prefs[KEY_LAST_PERF_ID] }

  val hasRequestedInitialPermissions: Flow<Boolean> =
    context.dataStore.data.map { prefs -> prefs[KEY_INITIAL_PERMS_REQUESTED] ?: false }

  val autoCaptureEnabled: Flow<Boolean> =
    context.dataStore.data.map { prefs -> prefs[KEY_AUTO_CAPTURE_ENABLED] ?: false }

  val autoSaveToGallery: Flow<Boolean> =
    context.dataStore.data.map { prefs -> prefs[KEY_AUTO_SAVE_TO_GALLERY] ?: true }

  val onlineModeEnabled: Flow<Boolean> =
    context.dataStore.data.map { prefs -> prefs[KEY_ONLINE_MODE_ENABLED] ?: false }

  val postToFacebookPage: Flow<Boolean> =
    context.dataStore.data.map { prefs -> prefs[KEY_POST_TO_FACEBOOK_PAGE] ?: false }

  val instagramShareTarget: Flow<InstagramShareTarget> =
    context.dataStore.data.map { prefs ->
      when (prefs[KEY_INSTAGRAM_TARGET]) {
        InstagramShareTarget.STORY.name -> InstagramShareTarget.STORY
        else -> InstagramShareTarget.FEED
      }
    }

  val instagramProfileLink: Flow<String> =
    context.dataStore.data.map { prefs -> prefs[KEY_INSTAGRAM_PROFILE_LINK] ?: "" }

  val showHomeGuideIcon: Flow<Boolean> =
    context.dataStore.data.map { prefs -> prefs[KEY_SHOW_HOME_GUIDE_ICON] ?: true }

  val protectGuideWithPasscode: Flow<Boolean> =
    context.dataStore.data.map { prefs -> prefs[KEY_PROTECT_GUIDE_PASSCODE] ?: false }

  val guideDontShowAgain: Flow<Boolean> =
    context.dataStore.data.map { prefs -> prefs[KEY_GUIDE_DONT_SHOW_AGAIN] ?: false }

  val guideLanguageCode: Flow<String?> =
    context.dataStore.data.map { prefs -> prefs[KEY_GUIDE_LANGUAGE] }

  init {
    refreshGallerySync()
  }

  private fun isValidImageFile(path: String?): Boolean {
    if (path.isNullOrBlank()) return false
    val file = File(path)
    return file.exists() && file.isFile && file.length() > 0L
  }

  suspend fun markInitialPermissionsRequested() {
    context.dataStore.edit { prefs -> prefs[KEY_INITIAL_PERMS_REQUESTED] = true }
  }

  suspend fun setAutoCaptureEnabled(enabled: Boolean) {
    context.dataStore.edit { prefs -> prefs[KEY_AUTO_CAPTURE_ENABLED] = enabled }
  }

  suspend fun setAutoSaveToGallery(enabled: Boolean) {
    context.dataStore.edit { prefs -> prefs[KEY_AUTO_SAVE_TO_GALLERY] = enabled }
  }

  suspend fun setOnlineModeEnabled(enabled: Boolean) {
    context.dataStore.edit { prefs -> prefs[KEY_ONLINE_MODE_ENABLED] = enabled }
  }

  suspend fun setPostToFacebookPage(enabled: Boolean) {
    context.dataStore.edit { prefs -> prefs[KEY_POST_TO_FACEBOOK_PAGE] = enabled }
  }

  suspend fun setInstagramShareTarget(target: InstagramShareTarget) {
    context.dataStore.edit { prefs -> prefs[KEY_INSTAGRAM_TARGET] = target.name }
  }

  suspend fun setInstagramProfileLink(rawLink: String) {
    val cleaned = rawLink.trim()
    context.dataStore.edit { prefs -> prefs[KEY_INSTAGRAM_PROFILE_LINK] = cleaned }
  }

  suspend fun setShowHomeGuideIcon(show: Boolean) {
    context.dataStore.edit { prefs -> prefs[KEY_SHOW_HOME_GUIDE_ICON] = show }
  }

  suspend fun setProtectGuideWithPasscode(protect: Boolean) {
    context.dataStore.edit { prefs -> prefs[KEY_PROTECT_GUIDE_PASSCODE] = protect }
  }

  suspend fun setGuideDontShowAgain(dontShow: Boolean) {
    context.dataStore.edit { prefs -> prefs[KEY_GUIDE_DONT_SHOW_AGAIN] = dontShow }
  }

  suspend fun setGuideLanguageCode(code: String) {
    val normalized = if (code.equals("ar", ignoreCase = true)) "ar" else "en"
    context.dataStore.edit { prefs -> prefs[KEY_GUIDE_LANGUAGE] = normalized }
  }

  suspend fun refreshGallery() = withContext(Dispatchers.IO) { refreshGallerySync() }

  private fun refreshGallerySync() {
    val files = galleryDir.listFiles()?.filter { it.isFile && it.length() > 0L && it.extension.lowercase() in IMAGE_EXTS }
      ?: emptyList()

    val parsed =
      files.map { file ->
        val name = file.nameWithoutExtension
        val isPerf = name.startsWith("perf_")
        val ts = parseTimestampFromFileName(name) ?: file.lastModified()
        GalleryPhoto(
          id = file.name,
          filePath = file.absolutePath,
          timestampMillis = ts,
          isPerformancePhoto = isPerf,
        )
      }.sortedByDescending { it.timestampMillis }

    _galleryPhotos.value = parsed
  }

  private fun parseTimestampFromFileName(nameWithoutExt: String): Long? {
    val parts = nameWithoutExt.split("_")
    if (parts.size >= 2) {
      return parts[1].toLongOrNull()
    }
    return null
  }

  suspend fun setLockBackground(uri: Uri): Boolean =
    withContext(Dispatchers.IO) {
      val bitmap = decodeScaledBitmapFromUri(uri, maxDim = 2160) ?: return@withContext false
      try {
        FileOutputStream(lockBgFile).use { out ->
          bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
        }
        context.dataStore.edit { prefs -> prefs[KEY_LOCK_BG_PATH] = lockBgFile.absolutePath }
        true
      } finally {
        bitmap.recycle()
      }
    }

  suspend fun resetLockBackground() =
    withContext(Dispatchers.IO) {
      if (lockBgFile.exists()) {
        lockBgFile.delete()
      }
      context.dataStore.edit { prefs -> prefs.remove(KEY_LOCK_BG_PATH) }
    }

  suspend fun setAfterUnlockBackground(uri: Uri): Boolean =
    withContext(Dispatchers.IO) {
      val bitmap = decodeScaledBitmapFromUri(uri, maxDim = 2160) ?: return@withContext false
      try {
        FileOutputStream(afterUnlockBgFile).use { out ->
          bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
        }
        context.dataStore.edit { prefs ->
          prefs[KEY_AFTER_UNLOCK_BG_PATH] = afterUnlockBgFile.absolutePath
        }
        true
      } finally {
        bitmap.recycle()
      }
    }

  suspend fun resetAfterUnlockBackground() =
    withContext(Dispatchers.IO) {
      if (afterUnlockBgFile.exists()) {
        afterUnlockBgFile.delete()
      }
      context.dataStore.edit { prefs -> prefs.remove(KEY_AFTER_UNLOCK_BG_PATH) }
    }

  suspend fun decodePickedPhotoForPerformance(uri: Uri): GalleryDecodeResult =
    withContext(Dispatchers.IO) {
      val t0 = System.nanoTime()
      val outcome =
        decodeUriToScaledBitmap(
          uri = uri,
          maxDim = MagicPipelineConstants.GALLERY_WORKING_PHOTO_MAX_DIM,
        )
      val bmp = outcome.bitmap
      if (bmp == null) {
        val stage = outcome.stage.ifBlank { "GALLERY_DECODE_FORMAT" }
        Log.w(TAG, "Gallery photo decode failed at stage=$stage")
        return@withContext GalleryDecodeResult.Failure(
          stage = stage,
          userMessage = context.getString(R.string.gallery_error_bad_format),
        )
      }
      val dt = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
      GalleryDecodeResult.Success(
        bitmap = bmp,
        originalWidth = max(outcome.origWidth, bmp.width),
        originalHeight = max(outcome.origHeight, bmp.height),
        decodeMs = dt,
      )
    }

  suspend fun addOlderGalleryPhotos(uris: List<Uri>): Int =
    withContext(Dispatchers.IO) {
      if (uris.isEmpty()) return@withContext 0
      val currentOldest =
        _galleryPhotos.value.minOfOrNull { it.timestampMillis } ?: System.currentTimeMillis()
      val baseTs = minOf(currentOldest, System.currentTimeMillis()) - ONE_DAY_MS

      var added = 0
      uris.forEachIndexed { index, uri ->
        val bitmap = decodeScaledBitmapFromUri(uri, maxDim = 2048) ?: return@forEachIndexed
        try {
          val ts = baseTs - (index * ONE_DAY_MS * 2L)
          val shortId = UUID.randomUUID().toString().take(6)
          val outFile = File(galleryDir, "older_${ts}_$shortId.jpg")
          FileOutputStream(outFile).use { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out)
          }
          outFile.setLastModified(ts)
          added++
        } finally {
          bitmap.recycle()
        }
      }
      refreshGallerySync()
      added
    }

  suspend fun savePendingCapture(bitmap: Bitmap) =
    withContext(Dispatchers.IO) {
      FileOutputStream(pendingCaptureFile).use { out ->
        bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out)
      }
    }

  suspend fun commitPerformanceReveal(
    target: BlankCardProcessor.VerifiedBlankCardTarget,
    card: PlayingCard,
    origWidth: Int,
    origHeight: Int,
    decodeMs: Long,
    onStageChanged: (ProcessingProgressStage) -> Unit,
  ): PerformanceCommitResult =
    withContext(Dispatchers.Default) {
      val (source, actualDecodeMs) =
        if (pendingCaptureFile.exists()) {
          val t0 = System.nanoTime()
          val bmp = decodeWorkingFileWithInSample(pendingCaptureFile.absolutePath)
          val dt = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
          bmp to max(decodeMs, dt)
        } else {
          null to decodeMs
        }

      if (source == null) {
        return@withContext PerformanceCommitResult(photo = null, timings = null)
      }

      val output =
        try {
          BlankCardProcessor.renderPrintedCard(
            context = context,
            source = source,
            target = target,
            chosenCard = card,
            decodeMs = actualDecodeMs,
            detectMs = target.detectMs,
            onStageChanged = onStageChanged,
            debugOutputDir = debugPipelineDir,
          )
        } finally {
          source.recycle()
        }

      val saveTargetMax = min(max(origWidth, origHeight), MagicPipelineConstants.MAX_SAVE_PHOTO_DIM)
      val workingMax = max(output.resultBitmap.width, output.resultBitmap.height)
      val saveBitmap =
        if (saveTargetMax > workingMax + 120) {
          val scale = saveTargetMax.toFloat() / workingMax.toFloat()
          val sw = (output.resultBitmap.width * scale).roundToInt().coerceAtLeast(1)
          val sh = (output.resultBitmap.height * scale).roundToInt().coerceAtLeast(1)
          try {
            output.resultBitmap.scale(sw, sh).also { scaled ->
              if (scaled !== output.resultBitmap) output.resultBitmap.recycle()
            }
          } catch (_: OutOfMemoryError) {
            output.resultBitmap
          }
        } else {
          output.resultBitmap
        }

      val savedPhoto =
        withContext(Dispatchers.IO) {
          val now = System.currentTimeMillis()
          val shortId = UUID.randomUUID().toString().take(6)
          val outFile = File(galleryDir, "perf_${now}_$shortId.jpg")
          try {
            FileOutputStream(outFile).use { out ->
              saveBitmap.compress(Bitmap.CompressFormat.JPEG, GALLERY_JPEG_QUALITY, out)
            }
          } finally {
            saveBitmap.recycle()
          }
          if (pendingCaptureFile.exists()) {
            pendingCaptureFile.delete()
          }
          context.dataStore.edit { prefs -> prefs[KEY_LAST_PERF_ID] = outFile.name }
          refreshGallerySync()
          _galleryPhotos.value.firstOrNull { it.id == outFile.name }
        }

      PerformanceCommitResult(photo = savedPhoto, timings = output.timings)
    }

  private fun decodeWorkingFileWithInSample(
    path: String,
    targetMaxDim: Int = MagicPipelineConstants.GALLERY_WORKING_PHOTO_MAX_DIM,
  ): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(path, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    var sampleSize = 1
    while (max(bounds.outWidth, bounds.outHeight) / sampleSize >= targetMaxDim * 2) {
      sampleSize *= 2
    }
    repeat(3) {
      val opts =
        BitmapFactory.Options().apply {
          inSampleSize = sampleSize
          inScaled = false
          inPreferredConfig = Bitmap.Config.ARGB_8888
        }
      try {
        return BitmapFactory.decodeFile(path, opts)
      } catch (_: OutOfMemoryError) {
        sampleSize *= 2
      }
    }
    return null
  }

  suspend fun cleanupStaleTempFiles() =
    withContext(Dispatchers.IO) {
      val cutoffMs = System.currentTimeMillis() - 6L * 60L * 60L * 1000L
      val files = context.cacheDir.listFiles() ?: return@withContext
      files.forEach { f ->
        if (f.isFile &&
          (f.name.startsWith("ig_upload_") ||
            f.name.startsWith("cloudinary_ping_") ||
            f.name.startsWith("publish_checkpoint_") ||
            f.name.startsWith("gallery_pick_")) &&
          f.lastModified() < cutoffMs
        ) {
          runCatching { f.delete() }
        }
      }
    }

  /**
   * Saves gallery diagnostic files strictly into app-private `filesDir/debug_pipeline/`
   * when triggered by the hidden long-press debug action.
   */
  suspend fun saveGalleryDebugArtifacts(
    decodedBitmap: Bitmap?,
    attemptedQuad: DetectedCardQuad?,
    failingStage: String,
    debugSummary: String = "",
  ): File =
    withContext(Dispatchers.IO) {
      debugPipelineDir.mkdirs()
      val stageFile = File(debugPipelineDir, MagicPipelineConstants.GALLERY_DEBUG_STAGE_NAME)
      runCatching {
        stageFile.writeText("stage=$failingStage\nsummary=$debugSummary\n")
      }
      if (decodedBitmap != null && !decodedBitmap.isRecycled) {
        val decodedFile = File(debugPipelineDir, MagicPipelineConstants.GALLERY_DEBUG_DECODED_NAME)
        runCatching {
          FileOutputStream(decodedFile).use { out ->
            decodedBitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
          }
        }
        val quadOverlay =
          BlankCardProcessor.renderQuadDebugOverlay(
            source = decodedBitmap,
            quad = attemptedQuad,
            stageLabel = failingStage,
          )
        try {
          val quadFile = File(debugPipelineDir, MagicPipelineConstants.GALLERY_DEBUG_QUAD_NAME)
          runCatching {
            FileOutputStream(quadFile).use { out ->
              quadOverlay.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
          }
        } finally {
          if (quadOverlay !== decodedBitmap) quadOverlay.recycle()
        }
      }
      debugPipelineDir
    }

  /**
   * Returns count and app-private path of generated pipeline debug PNGs/artifacts.
   * Debug images are NEVER exported to public MediaStore gallery.
   */
  suspend fun inspectDebugPipelineFiles(): Pair<Int, String> =
    withContext(Dispatchers.IO) {
      val allNames =
        MagicPipelineConstants.DEBUG_IMAGE_NAMES +
          listOf(
            MagicPipelineConstants.GALLERY_DEBUG_DECODED_NAME,
            MagicPipelineConstants.GALLERY_DEBUG_QUAD_NAME,
          )
      val count = allNames.count { name -> File(debugPipelineDir, name).exists() }
      count to debugPipelineDir.absolutePath
    }

  /**
   * Exports all-52 verification `report.json` strictly inside app-private `filesDir/reports/`
   * (never MediaStore).
   */
  suspend fun exportAll52Report(report: PipelineVerifier.All52VerificationReport): File =
    withContext(Dispatchers.IO) {
      val outFile = File(reportsDir, "report.json")
      PipelineVerifier.exportReportJson(report, outFile)
    }

  /**
   * Saves ONLY the final processed photo into `Pictures/Arcana` as `photo_YYYYMMDD_HHMMSS.jpg`
   * (JPEG quality 95, full resolution, upright orientation).
   *
   * - Android 10+ (API 29+): uses MediaStore + RELATIVE_PATH + IS_PENDING (zero storage permissions).
   * - Android <= 9 (API <= 28): requires WRITE_EXTERNAL_STORAGE and writes to Pictures/Arcana + MediaScanner.
   * - Deduplicates by [photoId] so calling Share after Auto-save never creates duplicate gallery entries.
   */
  suspend fun savePhotoToDevicePictures(
    photoId: String,
    filePath: String,
    timestampMillis: Long = System.currentTimeMillis(),
  ): GallerySaveOutcome =
    withContext(Dispatchers.IO) {
      val existingUri = savedGalleryRecords[photoId]
      if (existingUri != null) {
        return@withContext GallerySaveOutcome(
          success = true,
          alreadySaved = true,
          savedUri = existingUri,
        )
      }

      val sourceFile = File(filePath)
      if (!sourceFile.exists()) {
        return@withContext GallerySaveOutcome(
          success = false,
          errorMessage = "Processed photo file not found",
        )
      }

      val displayName = formatGalleryFileName(timestampMillis)

      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val values =
          ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/Mind-Print")
            put(MediaStore.Images.Media.DATE_TAKEN, timestampMillis)
            put(MediaStore.Images.Media.IS_PENDING, 1)
          }
        val resolver = context.contentResolver
        val uri =
          resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: return@withContext GallerySaveOutcome(
              success = false,
              errorMessage = "Could not create gallery entry",
            )
        return@withContext try {
          resolver.openOutputStream(uri)?.use { out ->
            sourceFile.inputStream().use { input -> input.copyTo(out) }
          } ?: error("Null output stream from MediaStore")
          values.clear()
          values.put(MediaStore.Images.Media.IS_PENDING, 0)
          resolver.update(uri, values, null, null)
          savedGalleryRecords[photoId] = uri
          GallerySaveOutcome(
            success = true,
            alreadySaved = false,
            savedDisplayName = displayName,
            savedUri = uri,
          )
        } catch (e: Exception) {
          runCatching { resolver.delete(uri, null, null) }
          GallerySaveOutcome(
            success = false,
            errorMessage = "Could not save to gallery: ${e.message ?: "write error"}",
          )
        }
      } else {
        val hasPerm =
          ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED
        if (!hasPerm) {
          return@withContext GallerySaveOutcome(
            success = false,
            requiresStoragePermission = true,
            errorMessage = "Storage permission required to save to gallery",
          )
        }

        return@withContext try {
          @Suppress("DEPRECATION")
          val picturesRoot = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
          val targetDir = File(picturesRoot, "Mind-Print").apply { mkdirs() }
          var destFile = File(targetDir, displayName)
          if (destFile.exists()) {
            val base = displayName.removeSuffix(".jpg")
            destFile = File(targetDir, "${base}_${UUID.randomUUID().toString().take(4)}.jpg")
          }
          sourceFile.inputStream().use { input ->
            FileOutputStream(destFile).use { out -> input.copyTo(out) }
          }
          MediaScannerConnection.scanFile(
            context,
            arrayOf(destFile.absolutePath),
            arrayOf("image/jpeg"),
            null,
          )
          val uri = Uri.fromFile(destFile)
          savedGalleryRecords[photoId] = uri
          GallerySaveOutcome(
            success = true,
            alreadySaved = false,
            savedDisplayName = destFile.name,
            savedUri = uri,
          )
        } catch (e: Exception) {
          GallerySaveOutcome(
            success = false,
            errorMessage = "Could not save to gallery: ${e.message ?: "write error"}",
          )
        }
      }
    }

  fun hasAlreadySavedToGallery(photoId: String): Boolean = savedGalleryRecords.containsKey(photoId)

  fun getShareableUri(filePath: String): Uri =
    FileProvider.getUriForFile(
      context,
      "${context.packageName}.fileprovider",
      File(filePath),
    )

  suspend fun resetAndDeleteLastPerformancePhoto(): Boolean =
    withContext(Dispatchers.IO) {
      var deleted = false
      if (pendingCaptureFile.exists()) {
        pendingCaptureFile.delete()
        deleted = true
      }

      val lastId = lastPerformancePhotoId.first()
      if (lastId != null) {
        savedGalleryRecords.remove(lastId)
        val target = File(galleryDir, lastId)
        if (target.exists() && target.delete()) {
          deleted = true
        }
      } else {
        val newestPerf = _galleryPhotos.value.firstOrNull { it.isPerformancePhoto }
        if (newestPerf != null) {
          savedGalleryRecords.remove(newestPerf.id)
          if (File(newestPerf.filePath).delete()) {
            deleted = true
          }
        }
      }

      context.dataStore.edit { prefs -> prefs.remove(KEY_LAST_PERF_ID) }
      refreshGallerySync()
      deleted
    }

  internal data class InternalDecodeOutcome(
    val bitmap: Bitmap? = null,
    val origWidth: Int = 0,
    val origHeight: Int = 0,
    val stage: String = "",
  )

  private fun decodeScaledBitmapFromUri(uri: Uri, maxDim: Int): Bitmap? =
    decodeUriToScaledBitmap(uri, maxDim).bitmap

  private fun openUriInputStream(uri: Uri): InputStream? {
    val resolver = context.contentResolver
    val direct = runCatching { resolver.openInputStream(uri) }.getOrNull()
    if (direct != null) return direct
    return runCatching { resolver.openAssetFileDescriptor(uri, "r")?.createInputStream() }.getOrNull()
  }

  private fun copyUriToCacheTempFile(uri: Uri): File? {
    val input = openUriInputStream(uri) ?: return null
    val tempFile = File(context.cacheDir, "gallery_pick_${System.nanoTime()}.tmp")
    return try {
      input.use { src ->
        FileOutputStream(tempFile).use { dst ->
          src.copyTo(dst)
        }
      }
      if (tempFile.exists() && tempFile.length() > 0L) {
        tempFile
      } else {
        runCatching { tempFile.delete() }
        null
      }
    } catch (_: Exception) {
      runCatching { tempFile.delete() }
      null
    }
  }

  private fun decodeUriToScaledBitmap(uri: Uri, maxDim: Int): InternalDecodeOutcome {
    // 1) Probe AFD readability on content:// URIs before calling ImageDecoder.createSource directly
    val canOpenAfd =
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && "file" != uri.scheme) {
        runCatching {
          context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
            afd.length != 0L
          } ?: false
        }.getOrElse { false }
      } else {
        false
      }
    if (canOpenAfd) {
      val directOutcome =
        runCatching {
          val src = ImageDecoder.createSource(context.contentResolver, uri)
          decodeWithImageDecoder(src, maxDim)
        }.getOrNull()
      if (directOutcome?.bitmap != null) {
        return directOutcome
      }
    }

    // 2) For file:// URIs read directly from local seekable file
    if ("file" == uri.scheme && !uri.path.isNullOrBlank()) {
      val directFile = File(uri.path!!)
      return if (directFile.exists() && directFile.canRead()) {
        decodeFileToScaledBitmap(directFile, maxDim)
      } else {
        InternalDecodeOutcome(stage = "GALLERY_URI_UNREADABLE")
      }
    }

    // 3) Copy non-seekable / one-shot / provider URIs to app cacheDir first, then decode with EXIF
    val cachedTemp = copyUriToCacheTempFile(uri)
    if (cachedTemp == null) {
      val directStream = openUriInputStream(uri)
      if (directStream != null) {
        val raw =
          try {
            directStream.use {
              BitmapFactory.decodeStream(
                it,
                null,
                BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 },
              )
            }
          } catch (_: OutOfMemoryError) {
            return InternalDecodeOutcome(stage = "GALLERY_DECODE_OOM")
          } catch (_: Exception) {
            null
          }
        if (raw != null) {
          val scaled = downscaleIfNeeded(ensureArgb8888(raw), maxDim)
          return InternalDecodeOutcome(scaled, scaled.width, scaled.height, "OK")
        }
      }
      return InternalDecodeOutcome(stage = "GALLERY_URI_UNREADABLE")
    }

    return try {
      decodeFileToScaledBitmap(cachedTemp, maxDim)
    } finally {
      runCatching { cachedTemp.delete() }
    }
  }

  internal fun decodeFileToScaledBitmap(file: File, maxDim: Int): InternalDecodeOutcome {
    if (!file.exists() || file.length() == 0L) {
      return InternalDecodeOutcome(stage = "GALLERY_CACHE_FILE_EMPTY")
    }

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
      val idOutcome =
        runCatching {
          val src = ImageDecoder.createSource(file)
          decodeWithImageDecoder(src, maxDim)
        }.getOrNull()
      if (idOutcome?.bitmap != null) {
        return idOutcome
      }
    }

    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
      return InternalDecodeOutcome(stage = "GALLERY_DECODE_FORMAT")
    }
    val origW = bounds.outWidth
    val origH = bounds.outHeight

    var sampleSize = 1
    while (max(origW, origH) / sampleSize > maxDim * 2) {
      sampleSize *= 2
    }

    var raw: Bitmap? = null
    var sawOom = false
    for (attempt in 0 until 4) {
      val opts =
        BitmapFactory.Options().apply {
          inSampleSize = sampleSize
          inPreferredConfig = Bitmap.Config.ARGB_8888
        }
      raw =
        try {
          BitmapFactory.decodeFile(file.absolutePath, opts)
        } catch (_: OutOfMemoryError) {
          sawOom = true
          sampleSize *= 2
          null
        } catch (_: Exception) {
          null
        }
      if (raw != null) break
    }

    val decodedRaw =
      raw
        ?: return InternalDecodeOutcome(
          stage = if (sawOom) "GALLERY_DECODE_OOM" else "GALLERY_DECODE_FORMAT",
        )

    val orientation =
      runCatching {
        ExifInterface(file.absolutePath).getAttributeInt(
          ExifInterface.TAG_ORIENTATION,
          ExifInterface.ORIENTATION_NORMAL,
        )
      }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

    val matrix = buildExifOrientationMatrix(orientation)
    val oriented =
      if (matrix != null) {
        try {
          val rotated =
            Bitmap.createBitmap(
              decodedRaw,
              0,
              0,
              decodedRaw.width,
              decodedRaw.height,
              matrix,
              true,
            )
          if (rotated !== decodedRaw) decodedRaw.recycle()
          rotated
        } catch (_: OutOfMemoryError) {
          decodedRaw
        }
      } else {
        decodedRaw
      }

    val argb = ensureArgb8888(oriented)
    val finalBmp = downscaleIfNeeded(argb, maxDim)
    val orientedOrigW =
      if (orientation == ExifInterface.ORIENTATION_ROTATE_90 ||
        orientation == ExifInterface.ORIENTATION_ROTATE_270 ||
        orientation == ExifInterface.ORIENTATION_TRANSPOSE ||
        orientation == ExifInterface.ORIENTATION_TRANSVERSE
      ) origH else origW
    val orientedOrigH = if (orientedOrigW == origH) origW else origH
    return InternalDecodeOutcome(
      bitmap = finalBmp,
      origWidth = max(orientedOrigW, finalBmp.width),
      origHeight = max(orientedOrigH, finalBmp.height),
      stage = "OK",
    )
  }

  private fun decodeWithImageDecoder(
    source: ImageDecoder.Source,
    maxDim: Int,
  ): InternalDecodeOutcome {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
      return InternalDecodeOutcome(stage = "GALLERY_IMAGEDECODER_UNSUPPORTED")
    }
    var origW = 0
    var origH = 0
    var retrySampleShift = 0
    var sawOom = false
    repeat(3) {
      try {
        val decoded =
          ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.isMutableRequired = false
            origW = info.size.width
            origH = info.size.height
            var sampleSize = 1 shl retrySampleShift
            while (max(origW, origH) / sampleSize > maxDim * 2) {
              sampleSize *= 2
            }
            if (sampleSize > 1) {
              decoder.setTargetSampleSize(sampleSize)
            } else if (max(origW, origH) > maxDim) {
              val s = maxDim.toFloat() / max(origW, origH).toFloat()
              decoder.setTargetSize(
                (origW * s).roundToInt().coerceAtLeast(1),
                (origH * s).roundToInt().coerceAtLeast(1),
              )
            }
          }
        if (decoded.width <= 0 || decoded.height <= 0) {
          return InternalDecodeOutcome(stage = "GALLERY_DECODE_FORMAT")
        }
        val argb = ensureArgb8888(decoded)
        val finalBmp = downscaleIfNeeded(argb, maxDim)
        return InternalDecodeOutcome(
          bitmap = finalBmp,
          origWidth = max(origW, finalBmp.width),
          origHeight = max(origH, finalBmp.height),
          stage = "OK",
        )
      } catch (_: OutOfMemoryError) {
        sawOom = true
        retrySampleShift++
      } catch (_: Throwable) {
        return InternalDecodeOutcome(stage = "GALLERY_IMAGEDECODER_FAILED")
      }
    }
    return InternalDecodeOutcome(
      stage = if (sawOom) "GALLERY_DECODE_OOM" else "GALLERY_IMAGEDECODER_FAILED",
    )
  }

  private fun ensureArgb8888(bmp: Bitmap): Bitmap {
    if (bmp.config == Bitmap.Config.ARGB_8888) return bmp
    return try {
      bmp.copy(Bitmap.Config.ARGB_8888, false).also { if (it !== bmp) bmp.recycle() }
    } catch (_: OutOfMemoryError) {
      bmp
    }
  }

  private fun downscaleIfNeeded(bmp: Bitmap, maxDim: Int): Bitmap {
    val longest = maxOf(bmp.width, bmp.height)
    if (longest <= maxDim) return bmp
    val scale = maxDim.toFloat() / longest.toFloat()
    val w = (bmp.width * scale).roundToInt().coerceAtLeast(1)
    val h = (bmp.height * scale).roundToInt().coerceAtLeast(1)
    return try {
      bmp.scale(w, h).also { if (it !== bmp) bmp.recycle() }
    } catch (_: OutOfMemoryError) {
      bmp
    }
  }

  companion object {
    private const val TAG = "MagicRepository"
    const val GALLERY_JPEG_QUALITY = 95
    private const val ONE_DAY_MS = 86_400_000L
    private val IMAGE_EXTS = setOf("jpg", "jpeg", "png", "webp")
    private val KEY_LOCK_BG_PATH = stringPreferencesKey("lock_bg_path")
    private val KEY_AFTER_UNLOCK_BG_PATH = stringPreferencesKey("after_unlock_bg_path")
    private val KEY_LAST_PERF_ID = stringPreferencesKey("last_performance_photo_id")
    private val KEY_INITIAL_PERMS_REQUESTED = booleanPreferencesKey("initial_perms_requested")
    private val KEY_AUTO_CAPTURE_ENABLED = booleanPreferencesKey("auto_capture_enabled")
    private val KEY_AUTO_SAVE_TO_GALLERY = booleanPreferencesKey("auto_save_to_gallery")
    private val KEY_ONLINE_MODE_ENABLED = booleanPreferencesKey("online_mode_enabled")
    private val KEY_POST_TO_FACEBOOK_PAGE = booleanPreferencesKey("post_to_facebook_page")
    private val KEY_INSTAGRAM_TARGET = stringPreferencesKey("instagram_share_target")
    private val KEY_INSTAGRAM_PROFILE_LINK = stringPreferencesKey("instagram_profile_link")
    private val KEY_SHOW_HOME_GUIDE_ICON = booleanPreferencesKey("show_home_guide_icon")
    private val KEY_PROTECT_GUIDE_PASSCODE = booleanPreferencesKey("protect_guide_passcode")
    private val KEY_GUIDE_DONT_SHOW_AGAIN = booleanPreferencesKey("guide_dont_show_again")
    private val KEY_GUIDE_LANGUAGE = stringPreferencesKey("guide_language_code")

    internal fun buildExifOrientationMatrix(orientation: Int): Matrix? =
      when (orientation) {
        ExifInterface.ORIENTATION_ROTATE_90 -> Matrix().apply { postRotate(90f) }
        ExifInterface.ORIENTATION_ROTATE_180 -> Matrix().apply { postRotate(180f) }
        ExifInterface.ORIENTATION_ROTATE_270 -> Matrix().apply { postRotate(270f) }
        ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> Matrix().apply { postScale(-1f, 1f) }
        ExifInterface.ORIENTATION_FLIP_VERTICAL -> Matrix().apply { postScale(1f, -1f) }
        ExifInterface.ORIENTATION_TRANSPOSE ->
          Matrix().apply {
            postRotate(90f)
            postScale(-1f, 1f)
          }
        ExifInterface.ORIENTATION_TRANSVERSE ->
          Matrix().apply {
            postRotate(270f)
            postScale(-1f, 1f)
          }
        else -> null
      }

    internal fun formatGalleryFileName(timestampMillis: Long): String {
      val sdf = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
      return "photo_${sdf.format(Date(timestampMillis))}.jpg"
    }

    fun normalizeInstagramUrl(raw: String): String? {
      val trimmed = raw.trim()
      if (trimmed.isEmpty()) return null
      if (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
        return trimmed
      }
      if (trimmed.startsWith("@")) {
        val handle = trimmed.removePrefix("@").trim().trim('/')
        return if (handle.isNotEmpty()) "https://www.instagram.com/$handle/" else null
      }
      if (trimmed.contains("instagram.com", ignoreCase = true)) {
        return "https://$trimmed"
      }
      val handle = trimmed.trim('/')
      return if (handle.isNotEmpty() && !handle.contains(' ')) {
        "https://www.instagram.com/$handle/"
      } else {
        null
      }
    }
  }
}
