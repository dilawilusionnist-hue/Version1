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
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Rect
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc

/**
 * Runs the full Ace of Diamonds replacement pipeline across all 52 Bicycle cards on the
 * bundled sample Ace of Diamonds photo, computes structural similarity (SSIM) comparing each
 * composited output card face against the original card asset, and logs any failures.
 */
object PipelineVerifier {

  private const val TAG = "PipelineVerifier"
  const val SAMPLE_ASSET_NAME = "sample_ace_photo.jpg"

  data class CardPipelineTestResult(
    val card: PlayingCard,
    val outputFaceThumb: Bitmap,
    val ssim: Double,
    val timings: PipelineTimings,
    val uncoveredOldRedPixels: Int,
    val passed: Boolean,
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
    val allPassed: Boolean get() = results.size == 52 && passedCount == 52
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
    val outFlatBgr = AceOfDiamondsProcessor.warpRoiToFlat(outBgr, pxQuad, ew, eh)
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

    // t1 = 2 * mu1Mu2 + c1; t2 = 2 * sigma12 + c2
    val t1 = Mat(); val t2 = Mat(); val num = Mat()
    Core.addWeighted(mu1Mu2, 2.0, mu1Mu2, 0.0, c1, t1)
    Core.addWeighted(sigma12, 2.0, sigma12, 0.0, c2, t2)
    Core.multiply(t1, t2, num)

    // t3 = mu1Sq + mu2Sq + c1; t4 = sigma1Sq + sigma2Sq + c2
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
   * Decodes bundled sample_ace_photo.jpg cleanly at working resolution (~1600px).
   */
  fun loadSampleAcePhoto(context: Context): Pair<Bitmap, Long> {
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
   * Runs the full replacement pipeline for all 52 cards on sample_ace_photo.jpg.
   */
  suspend fun runAll52Verification(
    context: Context,
    onProgress: (completed: Int, card: PlayingCard) -> Unit = { _, _ -> },
  ): All52VerificationReport = withContext(Dispatchers.Default) {
    val suiteStartNs = System.nanoTime()
    OpenCvInitializer.ensureLoaded()

    val (sampleBmp, decodeMs) = loadSampleAcePhoto(context)
    val guideQuad =
      DetectedCardQuad(
        topLeft = PointF2D(0.18f, 0.17f),
        topRight = PointF2D(0.82f, 0.17f),
        bottomRight = PointF2D(0.82f, 0.84f),
        bottomLeft = PointF2D(0.18f, 0.84f),
      )

    val verifiedTarget =
      AceOfDiamondsProcessor.locateAndVerify(sampleBmp, guideQuad)
        ?: AceOfDiamondsProcessor.VerifiedAceTarget(guideQuad, refinedFromContour = false, detectMs = 1L)

    val cards = Suit.entries.flatMap { suit -> Rank.entries.map { rank -> PlayingCard(suit, rank) } }
    val results = ArrayList<CardPipelineTestResult>(52)

    try {
      cards.forEachIndexed { idx, card ->
        val output =
          AceOfDiamondsProcessor.renderReplacement(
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
        output.resultBitmap.recycle()

        val passed =
          ssim >= MagicPipelineConstants.SSIM_PASS_THRESHOLD &&
            output.uncoveredOldRedPixels == 0 &&
            output.timings.totalMs <= MagicPipelineConstants.MAX_PIPELINE_MS

        if (!passed) {
          Log.e(
            TAG,
            "Card FAILED [${card.assetFileName}]: SSIM=${"%.4f".format(ssim)} " +
              "(min ${MagicPipelineConstants.SSIM_PASS_THRESHOLD}), " +
              "uncoveredRed=${output.uncoveredOldRedPixels}, totalMs=${output.timings.totalMs}",
          )
        } else {
          Log.d(
            TAG,
            "Card PASSED [${card.assetFileName}]: SSIM=${"%.4f".format(ssim)}, " +
              "${output.timings.formatCompact()}",
          )
        }

        results.add(
          CardPipelineTestResult(
            card = card,
            outputFaceThumb = thumb,
            ssim = ssim,
            timings = output.timings,
            uncoveredOldRedPixels = output.uncoveredOldRedPixels,
            passed = passed,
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
      "All-52 pipeline test complete: $passedCount/52 passed in ${totalElapsedMs}ms " +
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
    val flatBgr = AceOfDiamondsProcessor.warpRoiToFlat(bgr, pxQuad, tw, th)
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
