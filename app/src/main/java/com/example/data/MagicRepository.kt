package com.example.data

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.magic.AceOfDiamondsProcessor
import com.example.model.GalleryPhoto
import com.example.model.PlayingCard
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "arcana_prefs")

class MagicRepository(private val context: Context) {

  private val galleryDir: File = File(context.filesDir, "gallery").apply { mkdirs() }
  private val lockBgFile: File = File(context.filesDir, "lock_background.jpg")
  private val pendingCaptureFile: File = File(context.filesDir, "pending_capture.jpg")
  private val debugPipelineDir: File = File(context.cacheDir, "debug_pipeline").apply { mkdirs() }

  private val _galleryPhotos = MutableStateFlow<List<GalleryPhoto>>(emptyList())
  val galleryPhotos: StateFlow<List<GalleryPhoto>> = _galleryPhotos.asStateFlow()

  val lockBackgroundPath: Flow<String?> =
    context.dataStore.data.map { prefs ->
      val path = prefs[KEY_LOCK_BG_PATH]
      if (path != null && File(path).exists()) path else null
    }

  val lastPerformancePhotoId: Flow<String?> =
    context.dataStore.data.map { prefs -> prefs[KEY_LAST_PERF_ID] }

  val hasRequestedInitialPermissions: Flow<Boolean> =
    context.dataStore.data.map { prefs -> prefs[KEY_INITIAL_PERMS_REQUESTED] ?: false }

  init {
    refreshGallerySync()
  }

  suspend fun markInitialPermissionsRequested() {
    context.dataStore.edit { prefs -> prefs[KEY_INITIAL_PERMS_REQUESTED] = true }
  }

  suspend fun refreshGallery() = withContext(Dispatchers.IO) { refreshGallerySync() }

  private fun refreshGallerySync() {
    val files = galleryDir.listFiles()?.filter { it.isFile && it.extension.lowercase() in IMAGE_EXTS }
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
    target: AceOfDiamondsProcessor.VerifiedAceTarget,
    card: PlayingCard,
  ): GalleryPhoto? =
    withContext(Dispatchers.Default) {
      val source =
        if (pendingCaptureFile.exists()) {
          BitmapFactory.decodeFile(pendingCaptureFile.absolutePath)
        } else {
          null
        } ?: return@withContext null

      val composited =
        try {
          AceOfDiamondsProcessor.renderReplacement(
            context = context,
            source = source,
            target = target,
            chosenCard = card,
            debugOutputDir = debugPipelineDir,
          )
        } finally {
          source.recycle()
        }

      withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val shortId = UUID.randomUUID().toString().take(6)
        val outFile = File(galleryDir, "perf_${now}_$shortId.jpg")
        try {
          FileOutputStream(outFile).use { out ->
            composited.compress(Bitmap.CompressFormat.JPEG, 94, out)
          }
        } finally {
          composited.recycle()
        }
        if (pendingCaptureFile.exists()) {
          pendingCaptureFile.delete()
        }
        context.dataStore.edit { prefs -> prefs[KEY_LAST_PERF_ID] = outFile.name }
        refreshGallerySync()
        _galleryPhotos.value.firstOrNull { it.id == outFile.name }
      }
    }

  suspend fun saveDebugImagesToDevicePictures(): Int =
    withContext(Dispatchers.IO) {
      if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return@withContext 0
      val names =
        listOf(
          "flat_real_card.png",
          "ink_mask.png",
          "new_face_warped.png",
          "final_result.png",
        )
      val stamp = System.currentTimeMillis()
      val resolver = context.contentResolver
      var savedCount = 0
      for (name in names) {
        val src = File(debugPipelineDir, name)
        if (!src.exists()) continue
        val values =
          ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "debug_${stamp}_$name")
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/ArcanaDebug")
            put(MediaStore.Images.Media.IS_PENDING, 1)
          }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: continue
        try {
          resolver.openOutputStream(uri)?.use { out ->
            src.inputStream().use { input -> input.copyTo(out) }
          }
          values.clear()
          values.put(MediaStore.Images.Media.IS_PENDING, 0)
          resolver.update(uri, values, null, null)
          savedCount++
        } catch (_: Exception) {
          runCatching { resolver.delete(uri, null, null) }
        }
      }
      savedCount
    }

  suspend fun savePhotoToDevicePictures(filePath: String): Boolean =
    withContext(Dispatchers.IO) {
      val sourceFile = File(filePath)
      if (!sourceFile.exists()) return@withContext false
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val values =
          ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "IMG_${System.currentTimeMillis()}.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/Arcana")
            put(MediaStore.Images.Media.IS_PENDING, 1)
          }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
          ?: return@withContext false
        return@withContext try {
          resolver.openOutputStream(uri)?.use { out ->
            sourceFile.inputStream().use { input -> input.copyTo(out) }
          }
          values.clear()
          values.put(MediaStore.Images.Media.IS_PENDING, 0)
          resolver.update(uri, values, null, null)
          true
        } catch (_: Exception) {
          runCatching { resolver.delete(uri, null, null) }
          false
        }
      } else {
        false
      }
    }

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
        val target = File(galleryDir, lastId)
        if (target.exists() && target.delete()) {
          deleted = true
        }
      } else {
        // Fallback: delete newest performance photo if any exists
        val newestPerf = _galleryPhotos.value.firstOrNull { it.isPerformancePhoto }
        if (newestPerf != null && File(newestPerf.filePath).delete()) {
          deleted = true
        }
      }

      context.dataStore.edit { prefs -> prefs.remove(KEY_LAST_PERF_ID) }
      refreshGallerySync()
      deleted
    }

  suspend fun deleteGalleryPhoto(photoId: String): Boolean =
    withContext(Dispatchers.IO) {
      val target = File(galleryDir, photoId)
      val deleted = target.exists() && target.delete()
      val lastId = lastPerformancePhotoId.first()
      if (lastId == photoId) {
        context.dataStore.edit { prefs -> prefs.remove(KEY_LAST_PERF_ID) }
      }
      refreshGallerySync()
      deleted
    }

  suspend fun clearAllGalleryPhotos() =
    withContext(Dispatchers.IO) {
      galleryDir.listFiles()?.forEach { it.delete() }
      if (pendingCaptureFile.exists()) pendingCaptureFile.delete()
      context.dataStore.edit { prefs -> prefs.remove(KEY_LAST_PERF_ID) }
      refreshGallerySync()
    }

  private fun decodeScaledBitmapFromUri(uri: Uri, maxDim: Int): Bitmap? {
    val resolver = context.contentResolver
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

    var sampleSize = 1
    while (bounds.outWidth / sampleSize > maxDim * 2 || bounds.outHeight / sampleSize > maxDim * 2) {
      sampleSize *= 2
    }

    val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
    val raw =
      resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, decodeOpts) }
        ?: return null

    val rotationDegrees =
      resolver.openInputStream(uri)?.use { input ->
        runCatching {
          val exif = ExifInterface(input)
          when (
            exif.getAttributeInt(
              ExifInterface.TAG_ORIENTATION,
              ExifInterface.ORIENTATION_NORMAL,
            )
          ) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> 0f
          }
        }.getOrDefault(0f)
      } ?: 0f

    val oriented =
      if (rotationDegrees != 0f) {
        val m = Matrix().apply { postRotate(rotationDegrees) }
        val rotated = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
        if (rotated != raw) raw.recycle()
        rotated
      } else {
        raw
      }

    val longest = maxOf(oriented.width, oriented.height)
    return if (longest > maxDim) {
      val scale = maxDim.toFloat() / longest.toFloat()
      val w = (oriented.width * scale).toInt().coerceAtLeast(1)
      val h = (oriented.height * scale).toInt().coerceAtLeast(1)
      val scaled = Bitmap.createScaledBitmap(oriented, w, h, true)
      if (scaled != oriented) oriented.recycle()
      scaled
    } else {
      oriented
    }
  }

  companion object {
    private const val ONE_DAY_MS = 86_400_000L
    private val IMAGE_EXTS = setOf("jpg", "jpeg", "png", "webp")
    private val KEY_LOCK_BG_PATH = stringPreferencesKey("lock_bg_path")
    private val KEY_LAST_PERF_ID = stringPreferencesKey("last_performance_photo_id")
    private val KEY_INITIAL_PERMS_REQUESTED = booleanPreferencesKey("initial_perms_requested")
  }
}
