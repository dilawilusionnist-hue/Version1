package com.example.magic

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect as AndroidRect
import android.util.Log
import androidx.core.graphics.scale
import com.example.model.DetectedCardQuad
import com.example.model.PipelineTimings
import com.example.model.PlayingCard
import com.example.model.PointF2D
import com.example.model.ProcessingProgressStage
import java.io.File
import java.io.FileOutputStream
import java.util.Arrays
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfDouble
import org.opencv.core.MatOfPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Rect
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc

/**
 * High-speed blank-white-card printing & realistic compositing pipeline:
 * 1) Multi-cue 4-corner detection (luminance + per-channel B/G/R Canny, averaged 5-frame preview
 *    seed, 4-edge RANSAC line fit & intersection, convexity + ~90° + 5:7 geometry check) +
 *    uniform blank-white cardstock verification (no printed card face).
 * 2) Smooth illumination map extracted directly from the real blank card via 2-pass robust 2D
 *    quadratic surface + broad median/Gaussian clamp (excluding finger pixels).
 * 3) Chosen Bicycle asset has its white border & rounded corners cropped away, keeping ONLY printed
 *    content (indices + pips + artwork) placed on pure white (255) with real-card margins, matched
 *    to photo color temperature/contrast & blur, then MULTIPLIED onto the illumination map
 *    (`paper_illumination_map * new_ink_layer`) with deterministic luminance-only paper grain (40%
 *    inside ink). Warped back with a SINGLE `warpPerspective`.
 * 4) Analytical 4x-supersampled geometric rounded-rect mask (`3.5%` radius, 1 px inset, 1 px feather),
 *    subtle contact shadow under card, and thin 1 px thickness edge line.
 * 5) Combined occluder mask (flat-card Lab distance border-connected mask + MediaPipe 15 px quad-
 *    clamped hand mask, grown 1 px, near-binary + 1 px feather) + soft finger shadow (6-10 px blur,
 *    20-30% opacity) + pixel-exact fingers strictly in front.
 */
object BlankCardProcessor {

  private const val TAG = "BlankCardPipeline"
  const val FLAT_W = MagicPipelineConstants.FLAT_CARD_W
  const val FLAT_H = MagicPipelineConstants.FLAT_CARD_H
  private const val FIXED_GRAIN_SEED = 0x5EED42A913572468L

  private val cardStockCache = ConcurrentHashMap<String, FloatArray>(52)

  internal class RoiWorkBuffers {
    val roiRgba = Mat()
    val roiBgr = Mat()
    val flatBlankBgr = Mat()
    val flatIllumBgr = Mat()
    val workInkBgr = Mat()
    val unsharpBlur = Mat()
    val printedFlatBgr = Mat()
    val warpedPrintedRoi = Mat()
    val warpedMask = Mat()
    val warpedOuterMask = Mat()
    val roiOutRgba = Mat()
    val lutMat = Mat(1, 256, CvType.CV_8UC3)

    var roiOrigBytes = ByteArray(0)
    var flatInkBytes = ByteArray(0)
    var flatIllumBytes = ByteArray(0)
    var printedFlatBytes = ByteArray(0)
    var warpedPrintedBytes = ByteArray(0)
    var cardMaskBytes = ByteArray(0)
    var outerMaskBytes = ByteArray(0)
    var outBgrBytes = ByteArray(0)
    var outRgbaInts = IntArray(0)

    fun ensureExactByteBuf(buf: ByteArray, needed: Int): ByteArray =
      if (buf.size == needed) buf else ByteArray(needed)

    fun ensureIntBuf(buf: IntArray, needed: Int): IntArray =
      if (buf.size >= needed) buf else IntArray(needed)
  }

  private val threadPool = ThreadLocal.withInitial { RoiWorkBuffers() }

  data class VerifiedBlankCardTarget(
    val quad: DetectedCardQuad,
    val refinedFromContour: Boolean,
    val detectMs: Long = 0L,
    val edgeConfidence: Float = 1f,
    val previewSeedQuad: DetectedCardQuad? = null,
    val realRefQuad: DetectedCardQuad = quad,
    val maskProvenance: String = "analytical_quad_only",
    val reconstructedFromPartialEdges: Boolean = false,
  )

  data class LocateOutcome(
    val target: VerifiedBlankCardTarget? = null,
    val lowEdgeConfidence: Boolean = false,
    val failureReason: String? = null,
    val failureTip: String? = null,
    val failingStage: String? = null,
    val softAdvisory: String? = null,
    val fallbackQuad: DetectedCardQuad? = null,
  )

  data class PrintedCardOutput(
    val resultBitmap: Bitmap,
    val timings: PipelineTimings,
    val coverageOk: Boolean = true,
    val handPreserved: Boolean = true,
    val reviewPassed: Boolean = coverageOk && handPreserved,
    val failureReason: String? = null,
    val review: CardRenderReview.ReviewMetrics? = null,
    val realismReport: RealismReport? = null,
  )

  data class FittedLine2D(
    val nx: Float,
    val ny: Float,
    val d: Float,
    val inlierCount: Int,
    val totalSamples: Int,
  ) {
    val confidence: Float get() = if (totalSamples > 0) inlierCount.toFloat() / totalSamples else 0f
  }

  data class EdgeSamplePoint(
    val x: Float,
    val y: Float,
    val weight: Float = 1f,
  )

  fun locateAndVerify(
    source: Bitmap,
    guideQuad: DetectedCardQuad,
    previewQuad: DetectedCardQuad? = null,
    mode: DetectionMode = DetectionMode.CLASSIC,
  ): VerifiedBlankCardTarget? =
    locateAndVerifyDetailed(source, guideQuad, previewQuad, mode).target

  fun locateAndVerifyDetailed(
    source: Bitmap,
    guideQuad: DetectedCardQuad,
    previewQuad: DetectedCardQuad? = null,
    mode: DetectionMode = DetectionMode.CLASSIC,
  ): LocateOutcome {
    val t0Ns = System.nanoTime()
    if (source.width < 64 || source.height < 64) return LocateOutcome()
    if (!OpenCvInitializer.ensureLoaded()) {
      if (!PureJvmCvHelper.isRobolectric()) return LocateOutcome()
      val detectedQuad =
        PureJvmCvHelper.locateCardQuadPure(source, previewQuad ?: guideQuad, isJoker = false)
          ?: return LocateOutcome(
            failureReason = "Blank card not detected",
            failingStage = "card_not_detected",
            fallbackQuad = previewQuad ?: guideQuad,
          )
      var lumaSum = 0.0
      var sampleCnt = 0
      val sw = source.width
      val sh = source.height
      for (gy in 1..5) {
        val v = gy / 6f
        for (gx in 1..5) {
          val u = gx / 6f
          val tx = detectedQuad.topLeft.x * (1f - u) + detectedQuad.topRight.x * u
          val ty = detectedQuad.topLeft.y * (1f - u) + detectedQuad.topRight.y * u
          val bx = detectedQuad.bottomLeft.x * (1f - u) + detectedQuad.bottomRight.x * u
          val by = detectedQuad.bottomLeft.y * (1f - u) + detectedQuad.bottomRight.y * u
          val px = ((tx * (1f - v) + bx * v) * sw).toInt().coerceIn(0, sw - 1)
          val py = ((ty * (1f - v) + by * v) * sh).toInt().coerceIn(0, sh - 1)
          val c = source.getPixel(px, py)
          val r = (c ushr 16) and 0xFF
          val g = (c ushr 8) and 0xFF
          val b = c and 0xFF
          lumaSum += 0.299 * r + 0.587 * g + 0.114 * b
          sampleCnt++
        }
      }
      if (sampleCnt > 0 && (lumaSum / sampleCnt) < 72.0) {
        return LocateOutcome(
          failureReason = "Blank card not detected",
          failingStage = "card_not_detected",
          fallbackQuad = detectedQuad,
        )
      }
      val dtMs = ((System.nanoTime() - t0Ns) / 1_000_000L).coerceAtLeast(1L)
      return LocateOutcome(
        target = VerifiedBlankCardTarget(
          quad = detectedQuad,
          refinedFromContour = true,
          detectMs = dtMs,
          edgeConfidence = 0.85f,
          previewSeedQuad = previewQuad,
          realRefQuad = detectedQuad,
        ),
      )
    }

    return locateInsideGuideRoi(
      source = source,
      guideQuad = guideQuad,
      previewQuad = previewQuad,
      mode = mode,
      t0Ns = t0Ns,
    )
  }

  private fun locateInsideGuideRoi(
    source: Bitmap,
    guideQuad: DetectedCardQuad,
    previewQuad: DetectedCardQuad?,
    mode: DetectionMode,
    t0Ns: Long,
  ): LocateOutcome {
    val roiBounds = computeRoiBounds(source.width, source.height, guideQuad)
    val roiBitmap = Bitmap.createBitmap(source, roiBounds.left, roiBounds.top, roiBounds.width(), roiBounds.height())
    val roiRgba = Mat()
    val roiBgr = Mat()
    Utils.bitmapToMat(roiBitmap, roiRgba)
    roiBitmap.recycle()
    Imgproc.cvtColor(roiRgba, roiBgr, Imgproc.COLOR_RGBA2BGR)
    roiRgba.release()

    try {
      val localGuide = toRoiQuad(guideQuad, roiBounds, source.width, source.height)
      val localPreview =
        previewQuad?.let { toRoiQuad(it, roiBounds, source.width, source.height) }
          ?.takeIf { validateQuadGeometryAgainstGuide(it, localGuide) }

      val detection = refineCardQuadWithMultiCueRansac(roiBgr, localGuide, localPreview)
      val vw = MagicPipelineConstants.VERIFY_FLAT_W
      val vh = MagicPipelineConstants.VERIFY_FLAT_H

      val candidates = ArrayList<Pair<DetectedCardQuad, Boolean>>(3)
      detection.ransacQuad?.let { candidates.add(it to true) }
      localPreview?.let { candidates.add(it to false) }
      candidates.add(localGuide to false)

      var lastUniformity: LiveCardAnalyzer.BlankCardUniformityResult? = null
      for ((candLocal, isRefined) in candidates) {
        if (!validateQuadGeometryAgainstGuide(candLocal, localGuide, mode)) continue
        if (!isRefined && localPreview == null && detection.edgeConfidence < MagicPipelineConstants.CLASSIC_LOW_CONFIDENCE_EDGE_THRESHOLD) {
          continue
        }
        val warped = warpRoiToFlat(roiBgr, candLocal, vw, vh)
        try {
          val flatBytes = ByteArray(vw * vh * 3)
          warped.get(0, 0, flatBytes)
          val blankCheck =
            LiveCardAnalyzer.evaluateBlankWhiteFaceBgr(
              flatBgr = flatBytes,
              fw = vw,
              fh = vh,
              minWhiteLuma = MagicPipelineConstants.CLASSIC_MIN_CARD_WHITE_LUMA,
              mode = mode,
            )
          lastUniformity = blankCheck
          if (blankCheck.isBlankWhiteCard) {
            val softAdvisory =
              if (mode == DetectionMode.ENHANCED) {
                when {
                  detection.maxEdgeCurvatureFrac > MagicPipelineConstants.MAX_BORDER_CURVE_DEV_FRAC -> "Card slightly curved"
                  blankCheck.softWarningStage == "glare_hotspot" -> "Glare noticed"
                  blankCheck.softWarningStage == "large_stain" -> "Minor mark noticed"
                  else -> null
                }
              } else {
                null
              }
            val globalQuad = toGlobalNormalizedQuad(candLocal, roiBounds, source.width, source.height)
            val globalRefQuad =
              detection.realCardRefQuad?.let { toGlobalNormalizedQuad(it, roiBounds, source.width, source.height) } ?: globalQuad
            val detectMs = ((System.nanoTime() - t0Ns) / 1_000_000L).coerceAtLeast(1L)
            return LocateOutcome(
              target = VerifiedBlankCardTarget(
                quad = globalQuad,
                refinedFromContour = isRefined,
                detectMs = detectMs,
                edgeConfidence = detection.edgeConfidence,
                previewSeedQuad = previewQuad,
                realRefQuad = globalRefQuad,
                maskProvenance = "analytical_quad_only",
                reconstructedFromPartialEdges = detection.reconstructedFromPartialEdges,
              ),
              lowEdgeConfidence = false,
              softAdvisory = softAdvisory,
            )
          }
        } finally {
          warped.release()
        }
      }

      val bestFallbackLocal = detection.ransacQuad ?: detection.realCardRefQuad ?: localPreview ?: localGuide
      val bestFallbackGlobal = toGlobalNormalizedQuad(bestFallbackLocal, roiBounds, source.width, source.height)

      if (detection.edgeConfidence < MagicPipelineConstants.CLASSIC_LOW_CONFIDENCE_EDGE_THRESHOLD) {
        val guideWarp = warpRoiToFlat(roiBgr, localPreview ?: localGuide, vw, vh)
        val guideUniformity =
          try {
            val bytes = ByteArray(vw * vh * 3)
            guideWarp.get(0, 0, bytes)
            LiveCardAnalyzer.evaluateBlankWhiteFaceBgr(
              flatBgr = bytes,
              fw = vw,
              fh = vh,
              minWhiteLuma = MagicPipelineConstants.CLASSIC_MIN_CARD_WHITE_LUMA,
              mode = mode,
            )
          } finally {
            guideWarp.release()
          }
        if (guideUniformity.isBlankWhiteCard) {
          Log.w(TAG, "Blank card rejected stage=low_edge_confidence edgeConf=${detection.edgeConfidence}")
          return LocateOutcome(
            target = null,
            lowEdgeConfidence = true,
            failingStage = "low_edge_confidence",
            fallbackQuad = bestFallbackGlobal,
          )
        }
        if (lastUniformity == null) lastUniformity = guideUniformity
      }

      val rejStage = lastUniformity?.failingStage ?: "card_not_detected"
      Log.w(TAG, "Blank card rejected stage=$rejStage")
      return LocateOutcome(
        target = null,
        lowEdgeConfidence = false,
        failureReason = lastUniformity?.failureReason,
        failureTip = lastUniformity?.failureTip,
        failingStage = rejStage,
        fallbackQuad = bestFallbackGlobal,
      )
    } finally {
      roiBgr.release()
    }
  }


  suspend fun renderPrintedCard(
    context: Context,
    source: Bitmap,
    target: VerifiedBlankCardTarget,
    chosenCard: PlayingCard,
    decodeMs: Long = 0L,
    detectMs: Long = target.detectMs,
    onStageChanged: ((ProcessingProgressStage) -> Unit)? = null,
    debugOutputDir: File? = null,
    recordDebugPack: Boolean = true,
  ): PrintedCardOutput {
    val outcome =
      UnifiedCardPipeline.render(
        context = context,
        source = source,
        quad = target.quad,
        realRefQuad = target.realRefQuad,
        previewSeedQuad = target.previewSeedQuad,
        chosenCard = chosenCard,
        mode = CardRenderMode.BLANK,
        jokerModel = null,
        decodeMs = decodeMs,
        detectMs = detectMs,
        debugOutputDir = debugOutputDir,
        recordDebugPack = recordDebugPack,
        onStageChanged = onStageChanged,
        allowWideReconstructedRatio = target.reconstructedFromPartialEdges,
      )
    val bmp =
      outcome.resultBitmap
        ?: outcome.candidateBitmapForDebug
        ?: source.copy(Bitmap.Config.ARGB_8888, true)
    return PrintedCardOutput(
      resultBitmap = bmp,
      timings = outcome.timings,
      coverageOk = outcome.passed,
      handPreserved = outcome.review.changedHandCorePixels == 0 && outcome.review.unprotectedSkinChangedPixels <= 16,
      reviewPassed = outcome.passed,
      failureReason = outcome.review.primaryFailure ?: outcome.realismReport?.failureSummary,
      review = outcome.review,
      realismReport = outcome.realismReport,
    )
  }

  internal fun matBgrToBitmap(bgr: Mat): Bitmap {
    val rgba = Mat()
    Imgproc.cvtColor(bgr, rgba, Imgproc.COLOR_BGR2RGBA)
    val bmp = Bitmap.createBitmap(bgr.cols(), bgr.rows(), Bitmap.Config.ARGB_8888)
    Utils.matToBitmap(rgba, bmp)
    rgba.release()
    return bmp
  }

  /**
   * Saves the debug PNGs strictly to the app's private directory (NEVER MediaStore gallery):
   * detected_quad.png, flat_card.png, illumination_map.png, occluder_mask.png, card_mask.png,
   * hand_mask_overlay.png, and final_result.png.
   */
  internal fun saveDebugArtifactImages(
    dir: File,
    sourceSnap: Bitmap,
    flatCardBmp: Bitmap,
    illumMapBmp: Bitmap,
    resultSnap: Bitmap,
    roiOccBytes: ByteArray,
    roiCardMaskBytes: ByteArray,
    roiRect: AndroidRect,
    quad: DetectedCardQuad,
  ) {
    val w = sourceSnap.width
    val h = sourceSnap.height

    // 1) detected_quad.png
    val quadRgba = Mat()
    Utils.bitmapToMat(sourceSnap, quadRgba)
    val pts =
      arrayOf(
        Point((quad.topLeft.x * w).toDouble(), (quad.topLeft.y * h).toDouble()),
        Point((quad.topRight.x * w).toDouble(), (quad.topRight.y * h).toDouble()),
        Point((quad.bottomRight.x * w).toDouble(), (quad.bottomRight.y * h).toDouble()),
        Point((quad.bottomLeft.x * w).toDouble(), (quad.bottomLeft.y * h).toDouble()),
      )
    val thickness = max(3, (max(w, h) / 360.0).roundToInt())
    for (i in 0 until 4) {
      Imgproc.line(quadRgba, pts[i], pts[(i + 1) % 4], Scalar(34.0, 197.0, 94.0, 255.0), thickness, Imgproc.LINE_AA)
    }
    for (p in pts) {
      Imgproc.circle(quadRgba, p, thickness * 2 + 2, Scalar(245.0, 158.0, 11.0, 255.0), -1, Imgproc.LINE_AA)
    }
    val quadBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    Utils.matToBitmap(quadRgba, quadBmp)
    quadRgba.release()
    saveBitmapPng(quadBmp, File(dir, "detected_quad.png"))
    quadBmp.recycle()

    // 2) flat_card.png
    saveBitmapPng(flatCardBmp, File(dir, "flat_card.png"))

    // 3) illumination_map.png
    saveBitmapPng(illumMapBmp, File(dir, "illumination_map.png"))

    // 4) occluder_mask.png + card_mask.png + hand_mask_overlay.png
    val occPixels = IntArray(w * h) { 0xFF000000.toInt() }
    val cardMaskPixels = IntArray(w * h) { 0xFF000000.toInt() }
    val overlayPixels = IntArray(w * h)
    sourceSnap.getPixels(overlayPixels, 0, w, 0, 0, w, h)
    val roiW = roiRect.width()
    val roiH = roiRect.height()
    if (roiOccBytes.size == roiW * roiH) {
      for (ry in 0 until roiH) {
        val py = roiRect.top + ry
        if (py !in 0 until h) continue
        val dstOff = py * w + roiRect.left
        val srcOff = ry * roiW
        for (rx in 0 until roiW) {
          val px = roiRect.left + rx
          if (px !in 0 until w) continue
          val v = roiOccBytes[srcOff + rx].toInt() and 0xFF
          occPixels[dstOff + rx] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
          if (roiCardMaskBytes.size == roiW * roiH) {
            val cv = roiCardMaskBytes[srcOff + rx].toInt() and 0xFF
            cardMaskPixels[dstOff + rx] = (0xFF shl 24) or (cv shl 16) or (cv shl 8) or cv
          }
          if (v > 0) {
            val a = (v / 255f) * 0.45f
            val baseC = overlayPixels[dstOff + rx]
            val r = (((baseC ushr 16) and 0xFF) * (1f - a) + 34f * a).roundToInt().coerceIn(0, 255)
            val g = (((baseC ushr 8) and 0xFF) * (1f - a) + 197f * a).roundToInt().coerceIn(0, 255)
            val b = ((baseC and 0xFF) * (1f - a) + 94f * a).roundToInt().coerceIn(0, 255)
            overlayPixels[dstOff + rx] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
          }
        }
      }
    }
    val occBmp = Bitmap.createBitmap(occPixels, w, h, Bitmap.Config.ARGB_8888)
    saveBitmapPng(occBmp, File(dir, "occluder_mask.png"))
    occBmp.recycle()

    val cardMaskBmp = Bitmap.createBitmap(cardMaskPixels, w, h, Bitmap.Config.ARGB_8888)
    saveBitmapPng(cardMaskBmp, File(dir, "card_mask.png"))
    cardMaskBmp.recycle()

    val overlayBmp = Bitmap.createBitmap(overlayPixels, w, h, Bitmap.Config.ARGB_8888)
    saveBitmapPng(overlayBmp, File(dir, "hand_mask_overlay.png"))
    overlayBmp.recycle()

    // 5) final_result.png
    saveBitmapPng(resultSnap, File(dir, "final_result.png"))
  }

  /**
   * Crops away the outer Bicycle white border & rounded corners (~2.6% inset), places only the
   * printed content (indices, pips, artwork) onto a pure white (255) flat 5:7 canvas with real
   * card margins, normalizes paper white cleanly without per-channel fringe jumps, downscales via
   * INTER_AREA, and applies NO unsharp mask or ink-spread Gaussian blur so pips remain crisp.
   */
  internal fun prepareCroppedInkLayerOnWhite(
    rawCard: Bitmap,
    assetKey: String,
    sceneStats: RoiSceneStats,
    targetW: Int,
    targetH: Int,
    pool: RoiWorkBuffers,
  ) {
    val rgba = Mat()
    val bgr = Mat()
    Utils.bitmapToMat(rawCard, rgba)
    Imgproc.cvtColor(rgba, bgr, Imgproc.COLOR_RGBA2BGR)
    rgba.release()

    val stock = cardStockCache.getOrPut(assetKey) { estimateCardStockColor(bgr) }
    val scaledMat = Mat()
    if (bgr.cols() == targetW && bgr.rows() == targetH) {
      bgr.copyTo(scaledMat)
    } else {
      Imgproc.resize(
        bgr,
        scaledMat,
        Size(targetW.toDouble(), targetH.toDouble()),
        0.0,
        0.0,
        Imgproc.INTER_AREA,
      )
    }
    bgr.release()

    val stockScaleB = 255f / stock[0].coerceIn(170f, 255f)
    val stockScaleG = 255f / stock[1].coerceIn(170f, 255f)
    val stockScaleR = 255f / stock[2].coerceIn(170f, 255f)

    val paperAvg = ((sceneStats.paperB + sceneStats.paperG + sceneStats.paperR) / 3.0).toFloat().coerceAtLeast(90f)
    val blackLift = ((sceneStats.shadowFloor.toFloat() / paperAvg) * 0.30f * 255f).coerceIn(6f, 30f)
    // Ambient-tinted black-lift so printed ink blacks pick up the exact scene lighting temperature
    val blackLiftB = (blackLift * (sceneStats.paperB.toFloat() / paperAvg).coerceIn(0.90f, 1.10f)).coerceIn(5f, 34f)
    val blackLiftG = (blackLift * (sceneStats.paperG.toFloat() / paperAvg).coerceIn(0.90f, 1.10f)).coerceIn(5f, 34f)
    val blackLiftR = (blackLift * (sceneStats.paperR.toFloat() / paperAvg).coerceIn(0.90f, 1.10f)).coerceIn(5f, 34f)

    val cropX = (targetW * MagicPipelineConstants.ASSET_BORDER_CROP_FRAC).roundToInt().coerceIn(3, targetW / 8)
    val cropY = (targetH * MagicPipelineConstants.ASSET_BORDER_CROP_FRAC).roundToInt().coerceIn(3, targetH / 8)
    val scaledBytes = pool.ensureExactByteBuf(pool.flatInkBytes, targetW * targetH * 3)
    pool.flatInkBytes = scaledBytes
    scaledMat.get(0, 0, scaledBytes)
    scaledMat.release()

    for (y in 0 until targetH) {
      val rowOff = y * targetW
      val inOuterBorderY = y < cropY || y >= targetH - cropY
      for (x in 0 until targetW) {
        val p = (rowOff + x) * 3
        if (inOuterBorderY || x < cropX || x >= targetW - cropX) {
          scaledBytes[p] = 255.toByte()
          scaledBytes[p + 1] = 255.toByte()
          scaledBytes[p + 2] = 255.toByte()
          continue
        }
        val b = scaledBytes[p].toInt() and 0xFF
        val g = scaledBytes[p + 1].toInt() and 0xFF
        val r = scaledBytes[p + 2].toInt() and 0xFF
        val minC = min(b, min(g, r))
        val spread = max(b, max(g, r)) - minC

        // Clean paper white preserves pure 255 with zero discontinuous per-channel step
        if (minC >= 244 && spread <= 14) {
          scaledBytes[p] = 255.toByte()
          scaledBytes[p + 1] = 255.toByte()
          scaledBytes[p + 2] = 255.toByte()
          continue
        }

        val nb = (b * stockScaleB).coerceIn(0f, 255f)
        val ng = (g * stockScaleG).coerceIn(0f, 255f)
        val nr = (r * stockScaleR).coerceIn(0f, 255f)
        val normMin = min(nb, min(ng, nr))
        val normSpread = max(nb, max(ng, nr)) - normMin
        // Remove faint Bicycle linen weave in near-white neutral paper regions while preserving crisp ink
        val isPureWhitePaper =
          if (MagicPipelineConstants.ENABLE_PAPER_TEXTURE_REMOVAL) {
            normMin >= 235f && normSpread <= 18f
          } else {
            normMin >= 242f && normSpread <= 20f
          }
        if (isPureWhitePaper) {
          scaledBytes[p] = 255.toByte()
          scaledBytes[p + 1] = 255.toByte()
          scaledBytes[p + 2] = 255.toByte()
        } else {
          // Softly compress pale neutral linen troughs (220..235) toward 255 white
          val weaveFade =
            if (MagicPipelineConstants.ENABLE_PAPER_TEXTURE_REMOVAL && normMin in 220f..235f && normSpread <= 16f) {
              ((normMin - 220f) / 15f).coerceIn(0f, 1f)
            } else {
              0f
            }
          val cb = nb + (255f - nb) * weaveFade
          val cg = ng + (255f - ng) * weaveFade
          val cr = nr + (255f - nr) * weaveFade
          // Ambient-tinted black-lift + scene illumination map supply matching ink temperature without harsh clipping
          val ob = (blackLiftB + (cb / 255f) * (255f - blackLiftB)).roundToInt().coerceIn(0, 255)
          val og = (blackLiftG + (cg / 255f) * (255f - blackLiftG)).roundToInt().coerceIn(0, 255)
          val or_ = (blackLiftR + (cr / 255f) * (255f - blackLiftR)).roundToInt().coerceIn(0, 255)
          scaledBytes[p] = ob.toByte()
          scaledBytes[p + 1] = og.toByte()
          scaledBytes[p + 2] = or_.toByte()
        }
      }
    }

    // Clean isolated 1px neutral grey scanner dust specks surrounded by white paper before multiply blend
    if (targetW >= 6 && targetH >= 6) {
      val cleaned = scaledBytes.copyOf()
      val interiorX0 = cropX.coerceAtLeast(1)
      val interiorX1 = (targetW - cropX - 1).coerceAtMost(targetW - 2)
      val interiorY0 = cropY.coerceAtLeast(1)
      val interiorY1 = (targetH - cropY - 1).coerceAtMost(targetH - 2)
      for (y in interiorY0..interiorY1) {
        val row = y * targetW
        for (x in interiorX0..interiorX1) {
          val p = (row + x) * 3
          val cb = scaledBytes[p].toInt() and 0xFF
          val cg = scaledBytes[p + 1].toInt() and 0xFF
          val cr = scaledBytes[p + 2].toInt() and 0xFF
          val cMin = min(cb, min(cg, cr))
          val cSpread = max(cb, max(cg, cr)) - cMin
          if (cMin in 196..252 && cSpread <= 18) {
            var whiteNeighbors = 0
            for (dy in -1..1) {
              val nRow = (y + dy) * targetW
              for (dx in -1..1) {
                if (dx == 0 && dy == 0) continue
                val np = (nRow + (x + dx)) * 3
                val nb = scaledBytes[np].toInt() and 0xFF
                val ng = scaledBytes[np + 1].toInt() and 0xFF
                val nr = scaledBytes[np + 2].toInt() and 0xFF
                if (min(nb, min(ng, nr)) >= 238) whiteNeighbors++
              }
            }
            if (whiteNeighbors >= 6) {
              cleaned[p] = 255.toByte()
              cleaned[p + 1] = 255.toByte()
              cleaned[p + 2] = 255.toByte()
            }
          }
        }
      }
      System.arraycopy(cleaned, 0, scaledBytes, 0, scaledBytes.size)
    }

    pool.workInkBgr.create(targetH, targetW, CvType.CV_8UC3)
    pool.workInkBgr.put(0, 0, scaledBytes)
  }

  internal data class BlankDefectCleanReport(
    val cleanedComponents: Int,
    val cleanedPixels: Int,
    val skippedLargeDefectCount: Int,
  )

  /**
   * Pure-Kotlin paper-preserving local inpainting for small specks, dark dust, and thin hairline
   * creases (<1.5% card width) on the flat blank card BEFORE illumination modeling & blending.
   * Large stains or occluded hand regions are never smudged.
   */
  internal fun cleanSmallBlankCardDefectsPure(
    flatBgr: ByteArray,
    w: Int,
    h: Int,
    handExcluded: BooleanArray? = null,
  ): BlankDefectCleanReport {
    val total = w * h
    if (w < 16 || h < 16 || flatBgr.size < total * 3) {
      return BlankDefectCleanReport(0, 0, 0)
    }

    val luma = IntArray(total)
    for (i in 0 until total) {
      val p = i * 3
      val b = flatBgr[p].toInt() and 0xFF
      val g = flatBgr[p + 1].toInt() and 0xFF
      val r = flatBgr[p + 2].toInt() and 0xFF
      luma[i] = (299 * r + 587 * g + 114 * b) / 1000
    }

    val suspect = BooleanArray(total)
    val marginX = (w * 0.02f).roundToInt().coerceAtLeast(3)
    val marginY = (h * 0.02f).roundToInt().coerceAtLeast(3)
    val ringR = (w * 0.025f).roundToInt().coerceIn(4, 10)
    val maxSpeckSpan = (w * MagicPipelineConstants.CREASE_SPECK_MAX_WIDTH_FRAC).roundToInt().coerceAtLeast(3)

    for (y in marginY until h - marginY) {
      val row = y * w
      val ry0 = max(marginY, y - ringR)
      val ry1 = min(h - marginY - 1, y + ringR)
      for (x in marginX until w - marginX) {
        val idx = row + x
        if (handExcluded != null && handExcluded[idx]) continue
        val cL = luma[idx]
        // Fast surrounding 4-point paper reference before full ring lookup
        val ref1 = luma[ry0 * w + x]
        val ref2 = luma[ry1 * w + x]
        val rx0 = max(marginX, x - ringR)
        val rx1 = min(w - marginX - 1, x + ringR)
        val ref3 = luma[row + rx0]
        val ref4 = luma[row + rx1]
        val localEst = (max(ref1, ref2) + max(ref3, ref4)) / 2
        if (localEst >= 115 && localEst - cL >= 20) {
          suspect[idx] = true
        }
      }
    }

    val visited = BooleanArray(total)
    val queue = IntArray(total)
    val origCopy = flatBgr.copyOf()
    var cleanedComponents = 0
    var cleanedPixels = 0
    var skippedLarge = 0

    for (start in 0 until total) {
      if (!suspect[start] || visited[start]) continue
      var qh = 0
      var qt = 0
      queue[qt++] = start
      visited[start] = true
      var minX = start % w; var maxX = minX
      var minY = start / w; var maxY = minY
      while (qh < qt) {
        val cur = queue[qh++]
        val cx = cur % w; val cy = cur / w
        if (cx < minX) minX = cx; if (cx > maxX) maxX = cx
        if (cy < minY) minY = cy; if (cy > maxY) maxY = cy
        if (cx > 0 && suspect[cur - 1] && !visited[cur - 1]) { visited[cur - 1] = true; queue[qt++] = cur - 1 }
        if (cx + 1 < w && suspect[cur + 1] && !visited[cur + 1]) { visited[cur + 1] = true; queue[qt++] = cur + 1 }
        if (cy > 0 && suspect[cur - w] && !visited[cur - w]) { visited[cur - w] = true; queue[qt++] = cur - w }
        if (cy + 1 < h && suspect[cur + w] && !visited[cur + w]) { visited[cur + w] = true; queue[qt++] = cur + w }
      }
      val spanW = maxX - minX + 1
      val spanH = maxY - minY + 1
      val minSpan = min(spanW, spanH)
      val maxAreaSmall = (total * 0.008).roundToInt().coerceAtLeast(16)
      val isCleanableSmallOrCrease =
        qt <= maxAreaSmall && (max(spanW, spanH) <= maxSpeckSpan || minSpan <= 3)
      if (!isCleanableSmallOrCrease) {
        skippedLarge++
        continue
      }

      cleanedComponents++
      val sampleR = max(4, min(8, ringR))
      for (i in 0 until qt) {
        val cur = queue[i]
        val cx = cur % w
        val cy = cur / w
        var sumB = 0.0; var sumG = 0.0; var sumR = 0.0; var wSum = 0.0
        val sy0 = max(0, cy - sampleR); val sy1 = min(h - 1, cy + sampleR)
        val sx0 = max(0, cx - sampleR); val sx1 = min(w - 1, cx + sampleR)
        for (ny in sy0..sy1) {
          val nRow = ny * w
          for (nx in sx0..sx1) {
            val nIdx = nRow + nx
            if (suspect[nIdx] || (handExcluded != null && handExcluded[nIdx])) continue
            val d2 = ((nx - cx) * (nx - cx) + (ny - cy) * (ny - cy)).toDouble().coerceAtLeast(1.0)
            val wt = 1.0 / d2
            val np = nIdx * 3
            sumB += (origCopy[np].toInt() and 0xFF) * wt
            sumG += (origCopy[np + 1].toInt() and 0xFF) * wt
            sumR += (origCopy[np + 2].toInt() and 0xFF) * wt
            wSum += wt
          }
        }
        if (wSum > 0.0) {
          val cp = cur * 3
          flatBgr[cp] = (sumB / wSum).roundToInt().coerceIn(0, 255).toByte()
          flatBgr[cp + 1] = (sumG / wSum).roundToInt().coerceIn(0, 255).toByte()
          flatBgr[cp + 2] = (sumR / wSum).roundToInt().coerceIn(0, 255).toByte()
          cleanedPixels++
        }
      }
    }
    return BlankDefectCleanReport(cleanedComponents, cleanedPixels, skippedLarge)
  }

  /**
   * Pure-Kotlin multiply blend (`paper_illumination_map * new_ink_layer / 255`) combined with
   * optional real blank-card micro-texture show-through and deterministic fixed-seed luminance-only
   * paper grain (attenuated to 40% inside printed ink).
   */
  internal fun multiplyBlendWithDeterministicGrain(
    inkLayerBgr: ByteArray,
    illumMapBgr: ByteArray,
    outPrintedBgr: ByteArray,
    width: Int,
    height: Int,
    noiseSigma: Double,
    seed: Long = FIXED_GRAIN_SEED,
    realBlankBgr: ByteArray? = null,
  ) {
    var rng = seed xor 0x6E3779B97F4A7C15L
    val inkScale = MagicPipelineConstants.GRAIN_INK_SCALE
    val sigmaF = noiseSigma.toFloat().coerceAtLeast(0f)
    val hasRealTexture = realBlankBgr != null && realBlankBgr.size == inkLayerBgr.size
    val showThroughFrac = MagicPipelineConstants.PAPER_GRAIN_SHOWTHROUGH_FRAC
    val total = width * height

    for (idx in 0 until total) {
      val p = idx * 3
      val ib = inkLayerBgr[p].toInt() and 0xFF
      val ig = inkLayerBgr[p + 1].toInt() and 0xFF
      val ir = inkLayerBgr[p + 2].toInt() and 0xFF

      val lb = illumMapBgr[p].toInt() and 0xFF
      val lg = illumMapBgr[p + 1].toInt() and 0xFF
      val lr = illumMapBgr[p + 2].toInt() and 0xFF

      // Multiply blend: white ink (255) preserves real paper illumination map pixel-for-pixel
      val mb = (ib * lb + 127) / 255
      val mg = (ig * lg + 127) / 255
      val mr = (ir * lr + 127) / 255

      val minCh = min(ib, min(ig, ir))
      val inkFactor =
        when {
          minCh >= 232 -> 1.0f
          minCh <= 180 -> inkScale
          else -> inkScale + (1.0f - inkScale) * ((minCh - 180) / 52f)
        }

      // Extract bounded zero-mean high-frequency micro-texture from the real camera card surface
      var realTexDelta = 0
      if (hasRealTexture && realBlankBgr != null) {
        val rb = realBlankBgr[p].toInt() and 0xFF
        val rg = realBlankBgr[p + 1].toInt() and 0xFF
        val rr = realBlankBgr[p + 2].toInt() and 0xFF
        val realLuma = 0.299f * rr + 0.587f * rg + 0.114f * rb
        val illumLuma = 0.299f * lr + 0.587f * lg + 0.114f * lb
        val diff = (realLuma - illumLuma).coerceIn(-12f, 12f)
        realTexDelta = (diff * showThroughFrac * inkFactor).roundToInt()
      }

      rng = rng xor (rng shl 13)
      rng = rng xor (rng ushr 7)
      rng = rng xor (rng shl 17)
      val u1 = ((rng and 0xFFFFL).toInt() - 32768) * (1f / 65536f)
      val u2 = (((rng ushr 16) and 0xFFFFL).toInt() - 32768) * (1f / 65536f)
      val u3 = (((rng ushr 32) and 0xFFFFL).toInt() - 32768) * (1f / 65536f)
      val u4 = (((rng ushr 48) and 0xFFFFL).toInt() - 32768) * (1f / 65536f)
      val gauss = ((u1 + u2 + u3 + u4) * 1.7320508f).coerceIn(-2.6f, 2.6f)
      val dy = (gauss * sigmaF * inkFactor).roundToInt() + realTexDelta

      outPrintedBgr[p] = (mb + dy).coerceIn(0, 255).toByte()
      outPrintedBgr[p + 1] = (mg + dy).coerceIn(0, 255).toByte()
      outPrintedBgr[p + 2] = (mr + dy).coerceIn(0, 255).toByte()
    }
  }

  /**
   * Composites:
   * - Subtle contact shadow under the card perimeter
   * - Thin 1 px edge thickness bevel along card rim
   * - Printed card via analytical 4x AA geometric mask + 1 px white-on-white extension
   * - Soft blurred finger shadow (6-10 px blur, ~25% opacity) onto card face beneath occluder
   * - Pixel-exact original photo fingers/thumb strictly in front via combined occluderMask.
   */
  internal fun compositeRoiWithShadowsAndOccluders(
    pool: RoiWorkBuffers,
    basePts: List<PointF2D>,
    occluderMask: ByteArray?,
    paperAvgLuma: Int,
    paperBgr: DoubleArray,
  ) {
    val roiW = pool.roiBgr.cols()
    val roiH = pool.roiBgr.rows()
    val byteCount3 = roiW * roiH * 3
    val byteCount1 = roiW * roiH

    pool.roiOrigBytes = pool.ensureExactByteBuf(pool.roiOrigBytes, byteCount3)
    pool.warpedPrintedBytes = pool.ensureExactByteBuf(pool.warpedPrintedBytes, byteCount3)
    pool.cardMaskBytes = pool.ensureExactByteBuf(pool.cardMaskBytes, byteCount1)
    pool.outerMaskBytes = pool.ensureExactByteBuf(pool.outerMaskBytes, byteCount1)
    pool.outBgrBytes = pool.ensureExactByteBuf(pool.outBgrBytes, byteCount3)

    pool.roiBgr.get(0, 0, pool.roiOrigBytes)
    pool.warpedPrintedRoi.get(0, 0, pool.warpedPrintedBytes)
    pool.warpedMask.get(0, 0, pool.cardMaskBytes)
    pool.warpedOuterMask.get(0, 0, pool.outerMaskBytes)

    System.arraycopy(pool.roiOrigBytes, 0, pool.outBgrBytes, 0, byteCount3)

    val minX = basePts.minOf { it.x }.roundToInt().minus(16).coerceIn(0, roiW - 1)
    val maxX = basePts.maxOf { it.x }.roundToInt().plus(16).coerceIn(minX, roiW - 1)
    val minY = basePts.minOf { it.y }.roundToInt().minus(16).coerceIn(0, roiH - 1)
    val maxY = basePts.maxOf { it.y }.roundToInt().plus(16).coerceIn(minY, roiH - 1)

    applyWhiteOnWhite1PxExtension(
      origBgr = pool.roiOrigBytes,
      cardMask = pool.cardMaskBytes,
      outerMask = pool.outerMaskBytes,
      handMask = occluderMask,
      strideW = roiW,
      x0 = minX,
      y0 = minY,
      x1 = maxX,
      y1 = maxY,
      paperAvgLuma = paperAvgLuma,
    )

    val contactShadow = buildBlurredShiftMask(
      srcMask = pool.warpedOuterMask,
      roiW = roiW,
      roiH = roiH,
      dx = 3,
      dy = 4,
      sigma = MagicPipelineConstants.CONTACT_SHADOW_BLUR_SIGMA,
    )

    val fingerShadow: ByteArray?
    val fingerContactShadow: ByteArray?
    if (occluderMask != null) {
      val occCardOnly = ByteArray(byteCount1)
      for (i in 0 until byteCount1) {
        val cA = pool.cardMaskBytes[i].toInt() and 0xFF
        val oA = occluderMask[i].toInt() and 0xFF
        occCardOnly[i] = if (cA > 64 && oA > 64) 255.toByte() else 0
      }
      val occMat = Mat(roiH, roiW, CvType.CV_8UC1).apply { put(0, 0, occCardOnly) }
      fingerShadow =
        buildBlurredShiftMask(
          srcMask = occMat,
          roiW = roiW,
          roiH = roiH,
          dx = MagicPipelineConstants.FINGER_SHADOW_OFFSET_X,
          dy = MagicPipelineConstants.FINGER_SHADOW_OFFSET_Y,
          sigma = MagicPipelineConstants.FINGER_SHADOW_BLUR_SIGMA,
        )
      fingerContactShadow =
        buildBlurredShiftMask(
          srcMask = occMat,
          roiW = roiW,
          roiH = roiH,
          dx = 0,
          dy = 1,
          sigma = 2.6,
        )
      occMat.release()
    } else {
      fingerShadow = null
      fingerContactShadow = null
    }

    // Layer order: contact shadow + card face + 1px bevel + finger contact/cast shadow -> card_composite ONLY;
    // Final blend: out = M * orig + (1 - M) * card_composite (0 diff inside eroded M).
    compositeRoiWithMasksPure(
      origBgr = pool.roiOrigBytes,
      warpedPrintedBgr = pool.warpedPrintedBytes,
      cardMask = pool.cardMaskBytes,
      outerMask = pool.outerMaskBytes,
      contactShadow = contactShadow,
      fingerShadow = fingerShadow,
      occluderMask = occluderMask,
      outBgr = pool.outBgrBytes,
      strideW = roiW,
      x0 = minX,
      y0 = minY,
      x1 = maxX,
      y1 = maxY,
      fingerContactShadow = fingerContactShadow,
    )

    // Scan 6px perimeter ring outside card & outside M for leftover old-card slivers and inpaint
    cleanup6PxPerimeterLeftoversPure(
      outBgr = pool.outBgrBytes,
      outerMask = pool.outerMaskBytes,
      occluderMask = occluderMask,
      strideW = roiW,
      roiH = roiH,
      x0 = minX,
      y0 = minY,
      x1 = maxX,
      y1 = maxY,
      paperBgr = paperBgr,
    )
  }

  private fun buildBlurredShiftMask(
    srcMask: Mat,
    roiW: Int,
    roiH: Int,
    dx: Int,
    dy: Int,
    sigma: Double,
  ): ByteArray {
    val m = Mat(2, 3, CvType.CV_64FC1).apply {
      put(0, 0, 1.0, 0.0, dx.toDouble(), 0.0, 1.0, dy.toDouble())
    }
    val shifted = Mat()
    Imgproc.warpAffine(
      srcMask,
      shifted,
      m,
      Size(roiW.toDouble(), roiH.toDouble()),
      Imgproc.INTER_LINEAR,
      Core.BORDER_CONSTANT,
      Scalar(0.0),
    )
    m.release()
    Imgproc.GaussianBlur(shifted, shifted, Size(0.0, 0.0), sigma, sigma, Core.BORDER_CONSTANT)
    val out = ByteArray(roiW * roiH)
    shifted.get(0, 0, out)
    shifted.release()
    return out
  }

  /**
   * Pure-Kotlin final pixel compositor combining:
   * - Contact shadow under outer perimeter
   * - Thin 1 px edge thickness bevel along card boundary
   * - Multiply-printed card face inside analytical geometric card mask
   * - Soft finger shadow (20-30% opacity) on card face
   * - Pixel-exact original fingers/thumb strictly in front via [occluderMask]
   */
  internal fun compositeRoiWithMasksPure(
    origBgr: ByteArray,
    warpedPrintedBgr: ByteArray,
    cardMask: ByteArray,
    outerMask: ByteArray,
    contactShadow: ByteArray?,
    fingerShadow: ByteArray?,
    occluderMask: ByteArray?,
    outBgr: ByteArray,
    strideW: Int,
    x0: Int,
    y0: Int,
    x1: Int,
    y1: Int,
    fingerContactShadow: ByteArray? = null,
  ) {
    val contactOpacity = MagicPipelineConstants.CONTACT_SHADOW_OPACITY
    val fingerShadowOpacity = MagicPipelineConstants.FINGER_SHADOW_OPACITY
    val edgeAlpha = MagicPipelineConstants.CARD_THICKNESS_EDGE_ALPHA

    for (y in y0..y1) {
      val rowOff = y * strideW
      for (x in x0..x1) {
        val idx = rowOff + x
        val p = idx * 3
        val ob = origBgr[p].toInt() and 0xFF
        val og = origBgr[p + 1].toInt() and 0xFF
        val or_ = origBgr[p + 2].toInt() and 0xFF

        val oAlpha = if (occluderMask != null) (occluderMask[idx].toInt() and 0xFF) else 0
        if (oAlpha >= 250) {
          outBgr[p] = ob.toByte()
          outBgr[p + 1] = og.toByte()
          outBgr[p + 2] = or_.toByte()
          continue
        }

        val cAlpha = cardMask[idx].toInt() and 0xFF
        val outAlpha = outerMask[idx].toInt() and 0xFF

        var cb: Int
        var cg: Int
        var cr: Int

        if (cAlpha == 0) {
          cb = ob; cg = og; cr = or_
          // Never cast card-edge contact shadow onto foreground finger pixels
          if (contactShadow != null && oAlpha < 192) {
            val cs = (contactShadow[idx].toInt() and 0xFF) / 255f
            if (cs > 0.02f) {
              val shade = (1f - cs * contactOpacity).coerceIn(0.75f, 1f)
              cb = (cb * shade).roundToInt()
              cg = (cg * shade).roundToInt()
              cr = (cr * shade).roundToInt()
            }
          }
        } else {
          val wb = warpedPrintedBgr[p].toInt() and 0xFF
          val wg = warpedPrintedBgr[p + 1].toInt() and 0xFF
          val wr = warpedPrintedBgr[p + 2].toInt() and 0xFF

          if (cAlpha >= 255) {
            cb = wb; cg = wg; cr = wr
          } else {
            val invC = 255 - cAlpha
            cb = (wb * cAlpha + ob * invC + 127) / 255
            cg = (wg * cAlpha + og * invC + 127) / 255
            cr = (wr * cAlpha + or_ * invC + 127) / 255
          }

          // Subtle thin 1 px edge line for card thickness along outer boundary bevel
          if (outAlpha > cAlpha && cAlpha in 24..210) {
            val rimFactor = 1f - edgeAlpha * ((outAlpha - cAlpha) / 255f).coerceIn(0f, 1f)
            cb = (cb * rimFactor).roundToInt()
            cg = (cg * rimFactor).roundToInt()
            cr = (cr * rimFactor).roundToInt()
          }

          // Two-tier finger-to-card occlusion: soft cast shadow + tight contact crevice shadow
          if (fingerShadow != null || fingerContactShadow != null) {
            val fs = if (fingerShadow != null) (fingerShadow[idx].toInt() and 0xFF) / 255f else 0f
            val fcs = if (fingerContactShadow != null) (fingerContactShadow[idx].toInt() and 0xFF) / 255f else 0f
            val combinedAtten =
              (fs * fingerShadowOpacity + fcs * 0.16f) * (cAlpha / 255f)
            if (combinedAtten > 0.008f) {
              val shadowScale = (1f - combinedAtten).coerceIn(0.62f, 1f)
              cb = (cb * shadowScale).roundToInt()
              cg = (cg * shadowScale).roundToInt()
              cr = (cr * shadowScale).roundToInt()
            }
          }
        }

        // Pixel-exact finger overlay strictly in front
        if (oAlpha > 0) {
          val invO = 255 - oAlpha
          cb = (ob * oAlpha + cb * invO + 127) / 255
          cg = (og * oAlpha + cg * invO + 127) / 255
          cr = (or_ * oAlpha + cr * invO + 127) / 255
        }

        outBgr[p] = cb.toByte()
        outBgr[p + 1] = cg.toByte()
        outBgr[p + 2] = cr.toByte()
      }
    }
  }

  /**
   * Builds a 4x supersampled analytical rounded rectangle (corner radius = 3.5% of card width) in
   * flat card space, warps it with the exact same homography [hCardToRoi] into the 4x ROI bbox,
   * downsamples via INTER_AREA for clean anti-aliased edges, and applies a 1 px feather.
   */
  internal fun buildSupersampledGeometricMaskIntoRoi(
    outRoiMask: Mat,
    roiW: Int,
    roiH: Int,
    bboxX: Int,
    bboxY: Int,
    bboxW: Int,
    bboxH: Int,
    workW: Int,
    workH: Int,
    hCardToRoi: Mat,
    insetPx: Float,
  ) {
    val ss = MagicPipelineConstants.MASK_SUPERSAMPLE
    val ssW = workW * ss
    val ssH = workH * ss
    val ssCornerR = workW * MagicPipelineConstants.CARD_CORNER_RADIUS_FRACTION * ss
    val ssInset = insetPx * ss

    val flatSsBytes = ByteArray(ssW * ssH)
    fillAnalyticalRoundedRectMask(
      out = flatSsBytes,
      w = ssW,
      h = ssH,
      cornerRadius = ssCornerR,
      insetPx = ssInset,
    )
    val flatSsMat = Mat(ssH, ssW, CvType.CV_8UC1)
    flatSsMat.put(0, 0, flatSsBytes)

    val hData = DoubleArray(9)
    hCardToRoi.get(0, 0, hData)
    val h4 = Mat(3, 3, CvType.CV_64FC1)
    val invSs = 1.0 / ss
    val t0 = hData[0] - bboxX * hData[6]
    val t1 = hData[1] - bboxX * hData[7]
    val t2 = hData[2] - bboxX * hData[8]
    val t3 = hData[3] - bboxY * hData[6]
    val t4 = hData[4] - bboxY * hData[7]
    val t5 = hData[5] - bboxY * hData[8]
    h4.put(
      0,
      0,
      t0, t1, t2 * ss,
      t3, t4, t5 * ss,
      hData[6] * invSs, hData[7] * invSs, hData[8],
    )

    val ssBboxMat = Mat()
    Imgproc.warpPerspective(
      flatSsMat,
      ssBboxMat,
      h4,
      Size((bboxW * ss).toDouble(), (bboxH * ss).toDouble()),
      Imgproc.INTER_LINEAR,
      Core.BORDER_CONSTANT,
      Scalar(0.0),
    )
    flatSsMat.release()
    h4.release()

    val dsBboxMat = Mat()
    Imgproc.resize(
      ssBboxMat,
      dsBboxMat,
      Size(bboxW.toDouble(), bboxH.toDouble()),
      0.0,
      0.0,
      Imgproc.INTER_AREA,
    )
    ssBboxMat.release()

    Imgproc.GaussianBlur(
      dsBboxMat,
      dsBboxMat,
      Size(3.0, 3.0),
      MagicPipelineConstants.MASK_FEATHER_SIGMA,
      MagicPipelineConstants.MASK_FEATHER_SIGMA,
      Core.BORDER_CONSTANT,
    )

    outRoiMask.create(roiH, roiW, CvType.CV_8UC1)
    outRoiMask.setTo(Scalar(0.0))
    val roiSub = outRoiMask.submat(Rect(bboxX, bboxY, bboxW, bboxH))
    dsBboxMat.copyTo(roiSub)
    roiSub.release()
    dsBboxMat.release()
  }

  internal fun fillAnalyticalRoundedRectMask(
    out: ByteArray,
    w: Int,
    h: Int,
    cornerRadius: Float,
    insetPx: Float,
  ) {
    Arrays.fill(out, 0.toByte())
    val left = insetPx
    val top = insetPx
    val right = w - insetPx
    val bottom = h - insetPx
    if (right <= left || bottom <= top) return

    val r = cornerRadius.coerceIn(0f, min(right - left, bottom - top) * 0.45f)
    val rSq = r * r
    val yStart = top.toInt().coerceIn(0, h - 1)
    val yEnd = bottom.toInt().coerceIn(0, h - 1)
    val xStart = left.toInt().coerceIn(0, w - 1)
    val xEnd = right.toInt().coerceIn(0, w - 1)

    val cxL = left + r
    val cxR = right - r
    val cyT = top + r
    val cyB = bottom - r

    for (y in yStart..yEnd) {
      val py = y + 0.5f
      if (py < top || py > bottom) continue
      val rowOff = y * w
      if (py >= cyT && py <= cyB) {
        val sx0 = max(xStart, kotlin.math.ceil((left - 0.5f).toDouble()).toInt()).coerceIn(0, w)
        val sx1 = min(xEnd + 1, kotlin.math.floor((right - 0.5f).toDouble()).toInt() + 1).coerceIn(sx0, w)
        if (sx1 > sx0) {
          Arrays.fill(out, rowOff + sx0, rowOff + sx1, 255.toByte())
        }
      } else {
        val cy = if (py < cyT) cyT else cyB
        val dy = py - cy
        val dySq = dy * dy
        val midX0 = max(xStart, kotlin.math.ceil((cxL - 0.5f).toDouble()).toInt()).coerceIn(0, w)
        val midX1 = min(xEnd + 1, kotlin.math.floor((cxR - 0.5f).toDouble()).toInt() + 1).coerceIn(midX0, w)
        if (midX1 > midX0) {
          Arrays.fill(out, rowOff + midX0, rowOff + midX1, 255.toByte())
        }
        for (x in xStart until min(midX0, w)) {
          val px = x + 0.5f
          if (px < left) continue
          val dx = px - cxL
          if (dx * dx + dySq <= rSq) {
            out[rowOff + x] = 255.toByte()
          }
        }
        for (x in max(midX1, 0)..xEnd) {
          val px = x + 0.5f
          if (px > right) continue
          val dx = px - cxR
          if (dx * dx + dySq <= rSq) {
            out[rowOff + x] = 255.toByte()
          }
        }
      }
    }
  }

  internal fun applyWhiteOnWhite1PxExtension(
    origBgr: ByteArray,
    cardMask: ByteArray,
    outerMask: ByteArray,
    handMask: ByteArray?,
    strideW: Int,
    x0: Int,
    y0: Int,
    x1: Int,
    y1: Int,
    paperAvgLuma: Int,
  ) {
    val whiteEdgeMinLuma = (paperAvgLuma * 0.78).roundToInt().coerceIn(115, 210)
    for (y in y0..y1) {
      val rowOff = y * strideW
      for (x in x0..x1) {
        val idx = rowOff + x
        val cAlpha = cardMask[idx].toInt() and 0xFF
        val oAlpha = outerMask[idx].toInt() and 0xFF
        if (oAlpha <= cAlpha) continue
        val hAlpha = if (handMask != null) (handMask[idx].toInt() and 0xFF) else 0
        if (hAlpha > 0) continue

        val p = idx * 3
        val b = origBgr[p].toInt() and 0xFF
        val g = origBgr[p + 1].toInt() and 0xFF
        val r = origBgr[p + 2].toInt() and 0xFF
        val luma = (299 * r + 587 * g + 114 * b) / 1000
        val spread = max(r, max(g, b)) - min(r, min(g, b))
        if (luma >= whiteEdgeMinLuma && spread <= 38) {
          cardMask[idx] = oAlpha.toByte()
        }
      }
    }
  }

  /**
   * Scans a 6 px perimeter ring around the card ([outerMask] < 128) strictly outside the hand mask M
   * for leftover old-card slivers (white corner fragments / grey old-card edge strips) and inpaints
   * them cleanly from valid neighboring background pixels just outside the ring (7..14 px).
   * Pixels inside M are NEVER modified.
   */
  internal fun cleanup6PxPerimeterLeftoversPure(
    outBgr: ByteArray,
    outerMask: ByteArray,
    occluderMask: ByteArray?,
    strideW: Int,
    roiH: Int,
    x0: Int,
    y0: Int,
    x1: Int,
    y1: Int,
    paperBgr: DoubleArray,
    ringPx: Int = MagicPipelineConstants.PERIMETER_LEFTOVER_RING_PX,
  ) {
    val bx0 = (x0 - ringPx - 10).coerceIn(0, strideW - 1)
    val by0 = (y0 - ringPx - 10).coerceIn(0, roiH - 1)
    val bx1 = (x1 + ringPx + 10).coerceIn(bx0, strideW - 1)
    val by1 = (y1 + ringPx + 10).coerceIn(by0, roiH - 1)
    val bw = bx1 - bx0 + 1
    val bh = by1 - by0 + 1
    if (bw < 16 || bh < 16) return

    val maxDist = ringPx + 10
    val dist = IntArray(bw * bh) { maxDist + 1 }
    val queue = IntArray(bw * bh)
    var head = 0
    var tail = 0

    for (ly in 0 until bh) {
      val ry = by0 + ly
      val rowOff = ry * strideW
      for (lx in 0 until bw) {
        val rx = bx0 + lx
        val idx = rowOff + rx
        if ((outerMask[idx].toInt() and 0xFF) >= 96) {
          val li = ly * bw + lx
          dist[li] = 0
          queue[tail++] = li
        }
      }
    }

    while (head < tail) {
      val li = queue[head++]
      val d = dist[li]
      if (d >= maxDist) continue
      val lx = li % bw
      val ly = li / bw
      val nd = d + 1
      if (lx > 0 && dist[li - 1] > nd) { dist[li - 1] = nd; queue[tail++] = li - 1 }
      if (lx + 1 < bw && dist[li + 1] > nd) { dist[li + 1] = nd; queue[tail++] = li + 1 }
      if (ly > 0 && dist[li - bw] > nd) { dist[li - bw] = nd; queue[tail++] = li - bw }
      if (ly + 1 < bh && dist[li + bw] > nd) { dist[li + bw] = nd; queue[tail++] = li + bw }
    }

    val pB = paperBgr[0]; val pG = paperBgr[1]; val pR = paperBgr[2]
    val paperLuma = 0.299 * pR + 0.587 * pG + 0.114 * pB
    val patched = outBgr.copyOf()

    for (ly in 0 until bh) {
      val ry = by0 + ly
      val rowOff = ry * strideW
      for (lx in 0 until bw) {
        val li = ly * bw + lx
        val d = dist[li]
        if (d !in 1..ringPx) continue

        val idx = rowOff + (bx0 + lx)
        val oA = if (occluderMask != null) (occluderMask[idx].toInt() and 0xFF) else 0
        if (oA > 0) continue

        val p = idx * 3
        val cb = outBgr[p].toInt() and 0xFF
        val cg = outBgr[p + 1].toInt() and 0xFF
        val cr = outBgr[p + 2].toInt() and 0xFF
        val spread = max(cr, max(cg, cb)) - min(cr, min(cg, cb))
        val luma = 0.299 * cr + 0.587 * cg + 0.114 * cb

        // Gather local valid background reference pixels strictly outside the 6px ring (d >= ringPx + 1) & outside M
        var sumB = 0; var sumG = 0; var sumR = 0; var bgCnt = 0
        val win = ringPx + 5
        val wy0 = max(0, ly - win); val wy1 = min(bh - 1, ly + win)
        val wx0 = max(0, lx - win); val wx1 = min(bw - 1, lx + win)
        for (ny in wy0..wy1 step 2) {
          val nRowOff = (by0 + ny) * strideW
          for (nx in wx0..wx1 step 2) {
            val nLi = ny * bw + nx
            if (dist[nLi] <= ringPx) continue
            val nIdx = nRowOff + (bx0 + nx)
            val nOA = if (occluderMask != null) (occluderMask[nIdx].toInt() and 0xFF) else 0
            if (nOA > 0) continue
            val np = nIdx * 3
            sumB += outBgr[np].toInt() and 0xFF
            sumG += outBgr[np + 1].toInt() and 0xFF
            sumR += outBgr[np + 2].toInt() and 0xFF
            bgCnt++
          }
        }
        if (bgCnt < 6) continue

        val bgB = sumB.toDouble() / bgCnt
        val bgG = sumG.toDouble() / bgCnt
        val bgR = sumR.toDouble() / bgCnt
        val bgLuma = 0.299 * bgR + 0.587 * bgG + 0.114 * bgB

        val distToBg = hypot(hypot(cb - bgB, cg - bgG), cr - bgR)
        val distToPaper = hypot(hypot(cb - pB, cg - pG), cr - pR)
        val bgIsWhiteWall = hypot(hypot(bgB - pB, bgG - pG), bgR - pR) < 22.0

        val isNeutralCardSliver =
          spread <= 34 &&
            distToBg >= 18.0 &&
            (if (bgIsWhiteWall) {
              // On white-wall background, only fix distinct dark grey card-edge strips
              luma < min(paperLuma, bgLuma) - 18.0
            } else {
              // On non-white / dark backgrounds, fix white/grey card slivers closer to paper than local background
              (luma >= paperLuma * 0.58 && distToPaper < distToBg * 0.85) ||
                (luma >= bgLuma + 22.0 && spread <= 28)
            })

        if (isNeutralCardSliver) {
          val fade = if (d <= ringPx - 1) 1.0 else 0.75
          patched[p] = (cb * (1.0 - fade) + bgB * fade).roundToInt().coerceIn(0, 255).toByte()
          patched[p + 1] = (cg * (1.0 - fade) + bgG * fade).roundToInt().coerceIn(0, 255).toByte()
          patched[p + 2] = (cr * (1.0 - fade) + bgR * fade).roundToInt().coerceIn(0, 255).toByte()
        }
      }
    }

    System.arraycopy(patched, 0, outBgr, 0, outBgr.size)
  }

  private data class MultiCueDetectionResult(
    val ransacQuad: DetectedCardQuad?,
    val edgeConfidence: Float,
    val maxEdgeCurvatureFrac: Float = 0f,
    val realCardRefQuad: DetectedCardQuad? = null,
    val reconstructedFromPartialEdges: Boolean = false,
  )

  private fun refineCardQuadWithMultiCueRansac(
    roiBgr: Mat,
    localGuide: DetectedCardQuad,
    localPreview: DetectedCardQuad?,
  ): MultiCueDetectionResult {
    val gPts = listOf(localGuide.topLeft, localGuide.topRight, localGuide.bottomRight, localGuide.bottomLeft)
    val gxMin = gPts.minOf { it.x }
    val gxMax = gPts.maxOf { it.x }
    val gyMin = gPts.minOf { it.y }
    val gyMax = gPts.maxOf { it.y }
    val gW = (gxMax - gxMin).coerceAtLeast(24f)
    val gH = (gyMax - gyMin).coerceAtLeast(24f)
    val gArea = gW * gH
    val gCx = (gxMin + gxMax) * 0.5f
    val gCy = (gyMin + gyMax) * 0.5f

    val gray = Mat()
    Imgproc.cvtColor(roiBgr, gray, Imgproc.COLOR_BGR2GRAY)

    val channels = ArrayList<Mat>(3)
    Core.split(roiBgr, channels)

    // Paper-likeness map (neutral white cardstock + glare resilience, skin suppressed so thumb never merges)
    val rw = roiBgr.cols()
    val rh = roiBgr.rows()
    val bgrBytes = ByteArray(rw * rh * 3)
    roiBgr.get(0, 0, bgrBytes)
    val grayBytes = ByteArray(rw * rh)
    gray.get(0, 0, grayBytes)
    val paperScoreBytes = ByteArray(rw * rh)
    for (i in 0 until rw * rh) {
      val p = i * 3
      val b = bgrBytes[p].toInt() and 0xFF
      val g = bgrBytes[p + 1].toInt() and 0xFF
      val r = bgrBytes[p + 2].toInt() and 0xFF
      val spread = max(r, max(g, b)) - min(r, min(g, b))
      val luma = (299 * r + 587 * g + 114 * b) / 1000
      val cb = 128f - 0.168736f * r - 0.331264f * g + 0.5f * b
      val cr = 128f + 0.5f * r - 0.418688f * g - 0.081312f * b
      val isSkin = r >= b + 14 && cb in 72f..131f && cr in 132f..183f
      val rawScore =
        when {
          isSkin -> 0
          luma >= 200 && spread <= 64 -> luma - (spread * 6) / 10 // Keep diagonal glare intact inside card
          else -> luma - (spread * 11) / 10
        }
      paperScoreBytes[i] = rawScore.coerceIn(0, 255).toByte()
    }
    val paperScoreMat = Mat(rh, rw, CvType.CV_8UC1).apply { put(0, 0, paperScoreBytes) }

    val blurredGray = Mat()
    Imgproc.GaussianBlur(gray, blurredGray, Size(3.0, 3.0), 0.0)
    val multiEdge = Mat()
    Imgproc.Canny(blurredGray, multiEdge, 26.0, 78.0)

    val chBlur = Mat()
    val chEdge = Mat()
    for (ch in channels) {
      Imgproc.GaussianBlur(ch, chBlur, Size(3.0, 3.0), 0.0)
      Imgproc.Canny(chBlur, chEdge, 26.0, 78.0)
      Core.bitwise_or(multiEdge, chEdge, multiEdge)
      ch.release()
    }
    chBlur.release()
    chEdge.release()

    val edgeClosed = Mat()
    val otsu = Mat()
    val paperOtsu = Mat()
    val closeK = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(3.0, 3.0))
    val bridgeK = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(7.0, 7.0))
    Imgproc.dilate(multiEdge, edgeClosed, closeK)
    Imgproc.threshold(blurredGray, otsu, 0.0, 255.0, Imgproc.THRESH_BINARY + Imgproc.THRESH_OTSU)
    Imgproc.morphologyEx(otsu, otsu, Imgproc.MORPH_CLOSE, closeK)
    Imgproc.threshold(paperScoreMat, paperOtsu, 0.0, 255.0, Imgproc.THRESH_BINARY + Imgproc.THRESH_OTSU)
    // Bridge diagonal glare bands / thin creases inside the blank card while keeping edges crisp
    Imgproc.morphologyEx(paperOtsu, paperOtsu, Imgproc.MORPH_CLOSE, bridgeK)
    closeK.release()
    bridgeK.release()
    blurredGray.release()
    paperScoreMat.release()

    var coarseBest: DetectedCardQuad? = null
    var paperContourBest: DetectedCardQuad? = null
    var bestScore = -1e9
    var bestPaperScore = -1e9

    fun considerCaptureCandidatePts(pts: Array<Point>, area: Double, isPaperThresh: Boolean) {
      val intMat = MatOfPoint(*pts)
      val convex = Imgproc.isContourConvex(intMat)
      intMat.release()
      if (!convex) return
      val ordered = DetectedCardQuad.orderPortraitQuad(pts.map { PointF2D(it.x.toFloat(), it.y.toFloat()) })
      if (!validateQuadGeometryAgainstGuide(ordered, localGuide)) return
      val avgW = (hypot(ordered.topRight.x - ordered.topLeft.x, ordered.topRight.y - ordered.topLeft.y) +
        hypot(ordered.bottomRight.x - ordered.bottomLeft.x, ordered.bottomRight.y - ordered.bottomLeft.y)) * 0.5f
      val avgH = (hypot(ordered.bottomLeft.x - ordered.topLeft.x, ordered.bottomLeft.y - ordered.topLeft.y) +
        hypot(ordered.bottomRight.x - ordered.topRight.x, ordered.bottomRight.y - ordered.topRight.y)) * 0.5f
      val ratio = avgW / avgH.coerceAtLeast(1f)
      val qCx = (ordered.topLeft.x + ordered.topRight.x + ordered.bottomRight.x + ordered.bottomLeft.x) * 0.25f
      val qCy = (ordered.topLeft.y + ordered.topRight.y + ordered.bottomRight.y + ordered.bottomLeft.y) * 0.25f
      val dist = hypot(qCx - gCx, qCy - gCy)
      val supportScore = evaluateQuadPerimeterPaperContrast(bgrBytes, grayBytes, rw, rh, ordered)
      val score =
        supportScore * 3.0 +
          10.0 -
          abs(ratio - MagicPipelineConstants.CARD_ASPECT_RATIO) * 4.5 -
          abs(area - gArea) / gArea * 0.8 -
          (dist / max(gW, gH)) * 2.5
      if (score > bestScore) {
        bestScore = score
        coarseBest = ordered
      }
      if (isPaperThresh && score > bestPaperScore) {
        bestPaperScore = score
        paperContourBest = ordered
      }
    }

    for ((idxMat, binMat) in listOf(edgeClosed, otsu, paperOtsu).withIndex()) {
      val isPaper = idxMat == 2
      val contours = ArrayList<MatOfPoint>()
      val hierarchy = Mat()
      Imgproc.findContours(binMat, contours, hierarchy, Imgproc.RETR_LIST, Imgproc.CHAIN_APPROX_SIMPLE)
      hierarchy.release()

      for (cnt in contours) {
        val area = Imgproc.contourArea(cnt)
        if (area < gArea * 0.42 || area > gArea * 1.58) {
          cnt.release()
          continue
        }
        val rawArr = cnt.toArray()
        val cnt2f = MatOfPoint2f(*rawArr)
        val peri = Imgproc.arcLength(cnt2f, true)
        var foundDirect = false
        for (eps in doubleArrayOf(0.018, 0.030, 0.045)) {
          val approx = MatOfPoint2f()
          Imgproc.approxPolyDP(cnt2f, approx, eps * peri, true)
          if (approx.total() == 4L) {
            considerCaptureCandidatePts(approx.toArray(), area, isPaper)
            foundDirect = true
          }
          approx.release()
        }
        cnt2f.release()

        if (!foundDirect && rawArr.size >= 4) {
          val hullIndices = org.opencv.core.MatOfInt()
          Imgproc.convexHull(cnt, hullIndices)
          val idxArr = hullIndices.toArray()
          hullIndices.release()
          if (idxArr.size >= 4) {
            val hullPts = Array(idxArr.size) { i -> rawArr[idxArr[i]] }
            val hull2f = MatOfPoint2f(*hullPts)
            val hullPeri = Imgproc.arcLength(hull2f, true)
            val hullArea = Imgproc.contourArea(hull2f)
            if (hullArea in (gArea * 0.42)..(gArea * 1.58)) {
              for (eps in doubleArrayOf(0.020, 0.035)) {
                val approx = MatOfPoint2f()
                Imgproc.approxPolyDP(hull2f, approx, eps * hullPeri, true)
                if (approx.total() == 4L) {
                  considerCaptureCandidatePts(approx.toArray(), hullArea, isPaper)
                }
                approx.release()
              }
              // Fallback rotated bounding box handles thumb-indented bottom or glare-notched corners
              val rotRect = Imgproc.minAreaRect(hull2f)
              val rectPts = Array(4) { Point() }
              rotRect.points(rectPts)
              val rotArea = rotRect.size.width * rotRect.size.height
              if (rotArea in (gArea * 0.48)..(gArea * 1.55)) {
                considerCaptureCandidatePts(rectPts, rotArea, isPaper)
              }
            }
            hull2f.release()
          }
        }
        cnt.release()
      }
    }

    // Prioritize validated live preview seed first, then paper-score contour, then general contour, then guide
    val seeds = ArrayList<Pair<DetectedCardQuad, Boolean>>(4)
    localPreview?.let { seeds.add(it to false) }
    paperContourBest?.let { seeds.add(it to false) }
    coarseBest?.let { seeds.add(it to false) }
    seeds.add(localGuide to true)

    var bestRansacQuad: DetectedCardQuad? = null
    var bestFitCompositeScore = -1e9
    var bestConfidence = 0f
    var bestCurvature = 0f
    var bestReconstructedEdges = 0

    for ((seed, isGuideSeed) in seeds) {
      val fitResult = fitFourCardEdgesRansac(roiBgr, gray, multiEdge, seed, localGuide, isGuideSeed)
      if (fitResult.confidence > bestConfidence) {
        bestConfidence = fitResult.confidence
      }
      val candQ = fitResult.quad
      if (candQ != null && validateQuadGeometryAgainstGuide(candQ, localGuide)) {
        val periSupport = evaluateQuadPerimeterPaperContrast(bgrBytes, grayBytes, rw, rh, candQ)
        val totalScore = periSupport * 2.5 + fitResult.confidence * 3.0 + (if (seed == localPreview) 0.45 else 0.0)
        if (totalScore > bestFitCompositeScore) {
          bestFitCompositeScore = totalScore
          bestRansacQuad = candQ
          bestCurvature = fitResult.maxEdgeCurvatureFrac
          bestReconstructedEdges = fitResult.reconstructedEdgesCount
        }
      }
    }

    val fallbackBoundaryConf =
      measureMultiEdgeBoundarySupport(multiEdge, localPreview ?: paperContourBest ?: coarseBest ?: localGuide)
    val finalConfidence = max(bestConfidence, fallbackBoundaryConf)

    gray.release()
    multiEdge.release()
    edgeClosed.release()
    otsu.release()
    paperOtsu.release()

    val chosenQuad = bestRansacQuad ?: (paperContourBest ?: coarseBest)?.takeIf { validateQuadGeometryAgainstGuide(it, localGuide) }
    // Never let a partial/glare-split paperContourBest diverge drastically from chosenQuad
    val realRef =
      if (chosenQuad != null && paperContourBest != null) {
        val cArea = quadArea2D(chosenQuad).coerceAtLeast(1.0)
        val pArea = quadArea2D(paperContourBest!!).coerceAtLeast(1.0)
        if ((cArea / pArea) in 0.86..1.16) paperContourBest else chosenQuad
      } else {
        paperContourBest ?: localPreview ?: chosenQuad
      }
    return MultiCueDetectionResult(
      ransacQuad = chosenQuad,
      edgeConfidence = finalConfidence,
      maxEdgeCurvatureFrac = bestCurvature,
      realCardRefQuad = realRef,
      reconstructedFromPartialEdges = bestReconstructedEdges > 0,
    )
  }

  private fun quadArea2D(q: DetectedCardQuad): Double {
    val x0 = q.topLeft.x.toDouble(); val y0 = q.topLeft.y.toDouble()
    val x1 = q.topRight.x.toDouble(); val y1 = q.topRight.y.toDouble()
    val x2 = q.bottomRight.x.toDouble(); val y2 = q.bottomRight.y.toDouble()
    val x3 = q.bottomLeft.x.toDouble(); val y3 = q.bottomLeft.y.toDouble()
    return 0.5 * abs((x0 * y1 - x1 * y0) + (x1 * y2 - x2 * y1) + (x2 * y3 - x3 * y2) + (x3 * y0 - x0 * y3))
  }

  /**
   * Scores how cleanly pixels 4px inside the 4 edges belong to neutral cardstock while pixels
   * across the edge show a true step (or clean neutral wall bevel) without carpet spillover inside.
   */
  private fun evaluateQuadPerimeterPaperContrast(
    bgrData: ByteArray,
    grayData: ByteArray,
    w: Int,
    h: Int,
    quad: DetectedCardQuad,
  ): Double {
    val corners = listOf(quad.topLeft, quad.topRight, quad.bottomRight, quad.bottomLeft)
    val cx = corners.map { it.x }.average().toFloat()
    val cy = corners.map { it.y }.average().toFloat()

    // Estimate card paper center color
    val pCenter = (cy.roundToInt().coerceIn(0, h - 1) * w + cx.roundToInt().coerceIn(0, w - 1))
    val cB = bgrData[pCenter * 3].toInt() and 0xFF
    val cG = bgrData[pCenter * 3 + 1].toInt() and 0xFF
    val cR = bgrData[pCenter * 3 + 2].toInt() and 0xFF

    var cleanInside = 0
    var goodStep = 0
    var total = 0
    for (e in 0 until 4) {
      val a = corners[e]; val b = corners[(e + 1) % 4]
      val dx = b.x - a.x; val dy = b.y - a.y
      val len = hypot(dx, dy).coerceAtLeast(1f)
      var nx = dy / len; var ny = -dx / len
      val mx = (a.x + b.x) * 0.5f; val my = (a.y + b.y) * 0.5f
      if ((mx - cx) * nx + (my - cy) * ny < 0f) { nx = -nx; ny = -ny }

      for (k in 0 until 12) {
        val t = 0.16f + (0.68f * k / 11f)
        val px = a.x + dx * t
        val py = a.y + dy * t
        val ix = (px - nx * 4f).roundToInt().coerceIn(0, w - 1)
        val iy = (py - ny * 4f).roundToInt().coerceIn(0, h - 1)
        val ox = (px + nx * 5f).roundToInt().coerceIn(0, w - 1)
        val oy = (py + ny * 5f).roundToInt().coerceIn(0, h - 1)
        val ip = (iy * w + ix) * 3
        val ib = bgrData[ip].toInt() and 0xFF
        val ig = bgrData[ip + 1].toInt() and 0xFF
        val ir = bgrData[ip + 2].toInt() and 0xFF
        val spread = max(ir, max(ig, ib)) - min(ir, min(ig, ib))
        val lumaIn = grayData[iy * w + ix].toInt() and 0xFF
        val lumaOut = grayData[oy * w + ox].toInt() and 0xFF
        // Skip skin at bottom finger overlap
        val cb = 128f - 0.168736f * ir - 0.331264f * ig + 0.5f * ib
        val cr = 128f + 0.5f * ir - 0.418688f * ig - 0.081312f * ib
        if (ir >= ib + 16 && cb in 74f..131f && cr in 132f..182f) continue

        total++
        val dPaper = abs(ib - cB) + abs(ig - cG) + abs(ir - cR)
        if (lumaIn >= 78 && spread <= 48 && dPaper <= 96) {
          cleanInside++
        }
        if (lumaIn > lumaOut + 10 || abs(lumaIn - lumaOut) < 14) {
          goodStep++
        }
      }
    }
    if (total == 0) return 0.0
    return (cleanInside.toDouble() * 0.7 + goodStep.toDouble() * 0.3) / total.toDouble()
  }

  internal data class RansacEdgeFitOutcome(
    val quad: DetectedCardQuad?,
    val confidence: Float,
    val maxEdgeCurvatureFrac: Float = 0f,
    val reconstructedEdgesCount: Int = 0,
  )

  private fun fitFourCardEdgesRansac(
    roiBgr: Mat,
    gray: Mat,
    multiEdge: Mat,
    seedQuad: DetectedCardQuad,
    guideQuad: DetectedCardQuad,
    isGuideSeed: Boolean = false,
  ): RansacEdgeFitOutcome {
    val w = gray.cols()
    val h = gray.rows()
    val grayData = ByteArray(w * h)
    val bgrData = ByteArray(w * h * 3)
    val edgeData = ByteArray(w * h)
    gray.get(0, 0, grayData)
    roiBgr.get(0, 0, bgrData)
    multiEdge.get(0, 0, edgeData)

    fun gAt(x: Float, y: Float): Int {
      val xi = x.roundToInt().coerceIn(0, w - 1)
      val yi = y.roundToInt().coerceIn(0, h - 1)
      return grayData[yi * w + xi].toInt() and 0xFF
    }

    fun spreadAt(x: Float, y: Float): Int {
      val xi = x.roundToInt().coerceIn(0, w - 1)
      val yi = y.roundToInt().coerceIn(0, h - 1)
      val p = (yi * w + xi) * 3
      val b = bgrData[p].toInt() and 0xFF
      val g = bgrData[p + 1].toInt() and 0xFF
      val r = bgrData[p + 2].toInt() and 0xFF
      return max(r, max(g, b)) - min(r, min(g, b))
    }

    fun bgrDiff(x1: Float, y1: Float, x2: Float, y2: Float): Float {
      val xi1 = x1.roundToInt().coerceIn(0, w - 1)
      val yi1 = y1.roundToInt().coerceIn(0, h - 1)
      val xi2 = x2.roundToInt().coerceIn(0, w - 1)
      val yi2 = y2.roundToInt().coerceIn(0, h - 1)
      val p1 = (yi1 * w + xi1) * 3
      val p2 = (yi2 * w + xi2) * 3
      val db = abs((bgrData[p1].toInt() and 0xFF) - (bgrData[p2].toInt() and 0xFF))
      val dg = abs((bgrData[p1 + 1].toInt() and 0xFF) - (bgrData[p2 + 1].toInt() and 0xFF))
      val dr = abs((bgrData[p1 + 2].toInt() and 0xFF) - (bgrData[p2 + 2].toInt() and 0xFF))
      return (db + dg + dr) / 3f
    }

    fun hasCannyAt(x: Float, y: Float): Boolean {
      val xi = x.roundToInt().coerceIn(0, w - 1)
      val yi = y.roundToInt().coerceIn(0, h - 1)
      for (dy in -1..1) {
        val yy = (yi + dy).coerceIn(0, h - 1)
        val row = yy * w
        for (dx in -1..1) {
          val xx = (xi + dx).coerceIn(0, w - 1)
          if (edgeData[row + xx] != 0.toByte()) return true
        }
      }
      return false
    }

    val corners = listOf(seedQuad.topLeft, seedQuad.topRight, seedQuad.bottomRight, seedQuad.bottomLeft)
    val qCx = corners.map { it.x }.average().toFloat()
    val qCy = corners.map { it.y }.average().toFloat()

    // Estimate true paper brightness near seed center for anti-carpet validation
    val cLuma = gAt(qCx, qCy)

    val lines = arrayOfNulls<FittedLine2D>(4)
    val confs = FloatArray(4)
    val allSamples = Array<List<EdgeSamplePoint>>(4) { emptyList() }
    var cardShortSide = min(
      hypot(corners[1].x - corners[0].x, corners[1].y - corners[0].y),
      hypot(corners[3].x - corners[0].x, corners[3].y - corners[0].y),
    ).coerceAtLeast(60f)
    val scanHalf = if (isGuideSeed) (cardShortSide * 0.14f).roundToInt().coerceIn(14, 42) else 12
    val scanLen = scanHalf * 2 + 1
    val stations = 32

    for (edgeIdx in 0 until 4) {
      val a = corners[edgeIdx]
      val b = corners[(edgeIdx + 1) % 4]
      val edx = b.x - a.x
      val edy = b.y - a.y
      val len = hypot(edx, edy)
      if (len < 30f) return RansacEdgeFitOutcome(null, 0f)
      cardShortSide = if (edgeIdx == 0) len else min(cardShortSide, len)

      var nx = edy / len
      var ny = -edx / len
      val midX = (a.x + b.x) * 0.5f
      val midY = (a.y + b.y) * 0.5f
      if ((midX - qCx) * nx + (midY - qCy) * ny < 0f) {
        nx = -nx
        ny = -ny
      }

      fun isSkinChromaAt(x: Float, y: Float): Boolean {
        val xi = x.roundToInt().coerceIn(0, w - 1)
        val yi = y.roundToInt().coerceIn(0, h - 1)
        val p = (yi * w + xi) * 3
        val b = bgrData[p].toInt() and 0xFF
        val g = bgrData[p + 1].toInt() and 0xFF
        val r = bgrData[p + 2].toInt() and 0xFF
        val cb = 128f - 0.168736f * r - 0.331264f * g + 0.5f * b
        val cr = 128f + 0.5f * r - 0.418688f * g - 0.081312f * b
        return r >= b + 16 && cb in 74f..131f && cr in 132f..182f
      }

      val samples = ArrayList<EdgeSamplePoint>(stations)
      val scanScores = FloatArray(scanLen)
      for (k in 0 until stations) {
        val t = 0.12f + (0.76f * k / (stations - 1))
        val bx = a.x + edx * t
        val by = a.y + edy * t

        // Skip stations where an overlapping finger covers the expected edge
        if (isSkinChromaAt(bx, by) || (isSkinChromaAt(bx - nx * 4f, by - ny * 4f) && isSkinChromaAt(bx + nx * 4f, by + ny * 4f))) {
          continue
        }

        var bestIdx = scanHalf
        var bestScore = 0f
        for (idx in 0 until scanLen) {
          val s = idx - scanHalf
          val gx = bx + nx * s
          val gy = by + ny * s
          if (isSkinChromaAt(gx, gy)) {
            scanScores[idx] = 0f
            continue
          }
          val gIn = gAt(gx - nx * 2.5f, gy - ny * 2.5f)
          val gDeepIn = gAt(gx - nx * 6f, gy - ny * 6f)
          val spreadDeepIn = spreadAt(gx - nx * 6f, gy - ny * 6f)
          val gCenter = gAt(gx, gy)
          val gOut = gAt(gx + nx * 2.5f, gy + ny * 2.5f)
          val gFarOut = gAt(gx + nx * 5.5f, gy + ny * 5.5f)
          val colorStep = bgrDiff(gx - nx * 2.5f, gy - ny * 2.5f, gx + nx * 2.5f, gy + ny * 2.5f)
          val directionalDrop = (gIn - gOut).toFloat()
          val lumaStep = abs(directionalDrop)
          val bevelValley = max(0, min(gIn, gFarOut) - gCenter).toFloat()
          val cannyBonus = if (hasCannyAt(gx, gy)) 8f else 0f

          // Penalize drifting outside onto carpet/background: 6px inside MUST stay card-paper bright & clean
          val insideIsPaper = gIn >= max(68, (cLuma * 0.55).toInt()) && gDeepIn >= 68 && spreadDeepIn <= 64
          val polarityMult =
            when {
              !insideIsPaper -> 0.20f
              directionalDrop >= 12f -> 1.32f // Card inside is clearly brighter than exterior background
              abs(directionalDrop) < 15f -> 1.0f // Near-white wall bevel
              else -> 0.50f // Background brighter than card (avoid drifting into brighter noise)
            }

          val stepTerm = if (directionalDrop >= 10f) max(directionalDrop, colorStep * 1.2f) else max(lumaStep * 0.75f, colorStep)
          val score = (stepTerm + bevelValley * 1.25f + cannyBonus) * polarityMult
          scanScores[idx] = score
          if (score > bestScore) {
            bestScore = score
            bestIdx = idx
          }
        }
        if (bestScore >= 10.0f) {
          var subS = (bestIdx - scanHalf).toFloat()
          if (bestIdx in 1..(scanLen - 2)) {
            val sPrev = scanScores[bestIdx - 1]
            val sNext = scanScores[bestIdx + 1]
            val denom = 2f * (sPrev - 2f * bestScore + sNext)
            if (denom < -1e-3f) {
              val offset = ((sPrev - sNext) / denom).coerceIn(-0.5f, 0.5f)
              subS += offset
            }
          }
          samples.add(EdgeSamplePoint(bx + nx * subS, by + ny * subS, weight = (bestScore / 20f).coerceIn(0.5f, 3f)))
        }
      }

      allSamples[edgeIdx] = samples
      val fitted = fitLineRansac2D(samples, seed = 0x1234L + edgeIdx, inlierThresholdPx = 1.8f, totalStations = stations)
      lines[edgeIdx] = fitted
      confs[edgeIdx] = fitted?.confidence ?: (samples.size.toFloat() / stations * 0.4f)
    }

    var reconstructedEdges = 0
    val validCount = lines.count { it != null && it.inlierCount >= 8 }
    if (validCount == 3) {
      val weakIdx = lines.indexOfFirst { it == null || it.inlierCount < 8 }
      val oppIdx = (weakIdx + 2) % 4
      val adjA = lines[(weakIdx + 1) % 4]
      val adjB = lines[(weakIdx + 3) % 4]
      val opp = lines[oppIdx]
      if (opp != null && adjA != null && adjB != null) {
        val p1 = intersectLines2D(opp, adjA)
        val p2 = intersectLines2D(opp, adjB)
        if (p1 != null && p2 != null) {
          val oppLen = hypot(p2.x - p1.x, p2.y - p1.y)
          val targetSpan =
            if (weakIdx == 0 || weakIdx == 2) oppLen / MagicPipelineConstants.CARD_ASPECT_RATIO
            else oppLen * MagicPipelineConstants.CARD_ASPECT_RATIO
          val seedEdgeMidX = (corners[weakIdx].x + corners[(weakIdx + 1) % 4].x) * 0.5f
          val seedEdgeMidY = (corners[weakIdx].y + corners[(weakIdx + 1) % 4].y) * 0.5f
          val oppMidX = (p1.x + p2.x) * 0.5f
          val oppMidY = (p1.y + p2.y) * 0.5f
          val sign = if ((seedEdgeMidX - oppMidX) * opp.nx + (seedEdgeMidY - oppMidY) * opp.ny >= 0f) 1f else -1f
          val dNew = -(opp.nx * (oppMidX + sign * opp.nx * targetSpan) + opp.ny * (oppMidY + sign * opp.ny * targetSpan))
          lines[weakIdx] = FittedLine2D(opp.nx, opp.ny, dNew, inlierCount = 8, totalSamples = stations)
          confs[weakIdx] = ((confs[oppIdx] + confs[(weakIdx + 1) % 4] + confs[(weakIdx + 3) % 4]) / 3f) * 0.85f
          reconstructedEdges = 1
        }
      }
    } else if (validCount == 2) {
      // Extrapolate 2 missing/occluded edges using visible edges + standard 5:7 aspect ratio
      val validIndices = (0 until 4).filter { lines[it] != null && lines[it]!!.inlierCount >= 8 }
      val iA = validIndices[0]
      val iB = validIndices[1]
      val lA = lines[iA]!!
      val lB = lines[iB]!!
      if ((iA + 2) % 4 == iB) {
        // Two opposite edges visible (e.g. left & right): recover midpoint + span, infer perpendicular edges via 5:7
        val avgSideA = hypot(corners[(iA + 1) % 4].x - corners[iA].x, corners[(iA + 1) % 4].y - corners[iA].y)
        val avgSideB = hypot(corners[(iB + 1) % 4].x - corners[iB].x, corners[(iB + 1) % 4].y - corners[iB].y)
        val oppMidDist = abs((lA.nx * qCx + lA.ny * qCy + lA.d)) + abs((lB.nx * qCx + lB.ny * qCy + lB.d))
        val targetOrthoSpan =
          if (iA == 1 || iA == 3) oppMidDist / MagicPipelineConstants.CARD_ASPECT_RATIO
          else oppMidDist * MagicPipelineConstants.CARD_ASPECT_RATIO
        if (targetOrthoSpan >= 40f && max(avgSideA, avgSideB) >= 40f) {
          val miss1 = (iA + 1) % 4
          val miss2 = (iA + 3) % 4
          // Use orientation from average tangent of visible opposite lines
          var tx = -lA.ny; var ty = lA.nx
          val sxMid = (corners[miss1].x + corners[(miss1 + 1) % 4].x) * 0.5f - qCx
          val syMid = (corners[miss1].y + corners[(miss1 + 1) % 4].y) * 0.5f - qCy
          if (tx * sxMid + ty * syMid < 0f) { tx = -tx; ty = -ty }
          val halfSpan = targetOrthoSpan * 0.5f
          lines[miss1] = FittedLine2D(tx, ty, -(tx * (qCx + tx * halfSpan) + ty * (qCy + ty * halfSpan)), 8, stations)
          lines[miss2] = FittedLine2D(tx, ty, -(tx * (qCx - tx * halfSpan) + ty * (qCy - ty * halfSpan)), 8, stations)
          val cAvg = (confs[iA] + confs[iB]) * 0.40f
          confs[miss1] = cAvg; confs[miss2] = cAvg
          reconstructedEdges = 2
        }
      } else {
        // Two adjacent edges intersecting at corner (e.g. top + left when thumb covers bottom and glare hits right)
        val pivotCorner = intersectLines2D(lA, lB)
        if (pivotCorner != null) {
          val seedW = (hypot(corners[1].x - corners[0].x, corners[1].y - corners[0].y) +
            hypot(corners[2].x - corners[3].x, corners[2].y - corners[3].y)) * 0.5f
          val seedH = (hypot(corners[3].x - corners[0].x, corners[3].y - corners[0].y) +
            hypot(corners[2].x - corners[1].x, corners[2].y - corners[1].y)) * 0.5f
          val horizIdx = if (iA == 0 || iA == 2) iA else iB
          val vertIdx = if (horizIdx == iA) iB else iA
          val oppHIdx = (horizIdx + 2) % 4
          val oppVIdx = (vertIdx + 2) % 4
          val lHoriz = lines[horizIdx]!!
          val lVert = lines[vertIdx]!!
          // Enforce standard 5:7 proportion based on stronger edge estimate or seed average
          val useW = seedW.coerceAtLeast(36f)
          val useH = (useW / MagicPipelineConstants.CARD_ASPECT_RATIO).coerceAtLeast(seedH * 0.85f)
          val oppHMidX = (corners[oppHIdx].x + corners[(oppHIdx + 1) % 4].x) * 0.5f
          val oppHMidY = (corners[oppHIdx].y + corners[(oppHIdx + 1) % 4].y) * 0.5f
          val signH = if ((oppHMidX - pivotCorner.x) * lHoriz.nx + (oppHMidY - pivotCorner.y) * lHoriz.ny >= 0f) 1f else -1f
          val oppVMidX = (corners[oppVIdx].x + corners[(oppVIdx + 1) % 4].x) * 0.5f
          val oppVMidY = (corners[oppVIdx].y + corners[(oppVIdx + 1) % 4].y) * 0.5f
          val signV = if ((oppVMidX - pivotCorner.x) * lVert.nx + (oppVMidY - pivotCorner.y) * lVert.ny >= 0f) 1f else -1f
          lines[oppHIdx] = FittedLine2D(
            lHoriz.nx,
            lHoriz.ny,
            -(lHoriz.nx * (pivotCorner.x + signH * lHoriz.nx * useH) + lHoriz.ny * (pivotCorner.y + signH * lHoriz.ny * useH)),
            8,
            stations,
          )
          lines[oppVIdx] = FittedLine2D(
            lVert.nx,
            lVert.ny,
            -(lVert.nx * (pivotCorner.x + signV * lVert.nx * useW) + lVert.ny * (pivotCorner.y + signV * lVert.ny * useW)),
            8,
            stations,
          )
          val cAvg = (confs[horizIdx] + confs[vertIdx]) * 0.38f
          confs[oppHIdx] = cAvg; confs[oppVIdx] = cAvg
          reconstructedEdges = 2
        }
      }
    }

    var maxCurvatureFrac = 0f
    for (edgeIdx in 0 until 4) {
      val line = lines[edgeIdx] ?: continue
      val pts = allSamples[edgeIdx]
      if (pts.size >= 14 && cardShortSide > 30f) {
        val devs = pts.map { abs(line.nx * it.x + line.ny * it.y + line.d) }.sorted()
        val p90 = devs[(devs.size * 0.90f).toInt().coerceIn(0, devs.lastIndex)]
        val devFrac = p90 / cardShortSide
        if (devFrac > maxCurvatureFrac) maxCurvatureFrac = devFrac
      }
    }

    val avgConf = (confs[0] + confs[1] + confs[2] + confs[3]) * 0.25f
    val l0 = lines[0]; val l1 = lines[1]; val l2 = lines[2]; val l3 = lines[3]
    if (l0 == null || l1 == null || l2 == null || l3 == null) {
      return RansacEdgeFitOutcome(null, avgConf, maxCurvatureFrac, reconstructedEdges)
    }

    val tl = intersectLines2D(l3, l0) ?: return RansacEdgeFitOutcome(null, avgConf, maxCurvatureFrac, reconstructedEdges)
    val tr = intersectLines2D(l0, l1) ?: return RansacEdgeFitOutcome(null, avgConf, maxCurvatureFrac, reconstructedEdges)
    val br = intersectLines2D(l1, l2) ?: return RansacEdgeFitOutcome(null, avgConf, maxCurvatureFrac, reconstructedEdges)
    val bl = intersectLines2D(l2, l3) ?: return RansacEdgeFitOutcome(null, avgConf, maxCurvatureFrac, reconstructedEdges)

    val ordered = DetectedCardQuad.orderPortraitQuad(listOf(tl, tr, br, bl))
    val valid = validateQuadGeometryAgainstGuide(ordered, guideQuad)
    return RansacEdgeFitOutcome(if (valid) ordered else null, avgConf, maxCurvatureFrac, reconstructedEdges)
  }

  internal fun fitLineRansac2D(
    points: List<EdgeSamplePoint>,
    seed: Long = 0x99887766L,
    inlierThresholdPx: Float = 2.0f,
    iterations: Int = 48,
    totalStations: Int = points.size,
  ): FittedLine2D? {
    if (points.size < 6) return null

    var rng = seed xor 0x6E3779B97F4A7C15L
    var bestNx = 0f; var bestNy = 1f; var bestD = 0f
    var bestScore = -1f
    var bestInliers = 0

    val n = points.size
    for (it in 0 until iterations) {
      rng = rng xor (rng shl 13); rng = rng xor (rng ushr 7); rng = rng xor (rng shl 17)
      val i1 = ((rng and 0x7FFFFFFFL) % n).toInt()
      rng = rng xor (rng shl 13); rng = rng xor (rng ushr 7); rng = rng xor (rng shl 17)
      val i2 = ((rng and 0x7FFFFFFFL) % n).toInt()
      if (i1 == i2) continue

      val p1 = points[i1]
      val p2 = points[i2]
      val dx = p2.x - p1.x
      val dy = p2.y - p1.y
      val len = hypot(dx, dy)
      if (len < 6f) continue

      val nx = -dy / len
      val ny = dx / len
      val d = -(nx * p1.x + ny * p1.y)

      var score = 0f
      var cnt = 0
      for (p in points) {
        val dist = abs(nx * p.x + ny * p.y + d)
        if (dist <= inlierThresholdPx) {
          score += p.weight * (1f - 0.25f * (dist / inlierThresholdPx))
          cnt++
        }
      }
      if (score > bestScore) {
        bestScore = score
        bestInliers = cnt
        bestNx = nx; bestNy = ny; bestD = d
      }
    }

    if (bestInliers < 6) return null

    var wSum = 0.0; var mx = 0.0; var my = 0.0
    for (p in points) {
      if (abs(bestNx * p.x + bestNy * p.y + bestD) <= inlierThresholdPx) {
        val w = p.weight.toDouble()
        wSum += w
        mx += p.x * w
        my += p.y * w
      }
    }
    if (wSum <= 1e-6) return null
    mx /= wSum; my /= wSum

    var sxx = 0.0; var sxy = 0.0; var syy = 0.0
    for (p in points) {
      if (abs(bestNx * p.x + bestNy * p.y + bestD) <= inlierThresholdPx) {
        val w = p.weight.toDouble()
        val ux = p.x - mx
        val uy = p.y - my
        sxx += w * ux * ux
        sxy += w * ux * uy
        syy += w * uy * uy
      }
    }

    val theta = 0.5 * kotlin.math.atan2(2.0 * sxy, sxx - syy)
    val tx = kotlin.math.cos(theta)
    val ty = kotlin.math.sin(theta)
    val rNx = (-ty).toFloat()
    val rNy = tx.toFloat()
    val rD = (-(rNx * mx + rNy * my)).toFloat()

    return FittedLine2D(rNx, rNy, rD, bestInliers, totalStations)
  }

  internal fun intersectLines2D(l1: FittedLine2D, l2: FittedLine2D): PointF2D? {
    val det = l1.nx * l2.ny - l1.ny * l2.nx
    if (abs(det) < 1e-4f) return null
    val x = (l1.ny * l2.d - l2.ny * l1.d) / det
    val y = (l2.nx * l1.d - l1.nx * l2.d) / det
    return PointF2D(x, y)
  }

  internal fun validateQuadGeometryAgainstGuide(
    quad: DetectedCardQuad,
    guide: DetectedCardQuad,
    mode: DetectionMode = DetectionMode.CLASSIC,
  ): Boolean {
    @Suppress("UNUSED_VARIABLE")
    val unusedMode = mode
    val pts = listOf(quad.topLeft, quad.topRight, quad.bottomRight, quad.bottomLeft)
    var sign = 0
    for (i in 0 until 4) {
      val a = pts[i]
      val b = pts[(i + 1) % 4]
      val c = pts[(i + 2) % 4]
      val cross = (b.x - a.x) * (c.y - b.y) - (b.y - a.y) * (c.x - b.x)
      if (abs(cross) < 1e-4f) return false
      val s = if (cross > 0f) 1 else -1
      if (sign == 0) sign = s else if (sign != s) return false
    }

    for (i in 0 until 4) {
      val prev = pts[(i + 3) % 4]
      val cur = pts[i]
      val next = pts[(i + 1) % 4]
      val v1x = prev.x - cur.x; val v1y = prev.y - cur.y
      val v2x = next.x - cur.x; val v2y = next.y - cur.y
      val l1 = hypot(v1x, v1y); val l2 = hypot(v2x, v2y)
      if (l1 < 20f || l2 < 20f) return false
      val cosA = ((v1x * v2x + v1y * v2y) / (l1 * l2)).coerceIn(-1f, 1f)
      val deg = Math.toDegrees(acos(cosA.toDouble())).toFloat()
      if (deg < MagicPipelineConstants.CLASSIC_MIN_CORNER_ANGLE_DEG || deg > MagicPipelineConstants.CLASSIC_MAX_CORNER_ANGLE_DEG) {
        return false
      }
    }

    val topW = hypot(quad.topRight.x - quad.topLeft.x, quad.topRight.y - quad.topLeft.y)
    val botW = hypot(quad.bottomRight.x - quad.bottomLeft.x, quad.bottomRight.y - quad.bottomLeft.y)
    val leftH = hypot(quad.bottomLeft.x - quad.topLeft.x, quad.bottomLeft.y - quad.topLeft.y)
    val rightH = hypot(quad.bottomRight.x - quad.topRight.x, quad.bottomRight.y - quad.topRight.y)
    val wTaper = abs(topW - botW) / max(topW, botW).coerceAtLeast(1f)
    val hTaper = abs(leftH - rightH) / max(leftH, rightH).coerceAtLeast(1f)
    if (wTaper > 0.22f || hTaper > 0.22f) return false

    val avgW = (topW + botW) * 0.5f
    val avgH = (leftH + rightH) * 0.5f
    val ratio = avgW / avgH.coerceAtLeast(1f)
    if (ratio !in MagicPipelineConstants.CLASSIC_MIN_ASPECT_RATIO..MagicPipelineConstants.CLASSIC_MAX_ASPECT_RATIO) {
      return false
    }

    val qArea = avgW * avgH
    val gW = (hypot(guide.topRight.x - guide.topLeft.x, guide.topRight.y - guide.topLeft.y) +
      hypot(guide.bottomRight.x - guide.bottomLeft.x, guide.bottomRight.y - guide.bottomLeft.y)) * 0.5f
    val gH = (hypot(guide.bottomLeft.x - guide.topLeft.x, guide.bottomLeft.y - guide.topLeft.y) +
      hypot(guide.bottomRight.x - guide.topRight.x, guide.bottomRight.y - guide.topRight.y)) * 0.5f
    val gArea = (gW * gH).coerceAtLeast(1f)
    if (qArea < gArea * 0.52f || qArea > gArea * 1.55f) return false

    val qCx = pts.map { it.x }.average().toFloat()
    val qCy = pts.map { it.y }.average().toFloat()
    val gCx = (guide.topLeft.x + guide.topRight.x + guide.bottomRight.x + guide.bottomLeft.x) * 0.25f
    val gCy = (guide.topLeft.y + guide.topRight.y + guide.bottomRight.y + guide.bottomLeft.y) * 0.25f
    if (hypot(qCx - gCx, qCy - gCy) > max(gW, gH) * 0.28f) return false

    return true
  }

  internal fun measureMultiEdgeBoundarySupport(multiEdge: Mat, quad: DetectedCardQuad): Float {
    val w = multiEdge.cols(); val h = multiEdge.rows()
    val data = ByteArray(w * h)
    multiEdge.get(0, 0, data)
    val corners = listOf(quad.topLeft, quad.topRight, quad.bottomRight, quad.bottomLeft)
    var hits = 0
    var total = 0
    for (edgeIdx in 0 until 4) {
      val a = corners[edgeIdx]; val b = corners[(edgeIdx + 1) % 4]
      for (k in 0 until 20) {
        val t = 0.14f + (0.72f * k / 19f)
        val cx = (a.x + (b.x - a.x) * t).roundToInt()
        val cy = (a.y + (b.y - a.y) * t).roundToInt()
        var hit = false
        for (dy in -3..3) {
          val yy = (cy + dy).coerceIn(0, h - 1)
          for (dx in -3..3) {
            val xx = (cx + dx).coerceIn(0, w - 1)
            if (data[yy * w + xx] != 0.toByte()) { hit = true; break }
          }
          if (hit) break
        }
        if (hit) hits++
        total++
      }
    }
    return if (total > 0) hits.toFloat() / total else 0f
  }

  internal data class LowResIllumResult(val illumMap: Mat, val paperBgr: DoubleArray)

  internal fun buildDilatedHandExclusionForIllum(
    unifiedHandMaskRoi: ByteArray?,
    roiW: Int,
    roiH: Int,
    illumQuadInRoi: DetectedCardQuad,
    illumW: Int,
    illumH: Int,
  ): BooleanArray? {
    if (unifiedHandMaskRoi == null || unifiedHandMaskRoi.size != roiW * roiH) return null
    val handMat = Mat(roiH, roiW, CvType.CV_8UC1).apply { put(0, 0, unifiedHandMaskRoi) }
    val srcPts = MatOfPoint2f(
      Point(illumQuadInRoi.topLeft.x.toDouble(), illumQuadInRoi.topLeft.y.toDouble()),
      Point(illumQuadInRoi.topRight.x.toDouble(), illumQuadInRoi.topRight.y.toDouble()),
      Point(illumQuadInRoi.bottomRight.x.toDouble(), illumQuadInRoi.bottomRight.y.toDouble()),
      Point(illumQuadInRoi.bottomLeft.x.toDouble(), illumQuadInRoi.bottomLeft.y.toDouble()),
    )
    val dstPts = MatOfPoint2f(
      Point(0.0, 0.0),
      Point(illumW.toDouble(), 0.0),
      Point(illumW.toDouble(), illumH.toDouble()),
      Point(0.0, illumH.toDouble()),
    )
    val h = Imgproc.getPerspectiveTransform(srcPts, dstPts)
    val warpedHand = Mat()
    Imgproc.warpPerspective(handMat, warpedHand, h, Size(illumW.toDouble(), illumH.toDouble()), Imgproc.INTER_LINEAR, Core.BORDER_CONSTANT, Scalar(0.0))
    val k = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(7.0, 7.0))
    Imgproc.dilate(warpedHand, warpedHand, k)
    k.release(); srcPts.release(); dstPts.release(); h.release(); handMat.release()

    val bytes = ByteArray(illumW * illumH)
    warpedHand.get(0, 0, bytes)
    warpedHand.release()
    return BooleanArray(illumW * illumH) { i -> (bytes[i].toInt() and 0xFF) >= 32 }
  }

  internal fun buildFlatHandExclusionMask(
    unifiedHandMaskRoi: ByteArray?,
    roiW: Int,
    roiH: Int,
    workW: Int,
    workH: Int,
    hRoiToFlat: Mat,
    targetW: Int,
    targetH: Int,
  ): BooleanArray? {
    if (unifiedHandMaskRoi == null || unifiedHandMaskRoi.size != roiW * roiH) return null
    val handMat = Mat(roiH, roiW, CvType.CV_8UC1).apply { put(0, 0, unifiedHandMaskRoi) }
    val flatMask = Mat()
    Imgproc.warpPerspective(
      handMat,
      flatMask,
      hRoiToFlat,
      Size(workW.toDouble(), workH.toDouble()),
      Imgproc.INTER_NEAREST,
      Core.BORDER_CONSTANT,
      Scalar(0.0),
    )
    handMat.release()
    val resized = Mat()
    Imgproc.resize(
      flatMask,
      resized,
      Size(targetW.toDouble(), targetH.toDouble()),
      0.0,
      0.0,
      Imgproc.INTER_NEAREST,
    )
    flatMask.release()
    val k = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(9.0, 9.0))
    Imgproc.dilate(resized, resized, k)
    k.release()
    val bytes = ByteArray(targetW * targetH)
    resized.get(0, 0, bytes)
    resized.release()
    return BooleanArray(targetW * targetH) { i -> (bytes[i].toInt() and 0xFF) >= 32 }
  }

  /**
   * Builds a smooth paper illumination map directly from the warped blank card:
   * - Strictly excludes [handExcludedMask] (dilated hand mask M) AND non-paper pixels
   * - 2-pass robust 2D quadratic polynomial fit & extrapolation across the masked hand hole
   * - Clamped broad median + Gaussian smooth to preserve lighting gradients without finger taint.
   */
  internal fun buildBlankPaperIlluminationMap(
    smallRealBgr: Mat,
    handExcludedMask: BooleanArray? = null,
  ): LowResIllumResult {
    val w = smallRealBgr.cols()
    val h = smallRealBgr.rows()
    val realBytes = ByteArray(w * h * 3)
    smallRealBgr.get(0, 0, realBytes)

    val lumas = ArrayList<Double>(w * h)
    val warmLumas = ArrayList<Double>(w * h)
    val warmBs = ArrayList<Int>(w * h)
    val warmGs = ArrayList<Int>(w * h)
    val warmRs = ArrayList<Int>(w * h)
    for (i in 0 until w * h) {
      if (handExcludedMask != null && handExcludedMask[i]) continue
      val p = i * 3
      val b = realBytes[p].toInt() and 0xFF
      val g = realBytes[p + 1].toInt() and 0xFF
      val r = realBytes[p + 2].toInt() and 0xFF
      val spread = max(r, max(g, b)) - min(r, min(g, b))
      val luma = 0.299 * r + 0.587 * g + 0.114 * b
      if (luma >= 75.0 && spread <= 36) lumas.add(luma)
      if (luma >= 75.0 && spread <= 74) {
        warmLumas.add(luma); warmBs.add(b); warmGs.add(g); warmRs.add(r)
      }
    }
    val useWarmTolerance = lumas.size < max(24, (w * h) / 14) && warmLumas.isNotEmpty()
    val medPaperLuma =
      if (!useWarmTolerance && lumas.isNotEmpty()) lumas.sorted()[lumas.size / 2]
      else if (warmLumas.isNotEmpty()) warmLumas.sorted()[warmLumas.size / 2]
      else 195.0
    val refB = if (warmBs.isNotEmpty()) warmBs.sorted()[warmBs.size / 2] else 195
    val refG = if (warmGs.isNotEmpty()) warmGs.sorted()[warmGs.size / 2] else 195
    val refR = if (warmRs.isNotEmpty()) warmRs.sorted()[warmRs.size / 2] else 195

    val cleanPaper = BooleanArray(w * h)
    var sumB = 0.0; var sumG = 0.0; var sumR = 0.0; var cnt = 0
    for (y in 1 until h - 1) {
      for (x in 1 until w - 1) {
        val idx = y * w + x
        if (handExcludedMask != null && handExcludedMask[idx]) continue
        val p = idx * 3
        val b = realBytes[p].toInt() and 0xFF
        val g = realBytes[p + 1].toInt() and 0xFF
        val r = realBytes[p + 2].toInt() and 0xFF
        val spread = max(r, max(g, b)) - min(r, min(g, b))
        val luma = 0.299 * r + 0.587 * g + 0.114 * b
        val colorDist = sqrt(((b - refB) * (b - refB) + (g - refG) * (g - refG) + (r - refR) * (r - refR)).toDouble())
        val isPaper =
          luma >= max(75.0, medPaperLuma - 45.0) &&
            (spread <= 36 || (useWarmTolerance && spread <= 74 && colorDist <= 34.0))
        if (isPaper) {
          cleanPaper[idx] = true
          sumB += b; sumG += g; sumR += r; cnt++
        }
      }
    }
    val paperMean =
      if (cnt > 0) doubleArrayOf(sumB / cnt, sumG / cnt, sumR / cnt)
      else doubleArrayOf(refB.toDouble(), refG.toDouble(), refR.toDouble())

    val polyBytes = fitRobustQuadraticIllum2D(realBytes, cleanPaper, w, h, paperMean)

    val filledBytes = ByteArray(w * h * 3)
    for (idx in 0 until w * h) {
      val p = idx * 3
      if (cleanPaper[idx]) {
        filledBytes[p] = realBytes[p]
        filledBytes[p + 1] = realBytes[p + 1]
        filledBytes[p + 2] = realBytes[p + 2]
      } else {
        filledBytes[p] = polyBytes[p]
        filledBytes[p + 1] = polyBytes[p + 1]
        filledBytes[p + 2] = polyBytes[p + 2]
      }
    }

    val filledMat = Mat(h, w, CvType.CV_8UC3)
    filledMat.put(0, 0, filledBytes)
    val medMat = Mat()
    val smoothMat = Mat()
    Imgproc.medianBlur(filledMat, medMat, 19)
    Imgproc.GaussianBlur(medMat, smoothMat, Size(15.0, 15.0), 5.0, 5.0, Core.BORDER_REPLICATE)
    filledMat.release(); medMat.release()

    val smoothBytes = ByteArray(w * h * 3)
    smoothMat.get(0, 0, smoothBytes)
    smoothMat.release()

    val outBytes = ByteArray(w * h * 3)
    for (i in outBytes.indices) {
      val polyV = polyBytes[i].toInt() and 0xFF
      val smV = smoothBytes[i].toInt() and 0xFF
      val dev = (smV - polyV).coerceIn(-12, 4)
      outBytes[i] = (polyV + dev).coerceIn(45, 255).toByte()
    }

    val illumOut = Mat(h, w, CvType.CV_8UC3)
    illumOut.put(0, 0, outBytes)
    return LowResIllumResult(illumOut, paperMean)
  }

  internal fun fitRobustQuadraticIllum2D(
    realBgr: ByteArray,
    validMask: BooleanArray,
    w: Int,
    h: Int,
    fallbackMean: DoubleArray,
  ): ByteArray {
    val coeffs = Array(3) { c -> doubleArrayOf(fallbackMean[c], 0.0, 0.0, 0.0, 0.0, 0.0) }
    val invW = if (w > 1) 2.0 / (w - 1) else 0.0
    val invH = if (h > 1) 2.0 / (h - 1) else 0.0

    for (ch in 0 until 3) {
      var mask = validMask
      for (pass in 0 until 2) {
        val ata = Array(6) { DoubleArray(6) }
        val atb = DoubleArray(6)
        var inliers = 0
        for (y in 0 until h) {
          val v = y * invH - 1.0
          val v2 = v * v
          for (x in 0 until w) {
            val idx = y * w + x
            if (!mask[idx]) continue
            val u = x * invW - 1.0
            val basis = doubleArrayOf(1.0, u, v, u * u, u * v, v2)
            val valC = (realBgr[idx * 3 + ch].toInt() and 0xFF).toDouble()
            for (r in 0 until 6) {
              val br = basis[r]
              atb[r] += br * valC
              for (col in r until 6) {
                ata[r][col] += br * basis[col]
              }
            }
            inliers++
          }
        }
        if (inliers < 24) break
        for (r in 0 until 6) {
          for (col in 0 until r) ata[r][col] = ata[col][r]
          ata[r][r] += 1e-4
        }
        val solved = solve6x6Linear(ata, atb) ?: break
        coeffs[ch] = solved

        if (pass == 0) {
          val nextMask = BooleanArray(w * h)
          var kept = 0
          for (y in 0 until h) {
            val v = y * invH - 1.0
            val v2 = v * v
            for (x in 0 until w) {
              val idx = y * w + x
              if (!validMask[idx]) continue
              val u = x * invW - 1.0
              val pred = solved[0] + solved[1] * u + solved[2] * v + solved[3] * u * u + solved[4] * u * v + solved[5] * v2
              val actual = (realBgr[idx * 3 + ch].toInt() and 0xFF).toDouble()
              if (abs(actual - pred) <= 9.5) {
                nextMask[idx] = true
                kept++
              }
            }
          }
          if (kept >= 24) mask = nextMask
        }
      }
    }

    val out = ByteArray(w * h * 3)
    for (y in 0 until h) {
      val v = y * invH - 1.0
      val v2 = v * v
      for (x in 0 until w) {
        val u = x * invW - 1.0
        val u2 = u * u
        val uv = u * v
        val p = (y * w + x) * 3
        for (ch in 0 until 3) {
          val k = coeffs[ch]
          val valF = k[0] + k[1] * u + k[2] * v + k[3] * u2 + k[4] * uv + k[5] * v2
          out[p + ch] = valF.roundToInt().coerceIn(45, 255).toByte()
        }
      }
    }
    return out
  }

  private fun solve6x6Linear(a: Array<DoubleArray>, b: DoubleArray): DoubleArray? {
    val n = 6
    val m = Array(n) { r -> DoubleArray(n + 1) { c -> if (c < n) a[r][c] else b[r] } }
    for (col in 0 until n) {
      var pivot = col
      for (r in col + 1 until n) {
        if (abs(m[r][col]) > abs(m[pivot][col])) pivot = r
      }
      if (abs(m[pivot][col]) < 1e-8) return null
      val tmp = m[col]; m[col] = m[pivot]; m[pivot] = tmp
      val div = m[col][col]
      for (c in col..n) m[col][c] /= div
      for (r in 0 until n) {
        if (r == col) continue
        val f = m[r][col]
        for (c in col..n) m[r][c] -= f * m[col][c]
      }
    }
    return DoubleArray(n) { r -> m[r][n] }
  }

  internal data class RoiSceneStats(
    val paperB: Double,
    val paperG: Double,
    val paperR: Double,
    val shadowFloor: Double,
    val blurSigma: Double,
    val noiseSigma: Double,
  )

  internal fun measureBlankCardSceneStats(
    roiBgr: Mat,
    flatBlankBgr: Mat,
    basePts: List<PointF2D>,
    paperMean: DoubleArray,
    flatHandExcluded: BooleanArray? = null,
  ): RoiSceneStats {
    val pw = 240; val ph = 336
    val patch = Mat()
    Imgproc.resize(flatBlankBgr, patch, Size(pw.toDouble(), ph.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
    val gray = Mat()
    Imgproc.cvtColor(patch, gray, Imgproc.COLOR_BGR2GRAY)

    val gMax = Mat(); val gMin = Mat(); val gRange = Mat(); val flatPaperMask = Mat()
    val rK = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(5.0, 5.0))
    Imgproc.dilate(gray, gMax, rK)
    Imgproc.erode(gray, gMin, rK)
    rK.release()
    Core.subtract(gMax, gMin, gRange)
    Core.inRange(gRange, Scalar(0.0), Scalar(18.0), flatPaperMask)
    gMax.release(); gMin.release(); gRange.release()

    if (flatHandExcluded != null && flatHandExcluded.size == pw * ph) {
      val maskBytes = ByteArray(pw * ph)
      flatPaperMask.get(0, 0, maskBytes)
      for (i in maskBytes.indices) {
        if (flatHandExcluded[i]) maskBytes[i] = 0
      }
      flatPaperMask.put(0, 0, maskBytes)
    }

    val marginRect = Rect(24, 30, pw - 48, ph - 60)
    val interiorGray = gray.submat(marginRect)
    val paperOnlySub = flatPaperMask.submat(marginRect)

    val lowPass = Mat(); val diff = Mat(); val nMean = MatOfDouble(); val nStd = MatOfDouble()
    Imgproc.GaussianBlur(interiorGray, lowPass, Size(5.0, 5.0), 1.0)
    Core.subtract(interiorGray, lowPass, diff, Mat(), CvType.CV_16SC1)
    val paperPxCount = Core.countNonZero(paperOnlySub)
    if (paperPxCount >= 200) {
      Core.meanStdDev(diff, nMean, nStd, paperOnlySub)
    } else {
      Core.meanStdDev(diff, nMean, nStd)
    }
    val noiseSigma = (nStd.get(0, 0)[0] * 1.15).coerceIn(1.0, MagicPipelineConstants.GRAIN_MAX_SIGMA)
    lowPass.release(); diff.release(); nMean.release(); nStd.release()

    val edgeSharpness = measureCardEdgeSharpness(roiBgr, basePts)
    val lap16 = Mat(); val lMean = MatOfDouble(); val lStd = MatOfDouble()
    Imgproc.Laplacian(interiorGray, lap16, CvType.CV_16S)
    Core.meanStdDev(lap16, lMean, lStd)
    val paperAvg = ((paperMean[0] + paperMean[1] + paperMean[2]) / 3.0).coerceAtLeast(80.0)
    val lapNorm = (lStd.get(0, 0)[0] / paperAvg).coerceIn(0.02, 0.40)
    val shadowFloor =
      if (paperPxCount >= 200) {
        val subW = interiorGray.cols(); val subH = interiorGray.rows()
        val gArr = ByteArray(subW * subH); val mArr = ByteArray(subW * subH)
        interiorGray.get(0, 0, gArr); paperOnlySub.get(0, 0, mArr)
        val vals = ArrayList<Int>(paperPxCount)
        for (i in gArr.indices) if (mArr[i] != 0.toByte()) vals.add(gArr[i].toInt() and 0xFF)
        vals.sort()
        val p5 = vals[(vals.size * 0.05).toInt().coerceIn(0, vals.lastIndex)].toDouble()
        p5.coerceIn(14.0, 58.0)
      } else {
        Core.minMaxLoc(interiorGray).minVal.coerceIn(14.0, 58.0)
      }

    val blurSigma = computeAdaptiveBlurSigma(edgeSharpness, lapNorm)

    flatPaperMask.release(); paperOnlySub.release()
    patch.release(); gray.release(); interiorGray.release()
    lap16.release(); lMean.release(); lStd.release()

    return RoiSceneStats(
      paperB = paperMean[0].coerceIn(65.0, 250.0),
      paperG = paperMean[1].coerceIn(65.0, 250.0),
      paperR = paperMean[2].coerceIn(65.0, 250.0),
      shadowFloor = shadowFloor,
      blurSigma = blurSigma,
      noiseSigma = noiseSigma,
    )
  }

  internal fun computeAdaptiveBlurSigma(edgeSharpness: Double?, lapNormStd: Double): Double {
    val lapSharpness = (lapNormStd * 2.2).coerceIn(0.05, 0.50)
    val combined =
      if (edgeSharpness != null) 0.90 * edgeSharpness + 0.10 * lapSharpness
      else lapSharpness
    return ((0.27 - combined) * 3.0).coerceIn(0.0, 0.95)
  }

  internal fun measureCardEdgeSharpness(roiBgr: Mat, pts: List<PointF2D>): Double? {
    val w = roiBgr.cols()
    val h = roiBgr.rows()
    val gray = Mat()
    Imgproc.cvtColor(roiBgr, gray, Imgproc.COLOR_BGR2GRAY)
    val data = ByteArray(w * h)
    gray.get(0, 0, data)
    gray.release()

    fun gAt(x: Float, y: Float): Int {
      val xi = x.roundToInt().coerceIn(0, w - 1)
      val yi = y.roundToInt().coerceIn(0, h - 1)
      return data[yi * w + xi].toInt() and 0xFF
    }

    val qCx = pts.map { it.x }.average().toFloat()
    val qCy = pts.map { it.y }.average().toFloat()
    val slopes = ArrayList<Double>(48)

    for (edgeIdx in 0 until 4) {
      val a = pts[edgeIdx]
      val b = pts[(edgeIdx + 1) % 4]
      val edx = b.x - a.x; val edy = b.y - a.y
      val len = hypot(edx, edy)
      if (len < 40f) continue
      var nx = edy / len; var ny = -edx / len
      val midX = (a.x + b.x) * 0.5f; val midY = (a.y + b.y) * 0.5f
      if ((midX - qCx) * nx + (midY - qCy) * ny < 0f) { nx = -nx; ny = -ny }

      for (k in 0 until 12) {
        val t = 0.18f + (0.64f * k / 11f)
        val bx = a.x + edx * t
        val by = a.y + edy * t
        val gIn = gAt(bx - nx * 5f, by - ny * 5f)
        val gOut = gAt(bx + nx * 5f, by + ny * 5f)
        val step = abs(gIn - gOut)
        if (step < 32) continue
        var maxLocalSlope = 0.0
        for (s in -3..3) {
          val gPrev = gAt(bx + nx * (s - 1), by + ny * (s - 1))
          val gNext = gAt(bx + nx * (s + 1), by + ny * (s + 1))
          val slope = abs(gPrev - gNext) * 0.5
          if (slope > maxLocalSlope) maxLocalSlope = slope
        }
        slopes.add((maxLocalSlope / step.toDouble()).coerceIn(0.05, 0.55))
      }
    }

    if (slopes.size < 6) return null
    slopes.sort()
    return slopes[slopes.size / 2]
  }

  internal fun insetQuadFraction(q: DetectedCardQuad, frac: Float): DetectedCardQuad {
    val cx = (q.topLeft.x + q.topRight.x + q.bottomRight.x + q.bottomLeft.x) * 0.25f
    val cy = (q.topLeft.y + q.topRight.y + q.bottomRight.y + q.bottomLeft.y) * 0.25f
    val keep = 1f - frac
    fun p(pt: PointF2D) = PointF2D(cx + (pt.x - cx) * keep, cy + (pt.y - cy) * keep)
    return DetectedCardQuad(p(q.topLeft), p(q.topRight), p(q.bottomRight), p(q.bottomLeft))
  }

  private fun estimateCardStockColor(cardBgr: Mat): FloatArray {
    val small = Mat()
    Imgproc.resize(cardBgr, small, Size(150.0, 210.0), 0.0, 0.0, Imgproc.INTER_AREA)
    val sw = small.cols(); val sh = small.rows()
    val data = ByteArray(sw * sh * 3)
    small.get(0, 0, data)
    small.release()

    val blues = ArrayList<Int>(1500)
    val greens = ArrayList<Int>(1500)
    val reds = ArrayList<Int>(1500)
    for (i in 0 until sw * sh) {
      val b = data[i * 3].toInt() and 0xFF
      val g = data[i * 3 + 1].toInt() and 0xFF
      val r = data[i * 3 + 2].toInt() and 0xFF
      val luma = 0.299f * r + 0.587f * g + 0.114f * b
      if (luma > 175f && abs(r - g) < 18 && abs(g - b) < 18) {
        blues.add(b); greens.add(g); reds.add(r)
      }
    }
    if (reds.size < 10) return floatArrayOf(216f, 220f, 220f)
    blues.sort(); greens.sort(); reds.sort()
    val idx = (reds.size * 0.78f).toInt().coerceIn(0, reds.lastIndex)
    return floatArrayOf(blues[idx].toFloat(), greens[idx].toFloat(), reds[idx].toFloat())
  }

  internal fun computeRoiBounds(imgW: Int, imgH: Int, quad: DetectedCardQuad): AndroidRect {
    val xs = floatArrayOf(quad.topLeft.x, quad.topRight.x, quad.bottomRight.x, quad.bottomLeft.x)
    val ys = floatArrayOf(quad.topLeft.y, quad.topRight.y, quad.bottomRight.y, quad.bottomLeft.y)
    val minX = xs.min(); val maxX = xs.max(); val minY = ys.min(); val maxY = ys.max()
    val padX = (maxX - minX) * MagicPipelineConstants.ROI_MARGIN_FRACTION
    val padY = (maxY - minY) * MagicPipelineConstants.ROI_MARGIN_FRACTION
    val left = ((minX - padX) * imgW).roundToInt().coerceIn(0, imgW - 2)
    val top = ((minY - padY) * imgH).roundToInt().coerceIn(0, imgH - 2)
    val right = ((maxX + padX) * imgW).roundToInt().coerceIn(left + 16, imgW)
    val bottom = ((maxY + padY) * imgH).roundToInt().coerceIn(top + 16, imgH)
    return AndroidRect(left, top, right, bottom)
  }

  internal fun toRoiQuad(q: DetectedCardQuad, roi: AndroidRect, imgW: Int, imgH: Int): DetectedCardQuad {
    fun p(pt: PointF2D) = PointF2D(pt.x * imgW - roi.left, pt.y * imgH - roi.top)
    return DetectedCardQuad(p(q.topLeft), p(q.topRight), p(q.bottomRight), p(q.bottomLeft))
  }

  internal fun toGlobalNormalizedQuad(roiQ: DetectedCardQuad, roi: AndroidRect, imgW: Int, imgH: Int): DetectedCardQuad {
    fun p(pt: PointF2D) = PointF2D(((pt.x + roi.left) / imgW).coerceIn(0f, 1f), ((pt.y + roi.top) / imgH).coerceIn(0f, 1f))
    return DetectedCardQuad(p(roiQ.topLeft), p(roiQ.topRight), p(roiQ.bottomRight), p(roiQ.bottomLeft))
  }

  internal fun warpRoiToFlat(srcBgr: Mat, quadInSrcPixels: DetectedCardQuad, fw: Int, fh: Int): Mat {
    val srcMat = MatOfPoint2f(
      Point(quadInSrcPixels.topLeft.x.toDouble(), quadInSrcPixels.topLeft.y.toDouble()),
      Point(quadInSrcPixels.topRight.x.toDouble(), quadInSrcPixels.topRight.y.toDouble()),
      Point(quadInSrcPixels.bottomRight.x.toDouble(), quadInSrcPixels.bottomRight.y.toDouble()),
      Point(quadInSrcPixels.bottomLeft.x.toDouble(), quadInSrcPixels.bottomLeft.y.toDouble()),
    )
    val dstMat = MatOfPoint2f(Point(0.0, 0.0), Point(fw.toDouble(), 0.0), Point(fw.toDouble(), fh.toDouble()), Point(0.0, fh.toDouble()))
    val h = Imgproc.getPerspectiveTransform(srcMat, dstMat)
    val flat = Mat()
    Imgproc.warpPerspective(srcBgr, flat, h, Size(fw.toDouble(), fh.toDouble()), Imgproc.INTER_AREA, Core.BORDER_REPLICATE)
    srcMat.release(); dstMat.release(); h.release()
    return flat
  }

  private fun saveBitmapPng(bmp: Bitmap, file: File) {
    runCatching { FileOutputStream(file).use { out -> bmp.compress(Bitmap.CompressFormat.PNG, 100, out) } }
  }
}
