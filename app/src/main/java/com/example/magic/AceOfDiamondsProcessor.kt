package com.example.magic

import android.content.Context
import android.graphics.Bitmap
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
import org.opencv.photo.Photo

/**
 * High-speed, artifact-free ROI Ace of Diamonds replacement pipeline:
 * 1) Card detection (unchanged): ROI contour + 4-edge Huber line intersection + Ace verification.
 * 2) Clean 64x90 illumination map: 2-pass robust 2D quadratic surface + clamped broad median blur.
 * 3) Sharpness & grain matching: high-res LUT -> INTER_AREA downscale -> mild unsharp mask ->
 *    8-bit INTER_LINEAR warp -> continuous edge-measured blur -> deterministic fixed-seed
 *    luminance-only grain (40% in ink).
 * 4) Edge & finger compositing: 1 px inset opaque card mask, near-binary 1 px feathered hand mask,
 *    and 2 px border ring inpainting if any bluish/background tint remains.
 */
object AceOfDiamondsProcessor {

  private const val TAG = "ArcanaPipeline"
  const val FLAT_W = MagicPipelineConstants.FLAT_CARD_W
  const val FLAT_H = MagicPipelineConstants.FLAT_CARD_H
  private const val FIXED_GRAIN_SEED = 0x5EED42A913572468L

  private val cardStockCache = ConcurrentHashMap<String, FloatArray>(52)

  /**
   * Reusable per-thread Mat and ByteArray scratch buffers to minimize GC allocations on 8-bit ROI
   * warping and compositing (especially across batch Test-all-52 runs).
   */
  private class RoiWorkBuffers {
    val roiRgba = Mat()
    val roiBgr = Mat()
    val workCardBgr = Mat()
    val unsharpBlur = Mat()
    val warpedCard = Mat()
    val warpedIllum = Mat()
    val shadedRoi = Mat()
    val workCardMask = Mat()
    val warpedMask = Mat()
    val roiOutRgba = Mat()
    val lutMat = Mat(1, 256, CvType.CV_8UC3)

    var roiOrigBytes = ByteArray(0)
    var warpedCardBytes = ByteArray(0)
    var shadedBytes = ByteArray(0)
    var cardMaskBytes = ByteArray(0)
    var outBgrBytes = ByteArray(0)
    var outRgbaInts = IntArray(0)

    fun ensureExactByteBuf(buf: ByteArray, needed: Int): ByteArray =
      if (buf.size == needed) buf else ByteArray(needed)

    fun ensureIntBuf(buf: IntArray, needed: Int): IntArray =
      if (buf.size >= needed) buf else IntArray(needed)
  }

  private val threadPool = ThreadLocal.withInitial { RoiWorkBuffers() }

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

    // Run MediaPipe hand segmentation strictly in parallel with card warping inside ROI
    val handDeferred =
      async(Dispatchers.Default) {
        MediaPipeHandSegmenter.segmentHandOverQuad(
          context = context,
          photo = source,
          quad = target.quad,
          targetCropRect = roiRect,
        )
      }

    val pool = threadPool.get() ?: RoiWorkBuffers()
    val roiOrigBitmap = Bitmap.createBitmap(source, roiRect.left, roiRect.top, roiW, roiH)
    Utils.bitmapToMat(roiOrigBitmap, pool.roiRgba)
    roiOrigBitmap.recycle()
    Imgproc.cvtColor(pool.roiRgba, pool.roiBgr, Imgproc.COLOR_RGBA2BGR)

    val warpStartNs = System.nanoTime()
    val localQuad = toRoiQuad(target.quad, roiRect, source.width, source.height)
    val basePts =
      listOf(
        localQuad.topLeft,
        localQuad.topRight,
        localQuad.bottomRight,
        localQuad.bottomLeft,
      )

    // 1) Clean 64x90 illumination map (inset 2.5% to exclude border bleed, 2-pass quadratic + clamped broad median)
    val illumW = MagicPipelineConstants.ILLUMINATION_MAP_W
    val illumH = MagicPipelineConstants.ILLUMINATION_MAP_H
    val illumQuad = insetQuadFraction(localQuad, 0.025f)
    val smallReal = warpRoiToFlat(pool.roiBgr, illumQuad, illumW, illumH)
    val illumResult = buildLowResIlluminationMap(smallReal)
    smallReal.release()

    val sceneStats = measureRoiCardSceneStats(pool.roiBgr, localQuad, basePts, illumResult.paperBgr)

    // 2) Render card at high res -> LUT normalize -> INTER_AREA downscale to ROI card size -> mild unsharp mask
    val cardWInRoi =
      ((hypot(localQuad.topRight.x - localQuad.topLeft.x, localQuad.topRight.y - localQuad.topLeft.y) +
        hypot(localQuad.bottomRight.x - localQuad.bottomLeft.x, localQuad.bottomRight.y - localQuad.bottomLeft.y)) * 0.5f)
        .coerceAtLeast(120f)
    val cardHInRoi =
      ((hypot(localQuad.bottomLeft.x - localQuad.topLeft.x, localQuad.bottomLeft.y - localQuad.topLeft.y) +
        hypot(localQuad.bottomRight.x - localQuad.topRight.x, localQuad.bottomRight.y - localQuad.topRight.y)) * 0.5f)
        .coerceAtLeast(168f)

    val workW = cardWInRoi.roundToInt().coerceIn(320, FLAT_W)
    val workH = cardHInRoi.roundToInt().coerceIn(448, FLAT_H)

    val cardBmp = CardAssetLoader.getCachedCardBitmap(context, chosenCard)
    prepareDownscaledCardFace(
      rawCard = cardBmp,
      assetKey = chosenCard.assetFileName,
      sceneStats = sceneStats,
      targetW = workW,
      targetH = workH,
      pool = pool,
    )

    // 3) Old Ace red mask dilated by 3 px for uncovered-ink safety verification
    val oldRedDilatedRoi = buildOldAceRedMaskDilatedInRoi(pool.roiBgr, basePts)

    val warpMs: Long
    val compositeStartNs: Long
    var uncoveredCount = 0

    try {
      // Fast 8-bit INTER_LINEAR warp + 8-bit illumination multiply inside ROI
      warpAndShadeInRoi(
        pool = pool,
        illumMap64 = illumResult.illumMap,
        baseQuadPts = basePts,
        workW = workW,
        workH = workH,
        expandPx = 0f,
        blurSigma = sceneStats.blurSigma,
      )
      warpMs = ((System.nanoTime() - warpStartNs) / 1_000_000L).coerceAtLeast(1L)
      compositeStartNs = System.nanoTime()

      val handMask = handDeferred.await()

      uncoveredCount = countUncoveredOldRed(oldRedDilatedRoi, pool.warpedMask, handMask)
      if (uncoveredCount > 0) {
        Log.w(TAG, "Found $uncoveredCount uncovered Ace red px; expanding corners by ${MagicPipelineConstants.COVERAGE_EXPAND_PX}px")
        warpAndShadeInRoi(
          pool = pool,
          illumMap64 = illumResult.illumMap,
          baseQuadPts = basePts,
          workW = workW,
          workH = workH,
          expandPx = MagicPipelineConstants.COVERAGE_EXPAND_PX,
          blurSigma = sceneStats.blurSigma,
        )
        uncoveredCount = countUncoveredOldRed(oldRedDilatedRoi, pool.warpedMask, handMask)
      }

      onStageChanged?.invoke(ProcessingProgressStage.FINISHING)

      // Single tight 8-bit ByteArray pass inside card bbox:
      // deterministic fixed-seed luminance grain (40% inside ink) + fully opaque 1px-inset card + 1px-feathered hand
      val paperAvg = ((sceneStats.paperB + sceneStats.paperG + sceneStats.paperR) / 3.0).roundToInt()
      val composedBgr =
        compositeRoiWithGrainAndBorderCleanup(
          pool = pool,
          basePts = basePts,
          handMask = handMask,
          noiseSigma = sceneStats.noiseSigma,
          paperAvgLuma = paperAvg,
        )

      Imgproc.cvtColor(composedBgr, pool.roiOutRgba, Imgproc.COLOR_BGR2RGBA)
      composedBgr.release()

      val totalRoiPx = roiW * roiH
      pool.outRgbaInts = pool.ensureIntBuf(pool.outRgbaInts, totalRoiPx)
      val rgbaBytes = ByteArray(totalRoiPx * 4)
      pool.roiOutRgba.get(0, 0, rgbaBytes)
      val outInts = pool.outRgbaInts
      for (i in 0 until totalRoiPx) {
        val b = i * 4
        val r = rgbaBytes[b].toInt() and 0xFF
        val g = rgbaBytes[b + 1].toInt() and 0xFF
        val bl = rgbaBytes[b + 2].toInt() and 0xFF
        val a = rgbaBytes[b + 3].toInt() and 0xFF
        outInts[i] = (a shl 24) or (r shl 16) or (g shl 8) or bl
      }

      val outBitmap = source.copy(Bitmap.Config.ARGB_8888, true)
      outBitmap.setPixels(outInts, 0, roiW, roiRect.left, roiRect.top, roiW, roiH)

      val compositeMs = ((System.nanoTime() - compositeStartNs) / 1_000_000L).coerceAtLeast(1L)
      val totalMs = decodeMs + detectMs + ((System.nanoTime() - totalStartNs) / 1_000_000L)
      val timings = PipelineTimings(decodeMs, detectMs, warpMs, compositeMs, totalMs)
      Log.d(TAG, "${chosenCard.assetFileName} timings -> ${timings.formatCompact()}, blur=${"%.2f".format(sceneStats.blurSigma)}, noise=${"%.2f".format(sceneStats.noiseSigma)}, uncoveredRed=$uncoveredCount")

      if (debugOutputDir != null) {
        debugOutputDir.mkdirs()
        val snap = outBitmap.copy(Bitmap.Config.ARGB_8888, false)
        // Persist debug snapshot strictly off the measured critical path
        Thread {
          try {
            saveBitmapPng(snap, File(debugOutputDir, "final_result.png"))
          } finally {
            snap.recycle()
          }
        }.start()
      }

      return@coroutineScope ReplacementOutput(outBitmap, timings, uncoveredCount)
    } finally {
      illumResult.illumMap.release()
      oldRedDilatedRoi.release()
    }
  }

  /**
   * Normalizes the 1500x2100 Bicycle asset at full resolution with cached stock LUT,
   * downscales cleanly with INTER_AREA to target ROI card dimensions, and applies a very
   * mild unsharp mask so indices and pips stay crisp after INTER_LINEAR warping.
   */
  private fun prepareDownscaledCardFace(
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

    val fullBgr =
      if (bgr.cols() == FLAT_W && bgr.rows() == FLAT_H) {
        bgr
      } else {
        Mat().also {
          Imgproc.resize(bgr, it, Size(FLAT_W.toDouble(), FLAT_H.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
          bgr.release()
        }
      }

    val stock = cardStockCache.getOrPut(assetKey) { estimateCardStockColor(fullBgr) }
    val paperAvg = ((sceneStats.paperB + sceneStats.paperG + sceneStats.paperR) / 3.0).toFloat().coerceAtLeast(90f)
    val blackLift = ((sceneStats.shadowFloor.toFloat() / paperAvg) * 0.40f * 255f).coerceIn(8f, 40f)

    val lutBytes = ByteArray(256 * 3)
    for (v in 0 until 256) {
      for (c in 0 until 3) {
        val norm = (v.toFloat() / stock[c].coerceAtLeast(130f)).coerceIn(0f, 1f)
        val boosted = if (norm >= 0.94f) 1f else norm
        val out = (blackLift + boosted * (255f - blackLift)).roundToInt().coerceIn(0, 255)
        lutBytes[v * 3 + c] = out.toByte()
      }
    }
    pool.lutMat.put(0, 0, lutBytes)

    val normalizedFull = Mat()
    Core.LUT(fullBgr, pool.lutMat, normalizedFull)
    fullBgr.release()

    // Downscale high-res normalized face with INTER_AREA
    Imgproc.resize(
      normalizedFull,
      pool.workCardBgr,
      Size(targetW.toDouble(), targetH.toDouble()),
      0.0,
      0.0,
      Imgproc.INTER_AREA,
    )
    normalizedFull.release()

    // Very mild unsharp mask before warping/blending
    val amt = MagicPipelineConstants.UNSHARP_AMOUNT
    Imgproc.GaussianBlur(pool.workCardBgr, pool.unsharpBlur, Size(3.0, 3.0), 0.75)
    Core.addWeighted(pool.workCardBgr, 1.0 + amt, pool.unsharpBlur, -amt, 0.0, pool.workCardBgr)
  }

  /**
   * 8-bit INTER_LINEAR perspective warp of downscaled card + 64x90 illumination map +
   * 1 px inset card mask + computed optical blur matching + 8-bit Core.multiply.
   */
  private fun warpAndShadeInRoi(
    pool: RoiWorkBuffers,
    illumMap64: Mat,
    baseQuadPts: List<PointF2D>,
    workW: Int,
    workH: Int,
    expandPx: Float,
    blurSigma: Double,
  ) {
    val roiW = pool.roiBgr.cols()
    val roiH = pool.roiBgr.rows()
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
    val srcWorkMat =
      MatOfPoint2f(
        Point(0.0, 0.0),
        Point(workW.toDouble(), 0.0),
        Point(workW.toDouble(), workH.toDouble()),
        Point(0.0, workH.toDouble()),
      )
    val srcIllumMat =
      MatOfPoint2f(
        Point(0.0, 0.0),
        Point(MagicPipelineConstants.ILLUMINATION_MAP_W.toDouble(), 0.0),
        Point(MagicPipelineConstants.ILLUMINATION_MAP_W.toDouble(), MagicPipelineConstants.ILLUMINATION_MAP_H.toDouble()),
        Point(0.0, MagicPipelineConstants.ILLUMINATION_MAP_H.toDouble()),
      )

    val hCardToRoi = Imgproc.getPerspectiveTransform(srcWorkMat, dstRoiMat)
    val hIllumToRoi = Imgproc.getPerspectiveTransform(srcIllumMat, dstRoiMat)

    // 8-bit INTER_LINEAR perspective warp (fast SIMD, zero float64/float32 Mat allocation)
    Imgproc.warpPerspective(
      pool.workCardBgr,
      pool.warpedCard,
      hCardToRoi,
      Size(roiW.toDouble(), roiH.toDouble()),
      Imgproc.INTER_LINEAR,
      Core.BORDER_REPLICATE,
    )

    // Computed blur sigma from real card edge sharpness + Laplacian variance
    if (blurSigma >= 0.20) {
      Imgproc.GaussianBlur(pool.warpedCard, pool.warpedCard, Size(0.0, 0.0), blurSigma)
    }

    Imgproc.warpPerspective(
      illumMap64,
      pool.warpedIllum,
      hIllumToRoi,
      Size(roiW.toDouble(), roiH.toDouble()),
      Imgproc.INTER_LINEAR,
      Core.BORDER_REPLICATE,
    )

    // 8-bit native multiply: shaded = (warpedCard * warpedIllum) / 255 -> CV_8UC3
    Core.multiply(pool.warpedCard, pool.warpedIllum, pool.shadedRoi, 1.0 / 255.0, CvType.CV_8UC3)

    // Card contour mask inset by 1 px, fully opaque (255) inside with zero alpha blending leakage
    val insetWork = MagicPipelineConstants.FINAL_MASK_INSET_PX.roundToInt().coerceIn(1, 4)
    buildRoundedMaskInto(pool.workCardMask, workW, workH, insetWork)
    Imgproc.warpPerspective(
      pool.workCardMask,
      pool.warpedMask,
      hCardToRoi,
      Size(roiW.toDouble(), roiH.toDouble()),
      Imgproc.INTER_LINEAR,
      Core.BORDER_CONSTANT,
    )
    // Snap near-interior AA values (>= 180) to strictly 255 so the card face is 100% opaque inside
    Imgproc.threshold(pool.warpedMask, pool.warpedMask, 179.0, 255.0, Imgproc.THRESH_BINARY)

    dstRoiMat.release()
    srcWorkMat.release()
    srcIllumMat.release()
    hCardToRoi.release()
    hIllumToRoi.release()
  }

  /**
   * Composites shaded card + deterministic luminance-only grain (40% in ink) + near-binary hand
   * mask inside the tight card bbox, then cleans any remaining bluish/background color in a thin
   * 2 px border ring via localized Photo.inpaint.
   */
  private fun compositeRoiWithGrainAndBorderCleanup(
    pool: RoiWorkBuffers,
    basePts: List<PointF2D>,
    handMask: MediaPipeHandSegmenter.HandMaskResult?,
    noiseSigma: Double,
    paperAvgLuma: Int,
  ): Mat {
    val roiW = pool.roiBgr.cols()
    val roiH = pool.roiBgr.rows()
    val byteCount3 = roiW * roiH * 3
    val byteCount1 = roiW * roiH

    pool.roiOrigBytes = pool.ensureExactByteBuf(pool.roiOrigBytes, byteCount3)
    pool.warpedCardBytes = pool.ensureExactByteBuf(pool.warpedCardBytes, byteCount3)
    pool.shadedBytes = pool.ensureExactByteBuf(pool.shadedBytes, byteCount3)
    pool.cardMaskBytes = pool.ensureExactByteBuf(pool.cardMaskBytes, byteCount1)
    pool.outBgrBytes = pool.ensureExactByteBuf(pool.outBgrBytes, byteCount3)

    pool.roiBgr.get(0, 0, pool.roiOrigBytes)
    pool.warpedCard.get(0, 0, pool.warpedCardBytes)
    pool.shadedRoi.get(0, 0, pool.shadedBytes)
    pool.warpedMask.get(0, 0, pool.cardMaskBytes)

    // Start output from original ROI bytes
    System.arraycopy(pool.roiOrigBytes, 0, pool.outBgrBytes, 0, byteCount3)

    val minX = basePts.minOf { it.x }.roundToInt().minus(4).coerceIn(0, roiW - 1)
    val maxX = basePts.maxOf { it.x }.roundToInt().plus(4).coerceIn(minX, roiW - 1)
    val minY = basePts.minOf { it.y }.roundToInt().minus(4).coerceIn(0, roiH - 1)
    val maxY = basePts.maxOf { it.y }.roundToInt().plus(4).coerceIn(minY, roiH - 1)

    val handBytes =
      if (handMask != null && handMask.width == roiW && handMask.height == roiH) {
        handMask.alphaMask
      } else {
        null
      }

    compositeBboxDeterministicLuminanceGrain(
      origBgr = pool.roiOrigBytes,
      unshadedCardBgr = pool.warpedCardBytes,
      shadedCardBgr = pool.shadedBytes,
      cardMask = pool.cardMaskBytes,
      handMask = handBytes,
      outBgr = pool.outBgrBytes,
      strideW = roiW,
      x0 = minX,
      y0 = minY,
      x1 = maxX,
      y1 = maxY,
      noiseSigma = noiseSigma,
      seed = FIXED_GRAIN_SEED,
    )

    val composedMat = Mat(roiH, roiW, CvType.CV_8UC3)
    composedMat.put(0, 0, pool.outBgrBytes)

    // Check thin 2 px border ring around card contour (excluding hand) for residual bluish/background bleed
    val contourMask = Mat.zeros(roiH, roiW, CvType.CV_8UC1)
    val polyPts = basePts.map { Point(it.x.toDouble(), it.y.toDouble()) }
    Imgproc.fillConvexPoly(contourMask, MatOfPoint(*polyPts.toTypedArray()), Scalar(255.0))

    val innerMask = Mat()
    val ringKSize = (MagicPipelineConstants.BORDER_INPAINT_RING_PX * 2 + 1).toDouble()
    val ringKernel = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(ringKSize, ringKSize))
    Imgproc.erode(contourMask, innerMask, ringKernel)
    val outerExpanded = Mat()
    val k3 = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(3.0, 3.0))
    Imgproc.dilate(contourMask, outerExpanded, k3)
    k3.release()
    ringKernel.release()

    val ringBand = Mat()
    Core.subtract(outerExpanded, innerMask, ringBand)
    contourMask.release()
    innerMask.release()
    outerExpanded.release()

    val ringFlags = ByteArray(byteCount1)
    ringBand.get(0, 0, ringFlags)
    ringBand.release()

    val darkThresh = (paperAvgLuma * 0.74f).roundToInt().coerceIn(55, 165)
    var inpaintCount = 0
    val inpaintMaskBytes = ByteArray(byteCount1)

    for (y in minY..maxY) {
      val rowOff = y * roiW
      for (x in minX..maxX) {
        val idx = rowOff + x
        if (ringFlags[idx] == 0.toByte()) continue
        // Never alter pixels covered by the user's fingers
        val hAlpha = if (handBytes != null) (handBytes[idx].toInt() and 0xFF) else 0
        if (hAlpha >= 64) continue
        // Only check border pixels not already covered by opaque new card face
        val cAlpha = pool.cardMaskBytes[idx].toInt() and 0xFF
        if (cAlpha >= 240) continue

        val bOff = idx * 3
        val b = pool.outBgrBytes[bOff].toInt() and 0xFF
        val g = pool.outBgrBytes[bOff + 1].toInt() and 0xFF
        val r = pool.outBgrBytes[bOff + 2].toInt() and 0xFF
        val luma = (299 * r + 587 * g + 114 * b) / 1000
        val nearHand = hasHandNeighbor(handBytes, roiW, roiH, x, y, radius = 4)

        val bluishCast = (b - r) > 8 || (b - g) > 7
        val darkCardEdge = nearHand && luma < darkThresh && (r - b) < 18
        if (bluishCast || darkCardEdge) {
          inpaintMaskBytes[idx] = 255.toByte()
          inpaintCount++
        }
      }
    }

    if (inpaintCount > 0) {
      val inpaintMask = Mat(roiH, roiW, CvType.CV_8UC1)
      inpaintMask.put(0, 0, inpaintMaskBytes)
      val cleaned = Mat()
      Photo.inpaint(composedMat, inpaintMask, cleaned, 2.0, Photo.INPAINT_TELEA)
      inpaintMask.release()
      composedMat.release()
      return cleaned
    }

    return composedMat
  }

  private fun hasHandNeighbor(
    handBytes: ByteArray?,
    w: Int,
    h: Int,
    x: Int,
    y: Int,
    radius: Int,
  ): Boolean {
    if (handBytes == null) return false
    val y0 = (y - radius).coerceAtLeast(0)
    val y1 = (y + radius).coerceAtMost(h - 1)
    val x0 = (x - radius).coerceAtLeast(0)
    val x1 = (x + radius).coerceAtMost(w - 1)
    var yy = y0
    while (yy <= y1) {
      val row = yy * w
      var xx = x0
      while (xx <= x1) {
        if ((handBytes[row + xx].toInt() and 0xFF) >= 96) return true
        xx += 2
      }
      yy += 2
    }
    return false
  }

  /**
   * Pure-Kotlin deterministic 8-bit compositor:
   * - Fixed-seed bounded CLT Gaussian (zero salt-and-pepper outliers)
   * - Luminance-only grain (identical deltaY added to B, G, R -> zero color noise)
   * - Attenuates grain to 40% inside ink pixels (pips/court artwork)
   * - Fully opaque inside cardMask; crisp near-binary hand composite on top.
   */
  internal fun compositeBboxDeterministicLuminanceGrain(
    origBgr: ByteArray,
    unshadedCardBgr: ByteArray,
    shadedCardBgr: ByteArray,
    cardMask: ByteArray,
    handMask: ByteArray?,
    outBgr: ByteArray,
    strideW: Int,
    x0: Int,
    y0: Int,
    x1: Int,
    y1: Int,
    noiseSigma: Double,
    seed: Long = FIXED_GRAIN_SEED,
  ) {
    var rng = seed xor 0x6E3779B97F4A7C15L
    val inkScale = MagicPipelineConstants.GRAIN_INK_SCALE
    val sigmaF = noiseSigma.toFloat().coerceAtLeast(0f)

    for (y in y0..y1) {
      val rowOff = y * strideW
      for (x in x0..x1) {
        val idx = rowOff + x
        val cAlpha = cardMask[idx].toInt() and 0xFF
        val hAlpha = if (handMask != null) (handMask[idx].toInt() and 0xFF) else 0
        if (cAlpha == 0 && hAlpha == 0) continue

        val p = idx * 3
        val sb = shadedCardBgr[p].toInt() and 0xFF
        val sg = shadedCardBgr[p + 1].toInt() and 0xFF
        val sr = shadedCardBgr[p + 2].toInt() and 0xFF

        // Ink attenuation: 1.0 on paper (minCh >= 230), 0.40 inside ink (minCh <= 180)
        val ub = unshadedCardBgr[p].toInt() and 0xFF
        val ug = unshadedCardBgr[p + 1].toInt() and 0xFF
        val ur = unshadedCardBgr[p + 2].toInt() and 0xFF
        val minCh = min(ub, min(ug, ur))
        val inkFactor =
          when {
            minCh >= 230 -> 1.0f
            minCh <= 180 -> inkScale
            else -> inkScale + (1.0f - inkScale) * ((minCh - 180) / 50f)
          }

        // Fixed-seed deterministic 4-uniform CLT unit Gaussian clamped to [-2.6, +2.6]
        rng = rng xor (rng shl 13)
        rng = rng xor (rng ushr 7)
        rng = rng xor (rng shl 17)
        val u1 = ((rng and 0xFFFFL).toInt() - 32768) * (1f / 65536f)
        val u2 = (((rng ushr 16) and 0xFFFFL).toInt() - 32768) * (1f / 65536f)
        val u3 = (((rng ushr 32) and 0xFFFFL).toInt() - 32768) * (1f / 65536f)
        val u4 = (((rng ushr 48) and 0xFFFFL).toInt() - 32768) * (1f / 65536f)
        val gauss = ((u1 + u2 + u3 + u4) * 1.7320508f).coerceIn(-2.6f, 2.6f)
        val dy = (gauss * sigmaF * inkFactor).roundToInt()

        var cb = (sb + dy).coerceIn(0, 255)
        var cg = (sg + dy).coerceIn(0, 255)
        var cr = (sr + dy).coerceIn(0, 255)

        val ob = origBgr[p].toInt() and 0xFF
        val og = origBgr[p + 1].toInt() and 0xFF
        val or_ = origBgr[p + 2].toInt() and 0xFF

        if (cAlpha < 255) {
          val invC = 255 - cAlpha
          cb = (cb * cAlpha + ob * invC + 127) / 255
          cg = (cg * cAlpha + og * invC + 127) / 255
          cr = (cr * cAlpha + or_ * invC + 127) / 255
        }

        if (hAlpha >= 255) {
          cb = ob
          cg = og
          cr = or_
        } else if (hAlpha > 0) {
          val invH = 255 - hAlpha
          cb = (ob * hAlpha + cb * invH + 127) / 255
          cg = (og * hAlpha + cg * invH + 127) / 255
          cr = (or_ * hAlpha + cr * invH + 127) / 255
        }

        outBgr[p] = cb.toByte()
        outBgr[p + 1] = cg.toByte()
        outBgr[p + 2] = cr.toByte()
      }
    }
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
   * Builds a clean 64x90 paper illumination map immune to local stains, dust, and border bleed:
   * 1) Excludes red ink, dark/saturated outlier spots, and outer 1 px border.
   * 2) Fits a 2-pass robust 2D quadratic surface c0 + c1*u + c2*v + c3*u^2 + c4*u*v + c5*v^2 per BGR.
   * 3) Fills invalid pixels with the quadratic model, applies a large medianBlur(19) + GaussianBlur,
   *    and clamps local deviations strictly to [-12, +4] around the quadratic surface.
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

    val realBytes = ByteArray(w * h * 3)
    val validBytes = ByteArray(w * h)
    smallRealBgr.get(0, 0, realBytes)
    validMask.get(0, 0, validBytes)
    validMask.release()

    // Exclude 1px outer frame and dark/colored outlier spots from initial fit
    val cleanPaper = BooleanArray(w * h)
    var sumB = 0.0; var sumG = 0.0; var sumR = 0.0; var cnt = 0
    for (y in 1 until h - 1) {
      for (x in 1 until w - 1) {
        val idx = y * w + x
        if (validBytes[idx] == 0.toByte()) continue
        val p = idx * 3
        val b = realBytes[p].toInt() and 0xFF
        val g = realBytes[p + 1].toInt() and 0xFF
        val r = realBytes[p + 2].toInt() and 0xFF
        val spread = max(r, max(g, b)) - min(r, min(g, b))
        val luma = 0.299 * r + 0.587 * g + 0.114 * b
        if (luma >= 75.0 && spread <= 38) {
          cleanPaper[idx] = true
          sumB += b; sumG += g; sumR += r; cnt++
        }
      }
    }
    val paperMean =
      if (cnt > 0) doubleArrayOf(sumB / cnt, sumG / cnt, sumR / cnt)
      else doubleArrayOf(195.0, 195.0, 195.0)

    val polyBytes = fitRobustQuadraticIllum2D(realBytes, cleanPaper, w, h, paperMean)

    // Build filled image replacing non-paper / stain pixels with the smooth polynomial before large median blur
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

    // Clamp local deviations strictly to [-12, +4] around the low-order polynomial surface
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

  /**
   * Fits a 2-pass robust 2D quadratic polynomial c0 + c1*u + c2*v + c3*u^2 + c4*u*v + c5*v^2 per BGR
   * channel. Outlier stains/dust with residual > 9.5 on Pass 1 are rejected before Pass 2.
   */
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
            val b0 = 1.0; val b1 = u; val b2 = v; val b3 = u * u; val b4 = u * v; val b5 = v2
            val basis = doubleArrayOf(b0, b1, b2, b3, b4, b5)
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
          ata[r][r] += 1e-4 // tiny ridge for numerical stability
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
    basePts: List<PointF2D>,
    paperMean: DoubleArray,
  ): RoiSceneStats {
    val pw = 240; val ph = 336
    val patch = warpRoiToFlat(roiBgr, localQuad, pw, ph)
    val gray = Mat()
    Imgproc.cvtColor(patch, gray, Imgproc.COLOR_BGR2GRAY)

    // Mask out red ink (dilated) + local gradients/edges so grain is measured ONLY on white paper
    val hsv = Mat(); val lab = Mat()
    Imgproc.cvtColor(patch, hsv, Imgproc.COLOR_BGR2HSV)
    Imgproc.cvtColor(patch, lab, Imgproc.COLOR_BGR2Lab)
    val redMask = buildRedInkMask(hsv, lab, strict = false)
    hsv.release(); lab.release()
    val redK = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(9.0, 9.0))
    Imgproc.dilate(redMask, redMask, redK)
    redK.release()

    val gMax = Mat(); val gMin = Mat(); val gRange = Mat(); val flatPaperMask = Mat()
    val rK = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(5.0, 5.0))
    Imgproc.dilate(gray, gMax, rK)
    Imgproc.erode(gray, gMin, rK)
    rK.release()
    Core.subtract(gMax, gMin, gRange)
    Core.inRange(gRange, Scalar(0.0), Scalar(18.0), flatPaperMask)
    gMax.release(); gMin.release(); gRange.release()

    val nonRed = Mat()
    Core.bitwise_not(redMask, nonRed)
    redMask.release()
    Core.bitwise_and(flatPaperMask, nonRed, flatPaperMask)
    nonRed.release()

    val marginRect = Rect(28, 36, pw - 56, ph - 72)
    val interiorGray = gray.submat(marginRect)
    val paperOnlySub = flatPaperMask.submat(marginRect)

    // 1) White-paper-only high-frequency luminance noise std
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
    flatPaperMask.release(); paperOnlySub.release()

    // 2) Continuous sharpness estimation from real card border edges + interior Laplacian (CV_16S, zero CV_64F)
    val edgeSharpness = measureCardEdgeSharpness(roiBgr, basePts)
    val lap16 = Mat(); val lMean = MatOfDouble(); val lStd = MatOfDouble()
    Imgproc.Laplacian(interiorGray, lap16, CvType.CV_16S)
    Core.meanStdDev(lap16, lMean, lStd)
    val paperAvg = ((paperMean[0] + paperMean[1] + paperMean[2]) / 3.0).coerceAtLeast(80.0)
    val lapNorm = (lStd.get(0, 0)[0] / paperAvg).coerceIn(0.02, 0.40)
    val minMax = Core.minMaxLoc(interiorGray)
    val shadowFloor = minMax.minVal.coerceIn(14.0, 62.0)

    val blurSigma = computeAdaptiveBlurSigma(edgeSharpness, lapNorm)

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

  /**
   * Computes a continuous optical blur sigma from real card edge slope (preferred) and normalized
   * interior Laplacian std.
   */
  internal fun computeAdaptiveBlurSigma(edgeSharpness: Double?, lapNormStd: Double): Double {
    val lapSharpness = (lapNormStd * 2.2).coerceIn(0.05, 0.50)
    val combined =
      if (edgeSharpness != null) 0.70 * edgeSharpness + 0.30 * lapSharpness
      else lapSharpness
    return ((0.37 - combined) * 3.3).coerceIn(0.0, 1.35)
  }

  private fun measureCardEdgeSharpness(roiBgr: Mat, pts: List<PointF2D>): Double? {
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

  private fun insetQuadFraction(q: DetectedCardQuad, frac: Float): DetectedCardQuad {
    val cx = (q.topLeft.x + q.topRight.x + q.bottomRight.x + q.bottomLeft.x) * 0.25f
    val cy = (q.topLeft.y + q.topRight.y + q.bottomRight.y + q.bottomLeft.y) * 0.25f
    val keep = 1f - frac
    fun p(pt: PointF2D) = PointF2D(cx + (pt.x - cx) * keep, cy + (pt.y - cy) * keep)
    return DetectedCardQuad(p(q.topLeft), p(q.topRight), p(q.bottomRight), p(q.bottomLeft))
  }

  private fun estimateCardStockColor(cardBgr: Mat): FloatArray {
    val w = cardBgr.cols()
    val h = cardBgr.rows()
    // Sample compact downscaled strip for instant stock estimation (< 0.5 ms)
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

  private fun buildOldAceRedMaskDilatedInRoi(roiBgr: Mat, pts: List<PointF2D>): Mat {
    val roiW = roiBgr.cols(); val roiH = roiBgr.rows()
    val hsv = Mat(); val lab = Mat()
    Imgproc.cvtColor(roiBgr, hsv, Imgproc.COLOR_BGR2HSV)
    Imgproc.cvtColor(roiBgr, lab, Imgproc.COLOR_BGR2Lab)
    val red = buildRedInkMask(hsv, lab, strict = false)
    hsv.release(); lab.release()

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

    val roiW = finalMaskRoi.cols()
    val roiH = finalMaskRoi.rows()
    if (handMask != null && handMask.width == roiW && handMask.height == roiH) {
      val hmMat = Mat(roiH, roiW, CvType.CV_8UC1)
      hmMat.put(0, 0, handMask.alphaMask)
      val nonHand = Mat()
      Imgproc.threshold(hmMat, nonHand, 96.0, 255.0, Imgproc.THRESH_BINARY_INV)
      Core.bitwise_and(uncoveredMask, nonHand, uncoveredMask)
      nonHand.release()
      hmMat.release()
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

  private fun buildRoundedMaskInto(mask: Mat, w: Int, h: Int, insetPx: Int) {
    mask.create(h, w, CvType.CV_8UC1)
    mask.setTo(Scalar(0.0))
    val cornerR = (w * 0.044).roundToInt().coerceAtLeast(4)
    val x0 = insetPx; val y0 = insetPx; val x1 = w - insetPx; val y1 = h - insetPx
    Imgproc.rectangle(mask, Point((x0 + cornerR).toDouble(), y0.toDouble()), Point((x1 - cornerR).toDouble(), y1.toDouble()), Scalar(255.0), -1)
    Imgproc.rectangle(mask, Point(x0.toDouble(), (y0 + cornerR).toDouble()), Point(x1.toDouble(), (y1 - cornerR).toDouble()), Scalar(255.0), -1)
    Imgproc.circle(mask, Point((x0 + cornerR).toDouble(), (y0 + cornerR).toDouble()), cornerR, Scalar(255.0), -1)
    Imgproc.circle(mask, Point((x1 - cornerR).toDouble(), (y0 + cornerR).toDouble()), cornerR, Scalar(255.0), -1)
    Imgproc.circle(mask, Point((x1 - cornerR).toDouble(), (y1 - cornerR).toDouble()), cornerR, Scalar(255.0), -1)
    Imgproc.circle(mask, Point((x0 + cornerR).toDouble(), (y1 - cornerR).toDouble()), cornerR, Scalar(255.0), -1)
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

  private fun saveBitmapPng(bmp: Bitmap, file: File) {
    runCatching { FileOutputStream(file).use { out -> bmp.compress(Bitmap.CompressFormat.PNG, 100, out) } }
  }
}
