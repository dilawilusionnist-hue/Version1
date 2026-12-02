package com.example.instagram

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.media.ExifInterface
import com.example.data.InstagramShareTarget
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Prepares a separate JPEG upload copy for Instagram Graph API:
 * - Never touches or modifies the original gallery file.
 * - For FEED posts, ensures aspect ratio sits within Meta's required [4:5 .. 1.91:1] (0.80..1.91).
 *   Portrait photos outside 4:5 (e.g. 3:4 or 5:7) are centered over a smooth blurred background
 *   copy of the photo padded cleanly to 4:5.
 * - Compresses cleanly below 8 MB.
 */
object InstagramImagePreparer {

  const val MIN_FEED_RATIO = 0.80f // 4:5
  const val MAX_FEED_RATIO = 1.91f // 1.91:1
  const val MAX_UPLOAD_BYTES = 8L * 1024L * 1024L
  private const val MAX_FEED_WIDTH = 1440
  private const val MAX_STORY_LONGEST_SIDE = 1920

  fun prepareUploadCopy(
    sourceFile: File,
    cacheDir: File,
    target: InstagramShareTarget,
  ): File? {
    if (!sourceFile.exists() || !sourceFile.isFile || sourceFile.length() <= 0L) return null

    val decoded = decodeOrientedBitmap(sourceFile) ?: return null
    val preparedBitmap =
      try {
        formatBitmapForTarget(decoded, target)
      } catch (_: Throwable) {
        decoded.recycle()
        return null
      }

    if (preparedBitmap !== decoded) {
      decoded.recycle()
    }

    val outDir = File(cacheDir, "ig_upload_cache").apply { mkdirs() }
    val outFile = File(outDir, "ig_upload_${UUID.randomUUID().toString().take(8)}.jpg")

    return try {
      val qualities = intArrayOf(92, 86, 80, 72, 62, 52)
      var written = false
      for (q in qualities) {
        FileOutputStream(outFile).use { out ->
          preparedBitmap.compress(Bitmap.CompressFormat.JPEG, q, out)
        }
        if (outFile.length() in 1L until MAX_UPLOAD_BYTES) {
          written = true
          break
        }
      }
      if (!written && (!outFile.exists() || outFile.length() >= MAX_UPLOAD_BYTES)) {
        // Last resort scale down slightly if massive bitmap exceeded 8 MB even at q=52
        val half =
          Bitmap.createScaledBitmap(
            preparedBitmap,
            (preparedBitmap.width * 0.75f).roundToInt().coerceAtLeast(1),
            (preparedBitmap.height * 0.75f).roundToInt().coerceAtLeast(1),
            true,
          )
        FileOutputStream(outFile).use { out ->
          half.compress(Bitmap.CompressFormat.JPEG, 82, out)
        }
        half.recycle()
      }
      if (outFile.exists() && outFile.length() in 1L until MAX_UPLOAD_BYTES) outFile else null
    } finally {
      preparedBitmap.recycle()
    }
  }

  internal fun formatBitmapForTarget(
    source: Bitmap,
    target: InstagramShareTarget,
  ): Bitmap {
    val srcW = source.width.coerceAtLeast(1)
    val srcH = source.height.coerceAtLeast(1)
    val maxSide = if (target == InstagramShareTarget.FEED) MAX_FEED_WIDTH else MAX_STORY_LONGEST_SIDE

    val scaledSource =
      if (max(srcW, srcH) > maxSide) {
        val scale = maxSide.toFloat() / max(srcW, srcH).toFloat()
        Bitmap.createScaledBitmap(
          source,
          (srcW * scale).roundToInt().coerceAtLeast(1),
          (srcH * scale).roundToInt().coerceAtLeast(1),
          true,
        )
      } else {
        source
      }

    if (target != InstagramShareTarget.FEED) {
      return scaledSource
    }

    val w = scaledSource.width.coerceAtLeast(1)
    val h = scaledSource.height.coerceAtLeast(1)
    val ratio = w.toFloat() / h.toFloat()

    if (ratio in MIN_FEED_RATIO..MAX_FEED_RATIO) {
      return scaledSource
    }

    val targetW: Int
    val targetH: Int
    if (ratio < MIN_FEED_RATIO) {
      targetW = ceil(h * MIN_FEED_RATIO).toInt().coerceAtLeast(w)
      targetH = h
    } else {
      targetW = w
      targetH = ceil(w / MAX_FEED_RATIO).toInt().coerceAtLeast(h)
    }

    val canvasBmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(canvasBmp)
    canvas.drawColor(Color.BLACK)

    // Smooth blurred backdrop by heavy downscale + filtered upscale
    val blurW = (targetW / 24).coerceIn(12, 64)
    val blurH = (targetH / 24).coerceIn(12, 64)
    val tiny = Bitmap.createScaledBitmap(scaledSource, blurW, blurH, true)
    val blurredBg = Bitmap.createScaledBitmap(tiny, targetW, targetH, true)
    tiny.recycle()

    val bgSrcRect = computeCenterCropRect(blurredBg.width, blurredBg.height, targetW, targetH)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    canvas.drawBitmap(blurredBg, bgSrcRect, Rect(0, 0, targetW, targetH), paint)
    blurredBg.recycle()

    // Subtle dark scrim so centered photo edges pop cleanly
    canvas.drawColor(Color.argb(95, 0, 0, 0))

    val left = (targetW - w) / 2
    val top = (targetH - h) / 2
    canvas.drawBitmap(scaledSource, null, Rect(left, top, left + w, top + h), paint)

    if (scaledSource !== source) {
      scaledSource.recycle()
    }
    return canvasBmp
  }

  private fun computeCenterCropRect(srcW: Int, srcH: Int, dstW: Int, dstH: Int): Rect {
    val srcRatio = srcW.toFloat() / srcH.toFloat()
    val dstRatio = dstW.toFloat() / dstH.toFloat()
    return if (srcRatio > dstRatio) {
      val cropW = (srcH * dstRatio).roundToInt().coerceIn(1, srcW)
      val x = (srcW - cropW) / 2
      Rect(x, 0, x + cropW, srcH)
    } else {
      val cropH = (srcW / dstRatio).roundToInt().coerceIn(1, srcH)
      val y = (srcH - cropH) / 2
      Rect(0, y, srcW, y + cropH)
    }
  }

  private fun decodeOrientedBitmap(file: File): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

    var sample = 1
    while (max(bounds.outWidth, bounds.outHeight) / sample > 2880) {
      sample *= 2
    }
    val opts =
      BitmapFactory.Options().apply {
        inSampleSize = sample
        inPreferredConfig = Bitmap.Config.ARGB_8888
      }
    val raw = BitmapFactory.decodeFile(file.absolutePath, opts) ?: return null

    val rotation =
      runCatching {
        val exif = ExifInterface(file.absolutePath)
        when (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
          ExifInterface.ORIENTATION_ROTATE_90 -> 90f
          ExifInterface.ORIENTATION_ROTATE_180 -> 180f
          ExifInterface.ORIENTATION_ROTATE_270 -> 270f
          else -> 0f
        }
      }.getOrDefault(0f)

    if (rotation == 0f) return raw
    val m = Matrix().apply { postRotate(rotation) }
    val rotated = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
    if (rotated !== raw) raw.recycle()
    return rotated
  }
}
