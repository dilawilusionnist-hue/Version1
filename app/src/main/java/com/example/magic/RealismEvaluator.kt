package com.example.magic

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect as AndroidRect
import com.example.model.DetectedCardQuad
import com.example.model.PlayingCard
import com.example.model.PointF2D
import java.util.concurrent.CompletableFuture
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor

/**
 * Objective full-resolution Realism Check (Checks A..J, 0..100 score, GREEN/ORANGE/RED verdict).
 * Executed in parallel batches so evaluation + heatmap + 6x 3x-crops complete in < 300 ms.
 */
object RealismEvaluator {

  private const val HEATMAP_MAX_DIM = 720

  fun evaluateFullRes(
    context: Context?,
    original: Bitmap,
    generated: Bitmap,
    quad: DetectedCardQuad,
    realRefQuad: DetectedCardQuad = quad,
    chosenCard: PlayingCard,
    mode: CardRenderMode,
    roiRect: AndroidRect? = null,
    cardMaskRoi: ByteArray? = null,
    handMaskRoi: ByteArray? = null,
    assetFlatBgrOverride: ByteArray? = null,
    assetWOverride: Int = 0,
    assetHOverride: Int = 0,
    dilatedJokerArtMaskOverride: ByteArray? = null,
    artMaskWOverride: Int = 0,
    artMaskHOverride: Int = 0,
    extractVisuals: Boolean = true,
    attemptsUsed: Int = 1,
    allowWideReconstructedRatio: Boolean = false,
  ): RealismReport {
    val t0Ns = System.nanoTime()
    val w = min(original.width, generated.width)
    val h = min(original.height, generated.height)

    val origPx = IntArray(w * h)
    val genPx = IntArray(w * h)
    original.getPixels(origPx, 0, w, 0, 0, w, h)
    generated.getPixels(genPx, 0, w, 0, 0, w, h)

    // Load ink asset + Joker artwork mask lazily only if not supplied by pipeline
    val resolvedAsset: Triple<ByteArray?, Int, Int> =
      if (assetFlatBgrOverride != null && assetWOverride > 0 && assetHOverride > 0) {
        Triple(assetFlatBgrOverride, assetWOverride, assetHOverride)
      } else if (context != null) {
        val loaded = runCatching { CardAssetLoader.getOrPrepareInkLayer(context, chosenCard, RealismFlatChecks.FLAT_W, RealismFlatChecks.FLAT_H) }.getOrNull()
        if (loaded != null) Triple(loaded.cleanWhiteInkBgr, loaded.width, loaded.height) else Triple(null, 0, 0)
      } else {
        Triple(null, 0, 0)
      }

    val resolvedJokerArt: Triple<ByteArray?, Int, Int> =
      if (mode != CardRenderMode.JOKER) {
        Triple(null, 0, 0)
      } else if (dilatedJokerArtMaskOverride != null && artMaskWOverride > 0 && artMaskHOverride > 0) {
        Triple(dilatedJokerArtMaskOverride, artMaskWOverride, artMaskHOverride)
      } else if (context != null) {
        val model = runCatching { JokerReferenceManager.ensureReady(context) }.getOrNull()
        if (model != null) Triple(model.artworkDilated4Full, model.verifyW, model.verifyH) else Triple(null, 0, 0)
      } else {
        Triple(null, 0, 0)
      }

    val fullQuadPts = arrayOf(
      PointF2D(quad.topLeft.x * w, quad.topLeft.y * h),
      PointF2D(quad.topRight.x * w, quad.topRight.y * h),
      PointF2D(quad.bottomRight.x * w, quad.bottomRight.y * h),
      PointF2D(quad.bottomLeft.x * w, quad.bottomLeft.y * h),
    )
    val flatPts = arrayOf(
      PointF2D(0f, 0f),
      PointF2D(RealismFlatChecks.FLAT_W.toFloat(), 0f),
      PointF2D(RealismFlatChecks.FLAT_W.toFloat(), RealismFlatChecks.FLAT_H.toFloat()),
      PointF2D(0f, RealismFlatChecks.FLAT_H.toFloat()),
    )
    val hImgToFlat = PureJvmCvHelper.computeHomography(fullQuadPts, flatPts)
    val hFlatToImg = PureJvmCvHelper.computeHomography(flatPts, fullQuadPts)

    val handMaskFull = buildFullImageHandMask(origPx, w, h, quad, roiRect, handMaskRoi)
    val cardMaskFull = expandCardMaskToFullIfMatches(w, h, roiRect, cardMaskRoi)

    // Launch flat-space checks (D, E, F, H, J) + visual 3x crops in parallel with image-space checks (A, B, C, G, I)
    val flatFuture = CompletableFuture.supplyAsync({
      val origFlat = RealismFlatChecks.warpArgbToFlat(origPx, w, h, hFlatToImg)
      val genFlat = RealismFlatChecks.warpArgbToFlat(genPx, w, h, hFlatToImg)
      val handFlat = RealismFlatChecks.warpMaskToFlat(handMaskFull, w, h, hFlatToImg)
      val (assetBgr, aW, aH) = resolvedAsset
      val (artMask, mW, mH) = resolvedJokerArt

      val (checkD, faceSsim) = RealismFlatChecks.evaluateCheckD(genFlat, handFlat, assetBgr, aW, aH, chosenCard)
      val (checkE, residueRatio) = RealismFlatChecks.evaluateCheckE(mode, origFlat, genFlat, handFlat, artMask, mW, mH, assetBgr, aW, aH)
      val colorOut = RealismFlatChecks.evaluateCheckFAndMarginDelta(mode, origFlat, genFlat, handFlat, artMask, mW, mH, assetBgr, aW, aH)
      val (checkH, checkJ, grainRatio) = RealismFlatChecks.evaluateCheckHAndJ(mode, origFlat, genFlat, handFlat, artMask, mW, mH, assetBgr, aW, aH, colorOut.genPaperLuma)
      FlatBundle(checkD, faceSsim, checkE, residueRatio, colorOut, checkH, checkJ, grainRatio)
    }, Dispatchers.Default.asExecutor())

    val cropsFuture =
      if (extractVisuals) {
        CompletableFuture.supplyAsync({
          RealismFlatChecks.extractSixZoneCrops(original, generated, quad, handMaskFull)
        }, Dispatchers.Default.asExecutor())
      } else {
        null
      }

    // Run Spatial / Full-Res Check A + ROI Check B, C, G, I
    val spatial = evaluateSpatialChecks(
      origPx = origPx,
      genPx = genPx,
      w = w,
      h = h,
      quad = quad,
      realRefQuad = realRefQuad,
      fullQuadPts = fullQuadPts,
      hImgToFlat = hImgToFlat,
      handMaskFull = handMaskFull,
      cardMaskFull = cardMaskFull,
      assetFlatBgr = resolvedAsset.first,
      assetW = resolvedAsset.second,
      assetH = resolvedAsset.third,
      buildHeatmap = extractVisuals,
    )

    val flat = flatFuture.get()
    val zoneCrops = cropsFuture?.get() ?: emptyList()

    // Merge Check B margin-interior delta & white-point luma from flat check F
    val checkB = finalizeCheckB(spatial, flat.colorOut.marginInteriorDelta, quad, realRefQuad, allowWideReconstructedRatio)
    val checkI = finalizeCheckI(spatial, flat.colorOut.genPaperLuma)

    val checks = listOf(
      spatial.checkA,
      checkB,
      spatial.checkC,
      flat.checkD,
      flat.checkE,
      flat.colorOut.item,
      spatial.checkG,
      flat.checkH,
      checkI,
      flat.checkJ,
    )

    val totalWeight = checks.sumOf { it.id.weight }.coerceAtLeast(1)
    val weightedRaw = checks.sumOf { it.score * it.id.weight }.toDouble() / totalWeight

    // Critical failure guards ensure any clear visual flaw (outside bleed, two-card double edge,
    // notched outline, cut pips, Joker residue, strong color mismatch, or damaged fingers)
    // ALWAYS scores RED (< 85) and is never silently averaged up.
    val worstCriticalScore = checks.filter { it.id.critical && !it.passed }.minOfOrNull { it.score }
    val finalScore =
      if (worstCriticalScore != null && worstCriticalScore < 65) {
        min(weightedRaw.roundToInt(), 79)
      } else if (checks.count { !it.passed } >= 2 && weightedRaw >= 85.0) {
        min(weightedRaw.roundToInt(), 84)
      } else {
        weightedRaw.roundToInt()
      }.coerceIn(0, 100)

    val verdict =
      when {
        finalScore >= 95 -> RealismVerdict.GREEN
        finalScore >= 85 -> RealismVerdict.ORANGE
        else -> RealismVerdict.RED
      }

    val checkMs = ((System.nanoTime() - t0Ns) / 1_000_000L).coerceAtLeast(1L)
    return RealismReport(
      score = finalScore,
      verdict = verdict,
      checks = checks,
      heatmapBitmap = spatial.heatmapBitmap,
      zoneCrops = zoneCrops,
      outsideChangedPct = spatial.outsideChangedPct,
      outlineIoU = spatial.outlineIoU,
      faceSsim = flat.faceSsim,
      residueRatio = flat.residueRatio,
      colorDeltaE = flat.colorOut.deltaE,
      sharpnessRatio = spatial.sharpnessRatio,
      grainRatio = flat.grainRatio,
      handCoreMaxDiff = spatial.handCoreMaxDiff,
      checkMs = checkMs,
      attemptsUsed = attemptsUsed,
    )
  }

  /**
   * Populates diff heatmap & 6x 3x zoom crops for an already-scored [report] without re-running A..J math.
   */
  fun populateVisuals(
    original: Bitmap,
    generated: Bitmap,
    quad: DetectedCardQuad,
    report: RealismReport,
    roiRect: AndroidRect? = null,
    handMaskRoi: ByteArray? = null,
  ): RealismReport {
    if (report.heatmapBitmap != null && report.zoneCrops.isNotEmpty()) return report
    val w = min(original.width, generated.width)
    val h = min(original.height, generated.height)
    val origPx = IntArray(w * h)
    val genPx = IntArray(w * h)
    original.getPixels(origPx, 0, w, 0, 0, w, h)
    generated.getPixels(genPx, 0, w, 0, 0, w, h)

    val handMaskFull = buildFullImageHandMask(origPx, w, h, quad, roiRect, handMaskRoi)
    val cropsFuture =
      if (report.zoneCrops.isEmpty()) {
        CompletableFuture.supplyAsync({
          RealismFlatChecks.extractSixZoneCrops(original, generated, quad, handMaskFull)
        }, Dispatchers.Default.asExecutor())
      } else null

    val heatmapBitmap =
      report.heatmapBitmap ?: run {
        val fullQuadPts = arrayOf(
          PointF2D(quad.topLeft.x * w, quad.topLeft.y * h),
          PointF2D(quad.topRight.x * w, quad.topRight.y * h),
          PointF2D(quad.bottomRight.x * w, quad.bottomRight.y * h),
          PointF2D(quad.bottomLeft.x * w, quad.bottomLeft.y * h),
        )
        val flatPts = arrayOf(
          PointF2D(0f, 0f),
          PointF2D(RealismFlatChecks.FLAT_W.toFloat(), 0f),
          PointF2D(RealismFlatChecks.FLAT_W.toFloat(), RealismFlatChecks.FLAT_H.toFloat()),
          PointF2D(0f, RealismFlatChecks.FLAT_H.toFloat()),
        )
        val hImgToFlat = PureJvmCvHelper.computeHomography(fullQuadPts, flatPts)
        val hmScale = (HEATMAP_MAX_DIM.toFloat() / max(w, h).coerceAtLeast(1)).coerceAtMost(1.0f)
        val hmW = max(1, (w * hmScale).roundToInt())
        val hmH = max(1, (h * hmScale).roundToInt())
        val hmPx = IntArray(hmW * hmH) { Color.argb(120, 8, 10, 14) }
        val h0 = hImgToFlat[0]; val h1 = hImgToFlat[1]; val h2 = hImgToFlat[2]
        val h3 = hImgToFlat[3]; val h4 = hImgToFlat[4]; val h5 = hImgToFlat[5]
        val h6 = hImgToFlat[6]; val h7 = hImgToFlat[7]; val h8 = hImgToFlat[8]
        val fW = RealismFlatChecks.FLAT_W.toFloat()
        val fH = RealismFlatChecks.FLAT_H.toFloat()
        val halfW = fW * 0.5f; val halfH = fH * 0.5f
        val cornerR = (fW * MagicPipelineConstants.CARD_CORNER_RADIUS_FRACTION).coerceIn(4f, halfW * 0.35f)
        val boxW = halfW - cornerR; val boxH = halfH - cornerR
        val cx = (fullQuadPts.minOf { it.x } + fullQuadPts.maxOf { it.x }) * 0.5
        val cy = (fullQuadPts.minOf { it.y } + fullQuadPts.maxOf { it.y }) * 0.5
        val wC = (h6 * cx + h7 * cy + h8).coerceAtLeast(1e-6)
        val wX = (h6 * (cx + 1.0) + h7 * cy + h8).coerceAtLeast(1e-6)
        val dFx = (h0 * (cx + 1.0) + h1 * cy + h2) / wX - (h0 * cx + h1 * cy + h2) / wC
        val dFy = (h3 * (cx + 1.0) + h4 * cy + h5) / wX - (h3 * cx + h4 * cy + h5) / wC
        val invFlatPerPx = 1.0f / hypot(dFx, dFy).toFloat().coerceIn(0.2f, 2.5f)
        for (y in 0 until h step 2) {
          val rowOff = y * w
          val hy = ((y * hmH) / h).coerceIn(0, hmH - 1)
          for (x in 0 until w step 2) {
            val idx = rowOff + x
            val handA = if (handMaskFull != null) (handMaskFull[idx].toInt() and 0xFF) else 0
            if (handA >= 32) continue
            val m = maxRgbDiff(origPx[idx], genPx[idx])
            if (m <= 1) continue
            val den = h6 * x + h7 * y + h8
            val inv = 1.0 / (if (abs(den) > 1e-7) den else 1e-7)
            val fx = ((h0 * x + h1 * y + h2) * inv).toFloat()
            val fy = ((h3 * x + h4 * y + h5) * inv).toFloat()
            val qx = abs(fx - halfW) - boxW
            val qy = abs(fy - halfH) - boxH
            val sdPx = (hypot(max(qx, 0f), max(qy, 0f)) + min(max(qx, qy), 0f) - cornerR) * invFlatPerPx
            val hx = ((x * hmW) / w).coerceIn(0, hmW - 1)
            if (sdPx > 3.0f) {
              hmPx[hy * hmW + hx] = Color.argb(235, 255, max(20, 210 - min(190, m * 3)), 32)
            } else if (sdPx <= 0f) {
              hmPx[hy * hmW + hx] = Color.argb(150, 56, 189, 248)
            }
          }
        }
        Bitmap.createBitmap(hmW, hmH, Bitmap.Config.ARGB_8888).apply {
          setPixels(hmPx, 0, hmW, 0, 0, hmW, hmH)
        }
      }

    val zoneCrops = cropsFuture?.get() ?: report.zoneCrops
    return report.copy(heatmapBitmap = heatmapBitmap, zoneCrops = zoneCrops)
  }

  private data class FlatBundle(
    val checkD: RealismCheckItem,
    val faceSsim: Double,
    val checkE: RealismCheckItem,
    val residueRatio: Double,
    val colorOut: RealismFlatChecks.ColorLightOut,
    val checkH: RealismCheckItem,
    val checkJ: RealismCheckItem,
    val grainRatio: Double,
  )

  private data class SpatialBundle(
    val checkA: RealismCheckItem,
    val outsideChangedPct: Double,
    val heatmapBitmap: Bitmap?,
    val ghostBandPct: Double,
    val peekingSliverPct: Double,
    val checkC: RealismCheckItem,
    val outlineIoU: Double,
    val checkG: RealismCheckItem,
    val sharpnessRatio: Double,
    val handCoreMaxDiff: Int,
    val changedHandCorePx: Int,
    val handEatenBoundaryPx: Int,
    val handBoundarySpikesPx: Int,
    val handShadowDropLuma: Double,
    val hasFingerOverlap: Boolean,
  )

  private fun finalizeCheckB(
    spatial: SpatialBundle,
    marginInteriorDelta: Double,
    quad: DetectedCardQuad,
    realRefQuad: DetectedCardQuad,
    allowWideReconstructedRatio: Boolean = false,
  ): RealismCheckItem {
    val areaQuad = quadArea(quad)
    val areaReal = quadArea(realRefQuad).coerceAtLeast(1e-6)
    val areaRatio = areaQuad / areaReal
    val minRatio = if (allowWideReconstructedRatio) 0.55 else 0.90
    val maxRatio = if (allowWideReconstructedRatio) 1.10 else 1.035
    val areaMismatch = areaRatio > maxRatio || areaRatio < minRatio

    val passed =
      spatial.ghostBandPct <= 1.2 &&
        spatial.peekingSliverPct <= 2.8 &&
        marginInteriorDelta <= 14.0 &&
        !areaMismatch

    val penalty =
      spatial.ghostBandPct * 12.0 +
        spatial.peekingSliverPct * 9.0 +
        max(0.0, marginInteriorDelta - 6.0) * 3.0 +
        (if (areaMismatch) 40.0 else 0.0)
    val score =
      if (passed) (100.0 - penalty * 0.6).roundToInt().coerceIn(88, 100)
      else (70.0 - penalty).roundToInt().coerceIn(0, 56)

    val reason =
      when {
        areaMismatch -> "Double-card / area ratio mismatch (${"%.2f".format(areaRatio)}x)"
        marginInteriorDelta > 14.0 -> "Pale inner rectangle (margin Δ=${"%.1f".format(marginInteriorDelta)})"
        spatial.peekingSliverPct > 2.8 -> "Old card border peeking outside edge (${"%.1f".format(spatial.peekingSliverPct)}%)"
        spatial.ghostBandPct > 1.2 -> "Ghost halo within 8px band (${"%.1f".format(spatial.ghostBandPct)}%)"
        else -> "Single clean edge & uniform paper"
      }

    return RealismCheckItem(
      id = RealismCheckId.ONE_EDGE,
      passed = passed,
      score = score,
      metricText = "Δ ${"%.1f".format(marginInteriorDelta)} · sliver ${"%.1f".format(spatial.peekingSliverPct)}%",
      reason = reason,
    )
  }

  private fun finalizeCheckI(
    spatial: SpatialBundle,
    genPaperLuma: Double,
  ): RealismCheckItem {
    val coreIntact = spatial.handCoreMaxDiff == 0 && spatial.changedHandCorePx == 0
    val eatenOk = spatial.handEatenBoundaryPx <= 16
    val seamOk = spatial.handBoundarySpikesPx <= 16
    val shadowOk = !spatial.hasFingerOverlap || spatial.handShadowDropLuma >= 0.3 || genPaperLuma < 85.0
    val passed = coreIntact && eatenOk && seamOk && shadowOk
    val score =
      when {
        !coreIntact -> (40 - min(40, spatial.handCoreMaxDiff / 2 + spatial.changedHandCorePx / 8)).coerceIn(0, 42)
        !eatenOk -> (56 - min(35, spatial.handEatenBoundaryPx / 2)).coerceIn(18, 56)
        !seamOk -> (62 - min(35, spatial.handBoundarySpikesPx / 4)).coerceIn(20, 58)
        !shadowOk -> 78
        else -> 100
      }
    val reason =
      when {
        !coreIntact -> "Finger pixels modified (maxDiff=${spatial.handCoreMaxDiff}, px=${spatial.changedHandCorePx})"
        !eatenOk -> "Finger boundary cut/eaten (${spatial.handEatenBoundaryPx} px)"
        !seamOk -> "Visible halo seam along finger edge (${spatial.handBoundarySpikesPx} px)"
        !shadowOk -> "Missing subtle contact shadow beside finger"
        spatial.hasFingerOverlap -> "Finger pixel-identical (0 diff) with natural contact shadow"
        else -> "No overlapping fingers modified"
      }
    return RealismCheckItem(
      id = RealismCheckId.FINGERS,
      passed = passed,
      score = score,
      metricText = "diff ${spatial.handCoreMaxDiff} · cut ${spatial.handEatenBoundaryPx} · seam ${spatial.handBoundarySpikesPx}px",
      reason = reason,
    )
  }

  private fun evaluateSpatialChecks(
    origPx: IntArray,
    genPx: IntArray,
    w: Int,
    h: Int,
    quad: DetectedCardQuad,
    realRefQuad: DetectedCardQuad,
    fullQuadPts: Array<PointF2D>,
    hImgToFlat: DoubleArray,
    handMaskFull: ByteArray?,
    cardMaskFull: ByteArray?,
    assetFlatBgr: ByteArray?,
    assetW: Int,
    assetH: Int,
    buildHeatmap: Boolean,
  ): SpatialBundle {
    val bx0 = fullQuadPts.minOf { it.x }.roundToInt().minus(24).coerceIn(0, w - 1)
    val by0 = fullQuadPts.minOf { it.y }.roundToInt().minus(24).coerceIn(0, h - 1)
    val bx1 = fullQuadPts.maxOf { it.x }.roundToInt().plus(24).coerceIn(bx0 + 1, w - 1)
    val by1 = fullQuadPts.maxOf { it.y }.roundToInt().plus(24).coerceIn(by0 + 1, h - 1)

    val h0 = hImgToFlat[0]; val h1 = hImgToFlat[1]; val h2 = hImgToFlat[2]
    val h3 = hImgToFlat[3]; val h4 = hImgToFlat[4]; val h5 = hImgToFlat[5]
    val h6 = hImgToFlat[6]; val h7 = hImgToFlat[7]; val h8 = hImgToFlat[8]

    val fW = RealismFlatChecks.FLAT_W.toFloat()
    val fH = RealismFlatChecks.FLAT_H.toFloat()
    val halfW = fW * 0.5f
    val halfH = fH * 0.5f
    val cornerR = (fW * MagicPipelineConstants.CARD_CORNER_RADIUS_FRACTION).coerceIn(4f, halfW * 0.35f)
    val boxW = halfW - cornerR
    val boxH = halfH - cornerR

    val cx = (bx0 + bx1) * 0.5
    val cy = (by0 + by1) * 0.5
    val wC = (h6 * cx + h7 * cy + h8).coerceAtLeast(1e-6)
    val wX = (h6 * (cx + 1.0) + h7 * cy + h8).coerceAtLeast(1e-6)
    val dFx = (h0 * (cx + 1.0) + h1 * cy + h2) / wX - (h0 * cx + h1 * cy + h2) / wC
    val dFy = (h3 * (cx + 1.0) + h4 * cy + h5) / wX - (h3 * cx + h4 * cy + h5) / wC
    val flatPerImgPx = hypot(dFx, dFy).toFloat().coerceIn(0.2f, 2.5f)
    val invFlatPerPx = 1.0f / flatPerImgPx

    // Prepare heatmap buffer (scaled <= 720px max dim for fast compose display & export)
    val hmScale = (HEATMAP_MAX_DIM.toFloat() / max(w, h).coerceAtLeast(1)).coerceAtMost(1.0f)
    val hmW = max(1, (w * hmScale).roundToInt())
    val hmH = max(1, (h * hmScale).roundToInt())
    val hmPx = if (buildHeatmap) IntArray(hmW * hmH) { Color.argb(120, 8, 10, 14) } else null

    // Step 1: Fast full-frame pass for pixels outside quad bbox (Check A outside bbox)
    var outsideChecked = 0L
    var outsideChangedPx = 0L
    var outsideMaxDiff = 0

    for (y in 0 until h) {
      val rowOff = y * w
      val inRoiY = y in by0..by1
      val hy = ((y * hmH) / h).coerceIn(0, hmH - 1)
      val xStartLeftEnd = if (inRoiY) bx0 else w
      for (x in 0 until xStartLeftEnd) {
        val idx = rowOff + x
        val handA = if (handMaskFull != null) (handMaskFull[idx].toInt() and 0xFF) else 0
        if (handA >= 32) continue
        outsideChecked++
        val oc = origPx[idx]; val gc = genPx[idx]
        if (oc != gc) {
          val m = maxRgbDiff(oc, gc)
          if (m > 1) {
            outsideChangedPx++
            if (m > outsideMaxDiff) outsideMaxDiff = m
            if (hmPx != null) {
              val hx = ((x * hmW) / w).coerceIn(0, hmW - 1)
              hmPx[hy * hmW + hx] = Color.argb(235, 255, max(20, 210 - min(190, m * 3)), 32)
            }
          }
        }
      }
      if (inRoiY) {
        for (x in (bx1 + 1) until w) {
          val idx = rowOff + x
          val handA = if (handMaskFull != null) (handMaskFull[idx].toInt() and 0xFF) else 0
          if (handA >= 32) continue
          outsideChecked++
          val oc = origPx[idx]; val gc = genPx[idx]
          if (oc != gc) {
            val m = maxRgbDiff(oc, gc)
            if (m > 1) {
              outsideChangedPx++
              if (m > outsideMaxDiff) outsideMaxDiff = m
              if (hmPx != null) {
                val hx = ((x * hmW) / w).coerceIn(0, hmW - 1)
                hmPx[hy * hmW + hx] = Color.argb(235, 255, max(20, 210 - min(190, m * 3)), 32)
              }
            }
          }
        }
      }
    }

    // Step 2: Estimate local background outside [11..21px] and card paper inside ROI bbox
    var bgSumR = 0L; var bgSumG = 0L; var bgSumB = 0L; var bgCnt = 0
    val bgLumas = ArrayList<Double>(512)
    val paperLumas = ArrayList<Double>(512)
    var paperSumR = 0L; var paperSumG = 0L; var paperSumB = 0L; var paperCnt = 0

    for (y in by0..by1 step 2) {
      val rowOff = y * w
      var xDen = h6 * bx0 + h7 * y + h8
      var xNum = h0 * bx0 + h1 * y + h2
      var yNum = h3 * bx0 + h4 * y + h5
      val step2 = 2
      for (x in bx0..bx1 step step2) {
        val invW = 1.0 / (if (abs(xDen) > 1e-7) xDen else 1e-7)
        val fx = (xNum * invW).toFloat()
        val fy = (yNum * invW).toFloat()
        val qx = abs(fx - halfW) - boxW
        val qy = abs(fy - halfH) - boxH
        val sdPx = (hypot(max(qx, 0f), max(qy, 0f)) + min(max(qx, qy), 0f) - cornerR) * invFlatPerPx
        val idx = rowOff + x
        val handA = if (handMaskFull != null) (handMaskFull[idx].toInt() and 0xFF) else 0
        if (handA < 32) {
          val gc = genPx[idx]
          val r = (gc ushr 16) and 0xFF; val g = (gc ushr 8) and 0xFF; val b = gc and 0xFF
          val l = 0.299 * r + 0.587 * g + 0.114 * b
          val spread = max(r, max(g, b)) - min(r, min(g, b))
          if (sdPx in 11.0f..21.0f) {
            bgSumR += r; bgSumG += g; bgSumB += b; bgCnt++
            bgLumas.add(l)
          } else if (sdPx <= -8.0f && l >= 75.0 && spread <= 48) {
            paperSumR += r; paperSumG += g; paperSumB += b; paperCnt++
            paperLumas.add(l)
          }
        }
        xNum += h0 * step2; yNum += h3 * step2; xDen += h6 * step2
      }
    }

    val bgMedR = if (bgCnt > 0) (bgSumR / bgCnt).toInt() else 60
    val bgMedG = if (bgCnt > 0) (bgSumG / bgCnt).toInt() else 60
    val bgMedB = if (bgCnt > 0) (bgSumB / bgCnt).toInt() else 60
    val bgMedLuma = if (bgLumas.isNotEmpty()) bgLumas.sorted()[bgLumas.size / 2] else 90.0

    val paperMedR = if (paperCnt > 0) (paperSumR / paperCnt).toInt() else 210
    val paperMedG = if (paperCnt > 0) (paperSumG / paperCnt).toInt() else 210
    val paperMedB = if (paperCnt > 0) (paperSumB / paperCnt).toInt() else 210
    val paperMedLuma = if (paperLumas.isNotEmpty()) paperLumas.sorted()[paperLumas.size / 2] else 205.0
    val paperBgDist = sqrt(
      ((paperMedR - bgMedR) * (paperMedR - bgMedR) +
        (paperMedG - bgMedG) * (paperMedG - bgMedG) +
        (paperMedB - bgMedB) * (paperMedB - bgMedB)).toDouble(),
    )

    // Step 3: Exact pixel-level pass inside ROI bounding box (Checks A_roi, B_band/sliver, C_iou/notch, I_finger)
    var ghostRingChecked = 0
    var ghostRingModPx = 0
    var peekingSliverPx = 0

    var iouInter = 0L
    var iouUnion = 0L
    var bgNotchPx = 0

    var handCoreMaxDiff = 0
    var changedHandCorePx = 0
    var handEatenBoundaryPx = 0
    var handOverlapPx = 0
    var handBoundarySpikesPx = 0
    var shadowLumaSum = 0.0; var shadowCnt = 0
    var localOpenLumaSum = 0.0; var localOpenCnt = 0
    var openPaperLumaSum = 0.0; var openPaperCnt = 0

    val edgeNx = FloatArray(4)
    val edgeNy = FloatArray(4)
    val quadCxImg = fullQuadPts.map { it.x }.average().toFloat()
    val quadCyImg = fullQuadPts.map { it.y }.average().toFloat()
    for (e in 0 until 4) {
      val a = fullQuadPts[e]
      val b = fullQuadPts[(e + 1) % 4]
      val edx = b.x - a.x
      val edy = b.y - a.y
      val elen = hypot(edx, edy).coerceAtLeast(1f)
      var nx = edy / elen
      var ny = -edx / elen
      val mx = (a.x + b.x) * 0.5f
      val my = (a.y + b.y) * 0.5f
      if ((mx - quadCxImg) * nx + (my - quadCyImg) * ny < 0f) {
        nx = -nx
        ny = -ny
      }
      edgeNx[e] = nx
      edgeNy[e] = ny
    }

    for (y in by0..by1) {
      val rowOff = y * w
      val hy = ((y * hmH) / h).coerceIn(0, hmH - 1)
      var xDen = h6 * bx0 + h7 * y + h8
      var xNum = h0 * bx0 + h1 * y + h2
      var yNum = h3 * bx0 + h4 * y + h5
      for (x in bx0..bx1) {
        val invW = 1.0 / (if (abs(xDen) > 1e-7) xDen else 1e-7)
        val fx = (xNum * invW).toFloat()
        val fy = (yNum * invW).toFloat()
        val qx = abs(fx - halfW) - boxW
        val qy = abs(fy - halfH) - boxH
        val sdPx = (hypot(max(qx, 0f), max(qy, 0f)) + min(max(qx, qy), 0f) - cornerR) * invFlatPerPx

        val idx = rowOff + x
        val handA = if (handMaskFull != null) (handMaskFull[idx].toInt() and 0xFF) else 0
        val oc = origPx[idx]
        val gc = genPx[idx]
        val mDiff = if (oc == gc) 0 else maxRgbDiff(oc, gc)

        // Finger core preservation & boundary check (strictly solid hand interior >= 250; 170..249 is outer rim)
        if (handA >= 250 && isHandCoreNeighbor(handMaskFull, idx, w, h, x, y, minAlpha = 248)) {
          if (sdPx <= 4.0f) handOverlapPx++
          if (mDiff > 0) {
            changedHandCorePx++
            if (mDiff > handCoreMaxDiff) handCoreMaxDiff = mDiff
            if (hmPx != null) {
              val hx = ((x * hmW) / w).coerceIn(0, hmW - 1)
              hmPx[hy * hmW + hx] = Color.argb(240, 239, 68, 68)
            }
          }
        } else if (handA >= 180) {
          val allowedDiff = max(26, ((255 - handA) / 255.0 * 195.0 + 14.0).roundToInt())
          if (mDiff > allowedDiff && sdPx <= 2.0f) {
            handEatenBoundaryPx++
          }
        } else if (handA < 32) {
          // Check A inside ROI outside (quad + 3 px)
          if (sdPx > 3.0f) {
            outsideChecked++
            if (mDiff > 1) {
              outsideChangedPx++
              if (mDiff > outsideMaxDiff) outsideMaxDiff = mDiff
              if (hmPx != null) {
                val hx = ((x * hmW) / w).coerceIn(0, hmW - 1)
                hmPx[hy * hmW + hx] = Color.argb(235, 255, max(20, 210 - min(190, mDiff * 3)), 32)
              }
            }
          }

          // Check B ghost band [1.9 .. 9.5 px] outside quad
          if (sdPx in 1.9f..9.5f) {
            ghostRingChecked++
            if (mDiff > 4) ghostRingModPx++
            if (bgCnt >= 32 && bgMedLuma < 175.0) {
              val gr = (gc ushr 16) and 0xFF; val gg = (gc ushr 8) and 0xFF; val gb = gc and 0xFF
              val gL = 0.299 * gr + 0.587 * gg + 0.114 * gb
              val spread = max(gr, max(gg, gb)) - min(gr, min(gg, gb))
              if (gL >= bgMedLuma + 50.0 && gL >= paperMedLuma - 34.0 && spread <= 24) {
                var continuousBrightWall = false
                if (mDiff <= 2) {
                  val dTop = abs(fy)
                  val dRight = abs(fW - fx)
                  val dBot = abs(fH - fy)
                  val dLeft = abs(fx)
                  val nearestEdge =
                    when (min(min(dTop, dBot), min(dLeft, dRight))) {
                      dTop -> 0
                      dRight -> 1
                      dBot -> 2
                      else -> 3
                    }
                  val nx = edgeNx[nearestEdge]
                  val ny = edgeNy[nearestEdge]
                  val o1x = (x + nx * 13f).roundToInt().coerceIn(0, w - 1)
                  val o1y = (y + ny * 13f).roundToInt().coerceIn(0, h - 1)
                  val o2x = (x + nx * 24f).roundToInt().coerceIn(0, w - 1)
                  val o2y = (y + ny * 24f).roundToInt().coerceIn(0, h - 1)
                  val c1 = origPx[o1y * w + o1x]
                  val c2 = origPx[o2y * w + o2x]
                  val r1 = (c1 ushr 16) and 0xFF; val g1 = (c1 ushr 8) and 0xFF; val b1 = c1 and 0xFF
                  val r2 = (c2 ushr 16) and 0xFF; val g2 = (c2 ushr 8) and 0xFF; val b2 = c2 and 0xFF
                  val l1 = 0.299 * r1 + 0.587 * g1 + 0.114 * b1
                  val l2 = 0.299 * r2 + 0.587 * g2 + 0.114 * b2
                  val sp1 = max(r1, max(g1, b1)) - min(r1, min(g1, b1))
                  val sp2 = max(r2, max(g2, b2)) - min(r2, min(g2, b2))
                  if (l1 >= gL - 22.0 && l2 >= gL - 26.0 && sp1 <= 28 && sp2 <= 28) {
                    continuousBrightWall = true
                  }
                }
                if (!continuousBrightWall) {
                  peekingSliverPx++
                }
              }
            }
          }

          // Check C IoU & perimeter background fragment check
          if (sdPx <= 12.0f) {
            val idealOn = sdPx <= 0.0f
            var actualOn: Boolean
            if (idealOn) {
              var bgHole = false
              val cMaskBroken = cardMaskFull != null && sdPx <= -1.8f && (cardMaskFull[idx].toInt() and 0xFF) < 110
              if (cMaskBroken) {
                bgHole = true
              } else if (sdPx >= -16.0f && sdPx <= -1.2f && paperBgDist >= 32.0) {
                val isAssetPaper = isAssetWhiteAt(assetFlatBgr, assetW, assetH, fx, fy)
                if (isAssetPaper) {
                  val gr = (gc ushr 16) and 0xFF; val gg = (gc ushr 8) and 0xFF; val gb = gc and 0xFF
                  val dBg = colorDist(gr, gg, gb, bgMedR, bgMedG, bgMedB)
                  val dPap = colorDist(gr, gg, gb, paperMedR, paperMedG, paperMedB)
                  val gL = 0.299 * gr + 0.587 * gg + 0.114 * gb
                  if (dBg < dPap * 0.58 && dPap > 40.0 && abs(gL - paperMedLuma) > 36.0) {
                    bgHole = true
                  }
                }
              }
              if (bgHole) bgNotchPx++
              actualOn = !bgHole
            } else {
              // Outside ideal outline (> 1.6px bevel allowance): any modified/spilled card pixel expands union!
              actualOn =
                (sdPx > 1.7f && mDiff > 10) ||
                  (cardMaskFull != null && sdPx > 1.8f && (cardMaskFull[idx].toInt() and 0xFF) >= 128)
            }
            if (idealOn && actualOn) iouInter++
            if (idealOn || actualOn) iouUnion++
          }

          // Finger boundary collar & subtle contact shadow check inside quad
          if (sdPx <= -2.5f && handMaskFull != null) {
            val gr = (gc ushr 16) and 0xFF; val gg = (gc ushr 8) and 0xFF; val gb = gc and 0xFF
            val gL = 0.299 * gr + 0.587 * gg + 0.114 * gb
            val distNear = isWithinHandDistance(handMaskFull, w, h, x, y, 3)
            if (distNear) {
              if (gL > paperMedLuma + 22.0) handBoundarySpikesPx++
              val dOrigGen = maxRgbDiff(oc, gc)
              if (gL < paperMedLuma * 0.35 &&
                dOrigGen > 45 &&
                isAssetWhiteAt(assetFlatBgr, assetW, assetH, fx, fy) &&
                !hasAssetDarkInkNear(assetFlatBgr, assetW, assetH, fx, fy, radiusPx = 3)
              ) {
                handBoundarySpikesPx++
              }
            } else if ((x and 1) == 0 && (y and 1) == 0) {
              val inShadowCollar = isWithinHandDistance(handMaskFull, w, h, x, y, 6)
              if (inShadowCollar && isAssetWhiteAt(assetFlatBgr, assetW, assetH, fx, fy)) {
                shadowLumaSum += gL; shadowCnt++
              } else if (isAssetWhiteAt(assetFlatBgr, assetW, assetH, fx, fy)) {
                if (isWithinHandDistance(handMaskFull, w, h, x, y, 24)) {
                  localOpenLumaSum += gL; localOpenCnt++
                }
                openPaperLumaSum += gL; openPaperCnt++
              }
            }
          }
        }

        xNum += h0; yNum += h3; xDen += h6
      }
    }

    val outsideChangedPct = if (outsideChecked > 0) outsideChangedPx * 100.0 / outsideChecked else 0.0
    val checkAPassed = outsideChangedPx <= max(8L, (outsideChecked * 0.00025).roundToInt().toLong())
    val checkAScore =
      if (outsideChangedPx == 0L) 100
      else if (checkAPassed) (100.0 - outsideChangedPct * 200.0).roundToInt().coerceIn(92, 99)
      else (80.0 - outsideChangedPct * 260.0 - min(45.0, outsideMaxDiff * 0.3)).roundToInt().coerceIn(0, 60)

    val checkA = RealismCheckItem(
      id = RealismCheckId.UNTOUCHED_OUTSIDE,
      passed = checkAPassed,
      score = checkAScore,
      metricText = "${"%.3f".format(outsideChangedPct)}% ($outsideChangedPx px)",
      reason =
        if (checkAPassed) "Outside pixels untouched (${"%.3f".format(outsideChangedPct)}%)"
        else "Modified $outsideChangedPx px (${"%.2f".format(outsideChangedPct)}%, maxDiff=$outsideMaxDiff) outside quad",
    )

    val ghostBandPct = if (ghostRingChecked >= 64) ghostRingModPx * 100.0 / ghostRingChecked else 0.0
    val peekingSliverPct = if (ghostRingChecked >= 64) peekingSliverPx * 100.0 / ghostRingChecked else 0.0
    val outlineIoU = if (iouUnion > 0L) iouInter.toDouble() / iouUnion.toDouble() else 1.0
    val notchLimit = max(8, (iouUnion * 0.0022).roundToInt())
    val checkCPassed = outlineIoU >= MagicPipelineConstants.REVIEW_OUTLINE_IOU_MIN && bgNotchPx <= notchLimit
    val checkCScore =
      if (checkCPassed) (100.0 - (1.0 - outlineIoU) * 400.0).roundToInt().coerceIn(94, 100)
      else (60.0 - (1.0 - outlineIoU) * 1800.0 - min(40.0, bgNotchPx * 0.5)).roundToInt().coerceIn(0, 56)

    val checkC = RealismCheckItem(
      id = RealismCheckId.OUTLINE,
      passed = checkCPassed,
      score = checkCScore,
      metricText = "IoU ${"%.4f".format(outlineIoU)} · notch ${bgNotchPx}px",
      reason =
        when {
          bgNotchPx > notchLimit -> "Background notch/fragment inside outline ($bgNotchPx px)"
          outlineIoU < MagicPipelineConstants.REVIEW_OUTLINE_IOU_MIN -> "Outline IoU ${"%.4f".format(outlineIoU)} < ${MagicPipelineConstants.REVIEW_OUTLINE_IOU_MIN}"
          else -> "Clean rounded outline (IoU ${"%.4f".format(outlineIoU)})"
        },
    )

    val (checkG, sharpnessRatio) = evaluateCheckGSharpness(origPx, genPx, w, h, fullQuadPts, handMaskFull)

    val shadowDrop =
      if (shadowCnt >= 16 && localOpenCnt >= 24) {
        (localOpenLumaSum / localOpenCnt) - (shadowLumaSum / shadowCnt)
      } else if (shadowCnt >= 16 && openPaperCnt >= 32) {
        (openPaperLumaSum / openPaperCnt) - (shadowLumaSum / shadowCnt)
      } else 1.5

    val heatmapBitmap =
      if (hmPx != null) {
        Bitmap.createBitmap(hmW, hmH, Bitmap.Config.ARGB_8888).apply {
          setPixels(hmPx, 0, hmW, 0, 0, hmW, hmH)
        }
      } else null

    return SpatialBundle(
      checkA = checkA,
      outsideChangedPct = outsideChangedPct,
      heatmapBitmap = heatmapBitmap,
      ghostBandPct = ghostBandPct,
      peekingSliverPct = peekingSliverPct,
      checkC = checkC,
      outlineIoU = outlineIoU,
      checkG = checkG,
      sharpnessRatio = sharpnessRatio,
      handCoreMaxDiff = handCoreMaxDiff,
      changedHandCorePx = changedHandCorePx,
      handEatenBoundaryPx = handEatenBoundaryPx,
      handBoundarySpikesPx = handBoundarySpikesPx,
      handShadowDropLuma = shadowDrop,
      hasFingerOverlap = handOverlapPx >= 24,
    )
  }

  /**
   * Check G: compares 10%-90% transition width (px) between printed ink steps inside card face
   * and real outer card edges in original photo.
   */
  private fun evaluateCheckGSharpness(
    origPx: IntArray,
    genPx: IntArray,
    w: Int,
    h: Int,
    pts: Array<PointF2D>,
    handMaskFull: ByteArray?,
  ): Pair<RealismCheckItem, Double> {
    val outerWidths = ArrayList<Double>(48)
    val cX = pts.map { it.x }.average().toFloat()
    val cY = pts.map { it.y }.average().toFloat()

    // Measure 10%-90% transition width across top, left, right card edges in original photo
    for (side in intArrayOf(0, 1, 3)) {
      val a = pts[side]; val b = pts[(side + 1) % 4]
      val ex = b.x - a.x; val ey = b.y - a.y
      val len = hypot(ex, ey).coerceAtLeast(1f)
      var nx = ey / len; var ny = -ex / len
      val mx = (a.x + b.x) * 0.5f; val my = (a.y + b.y) * 0.5f
      if ((mx - cX) * nx + (my - cY) * ny < 0f) { nx = -nx; ny = -ny }

      for (k in 0 until 14) {
        val t = 0.16f + 0.68f * (k / 13f)
        val px = a.x + ex * t
        val py = a.y + ey * t
        val vals = DoubleArray(11)
        var skip = false
        for (s in -5..5) {
          val sx = (px + nx * s).roundToInt()
          val sy = (py + ny * s).roundToInt()
          if (sx < 1 || sx >= w - 1 || sy < 1 || sy >= h - 1) { skip = true; break }
          if (handMaskFull != null && (handMaskFull[sy * w + sx].toInt() and 0xFF) >= 32) { skip = true; break }
          val c = origPx[sy * w + sx]
          vals[s + 5] = 0.299 * ((c ushr 16) and 0xFF) + 0.587 * ((c ushr 8) and 0xFF) + 0.114 * (c and 0xFF)
        }
        if (skip) continue
        val w1090 = measure1090Width(vals)
        if (w1090 != null) outerWidths.add(w1090)
      }
    }

    // Measure 10%-90% transition width across strong ink edges inside card center in generated photo
    val inkWidths = ArrayList<Double>(64)
    val ix0 = (min(pts[0].x, pts[3].x) + (pts[1].x - pts[0].x) * 0.10f).roundToInt().coerceIn(8, w - 9)
    val ix1 = (max(pts[1].x, pts[2].x) - (pts[1].x - pts[0].x) * 0.10f).roundToInt().coerceIn(ix0 + 1, w - 9)
    val iy0 = (min(pts[0].y, pts[1].y) + (pts[3].y - pts[0].y) * 0.08f).roundToInt().coerceIn(8, h - 9)
    val iy1 = (max(pts[3].y, pts[2].y) - (pts[3].y - pts[0].y) * 0.22f).roundToInt().coerceIn(iy0 + 1, h - 9)
    val yStep = max(4, (iy1 - iy0) / 36)
    val scanProfile = DoubleArray(11)

    var y = iy0
    while (y < iy1 && inkWidths.size < 96) {
      val row = y * w
      var x = ix0
      while (x < ix1 - 11) {
        if (handMaskFull != null && (handMaskFull[row + x].toInt() and 0xFF) >= 32) { x += 6; continue }
        val c0 = genPx[row + x]; val c3 = genPx[row + x + 3]
        val l0 = luma(c0); val l3 = luma(c3)
        if (abs(l0 - l3) >= 42.0) {
          val vJump = abs(luma(genPx[(y - 2) * w + x + 1]) - luma(genPx[(y + 2) * w + x + 1]))
          if (abs(l0 - l3) >= vJump * 1.15) {
            val startX = (x - 4).coerceAtLeast(1)
            var skip = false
            for (k in 0 until 11) {
              val sx = (startX + k).coerceAtMost(w - 1)
              if (handMaskFull != null && (handMaskFull[row + sx].toInt() and 0xFF) >= 32) { skip = true; break }
              scanProfile[k] = luma(genPx[row + sx])
            }
            if (!skip) {
              val w1090 = measure1090Width(scanProfile)
              if (w1090 != null) {
                inkWidths.add(w1090)
                x += 12
                continue
              }
            }
          }
        }
        x += 2
      }
      y += yStep
    }

    val outerMed = if (outerWidths.size >= 4) outerWidths.sorted()[outerWidths.size / 2] else 2.0
    val inkMed = if (inkWidths.size >= 4) inkWidths.sorted()[inkWidths.size / 2] else outerMed
    val ratio = inkMed / outerMed.coerceAtLeast(0.8)
    val passed = ratio in 0.52..1.90
    val score =
      if (passed) (100.0 - abs(ratio - 1.0) * 35.0).roundToInt().coerceIn(85, 100)
      else (72.0 - abs(ratio - 1.0) * 40.0).roundToInt().coerceIn(30, 78)

    return RealismCheckItem(
      id = RealismCheckId.SHARPNESS,
      passed = passed,
      score = score,
      metricText = "ratio ${"%.2f".format(ratio)} (${"%.1f".format(inkMed)}/${"%.1f".format(outerMed)}px)",
      reason =
        if (passed) "Ink edge softness matches lens sharpness"
        else "Ink/card edge width ratio ${"%.2f".format(ratio)} out of range",
    ) to ratio
  }

  private fun measure1090Width(vals: DoubleArray): Double? {
    val startAvg = (vals[0] + vals[1] + vals[2]) / 3.0
    val endAvg = (vals[8] + vals[9] + vals[10]) / 3.0
    val step = abs(startAvg - endAvg)
    if (step < 32.0) return null
    val low = min(startAvg, endAvg)
    val high = max(startAvg, endAvg)
    var minVal = Double.MAX_VALUE
    var maxVal = -Double.MAX_VALUE
    for (v in vals) {
      if (v < minVal) minVal = v
      if (v > maxVal) maxVal = v
    }
    if (minVal < low - step * 0.18 || maxVal > high + step * 0.18) return null
    val t10 = low + step * 0.10
    val t90 = low + step * 0.90
    val rising = endAvg > startAvg
    var p10: Double? = null
    var p90: Double? = null
    for (i in 0 until vals.size - 1) {
      val v0 = vals[i]; val v1 = vals[i + 1]
      if (rising) {
        if (p10 == null && v0 <= t10 && v1 >= t10 && abs(v1 - v0) > 1e-3) p10 = i + (t10 - v0) / (v1 - v0)
        if (v0 <= t90 && v1 >= t90 && abs(v1 - v0) > 1e-3) p90 = i + (t90 - v0) / (v1 - v0)
      } else {
        if (p90 == null && v0 >= t90 && v1 <= t90 && abs(v1 - v0) > 1e-3) p90 = i + (v0 - t90) / (v0 - v1)
        if (v0 >= t10 && v1 <= t10 && abs(v1 - v0) > 1e-3) p10 = i + (v0 - t10) / (v0 - v1)
      }
    }
    if (p10 == null || p90 == null) return null
    val d = abs(p90 - p10)
    return if (d in 0.5..7.5) d else null
  }

  private fun buildFullImageHandMask(
    origPx: IntArray,
    w: Int,
    h: Int,
    quad: DetectedCardQuad,
    roiRect: AndroidRect?,
    handMaskRoi: ByteArray?,
  ): ByteArray? {
    if (roiRect != null && handMaskRoi != null && handMaskRoi.size == roiRect.width() * roiRect.height()) {
      val rw = roiRect.width()
      val rh = roiRect.height()
      var any = false
      for (b in handMaskRoi) {
        if ((b.toInt() and 0xFF) >= 32) { any = true; break }
      }
      if (!any) {
        // Segmenter ran on the ROI and found zero overlapping fingers; do not run unseeded interior fallback
        return null
      }
      val out = ByteArray(w * h)
      for (ry in 0 until rh) {
        val fy = roiRect.top + ry
        if (fy !in 0 until h) continue
        val dstOff = fy * w + roiRect.left
        val srcOff = ry * rw
        val copyLen = min(rw, w - roiRect.left)
        if (roiRect.left >= 0 && copyLen > 0) {
          System.arraycopy(handMaskRoi, srcOff, out, dstOff, copyLen)
        }
      }
      return out
    }
    // Fallback quick exterior-connected skin detection inside ROI only if caller passed no hand mask
    val rect = BlankCardProcessor.computeRoiBounds(w, h, quad)
    val rw = rect.width(); val rh = rect.height()
    if (rw <= 0 || rh <= 0) return null
    val fullQuadPts = listOf(
      PointF2D(quad.topLeft.x * w, quad.topLeft.y * h),
      PointF2D(quad.topRight.x * w, quad.topRight.y * h),
      PointF2D(quad.bottomRight.x * w, quad.bottomRight.y * h),
      PointF2D(quad.bottomLeft.x * w, quad.bottomLeft.y * h),
    )
    fun inQuadPoly(px: Float, py: Float): Boolean {
      var pos = 0; var neg = 0
      for (i in 0 until 4) {
        val a = fullQuadPts[i]; val b = fullQuadPts[(i + 1) % 4]
        val cross = (b.x - a.x) * (py - a.y) - (b.y - a.y) * (px - a.x)
        if (cross >= 0f) pos++ else neg++
      }
      return pos == 4 || neg == 4
    }
    val rn = rw * rh
    val cand = BooleanArray(rn)
    val visited = BooleanArray(rn)
    val queue = IntArray(rn)
    var tail = 0
    for (ry in 0 until rh) {
      val fy = rect.top + ry
      for (rx in 0 until rw) {
        val fx = rect.left + rx
        val c = origPx[fy * w + fx]
        val r = (c ushr 16) and 0xFF; val g = (c ushr 8) and 0xFF; val b = c and 0xFF
        val luma = 0.299 * r + 0.587 * g + 0.114 * b
        val cb = 128.0 - 0.168736 * r - 0.331264 * g + 0.5 * b
        val cr = 128.0 + 0.5 * r - 0.418688 * g - 0.081312 * b
        val spread = max(r, max(g, b)) - min(r, min(g, b))
        val notWhitePaper = !(luma >= 180.0 && spread <= 40)
        if (notWhitePaper && luma >= 40.0 && (r - b) >= 16 && (r - g) >= 2 && cb in 76.0..129.0 && cr in 134.0..178.0) {
          val rIdx = ry * rw + rx
          cand[rIdx] = true
          if (!inQuadPoly(fx + 0.5f, fy + 0.5f)) {
            visited[rIdx] = true
            queue[tail++] = rIdx
          }
        }
      }
    }
    var head = 0
    while (head < tail) {
      val cur = queue[head++]
      val cx = cur % rw; val cy = cur / rw
      for (dy in -1..1) {
        val ny = cy + dy
        if (ny !in 0 until rh) continue
        val nRow = ny * rw
        for (dx in -1..1) {
          if (dx == 0 && dy == 0) continue
          val nx = cx + dx
          if (nx in 0 until rw) {
            val nIdx = nRow + nx
            if (cand[nIdx] && !visited[nIdx]) {
              visited[nIdx] = true
              queue[tail++] = nIdx
            }
          }
        }
      }
    }
    if (tail < 24) return null
    val out = ByteArray(w * h)
    for (ry in 0 until rh) {
      val fy = rect.top + ry
      val dstRow = fy * w + rect.left
      val srcRow = ry * rw
      for (rx in 0 until rw) {
        if (visited[srcRow + rx]) out[dstRow + rx] = 255.toByte()
      }
    }
    return out
  }

  private fun expandCardMaskToFullIfMatches(
    w: Int,
    h: Int,
    roiRect: AndroidRect?,
    cardMaskRoi: ByteArray?,
  ): ByteArray? {
    if (roiRect == null || cardMaskRoi == null || cardMaskRoi.size != roiRect.width() * roiRect.height()) return null
    val out = ByteArray(w * h)
    val rw = roiRect.width(); val rh = roiRect.height()
    for (ry in 0 until rh) {
      val fy = roiRect.top + ry
      if (fy !in 0 until h) continue
      if (roiRect.left >= 0 && roiRect.left + rw <= w) {
        System.arraycopy(cardMaskRoi, ry * rw, out, fy * w + roiRect.left, rw)
      }
    }
    return out
  }

  private fun isAssetWhiteAt(
    assetFlatBgr: ByteArray?,
    assetW: Int,
    assetH: Int,
    fx: Float,
    fy: Float,
  ): Boolean {
    if (assetFlatBgr == null || assetW <= 0 || assetH <= 0) return true
    val sx = ((fx / RealismFlatChecks.FLAT_W) * assetW).toInt().coerceIn(0, assetW - 1)
    val sy = ((fy / RealismFlatChecks.FLAT_H) * assetH).toInt().coerceIn(0, assetH - 1)
    val p = (sy * assetW + sx) * 3
    return min(assetFlatBgr[p].toInt() and 0xFF, min(assetFlatBgr[p + 1].toInt() and 0xFF, assetFlatBgr[p + 2].toInt() and 0xFF)) >= 235
  }

  private fun hasAssetDarkInkNear(
    assetFlatBgr: ByteArray?,
    assetW: Int,
    assetH: Int,
    fx: Float,
    fy: Float,
    radiusPx: Int = 3,
  ): Boolean {
    if (assetFlatBgr == null || assetW <= 0 || assetH <= 0) return false
    val cx = ((fx / RealismFlatChecks.FLAT_W) * assetW).toInt().coerceIn(0, assetW - 1)
    val cy = ((fy / RealismFlatChecks.FLAT_H) * assetH).toInt().coerceIn(0, assetH - 1)
    val y0 = (cy - radiusPx).coerceAtLeast(0)
    val y1 = (cy + radiusPx).coerceAtMost(assetH - 1)
    val x0 = (cx - radiusPx).coerceAtLeast(0)
    val x1 = (cx + radiusPx).coerceAtMost(assetW - 1)
    for (sy in y0..y1) {
      val row = sy * assetW
      for (sx in x0..x1) {
        val p = (row + sx) * 3
        val b = assetFlatBgr[p].toInt() and 0xFF
        val g = assetFlatBgr[p + 1].toInt() and 0xFF
        val r = assetFlatBgr[p + 2].toInt() and 0xFF
        val luma = 0.299 * r + 0.587 * g + 0.114 * b
        if (luma < 175.0) return true
      }
    }
    return false
  }

  private fun isHandCoreNeighbor(
    mask: ByteArray?,
    idx: Int,
    w: Int,
    h: Int,
    x: Int,
    y: Int,
    minAlpha: Int = 248,
  ): Boolean {
    if (mask == null || x <= 0 || x >= w - 1 || y <= 0 || y >= h - 1) return false
    return (mask[idx - 1].toInt() and 0xFF) >= minAlpha &&
      (mask[idx + 1].toInt() and 0xFF) >= minAlpha &&
      (mask[idx - w].toInt() and 0xFF) >= minAlpha &&
      (mask[idx + w].toInt() and 0xFF) >= minAlpha
  }

  private fun isWithinHandDistance(mask: ByteArray, w: Int, h: Int, x: Int, y: Int, radius: Int): Boolean {
    val x0 = max(0, x - radius); val x1 = min(w - 1, x + radius)
    val y0 = max(0, y - radius); val y1 = min(h - 1, y + radius)
    for (yy in y0..y1 step 2) {
      val row = yy * w
      for (xx in x0..x1 step 2) {
        if ((mask[row + xx].toInt() and 0xFF) >= 128) return true
      }
    }
    return false
  }

  private fun maxRgbDiff(c1: Int, c2: Int): Int {
    val dr = abs(((c1 ushr 16) and 0xFF) - ((c2 ushr 16) and 0xFF))
    val dg = abs(((c1 ushr 8) and 0xFF) - ((c2 ushr 8) and 0xFF))
    val db = abs((c1 and 0xFF) - (c2 and 0xFF))
    return max(dr, max(dg, db))
  }

  private fun colorDist(r1: Int, g1: Int, b1: Int, r2: Int, g2: Int, b2: Int): Double =
    sqrt(((r1 - r2) * (r1 - r2) + (g1 - g2) * (g1 - g2) + (b1 - b2) * (b1 - b2)).toDouble())

  private fun luma(argb: Int): Double =
    0.299 * ((argb ushr 16) and 0xFF) + 0.587 * ((argb ushr 8) and 0xFF) + 0.114 * (argb and 0xFF)

  private fun quadArea(q: DetectedCardQuad): Double {
    val x0 = q.topLeft.x.toDouble(); val y0 = q.topLeft.y.toDouble()
    val x1 = q.topRight.x.toDouble(); val y1 = q.topRight.y.toDouble()
    val x2 = q.bottomRight.x.toDouble(); val y2 = q.bottomRight.y.toDouble()
    val x3 = q.bottomLeft.x.toDouble(); val y3 = q.bottomLeft.y.toDouble()
    return 0.5 * abs((x0 * y1 - x1 * y0) + (x1 * y2 - x2 * y1) + (x2 * y3 - x3 * y2) + (x3 * y0 - x0 * y3))
  }
}
