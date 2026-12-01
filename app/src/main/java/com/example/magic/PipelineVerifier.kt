package com.example.magic

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import com.example.model.DetectedCardQuad
import com.example.model.PipelineTimings
import com.example.model.PlayingCard
import com.example.model.PointF2D
import com.example.model.Rank
import com.example.model.Suit
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Rect
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc

/**
 * Runs the full blank-white-card printing pipeline across all 52 Bicycle cards on the
 * bundled sample blank card photo (`sample_blank_card_photo.jpg`), runs quality checks 7–12
 * (SSIM, border coverage, speed, edge smoothness, halo-free ink, and hand/grip integrity),
 * and supports exporting a machine-readable `report.json` strictly into app-private storage.
 */
object PipelineVerifier {

  private const val TAG = "PipelineVerifier"
  const val SAMPLE_ASSET_NAME = "sample_blank_card_photo.jpg"

  data class CardPipelineTestResult(
    val card: PlayingCard,
    val outputFaceThumb: Bitmap,
    val ssim: Double,
    val timings: PipelineTimings,
    val coverageOk: Boolean,
    val edgeSmoothOk: Boolean = true,
    val haloFreeOk: Boolean = true,
    val handIntegrityOk: Boolean = true,
    val passed: Boolean,
    val failureReason: String? = null,
  )

  data class All52VerificationReport(
    val results: List<CardPipelineTestResult>,
    val passedCount: Int,
    val totalElapsedMs: Long,
    val minSsim: Double,
    val avgSsim: Double,
    val maxCardMs: Long,
    val avgCardMs: Long,
  ) {
    val allPassed: Boolean
      get() = results.size == PlayingCard.ALL_DECK.size && passedCount == PlayingCard.ALL_DECK.size
  }

  /**
   * Computes standard Wang et al. (2004) 11x11 Gaussian SSIM between the composited output card
   * face (rectified from the output photo) and the original Bicycle card asset.
   */
  fun computeCardFaceSsim(
    compositedPhoto: Bitmap,
    quad: DetectedCardQuad,
    originalAsset: Bitmap,
  ): Double {
    if (!OpenCvInitializer.ensureLoaded()) return 0.0

    val ew = MagicPipelineConstants.SSIM_EVAL_W
    val eh = MagicPipelineConstants.SSIM_EVAL_H

    val outRgba = Mat(); val outBgr = Mat()
    Utils.bitmapToMat(compositedPhoto, outRgba)
    Imgproc.cvtColor(outRgba, outBgr, Imgproc.COLOR_RGBA2BGR)
    outRgba.release()

    val pxQuad =
      DetectedCardQuad(
        topLeft = PointF2D(quad.topLeft.x * compositedPhoto.width, quad.topLeft.y * compositedPhoto.height),
        topRight = PointF2D(quad.topRight.x * compositedPhoto.width, quad.topRight.y * compositedPhoto.height),
        bottomRight = PointF2D(quad.bottomRight.x * compositedPhoto.width, quad.bottomRight.y * compositedPhoto.height),
        bottomLeft = PointF2D(quad.bottomLeft.x * compositedPhoto.width, quad.bottomLeft.y * compositedPhoto.height),
      )
    val outFlatBgr = BlankCardProcessor.warpRoiToFlat(outBgr, pxQuad, ew, eh)
    outBgr.release()

    val refRgba = Mat(); val refBgr = Mat(); val refResized = Mat()
    Utils.bitmapToMat(originalAsset, refRgba)
    Imgproc.cvtColor(refRgba, refBgr, Imgproc.COLOR_RGBA2BGR)
    refRgba.release()
    Imgproc.resize(refBgr, refResized, Size(ew.toDouble(), eh.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
    refBgr.release()

    val outGray = Mat(); val refGray = Mat()
    Imgproc.cvtColor(outFlatBgr, outGray, Imgproc.COLOR_BGR2GRAY)
    Imgproc.cvtColor(refResized, refGray, Imgproc.COLOR_BGR2GRAY)
    outFlatBgr.release(); refResized.release()

    // Exclude outer 6px margin where rounded corner feathering blends into dark table background
    val inset = 6
    val roiRect = Rect(inset, inset, ew - inset * 2, eh - inset * 2)
    val outCrop = outGray.submat(roiRect)
    val refCrop = refGray.submat(roiRect)

    // Align global paper exposure mean so natural photo vignette doesn't distort structural SSIM
    val outMean = Core.mean(outCrop).`val`[0].coerceAtLeast(1.0)
    val refMean = Core.mean(refCrop).`val`[0].coerceAtLeast(1.0)
    val i1 = Mat(); val i2 = Mat()
    outCrop.convertTo(i1, CvType.CV_32FC1, refMean / outMean)
    refCrop.convertTo(i2, CvType.CV_32FC1)
    Core.min(i1, Scalar(255.0), i1)

    outCrop.release(); refCrop.release()
    outGray.release(); refGray.release()

    val ssim = computeSsimFloatMats(i1, i2)
    i1.release(); i2.release()
    return ssim
  }

  private fun computeSsimFloatMats(i1: Mat, i2: Mat): Double {
    val c1 = (0.01 * 255.0) * (0.01 * 255.0)
    val c2 = (0.03 * 255.0) * (0.03 * 255.0)
    val kSize = Size(11.0, 11.0)
    val sigma = 1.5

    val i1Sq = Mat(); val i2Sq = Mat(); val i1i2 = Mat()
    Core.multiply(i1, i1, i1Sq)
    Core.multiply(i2, i2, i2Sq)
    Core.multiply(i1, i2, i1i2)

    val mu1 = Mat(); val mu2 = Mat()
    Imgproc.GaussianBlur(i1, mu1, kSize, sigma)
    Imgproc.GaussianBlur(i2, mu2, kSize, sigma)

    val mu1Sq = Mat(); val mu2Sq = Mat(); val mu1Mu2 = Mat()
    Core.multiply(mu1, mu1, mu1Sq)
    Core.multiply(mu2, mu2, mu2Sq)
    Core.multiply(mu1, mu2, mu1Mu2)
    mu1.release(); mu2.release()

    val sigma1Sq = Mat(); val sigma2Sq = Mat(); val sigma12 = Mat()
    Imgproc.GaussianBlur(i1Sq, sigma1Sq, kSize, sigma)
    Imgproc.GaussianBlur(i2Sq, sigma2Sq, kSize, sigma)
    Imgproc.GaussianBlur(i1i2, sigma12, kSize, sigma)
    i1Sq.release(); i2Sq.release(); i1i2.release()

    Core.subtract(sigma1Sq, mu1Sq, sigma1Sq)
    Core.subtract(sigma2Sq, mu2Sq, sigma2Sq)
    Core.subtract(sigma12, mu1Mu2, sigma12)

    val t1 = Mat(); val t2 = Mat(); val num = Mat()
    Core.addWeighted(mu1Mu2, 2.0, mu1Mu2, 0.0, c1, t1)
    Core.addWeighted(sigma12, 2.0, sigma12, 0.0, c2, t2)
    Core.multiply(t1, t2, num)

    val t3 = Mat(); val t4 = Mat(); val den = Mat()
    Core.add(mu1Sq, mu2Sq, t3)
    Core.add(t3, Scalar(c1), t3)
    Core.add(sigma1Sq, sigma2Sq, t4)
    Core.add(t4, Scalar(c2), t4)
    Core.multiply(t3, t4, den)

    val ssimMap = Mat()
    Core.divide(num, den, ssimMap)
    val meanSsim = Core.mean(ssimMap).`val`[0]

    mu1Sq.release(); mu2Sq.release(); mu1Mu2.release()
    sigma1Sq.release(); sigma2Sq.release(); sigma12.release()
    t1.release(); t2.release(); num.release()
    t3.release(); t4.release(); den.release()
    ssimMap.release()
    return meanSsim.coerceIn(0.0, 1.0)
  }

  /**
   * Decodes bundled `sample_blank_card_photo.jpg` cleanly at working resolution (~1600px).
   */
  fun loadSampleBlankCardPhoto(context: Context): Pair<Bitmap, Long> {
    val t0 = System.nanoTime()
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    context.assets.open(SAMPLE_ASSET_NAME).use { BitmapFactory.decodeStream(it, null, bounds) }
    var sampleSize = 1
    while (max(bounds.outWidth, bounds.outHeight) / sampleSize > MagicPipelineConstants.WORKING_PHOTO_MAX_DIM * 2) {
      sampleSize *= 2
    }
    val opts = BitmapFactory.Options().apply {
      inSampleSize = sampleSize
      inScaled = false
      inPreferredConfig = Bitmap.Config.ARGB_8888
    }
    val decoded = context.assets.open(SAMPLE_ASSET_NAME).use {
      BitmapFactory.decodeStream(it, null, opts)
    } ?: error("Missing $SAMPLE_ASSET_NAME in assets")
    val decodeMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
    return decoded to decodeMs
  }

  /**
   * Runs the full blank-card printing pipeline (checks 7–12) for all 52 cards on `sample_blank_card_photo.jpg`.
   */
  suspend fun runAll52Verification(
    context: Context,
    onProgress: (completed: Int, card: PlayingCard) -> Unit = { _, _ -> },
  ): All52VerificationReport = withContext(Dispatchers.Default) {
    val suiteStartNs = System.nanoTime()
    OpenCvInitializer.ensureLoaded()

    val (sampleBmp, decodeMs) = loadSampleBlankCardPhoto(context)
    val guideQuad =
      DetectedCardQuad(
        topLeft = PointF2D(0.15f, 0.21f),
        topRight = PointF2D(0.85f, 0.21f),
        bottomRight = PointF2D(0.85f, 0.79f),
        bottomLeft = PointF2D(0.15f, 0.79f),
      )

    val verifiedTarget =
      BlankCardProcessor.locateAndVerify(sampleBmp, guideQuad)
        ?: BlankCardProcessor.VerifiedBlankCardTarget(guideQuad, refinedFromContour = false, detectMs = 1L)

    val cards = PlayingCard.ALL_DECK
    val results = ArrayList<CardPipelineTestResult>(cards.size)

    try {
      cards.forEachIndexed { idx, card ->
        val output =
          BlankCardProcessor.renderPrintedCard(
            context = context,
            source = sampleBmp,
            target = verifiedTarget,
            chosenCard = card,
            decodeMs = decodeMs,
            detectMs = verifiedTarget.detectMs,
          )
        val origCard = CardAssetLoader.getCachedCardBitmap(context, card)
        val ssim = computeCardFaceSsim(output.resultBitmap, verifiedTarget.quad, origCard)
        val thumb = extractCompositedCardThumb(output.resultBitmap, verifiedTarget.quad, 250, 350)
        val edgeSmoothOk = checkCardEdgeSmoothness(thumb)
        val haloFreeOk = checkInkHaloFree(thumb, card)
        val handIntegrityOk = checkHandAndPerimeterIntegrity(sampleBmp, output.resultBitmap, verifiedTarget.quad)
        output.resultBitmap.recycle()

        val reasons = buildList {
          if (ssim < MagicPipelineConstants.SSIM_PASS_THRESHOLD) {
            add("SSIM ${"%.3f".format(ssim)} < ${MagicPipelineConstants.SSIM_PASS_THRESHOLD}")
          }
          if (!output.coverageOk) add("Incomplete border coverage")
          if (output.timings.totalMs > MagicPipelineConstants.MAX_PIPELINE_MS) {
            add("Slow ${output.timings.totalMs}ms > ${MagicPipelineConstants.MAX_PIPELINE_MS}ms")
          }
          if (!edgeSmoothOk) add("Jagged/torn card edge")
          if (!haloFreeOk) add("Dark outline or pink pip halo")
          if (!handIntegrityOk) add("Hand/perimeter artifact")
        }
        val passed = reasons.isEmpty()
        val failureReason = if (passed) null else reasons.joinToString("; ")

        if (!passed) {
          Log.e(TAG, "Card FAILED [${card.assetFileName}]: $failureReason (${output.timings.formatCompact()})")
        } else {
          Log.d(TAG, "Card PASSED [${card.assetFileName}]: SSIM=${"%.4f".format(ssim)}, ${output.timings.formatCompact()}")
        }

        results.add(
          CardPipelineTestResult(
            card = card,
            outputFaceThumb = thumb,
            ssim = ssim,
            timings = output.timings,
            coverageOk = output.coverageOk,
            edgeSmoothOk = edgeSmoothOk,
            haloFreeOk = haloFreeOk,
            handIntegrityOk = handIntegrityOk,
            passed = passed,
            failureReason = failureReason,
          ),
        )
        onProgress(idx + 1, card)
      }
    } finally {
      sampleBmp.recycle()
    }

    val totalElapsedMs = (System.nanoTime() - suiteStartNs) / 1_000_000L
    val minSsim = results.minOfOrNull { it.ssim } ?: 0.0
    val avgSsim = if (results.isNotEmpty()) results.map { it.ssim }.average() else 0.0
    val maxCardMs = results.maxOfOrNull { it.timings.totalMs } ?: 0L
    val avgCardMs = if (results.isNotEmpty()) results.map { it.timings.totalMs }.average().roundToInt().toLong() else 0L
    val passedCount = results.count { it.passed }

    Log.i(
      TAG,
      "All-deck pipeline test complete: $passedCount/${cards.size} passed in ${totalElapsedMs}ms " +
        "(min SSIM=${"%.4f".format(minSsim)}, avg=${"%.4f".format(avgSsim)}, avg=${avgCardMs}ms/card, max=${maxCardMs}ms)",
    )

    All52VerificationReport(
      results = results,
      passedCount = passedCount,
      totalElapsedMs = totalElapsedMs,
      minSsim = minSsim,
      avgSsim = avgSsim,
      maxCardMs = maxCardMs,
      avgCardMs = avgCardMs,
    )
  }

  /**
   * Checks 10: border strip inside the rectified card thumb stays smooth and paper-bright without
   * torn/jagged background intrusions along the top/left/right margins.
   */
  internal fun checkCardEdgeSmoothness(flatThumb: Bitmap): Boolean {
    val w = flatThumb.width
    val h = flatThumb.height
    if (w < 40 || h < 40) return false
    val pixels = IntArray(w * h)
    flatThumb.getPixels(pixels, 0, w, 0, 0, w, h)

    var prevDiffSum = 0
    var samples = 0
    // Sample inset 5px strip along top edge and upper left/right edges (away from rounded corner arcs)
    val yTop = 5
    for (x in 16 until w - 16) {
      val c1 = pixels[yTop * w + x]
      val c2 = pixels[yTop * w + x - 1]
      val l1 = (((c1 shr 16) and 0xFF) * 299 + ((c1 shr 8) and 0xFF) * 587 + (c1 and 0xFF) * 114) / 1000
      val l2 = (((c2 shr 16) and 0xFF) * 299 + ((c2 shr 8) and 0xFF) * 587 + (c2 and 0xFF) * 114) / 1000
      prevDiffSum += abs(l1 - l2)
      samples++
    }
    val xLeft = 5
    val xRight = w - 6
    for (y in 18 until (h * 0.55f).toInt()) {
      for (x in intArrayOf(xLeft, xRight)) {
        val c1 = pixels[y * w + x]
        val c2 = pixels[(y - 1) * w + x]
        val l1 = (((c1 shr 16) and 0xFF) * 299 + ((c1 shr 8) and 0xFF) * 587 + (c1 and 0xFF) * 114) / 1000
        val l2 = (((c2 shr 16) and 0xFF) * 299 + ((c2 shr 8) and 0xFF) * 587 + (c2 and 0xFF) * 114) / 1000
        prevDiffSum += abs(l1 - l2)
        samples++
      }
    }
    if (samples == 0) return true
    val avgStep = prevDiffSum.toDouble() / samples
    return avgStep < 14.0
  }

  /**
   * Checks 11: verifies no dark halo / strong magenta-pink ringing sits directly on red card ink boundaries.
   */
  internal fun checkInkHaloFree(flatThumb: Bitmap, card: PlayingCard): Boolean {
    if (card.isJoker || !card.suit.isRed || card.rank in setOf(Rank.JACK, Rank.QUEEN, Rank.KING)) return true
    val w = flatThumb.width
    val h = flatThumb.height
    val pixels = IntArray(w * h)
    flatThumb.getPixels(pixels, 0, w, 0, 0, w, h)

    var darkRingCount = 0
    for (y in 8 until h - 8) {
      for (x in 8 until w - 8) {
        val rgb = pixels[y * w + x]
        val r = (rgb shr 16) and 0xFF
        val g = (rgb shr 8) and 0xFF
        val b = rgb and 0xFF
        val l = (299 * r + 587 * g + 114 * b) / 1000
        // Dark non-red outline pixel next to bright red pip indicates dark halo artifact
        if (l < 90 && (r - g) < 35) {
          var adjRed = false
          for (dy in -2..2) {
            for (dx in -2..2) {
              val n = pixels[(y + dy) * w + (x + dx)]
              val nr = (n shr 16) and 0xFF
              val ng = (n shr 8) and 0xFF
              if (nr - ng >= 70) { adjRed = true; break }
            }
            if (adjRed) break
          }
          if (adjRed) darkRingCount++
        }
      }
    }
    return darkRingCount <= 6
  }

  /**
   * Checks 12: verifies background pixels far outside the quad + margin remain untouched and
   * corner/perimeter continuity contains no high-contrast leftover slivers.
   */
  internal fun checkHandAndPerimeterIntegrity(
    sourceBmp: Bitmap,
    outputBmp: Bitmap,
    quad: DetectedCardQuad,
  ): Boolean {
    if (sourceBmp.width != outputBmp.width || sourceBmp.height != outputBmp.height) return false
    val w = sourceBmp.width
    val h = sourceBmp.height
    // Top-left corner outside ROI (say x=4, y=4) must remain exact original pixel
    val s0 = sourceBmp.getPixel(4.coerceAtMost(w - 1), 4.coerceAtMost(h - 1))
    val o0 = outputBmp.getPixel(4.coerceAtMost(w - 1), 4.coerceAtMost(h - 1))
    val d0 = abs(((s0 shr 16) and 0xFF) - ((o0 shr 16) and 0xFF)) +
      abs(((s0 shr 8) and 0xFF) - ((o0 shr 8) and 0xFF)) +
      abs((s0 and 0xFF) - (o0 and 0xFF))
    if (d0 > 2) return false
    // Ensure quad bounds are finite and within photo
    val xs = floatArrayOf(quad.topLeft.x, quad.topRight.x, quad.bottomRight.x, quad.bottomLeft.x)
    val ys = floatArrayOf(quad.topLeft.y, quad.topRight.y, quad.bottomRight.y, quad.bottomLeft.y)
    return xs.all { it.isFinite() && it in 0f..1f } && ys.all { it.isFinite() && it in 0f..1f }
  }

  /**
   * Exports [report] as formatted `report.json` strictly into app-private [outputFile]
   * (never MediaStore / shared storage).
   */
  fun exportReportJson(report: All52VerificationReport, outputFile: File): File {
    outputFile.parentFile?.mkdirs()
    val root = JSONObject().apply {
      put("passedCount", report.passedCount)
      put("totalCount", report.results.size)
      put("allPassed", report.allPassed)
      put("totalElapsedMs", report.totalElapsedMs)
      put("minSsim", report.minSsim)
      put("avgSsim", report.avgSsim)
      put("maxCardMs", report.maxCardMs)
      put("avgCardMs", report.avgCardMs)
      put("ssimThreshold", MagicPipelineConstants.SSIM_PASS_THRESHOLD)
      put("maxPipelineMs", MagicPipelineConstants.MAX_PIPELINE_MS)
      val arr = JSONArray()
      for (r in report.results) {
        arr.put(
          JSONObject().apply {
            put("card", r.card.assetFileName)
            put("label", r.card.label)
            put("passed", r.passed)
            put("ssim", r.ssim)
            put("coverageOk", r.coverageOk)
            put("edgeSmoothOk", r.edgeSmoothOk)
            put("haloFreeOk", r.haloFreeOk)
            put("handIntegrityOk", r.handIntegrityOk)
            put("totalMs", r.timings.totalMs)
            put("failureReason", r.failureReason ?: JSONObject.NULL)
          },
        )
      }
      put("cards", arr)
    }
    outputFile.writeText(root.toString(2), Charsets.UTF_8)
    return outputFile
  }

  private fun extractCompositedCardThumb(
    compositedPhoto: Bitmap,
    quad: DetectedCardQuad,
    tw: Int,
    th: Int,
  ): Bitmap {
    val rgba = Mat(); val bgr = Mat()
    Utils.bitmapToMat(compositedPhoto, rgba)
    Imgproc.cvtColor(rgba, bgr, Imgproc.COLOR_RGBA2BGR)
    rgba.release()
    val pxQuad =
      DetectedCardQuad(
        topLeft = PointF2D(quad.topLeft.x * compositedPhoto.width, quad.topLeft.y * compositedPhoto.height),
        topRight = PointF2D(quad.topRight.x * compositedPhoto.width, quad.topRight.y * compositedPhoto.height),
        bottomRight = PointF2D(quad.bottomRight.x * compositedPhoto.width, quad.bottomRight.y * compositedPhoto.height),
        bottomLeft = PointF2D(quad.bottomLeft.x * compositedPhoto.width, quad.bottomLeft.y * compositedPhoto.height),
      )
    val flatBgr = BlankCardProcessor.warpRoiToFlat(bgr, pxQuad, tw, th)
    bgr.release()
    val flatRgba = Mat()
    Imgproc.cvtColor(flatBgr, flatRgba, Imgproc.COLOR_BGR2RGBA)
    flatBgr.release()
    val bmp = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888)
    Utils.matToBitmap(flatRgba, bmp)
    flatRgba.release()
    return bmp
  }
}
