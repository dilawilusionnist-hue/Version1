package com.example.magic

import com.example.model.DetectedCardQuad
import com.example.model.PointF2D

import com.example.model.PipelineTimings

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect as AndroidRect
import android.util.Log
import com.example.model.PlayingCard
import com.example.model.ProcessingProgressStage
import java.io.File
import java.util.concurrent.CompletableFuture
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc

/**
 * Joker Mode replacement processor (**COVER, NOT MULTIPLY**).
 *
 * Unlike [BlankCardProcessor] (which preserves the underlying blank card luminance), a printed
 * Joker card underneath has dark ink, red/yellow/blue illustration, and corner glyphs that MUST
 * NEVER show through. This processor:
 * 1) Estimates the scene paper illumination **strictly from clean white margins** outside both
 *    the dilated Joker artwork template mask and segmented hand mask `M`, fitting a smooth 2D
 *    surface across the whole face.
 * 2) Extracts real linen texture & grain strictly from clean white margin patches and synthesizes
 *    a full-face textured paper surface (`whitePaper = illuminationMap + marginLinenWeave`).
 * 3) Renders the opaque replacement face (`whitePaper * chosenCardInk / 255`) with zero blending of
 *    underlying Joker pixels, warps once via homography, composites via the 4x analytical rounded
 *    card mask (1-2 px inset) keeping card bevel/background untouched and fingers strictly in front.
 * 4) Verifies zero Joker artwork show-through inside a 4 px-dilated template mask (outside `M`),
 *    auto-retrying with expanded margin cover if any edge/alignment residual is detected.
 */
object JokerCardProcessor {

  private const val TAG = "JokerCardProcessor"
  private const val FIXED_GRAIN_SEED = 0x4A4F4B455247524EL
  private val threadPool = ThreadLocal.withInitial { BlankCardProcessor.RoiWorkBuffers() }

  data class VerifiedJokerTarget(
    val quad: DetectedCardQuad,
    val homographyRefToImg: DoubleArray,
    val inlierCount: Int,
    val refinedEdgesCount: Int,
    val detectMs: Long,
  )

  data class LocateOutcome(
    val target: VerifiedJokerTarget? = null,
    val failureReason: String? = null,
    val failureTip: String? = null,
  )

  data class JokerPrintedOutput(
    val resultBitmap: Bitmap,
    val timings: PipelineTimings,
    val leakRatioAfterCover: Double = 0.0,
    val retriedForLeak: Boolean = false,
    val handPreserved: Boolean = true,
  )

  fun locateAndVerify(
    context: Context,
    source: Bitmap,
    previewQuad: DetectedCardQuad? = null,
  ): LocateOutcome {
    val t0Ns = System.nanoTime()
    if (source.width < 64 || source.height < 64) {
      return LocateOutcome(null, "Image is too small.", "Move closer to the Joker card.")
    }
    if (!OpenCvInitializer.ensureLoaded()) {
      return LocateOutcome(null, "Computer vision engine unavailable.", "Restart app and try again.")
    }
    val model = JokerReferenceManager.ensureReady(context)
      ?: return LocateOutcome(null, "Joker reference unavailable.", "Register the Joker card in Settings.")

    val match = JokerReferenceDetector.detectJokerInBitmap(
      source = source,
      model = model,
      maxDetectDim = MagicPipelineConstants.JOKER_CAPTURE_MAX_DIM,
      refineEdges = true,
    )
    val detectMs = ((System.nanoTime() - t0Ns) / 1_000_000L).coerceAtLeast(1L)

    if (match != null && match.isPlausibleQuad) {
      return LocateOutcome(
        target = VerifiedJokerTarget(
          quad = match.quad,
          homographyRefToImg = match.homographyRefToImg,
          inlierCount = match.inlierCount,
          refinedEdgesCount = match.refinedEdgesCount,
          detectMs = detectMs,
        ),
      )
    }

    // If capture missed slightly right after preview locked, retry full-res inside expanded preview ROI
    if (previewQuad != null && previewQuad.isValidConvexQuad()) {
      val roiBounds = BlankCardProcessor.computeRoiBounds(source.width, source.height, previewQuad)
      val roiBmp = Bitmap.createBitmap(source, roiBounds.left, roiBounds.top, roiBounds.width(), roiBounds.height())
      val roiMatch = try {
        JokerReferenceDetector.detectJokerInBitmap(
          source = roiBmp,
          model = model,
          maxDetectDim = MagicPipelineConstants.JOKER_CAPTURE_MAX_DIM,
          refineEdges = true,
        )
      } finally {
        roiBmp.recycle()
      }
      if (roiMatch != null && roiMatch.inlierCount >= 18) {
        val globalQ = BlankCardProcessor.toGlobalNormalizedQuad(
          roiQ = DetectedCardQuad(
            topLeft = PointF2D(roiMatch.quad.topLeft.x * roiBounds.width(), roiMatch.quad.topLeft.y * roiBounds.height()),
            topRight = PointF2D(roiMatch.quad.topRight.x * roiBounds.width(), roiMatch.quad.topRight.y * roiBounds.height()),
            bottomRight = PointF2D(roiMatch.quad.bottomRight.x * roiBounds.width(), roiMatch.quad.bottomRight.y * roiBounds.height()),
            bottomLeft = PointF2D(roiMatch.quad.bottomLeft.x * roiBounds.width(), roiMatch.quad.bottomLeft.y * roiBounds.height()),
          ),
          roi = roiBounds,
          imgW = source.width,
          imgH = source.height,
        )
        return LocateOutcome(
          target = VerifiedJokerTarget(
            quad = globalQ,
            homographyRefToImg = DoubleArray(9),
            inlierCount = roiMatch.inlierCount,
            refinedEdgesCount = roiMatch.refinedEdgesCount,
            detectMs = ((System.nanoTime() - t0Ns) / 1_000_000L).coerceAtLeast(1L),
          ),
        )
      }
    }

    val reason =
      when {
        match == null -> "Joker card not matched in frame."
        match.inlierCount < MagicPipelineConstants.JOKER_MIN_INLIERS ->
          "Matched only ${match.inlierCount}/${MagicPipelineConstants.JOKER_MIN_INLIERS} Joker features."
        match.tiltDeg > MagicPipelineConstants.JOKER_MAX_TILT_DEGREES ->
          "Joker tilt (${match.tiltDeg.roundToInt()}°) is too steep."
        else -> "Joker geometry unclear in photo."
      }
    val tip = "Keep the Joker card mostly visible (at least 80%) in good light."
    return LocateOutcome(null, reason, tip)
  }

  fun renderPrintedCard(
    context: Context,
    source: Bitmap,
    target: VerifiedJokerTarget,
    chosenCard: PlayingCard,
    decodeMs: Long = 0L,
    detectMs: Long = target.detectMs,
    debugOutputDir: File? = null,
    onStageChanged: ((ProcessingProgressStage) -> Unit)? = null,
  ): JokerPrintedOutput {
    val totalStartNs = System.nanoTime()
    val warpStartNs = System.nanoTime()
    if (!OpenCvInitializer.ensureLoaded()) {
      return JokerPrintedOutput(
        source.copy(Bitmap.Config.ARGB_8888, true),
        PipelineTimings(decodeMs, detectMs, 0L, 0L, decodeMs + detectMs),
      )
    }

    val model = JokerReferenceManager.ensureReady(context)
      ?: return JokerPrintedOutput(
        source.copy(Bitmap.Config.ARGB_8888, true),
        PipelineTimings(decodeMs, detectMs, 0L, 0L, decodeMs + detectMs),
      )

    onStageChanged?.invoke(ProcessingProgressStage.REPLACING)

    val roiRect = BlankCardProcessor.computeRoiBounds(source.width, source.height, target.quad)
    val roiW = roiRect.width()
    val roiH = roiRect.height()

    val handFuture =
      CompletableFuture.supplyAsync(
        {
          MediaPipeHandSegmenter.segmentHandOverQuad(
            context = context,
            photo = source,
            quad = target.quad,
            targetCropRect = roiRect,
            requireExteriorConnection = true,
          )
        },
        Dispatchers.Default.asExecutor(),
      )

    val pool = threadPool.get()!!
    val roiBitmap = Bitmap.createBitmap(source, roiRect.left, roiRect.top, roiW, roiH)
    Utils.bitmapToMat(roiBitmap, pool.roiRgba)
    roiBitmap.recycle()
    Imgproc.cvtColor(pool.roiRgba, pool.roiBgr, Imgproc.COLOR_RGBA2BGR)

    val localQuad = BlankCardProcessor.toRoiQuad(target.quad, roiRect, source.width, source.height)
    val basePts = listOf(localQuad.topLeft, localQuad.topRight, localQuad.bottomRight, localQuad.bottomLeft)
    val cardWInRoi =
      ((hypot(localQuad.topRight.x - localQuad.topLeft.x, localQuad.topRight.y - localQuad.topLeft.y) +
        hypot(localQuad.bottomRight.x - localQuad.bottomLeft.x, localQuad.bottomRight.y - localQuad.bottomLeft.y)) * 0.5f)
        .coerceAtLeast(120f)
    val cardHInRoi =
      ((hypot(localQuad.bottomLeft.x - localQuad.topLeft.x, localQuad.bottomLeft.y - localQuad.topLeft.y) +
        hypot(localQuad.bottomRight.x - localQuad.topRight.x, localQuad.bottomRight.y - localQuad.topRight.y)) * 0.5f)
        .coerceAtLeast(168f)

    val workW = cardWInRoi.roundToInt().coerceIn(320, BlankCardProcessor.FLAT_W)
    val workH = cardHInRoi.roundToInt().coerceIn(448, BlankCardProcessor.FLAT_H)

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

    // Warp real Joker ROI into flat 5:7 working space strictly for margin sampling & verification
    Imgproc.warpPerspective(
      pool.roiBgr,
      pool.flatBlankBgr,
      hRoiToFlat,
      Size(workW.toDouble(), workH.toDouble()),
      Imgproc.INTER_AREA,
      Core.BORDER_REPLICATE,
    )

    val handMask =
      runCatching { handFuture.get() }
        .onFailure { Log.w(TAG, "Joker hand segmentation skipped safely: ${it.message}") }
        .getOrNull()
    val unifiedHandMask =
      if (handMask != null && handMask.width == roiW && handMask.height == roiH) handMask.alphaMask else null

    // Resample white-margin mask & hand mask cleanly into ILLUMINATION_MAP_W x ILLUMINATION_MAP_H (64x90)
    val illumW = MagicPipelineConstants.ILLUMINATION_MAP_W
    val illumH = MagicPipelineConstants.ILLUMINATION_MAP_H
    val illumQuad = BlankCardProcessor.insetQuadFraction(localQuad, 0.015f)
    val smallReal = BlankCardProcessor.warpRoiToFlat(pool.roiBgr, illumQuad, illumW, illumH)
    val handExcludedIllum = BlankCardProcessor.buildDilatedHandExclusionForIllum(unifiedHandMask, roiW, roiH, illumQuad, illumW, illumH)
    val marginAllowedIllum = resampleBooleanMask(model.whiteMarginMaskFeat, model.featureW, model.featureH, illumW, illumH)

    // Combine exclusions: exclude BOTH hand mask M AND Joker printed artwork mask (keep only clean white margins!)
    val excludedIllum = BooleanArray(illumW * illumH) { idx ->
      !marginAllowedIllum[idx] || (handExcludedIllum != null && handExcludedIllum[idx])
    }
    val illumResult = buildMarginOnlyIlluminationMap(smallReal, excludedIllum)
    smallReal.release()

    Imgproc.resize(
      illumResult.illumMap,
      pool.flatIllumBgr,
      Size(workW.toDouble(), workH.toDouble()),
      0.0,
      0.0,
      Imgproc.INTER_CUBIC,
    )

    // Measure blur & noise strictly from clean white margins (away from Joker engraving & fingers!)
    val flatHandExcludedWork = BlankCardProcessor.buildFlatHandExclusionMask(unifiedHandMask, roiW, roiH, workW, workH, hRoiToFlat, workW, workH)
    val marginWork = resampleBooleanMask(model.whiteMarginMaskFeat, model.featureW, model.featureH, workW, workH)
    val cleanMarginWork = BooleanArray(workW * workH) { idx ->
      marginWork[idx] && (flatHandExcludedWork == null || !flatHandExcludedWork[idx])
    }

    val flatJokerBytes = ByteArray(workW * workH * 3)
    pool.flatBlankBgr.get(0, 0, flatJokerBytes)

    val sceneStats = measureMarginSceneStats(
      roiBgr = pool.roiBgr,
      flatRealBgr = flatJokerBytes,
      cleanMarginMask = cleanMarginWork,
      workW = workW,
      workH = workH,
      basePts = basePts,
      paperMean = illumResult.paperBgr,
    )

    // Extract zero-mean linen texture strictly from real clean white margin pixels and synthesize across card face
    val flatIllumBytes = ByteArray(workW * workH * 3)
    pool.flatIllumBgr.get(0, 0, flatIllumBytes)
    pool.flatIllumBytes = pool.ensureExactByteBuf(pool.flatIllumBytes, flatIllumBytes.size)
    System.arraycopy(flatIllumBytes, 0, pool.flatIllumBytes, 0, flatIllumBytes.size)

    val synthesizedPaperBytes = synthesizeCoverPaperWithMarginLinen(
      flatRealBgr = flatJokerBytes,
      flatIllumBgr = flatIllumBytes,
      cleanMarginMask = cleanMarginWork,
      w = workW,
      h = workH,
    )

    // Prepare chosen replacement card ink layer on pure white (255)
    val cardBmp = CardAssetLoader.getCachedCardBitmap(context, chosenCard)
    BlankCardProcessor.prepareCroppedInkLayerOnWhite(
      rawCard = cardBmp,
      assetKey = chosenCard.assetFileName,
      sceneStats = sceneStats,
      targetW = workW,
      targetH = workH,
      pool = pool,
    )

    val effectiveBlurSigma = max(sceneStats.blurSigma, MagicPipelineConstants.INK_EDGE_SOFTNESS_SIGMA)
    if (effectiveBlurSigma >= 0.20) {
      Imgproc.GaussianBlur(pool.workInkBgr, pool.workInkBgr, Size(0.0, 0.0), effectiveBlurSigma)
    }

    val flatCount3 = workW * workH * 3
    pool.flatInkBytes = pool.ensureExactByteBuf(pool.flatInkBytes, flatCount3)
    pool.printedFlatBytes = pool.ensureExactByteBuf(pool.printedFlatBytes, flatCount3)
    pool.workInkBgr.get(0, 0, pool.flatInkBytes)

    // COVER, NOT MULTIPLY: opaque replacement = synthesizedWhitePaper * chosenCardInk / 255 + attenuatedGrain
    renderCoverReplacementPure(
      inkLayerBgr = pool.flatInkBytes,
      coverPaperBgr = synthesizedPaperBytes,
      outPrintedBgr = pool.printedFlatBytes,
      width = workW,
      height = workH,
      noiseSigma = sceneStats.noiseSigma,
      seed = FIXED_GRAIN_SEED,
    )
    pool.printedFlatBgr.create(workH, workW, CvType.CV_8UC3)
    pool.printedFlatBgr.put(0, 0, pool.printedFlatBytes)

    // Warp opaque replacement face ONCE back into ROI
    Imgproc.warpPerspective(
      pool.printedFlatBgr,
      pool.warpedPrintedRoi,
      hCardToRoi,
      Size(roiW.toDouble(), roiH.toDouble()),
      Imgproc.INTER_CUBIC,
      Core.BORDER_REPLICATE,
    )

    val bx0 = basePts.minOf { it.x }.roundToInt().minus(8).coerceIn(0, roiW - 1)
    val by0 = basePts.minOf { it.y }.roundToInt().minus(8).coerceIn(0, roiH - 1)
    val bx1 = basePts.maxOf { it.x }.roundToInt().plus(8).coerceIn(bx0 + 1, roiW)
    val by1 = basePts.maxOf { it.y }.roundToInt().plus(8).coerceIn(by0 + 1, roiH)
    val bboxW = bx1 - bx0
    val bboxH = by1 - by0

    var activeHandMask = unifiedHandMask
    var maskInsetPx = MagicPipelineConstants.FINAL_MASK_INSET_PX
    buildMasksAndComposite(
      pool = pool,
      roiW = roiW,
      roiH = roiH,
      bx0 = bx0,
      by0 = by0,
      bboxW = bboxW,
      bboxH = bboxH,
      workW = workW,
      workH = workH,
      hCardToRoi = hCardToRoi,
      basePts = basePts,
      unifiedHandMask = activeHandMask,
      sceneStats = sceneStats,
      insetPx = maskInsetPx,
    )

    val warpMs = ((System.nanoTime() - warpStartNs) / 1_000_000L).coerceAtLeast(1L)
    val compositeStartNs = System.nanoTime()
    onStageChanged?.invoke(ProcessingProgressStage.FINISHING)

    // Leak verification against 4px-dilated Joker artwork mask outside hand mask M
    var leakRatio = measureArtworkLeakRatio(
      outBgrBytes = pool.outBgrBytes,
      roiW = roiW,
      roiH = roiH,
      hRoiToFlat = hRoiToFlat,
      workW = workW,
      workH = workH,
      printedFlatBytes = pool.printedFlatBytes,
      unifiedHandMask = activeHandMask,
      model = model,
    )

    var retried = false
    if (leakRatio > 0.012) {
      // Auto-retry cleanly by expanding geometric cover slightly toward outer edge (0.15 px inset)
      retried = true
      maskInsetPx = 0.15f
      buildMasksAndComposite(
        pool = pool,
        roiW = roiW,
        roiH = roiH,
        bx0 = bx0,
        by0 = by0,
        bboxW = bboxW,
        bboxH = bboxH,
        workW = workW,
        workH = workH,
        hCardToRoi = hCardToRoi,
        basePts = basePts,
        unifiedHandMask = activeHandMask,
        sceneStats = sceneStats,
        insetPx = maskInsetPx,
      )
      leakRatio = measureArtworkLeakRatio(
        outBgrBytes = pool.outBgrBytes,
        roiW = roiW,
        roiH = roiH,
        hRoiToFlat = hRoiToFlat,
        workW = workW,
        workH = workH,
        printedFlatBytes = pool.printedFlatBytes,
        unifiedHandMask = activeHandMask,
        model = model,
      )
    }

    // Validate exact hand & finger preservation against original ROI; reject & retry if changed
    var handValidation =
      HandPreservationValidator.validateHandPreservationPure(
        origRoiBgr = pool.roiOrigBytes,
        outRoiBgr = pool.outBgrBytes,
        handMask = activeHandMask,
        cardMask = pool.cardMaskBytes,
        outerMask = pool.outerMaskBytes,
        roiW = roiW,
        roiH = roiH,
      )
    if (!handValidation.passed) {
      Log.w(TAG, "Joker hand check failed (${handValidation.failureReason}); rejecting & retrying with reinforced hand separation")
      val reinforced =
        HandPreservationValidator.reinforceHandMaskWithExteriorSkinPure(
          origRoiBgr = pool.roiOrigBytes,
          existingHandMask = activeHandMask,
          cardMask = pool.cardMaskBytes,
          outerMask = pool.outerMaskBytes,
          roiW = roiW,
          roiH = roiH,
        )
      if (reinforced != null) {
        activeHandMask = reinforced
        buildMasksAndComposite(
          pool = pool,
          roiW = roiW,
          roiH = roiH,
          bx0 = bx0,
          by0 = by0,
          bboxW = bboxW,
          bboxH = bboxH,
          workW = workW,
          workH = workH,
          hCardToRoi = hCardToRoi,
          basePts = basePts,
          unifiedHandMask = activeHandMask,
          sceneStats = sceneStats,
          insetPx = maskInsetPx,
        )
      }
      HandPreservationValidator.enforceExactHandCoreLockPure(
        origRoiBgr = pool.roiOrigBytes,
        outRoiBgr = pool.outBgrBytes,
        handMask = activeHandMask,
      )
      handValidation =
        HandPreservationValidator.validateHandPreservationPure(
          origRoiBgr = pool.roiOrigBytes,
          outRoiBgr = pool.outBgrBytes,
          handMask = activeHandMask,
          cardMask = pool.cardMaskBytes,
          outerMask = pool.outerMaskBytes,
          roiW = roiW,
          roiH = roiH,
        )
    }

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

    val outBitmap = source.copy(Bitmap.Config.ARGB_8888, true)
    outBitmap.setPixels(outInts, 0, roiW, roiRect.left, roiRect.top, roiW, roiH)

    val compositeMs = ((System.nanoTime() - compositeStartNs) / 1_000_000L).coerceAtLeast(1L)
    val totalMs = decodeMs + detectMs + ((System.nanoTime() - totalStartNs) / 1_000_000L)
    val timings = PipelineTimings(decodeMs, detectMs, warpMs, compositeMs, totalMs)
    Log.d(
      TAG,
      "Joker -> ${chosenCard.assetFileName} timings=${timings.formatCompact()}, leakRatio=${"%.4f".format(leakRatio)}, retried=$retried",
    )

    if (debugOutputDir != null) {
      debugOutputDir.mkdirs()
      val srcSnap = source.copy(Bitmap.Config.ARGB_8888, false)
      val outSnap = outBitmap.copy(Bitmap.Config.ARGB_8888, false)
      val flatCardBmp = BlankCardProcessor.matBgrToBitmap(pool.flatBlankBgr)
      val illumMapBmp = BlankCardProcessor.matBgrToBitmap(pool.flatIllumBgr)
      val occCopy = activeHandMask?.copyOf() ?: ByteArray(roiW * roiH)
      val cardMaskCopy = pool.cardMaskBytes.copyOf()
      val quadCopy = target.quad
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

    return JokerPrintedOutput(
      resultBitmap = outBitmap,
      timings = timings,
      leakRatioAfterCover = leakRatio,
      retriedForLeak = retried,
      handPreserved = handValidation.passed,
    )
  }

  private fun buildMasksAndComposite(
    pool: BlankCardProcessor.RoiWorkBuffers,
    roiW: Int,
    roiH: Int,
    bx0: Int,
    by0: Int,
    bboxW: Int,
    bboxH: Int,
    workW: Int,
    workH: Int,
    hCardToRoi: Mat,
    basePts: List<PointF2D>,
    unifiedHandMask: ByteArray?,
    sceneStats: BlankCardProcessor.RoiSceneStats,
    insetPx: Float,
  ) {
    BlankCardProcessor.buildSupersampledGeometricMaskIntoRoi(
      outRoiMask = pool.warpedMask,
      roiW = roiW,
      roiH = roiH,
      bboxX = bx0,
      bboxY = by0,
      bboxW = bboxW,
      bboxH = bboxH,
      workW = workW,
      workH = workH,
      hCardToRoi = hCardToRoi,
      insetPx = insetPx,
    )
    BlankCardProcessor.buildSupersampledGeometricMaskIntoRoi(
      outRoiMask = pool.warpedOuterMask,
      roiW = roiW,
      roiH = roiH,
      bboxX = bx0,
      bboxY = by0,
      bboxW = bboxW,
      bboxH = bboxH,
      workW = workW,
      workH = workH,
      hCardToRoi = hCardToRoi,
      insetPx = max(0f, insetPx - MagicPipelineConstants.WHITE_EDGE_EXTEND_PX),
    )
    val paperAvg = ((sceneStats.paperB + sceneStats.paperG + sceneStats.paperR) / 3.0).roundToInt()
    BlankCardProcessor.compositeRoiWithShadowsAndOccluders(
      pool = pool,
      basePts = basePts,
      occluderMask = unifiedHandMask,
      paperAvgLuma = paperAvg,
      paperBgr = doubleArrayOf(sceneStats.paperB, sceneStats.paperG, sceneStats.paperR),
    )
  }

  internal fun buildMarginOnlyIlluminationMap(
    smallRealBgr: Mat,
    excludedMask: BooleanArray,
  ): BlankCardProcessor.LowResIllumResult {
    val w = smallRealBgr.cols()
    val h = smallRealBgr.rows()
    val realBytes = ByteArray(w * h * 3)
    smallRealBgr.get(0, 0, realBytes)

    val bs = ArrayList<Int>(w * h / 2)
    val gs = ArrayList<Int>(w * h / 2)
    val rs = ArrayList<Int>(w * h / 2)
    val lumas = ArrayList<Double>(w * h / 2)
    for (i in 0 until w * h) {
      if (excludedMask[i]) continue
      val p = i * 3
      val b = realBytes[p].toInt() and 0xFF
      val g = realBytes[p + 1].toInt() and 0xFF
      val r = realBytes[p + 2].toInt() and 0xFF
      val luma = 0.299 * r + 0.587 * g + 0.114 * b
      val spread = max(r, max(g, b)) - min(r, min(g, b))
      if (luma >= 55.0 && spread <= 85) {
        lumas.add(luma)
        bs.add(b); gs.add(g); rs.add(r)
      }
    }

    val medLuma = if (lumas.isNotEmpty()) lumas.sorted()[lumas.size / 2] else 195.0
    val refB = if (bs.isNotEmpty()) bs.sorted()[bs.size / 2] else 195
    val refG = if (gs.isNotEmpty()) gs.sorted()[gs.size / 2] else 195
    val refR = if (rs.isNotEmpty()) rs.sorted()[rs.size / 2] else 195

    val validMargin = BooleanArray(w * h)
    var sumB = 0.0; var sumG = 0.0; var sumR = 0.0; var cnt = 0
    for (i in 0 until w * h) {
      if (excludedMask[i]) continue
      val p = i * 3
      val b = realBytes[p].toInt() and 0xFF
      val g = realBytes[p + 1].toInt() and 0xFF
      val r = realBytes[p + 2].toInt() and 0xFF
      val luma = 0.299 * r + 0.587 * g + 0.114 * b
      val colorDist = hypot((b - refB).toDouble(), hypot((g - refG).toDouble(), (r - refR).toDouble()))
      if (luma >= max(50.0, medLuma - 48.0) && colorDist <= 38.0) {
        validMargin[i] = true
        sumB += b; sumG += g; sumR += r; cnt++
      }
    }

    val paperMean =
      if (cnt > 0) doubleArrayOf(sumB / cnt, sumG / cnt, sumR / cnt)
      else doubleArrayOf(refB.toDouble(), refG.toDouble(), refR.toDouble())

    val polyBytes = BlankCardProcessor.fitRobustQuadraticIllum2D(realBytes, validMargin, w, h, paperMean)

    val filledBytes = ByteArray(w * h * 3)
    for (i in 0 until w * h) {
      val p = i * 3
      if (validMargin[i]) {
        filledBytes[p] = realBytes[p]
        filledBytes[p + 1] = realBytes[p + 1]
        filledBytes[p + 2] = realBytes[p + 2]
      } else {
        filledBytes[p] = polyBytes[p]
        filledBytes[p + 1] = polyBytes[p + 1]
        filledBytes[p + 2] = polyBytes[p + 2]
      }
    }
    val filledMat = Mat(h, w, CvType.CV_8UC3).apply { put(0, 0, filledBytes) }
    val smoothMat = Mat()
    Imgproc.GaussianBlur(filledMat, smoothMat, Size(19.0, 19.0), 6.0, 6.0, Core.BORDER_REPLICATE)
    filledMat.release()
    val smoothBytes = ByteArray(w * h * 3)
    smoothMat.get(0, 0, smoothBytes)
    smoothMat.release()

    val outBytes = ByteArray(w * h * 3)
    for (i in outBytes.indices) {
      val pv = polyBytes[i].toInt() and 0xFF
      val sv = smoothBytes[i].toInt() and 0xFF
      outBytes[i] = (pv + (sv - pv).coerceIn(-10, 6)).coerceIn(45, 255).toByte()
    }
    val illumOut = Mat(h, w, CvType.CV_8UC3).apply { put(0, 0, outBytes) }
    return BlankCardProcessor.LowResIllumResult(illumOut, paperMean)
  }

  internal fun synthesizeCoverPaperWithMarginLinen(
    flatRealBgr: ByteArray,
    flatIllumBgr: ByteArray,
    cleanMarginMask: BooleanArray,
    w: Int,
    h: Int,
  ): ByteArray {
    val realMat = Mat(h, w, CvType.CV_8UC3).apply { put(0, 0, flatRealBgr) }
    val realGray = Mat()
    val lowGray = Mat()
    Imgproc.cvtColor(realMat, realGray, Imgproc.COLOR_BGR2GRAY)
    Imgproc.GaussianBlur(realGray, lowGray, Size(7.0, 7.0), 1.8, 1.8, Core.BORDER_REPLICATE)
    realMat.release()

    val gBytes = ByteArray(w * h)
    val lBytes = ByteArray(w * h)
    realGray.get(0, 0, gBytes)
    lowGray.get(0, 0, lBytes)
    realGray.release()
    lowGray.release()

    val hp = IntArray(w * h)
    for (i in 0 until w * h) {
      hp[i] =
        if (cleanMarginMask[i]) ((gBytes[i].toInt() and 0xFF) - (lBytes[i].toInt() and 0xFF)).coerceIn(-10, 10)
        else 0
    }

    val tileW = 48.coerceAtMost(w / 2).coerceAtLeast(16)
    val tileH = 48.coerceAtMost(h / 2).coerceAtLeast(16)
    var bestX = max(8, (w * 0.15f).toInt())
    var bestY = max(6, (h * 0.025f).toInt())
    var bestValid = -1

    val stride = max(4, min(w, h) / 28)
    for (py in 4 until (h - tileH - 4) step stride) {
      for (px in 6 until (w - tileW - 6) step stride) {
        var validCount = 0
        for (ty in 0 until tileH step 2) {
          val row = (py + ty) * w + px
          for (tx in 0 until tileW step 2) {
            if (cleanMarginMask[row + tx]) validCount++
          }
        }
        if (validCount > bestValid) {
          bestValid = validCount
          bestX = px
          bestY = py
        }
      }
    }

    val tile = IntArray(tileW * tileH)
    var tileMean = 0
    var tileSamples = 0
    for (ty in 0 until tileH) {
      val srcRow = (bestY + ty) * w + bestX
      for (tx in 0 until tileW) {
        val v = hp[srcRow + tx]
        tile[ty * tileW + tx] = v
        if (cleanMarginMask[srcRow + tx]) {
          tileMean += v
          tileSamples++
        }
      }
    }
    val meanOff = if (tileSamples > 0) (tileMean.toFloat() / tileSamples).roundToInt() else 0
    for (i in tile.indices) tile[i] = (tile[i] - meanOff).coerceIn(-8, 8)

    val outPaper = ByteArray(w * h * 3)
    for (y in 0 until h) {
      val ty = mirroredIndex(y, tileH)
      val tRow = ty * tileW
      val row = y * w
      for (x in 0 until w) {
        val idx = row + x
        val tx = mirroredIndex(x, tileW)
        val delta =
          if (cleanMarginMask[idx]) ((hp[idx] * 0.65f + tile[tRow + tx] * 0.35f)).roundToInt()
          else tile[tRow + tx]
        val p = idx * 3
        val lb = flatIllumBgr[p].toInt() and 0xFF
        val lg = flatIllumBgr[p + 1].toInt() and 0xFF
        val lr = flatIllumBgr[p + 2].toInt() and 0xFF
        outPaper[p] = (lb + delta).coerceIn(0, 255).toByte()
        outPaper[p + 1] = (lg + delta).coerceIn(0, 255).toByte()
        outPaper[p + 2] = (lr + delta).coerceIn(0, 255).toByte()
      }
    }
    return outPaper
  }

  private fun mirroredIndex(coord: Int, tileLen: Int): Int {
    val period = tileLen * 2 - 2
    if (period <= 0) return 0
    val m = coord % period
    return if (m < tileLen) m else period - m
  }

  private fun measureMarginSceneStats(
    roiBgr: Mat,
    flatRealBgr: ByteArray,
    cleanMarginMask: BooleanArray,
    workW: Int,
    workH: Int,
    basePts: List<PointF2D>,
    paperMean: DoubleArray,
  ): BlankCardProcessor.RoiSceneStats {
    val edgeSharpness = BlankCardProcessor.measureCardEdgeSharpness(roiBgr, basePts)
    val gray = ByteArray(workW * workH)
    for (i in 0 until workW * workH) {
      val p = i * 3
      val b = flatRealBgr[p].toInt() and 0xFF
      val g = flatRealBgr[p + 1].toInt() and 0xFF
      val r = flatRealBgr[p + 2].toInt() and 0xFF
      gray[i] = (0.299 * r + 0.587 * g + 0.114 * b).roundToInt().coerceIn(0, 255).toByte()
    }
    val diffs = ArrayList<Double>(2048)
    val lVals = ArrayList<Int>(2048)
    val step = max(1, (workW * workH) / 6000)
    for (y in 2 until workH - 2 step max(1, step / workW + 1)) {
      for (x in 2 until workW - 2) {
        val idx = y * workW + x
        if (!cleanMarginMask[idx]) continue
        val c = gray[idx].toInt() and 0xFF
        lVals.add(c)
        val avgNbr =
          ((gray[idx - 1].toInt() and 0xFF) +
            (gray[idx + 1].toInt() and 0xFF) +
            (gray[idx - workW].toInt() and 0xFF) +
            (gray[idx + workW].toInt() and 0xFF)) * 0.25
        diffs.add(c - avgNbr)
      }
    }
    val noiseSigma =
      if (diffs.size >= 40) {
        val mean = diffs.average()
        val varSum = diffs.sumOf { (it - mean) * (it - mean) }
        (kotlin.math.sqrt(varSum / diffs.size) * 1.15).coerceIn(1.0, MagicPipelineConstants.GRAIN_MAX_SIGMA)
      } else {
        2.1
      }
    val shadowFloor =
      if (lVals.size >= 30) {
        lVals.sort()
        lVals[(lVals.size * 0.05).toInt()].toDouble().coerceIn(14.0, 58.0)
      } else {
        26.0
      }

    val blurSigma = BlankCardProcessor.computeAdaptiveBlurSigma(edgeSharpness, 0.10)
    return BlankCardProcessor.RoiSceneStats(
      paperB = paperMean[0].coerceIn(65.0, 250.0),
      paperG = paperMean[1].coerceIn(65.0, 250.0),
      paperR = paperMean[2].coerceIn(65.0, 250.0),
      shadowFloor = shadowFloor,
      blurSigma = blurSigma,
      noiseSigma = noiseSigma,
    )
  }

  internal fun renderCoverReplacementPure(
    inkLayerBgr: ByteArray,
    coverPaperBgr: ByteArray,
    outPrintedBgr: ByteArray,
    width: Int,
    height: Int,
    noiseSigma: Double,
    seed: Long = FIXED_GRAIN_SEED,
  ) {
    BlankCardProcessor.multiplyBlendWithDeterministicGrain(
      inkLayerBgr = inkLayerBgr,
      illumMapBgr = coverPaperBgr,
      outPrintedBgr = outPrintedBgr,
      width = width,
      height = height,
      noiseSigma = noiseSigma,
      seed = seed,
      realBlankBgr = null,
    )
  }

  internal fun measureArtworkLeakRatio(
    outBgrBytes: ByteArray,
    roiW: Int,
    roiH: Int,
    hRoiToFlat: Mat,
    workW: Int,
    workH: Int,
    printedFlatBytes: ByteArray,
    unifiedHandMask: ByteArray?,
    model: JokerReferenceManager.ReferenceModel,
  ): Double {
    val outMat = Mat(roiH, roiW, CvType.CV_8UC3).apply { put(0, 0, outBgrBytes) }
    val outFlat = Mat()
    Imgproc.warpPerspective(outMat, outFlat, hRoiToFlat, Size(workW.toDouble(), workH.toDouble()), Imgproc.INTER_LINEAR, Core.BORDER_REPLICATE)
    outMat.release()

    val flatCheck = ByteArray(workW * workH * 3)
    outFlat.get(0, 0, flatCheck)
    outFlat.release()

    val handWork =
      if (unifiedHandMask != null && unifiedHandMask.size == roiW * roiH) {
        val hMat = Mat(roiH, roiW, CvType.CV_8UC1).apply { put(0, 0, unifiedHandMask) }
        val hwMat = Mat()
        Imgproc.warpPerspective(hMat, hwMat, hRoiToFlat, Size(workW.toDouble(), workH.toDouble()), Imgproc.INTER_NEAREST, Core.BORDER_CONSTANT)
        val k = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(7.0, 7.0))
        Imgproc.dilate(hwMat, hwMat, k)
        val hb = ByteArray(workW * workH)
        hwMat.get(0, 0, hb)
        hMat.release(); hwMat.release(); k.release()
        hb
      } else {
        null
      }

    val dilatedArt = resampleByteMask(model.artworkDilated4Full, model.verifyW, model.verifyH, workW, workH)
    var artPixels = 0
    var leakedPixels = 0
    val rim = max(3, (min(workW, workH) * 0.01f).toInt())

    for (y in rim until (workH - rim)) {
      val row = y * workW
      for (x in rim until (workW - rim)) {
        val idx = row + x
        if ((dilatedArt[idx].toInt() and 0xFF) < 128) continue
        if (handWork != null && (handWork[idx].toInt() and 0xFF) >= 32) continue
        artPixels++
        val p = idx * 3
        val diff =
          max(
            abs((flatCheck[p].toInt() and 0xFF) - (printedFlatBytes[p].toInt() and 0xFF)),
            max(
              abs((flatCheck[p + 1].toInt() and 0xFF) - (printedFlatBytes[p + 1].toInt() and 0xFF)),
              abs((flatCheck[p + 2].toInt() and 0xFF) - (printedFlatBytes[p + 2].toInt() and 0xFF)),
            ),
          )
        if (diff > 28) leakedPixels++
      }
    }
    return if (artPixels > 0) leakedPixels.toDouble() / artPixels else 0.0
  }

  private fun resampleBooleanMask(src: BooleanArray, sw: Int, sh: Int, dw: Int, dh: Int): BooleanArray {
    if (sw == dw && sh == dh) return src
    val out = BooleanArray(dw * dh)
    for (y in 0 until dh) {
      val sy = ((y.toFloat() / dh) * sh).toInt().coerceIn(0, sh - 1)
      val dRow = y * dw
      val sRow = sy * sw
      for (x in 0 until dw) {
        val sx = ((x.toFloat() / dw) * sw).toInt().coerceIn(0, sw - 1)
        out[dRow + x] = src[sRow + sx]
      }
    }
    return out
  }

  private fun resampleByteMask(src: ByteArray, sw: Int, sh: Int, dw: Int, dh: Int): ByteArray {
    if (sw == dw && sh == dh) return src
    val out = ByteArray(dw * dh)
    for (y in 0 until dh) {
      val sy = ((y.toFloat() / dh) * sh).toInt().coerceIn(0, sh - 1)
      val dRow = y * dw
      val sRow = sy * sw
      for (x in 0 until dw) {
        val sx = ((x.toFloat() / dw) * sw).toInt().coerceIn(0, sw - 1)
        out[dRow + x] = src[sRow + sx]
      }
    }
    return out
  }
}
