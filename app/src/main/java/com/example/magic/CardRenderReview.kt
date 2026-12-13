package com.example.magic

import android.graphics.Bitmap
import android.graphics.Color
import com.example.model.DetectedCardQuad
import com.example.model.PointF2D
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Automatic quality review gate for both Blank White Card and Joker modes.
 * Runs in < 200 ms on ROI buffers and blocks bad outputs from saving, displaying, or publishing.
 */
object CardRenderReview {

  data class ReviewMetrics(
    val passed: Boolean,
    val outsideQuadGhostPixels: Int,
    val outsideQuadMaxDiff: Int,
    val outlineIoU: Double,
    val faceAreaPx: Double,
    val realQuadAreaPx: Double,
    val faceToRealQuadAreaRatio: Double,
    val edgeNotchOrBgFragmentPx: Int,
    val faceComplete: Boolean,
    val residueRatio: Double,
    val marginInteriorColorDelta: Double,
    val changedHandCorePixels: Int,
    val unprotectedSkinChangedPixels: Int,
    val failureReasons: List<String>,
    val outsideQuadDiff8Bit: ByteArray,
    val diffW: Int,
    val diffH: Int,
    val reviewMs: Long,
  ) {
    val primaryFailure: String? get() = failureReasons.firstOrNull()
  }

  /**
   * Evaluates every visual & geometric invariant inside ROI space.
   */
  fun evaluateRoi(
    origRoiBgr: ByteArray,
    outRoiBgr: ByteArray,
    idealCardMask: ByteArray,
    outerBevelMask: ByteArray,
    renderedCardMask: ByteArray,
    handMask: ByteArray?,
    roiW: Int,
    roiH: Int,
    localQuad: DetectedCardQuad,
    realRefQuad: DetectedCardQuad,
    printedFlatBgr: ByteArray,
    realFlatBgr: ByteArray,
    flatW: Int,
    flatH: Int,
    isJokerMode: Boolean,
    dilatedJokerArtFlatMask: ByteArray? = null,
    handValidationOverride: HandPreservationValidator.HandValidationResult? = null,
    inkPresenceRatioInFlat: Double = 1.0,
    cleanInkFlatBgr: ByteArray? = null,
    allowWideReconstructedRatio: Boolean = false,
  ): ReviewMetrics {
    val t0Ns = System.nanoTime()
    val n = roiW * roiH
    val reasons = ArrayList<String>(4)
    val diff8Bit = ByteArray(n)

    // 1) Outside-quad ghost pixel check (strictly > 1.5px outside finalQuad / outerBevelMask == 0)
    var outsideGhostPx = 0
    var outsideMaxDiff = 0
    for (i in 0 until n) {
      val outBevel = outerBevelMask[i].toInt() and 0xFF
      if (outBevel == 0) {
        val p = i * 3
        val db = abs((origRoiBgr[p].toInt() and 0xFF) - (outRoiBgr[p].toInt() and 0xFF))
        val dg = abs((origRoiBgr[p + 1].toInt() and 0xFF) - (outRoiBgr[p + 1].toInt() and 0xFF))
        val dr = abs((origRoiBgr[p + 2].toInt() and 0xFF) - (outRoiBgr[p + 2].toInt() and 0xFF))
        val m = max(db, max(dg, dr))
        if (m > 0) {
          diff8Bit[i] = min(255, m * 8).toByte()
        }
        if (m > 2) {
          outsideGhostPx++
          if (m > outsideMaxDiff) outsideMaxDiff = m
        }
      }
    }
    if (outsideGhostPx > 0) {
      reasons.add("Outside-quad ghost pixels=$outsideGhostPx (maxDiff=$outsideMaxDiff)")
    }

    // 2) Outline IoU vs ideal analytical quad mask (excluding foreground hand pixels)
    var inter = 0
    var union = 0
    for (i in 0 until n) {
      val hA = if (handMask != null) (handMask[i].toInt() and 0xFF) else 0
      if (hA >= 192) continue
      val idealOn = (idealCardMask[i].toInt() and 0xFF) >= 128
      val renOn = (renderedCardMask[i].toInt() and 0xFF) >= 128
      if (idealOn && renOn) inter++
      if (idealOn || renOn) union++
    }
    val iou = if (union > 0) inter.toDouble() / union.toDouble() else 0.0
    if (iou < MagicPipelineConstants.REVIEW_OUTLINE_IOU_MIN) {
      reasons.add("Outline IoU ${"%.4f".format(iou)} < ${MagicPipelineConstants.REVIEW_OUTLINE_IOU_MIN}")
    }

    // 3) Face area vs real detected quad area (wider tolerance only when card edges were extrapolated)
    val faceAreaPx = quadAreaPx(localQuad)
    val realQuadAreaPx = quadAreaPx(realRefQuad).coerceAtLeast(1.0)
    val areaRatio = faceAreaPx / realQuadAreaPx
    val minRatio = if (allowWideReconstructedRatio) 0.55 else 0.90
    val maxRatio = if (allowWideReconstructedRatio) 1.10 else MagicPipelineConstants.REVIEW_FACE_REAL_AREA_MAX
    if (areaRatio > maxRatio || areaRatio < minRatio) {
      reasons.add("Face/real quad area ratio ${"%.3f".format(areaRatio)} out of [${"%.2f".format(minRatio)}..${"%.2f".format(maxRatio)}]")
    }

    // 4) Hand & finger preservation check
    val handRes =
      handValidationOverride ?: HandPreservationValidator.validateHandPreservationPure(
        origRoiBgr = origRoiBgr,
        outRoiBgr = outRoiBgr,
        handMask = handMask,
        cardMask = idealCardMask,
        outerMask = outerBevelMask,
        roiW = roiW,
        roiH = roiH,
      )
    if (!handRes.passed) {
      reasons.add(handRes.failureReason ?: "Hand/finger modification detected")
    }

    // 5) Check Margin vs Interior color/brightness match, notches/bg fragments, residue, face completeness in flat space
    val flatMetrics =
      evaluateFlatSpaceMetrics(
        printedFlatBgr = printedFlatBgr,
        realFlatBgr = realFlatBgr,
        w = flatW,
        h = flatH,
        isJokerMode = isJokerMode,
        dilatedJokerArtMask = dilatedJokerArtFlatMask,
        cleanInkFlatBgr = cleanInkFlatBgr,
      )

    if (flatMetrics.edgeBgNotchPx > 0) {
      reasons.add("Edge notch/background fragment inside outline (${flatMetrics.edgeBgNotchPx} px)")
    }
    if (!flatMetrics.faceComplete || inkPresenceRatioInFlat < 0.002) {
      reasons.add("Generated face incomplete")
    }
    if (flatMetrics.residueRatio > MagicPipelineConstants.REVIEW_RESIDUE_MAX_RATIO) {
      reasons.add("Old-card residue ratio ${"%.4f".format(flatMetrics.residueRatio)} > ${MagicPipelineConstants.REVIEW_RESIDUE_MAX_RATIO}")
    }
    if (flatMetrics.marginInteriorDelta > MagicPipelineConstants.REVIEW_MARGIN_INTERIOR_MAX_COLOR_DELTA) {
      reasons.add(
        "Margin vs interior delta ${"%.1f".format(flatMetrics.marginInteriorDelta)} > ${MagicPipelineConstants.REVIEW_MARGIN_INTERIOR_MAX_COLOR_DELTA}",
      )
    }

    val reviewMs = ((System.nanoTime() - t0Ns) / 1_000_000L).coerceAtLeast(1L)
    return ReviewMetrics(
      passed = reasons.isEmpty(),
      outsideQuadGhostPixels = outsideGhostPx,
      outsideQuadMaxDiff = outsideMaxDiff,
      outlineIoU = iou,
      faceAreaPx = faceAreaPx,
      realQuadAreaPx = realQuadAreaPx,
      faceToRealQuadAreaRatio = areaRatio,
      edgeNotchOrBgFragmentPx = flatMetrics.edgeBgNotchPx,
      faceComplete = flatMetrics.faceComplete && inkPresenceRatioInFlat >= 0.002,
      residueRatio = flatMetrics.residueRatio,
      marginInteriorColorDelta = flatMetrics.marginInteriorDelta,
      changedHandCorePixels = handRes.changedCorePixels,
      unprotectedSkinChangedPixels = handRes.unprotectedSkinChangedPixels,
      failureReasons = reasons,
      outsideQuadDiff8Bit = diff8Bit,
      diffW = roiW,
      diffH = roiH,
      reviewMs = reviewMs,
    )
  }

  private data class FlatEvalMetrics(
    val marginInteriorDelta: Double,
    val residueRatio: Double,
    val edgeBgNotchPx: Int,
    val faceComplete: Boolean,
  )

  private fun evaluateFlatSpaceMetrics(
    printedFlatBgr: ByteArray,
    realFlatBgr: ByteArray,
    w: Int,
    h: Int,
    isJokerMode: Boolean,
    dilatedJokerArtMask: ByteArray?,
    cleanInkFlatBgr: ByteArray? = null,
  ): FlatEvalMetrics {
    if (w < 32 || h < 32 || printedFlatBgr.size < w * h * 3 || realFlatBgr.size < w * h * 3) {
      return FlatEvalMetrics(0.0, 0.0, 0, true)
    }

    var margSumB = 0L; var margSumG = 0L; var margSumR = 0L; var margCnt = 0
    var intSumB = 0L; var intSumG = 0L; var intSumR = 0L; var intCnt = 0
    var inkPx = 0
    var artResHits = 0
    var artChecked = 0
    var darkNotchPx = 0

    val xRimMin = (w * 0.025f).roundToInt()
    val xRimMax = (w * 0.975f).roundToInt()
    val yRimMin = (h * 0.025f).roundToInt()
    val yRimMax = (h * 0.975f).roundToInt()

    val xIntMin = (w * 0.14f).roundToInt()
    val xIntMax = (w * 0.86f).roundToInt()
    val yIntMin = (h * 0.14f).roundToInt()
    val yIntMax = (h * 0.86f).roundToInt()

    val xMargIn0 = (w * 0.035f).roundToInt()
    val xMargIn1 = (w * 0.965f).roundToInt()
    val xMargOut0 = (w * 0.08f).roundToInt()
    val xMargOut1 = (w * 0.92f).roundToInt()
    val yMargIn0 = (h * 0.035f).roundToInt()
    val yMargIn1 = (h * 0.965f).roundToInt()
    val yMargOut0 = (h * 0.08f).roundToInt()
    val yMargOut1 = (h * 0.92f).roundToInt()

    var realInsetDarkPx = 0
    var realInsetSamples = 0
    var realLeftLumaSum = 0L; var realLeftCnt = 0
    var realRightLumaSum = 0L; var realRightCnt = 0

    // Step by 2 in flat space -> super fast (~3 ms), deterministic coverage
    for (y in 2 until h - 2 step 2) {
      val row = y * w
      val inRimY = y < yRimMin || y > yRimMax
      val inIntY = y in yIntMin..yIntMax
      val inSafeBorderY = y in yMargIn0..yMargIn1 && (y < yMargOut0 || y > yMargOut1)
      for (x in 2 until w - 2 step 2) {
        val idx = row + x
        val p = idx * 3
        val pb = printedFlatBgr[p].toInt() and 0xFF
        val pg = printedFlatBgr[p + 1].toInt() and 0xFF
        val pr = printedFlatBgr[p + 2].toInt() and 0xFF
        val luma = 0.299 * pr + 0.587 * pg + 0.114 * pb
        val spread = max(pr, max(pg, pb)) - min(pr, min(pg, pb))

        if (luma < 175.0 || spread > 28) inkPx++

        val isAssetPaper =
          if (cleanInkFlatBgr != null && cleanInkFlatBgr.size >= w * h * 3) {
            val ib = cleanInkFlatBgr[p].toInt() and 0xFF
            val ig = cleanInkFlatBgr[p + 1].toInt() and 0xFF
            val ir = cleanInkFlatBgr[p + 2].toInt() and 0xFF
            min(ib, min(ig, ir)) >= 242
          } else {
            luma >= 145.0 && spread <= 24
          }

        val inRimX = x < xRimMin || x > xRimMax
        val isMarginRing = (inRimX || inRimY) && x >= 4 && x < w - 4 && y >= 4 && y < h - 4
        if (isMarginRing) {
          if (luma < 42.0 && spread > 36) darkNotchPx++
          if (luma >= 75.0 && spread <= 48 && isAssetPaper) {
            margSumB += pb; margSumG += pg; margSumR += pr; margCnt++
          }
        } else if (inIntY && x in xIntMin..xIntMax) {
          if (luma >= 75.0 && spread <= 48 && isAssetPaper) {
            intSumB += pb; intSumG += pg; intSumR += pr; intCnt++
          }
        }

        val inSafeBorderX = x in xMargIn0..xMargIn1 && (x < xMargOut0 || x > xMargOut1)
        if (inSafeBorderX || inSafeBorderY) {
          val rb = realFlatBgr[p].toInt() and 0xFF
          val rg = realFlatBgr[p + 1].toInt() and 0xFF
          val rr = realFlatBgr[p + 2].toInt() and 0xFF
          val cb = 128f - 0.168736f * rr - 0.331264f * rg + 0.5f * rb
          val cr = 128f + 0.5f * rr - 0.418688f * rg - 0.081312f * rb
          val isSkin = rr >= rb + 16 && cb in 74f..131f && cr in 132f..182f
          if (!isSkin) {
            val rLuma = (299 * rr + 587 * rg + 114 * rb) / 1000
            realInsetSamples++
            if (rLuma < 42) realInsetDarkPx++
            if (x < w / 2) { realLeftLumaSum += rLuma; realLeftCnt++ }
            else { realRightLumaSum += rLuma; realRightCnt++ }
          }
        }

        if (isJokerMode && dilatedJokerArtMask != null && idx < dilatedJokerArtMask.size) {
          val isArt = (dilatedJokerArtMask[idx].toInt() and 0xFF) >= 128
          if (isArt && luma >= 120.0 && spread <= 28) {
            artChecked++
            val rb = realFlatBgr[p].toInt() and 0xFF
            val rg = realFlatBgr[p + 1].toInt() and 0xFF
            val rr = realFlatBgr[p + 2].toInt() and 0xFF
            val realLuma = 0.299 * rr + 0.587 * rg + 0.114 * rb
            val realSpread = max(rr, max(rg, rb)) - min(rr, min(rg, rb))
            // If real pixel is colored/dark Joker ink and output STILL looks like real Joker ink close to original while printed white
            val dOutToReal = abs(pb - rb) + abs(pg - rg) + abs(pr - rr)
            if ((realLuma < luma - 35.0 || realSpread > 35) && dOutToReal < 18) {
              artResHits++
            }
          }
        }
      }
    }

    val delta =
      if (margCnt >= 16 && intCnt >= 16) {
        val db = (margSumB.toDouble() / margCnt) - (intSumB.toDouble() / intCnt)
        val dg = (margSumG.toDouble() / margCnt) - (intSumG.toDouble() / intCnt)
        val dr = (margSumR.toDouble() / margCnt) - (intSumR.toDouble() / intCnt)
        sqrt(db * db + dg * dg + dr * dr)
      } else {
        0.0
      }

    // If unmasked card inset border has large half-to-half luminance chasm (> 95) and significant
    // pitch-dark non-paper region (> 20%), the quad is overlapping background rather than card paper.
    val borderHalfSplitDark =
      if (realLeftCnt >= 20 && realRightCnt >= 20 && realInsetSamples >= 40) {
        val mL = realLeftLumaSum.toDouble() / realLeftCnt
        val mR = realRightLumaSum.toDouble() / realRightCnt
        abs(mL - mR) > 95.0 && realInsetDarkPx > (realInsetSamples * 0.20)
      } else {
        false
      }

    val sampledTotal = ((w / 2) * (h / 2)).coerceAtLeast(1)
    val residueRatio = if (artChecked >= 32) artResHits.toDouble() / artChecked.toDouble() else 0.0
    val faceComplete = inkPx >= (sampledTotal * 0.004).roundToInt().coerceAtLeast(12)
    val notchOverflow =
      when {
        darkNotchPx > max(6, (sampledTotal * 0.003).roundToInt()) -> darkNotchPx
        borderHalfSplitDark -> realInsetDarkPx
        else -> 0
      }

    return FlatEvalMetrics(
      marginInteriorDelta = delta,
      residueRatio = residueRatio,
      edgeBgNotchPx = notchOverflow,
      faceComplete = faceComplete,
    )
  }

  fun diff8BitToBitmap(diffBytes: ByteArray, w: Int, h: Int): Bitmap {
    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    val px = IntArray(w * h)
    for (i in 0 until min(diffBytes.size, px.size)) {
      val v = diffBytes[i].toInt() and 0xFF
      px[i] = if (v == 0) Color.BLACK else Color.rgb(v, v / 3, 0)
    }
    bmp.setPixels(px, 0, w, 0, 0, w, h)
    return bmp
  }

  private fun quadAreaPx(q: DetectedCardQuad): Double {
    val x0 = q.topLeft.x.toDouble(); val y0 = q.topLeft.y.toDouble()
    val x1 = q.topRight.x.toDouble(); val y1 = q.topRight.y.toDouble()
    val x2 = q.bottomRight.x.toDouble(); val y2 = q.bottomRight.y.toDouble()
    val x3 = q.bottomLeft.x.toDouble(); val y3 = q.bottomLeft.y.toDouble()
    return 0.5 * abs((x0 * y1 - x1 * y0) + (x1 * y2 - x2 * y1) + (x2 * y3 - x3 * y2) + (x3 * y0 - x0 * y3))
  }
}
