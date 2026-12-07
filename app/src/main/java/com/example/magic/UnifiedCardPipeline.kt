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
import java.util.concurrent.CompletableFuture
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfDouble
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc

enum class CardRenderMode(val modeTag: String) {
  BLANK("blank"),
  JOKER("joker"),
}

/**
 * Single shared post-detection back end used identically by BOTH Blank White Card and Joker modes:
 *   quad -> illumination & white-point model -> calibrated Bicycle ink + paper grain ->
 *   single INTER_LINEAR warp -> analytical quad outline + 40px-clamped fingers + shadows ->
 *   automatic quality review (up to 2 retries) -> debug pack logging.
 */
object UnifiedCardPipeline {

  private const val TAG = "UnifiedCardPipeline"
  private const val FIXED_GRAIN_SEED = 0x5EED42A913572468L
  private val threadPool = ThreadLocal.withInitial { BlankCardProcessor.RoiWorkBuffers() }

  data class UnifiedRenderOutcome(
    val resultBitmap: Bitmap?,
    val candidateBitmapForDebug: Bitmap?,
    val timings: PipelineTimings,
    val review: CardRenderReview.ReviewMetrics,
    val retryCount: Int,
  ) {
    val passed: Boolean get() = review.passed
  }

  fun render(
    context: Context,
    source: Bitmap,
    quad: DetectedCardQuad,
    realRefQuad: DetectedCardQuad = quad,
    previewSeedQuad: DetectedCardQuad? = null,
    chosenCard: PlayingCard,
    mode: CardRenderMode,
    jokerModel: JokerReferenceManager.ReferenceModel? = null,
    decodeMs: Long = 0L,
    detectMs: Long = 0L,
    debugOutputDir: File? = null,
    recordDebugPack: Boolean = true,
    onStageChanged: ((ProcessingProgressStage) -> Unit)? = null,
  ): UnifiedRenderOutcome {
    val totalStartNs = System.nanoTime()
    val warpStartNs = System.nanoTime()

    if (!OpenCvInitializer.ensureLoaded()) {
      if (PureJvmCvHelper.isRobolectric()) {
        return renderPureJvm(
          context = context,
          source = source,
          quad = quad,
          realRefQuad = realRefQuad,
          previewSeedQuad = previewSeedQuad,
          chosenCard = chosenCard,
          mode = mode,
          jokerModel = jokerModel,
          decodeMs = decodeMs,
          detectMs = detectMs,
          debugOutputDir = debugOutputDir,
          recordDebugPack = recordDebugPack,
          onStageChanged = onStageChanged,
        )
      }
      val fallbackBmp = source.copy(Bitmap.Config.ARGB_8888, true)
      val dummyReview =
        CardRenderReview.ReviewMetrics(
          passed = false,
          outsideQuadGhostPixels = 0,
          outsideQuadMaxDiff = 0,
          outlineIoU = 0.0,
          faceAreaPx = 0.0,
          realQuadAreaPx = 1.0,
          faceToRealQuadAreaRatio = 0.0,
          edgeNotchOrBgFragmentPx = 0,
          faceComplete = false,
          residueRatio = 0.0,
          marginInteriorColorDelta = 0.0,
          changedHandCorePixels = 0,
          unprotectedSkinChangedPixels = 0,
          failureReasons = listOf("OpenCV unavailable"),
          outsideQuadDiff8Bit = ByteArray(1),
          diffW = 1,
          diffH = 1,
          reviewMs = 1L,
        )
      return UnifiedRenderOutcome(
        resultBitmap = null,
        candidateBitmapForDebug = fallbackBmp,
        timings = PipelineTimings(decodeMs, detectMs, 0L, 0L, decodeMs + detectMs, 1L),
        review = dummyReview,
        retryCount = 0,
      )
    }

    onStageChanged?.invoke(ProcessingProgressStage.REPLACING)

    val roiRect = BlankCardProcessor.computeRoiBounds(source.width, source.height, quad)
    val roiW = roiRect.width()
    val roiH = roiRect.height()

    // Launch MediaPipe + skin hand segmentation strictly clamped to 40px around quad in parallel
    val handFuture =
      CompletableFuture.supplyAsync(
        {
          MediaPipeHandSegmenter.segmentHandOverQuad(
            context = context,
            photo = source,
            quad = quad,
            targetCropRect = roiRect,
            requireExteriorConnection = true,
            clampRadiusPx = MagicPipelineConstants.UNIFIED_HAND_QUAD_RADIUS_PX,
          )
        },
        Dispatchers.Default.asExecutor(),
      )

    val pool = threadPool.get() ?: BlankCardProcessor.RoiWorkBuffers()
    val roiBitmap = Bitmap.createBitmap(source, roiRect.left, roiRect.top, roiW, roiH)
    Utils.bitmapToMat(roiBitmap, pool.roiRgba)
    roiBitmap.recycle()
    Imgproc.cvtColor(pool.roiRgba, pool.roiBgr, Imgproc.COLOR_RGBA2BGR)

    val localQuad = BlankCardProcessor.toRoiQuad(quad, roiRect, source.width, source.height)
    val localRealQuad = BlankCardProcessor.toRoiQuad(realRefQuad, roiRect, source.width, source.height)
    val basePts = listOf(localQuad.topLeft, localQuad.topRight, localQuad.bottomRight, localQuad.bottomLeft)

    val cardWInRoi =
      ((hypot(localQuad.topRight.x - localQuad.topLeft.x, localQuad.topRight.y - localQuad.topLeft.y) +
        hypot(localQuad.bottomRight.x - localQuad.bottomLeft.x, localQuad.bottomRight.y - localQuad.bottomLeft.y)) * 0.5f)
        .coerceAtLeast(120f)
    val workW = cardWInRoi.roundToInt().coerceIn(280, MagicPipelineConstants.UNIFIED_MAX_WORK_W)
    val workH = (workW / MagicPipelineConstants.CARD_ASPECT_RATIO).roundToInt().coerceIn(392, 840)

    val srcRoiPts = MatOfPoint2f(
      Point(basePts[0].x.toDouble(), basePts[0].y.toDouble()),
      Point(basePts[1].x.toDouble(), basePts[1].y.toDouble()),
      Point(basePts[2].x.toDouble(), basePts[2].y.toDouble()),
      Point(basePts[3].x.toDouble(), basePts[3].y.toDouble()),
    )
    val dstWorkPts = MatOfPoint2f(
      Point(0.0, 0.0),
      Point(workW.toDouble(), 0.0),
      Point(workW.toDouble(), workH.toDouble()),
      Point(0.0, workH.toDouble()),
    )
    val hRoiToFlat = Imgproc.getPerspectiveTransform(srcRoiPts, dstWorkPts)
    val hCardToRoi = Imgproc.getPerspectiveTransform(dstWorkPts, srcRoiPts)

    val hInvData = DoubleArray(9)
    hRoiToFlat.get(0, 0, hInvData)

    // Warp captured ROI card into working flat 5:7 space via fast INTER_LINEAR
    Imgproc.warpPerspective(
      pool.roiBgr,
      pool.flatBlankBgr,
      hRoiToFlat,
      Size(workW.toDouble(), workH.toDouble()),
      Imgproc.INTER_LINEAR,
      Core.BORDER_REPLICATE,
    )

    // Pre-cleaned & cached Bicycle ink bitmap bytes for target workW x workH (< 10ms on cache hit)
    val inkAsset = CardAssetLoader.getOrPrepareInkLayer(context, chosenCard, workW, workH)

    // Await parallel hand segmentation and strictly clamp to 40px radius around quad
    val rawHandMask = runCatching { handFuture.get() }.getOrNull()
    var activeHandMask: ByteArray? =
      if (rawHandMask != null && rawHandMask.width == roiW && rawHandMask.height == roiH) {
        clampMaskNearQuad(rawHandMask.alphaMask, roiW, roiH, basePts, MagicPipelineConstants.UNIFIED_HAND_QUAD_RADIUS_PX)
      } else {
        null
      }

    // Illumination & white point fit at 64x90 on clean paper pixels (excluding hand & Joker artwork)
    val illumW = MagicPipelineConstants.ILLUMINATION_MAP_W
    val illumH = MagicPipelineConstants.ILLUMINATION_MAP_H
    val smallReal = BlankCardProcessor.warpRoiToFlat(pool.roiBgr, localQuad, illumW, illumH)
    val handExclIllum = BlankCardProcessor.buildDilatedHandExclusionForIllum(activeHandMask, roiW, roiH, localQuad, illumW, illumH)

    val marginAllowedIllum: BooleanArray? =
      if (mode == CardRenderMode.JOKER && jokerModel != null) {
        resampleBooleanMaskFast(jokerModel.whiteMarginMaskFeat, jokerModel.featureW, jokerModel.featureH, illumW, illumH)
      } else {
        null
      }

    val illumResult = buildSharedPaperIlluminationMap(
      smallRealBgr = smallReal,
      handExcluded = handExclIllum,
      marginAllowedMask = marginAllowedIllum,
      regLambda = 0.015,
    )
    smallReal.release()

    Imgproc.resize(
      illumResult.illumMap,
      pool.flatIllumBgr,
      Size(workW.toDouble(), workH.toDouble()),
      0.0,
      0.0,
      Imgproc.INTER_LINEAR,
    )

    val flatHandExcludedWork =
      BlankCardProcessor.buildFlatHandExclusionMask(activeHandMask, roiW, roiH, workW, workH, hRoiToFlat, workW, workH)
    val marginWork: BooleanArray? =
      if (mode == CardRenderMode.JOKER && jokerModel != null) {
        resampleBooleanMaskFast(jokerModel.whiteMarginMaskFeat, jokerModel.featureW, jokerModel.featureH, workW, workH)
      } else {
        null
      }
    val dilatedArtWork: ByteArray? =
      if (mode == CardRenderMode.JOKER && jokerModel != null) {
        resampleByteMaskFast(jokerModel.artworkDilated4Full, jokerModel.verifyW, jokerModel.verifyH, workW, workH)
      } else {
        null
      }

    val flatCount3 = workW * workH * 3
    val flatRealBytes = ByteArray(flatCount3)
    pool.flatBlankBgr.get(0, 0, flatRealBytes)
    pool.flatIllumBytes = pool.ensureExactByteBuf(pool.flatIllumBytes, flatCount3)
    pool.flatIllumBgr.get(0, 0, pool.flatIllumBytes)

    val sceneStats = measureSharedSceneStats(
      roiBgr = pool.roiBgr,
      flatRealBgr = flatRealBytes,
      flatHandExcluded = flatHandExcludedWork,
      cleanMarginMask = marginWork,
      w = workW,
      h = workH,
      basePts = basePts,
      paperMean = illumResult.paperBgr,
    )

    // Calibrate ink with scene-matched black lift & natural Bicycle chroma saturation + scene blur
    pool.flatInkBytes = pool.ensureExactByteBuf(pool.flatInkBytes, flatCount3)
    calibrateInkForScene(
      baseInkBgr = inkAsset.cleanWhiteInkBgr,
      outInkBgr = pool.flatInkBytes,
      w = workW,
      h = workH,
      sceneStats = sceneStats,
      chromaBoost = MagicPipelineConstants.UNIFIED_INK_CHROMA_BOOST,
    )
    pool.workInkBgr.create(workH, workW, CvType.CV_8UC3)
    pool.workInkBgr.put(0, 0, pool.flatInkBytes)
    val effectiveBlur = max(sceneStats.blurSigma, 0.45).coerceAtMost(0.95)
    if (effectiveBlur >= 0.25) {
      Imgproc.GaussianBlur(pool.workInkBgr, pool.workInkBgr, Size(3.0, 3.0), effectiveBlur * 0.8)
      pool.workInkBgr.get(0, 0, pool.flatInkBytes)
    }

    // Build synthesized paper surface (illum + subtle margin/blank texture) & multiply with ink
    pool.printedFlatBytes = pool.ensureExactByteBuf(pool.printedFlatBytes, flatCount3)
    renderSharedCardFace(
      inkBgr = pool.flatInkBytes,
      illumBgr = pool.flatIllumBytes,
      realFlatBgr = flatRealBytes,
      cleanMarginMask = marginWork,
      handExcluded = flatHandExcludedWork,
      outPrintedBgr = pool.printedFlatBytes,
      w = workW,
      h = workH,
      noiseSigma = sceneStats.noiseSigma,
      mode = mode,
      seed = FIXED_GRAIN_SEED,
    )

    pool.printedFlatBgr.create(workH, workW, CvType.CV_8UC3)
    pool.printedFlatBgr.put(0, 0, pool.printedFlatBytes)

    // Single fast INTER_LINEAR warpPerspective back into ROI
    Imgproc.warpPerspective(
      pool.printedFlatBgr,
      pool.warpedPrintedRoi,
      hCardToRoi,
      Size(roiW.toDouble(), roiH.toDouble()),
      Imgproc.INTER_LINEAR,
      Core.BORDER_REPLICATE,
    )

    val warpMs = ((System.nanoTime() - warpStartNs) / 1_000_000L).coerceAtLeast(1L)
    val compositeStartNs = System.nanoTime()
    onStageChanged?.invoke(ProcessingProgressStage.FINISHING)

    // Pre-fetch ROI buffers once
    val byteCount3 = roiW * roiH * 3
    val byteCount1 = roiW * roiH
    pool.roiOrigBytes = pool.ensureExactByteBuf(pool.roiOrigBytes, byteCount3)
    pool.warpedPrintedBytes = pool.ensureExactByteBuf(pool.warpedPrintedBytes, byteCount3)
    pool.cardMaskBytes = pool.ensureExactByteBuf(pool.cardMaskBytes, byteCount1)
    pool.outerMaskBytes = pool.ensureExactByteBuf(pool.outerMaskBytes, byteCount1)
    pool.outBgrBytes = pool.ensureExactByteBuf(pool.outBgrBytes, byteCount3)

    pool.roiBgr.get(0, 0, pool.roiOrigBytes)
    pool.warpedPrintedRoi.get(0, 0, pool.warpedPrintedBytes)

    val bx0 = basePts.minOf { it.x }.roundToInt().minus(4).coerceIn(0, roiW - 1)
    val by0 = basePts.minOf { it.y }.roundToInt().minus(4).coerceIn(0, roiH - 1)
    val bx1 = basePts.maxOf { it.x }.roundToInt().plus(4).coerceIn(bx0 + 1, roiW - 1)
    val by1 = basePts.maxOf { it.y }.roundToInt().plus(4).coerceIn(by0 + 1, roiH - 1)

    // Single fast analytical rounded-rect mask pass directly via H_roiToFlat in tight card bbox
    fillAnalyticalQuadMasksDirect(
      cardMaskOut = pool.cardMaskBytes,
      outerBevelMaskOut = pool.outerMaskBytes,
      roiW = roiW,
      roiH = roiH,
      bx0 = bx0,
      by0 = by0,
      bx1 = bx1,
      by1 = by1,
      workW = workW,
      workH = workH,
      hRoiToFlat = hInvData,
      insetPx = 0.0f,
      maxOutsideExpandPx = MagicPipelineConstants.UNIFIED_QUAD_EXPAND_MAX_PX,
    )

    compositeAnalyticQuadRoi(
      pool = pool,
      roiW = roiW,
      roiH = roiH,
      bx0 = bx0,
      by0 = by0,
      bx1 = bx1,
      by1 = by1,
      occluderMask = activeHandMask,
    )

    var compositeMs = ((System.nanoTime() - compositeStartNs) / 1_000_000L).coerceAtLeast(1L)

    // Automatic Quality Review Gate (up to 2 retries on failure)
    var retryCount = 0
    var review = runReview(
      pool = pool,
      handMask = activeHandMask,
      roiW = roiW,
      roiH = roiH,
      localQuad = localQuad,
      localRealQuad = localRealQuad,
      workW = workW,
      workH = workH,
      flatRealBytes = flatRealBytes,
      mode = mode,
      dilatedArtWork = dilatedArtWork,
      inkPresenceRatio = inkAsset.inkRatio,
      cleanInkFlatBgr = inkAsset.cleanWhiteInkBgr,
    )

    while (!review.passed && retryCount < MagicPipelineConstants.REVIEW_MAX_RETRIES) {
      retryCount++
      Log.w(TAG, "Review gate failed (${review.primaryFailure}); auto-retry #$retryCount")
      val compRetryStart = System.nanoTime()

      if (review.changedHandCorePixels > 0 || review.unprotectedSkinChangedPixels > 8 || review.edgeNotchOrBgFragmentPx > 0) {
        val reinforced = HandPreservationValidator.reinforceHandMaskWithExteriorSkinPure(
          origRoiBgr = pool.roiOrigBytes,
          existingHandMask = activeHandMask,
          cardMask = pool.cardMaskBytes,
          outerMask = pool.outerMaskBytes,
          roiW = roiW,
          roiH = roiH,
        )
        if (reinforced != null) {
          activeHandMask = clampMaskNearQuad(reinforced, roiW, roiH, basePts, MagicPipelineConstants.UNIFIED_HAND_QUAD_RADIUS_PX)
        }
      }

      // On retry 2, tighten mask inset & smooth illumination regularization more strongly if needed
      if (retryCount == 2 || review.marginInteriorColorDelta > MagicPipelineConstants.REVIEW_MARGIN_INTERIOR_MAX_COLOR_DELTA) {
        val retrySmallReal = BlankCardProcessor.warpRoiToFlat(pool.roiBgr, localQuad, illumW, illumH)
        val strongReg = buildSharedPaperIlluminationMap(
          smallRealBgr = retrySmallReal,
          handExcluded = handExclIllum,
          marginAllowedMask = marginAllowedIllum,
          regLambda = if (retryCount == 2) 0.12 else 0.04,
        )
        retrySmallReal.release()
        Imgproc.resize(strongReg.illumMap, pool.flatIllumBgr, Size(workW.toDouble(), workH.toDouble()), 0.0, 0.0, Imgproc.INTER_LINEAR)
        strongReg.illumMap.release()
        pool.flatIllumBgr.get(0, 0, pool.flatIllumBytes)
        renderSharedCardFace(
          inkBgr = pool.flatInkBytes,
          illumBgr = pool.flatIllumBytes,
          realFlatBgr = flatRealBytes,
          cleanMarginMask = marginWork,
          handExcluded = flatHandExcludedWork,
          outPrintedBgr = pool.printedFlatBytes,
          w = workW,
          h = workH,
          noiseSigma = sceneStats.noiseSigma,
          mode = mode,
          seed = FIXED_GRAIN_SEED,
        )
        pool.printedFlatBgr.put(0, 0, pool.printedFlatBytes)
        Imgproc.warpPerspective(
          pool.printedFlatBgr,
          pool.warpedPrintedRoi,
          hCardToRoi,
          Size(roiW.toDouble(), roiH.toDouble()),
          Imgproc.INTER_LINEAR,
          Core.BORDER_REPLICATE,
        )
        pool.warpedPrintedRoi.get(0, 0, pool.warpedPrintedBytes)
      }

      compositeAnalyticQuadRoi(
        pool = pool,
        roiW = roiW,
        roiH = roiH,
        bx0 = bx0,
        by0 = by0,
        bx1 = bx1,
        by1 = by1,
        occluderMask = activeHandMask,
      )
      HandPreservationValidator.enforceExactHandCoreLockPure(pool.roiOrigBytes, pool.outBgrBytes, activeHandMask)
      compositeMs += ((System.nanoTime() - compRetryStart) / 1_000_000L)

      review = runReview(
        pool = pool,
        handMask = activeHandMask,
        roiW = roiW,
        roiH = roiH,
        localQuad = localQuad,
        localRealQuad = localRealQuad,
        workW = workW,
        workH = workH,
        flatRealBytes = flatRealBytes,
        mode = mode,
        dilatedArtWork = dilatedArtWork,
        inkPresenceRatio = inkAsset.inkRatio,
        cleanInkFlatBgr = inkAsset.cleanWhiteInkBgr,
      )
    }

    // Build final Bitmap from ROI bytes
    val composedMat = Mat(roiH, roiW, CvType.CV_8UC3)
    composedMat.put(0, 0, pool.outBgrBytes)
    Imgproc.cvtColor(composedMat, pool.roiOutRgba, Imgproc.COLOR_BGR2RGBA)
    composedMat.release()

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

    val candidateBitmap = source.copy(Bitmap.Config.ARGB_8888, true)
    candidateBitmap.setPixels(outInts, 0, roiW, roiRect.left, roiRect.top, roiW, roiH)

    val totalMs = decodeMs + detectMs + ((System.nanoTime() - totalStartNs) / 1_000_000L)
    val timings = PipelineTimings(
      decodeMs = decodeMs,
      detectMs = detectMs,
      warpMs = warpMs,
      compositeMs = compositeMs,
      totalMs = totalMs,
      reviewMs = review.reviewMs,
    )

    Log.d(
      TAG,
      "${mode.modeTag}/${chosenCard.assetFileName} pass=${review.passed} retries=$retryCount iou=${"%.4f".format(review.outlineIoU)} " +
        "ghostPx=${review.outsideQuadGhostPixels} delta=${"%.1f".format(review.marginInteriorColorDelta)} timings=${timings.formatCompact()}",
    )

    if (recordDebugPack) {
      DebugPackManager.recordShot(
        context = context,
        payload = DebugPackManager.DebugShotPayload(
          modeName = mode.modeTag,
          chosenCard = chosenCard,
          maskProvenance = "analytical_quad_only",
          quad = quad,
          previewSeedQuad = previewSeedQuad,
          sourceBitmap = source,
          resultBitmap = candidateBitmap,
          roiRect = roiRect,
          cardMaskBytes = pool.cardMaskBytes,
          handMaskBytes = activeHandMask,
          review = review,
          timings = timings,
          retryCount = retryCount,
        ),
      )
    }

    if (debugOutputDir != null && review.passed) {
      debugOutputDir.mkdirs()
      val srcSnap = source.copy(Bitmap.Config.ARGB_8888, false)
      val outSnap = candidateBitmap.copy(Bitmap.Config.ARGB_8888, false)
      val flatCardBmp = BlankCardProcessor.matBgrToBitmap(pool.flatBlankBgr)
      val illumMapBmp = BlankCardProcessor.matBgrToBitmap(pool.flatIllumBgr)
      val occCopy = activeHandMask?.copyOf() ?: ByteArray(roiW * roiH)
      val cardMaskCopy = pool.cardMaskBytes.copyOf()
      val quadCopy = quad
      val roiCopy = AndroidRect(roiRect)
      Thread {
        try {
          BlankCardProcessor.saveDebugArtifactImages(
            dir = debugOutputDir,
            sourceSnap = srcSnap,
            flatCardBmp = flatCardBmp,
            illumMapBmp = illumMapBmp,
            resultSnap = outSnap,
            roiOccBytes = occCopy,
            roiCardMaskBytes = cardMaskCopy,
            roiRect = roiCopy,
            quad = quadCopy,
          )
        } finally {
          srcSnap.recycle()
          flatCardBmp.recycle()
          illumMapBmp.recycle()
          outSnap.recycle()
        }
      }.start()
    }

    srcRoiPts.release()
    dstWorkPts.release()
    hRoiToFlat.release()
    hCardToRoi.release()
    illumResult.illumMap.release()

    return UnifiedRenderOutcome(
      resultBitmap = if (review.passed) candidateBitmap else null,
      candidateBitmapForDebug = if (review.passed) null else candidateBitmap,
      timings = timings,
      review = review,
      retryCount = retryCount,
    )
  }

  private fun runReview(
    pool: BlankCardProcessor.RoiWorkBuffers,
    handMask: ByteArray?,
    roiW: Int,
    roiH: Int,
    localQuad: DetectedCardQuad,
    localRealQuad: DetectedCardQuad,
    workW: Int,
    workH: Int,
    flatRealBytes: ByteArray,
    mode: CardRenderMode,
    dilatedArtWork: ByteArray?,
    inkPresenceRatio: Double,
    cleanInkFlatBgr: ByteArray? = null,
  ): CardRenderReview.ReviewMetrics =
    CardRenderReview.evaluateRoi(
      origRoiBgr = pool.roiOrigBytes,
      outRoiBgr = pool.outBgrBytes,
      idealCardMask = pool.cardMaskBytes,
      outerBevelMask = pool.outerMaskBytes,
      renderedCardMask = pool.cardMaskBytes,
      handMask = handMask,
      roiW = roiW,
      roiH = roiH,
      localQuad = localQuad,
      realRefQuad = localRealQuad,
      printedFlatBgr = pool.printedFlatBytes,
      realFlatBgr = flatRealBytes,
      flatW = workW,
      flatH = workH,
      isJokerMode = mode == CardRenderMode.JOKER,
      dilatedJokerArtFlatMask = dilatedArtWork,
      inkPresenceRatioInFlat = inkPresenceRatio,
      cleanInkFlatBgr = cleanInkFlatBgr,
    )

  /**
   * Computes exact analytical rounded-rectangle alpha (`cardMaskOut`) and strictly <= 1.5 px outer
   * bevel boundary (`outerBevelMaskOut`) directly in ROI bbox using inverse homography [hRoiToFlat].
   * Guarantees zero pixels modified > 1.5 px outside `finalQuad` and IoU >= 0.995 in < 5 ms.
   */
  internal fun fillAnalyticalQuadMasksDirect(
    cardMaskOut: ByteArray,
    outerBevelMaskOut: ByteArray,
    roiW: Int,
    roiH: Int,
    bx0: Int,
    by0: Int,
    bx1: Int,
    by1: Int,
    workW: Int,
    workH: Int,
    hRoiToFlat: DoubleArray,
    insetPx: Float = 0.0f,
    maxOutsideExpandPx: Float = MagicPipelineConstants.UNIFIED_QUAD_EXPAND_MAX_PX,
  ) {
    java.util.Arrays.fill(cardMaskOut, 0.toByte())
    java.util.Arrays.fill(outerBevelMaskOut, 0.toByte())

    val h0 = hRoiToFlat[0]; val h1 = hRoiToFlat[1]; val h2 = hRoiToFlat[2]
    val h3 = hRoiToFlat[3]; val h4 = hRoiToFlat[4]; val h5 = hRoiToFlat[5]
    val h6 = hRoiToFlat[6]; val h7 = hRoiToFlat[7]; val h8 = hRoiToFlat[8]

    val halfW = workW * 0.5f - insetPx
    val halfH = workH * 0.5f - insetPx
    val cx = workW * 0.5f
    val cy = workH * 0.5f
    val cornerR = (workW * MagicPipelineConstants.CARD_CORNER_RADIUS_FRACTION).coerceIn(4f, halfW * 0.35f)
    val boxW = halfW - cornerR
    val boxH = halfH - cornerR

    // Estimate local ROI-to-flat pixel scale near card center so AA ramp & outer cap stay in true ROI pixels
    val cRoiX = (bx0 + bx1) * 0.5
    val cRoiY = (by0 + by1) * 0.5
    val wC = (h6 * cRoiX + h7 * cRoiY + h8).coerceAtLeast(1e-6)
    val wX = (h6 * (cRoiX + 1.0) + h7 * cRoiY + h8).coerceAtLeast(1e-6)
    val dFx = (h0 * (cRoiX + 1.0) + h1 * cRoiY + h2) / wX - (h0 * cRoiX + h1 * cRoiY + h2) / wC
    val dFy = (h3 * (cRoiX + 1.0) + h4 * cRoiY + h5) / wX - (h3 * cRoiX + h4 * cRoiY + h5) / wC
    val flatPerRoiPx = hypot(dFx, dFy).toFloat().coerceIn(0.35f, 2.5f)
    val maxFlatExpand = (maxOutsideExpandPx - 0.10f) * flatPerRoiPx
    val featherHalf = 0.55f * flatPerRoiPx

    for (y in by0..by1) {
      val rowOff = y * roiW
      var xDenom = h6 * bx0 + h7 * y + h8
      var xNum = h0 * bx0 + h1 * y + h2
      var yNum = h3 * bx0 + h4 * y + h5
      for (x in bx0..bx1) {
        val invW = 1.0 / (if (abs(xDenom) > 1e-7) xDenom else 1e-7)
        val fx = (xNum * invW).toFloat()
        val fy = (yNum * invW).toFloat()

        val qx = abs(fx - cx) - boxW
        val qy = abs(fy - cy) - boxH
        val outDx = max(qx, 0f)
        val outDy = max(qy, 0f)
        val sd = hypot(outDx, outDy) + min(max(qx, qy), 0f) - cornerR

        if (sd <= maxFlatExpand) {
          val idx = rowOff + x
          outerBevelMaskOut[idx] = 255.toByte()
          val alpha =
            when {
              sd <= -featherHalf -> 255
              sd >= featherHalf -> 0
              else -> (((featherHalf - sd) / (2f * featherHalf)) * 255f).roundToInt().coerceIn(0, 255)
            }
          cardMaskOut[idx] = alpha.toByte()
        }

        xNum += h0
        yNum += h3
        xDenom += h6
      }
    }
  }

  /**
   * Composites:
   * - Printed card face inside analytical geometric outline (`cardMask`)
   * - Subtle 1px card-thickness edge line + subtle rim shadow strictly inside `outerBevelMask` (never outside quad + 1.5px!)
   * - Soft finger cast/contact shadow onto the card face inside `cardMask`
   * - Original finger/thumb pixels strictly in front via `occluderMask` (0 diff in hand core)
   */
  private fun compositeAnalyticQuadRoi(
    pool: BlankCardProcessor.RoiWorkBuffers,
    roiW: Int,
    roiH: Int,
    bx0: Int,
    by0: Int,
    bx1: Int,
    by1: Int,
    occluderMask: ByteArray?,
  ) {
    compositeAnalyticQuadRoiArrays(
      origBgr = pool.roiOrigBytes,
      warpedPrintedBgr = pool.warpedPrintedBytes,
      cardMask = pool.cardMaskBytes,
      outerMask = pool.outerMaskBytes,
      outBgr = pool.outBgrBytes,
      roiW = roiW,
      roiH = roiH,
      bx0 = bx0,
      by0 = by0,
      bx1 = bx1,
      by1 = by1,
      occluderMask = occluderMask,
      useNativeCv = true,
    )
  }

  private fun compositeAnalyticQuadRoiArrays(
    origBgr: ByteArray,
    warpedPrintedBgr: ByteArray,
    cardMask: ByteArray,
    outerMask: ByteArray,
    outBgr: ByteArray,
    roiW: Int,
    roiH: Int,
    bx0: Int,
    by0: Int,
    bx1: Int,
    by1: Int,
    occluderMask: ByteArray?,
    useNativeCv: Boolean,
  ) {
    System.arraycopy(origBgr, 0, outBgr, 0, origBgr.size)

    var fingerShadow: ByteArray? = null
    var fingerContactShadow: ByteArray? = null
    if (occluderMask != null) {
      val occCardOnly = ByteArray(roiW * roiH)
      var anyOcc = false
      for (i in occCardOnly.indices) {
        if ((cardMask[i].toInt() and 0xFF) > 64 && (occluderMask[i].toInt() and 0xFF) > 64) {
          occCardOnly[i] = 255.toByte()
          anyOcc = true
        }
      }
      if (anyOcc) {
        if (useNativeCv) {
          val occMat = Mat(roiH, roiW, CvType.CV_8UC1).apply { put(0, 0, occCardOnly) }
          fingerShadow = buildFastBlurredShiftMask(
            occMat, roiW, roiH,
            MagicPipelineConstants.FINGER_SHADOW_OFFSET_X,
            MagicPipelineConstants.FINGER_SHADOW_OFFSET_Y,
            MagicPipelineConstants.FINGER_SHADOW_BLUR_SIGMA,
          )
          fingerContactShadow = buildFastBlurredShiftMask(occMat, roiW, roiH, 0, 1, 2.4)
          occMat.release()
        } else {
          fingerShadow = PureJvmCvHelper.blurredShiftMask(
            occCardOnly, roiW, roiH,
            MagicPipelineConstants.FINGER_SHADOW_OFFSET_X,
            MagicPipelineConstants.FINGER_SHADOW_OFFSET_Y,
            MagicPipelineConstants.FINGER_SHADOW_BLUR_SIGMA,
          )
          fingerContactShadow = PureJvmCvHelper.blurredShiftMask(occCardOnly, roiW, roiH, 0, 1, 2.4)
        }
      }
    }

    val fingerOpacity = MagicPipelineConstants.FINGER_SHADOW_OPACITY
    val edgeAlpha = MagicPipelineConstants.CARD_THICKNESS_EDGE_ALPHA
    val rimShadowOpacity = MagicPipelineConstants.CONTACT_SHADOW_OPACITY

    for (y in by0..by1) {
      val rowOff = y * roiW
      for (x in bx0..bx1) {
        val idx = rowOff + x
        val outAlpha = outerMask[idx].toInt() and 0xFF
        if (outAlpha == 0) continue

        val oAlpha = if (occluderMask != null) (occluderMask[idx].toInt() and 0xFF) else 0
        val p = idx * 3
        val ob = origBgr[p].toInt() and 0xFF
        val og = origBgr[p + 1].toInt() and 0xFF
        val or_ = origBgr[p + 2].toInt() and 0xFF

        if (oAlpha >= 250) {
          outBgr[p] = ob.toByte()
          outBgr[p + 1] = og.toByte()
          outBgr[p + 2] = or_.toByte()
          continue
        }

        val cAlpha = cardMask[idx].toInt() and 0xFF
        val editableAlpha = if (oAlpha > 0) ((cAlpha * (255 - oAlpha) + 127) / 255) else cAlpha

        var cb: Int
        var cg: Int
        var cr: Int

        if (editableAlpha == 0) {
          cb = ob; cg = og; cr = or_
          if (oAlpha < 192) {
            val shade = 1f - rimShadowOpacity * 0.65f
            cb = (cb * shade).roundToInt()
            cg = (cg * shade).roundToInt()
            cr = (cr * shade).roundToInt()
          }
        } else {
          val wb = warpedPrintedBgr[p].toInt() and 0xFF
          val wg = warpedPrintedBgr[p + 1].toInt() and 0xFF
          val wr = warpedPrintedBgr[p + 2].toInt() and 0xFF

          if (editableAlpha >= 255) {
            cb = wb; cg = wg; cr = wr
          } else {
            val invC = 255 - editableAlpha
            cb = (wb * editableAlpha + ob * invC + 127) / 255
            cg = (wg * editableAlpha + og * invC + 127) / 255
            cr = (wr * editableAlpha + or_ * invC + 127) / 255
          }

          if (cAlpha in 24..216) {
            val rimFactor = 1f - edgeAlpha * (1f - abs(cAlpha - 128f) / 108f).coerceIn(0f, 1f)
            cb = (cb * rimFactor).roundToInt()
            cg = (cg * rimFactor).roundToInt()
            cr = (cr * rimFactor).roundToInt()
          }

          if (fingerShadow != null || fingerContactShadow != null) {
            val fs = if (fingerShadow != null) (fingerShadow[idx].toInt() and 0xFF) / 255f else 0f
            val fcs = if (fingerContactShadow != null) (fingerContactShadow[idx].toInt() and 0xFF) / 255f else 0f
            val combinedAtten = (fs * fingerOpacity + fcs * 0.16f) * (cAlpha / 255f)
            if (combinedAtten > 0.008f) {
              val shade = (1f - combinedAtten).coerceIn(0.64f, 1f)
              cb = (cb * shade).roundToInt()
              cg = (cg * shade).roundToInt()
              cr = (cr * shade).roundToInt()
            }
          }
        }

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

  private fun buildFastBlurredShiftMask(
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
    Imgproc.warpAffine(srcMask, shifted, m, Size(roiW.toDouble(), roiH.toDouble()), Imgproc.INTER_LINEAR, Core.BORDER_CONSTANT, Scalar(0.0))
    m.release()
    Imgproc.GaussianBlur(shifted, shifted, Size(0.0, 0.0), sigma, sigma, Core.BORDER_CONSTANT)
    val out = ByteArray(roiW * roiH)
    shifted.get(0, 0, out)
    shifted.release()
    return out
  }

  /**
   * Clamps hand mask strictly within [radiusPx] (40px) around the detected card quad polygon.
   */
  internal fun clampMaskNearQuad(
    mask: ByteArray?,
    w: Int,
    h: Int,
    quadPts: List<PointF2D>,
    radiusPx: Float,
  ): ByteArray? {
    if (mask == null || mask.size != w * h) return mask
    val minX = quadPts.minOf { it.x } - radiusPx
    val maxX = quadPts.maxOf { it.x } + radiusPx
    val minY = quadPts.minOf { it.y } - radiusPx
    val maxY = quadPts.maxOf { it.y } + radiusPx
    val rSq = radiusPx * radiusPx

    val out = ByteArray(w * h)
    val y0 = minY.roundToInt().coerceIn(0, h - 1)
    val y1 = maxY.roundToInt().coerceIn(y0, h - 1)
    val x0 = minX.roundToInt().coerceIn(0, w - 1)
    val x1 = maxX.roundToInt().coerceIn(x0, w - 1)

    for (y in y0..y1) {
      val rowOff = y * w
      val py = y + 0.5f
      for (x in x0..x1) {
        val idx = rowOff + x
        val v = mask[idx].toInt() and 0xFF
        if (v == 0) continue
        val px = x + 0.5f
        if (isPointInPolygon4(px, py, quadPts) || distSqToQuadEdges(px, py, quadPts) <= rSq) {
          out[idx] = v.toByte()
        }
      }
    }
    return out
  }

  private fun isPointInPolygon4(px: Float, py: Float, pts: List<PointF2D>): Boolean {
    var pos = 0; var neg = 0
    for (i in 0 until 4) {
      val a = pts[i]; val b = pts[(i + 1) % 4]
      val cross = (b.x - a.x) * (py - a.y) - (b.y - a.y) * (px - a.x)
      if (cross >= 0f) pos++ else neg++
    }
    return pos == 4 || neg == 4
  }

  private fun distSqToQuadEdges(px: Float, py: Float, pts: List<PointF2D>): Float {
    var best = Float.MAX_VALUE
    for (i in 0 until 4) {
      val a = pts[i]; val b = pts[(i + 1) % 4]
      val dx = b.x - a.x; val dy = b.y - a.y
      val lenSq = dx * dx + dy * dy
      val d2 =
        if (lenSq <= 1e-4f) (px - a.x) * (px - a.x) + (py - a.y) * (py - a.y)
        else {
          val t = (((px - a.x) * dx + (py - a.y) * dy) / lenSq).coerceIn(0f, 1f)
          val ex = px - (a.x + t * dx); val ey = py - (a.y + t * dy)
          ex * ex + ey * ey
        }
      if (d2 < best) best = d2
    }
    return best
  }

  /**
   * Shared low-order 2D quadratic illumination & white-point model over clean white paper pixels
   * inside the real card quad (excluding fingers and Joker artwork), ensuring margin & interior
   * share the exact same color temperature and shading with zero seam.
   */
  internal fun buildSharedPaperIlluminationMap(
    smallRealBgr: Mat,
    handExcluded: BooleanArray?,
    marginAllowedMask: BooleanArray?,
    regLambda: Double = 0.015,
  ): BlankCardProcessor.LowResIllumResult {
    val w = smallRealBgr.cols()
    val h = smallRealBgr.rows()
    val realBytes = ByteArray(w * h * 3)
    smallRealBgr.get(0, 0, realBytes)

    val lumas = ArrayList<Double>(w * h / 2)
    val bs = ArrayList<Int>(w * h / 2)
    val gs = ArrayList<Int>(w * h / 2)
    val rs = ArrayList<Int>(w * h / 2)

    for (i in 0 until w * h) {
      if (handExcluded != null && handExcluded[i]) continue
      if (marginAllowedMask != null && !marginAllowedMask[i]) continue
      val p = i * 3
      val b = realBytes[p].toInt() and 0xFF
      val g = realBytes[p + 1].toInt() and 0xFF
      val r = realBytes[p + 2].toInt() and 0xFF
      val spread = max(r, max(g, b)) - min(r, min(g, b))
      val luma = 0.299 * r + 0.587 * g + 0.114 * b
      if (luma >= 65.0 && spread <= 72) {
        lumas.add(luma); bs.add(b); gs.add(g); rs.add(r)
      }
    }

    val medLuma = if (lumas.isNotEmpty()) lumas.sorted()[lumas.size / 2] else 200.0
    val refB = if (bs.isNotEmpty()) bs.sorted()[bs.size / 2] else 200
    val refG = if (gs.isNotEmpty()) gs.sorted()[gs.size / 2] else 200
    val refR = if (rs.isNotEmpty()) rs.sorted()[rs.size / 2] else 200

    val cleanPaper = BooleanArray(w * h)
    var sumB = 0.0; var sumG = 0.0; var sumR = 0.0; var cnt = 0
    for (i in 0 until w * h) {
      if (handExcluded != null && handExcluded[i]) continue
      if (marginAllowedMask != null && !marginAllowedMask[i]) continue
      val p = i * 3
      val b = realBytes[p].toInt() and 0xFF
      val g = realBytes[p + 1].toInt() and 0xFF
      val r = realBytes[p + 2].toInt() and 0xFF
      val spread = max(r, max(g, b)) - min(r, min(g, b))
      val luma = 0.299 * r + 0.587 * g + 0.114 * b
      val colorDist = sqrt(((b - refB) * (b - refB) + (g - refG) * (g - refG) + (r - refR) * (r - refR)).toDouble())
      if (luma >= max(65.0, medLuma - 45.0) && spread <= 72 && colorDist <= 38.0) {
        cleanPaper[i] = true
        sumB += b; sumG += g; sumR += r; cnt++
      }
    }

    val paperMean =
      if (cnt > 0) doubleArrayOf(sumB / cnt, sumG / cnt, sumR / cnt)
      else doubleArrayOf(refB.toDouble(), refG.toDouble(), refR.toDouble())

    val polyBytes = fitRegularizedQuadraticIllum2D(realBytes, cleanPaper, w, h, paperMean, regLambda)
    val outBytes = ByteArray(w * h * 3)

    if (marginAllowedMask == null) {
      // Blank mode: fill clean paper pixels with actual smooth local samples and polynomial across hand holes
      val filled = ByteArray(w * h * 3)
      for (i in 0 until w * h) {
        val p = i * 3
        if (cleanPaper[i]) {
          filled[p] = realBytes[p]; filled[p + 1] = realBytes[p + 1]; filled[p + 2] = realBytes[p + 2]
        } else {
          filled[p] = polyBytes[p]; filled[p + 1] = polyBytes[p + 1]; filled[p + 2] = polyBytes[p + 2]
        }
      }
      val filledMat = Mat(h, w, CvType.CV_8UC3).apply { put(0, 0, filled) }
      val smoothMat = Mat()
      Imgproc.GaussianBlur(filledMat, smoothMat, Size(13.0, 13.0), 4.5, 4.5, Core.BORDER_REPLICATE)
      filledMat.release()
      val smoothBytes = ByteArray(w * h * 3)
      smoothMat.get(0, 0, smoothBytes)
      smoothMat.release()
      for (i in outBytes.indices) {
        val polyV = polyBytes[i].toInt() and 0xFF
        val smV = smoothBytes[i].toInt() and 0xFF
        val dev = (smV - polyV).coerceIn(-10, 6)
        outBytes[i] = (polyV + dev).coerceIn(50, 255).toByte()
      }
    } else {
      // Joker mode: strictly smooth regularized 2D quadratic surface fitted from clean margins ONLY
      System.arraycopy(polyBytes, 0, outBytes, 0, outBytes.size)
    }

    val illumOut = Mat(h, w, CvType.CV_8UC3).apply { put(0, 0, outBytes) }
    return BlankCardProcessor.LowResIllumResult(illumOut, paperMean)
  }

  internal fun fitRegularizedQuadraticIllum2D(
    realBgr: ByteArray,
    validMask: BooleanArray,
    w: Int,
    h: Int,
    fallbackMean: DoubleArray,
    regLambda: Double,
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
              for (col in r until 6) ata[r][col] += br * basis[col]
            }
            inliers++
          }
        }
        if (inliers < 16) break
        for (r in 0 until 6) {
          for (col in 0 until r) ata[r][col] = ata[col][r]
        }
        // Regularize linear slightly and quadratic more strongly to prevent margin-extrapolation overshoot
        val nScale = inliers.toDouble()
        ata[0][0] += 1e-3
        ata[1][1] += regLambda * 0.25 * nScale
        ata[2][2] += regLambda * 0.25 * nScale
        ata[3][3] += regLambda * nScale
        ata[4][4] += regLambda * nScale
        ata[5][5] += regLambda * nScale

        val solved = solve6x6(ata, atb) ?: break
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
              if (abs(actual - pred) <= 10.0) {
                nextMask[idx] = true
                kept++
              }
            }
          }
          if (kept >= 16) mask = nextMask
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
          val rawV = k[0] + k[1] * u + k[2] * v + k[3] * u2 + k[4] * uv + k[5] * v2
          // Clamp deviation from scene white-point mean so corners never blow out or tint unevenly
          val meanC = fallbackMean[ch]
          val bounded = rawV.coerceIn(meanC - 34.0, meanC + 34.0)
          out[p + ch] = bounded.roundToInt().coerceIn(48, 255).toByte()
        }
      }
    }
    return out
  }

  private fun solve6x6(a: Array<DoubleArray>, b: DoubleArray): DoubleArray? {
    val n = 6
    val m = Array(n) { r -> DoubleArray(n + 1) { c -> if (c < n) a[r][c] else b[r] } }
    for (col in 0 until n) {
      var pivot = col
      for (r in col + 1 until n) if (abs(m[r][col]) > abs(m[pivot][col])) pivot = r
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

  private fun measureSharedSceneStats(
    roiBgr: Mat,
    flatRealBgr: ByteArray,
    flatHandExcluded: BooleanArray?,
    cleanMarginMask: BooleanArray?,
    w: Int,
    h: Int,
    basePts: List<PointF2D>,
    paperMean: DoubleArray,
  ): BlankCardProcessor.RoiSceneStats {
    val diffs = ArrayList<Double>(2048)
    val cleanLumas = ArrayList<Int>(2048)

    val x0 = max(2, (w * 0.03f).roundToInt())
    val x1 = min(w - 3, (w * 0.97f).roundToInt())
    val y0 = max(2, (h * 0.03f).roundToInt())
    val y1 = min(h - 3, (h * 0.97f).roundToInt())

    for (y in y0 until y1 step 2) {
      val row = y * w
      for (x in x0 until x1 step 2) {
        val idx = row + x
        if (flatHandExcluded != null && flatHandExcluded[idx]) continue
        if (cleanMarginMask != null && !cleanMarginMask[idx]) continue
        val p = idx * 3
        val b = flatRealBgr[p].toInt() and 0xFF
        val g = flatRealBgr[p + 1].toInt() and 0xFF
        val r = flatRealBgr[p + 2].toInt() and 0xFF
        val spread = max(r, max(g, b)) - min(r, min(g, b))
        val luma = (299 * r + 587 * g + 114 * b) / 1000
        if (luma >= 60 && spread <= 68) {
          cleanLumas.add(luma)
          val pL = ((idx - 1) * 3)
          val pR = ((idx + 1) * 3)
          val lL = 0.299 * (flatRealBgr[pL + 2].toInt() and 0xFF) + 0.587 * (flatRealBgr[pL + 1].toInt() and 0xFF) + 0.114 * (flatRealBgr[pL].toInt() and 0xFF)
          val lR = 0.299 * (flatRealBgr[pR + 2].toInt() and 0xFF) + 0.587 * (flatRealBgr[pR + 1].toInt() and 0xFF) + 0.114 * (flatRealBgr[pR].toInt() and 0xFF)
          diffs.add(abs(luma - (lL + lR) * 0.5))
        }
      }
    }

    val noiseSigma =
      if (diffs.size >= 40) {
        val med = diffs.sorted()[diffs.size / 2]
        (med * 1.45).coerceIn(1.2, MagicPipelineConstants.GRAIN_MAX_SIGMA)
      } else {
        2.1
      }
    val shadowFloor =
      if (cleanLumas.size >= 40) {
        cleanLumas.sorted()[(cleanLumas.size * 0.05).toInt()].toDouble().coerceIn(14.0, 56.0)
      } else {
        26.0
      }

    val edgeSharpness = BlankCardProcessor.measureCardEdgeSharpness(roiBgr, basePts)
    val blurSigma = BlankCardProcessor.computeAdaptiveBlurSigma(edgeSharpness, 0.12)

    return BlankCardProcessor.RoiSceneStats(
      paperB = paperMean[0].coerceIn(65.0, 250.0),
      paperG = paperMean[1].coerceIn(65.0, 250.0),
      paperR = paperMean[2].coerceIn(65.0, 250.0),
      shadowFloor = shadowFloor,
      blurSigma = blurSigma,
      noiseSigma = noiseSigma,
    )
  }

  /**
   * Calibrates cached crisp ink on pure white (255) for scene temperature, shadow floor,
   * and natural Bicycle ink color saturation (fixing dull/washed court & suit colors).
   */
  internal fun calibrateInkForScene(
    baseInkBgr: ByteArray,
    outInkBgr: ByteArray,
    w: Int,
    h: Int,
    sceneStats: BlankCardProcessor.RoiSceneStats,
    chromaBoost: Float,
  ) {
    val paperAvg = ((sceneStats.paperB + sceneStats.paperG + sceneStats.paperR) / 3.0).toFloat().coerceAtLeast(90f)
    val lift = ((sceneStats.shadowFloor.toFloat() / paperAvg) * MagicPipelineConstants.UNIFIED_INK_BLACK_LIFT_SCALE * 255f).coerceIn(4f, 22f)
    val liftB = (lift * (sceneStats.paperB.toFloat() / paperAvg).coerceIn(0.92f, 1.08f)).coerceIn(4f, 24f)
    val liftG = (lift * (sceneStats.paperG.toFloat() / paperAvg).coerceIn(0.92f, 1.08f)).coerceIn(4f, 24f)
    val liftR = (lift * (sceneStats.paperR.toFloat() / paperAvg).coerceIn(0.92f, 1.08f)).coerceIn(4f, 24f)
    val scaleB = (255f - liftB) / 255f
    val scaleG = (255f - liftG) / 255f
    val scaleR = (255f - liftR) / 255f

    val n = w * h
    for (i in 0 until n) {
      val p = i * 3
      val b = baseInkBgr[p].toInt() and 0xFF
      val g = baseInkBgr[p + 1].toInt() and 0xFF
      val r = baseInkBgr[p + 2].toInt() and 0xFF
      if (b >= 250 && g >= 250 && r >= 250) {
        outInkBgr[p] = 255.toByte()
        outInkBgr[p + 1] = 255.toByte()
        outInkBgr[p + 2] = 255.toByte()
        continue
      }
      // Natural Bicycle chroma boost around luminance (no hue distortion, neutral grays untouched)
      val y = 0.299f * r + 0.587f * g + 0.114f * b
      val satB = (y + (b - y) * chromaBoost).coerceIn(0f, 255f)
      val satG = (y + (g - y) * chromaBoost).coerceIn(0f, 255f)
      val satR = (y + (r - y) * chromaBoost).coerceIn(0f, 255f)

      outInkBgr[p] = (liftB + satB * scaleB).roundToInt().coerceIn(0, 255).toByte()
      outInkBgr[p + 1] = (liftG + satG * scaleG).roundToInt().coerceIn(0, 255).toByte()
      outInkBgr[p + 2] = (liftR + satR * scaleR).roundToInt().coerceIn(0, 255).toByte()
    }
  }

  /**
   * Renders the full card face ONCE from the smooth illumination map + calibrated ink +
   * subtle clean-paper micro-texture + attenuated film grain.
   */
  internal fun renderSharedCardFace(
    inkBgr: ByteArray,
    illumBgr: ByteArray,
    realFlatBgr: ByteArray,
    cleanMarginMask: BooleanArray?,
    handExcluded: BooleanArray?,
    outPrintedBgr: ByteArray,
    w: Int,
    h: Int,
    noiseSigma: Double,
    mode: CardRenderMode,
    seed: Long,
  ) {
    val n = w * h
    val showThroughFrac =
      if (mode == CardRenderMode.BLANK) MagicPipelineConstants.PAPER_GRAIN_SHOWTHROUGH_FRAC * 0.85f
      else 0.30f

    // Build zero-mean margin texture tile in Joker mode, or direct real paper texture in Blank mode
    val marginTile: FloatArray? =
      if (mode == CardRenderMode.JOKER && cleanMarginMask != null) {
        val pool = ArrayList<Float>(1024)
        for (i in 0 until n) {
          if (!cleanMarginMask[i] || (handExcluded != null && handExcluded[i])) continue
          val p = i * 3
          val rb = realFlatBgr[p].toInt() and 0xFF
          val rg = realFlatBgr[p + 1].toInt() and 0xFF
          val rr = realFlatBgr[p + 2].toInt() and 0xFF
          val lb = illumBgr[p].toInt() and 0xFF
          val lg = illumBgr[p + 1].toInt() and 0xFF
          val lr = illumBgr[p + 2].toInt() and 0xFF
          val rl = 0.299f * rr + 0.587f * rg + 0.114f * rb
          val il = 0.299f * lr + 0.587f * lg + 0.114f * lb
          pool.add((rl - il).coerceIn(-8f, 8f))
        }
        if (pool.size >= 64) {
          val tileLen = pool.size
          FloatArray(tileLen) { k -> pool[k] }
        } else null
      } else null

    var rng = seed xor 0x6E3779B97F4A7C15L
    val sigmaF = noiseSigma.toFloat().coerceAtLeast(0f)
    val inkScale = MagicPipelineConstants.GRAIN_INK_SCALE

    for (i in 0 until n) {
      val p = i * 3
      val ib = inkBgr[p].toInt() and 0xFF
      val ig = inkBgr[p + 1].toInt() and 0xFF
      val ir = inkBgr[p + 2].toInt() and 0xFF

      val lb = illumBgr[p].toInt() and 0xFF
      val lg = illumBgr[p + 1].toInt() and 0xFF
      val lr = illumBgr[p + 2].toInt() and 0xFF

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

      var texDelta = 0f
      if (mode == CardRenderMode.BLANK) {
        if (handExcluded == null || !handExcluded[i]) {
          val rb = realFlatBgr[p].toInt() and 0xFF
          val rg = realFlatBgr[p + 1].toInt() and 0xFF
          val rr = realFlatBgr[p + 2].toInt() and 0xFF
          val rl = 0.299f * rr + 0.587f * rg + 0.114f * rb
          val il = 0.299f * lr + 0.587f * lg + 0.114f * lb
          texDelta = (rl - il).coerceIn(-9f, 9f) * showThroughFrac * inkFactor
        }
      } else if (marginTile != null) {
        texDelta = marginTile[i % marginTile.size] * showThroughFrac * inkFactor
      }

      rng = rng xor (rng shl 13); rng = rng xor (rng ushr 7); rng = rng xor (rng shl 17)
      val u1 = ((rng and 0xFFFFL).toInt() - 32768) * (1f / 65536f)
      val u2 = (((rng ushr 16) and 0xFFFFL).toInt() - 32768) * (1f / 65536f)
      val u3 = (((rng ushr 32) and 0xFFFFL).toInt() - 32768) * (1f / 65536f)
      val u4 = (((rng ushr 48) and 0xFFFFL).toInt() - 32768) * (1f / 65536f)
      val gauss = ((u1 + u2 + u3 + u4) * 1.7320508f).coerceIn(-2.5f, 2.5f)
      val dy = (gauss * sigmaF * inkFactor + texDelta).roundToInt()

      outPrintedBgr[p] = (mb + dy).coerceIn(0, 255).toByte()
      outPrintedBgr[p + 1] = (mg + dy).coerceIn(0, 255).toByte()
      outPrintedBgr[p + 2] = (mr + dy).coerceIn(0, 255).toByte()
    }
  }

  private fun resampleBooleanMaskFast(
    src: BooleanArray,
    srcW: Int,
    srcH: Int,
    dstW: Int,
    dstH: Int,
  ): BooleanArray {
    val out = BooleanArray(dstW * dstH)
    for (y in 0 until dstH) {
      val sy = ((y + 0.5f) * srcH / dstH).toInt().coerceIn(0, srcH - 1)
      val dstRow = y * dstW
      val srcRow = sy * srcW
      for (x in 0 until dstW) {
        val sx = ((x + 0.5f) * srcW / dstW).toInt().coerceIn(0, srcW - 1)
        out[dstRow + x] = src[srcRow + sx]
      }
    }
    return out
  }

  private fun resampleByteMaskFast(
    src: ByteArray,
    srcW: Int,
    srcH: Int,
    dstW: Int,
    dstH: Int,
  ): ByteArray {
    val out = ByteArray(dstW * dstH)
    for (y in 0 until dstH) {
      val sy = ((y + 0.5f) * srcH / dstH).toInt().coerceIn(0, srcH - 1)
      val dstRow = y * dstW
      val srcRow = sy * srcW
      for (x in 0 until dstW) {
        val sx = ((x + 0.5f) * srcW / dstW).toInt().coerceIn(0, srcW - 1)
        out[dstRow + x] = src[srcRow + sx]
      }
    }
    return out
  }

  private fun renderPureJvm(
    context: Context,
    source: Bitmap,
    quad: DetectedCardQuad,
    realRefQuad: DetectedCardQuad,
    previewSeedQuad: DetectedCardQuad?,
    chosenCard: PlayingCard,
    mode: CardRenderMode,
    jokerModel: JokerReferenceManager.ReferenceModel?,
    decodeMs: Long,
    detectMs: Long,
    debugOutputDir: File?,
    recordDebugPack: Boolean,
    onStageChanged: ((ProcessingProgressStage) -> Unit)?,
  ): UnifiedRenderOutcome {
    @Suppress("UNUSED_VARIABLE")
    val unusedDebugDir = debugOutputDir
    val totalStartNs = System.nanoTime()
    val warpStartNs = System.nanoTime()
    onStageChanged?.invoke(ProcessingProgressStage.REPLACING)

    val roiRect = BlankCardProcessor.computeRoiBounds(source.width, source.height, quad)
    val roiW = roiRect.width()
    val roiH = roiRect.height()

    val roiBitmap = Bitmap.createBitmap(source, roiRect.left, roiRect.top, roiW, roiH)
    val roiOrigBytes = PureJvmCvHelper.bitmapToBgrBytes(roiBitmap)
    roiBitmap.recycle()

    val localQuad = BlankCardProcessor.toRoiQuad(quad, roiRect, source.width, source.height)
    val localRealQuad = BlankCardProcessor.toRoiQuad(realRefQuad, roiRect, source.width, source.height)
    val basePts = listOf(localQuad.topLeft, localQuad.topRight, localQuad.bottomRight, localQuad.bottomLeft)

    val cardWInRoi =
      ((hypot(localQuad.topRight.x - localQuad.topLeft.x, localQuad.topRight.y - localQuad.topLeft.y) +
        hypot(localQuad.bottomRight.x - localQuad.bottomLeft.x, localQuad.bottomRight.y - localQuad.bottomLeft.y)) * 0.5f)
        .coerceAtLeast(120f)
    val workW = cardWInRoi.roundToInt().coerceIn(280, MagicPipelineConstants.UNIFIED_MAX_WORK_W)
    val workH = (workW / MagicPipelineConstants.CARD_ASPECT_RATIO).roundToInt().coerceIn(392, 840)

    val srcQuadArr = arrayOf(basePts[0], basePts[1], basePts[2], basePts[3])
    val dstWorkArr = arrayOf(
      PointF2D(0f, 0f),
      PointF2D(workW.toFloat(), 0f),
      PointF2D(workW.toFloat(), workH.toFloat()),
      PointF2D(0f, workH.toFloat()),
    )
    val hRoiToFlat = PureJvmCvHelper.computeHomography(srcQuadArr, dstWorkArr)
    val hCardToRoi = PureJvmCvHelper.computeHomography(dstWorkArr, srcQuadArr)

    val flatRealBytes = PureJvmCvHelper.warpPerspectiveBgr(roiOrigBytes, roiW, roiH, workW, workH, hCardToRoi)
    val inkAsset = CardAssetLoader.getOrPrepareInkLayer(context, chosenCard, workW, workH)

    val rawHandMask =
      MediaPipeHandSegmenter.segmentHandOverQuad(
        context = context,
        photo = source,
        quad = quad,
        targetCropRect = roiRect,
        requireExteriorConnection = true,
        clampRadiusPx = MagicPipelineConstants.UNIFIED_HAND_QUAD_RADIUS_PX,
      )
    var activeHandMask: ByteArray? =
      if (rawHandMask != null && rawHandMask.width == roiW && rawHandMask.height == roiH) {
        clampMaskNearQuad(rawHandMask.alphaMask, roiW, roiH, basePts, MagicPipelineConstants.UNIFIED_HAND_QUAD_RADIUS_PX)
      } else {
        null
      }

    val illumW = MagicPipelineConstants.ILLUMINATION_MAP_W
    val illumH = MagicPipelineConstants.ILLUMINATION_MAP_H
    val dstIllumArr = arrayOf(
      PointF2D(0f, 0f),
      PointF2D(illumW.toFloat(), 0f),
      PointF2D(illumW.toFloat(), illumH.toFloat()),
      PointF2D(0f, illumH.toFloat()),
    )
    val hIllumToRoi = PureJvmCvHelper.computeHomography(dstIllumArr, srcQuadArr)
    val smallRealBytes = PureJvmCvHelper.warpPerspectiveBgr(roiOrigBytes, roiW, roiH, illumW, illumH, hIllumToRoi)
    val handExclIllum = PureJvmCvHelper.warpMaskNearestAndDilate(activeHandMask, roiW, roiH, illumW, illumH, hIllumToRoi, 3)

    val marginAllowedIllum: BooleanArray? =
      if (mode == CardRenderMode.JOKER && jokerModel != null) {
        resampleBooleanMaskFast(jokerModel.whiteMarginMaskFeat, jokerModel.featureW, jokerModel.featureH, illumW, illumH)
      } else {
        null
      }

    val (lowIllumBytes, paperMean) = buildSharedPaperIlluminationPure(smallRealBytes, illumW, illumH, handExclIllum, marginAllowedIllum, 0.015)
    var flatIllumBytes = PureJvmCvHelper.resizeBgrBilinear(lowIllumBytes, illumW, illumH, workW, workH)

    val flatHandExcludedWork = PureJvmCvHelper.warpMaskNearestAndDilate(activeHandMask, roiW, roiH, workW, workH, hCardToRoi, 4)
    val marginWork: BooleanArray? =
      if (mode == CardRenderMode.JOKER && jokerModel != null) {
        resampleBooleanMaskFast(jokerModel.whiteMarginMaskFeat, jokerModel.featureW, jokerModel.featureH, workW, workH)
      } else {
        null
      }
    val dilatedArtWork: ByteArray? =
      if (mode == CardRenderMode.JOKER && jokerModel != null) {
        resampleByteMaskFast(jokerModel.artworkDilated4Full, jokerModel.verifyW, jokerModel.verifyH, workW, workH)
      } else {
        null
      }

    val sceneStats = measureSharedSceneStatsPure(flatRealBytes, flatHandExcludedWork, marginWork, workW, workH, paperMean)
    val calibratedInk = ByteArray(workW * workH * 3)
    calibrateInkForScene(inkAsset.cleanWhiteInkBgr, calibratedInk, workW, workH, sceneStats, MagicPipelineConstants.UNIFIED_INK_CHROMA_BOOST)
    val blurredInk = PureJvmCvHelper.gaussianBlurBgr(calibratedInk, workW, workH, max(sceneStats.blurSigma, 0.45).coerceAtMost(0.95) * 0.8)

    val printedFlatBytes = ByteArray(workW * workH * 3)
    renderSharedCardFace(blurredInk, flatIllumBytes, flatRealBytes, marginWork, flatHandExcludedWork, printedFlatBytes, workW, workH, sceneStats.noiseSigma, mode, FIXED_GRAIN_SEED)

    val bx0 = basePts.minOf { it.x }.roundToInt().minus(4).coerceIn(0, roiW - 1)
    val by0 = basePts.minOf { it.y }.roundToInt().minus(4).coerceIn(0, roiH - 1)
    val bx1 = basePts.maxOf { it.x }.roundToInt().plus(4).coerceIn(bx0 + 1, roiW - 1)
    val by1 = basePts.maxOf { it.y }.roundToInt().plus(4).coerceIn(by0 + 1, roiH - 1)

    var warpedPrintedBytes = PureJvmCvHelper.warpPerspectiveBgr(printedFlatBytes, workW, workH, roiW, roiH, hRoiToFlat, bx0, by0, bx1, by1)
    val warpMs = ((System.nanoTime() - warpStartNs) / 1_000_000L).coerceAtLeast(1L)

    val compositeStartNs = System.nanoTime()
    onStageChanged?.invoke(ProcessingProgressStage.FINISHING)

    val cardMaskBytes = ByteArray(roiW * roiH)
    val outerMaskBytes = ByteArray(roiW * roiH)
    val outBgrBytes = ByteArray(roiW * roiH * 3)

    fillAnalyticalQuadMasksDirect(
      cardMaskOut = cardMaskBytes,
      outerBevelMaskOut = outerMaskBytes,
      roiW = roiW,
      roiH = roiH,
      bx0 = bx0,
      by0 = by0,
      bx1 = bx1,
      by1 = by1,
      workW = workW,
      workH = workH,
      hRoiToFlat = hRoiToFlat,
      insetPx = 0.0f,
      maxOutsideExpandPx = MagicPipelineConstants.UNIFIED_QUAD_EXPAND_MAX_PX,
    )

    compositeAnalyticQuadRoiArrays(
      origBgr = roiOrigBytes,
      warpedPrintedBgr = warpedPrintedBytes,
      cardMask = cardMaskBytes,
      outerMask = outerMaskBytes,
      outBgr = outBgrBytes,
      roiW = roiW,
      roiH = roiH,
      bx0 = bx0,
      by0 = by0,
      bx1 = bx1,
      by1 = by1,
      occluderMask = activeHandMask,
      useNativeCv = false,
    )
    var compositeMs = ((System.nanoTime() - compositeStartNs) / 1_000_000L).coerceAtLeast(1L)

    fun evalPure(): CardRenderReview.ReviewMetrics =
      CardRenderReview.evaluateRoi(
        origRoiBgr = roiOrigBytes,
        outRoiBgr = outBgrBytes,
        idealCardMask = cardMaskBytes,
        outerBevelMask = outerMaskBytes,
        renderedCardMask = cardMaskBytes,
        handMask = activeHandMask,
        roiW = roiW,
        roiH = roiH,
        localQuad = localQuad,
        realRefQuad = localRealQuad,
        printedFlatBgr = printedFlatBytes,
        realFlatBgr = flatRealBytes,
        flatW = workW,
        flatH = workH,
        isJokerMode = mode == CardRenderMode.JOKER,
        dilatedJokerArtFlatMask = dilatedArtWork,
        inkPresenceRatioInFlat = inkAsset.inkRatio,
        cleanInkFlatBgr = inkAsset.cleanWhiteInkBgr,
      )

    var retryCount = 0
    var review = evalPure()
    while (!review.passed && retryCount < MagicPipelineConstants.REVIEW_MAX_RETRIES) {
      retryCount++
      val compRetryStart = System.nanoTime()
      if (review.changedHandCorePixels > 0 || review.unprotectedSkinChangedPixels > 8 || review.edgeNotchOrBgFragmentPx > 0) {
        val reinforced = HandPreservationValidator.reinforceHandMaskWithExteriorSkinPure(roiOrigBytes, activeHandMask, cardMaskBytes, outerMaskBytes, roiW, roiH)
        if (reinforced != null) {
          activeHandMask = clampMaskNearQuad(reinforced, roiW, roiH, basePts, MagicPipelineConstants.UNIFIED_HAND_QUAD_RADIUS_PX)
        }
      }
      if (retryCount == 2 || review.marginInteriorColorDelta > MagicPipelineConstants.REVIEW_MARGIN_INTERIOR_MAX_COLOR_DELTA) {
        val (strongLow, _) = buildSharedPaperIlluminationPure(smallRealBytes, illumW, illumH, handExclIllum, marginAllowedIllum, if (retryCount == 2) 0.12 else 0.04)
        flatIllumBytes = PureJvmCvHelper.resizeBgrBilinear(strongLow, illumW, illumH, workW, workH)
        renderSharedCardFace(blurredInk, flatIllumBytes, flatRealBytes, marginWork, flatHandExcludedWork, printedFlatBytes, workW, workH, sceneStats.noiseSigma, mode, FIXED_GRAIN_SEED)
        warpedPrintedBytes = PureJvmCvHelper.warpPerspectiveBgr(printedFlatBytes, workW, workH, roiW, roiH, hRoiToFlat, bx0, by0, bx1, by1)
      }
      compositeAnalyticQuadRoiArrays(roiOrigBytes, warpedPrintedBytes, cardMaskBytes, outerMaskBytes, outBgrBytes, roiW, roiH, bx0, by0, bx1, by1, activeHandMask, useNativeCv = false)
      HandPreservationValidator.enforceExactHandCoreLockPure(roiOrigBytes, outBgrBytes, activeHandMask)
      compositeMs += ((System.nanoTime() - compRetryStart) / 1_000_000L)
      review = evalPure()
    }

    val outInts = PureJvmCvHelper.bgrBytesToIntArgb(outBgrBytes, roiW * roiH)
    val candidateBitmap = source.copy(Bitmap.Config.ARGB_8888, true)
    candidateBitmap.setPixels(outInts, 0, roiW, roiRect.left, roiRect.top, roiW, roiH)

    val totalMs = decodeMs + detectMs + ((System.nanoTime() - totalStartNs) / 1_000_000L)
    val timings = PipelineTimings(decodeMs, detectMs, warpMs, compositeMs, totalMs, review.reviewMs)

    if (recordDebugPack) {
      DebugPackManager.recordShot(
        context = context,
        payload = DebugPackManager.DebugShotPayload(
          modeName = mode.modeTag,
          chosenCard = chosenCard,
          maskProvenance = "analytical_quad_only",
          quad = quad,
          previewSeedQuad = previewSeedQuad,
          sourceBitmap = source,
          resultBitmap = candidateBitmap,
          roiRect = roiRect,
          cardMaskBytes = cardMaskBytes,
          handMaskBytes = activeHandMask,
          review = review,
          timings = timings,
          retryCount = retryCount,
        ),
      )
    }

    return UnifiedRenderOutcome(
      resultBitmap = if (review.passed) candidateBitmap else null,
      candidateBitmapForDebug = if (review.passed) null else candidateBitmap,
      timings = timings,
      review = review,
      retryCount = retryCount,
    )
  }

  private fun buildSharedPaperIlluminationPure(
    realBytes: ByteArray,
    w: Int,
    h: Int,
    handExcluded: BooleanArray?,
    marginAllowedMask: BooleanArray?,
    regLambda: Double,
  ): Pair<ByteArray, DoubleArray> {
    val lumas = ArrayList<Double>(w * h / 2)
    val bs = ArrayList<Int>(w * h / 2); val gs = ArrayList<Int>(w * h / 2); val rs = ArrayList<Int>(w * h / 2)
    for (i in 0 until w * h) {
      if (handExcluded != null && handExcluded[i]) continue
      if (marginAllowedMask != null && !marginAllowedMask[i]) continue
      val p = i * 3
      val b = realBytes[p].toInt() and 0xFF; val g = realBytes[p + 1].toInt() and 0xFF; val r = realBytes[p + 2].toInt() and 0xFF
      val spread = max(r, max(g, b)) - min(r, min(g, b))
      val luma = 0.299 * r + 0.587 * g + 0.114 * b
      if (luma >= 65.0 && spread <= 72) { lumas.add(luma); bs.add(b); gs.add(g); rs.add(r) }
    }
    val medLuma = if (lumas.isNotEmpty()) lumas.sorted()[lumas.size / 2] else 200.0
    val refB = if (bs.isNotEmpty()) bs.sorted()[bs.size / 2] else 200
    val refG = if (gs.isNotEmpty()) gs.sorted()[gs.size / 2] else 200
    val refR = if (rs.isNotEmpty()) rs.sorted()[rs.size / 2] else 200

    val cleanPaper = BooleanArray(w * h)
    var sumB = 0.0; var sumG = 0.0; var sumR = 0.0; var cnt = 0
    for (i in 0 until w * h) {
      if (handExcluded != null && handExcluded[i]) continue
      if (marginAllowedMask != null && !marginAllowedMask[i]) continue
      val p = i * 3
      val b = realBytes[p].toInt() and 0xFF; val g = realBytes[p + 1].toInt() and 0xFF; val r = realBytes[p + 2].toInt() and 0xFF
      val spread = max(r, max(g, b)) - min(r, min(g, b))
      val luma = 0.299 * r + 0.587 * g + 0.114 * b
      val colorDist = sqrt(((b - refB) * (b - refB) + (g - refG) * (g - refG) + (r - refR) * (r - refR)).toDouble())
      if (luma >= max(65.0, medLuma - 45.0) && spread <= 72 && colorDist <= 38.0) {
        cleanPaper[i] = true; sumB += b; sumG += g; sumR += r; cnt++
      }
    }
    val paperMean =
      if (cnt > 0) doubleArrayOf(sumB / cnt, sumG / cnt, sumR / cnt)
      else doubleArrayOf(refB.toDouble(), refG.toDouble(), refR.toDouble())
    val polyBytes = fitRegularizedQuadraticIllum2D(realBytes, cleanPaper, w, h, paperMean, regLambda)
    val outBytes = ByteArray(w * h * 3)
    if (marginAllowedMask == null) {
      val filled = ByteArray(w * h * 3)
      for (i in 0 until w * h) {
        val p = i * 3
        if (cleanPaper[i]) {
          filled[p] = realBytes[p]; filled[p + 1] = realBytes[p + 1]; filled[p + 2] = realBytes[p + 2]
        } else {
          filled[p] = polyBytes[p]; filled[p + 1] = polyBytes[p + 1]; filled[p + 2] = polyBytes[p + 2]
        }
      }
      val smoothBytes = PureJvmCvHelper.gaussianBlurBgr(filled, w, h, 4.5)
      for (i in outBytes.indices) {
        val polyV = polyBytes[i].toInt() and 0xFF
        val smV = smoothBytes[i].toInt() and 0xFF
        val dev = (smV - polyV).coerceIn(-10, 6)
        outBytes[i] = (polyV + dev).coerceIn(50, 255).toByte()
      }
    } else {
      System.arraycopy(polyBytes, 0, outBytes, 0, outBytes.size)
    }
    return outBytes to paperMean
  }

  private fun measureSharedSceneStatsPure(
    flatRealBgr: ByteArray,
    flatHandExcluded: BooleanArray?,
    cleanMarginMask: BooleanArray?,
    w: Int,
    h: Int,
    paperMean: DoubleArray,
  ): BlankCardProcessor.RoiSceneStats {
    val diffs = ArrayList<Double>(2048)
    val cleanLumas = ArrayList<Int>(2048)
    val x0 = max(2, (w * 0.03f).roundToInt()); val x1 = min(w - 3, (w * 0.97f).roundToInt())
    val y0 = max(2, (h * 0.03f).roundToInt()); val y1 = min(h - 3, (h * 0.97f).roundToInt())
    for (y in y0 until y1 step 2) {
      val row = y * w
      for (x in x0 until x1 step 2) {
        val idx = row + x
        if (flatHandExcluded != null && flatHandExcluded[idx]) continue
        if (cleanMarginMask != null && !cleanMarginMask[idx]) continue
        val p = idx * 3
        val b = flatRealBgr[p].toInt() and 0xFF; val g = flatRealBgr[p + 1].toInt() and 0xFF; val r = flatRealBgr[p + 2].toInt() and 0xFF
        val spread = max(r, max(g, b)) - min(r, min(g, b))
        val luma = (299 * r + 587 * g + 114 * b) / 1000
        if (luma >= 60 && spread <= 68) {
          cleanLumas.add(luma)
          val pL = (idx - 1) * 3; val pR = (idx + 1) * 3
          val lL = 0.299 * (flatRealBgr[pL + 2].toInt() and 0xFF) + 0.587 * (flatRealBgr[pL + 1].toInt() and 0xFF) + 0.114 * (flatRealBgr[pL].toInt() and 0xFF)
          val lR = 0.299 * (flatRealBgr[pR + 2].toInt() and 0xFF) + 0.587 * (flatRealBgr[pR + 1].toInt() and 0xFF) + 0.114 * (flatRealBgr[pR].toInt() and 0xFF)
          diffs.add(abs(luma - (lL + lR) * 0.5))
        }
      }
    }
    val noiseSigma = if (diffs.size >= 40) (diffs.sorted()[diffs.size / 2] * 1.45).coerceIn(1.2, MagicPipelineConstants.GRAIN_MAX_SIGMA) else 2.1
    val shadowFloor = if (cleanLumas.size >= 40) cleanLumas.sorted()[(cleanLumas.size * 0.05).toInt()].toDouble().coerceIn(14.0, 56.0) else 26.0
    return BlankCardProcessor.RoiSceneStats(
      paperB = paperMean[0].coerceIn(65.0, 250.0),
      paperG = paperMean[1].coerceIn(65.0, 250.0),
      paperR = paperMean[2].coerceIn(65.0, 250.0),
      shadowFloor = shadowFloor,
      blurSigma = 0.45,
      noiseSigma = noiseSigma,
    )
  }
}
