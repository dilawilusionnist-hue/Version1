package com.example.magic

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect as AndroidRect
import android.util.Log
import com.example.model.DetectedCardQuad
import com.example.model.PipelineTimings
import com.example.model.PlayingCard
import com.example.model.PointF2D
import com.example.model.ProcessingProgressStage
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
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
 * High-speed ROI-based Ace of Diamonds detection & replacement pipeline:
 * 1) ROI contour + 4-edge subpixel line-intersection refinement around guide frame.
 * 2) Verify Ace of Diamonds on compact 450x630 flat patch (TL/BR indices + center diamond + white stock).
 * 3) Zero Photo.inpaint / ink-erasure: compute low-res 64x90 paper illumination map + single-pass
 *    Lanczos4 warp of normalized 1500x2100 card asset in ROI while MediaPipe runs in parallel at 256px.
 * 4) Inset rounded-rect mask (1.5 px) + 1 px feather + post-composite coverage check against dilated
 *    old Ace red ink (expanding corners by 2 px if any pixel stays uncovered).
 */
object AceOfDiamondsProcessor {

  private const val TAG = "ArcanaPipeline"
  const val FLAT_W = MagicPipelineConstants.FLAT_CARD_W
  const val FLAT_H = MagicPipelineConstants.FLAT_CARD_H

  private val cardStockCache = ConcurrentHashMap<String, FloatArray>(52)

  data class VerifiedAceTarget(
    val quad: DetectedCardQuad,
    val refinedFromContour: Boolean,
    val detectMs: Long = 0L,
  )

  data class ReplacementOutput(
    val resultBitmap: Bitmap,
    val timings: PipelineTimings,
    val uncoveredOldRedPixels: Int,
  )

  fun locateAndVerify(
    source: Bitmap,
    guideQuad: DetectedCardQuad,
  ): VerifiedAceTarget? {
    val t0Ns = System.nanoTime()
    if (!OpenCvInitializer.ensureLoaded()) return null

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
      val refinedLocal = refineCardQuadWithEdgeLines(roiBgr, localGuide)
      val activeLocal = refinedLocal ?: localGuide

      val vw = MagicPipelineConstants.VERIFY_FLAT_W
      val vh = MagicPipelineConstants.VERIFY_FLAT_H
      val warped = warpRoiToFlat(roiBgr, activeLocal, vw, vh)
      try {
        val verification = verifyAceOfDiamonds(warped, vw, vh)
        if (!verification.isValid) {
          if (refinedLocal != null) {
            val fallbackWarped = warpRoiToFlat(roiBgr, localGuide, vw, vh)
            try {
              val fallbackVerify = verifyAceOfDiamonds(fallbackWarped, vw, vh)
              if (fallbackVerify.isValid) {
                val oriented = if (fallbackVerify.needsRotate180) rotateQuad180(guideQuad) else guideQuad
                val detectMs = ((System.nanoTime() - t0Ns) / 1_000_000L).coerceAtLeast(1L)
                return VerifiedAceTarget(quad = oriented, refinedFromContour = false, detectMs = detectMs)
              }
            } finally {
              fallbackWarped.release()
            }
          }
          return null
        }

        val globalQuad = toGlobalNormalizedQuad(activeLocal, roiBounds, source.width, source.height)
        val oriented = if (verification.needsRotate180) rotateQuad180(globalQuad) else globalQuad
        val detectMs = ((System.nanoTime() - t0Ns) / 1_000_000L).coerceAtLeast(1L)
        return VerifiedAceTarget(quad = oriented, refinedFromContour = refinedLocal != null, detectMs = detectMs)
      } finally {
        warped.release()
      }
    } finally {
      roiBgr.release()
    }
  }

  suspend fun renderReplacement(
    context: Context,
    source: Bitmap,
    target: VerifiedAceTarget,
    chosenCard: PlayingCard,
    decodeMs: Long = 0L,
    detectMs: Long = target.detectMs,
    onStageChanged: ((ProcessingProgressStage) -> Unit)? = null,
    debugOutputDir: File? = null,
  ): ReplacementOutput = coroutineScope {
    val totalStartNs = System.nanoTime()
    if (!OpenCvInitializer.ensureLoaded()) {
      val copy = source.copy(Bitmap.Config.ARGB_8888, true)
      val total = ((System.nanoTime() - totalStartNs) / 1_000_000L) + decodeMs + detectMs
      return@coroutineScope ReplacementOutput(
        resultBitmap = copy,
        timings = PipelineTimings(decodeMs, detectMs, 0L, 0L, total),
        uncoveredOldRedPixels = 0,
      )
    }

    onStageChanged?.invoke(ProcessingProgressStage.REPLACING)

    val roiRect = computeRoiBounds(source.width, source.height, target.quad)
    val roiW = roiRect.width()
    val roiH = roiRect.height()

    // Launch MediaPipe hand segmentation (256 px) on the ROI strictly in parallel with card warp
    val handDeferred =
      async(Dispatchers.Default) {
        MediaPipeHandSegmenter.segmentHandOverQuad(
          context = context,
          photo = source,
          quad = target.quad,
          targetCropRect = roiRect,
        )
      }

    // Extract ONLY ROI pixels (not the full photo)
    val roiOrigBitmap = Bitmap.createBitmap(source, roiRect.left, roiRect.top, roiW, roiH)
    val roiRgba = Mat()
    val roiBgr = Mat()
    Utils.bitmapToMat(roiOrigBitmap, roiRgba)
    Imgproc.cvtColor(roiRgba, roiBgr, Imgproc.COLOR_RGBA2BGR)
    roiRgba.release()

    val warpStartNs = System.nanoTime()
    val localQuad = toRoiQuad(target.quad, roiRect, source.width, source.height)
    val basePts =
      listOf(
        localQuad.topLeft,
        localQuad.topRight,
        localQuad.bottomRight,
        localQuad.bottomLeft,
      )

    // 1) Low-res 64x90 paper illumination map + scene lighting stats (zero Photo.inpaint)
    val illumW = MagicPipelineConstants.ILLUMINATION_MAP_W
    val illumH = MagicPipelineConstants.ILLUMINATION_MAP_H
    val smallReal = warpRoiToFlat(roiBgr, localQuad, illumW, illumH)
    if (debugOutputDir != null) {
      debugOutputDir.mkdirs()
      val flatDbg = warpRoiToFlat(roiBgr, localQuad, FLAT_W, FLAT_H)
      saveBgrMatPng(flatDbg, File(debugOutputDir, "flat_real_card.png"))
      flatDbg.release()
    }

    val illumResult = buildLowResIlluminationMap(smallReal)
    val illumMap64 = illumResult.illumMap
    val sceneStats = measureRoiCardSceneStats(roiBgr, localQuad, illumResult.paperBgr)
    smallReal.release()

    // 2) Prepare normalized high-res 1500x2100 card asset (cached bytes/bitmap, native OpenCV LUT)
    val cardBmp = CardAssetLoader.getCachedCardBitmap(context, chosenCard)
    val matchedCardBgr = buildMatchedCardBgrNative(cardBmp, chosenCard.assetFileName, sceneStats)

    // 3) Build ROI mask of old Ace red ink dilated by 3px for post-composite coverage check
    val oldRedDilatedRoi = buildOldAceRedMaskDilatedInRoi(roiBgr, basePts)

    val warpMs: Long
    val compositeStartNs: Long
    var blendedRoi: Mat? = null
    var warpedCardDbg: Mat? = null
    var uncoveredCount = 0

    try {
      // Single-pass Lanczos4 warp + rounded-rect mask + illumination multiply inside ROI
      var pass = compositeInRoi(
        roiBgr = roiBgr,
        matchedCardBgr = matchedCardBgr,
        illumMap64 = illumMap64,
        baseQuadPts = basePts,
        expandPx = 0f,
        blurSigma = sceneStats.blurSigma,
        noiseSigma = sceneStats.noiseSigma,
        captureWarpedDebug = debugOutputDir != null,
      )
      warpMs = ((System.nanoTime() - warpStartNs) / 1_000_000L).coerceAtLeast(1L)
      compositeStartNs = System.nanoTime()

      val handMask = handDeferred.await()

      uncoveredCount = countUncoveredOldRed(oldRedDilatedRoi, pass.finalMask, handMask)
      if (uncoveredCount > 0) {
        Log.w(TAG, "Found $uncoveredCount uncovered Ace red px; expanding corners by ${MagicPipelineConstants.COVERAGE_EXPAND_PX}px and recompositing")
        pass.release()
        pass =
          compositeInRoi(
            roiBgr = roiBgr,
            matchedCardBgr = matchedCardBgr,
            illumMap64 = illumMap64,
            baseQuadPts = basePts,
            expandPx = MagicPipelineConstants.COVERAGE_EXPAND_PX,
            blurSigma = sceneStats.blurSigma,
            noiseSigma = sceneStats.noiseSigma,
            captureWarpedDebug = debugOutputDir != null,
          )
        uncoveredCount = countUncoveredOldRed(oldRedDilatedRoi, pass.finalMask, handMask)
      }

      if (debugOutputDir != null && pass.warpedCardDebug != null) {
        saveBgrMatPng(pass.warpedCardDebug, File(debugOutputDir, "new_face_warped.png"))
      }

      blendedRoi = alphaBlendMats(roiBgr, pass.shadedCardRoi, pass.finalMask)
      pass.release()

      onStageChanged?.invoke(ProcessingProgressStage.FINISHING)

      val roiOutRgba = Mat()
      Imgproc.cvtColor(blendedRoi, roiOutRgba, Imgproc.COLOR_BGR2RGBA)
      val roiFinishedBmp = Bitmap.createBitmap(roiW, roiH, Bitmap.Config.ARGB_8888)
      Utils.matToBitmap(roiOutRgba, roiFinishedBmp)
      roiOutRgba.release()

      // Composite overlapping fingers/thumb crisply on top of replaced ROI
      if (handMask != null) {
        try {
          val hc = Canvas(roiFinishedBmp)
          val maskedHand = Bitmap.createBitmap(roiW, roiH, Bitmap.Config.ARGB_8888)
          val mhc = Canvas(maskedHand)
          mhc.drawBitmap(roiOrigBitmap, 0f, 0f, null)
          val dstIn = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
          }
          mhc.drawBitmap(handMask.maskBitmap, 0f, 0f, dstIn)
          hc.drawBitmap(maskedHand, 0f, 0f, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
          maskedHand.recycle()
        } finally {
          handMask.maskBitmap.recycle()
        }
      }

      val outBitmap = source.copy(Bitmap.Config.ARGB_8888, true)
      Canvas(outBitmap).drawBitmap(roiFinishedBmp, roiRect.left.toFloat(), roiRect.top.toFloat(), null)
      roiFinishedBmp.recycle()

      if (debugOutputDir != null) {
        saveBitmapPng(outBitmap, File(debugOutputDir, "final_result.png"))
      }

      val compositeMs = ((System.nanoTime() - compositeStartNs) / 1_000_000L).coerceAtLeast(1L)
      val totalMs = decodeMs + detectMs + ((System.nanoTime() - totalStartNs) / 1_000_000L)
      val timings = PipelineTimings(decodeMs, detectMs, warpMs, compositeMs, totalMs)
      Log.d(TAG, "${chosenCard.assetFileName} timings -> ${timings.formatCompact()}, uncoveredRed=$uncoveredCount")

      return@coroutineScope ReplacementOutput(outBitmap, timings, uncoveredCount)
    } finally {
      roiOrigBitmap.recycle()
      roiBgr.release()
      illumMap64.release()
      matchedCardBgr.release()
      oldRedDilatedRoi.release()
      blendedRoi?.release()
      warpedCardDbg?.release()
    }
  }

  private data class CompositePass(
    val shadedCardRoi: Mat,
    val finalMask: Mat,
    val warpedCardDebug: Mat?,
  ) {
    fun release() {
      shadedCardRoi.release()
      finalMask.release()
      warpedCardDebug?.release()
    }
  }

  private fun compositeInRoi(
    roiBgr: Mat,
    matchedCardBgr: Mat,
    illumMap64: Mat,
    baseQuadPts: List<PointF2D>,
    expandPx: Float,
    blurSigma: Double,
    noiseSigma: Double,
    captureWarpedDebug: Boolean,
  ): CompositePass {
    val roiW = roiBgr.cols()
    val roiH = roiBgr.rows()
    val targetPts =
      if (expandPx > 0f) {
        val cx = baseQuadPts.map { it.x }.average().toFloat()
        val cy = baseQuadPts.map { it.y }.average().toFloat()
        baseQuadPts.map { p ->
          val dx = p.x - cx
          val dy = p.y - cy
          val len = hypot(dx, dy).coerceAtLeast(1f)
          PointF2D(p.x + (dx / len) * expandPx, p.y + (dy / len) * expandPx)
        }
      } else {
        baseQuadPts
      }

    val dstRoiMat =
      MatOfPoint2f(
        Point(targetPts[0].x.toDouble(), targetPts[0].y.toDouble()),
        Point(targetPts[1].x.toDouble(), targetPts[1].y.toDouble()),
        Point(targetPts[2].x.toDouble(), targetPts[2].y.toDouble()),
        Point(targetPts[3].x.toDouble(), targetPts[3].y.toDouble()),
      )
    val srcFullMat =
      MatOfPoint2f(
        Point(0.0, 0.0),
        Point(FLAT_W.toDouble(), 0.0),
        Point(FLAT_W.toDouble(), FLAT_H.toDouble()),
        Point(0.0, FLAT_H.toDouble()),
      )
    val srcIllumMat =
      MatOfPoint2f(
        Point(0.0, 0.0),
        Point(MagicPipelineConstants.ILLUMINATION_MAP_W.toDouble(), 0.0),
        Point(MagicPipelineConstants.ILLUMINATION_MAP_W.toDouble(), MagicPipelineConstants.ILLUMINATION_MAP_H.toDouble()),
        Point(0.0, MagicPipelineConstants.ILLUMINATION_MAP_H.toDouble()),
      )

    val hCardToRoi = Imgproc.getPerspectiveTransform(srcFullMat, dstRoiMat)
    val hIllumToRoi = Imgproc.getPerspectiveTransform(srcIllumMat, dstRoiMat)

    // Resample the high-res 1500x2100 card face ONCE via INTER_LANCZOS4 directly into ROI
    val warpedCard = Mat.zeros(roiH, roiW, CvType.CV_8UC3)
    Imgproc.warpPerspective(
      matchedCardBgr,
      warpedCard,
      hCardToRoi,
      Size(roiW.toDouble(), roiH.toDouble()),
      Imgproc.INTER_LANCZOS4,
      Core.BORDER_REPLICATE,
    )

    // Upscale 64x90 illumination map into ROI
    val warpedIllum = Mat.zeros(roiH, roiW, CvType.CV_8UC3)
    Imgproc.warpPerspective(
      illumMap64,
      warpedIllum,
      hIllumToRoi,
      Size(roiW.toDouble(), roiH.toDouble()),
      Imgproc.INTER_CUBIC,
      Core.BORDER_REPLICATE,
    )

    // Match slight optical camera softness inside ROI
    if (blurSigma >= 0.70) {
      Imgproc.GaussianBlur(warpedCard, warpedCard, Size(3.0, 3.0), blurSigma * 0.55)
    }

    // Multiply normalized card face with 64x90->ROI illumination map + add matched film grain
    val cardF = Mat()
    val illumF = Mat()
    val prodF = Mat()
    warpedCard.convertTo(cardF, CvType.CV_32FC3)
    warpedIllum.convertTo(illumF, CvType.CV_32FC3, 1.0 / 255.0)
    Core.multiply(cardF, illumF, prodF)

    val noise = Mat(roiH, roiW, CvType.CV_32FC3)
    Core.randn(noise, 0.0, noiseSigma * 0.50)
    Core.add(prodF, noise, prodF)

    val shadedRoi = Mat()
    prodF.convertTo(shadedRoi, CvType.CV_8UC3)

    // Real card's rounded rectangle mask in ROI: inset by 1.5 px & feathered by 1 px
    val cardWInRoi = hypot(targetPts[1].x - targetPts[0].x, targetPts[1].y - targetPts[0].y).coerceAtLeast(32f)
    val scaleFromFlat = FLAT_W.toFloat() / cardWInRoi
    val insetFlat = (MagicPipelineConstants.FINAL_MASK_INSET_PX * scaleFromFlat).roundToInt().coerceIn(2, 10)
    val flatMask = buildRoundedMask(FLAT_W, FLAT_H, insetFlat)
    val warpedMask = Mat.zeros(roiH, roiW, CvType.CV_8UC1)
    Imgproc.warpPerspective(
      flatMask,
      warpedMask,
      hCardToRoi,
      Size(roiW.toDouble(), roiH.toDouble()),
      Imgproc.INTER_LINEAR,
      Core.BORDER_CONSTANT,
    )
    Imgproc.GaussianBlur(warpedMask, warpedMask, Size(3.0, 3.0), MagicPipelineConstants.FINAL_MASK_FEATHER_SIGMA)

    val debugMat = if (captureWarpedDebug) warpedCard.clone() else null

    dstRoiMat.release()
    srcFullMat.release()
    srcIllumMat.release()
    hCardToRoi.release()
    hIllumToRoi.release()
    warpedCard.release()
    warpedIllum.release()
    cardF.release()
    illumF.release()
    prodF.release()
    noise.release()
    flatMask.release()

    return CompositePass(shadedCardRoi = shadedRoi, finalMask = warpedMask, warpedCardDebug = debugMat)
  }

  /**
   * 1) Refine 4 corners near guide frame via strict contour filtering + 4-edge normal-profile
   * Huber line fitting & line intersection (immune to rounded-corner inward shrinkage).
   */
  private fun refineCardQuadWithEdgeLines(
    roiBgr: Mat,
    localGuide: DetectedCardQuad,
  ): DetectedCardQuad? {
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
    val blurred = Mat()
    val edges = Mat()
    val otsu = Mat()
    Imgproc.cvtColor(roiBgr, gray, Imgproc.COLOR_BGR2GRAY)
    Imgproc.GaussianBlur(gray, blurred, Size(5.0, 5.0), 0.0)
    Imgproc.Canny(blurred, edges, 45.0, 140.0)
    Imgproc.threshold(blurred, otsu, 0.0, 255.0, Imgproc.THRESH_BINARY + Imgproc.THRESH_OTSU)

    val closeK = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(3.0, 3.0))
    Imgproc.dilate(edges, edges, closeK)
    Imgproc.morphologyEx(otsu, otsu, Imgproc.MORPH_CLOSE, closeK)
    closeK.release()

    var coarseBest: DetectedCardQuad? = null
    var bestScore = -1e9

    for (binMat in listOf(otsu, edges)) {
      val contours = ArrayList<MatOfPoint>()
      val hierarchy = Mat()
      Imgproc.findContours(binMat, contours, hierarchy, Imgproc.RETR_LIST, Imgproc.CHAIN_APPROX_SIMPLE)
      hierarchy.release()

      for (cnt in contours) {
        val area = Imgproc.contourArea(cnt)
        if (area < gArea * 0.72 || area > gArea * 1.45) {
          cnt.release()
          continue
        }
        val cnt2f = MatOfPoint2f(*cnt.toArray())
        cnt.release()
        val peri = Imgproc.arcLength(cnt2f, true)
        for (eps in doubleArrayOf(0.02, 0.03)) {
          val approx = MatOfPoint2f()
          Imgproc.approxPolyDP(cnt2f, approx, eps * peri, true)
          if (approx.total() == 4L) {
            val pts = approx.toArray()
            val intMat = MatOfPoint(*pts)
            val convex = Imgproc.isContourConvex(intMat)
            intMat.release()
            if (convex) {
              val ordered = DetectedCardQuad.orderPortraitQuad(pts.map { PointF2D(it.x.toFloat(), it.y.toFloat()) })
              val avgW = (hypot(ordered.topRight.x - ordered.topLeft.x, ordered.topRight.y - ordered.topLeft.y) +
                hypot(ordered.bottomRight.x - ordered.bottomLeft.x, ordered.bottomRight.y - ordered.bottomLeft.y)) * 0.5f
              val avgH = (hypot(ordered.bottomLeft.x - ordered.topLeft.x, ordered.bottomLeft.y - ordered.topLeft.y) +
                hypot(ordered.bottomRight.x - ordered.topRight.x, ordered.bottomRight.y - ordered.topRight.y)) * 0.5f
              val ratio = avgW / avgH.coerceAtLeast(1f)
              val qCx = (ordered.topLeft.x + ordered.topRight.x + ordered.bottomRight.x + ordered.bottomLeft.x) * 0.25f
              val qCy = (ordered.topLeft.y + ordered.topRight.y + ordered.bottomRight.y + ordered.bottomLeft.y) * 0.25f
              val dist = hypot(qCx - gCx, qCy - gCy)
              if (ratio in 0.58f..0.84f && dist < max(gW, gH) * 0.18f) {
                val score = 10.0 - abs(ratio - MagicPipelineConstants.CARD_ASPECT_RATIO) * 4.0 -
                  abs(area - gArea) / gArea - (dist / max(gW, gH)) * 3.0
                if (score > bestScore) {
                  bestScore = score
                  coarseBest = ordered
                }
              }
            }
          }
          approx.release()
        }
        cnt2f.release()
      }
    }

    val startQuad = coarseBest ?: localGuide
    val edgeRefined = fitFourCardEdges(gray, startQuad, gArea)

    gray.release()
    blurred.release()
    edges.release()
    otsu.release()

    return edgeRefined ?: coarseBest
  }

  private fun fitFourCardEdges(gray: Mat, quad: DetectedCardQuad, guideArea: Float): DetectedCardQuad? {
    val w = gray.cols()
    val h = gray.rows()
    val data = ByteArray(w * h)
    gray.get(0, 0, data)

    fun sampleGray(x: Float, y: Float): Int {
      val xi = x.roundToInt().coerceIn(0, w - 1)
      val yi = y.roundToInt().coerceIn(0, h - 1)
      return data[yi * w + xi].toInt() and 0xFF
    }

    val corners = listOf(quad.topLeft, quad.topRight, quad.bottomRight, quad.bottomLeft)
    val qCx = corners.map { it.x }.average().toFloat()
    val qCy = corners.map { it.y }.average().toFloat()

    // Fit 4 infinite lines: Top(0->1), Right(1->2), Bottom(2->3), Left(3->0)
    val lines = arrayOfNulls<FloatArray>(4) // (vx, vy, x0, y0)
    for (edgeIdx in 0 until 4) {
      val a = corners[edgeIdx]
      val b = corners[(edgeIdx + 1) % 4]
      val edx = b.x - a.x
      val edy = b.y - a.y
      val len = hypot(edx, edy)
      if (len < 30f) return null

      // Ensure normal points outward away from card center
      var nx = edy / len
      var ny = -edx / len
      val midX = (a.x + b.x) * 0.5f
      val midY = (a.y + b.y) * 0.5f
      if ((midX - qCx) * nx + (midY - qCy) * ny < 0f) {
        nx = -nx
        ny = -ny
      }

      val edgePts = ArrayList<Point>(16)
      for (k in 0 until 16) {
        val t = 0.16f + (0.68f * k / 15f)
        val bx = a.x + edx * t
        val by = a.y + edy * t

        var bestS = 0f
        var bestDrop = 18f
        // Scan perpendicular from -14 px inside card to +20 px outside card
        for (s in -14..20) {
          val gx = bx + nx * s
          val gy = by + ny * s
          val gIn = sampleGray(gx - nx * 2f, gy - ny * 2f)
          val gOut = sampleGray(gx + nx * 2f, gy + ny * 2f)
          val gFarOut = sampleGray(gx + nx * 5f, gy + ny * 5f)
          val drop = (gIn - gOut).toFloat()
          // Require outward background drop to persist (rejects small internal pips/letters)
          if (gIn >= 110 && drop > bestDrop && (gIn - gFarOut) > 15) {
            bestDrop = drop
            bestS = s.toFloat()
          }
        }
        if (bestDrop > 18f) {
          edgePts.add(Point((bx + nx * bestS).toDouble(), (by + ny * bestS).toDouble()))
        }
      }

      if (edgePts.size < 6) return null
      val ptsMat = MatOfPoint2f(*edgePts.toTypedArray())
      val lineMat = Mat()
      Imgproc.fitLine(ptsMat, lineMat, Imgproc.DIST_HUBER, 0.0, 0.01, 0.01)
      val lv = FloatArray(4)
      lineMat.get(0, 0, lv)
      ptsMat.release()
      lineMat.release()
      lines[edgeIdx] = lv
    }

    fun intersect(l1: FloatArray, l2: FloatArray): PointF2D? {
      val vx1 = l1[0]; val vy1 = l1[1]; val x1 = l1[2]; val y1 = l1[3]
      val vx2 = l2[0]; val vy2 = l2[1]; val x2 = l2[2]; val y2 = l2[3]
      val denom = vx1 * vy2 - vy1 * vx2
      if (abs(denom) < 1e-4f) return null
      val t = ((x2 - x1) * vy2 - (y2 - y1) * vx2) / denom
      return PointF2D(x1 + t * vx1, y1 + t * vy1)
    }

    val tl = intersect(lines[3]!!, lines[0]!!) ?: return null
    val tr = intersect(lines[0]!!, lines[1]!!) ?: return null
    val br = intersect(lines[1]!!, lines[2]!!) ?: return null
    val bl = intersect(lines[2]!!, lines[3]!!) ?: return null

    val result = DetectedCardQuad.orderPortraitQuad(listOf(tl, tr, br, bl))
    val avgW = (hypot(result.topRight.x - result.topLeft.x, result.topRight.y - result.topLeft.y) +
      hypot(result.bottomRight.x - result.bottomLeft.x, result.bottomRight.y - result.bottomLeft.y)) * 0.5f
    val avgH = (hypot(result.bottomLeft.x - result.topLeft.x, result.bottomLeft.y - result.topLeft.y) +
      hypot(result.bottomRight.x - result.topRight.x, result.bottomRight.y - result.topRight.y)) * 0.5f
    val area = avgW * avgH
    val ratio = avgW / avgH.coerceAtLeast(1f)
    if (area < guideArea * 0.78f || area > guideArea * 1.40f || ratio !in 0.61f..0.82f) {
      return null
    }
    return result
  }

  private data class VerificationOutcome(val isValid: Boolean, val needsRotate180: Boolean)

  private fun verifyAceOfDiamonds(flatBgr: Mat, fw: Int, fh: Int): VerificationOutcome {
    val hsv = Mat()
    val lab = Mat()
    Imgproc.cvtColor(flatBgr, hsv, Imgproc.COLOR_BGR2HSV)
    Imgproc.cvtColor(flatBgr, lab, Imgproc.COLOR_BGR2Lab)

    val redMask = buildRedInkMask(hsv, lab, strict = true)

    val ix = (fw * 0.12).roundToInt()
    val iy = (fh * 0.105).roundToInt()
    val interior = lab.submat(Rect(ix, iy, fw - 2 * ix, fh - 2 * iy))
    val ch = ArrayList<Mat>(3)
    Core.split(interior, ch)
    val meanLuma = Core.mean(ch[0]).`val`[0]
    ch.forEach { it.release() }
    interior.release()

    if (meanLuma < 85.0) {
      redMask.release()
      hsv.release()
      lab.release()
      return VerificationOutcome(isValid = false, needsRotate180 = false)
    }

    val sx = fw.toDouble() / 1500.0
    val sy = fh.toDouble() / 2100.0
    fun scaledRect(x: Int, y: Int, w: Int, h: Int) =
      Rect(
        (x * sx).roundToInt().coerceIn(0, fw - 2),
        (y * sy).roundToInt().coerceIn(0, fh - 2),
        (w * sx).roundToInt().coerceAtLeast(2),
        (h * sy).roundToInt().coerceAtLeast(2),
      )

    val tlRect = scaledRect(20, 36, 330, 520)
    val brRect = scaledRect(1150, 1544, 330, 520)
    val centerRect = scaledRect(440, 650, 620, 800)
    val centerCoreRect = scaledRect(580, 840, 340, 420)

    val tlSub = redMask.submat(tlRect)
    val brSub = redMask.submat(brRect)
    val cSub = redMask.submat(centerRect)
    val ccSub = redMask.submat(centerCoreRect)

    val tlRatio = Core.countNonZero(tlSub).toDouble() / (tlRect.width * tlRect.height)
    val brRatio = Core.countNonZero(brSub).toDouble() / (brRect.width * brRect.height)
    val centerRatio = Core.countNonZero(cSub).toDouble() / (centerRect.width * centerRect.height)
    val centerCoreRatio = Core.countNonZero(ccSub).toDouble() / (centerCoreRect.width * centerCoreRect.height)

    // Guard against misreading another red card (e.g. 5D / KH) as Ace of Diamonds
    val vividRedA = Mat(); val vividRedB = Mat(); val vHsv = Mat(); val vLab = Mat(); val vividRed = Mat()
    Core.inRange(hsv, Scalar(0.0, 92.0, 42.0), Scalar(14.0, 255.0, 255.0), vividRedA)
    Core.inRange(hsv, Scalar(165.0, 92.0, 42.0), Scalar(180.0, 255.0, 255.0), vividRedB)
    Core.bitwise_or(vividRedA, vividRedB, vHsv)
    Core.inRange(lab, Scalar(25.0, 148.0, 115.0), Scalar(250.0, 255.0, 225.0), vLab)
    Core.bitwise_and(vHsv, vLab, vividRed)
    vividRedA.release(); vividRedB.release(); vHsv.release(); vLab.release()

    val gray = Mat()
    Imgproc.cvtColor(flatBgr, gray, Imgproc.COLOR_BGR2GRAY)
    var hasExtraPips = false
    for (ez in listOf(
      scaledRect(1160, 50, 290, 440),
      scaledRect(50, 1610, 290, 440),
      scaledRect(490, 140, 520, 370),
      scaledRect(490, 1590, 520, 370),
    )) {
      val ezRed = vividRed.submat(ez)
      val redR = Core.countNonZero(ezRed).toDouble() / (ez.width * ez.height)
      ezRed.release()
      if (redR > 0.042) { hasExtraPips = true; break }

      val ezGray = gray.submat(ez)
      val blackInk = Mat()
      Imgproc.threshold(ezGray, blackInk, 72.0, 255.0, Imgproc.THRESH_BINARY_INV)
      val blackR = Core.countNonZero(blackInk).toDouble() / (ez.width * ez.height)
      blackInk.release(); ezGray.release()
      if (blackR > 0.068) { hasExtraPips = true; break }
    }
    vividRed.release(); gray.release()

    val valid = tlRatio >= 0.004 && brRatio >= 0.004 && centerRatio in 0.015..0.42 && centerCoreRatio >= 0.040 && !hasExtraPips
    val rotate180 = if (valid) isAceIndexInverted180(tlSub) else false

    tlSub.release(); brSub.release(); cSub.release(); ccSub.release()
    redMask.release(); hsv.release(); lab.release()
    return VerificationOutcome(valid, rotate180)
  }

  private fun isAceIndexInverted180(tlRedMask: Mat): Boolean {
    val letterH = (tlRedMask.rows() * 0.58).roundToInt().coerceIn(18, tlRedMask.rows())
    val letterRoi = tlRedMask.submat(Rect(0, 0, tlRedMask.cols(), letterH))
    val clone = letterRoi.clone()
    val contours = ArrayList<MatOfPoint>()
    val hierarchy = Mat()
    Imgproc.findContours(clone, contours, hierarchy, Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)
    clone.release(); hierarchy.release()

    val box = contours.map { c -> val r = Imgproc.boundingRect(c); c.release(); r }
      .filter { it.width >= 5 && it.height >= 10 }
      .maxByOrNull { it.width * it.height }
    if (box == null) {
      letterRoi.release()
      return false
    }

    val thirdH = (box.height / 3).coerceAtLeast(3)
    val topSlice = letterRoi.submat(Rect(box.x, box.y, box.width, thirdH))
    val botSlice = letterRoi.submat(Rect(box.x, box.y + box.height - thirdH, box.width, thirdH))
    val topPx = Core.countNonZero(topSlice)
    val botPx = Core.countNonZero(botSlice)
    topSlice.release(); botSlice.release(); letterRoi.release()
    return topPx > botPx * 1.45
  }

  private data class LowResIllumResult(val illumMap: Mat, val paperBgr: DoubleArray)

  /**
   * Computes smooth ~64x90 paper illumination map via normalized Gaussian convolution over non-red
   * cardstock pixels — replaces Photo.inpaint completely (< 1 ms).
   */
  private fun buildLowResIlluminationMap(smallRealBgr: Mat): LowResIllumResult {
    val w = smallRealBgr.cols()
    val h = smallRealBgr.rows()
    val hsv = Mat(); val lab = Mat()
    Imgproc.cvtColor(smallRealBgr, hsv, Imgproc.COLOR_BGR2HSV)
    Imgproc.cvtColor(smallRealBgr, lab, Imgproc.COLOR_BGR2Lab)
    val redMask = buildRedInkMask(hsv, lab, strict = false)
    hsv.release(); lab.release()

    val k = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(5.0, 5.0))
    Imgproc.dilate(redMask, redMask, k)
    k.release()

    val validMask = Mat()
    Core.bitwise_not(redMask, validMask)
    redMask.release()

    val paperMean = Core.mean(smallRealBgr, validMask).`val`

    val realF = Mat(); val weight1F = Mat(); val weight3F = Mat(); val weightedImg = Mat()
    smallRealBgr.convertTo(realF, CvType.CV_32FC3)
    validMask.convertTo(weight1F, CvType.CV_32FC1, 1.0 / 255.0)
    Core.merge(listOf(weight1F, weight1F, weight1F), weight3F)
    Core.multiply(realF, weight3F, weightedImg)

    val blurImg = Mat(); val blurW = Mat(); val ratioF = Mat(); val illumOut = Mat()
    Imgproc.GaussianBlur(weightedImg, blurImg, Size(15.0, 15.0), 4.5, 4.5, Core.BORDER_REPLICATE)
    Imgproc.GaussianBlur(weight3F, blurW, Size(15.0, 15.0), 4.5, 4.5, Core.BORDER_REPLICATE)
    Core.max(blurW, Scalar(0.01, 0.01, 0.01), blurW)
    Core.divide(blurImg, blurW, ratioF)
    ratioF.convertTo(illumOut, CvType.CV_8UC3)

    // Smoothly blend unmasked paper pixels back cleanly so local finger shadow micro-gradient survives
    val finalIllum = alphaBlendMats(illumOut, smallRealBgr, validMask)

    validMask.release(); realF.release(); weight1F.release(); weight3F.release()
    weightedImg.release(); blurImg.release(); blurW.release(); ratioF.release(); illumOut.release()

    return LowResIllumResult(finalIllum, paperMean)
  }

  private data class RoiSceneStats(
    val paperB: Double,
    val paperG: Double,
    val paperR: Double,
    val shadowFloor: Double,
    val blurSigma: Double,
    val noiseSigma: Double,
  )

  private fun measureRoiCardSceneStats(
    roiBgr: Mat,
    localQuad: DetectedCardQuad,
    paperMean: DoubleArray,
  ): RoiSceneStats {
    val patch = warpRoiToFlat(roiBgr, localQuad, 200, 280)
    val gray = Mat()
    Imgproc.cvtColor(patch, gray, Imgproc.COLOR_BGR2GRAY)
    val interior = gray.submat(Rect(24, 30, 152, 220))

    val lap = Mat(); val lMean = MatOfDouble(); val lStd = MatOfDouble()
    Imgproc.Laplacian(interior, lap, CvType.CV_64F)
    Core.meanStdDev(lap, lMean, lStd)
    val lapStd = lStd.get(0, 0)[0]

    val lowPass = Mat(); val diff = Mat(); val nMean = MatOfDouble(); val nStd = MatOfDouble()
    Imgproc.GaussianBlur(interior, lowPass, Size(9.0, 9.0), 0.0)
    Core.subtract(interior, lowPass, diff, Mat(), CvType.CV_16SC1)
    Core.meanStdDev(diff, nMean, nStd)
    val noiseSigma = nStd.get(0, 0)[0].coerceIn(1.5, 7.5)

    val minMax = Core.minMaxLoc(interior)
    val shadowFloor = minMax.minVal.coerceIn(14.0, 62.0)
    val blurSigma = when {
      lapStd < 6.5 -> 1.05
      lapStd < 12.0 -> 0.75
      else -> 0.45
    }

    patch.release(); gray.release(); interior.release(); lap.release()
    lMean.release(); lStd.release(); lowPass.release(); diff.release(); nMean.release(); nStd.release()

    return RoiSceneStats(
      paperB = paperMean[0].coerceIn(65.0, 250.0),
      paperG = paperMean[1].coerceIn(65.0, 250.0),
      paperR = paperMean[2].coerceIn(65.0, 250.0),
      shadowFloor = shadowFloor,
      blurSigma = blurSigma,
      noiseSigma = noiseSigma,
    )
  }

  /**
   * Normalizes complete 1500x2100 Bicycle card asset using native SIMD OpenCV Core.LUT (~3 ms!)
   * so paper background becomes pure white (255,255,255) ready for multiply with illumination map,
   * and black shadow floor matches the photo.
   */
  private fun buildMatchedCardBgrNative(
    rawCard: Bitmap,
    assetKey: String,
    sceneStats: RoiSceneStats? = null,
  ): Mat {
    val rgba = Mat()
    val bgr = Mat()
    Utils.bitmapToMat(rawCard, rgba)
    Imgproc.cvtColor(rgba, bgr, Imgproc.COLOR_RGBA2BGR)
    rgba.release()

    val fullBgr =
      if (bgr.cols() == FLAT_W && bgr.rows() == FLAT_H) bgr
      else Mat().also { Imgproc.resize(bgr, it, Size(FLAT_W.toDouble(), FLAT_H.toDouble()), 0.0, 0.0, Imgproc.INTER_LANCZOS4); bgr.release() }

    val stock = cardStockCache.getOrPut(assetKey) { estimateCardStockColor(fullBgr) }
    val paperAvg =
      if (sceneStats != null) ((sceneStats.paperB + sceneStats.paperG + sceneStats.paperR) / 3.0).toFloat().coerceAtLeast(90f)
      else 200f
    val blackLift =
      if (sceneStats != null) ((sceneStats.shadowFloor.toFloat() / paperAvg) * 0.40f * 255f).coerceIn(8f, 40f)
      else 18f

    val lutMat = Mat(1, 256, CvType.CV_8UC3)
    val lutBytes = ByteArray(256 * 3)
    for (v in 0 until 256) {
      for (c in 0 until 3) {
        val norm = (v.toFloat() / stock[c].coerceAtLeast(130f)).coerceIn(0f, 1f)
        // Push upper cardstock near white slightly sharper to 255 so stock becomes invisible
        val boosted = if (norm >= 0.94f) 1f else norm
        val out = (blackLift + boosted * (255f - blackLift)).roundToInt().coerceIn(0, 255)
        lutBytes[v * 3 + c] = out.toByte()
      }
    }
    lutMat.put(0, 0, lutBytes)

    val normalized = Mat()
    Core.LUT(fullBgr, lutMat, normalized)
    lutMat.release()
    fullBgr.release()
    return normalized
  }

  private fun estimateCardStockColor(cardBgr: Mat): FloatArray {
    val w = cardBgr.cols()
    val h = cardBgr.rows()
    val data = ByteArray(w * h * 3)
    cardBgr.get(0, 0, data)
    val blues = ArrayList<Int>(1500)
    val greens = ArrayList<Int>(1500)
    val reds = ArrayList<Int>(1500)
    val step = max(1, (w * h) / 2000)
    var i = 0
    while (i < w * h) {
      val b = data[i * 3].toInt() and 0xFF
      val g = data[i * 3 + 1].toInt() and 0xFF
      val r = data[i * 3 + 2].toInt() and 0xFF
      val luma = 0.299f * r + 0.587f * g + 0.114f * b
      if (luma > 175f && abs(r - g) < 18 && abs(g - b) < 18) {
        blues.add(b); greens.add(g); reds.add(r)
      }
      i += step
    }
    if (reds.size < 10) return floatArrayOf(216f, 220f, 220f)
    blues.sort(); greens.sort(); reds.sort()
    val idx = (reds.size * 0.78f).toInt().coerceIn(0, reds.lastIndex)
    return floatArrayOf(blues[idx].toFloat(), greens[idx].toFloat(), reds[idx].toFloat())
  }

  private fun buildOldAceRedMaskDilatedInRoi(roiBgr: Mat, pts: List<PointF2D>): Mat {
    val roiW = roiBgr.cols(); val roiH = roiBgr.rows()
    val hsv = Mat(); val lab = Mat()
    Imgproc.cvtColor(roiBgr, hsv, Imgproc.COLOR_BGR2HSV)
    Imgproc.cvtColor(roiBgr, lab, Imgproc.COLOR_BGR2Lab)
    val red = buildRedInkMask(hsv, lab, strict = false)
    hsv.release(); lab.release()

    // Restrict strictly inside physical card interior (shrunk 2 px inward from edges)
    val cardPolyMask = Mat.zeros(roiH, roiW, CvType.CV_8UC1)
    val cx = pts.map { it.x }.average().toFloat()
    val cy = pts.map { it.y }.average().toFloat()
    val insetPoly =
      pts.map { p ->
        val dx = p.x - cx; val dy = p.y - cy
        val len = hypot(dx, dy).coerceAtLeast(1f)
        Point((p.x - (dx / len) * 2.0).toDouble(), (p.y - (dy / len) * 2.0).toDouble())
      }
    Imgproc.fillConvexPoly(cardPolyMask, MatOfPoint(*insetPoly.toTypedArray()), Scalar(255.0))
    Core.bitwise_and(red, cardPolyMask, red)
    cardPolyMask.release()

    val dilated = Mat()
    val kSz = MagicPipelineConstants.COVERAGE_DILATE_KERNEL.toDouble()
    val k = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(kSz, kSz))
    Imgproc.dilate(red, dilated, k)
    k.release(); red.release()
    return dilated
  }

  private fun countUncoveredOldRed(
    oldRedDilatedRoi: Mat,
    finalMaskRoi: Mat,
    handMask: MediaPipeHandSegmenter.HandMaskResult?,
  ): Int {
    val uncoveredMask = Mat()
    val lowAlpha = Mat()
    Imgproc.threshold(finalMaskRoi, lowAlpha, 228.0, 255.0, Imgproc.THRESH_BINARY_INV)
    Core.bitwise_and(oldRedDilatedRoi, lowAlpha, uncoveredMask)
    lowAlpha.release()

    if (handMask != null &&
      handMask.maskBitmap.width == finalMaskRoi.cols() &&
      handMask.maskBitmap.height == finalMaskRoi.rows()
    ) {
      val hmRgba = Mat()
      Utils.bitmapToMat(handMask.maskBitmap, hmRgba)
      val ch = ArrayList<Mat>(4)
      Core.split(hmRgba, ch)
      if (ch.size >= 4) {
        val nonHand = Mat()
        Imgproc.threshold(ch[3], nonHand, 96.0, 255.0, Imgproc.THRESH_BINARY_INV)
        Core.bitwise_and(uncoveredMask, nonHand, uncoveredMask)
        nonHand.release()
      }
      ch.forEach { it.release() }
      hmRgba.release()
    }

    val count = Core.countNonZero(uncoveredMask)
    uncoveredMask.release()
    return count
  }

  private fun buildRedInkMask(hsv: Mat, lab: Mat, strict: Boolean): Mat {
    val satMin = if (strict) 44.0 else 28.0
    val valMin = if (strict) 38.0 else 34.0
    val labAMin = if (strict) 137.0 else 132.0
    val redA = Mat(); val redB = Mat(); val hsvRed = Mat(); val labRed = Mat(); val out = Mat()
    Core.inRange(hsv, Scalar(0.0, satMin, valMin), Scalar(17.0, 255.0, 255.0), redA)
    Core.inRange(hsv, Scalar(161.0, satMin, valMin), Scalar(180.0, 255.0, 255.0), redB)
    Core.bitwise_or(redA, redB, hsvRed)
    Core.inRange(lab, Scalar(25.0, labAMin, 105.0), Scalar(252.0, 255.0, 228.0), labRed)
    Core.bitwise_and(hsvRed, labRed, out)
    redA.release(); redB.release(); hsvRed.release(); labRed.release()
    return out
  }

  private fun buildRoundedMask(w: Int, h: Int, insetPx: Int): Mat {
    val mask = Mat.zeros(h, w, CvType.CV_8UC1)
    val cornerR = (w * 0.044).roundToInt()
    val x0 = insetPx; val y0 = insetPx; val x1 = w - insetPx; val y1 = h - insetPx
    Imgproc.rectangle(mask, Point((x0 + cornerR).toDouble(), y0.toDouble()), Point((x1 - cornerR).toDouble(), y1.toDouble()), Scalar(255.0), -1)
    Imgproc.rectangle(mask, Point(x0.toDouble(), (y0 + cornerR).toDouble()), Point(x1.toDouble(), (y1 - cornerR).toDouble()), Scalar(255.0), -1)
    Imgproc.circle(mask, Point((x0 + cornerR).toDouble(), (y0 + cornerR).toDouble()), cornerR, Scalar(255.0), -1)
    Imgproc.circle(mask, Point((x1 - cornerR).toDouble(), (y0 + cornerR).toDouble()), cornerR, Scalar(255.0), -1)
    Imgproc.circle(mask, Point((x1 - cornerR).toDouble(), (y1 - cornerR).toDouble()), cornerR, Scalar(255.0), -1)
    Imgproc.circle(mask, Point((x0 + cornerR).toDouble(), (y1 - cornerR).toDouble()), cornerR, Scalar(255.0), -1)
    return mask
  }

  private fun alphaBlendMats(bgBgr: Mat, fgBgr: Mat, alphaMask1C: Mat): Mat {
    val bgF = Mat(); val fgF = Mat(); val alphaF = Mat()
    bgBgr.convertTo(bgF, CvType.CV_32FC3)
    fgBgr.convertTo(fgF, CvType.CV_32FC3)
    alphaMask1C.convertTo(alphaF, CvType.CV_32FC1, 1.0 / 255.0)
    val alpha3 = Mat(); Core.merge(listOf(alphaF, alphaF, alphaF), alpha3)
    val invAlpha3 = Mat(bgBgr.rows(), bgBgr.cols(), CvType.CV_32FC3, Scalar(1.0, 1.0, 1.0))
    Core.subtract(invAlpha3, alpha3, invAlpha3)
    val fgPart = Mat(); val bgPart = Mat()
    Core.multiply(fgF, alpha3, fgPart)
    Core.multiply(bgF, invAlpha3, bgPart)
    Core.add(fgPart, bgPart, fgPart)
    val out = Mat(); fgPart.convertTo(out, CvType.CV_8UC3)
    bgF.release(); fgF.release(); alphaF.release(); alpha3.release(); invAlpha3.release(); fgPart.release(); bgPart.release()
    return out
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

  private fun toRoiQuad(q: DetectedCardQuad, roi: AndroidRect, imgW: Int, imgH: Int): DetectedCardQuad {
    fun p(pt: PointF2D) = PointF2D(pt.x * imgW - roi.left, pt.y * imgH - roi.top)
    return DetectedCardQuad(p(q.topLeft), p(q.topRight), p(q.bottomRight), p(q.bottomLeft))
  }

  private fun toGlobalNormalizedQuad(roiQ: DetectedCardQuad, roi: AndroidRect, imgW: Int, imgH: Int): DetectedCardQuad {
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

  private fun rotateQuad180(q: DetectedCardQuad) = DetectedCardQuad(q.bottomRight, q.bottomLeft, q.topLeft, q.topRight)

  private fun saveBgrMatPng(bgrMat: Mat, file: File) {
    val rgba = Mat(); Imgproc.cvtColor(bgrMat, rgba, Imgproc.COLOR_BGR2RGBA)
    val bmp = Bitmap.createBitmap(rgba.cols(), rgba.rows(), Bitmap.Config.ARGB_8888)
    Utils.matToBitmap(rgba, bmp); rgba.release()
    try { saveBitmapPng(bmp, file) } finally { bmp.recycle() }
  }

  private fun saveBitmapPng(bmp: Bitmap, file: File) {
    runCatching { FileOutputStream(file).use { out -> bmp.compress(Bitmap.CompressFormat.PNG, 100, out) } }
  }
}
