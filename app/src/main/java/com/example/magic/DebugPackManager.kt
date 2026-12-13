package com.example.magic

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect as AndroidRect
import android.net.Uri
import android.util.Log
import androidx.core.content.FileProvider
import com.example.model.DetectedCardQuad
import com.example.model.PipelineTimings
import com.example.model.PlayingCard
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject

/**
 * Rolling app-private debug pack holding the last 20 processed shots (Blank & Joker, pass & fail).
 * Each shot folder stores:
 *  - original.jpg
 *  - quad_overlay.png
 *  - masks.png
 *  - outside_quad_diff.png
 *  - metrics.json
 * Exportable cleanly via FileProvider as a single ZIP for diagnostics.
 */
object DebugPackManager {

  private const val TAG = "DebugPackManager"
  private const val PACK_DIR_NAME = "debug_pack"
  private const val SHARE_CACHE_DIR = "debug_pack_share"
  private const val SHARE_ZIP_NAME = "mindprint_debug_pack.zip"
  private val shotSeq = AtomicInteger(0)

  data class DebugShotPayload(
    val modeName: String,
    val chosenCard: PlayingCard,
    val maskProvenance: String,
    val quad: DetectedCardQuad,
    val previewSeedQuad: DetectedCardQuad?,
    val sourceBitmap: Bitmap,
    val resultBitmap: Bitmap?,
    val roiRect: AndroidRect,
    val cardMaskBytes: ByteArray,
    val handMaskBytes: ByteArray?,
    val review: CardRenderReview.ReviewMetrics,
    val timings: PipelineTimings,
    val retryCount: Int,
    val realismReport: RealismReport? = null,
  )

  fun debugPackDir(context: Context): File =
    File(context.filesDir, PACK_DIR_NAME).apply { mkdirs() }

  fun listShotDirs(context: Context): List<File> {
    val root = debugPackDir(context)
    return (root.listFiles()?.filter { it.isDirectory && it.name.startsWith("shot_") } ?: emptyList())
      .sortedBy { it.name }
  }

  /**
   * Saves one complete shot directory and trims oldest entries so at most [MagicPipelineConstants.DEBUG_PACK_MAX_ENTRIES] (20) remain.
   */
  fun recordShot(context: Context, payload: DebugShotPayload): File? {
    return runCatching {
      val root = debugPackDir(context)
      val ts = System.currentTimeMillis()
      val seq = shotSeq.incrementAndGet() % 1000
      val status = if (payload.review.passed) "pass" else "fail"
      val dirName = "shot_${ts}_${seq.toString().padStart(3, '0')}_${payload.modeName}_$status"
      val shotDir = File(root, dirName).apply { mkdirs() }

      // 1) original.jpg
      FileOutputStream(File(shotDir, "original.jpg")).use { fos ->
        payload.sourceBitmap.compress(Bitmap.CompressFormat.JPEG, 90, fos)
      }

      // 2) result_preview.jpg (kept only in debug pack even when review blocks user save!)
      payload.resultBitmap?.let { resBmp ->
        FileOutputStream(File(shotDir, "result_preview.jpg")).use { fos ->
          resBmp.compress(Bitmap.CompressFormat.JPEG, 90, fos)
        }
      }

      // 3) quad_overlay.png
      val overlayBmp = renderQuadOverlay(payload.sourceBitmap, payload.quad, payload.previewSeedQuad)
      try {
        FileOutputStream(File(shotDir, "quad_overlay.png")).use { fos ->
          overlayBmp.compress(Bitmap.CompressFormat.PNG, 100, fos)
        }
      } finally {
        overlayBmp.recycle()
      }

      // 4) masks.png (RGB composite: Red = hand occluder mask, Green = analytical card mask, Blue = background)
      val masksBmp = renderMaskComposite(
        roiW = payload.roiRect.width(),
        roiH = payload.roiRect.height(),
        cardMask = payload.cardMaskBytes,
        handMask = payload.handMaskBytes,
      )
      try {
        FileOutputStream(File(shotDir, "masks.png")).use { fos ->
          masksBmp.compress(Bitmap.CompressFormat.PNG, 100, fos)
        }
      } finally {
        masksBmp.recycle()
      }

      // 5) outside_quad_diff.png (8-bit amplified outside-quad difference map)
      val diffBmp = CardRenderReview.diff8BitToBitmap(
        diffBytes = payload.review.outsideQuadDiff8Bit,
        w = payload.review.diffW,
        h = payload.review.diffH,
      )
      try {
        FileOutputStream(File(shotDir, "outside_quad_diff.png")).use { fos ->
          diffBmp.compress(Bitmap.CompressFormat.PNG, 100, fos)
        }
      } finally {
        diffBmp.recycle()
      }

      // 5b) Realism Check heatmap + 6x 3x-zoom crops
      payload.realismReport?.let { report ->
        report.heatmapBitmap?.let { hm ->
          if (!hm.isRecycled) {
            FileOutputStream(File(shotDir, "realism_heatmap.png")).use { fos ->
              hm.compress(Bitmap.CompressFormat.PNG, 100, fos)
            }
          }
        }
        for (crop in report.zoneCrops) {
          val tag = crop.zone.name.lowercase(java.util.Locale.US)
          if (!crop.generatedCrop.isRecycled) {
            FileOutputStream(File(shotDir, "crop_${tag}_gen.png")).use { fos ->
              crop.generatedCrop.compress(Bitmap.CompressFormat.PNG, 95, fos)
            }
          }
          if (!crop.originalCrop.isRecycled) {
            FileOutputStream(File(shotDir, "crop_${tag}_orig.png")).use { fos ->
              crop.originalCrop.compress(Bitmap.CompressFormat.PNG, 95, fos)
            }
          }
        }
      }

      // 6) metrics.json
      val json = JSONObject().apply {
        put("mode", payload.modeName)
        put("card", payload.chosenCard.assetFileName)
        put("maskProvenance", payload.maskProvenance)
        put("passed", payload.review.passed)
        put("retryCount", payload.retryCount)
        put("outsideQuadGhostPixels", payload.review.outsideQuadGhostPixels)
        put("outsideQuadMaxDiff", payload.review.outsideQuadMaxDiff)
        put("outlineIoU", payload.review.outlineIoU)
        put("faceAreaPx", payload.review.faceAreaPx)
        put("realQuadAreaPx", payload.review.realQuadAreaPx)
        put("faceToRealQuadAreaRatio", payload.review.faceToRealQuadAreaRatio)
        put("edgeNotchOrBgFragmentPx", payload.review.edgeNotchOrBgFragmentPx)
        put("faceComplete", payload.review.faceComplete)
        put("residueRatio", payload.review.residueRatio)
        put("marginInteriorColorDelta", payload.review.marginInteriorColorDelta)
        put("changedHandCorePixels", payload.review.changedHandCorePixels)
        put("unprotectedSkinChangedPixels", payload.review.unprotectedSkinChangedPixels)
        put("failureReasons", JSONArray(payload.review.failureReasons))
        put("quad", JSONObject().apply {
          put("tl", JSONArray(listOf(payload.quad.topLeft.x, payload.quad.topLeft.y)))
          put("tr", JSONArray(listOf(payload.quad.topRight.x, payload.quad.topRight.y)))
          put("br", JSONArray(listOf(payload.quad.bottomRight.x, payload.quad.bottomRight.y)))
          put("bl", JSONArray(listOf(payload.quad.bottomLeft.x, payload.quad.bottomLeft.y)))
        })
        put("timingsMs", JSONObject().apply {
          put("decode", payload.timings.decodeMs)
          put("detect", payload.timings.detectMs)
          put("warp", payload.timings.warpMs)
          put("composite", payload.timings.compositeMs)
          put("review", payload.timings.reviewMs)
          put("total", payload.timings.totalMs)
        })
        payload.realismReport?.let { rep ->
          put("realism", JSONObject().apply {
            put("score", rep.score)
            put("verdict", rep.verdict.name)
            put("attemptsUsed", rep.attemptsUsed)
            put("checkMs", rep.checkMs)
            put("outsideChangedPct", rep.outsideChangedPct)
            put("outlineIoU", rep.outlineIoU)
            put("faceSsim", rep.faceSsim)
            put("residueRatio", rep.residueRatio)
            put("colorDeltaE", rep.colorDeltaE)
            put("sharpnessRatio", rep.sharpnessRatio)
            put("grainRatio", rep.grainRatio)
            put("handCoreMaxDiff", rep.handCoreMaxDiff)
            val arr = JSONArray()
            for (c in rep.checks) {
              arr.put(JSONObject().apply {
                put("code", c.id.code)
                put("label", c.id.displayName)
                put("passed", c.passed)
                put("score", c.score)
                put("weight", c.id.weight)
                put("metric", c.metricText)
                put("reason", c.reason)
              })
            }
            put("checks", arr)
          })
        }
      }
      File(shotDir, "metrics.json").writeText(json.toString(2))

      // Trim rolling window to last 20 shots
      val allShots = listShotDirs(context)
      val maxKeep = MagicPipelineConstants.DEBUG_PACK_MAX_ENTRIES
      if (allShots.size > maxKeep) {
        val excess = allShots.take(allShots.size - maxKeep)
        for (old in excess) {
          old.deleteRecursively()
        }
      }
      shotDir
    }.onFailure {
      Log.w(TAG, "Failed recording debug pack entry: ${it.message}")
    }.getOrNull()
  }

  /**
   * Builds `cacheDir/debug_pack_share/mindprint_debug_pack.zip` containing all stored debug shots.
   */
  fun exportZipFile(context: Context): File? {
    val shots = listShotDirs(context)
    if (shots.isEmpty()) return null
    val shareDir = File(context.cacheDir, SHARE_CACHE_DIR).apply { mkdirs() }
    val zipFile = File(shareDir, SHARE_ZIP_NAME)
    if (zipFile.exists()) zipFile.delete()

    val root = debugPackDir(context)
    return runCatching {
      ZipOutputStream(BufferedOutputStream(FileOutputStream(zipFile))).use { zos ->
        val buf = ByteArray(16 * 1024)
        for (shot in shots) {
          val files = shot.listFiles() ?: continue
          for (f in files) {
            if (!f.isFile) continue
            val relName = f.relativeTo(root).path.replace('\\', '/')
            zos.putNextEntry(ZipEntry(relName))
            FileInputStream(f).use { fis ->
              var n = fis.read(buf)
              while (n >= 0) {
                if (n > 0) zos.write(buf, 0, n)
                n = fis.read(buf)
              }
            }
            zos.closeEntry()
          }
        }
      }
      zipFile
    }.onFailure {
      Log.w(TAG, "Failed exporting debug pack zip: ${it.message}")
    }.getOrNull()
  }

  fun exportZipUri(context: Context): Uri? {
    val file = exportZipFile(context) ?: return null
    return FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
  }

  private fun renderQuadOverlay(
    src: Bitmap,
    quad: DetectedCardQuad,
    seed: DetectedCardQuad?,
  ): Bitmap {
    val out = src.copy(Bitmap.Config.ARGB_8888, true)
    val c = Canvas(out)
    val w = out.width.toFloat()
    val h = out.height.toFloat()

    if (seed != null) {
      val seedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(180, 245, 158, 11)
        style = Paint.Style.STROKE
        strokeWidth = (maxOf(w, h) / 420f).coerceAtLeast(2f)
      }
      val seedPath = Path().apply {
        moveTo(seed.topLeft.x * w, seed.topLeft.y * h)
        lineTo(seed.topRight.x * w, seed.topRight.y * h)
        lineTo(seed.bottomRight.x * w, seed.bottomRight.y * h)
        lineTo(seed.bottomLeft.x * w, seed.bottomLeft.y * h)
        close()
      }
      c.drawPath(seedPath, seedPaint)
    }

    val quadPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
      color = Color.rgb(34, 197, 94)
      style = Paint.Style.STROKE
      strokeWidth = (maxOf(w, h) / 320f).coerceAtLeast(3f)
    }
    val quadPath = Path().apply {
      moveTo(quad.topLeft.x * w, quad.topLeft.y * h)
      lineTo(quad.topRight.x * w, quad.topRight.y * h)
      lineTo(quad.bottomRight.x * w, quad.bottomRight.y * h)
      lineTo(quad.bottomLeft.x * w, quad.bottomLeft.y * h)
      close()
    }
    c.drawPath(quadPath, quadPaint)
    return out
  }

  private fun renderMaskComposite(
    roiW: Int,
    roiH: Int,
    cardMask: ByteArray,
    handMask: ByteArray?,
  ): Bitmap {
    val n = roiW * roiH
    val px = IntArray(n)
    for (i in 0 until n) {
      val g = if (i < cardMask.size) cardMask[i].toInt() and 0xFF else 0
      val r = if (handMask != null && i < handMask.size) handMask[i].toInt() and 0xFF else 0
      px[i] = Color.rgb(r, g, 0)
    }
    val bmp = Bitmap.createBitmap(roiW, roiH, Bitmap.Config.ARGB_8888)
    bmp.setPixels(px, 0, roiW, 0, 0, roiW, roiH)
    return bmp
  }
}
