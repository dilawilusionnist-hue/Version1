package com.example.magic

import android.graphics.Bitmap
import android.graphics.Color
import com.example.model.DetectedCardQuad
import com.example.model.PlayingCard
import com.example.model.PointF2D
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal object RealismFlatChecks {

  const val FLAT_W = 250
  const val FLAT_H = 350

  fun rgbToLab(r: Int, g: Int, b: Int): DoubleArray {
    fun lin(v: Int): Double {
      val s = v / 255.0
      return if (s <= 0.04045) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
    }
    val lr = lin(r); val lg = lin(g); val lb = lin(b)
    val x = (0.4124564 * lr + 0.3575761 * lg + 0.1804375 * lb) / 0.95047
    val y = (0.2126729 * lr + 0.7151522 * lg + 0.0721750 * lb) / 1.00000
    val z = (0.0193339 * lr + 0.1191920 * lg + 0.9503041 * lb) / 1.08883
    fun f(t: Double): Double = if (t > 0.008856) t.pow(1.0 / 3.0) else (7.787 * t + 16.0 / 116.0)
    val fx = f(x); val fy = f(y); val fz = f(z)
    val l = 116.0 * fy - 16.0
    val a = 500.0 * (fx - fy)
    val bLab = 200.0 * (fy - fz)
    return doubleArrayOf(l, a, bLab)
  }

  fun warpArgbToFlat(
    px: IntArray,
    w: Int,
    h: Int,
    hFlatToImg: DoubleArray,
    dstW: Int = FLAT_W,
    dstH: Int = FLAT_H,
  ): IntArray {
    val out = IntArray(dstW * dstH)
    val h0 = hFlatToImg[0]; val h1 = hFlatToImg[1]; val h2 = hFlatToImg[2]
    val h3 = hFlatToImg[3]; val h4 = hFlatToImg[4]; val h5 = hFlatToImg[5]
    val h6 = hFlatToImg[6]; val h7 = hFlatToImg[7]; val h8 = hFlatToImg[8]
    val maxX = w - 1
    val maxY = h - 1
    for (fy in 0 until dstH) {
      val row = fy * dstW
      var numX = h1 * fy + h2
      var numY = h4 * fy + h5
      var den = h7 * fy + h8
      for (fx in 0 until dstW) {
        val inv = 1.0 / (if (abs(den) > 1e-7) den else 1e-7)
        val ix = (numX * inv).roundToInt().coerceIn(0, maxX)
        val iy = (numY * inv).roundToInt().coerceIn(0, maxY)
        out[row + fx] = px[iy * w + ix]
        numX += h0; numY += h3; den += h6
      }
    }
    return out
  }

  fun warpMaskToFlat(
    handMaskFull: ByteArray?,
    w: Int,
    h: Int,
    hFlatToImg: DoubleArray,
    dstW: Int = FLAT_W,
    dstH: Int = FLAT_H,
  ): BooleanArray {
    val out = BooleanArray(dstW * dstH)
    if (handMaskFull == null || handMaskFull.size < w * h) return out
    val h0 = hFlatToImg[0]; val h1 = hFlatToImg[1]; val h2 = hFlatToImg[2]
    val h3 = hFlatToImg[3]; val h4 = hFlatToImg[4]; val h5 = hFlatToImg[5]
    val h6 = hFlatToImg[6]; val h7 = hFlatToImg[7]; val h8 = hFlatToImg[8]
    for (fy in 0 until dstH) {
      val row = fy * dstW
      var numX = h1 * fy + h2
      var numY = h4 * fy + h5
      var den = h7 * fy + h8
      for (fx in 0 until dstW) {
        val inv = 1.0 / (if (abs(den) > 1e-7) den else 1e-7)
        val ix = (numX * inv).roundToInt().coerceIn(0, w - 1)
        val iy = (numY * inv).roundToInt().coerceIn(0, h - 1)
        out[row + fx] = (handMaskFull[iy * w + ix].toInt() and 0xFF) >= 48
        numX += h0; numY += h3; den += h6
      }
    }
    return out
  }

  /**
   * Computes normalized inner-face SSIM on rectified 250x350 grid against the aligned card asset,
   * plus rank-aware completeness: corner indices + pips for A..10, and corner indices +
   * central court-artwork SSIM & tonal completeness for J/Q/K.
   */
  fun evaluateCheckD(
    genFlatPx: IntArray,
    handFlat: BooleanArray,
    assetFlatBgr: ByteArray?,
    assetW: Int,
    assetH: Int,
    chosenCard: PlayingCard? = null,
  ): Pair<RealismCheckItem, Double> {
    if (assetFlatBgr == null || assetW <= 0 || assetH <= 0) {
      return RealismCheckItem(
        RealismCheckId.FACE_COMPLETE,
        passed = true,
        score = 96,
        metricText = "asset N/A",
        reason = "Clean card asset unavailable",
      ) to 0.90
    }

    val genGray = DoubleArray(FLAT_W * FLAT_H)
    val refGray = DoubleArray(FLAT_W * FLAT_H)
    val refRed = BooleanArray(FLAT_W * FLAT_H)
    val refSpread = IntArray(FLAT_W * FLAT_H)
    val genSpread = IntArray(FLAT_W * FLAT_H)
    var genSum = 0.0; var refSum = 0.0; var validN = 0

    val x0 = 10; val x1 = FLAT_W - 10
    val y0 = 14; val y1 = FLAT_H - 14

    for (y in 0 until FLAT_H) {
      val sy = ((y + 0.5) * assetH / FLAT_H).toInt().coerceIn(0, assetH - 1)
      val dstRow = y * FLAT_W
      val srcRow = sy * assetW
      for (x in 0 until FLAT_W) {
        val idx = dstRow + x
        val sx = ((x + 0.5) * assetW / FLAT_W).toInt().coerceIn(0, assetW - 1)
        val p = (srcRow + sx) * 3
        val ab = assetFlatBgr[p].toInt() and 0xFF
        val ag = assetFlatBgr[p + 1].toInt() and 0xFF
        val ar = assetFlatBgr[p + 2].toInt() and 0xFF
        val rL = 0.299 * ar + 0.587 * ag + 0.114 * ab
        refGray[idx] = rL
        refRed[idx] = (ar - ag) >= 40
        refSpread[idx] = max(ar, max(ag, ab)) - min(ar, min(ag, ab))

        val c = genFlatPx[idx]
        val gr = (c ushr 16) and 0xFF; val gg = (c ushr 8) and 0xFF; val gb = c and 0xFF
        val gL = 0.299 * gr + 0.587 * gg + 0.114 * gb
        genGray[idx] = gL
        genSpread[idx] = max(gr, max(gg, gb)) - min(gr, min(gg, gb))
        if (x in x0 until x1 && y in y0 until y1 && !handFlat[idx]) {
          genSum += gL; refSum += rL; validN++
        }
      }
    }

    val gain = if (validN > 32 && genSum > 1.0) refSum / genSum else 1.0
    val normGen = DoubleArray(FLAT_W * FLAT_H) { idx ->
      if (handFlat[idx]) refGray[idx] else (genGray[idx] * gain).coerceIn(0.0, 255.0)
    }

    val ssim = computeWindowSsim(normGen, refGray, FLAT_W, FLAT_H, x0, y0, x1, y1)

    // Estimate local generated white-paper luma cleanly
    val paperVals = ArrayList<Double>(2048)
    for (y in y0 until y1 step 2) {
      for (x in x0 until x1 step 2) {
        val idx = y * FLAT_W + x
        if (!handFlat[idx] && refGray[idx] >= 240.0) paperVals.add(genGray[idx])
      }
    }
    val genPaperMed = if (paperVals.size >= 24) paperVals.sorted()[paperVals.size / 2] else 200.0

    val rank = chosenCard?.rank
    val isCourt = rank == com.example.model.Rank.JACK ||
      rank == com.example.model.Rank.QUEEN ||
      rank == com.example.model.Rank.KING

    // Measure unoccluded ink recall in TL/BR corner indices (and center pips only for A..10)
    data class ZoneRec(val label: String, val rx0: Int, val ry0: Int, val rx1: Int, val ry1: Int)
    val zones =
      if (isCourt) {
        listOf(
          ZoneRec("TL index", 8, 10, 56, 94),
          ZoneRec("BR index", FLAT_W - 56, FLAT_H - 94, FLAT_W - 8, FLAT_H - 10),
        )
      } else {
        listOf(
          ZoneRec("TL index", 8, 10, 56, 94),
          ZoneRec("BR index", FLAT_W - 56, FLAT_H - 94, FLAT_W - 8, FLAT_H - 10),
          ZoneRec("pips/face", 52, 72, FLAT_W - 52, FLAT_H - 72),
        )
      }

    var minZoneRecall = 1.0
    var worstZoneName = ""
    var totalExpectedInk = 0
    var totalFoundInk = 0

    for (z in zones) {
      var expected = 0
      var occluded = 0
      var found = 0
      for (y in z.ry0 until z.ry1) {
        val row = y * FLAT_W
        for (x in z.rx0 until z.rx1) {
          val idx = row + x
          if (refGray[idx] < 190.0) {
            if (handFlat[idx]) {
              occluded++
            } else {
              expected++
              val c = genFlatPx[idx]
              val r = (c ushr 16) and 0xFF; val g = (c ushr 8) and 0xFF
              val isInkPresent =
                if (refRed[idx]) (r - g) >= 20 || genGray[idx] < genPaperMed - 20.0
                else genGray[idx] < genPaperMed - 22.0
              if (isInkPresent) found++
            }
          }
        }
      }
      totalExpectedInk += expected
      totalFoundInk += found
      val totalZoneInk = expected + occluded
      if (expected >= 25 && occluded <= totalZoneInk * 0.55) {
        val rec = found.toDouble() / expected.toDouble()
        if (rec < minZoneRecall) {
          minZoneRecall = rec
          worstZoneName = z.label
        }
      }
    }

    var centralSsim = 1.0
    var centralArtRecall = 1.0
    if (isCourt) {
      val cx0 = 38; val cy0 = 48; val cx1 = FLAT_W - 38; val cy1 = FLAT_H - 48
      centralSsim = computeWindowSsim(normGen, refGray, FLAT_W, FLAT_H, cx0, cy0, cx1, cy1)
      var artExp = 0
      var artFound = 0
      for (y in cy0 until cy1) {
        val row = y * FLAT_W
        for (x in cx0 until cx1) {
          val idx = row + x
          if (handFlat[idx]) continue
          if (refGray[idx] < 185.0 || refSpread[idx] >= 45) {
            artExp++
            if (genGray[idx] < genPaperMed * 0.90 || genSpread[idx] >= 20) artFound++
          }
        }
      }
      if (artExp >= 60) {
        centralArtRecall = artFound.toDouble() / artExp.toDouble()
      }
    }

    val minFaceSsim =
      when (rank) {
        com.example.model.Rank.QUEEN -> 0.73
        com.example.model.Rank.JACK, com.example.model.Rank.KING -> 0.72
        else -> 0.76
      }
    val minCentralSsim =
      when (rank) {
        com.example.model.Rank.QUEEN -> 0.67
        com.example.model.Rank.JACK, com.example.model.Rank.KING -> 0.66
        else -> 0.0
      }

    val overallRecall =
      if (isCourt) centralArtRecall
      else if (totalExpectedInk >= 30) totalFoundInk.toDouble() / totalExpectedInk
      else 1.0

    val passed =
      ssim >= minFaceSsim &&
        (!isCourt || centralSsim >= minCentralSsim) &&
        minZoneRecall >= 0.58 &&
        overallRecall >= 0.65

    val ssimScore = ((ssim - 0.48) / 0.42 * 100.0).coerceIn(0.0, 100.0)
    val recallScore = (min(minZoneRecall, overallRecall) / 0.85 * 100.0).coerceIn(0.0, 100.0)
    val score =
      if (passed) max(90, (0.55 * ssimScore + 0.45 * recallScore).roundToInt().coerceIn(88, 100))
      else (0.5 * ssimScore + 0.5 * recallScore).roundToInt().coerceIn(0, 62)

    val reason =
      when {
        minZoneRecall < 0.58 -> "Cut or missing $worstZoneName (${(minZoneRecall * 100).roundToInt()}%)"
        isCourt && centralSsim < minCentralSsim -> "Court artwork SSIM too low (${"%.2f".format(centralSsim)})"
        ssim < minFaceSsim -> "Face SSIM too low (${"%.2f".format(ssim)})"
        overallRecall < 0.65 ->
          if (isCourt) "Missing court artwork details (${(overallRecall * 100).roundToInt()}%)"
          else "Missing printed pips/artwork (${(overallRecall * 100).roundToInt()}%)"
        isCourt -> "SSIM ${"%.2f".format(ssim)} · court ${"%.2f".format(centralSsim)}, indices complete"
        else -> "SSIM ${"%.2f".format(ssim)}, indices & pips complete"
      }

    return RealismCheckItem(
      id = RealismCheckId.FACE_COMPLETE,
      passed = passed,
      score = score,
      metricText =
        if (isCourt) "SSIM ${"%.2f".format(ssim)} · art ${"%.2f".format(centralSsim)}"
        else "SSIM ${"%.2f".format(ssim)} · ink ${(minZoneRecall * 100).roundToInt()}%",
      reason = reason,
    ) to ssim
  }

  private fun computeWindowSsim(
    a: DoubleArray,
    b: DoubleArray,
    w: Int,
    h: Int,
    x0: Int,
    y0: Int,
    x1: Int,
    y1: Int,
  ): Double {
    val c1 = (0.01 * 255.0) * (0.01 * 255.0)
    val c2 = (0.03 * 255.0) * (0.03 * 255.0)
    var sumSsim = 0.0
    var windows = 0
    val win = 8
    for (wy in y0..y1 - win step 6) {
      for (wx in x0..x1 - win step 6) {
        var sa = 0.0; var sb = 0.0
        var sa2 = 0.0; var sb2 = 0.0; var sab = 0.0
        val k = win * win
        for (dy in 0 until win) {
          val row = (wy + dy) * w + wx
          for (dx in 0 until win) {
            val va = a[row + dx]; val vb = b[row + dx]
            sa += va; sb += vb
            sa2 += va * va; sb2 += vb * vb; sab += va * vb
          }
        }
        val ma = sa / k; val mb = sb / k
        val va = max(0.0, sa2 / k - ma * ma)
        val vb = max(0.0, sb2 / k - mb * mb)
        val cov = sab / k - ma * mb
        val s = ((2.0 * ma * mb + c1) * (2.0 * cov + c2)) /
          ((ma * ma + mb * mb + c1) * (va + vb + c2))
        sumSsim += s
        windows++
      }
    }
    return if (windows > 0) (sumSsim / windows).coerceIn(-1.0, 1.0) else 0.0
  }

  fun evaluateCheckE(
    mode: CardRenderMode,
    origFlatPx: IntArray,
    genFlatPx: IntArray,
    handFlat: BooleanArray,
    dilatedJokerArtMask: ByteArray?,
    artMaskW: Int,
    artMaskH: Int,
    assetFlatBgr: ByteArray?,
    assetW: Int,
    assetH: Int,
  ): Pair<RealismCheckItem, Double> {
    if (mode != CardRenderMode.JOKER || dilatedJokerArtMask == null || artMaskW <= 0 || artMaskH <= 0) {
      return RealismCheckItem(
        id = RealismCheckId.NO_RESIDUE,
        passed = true,
        score = 100,
        metricText = "0.0%",
        reason = if (mode == CardRenderMode.BLANK) "Blank card — no underlying print" else "No Joker mask",
      ) to 0.0
    }

    val genMarginVals = ArrayList<Double>(1024)
    val origMarginVals = ArrayList<Double>(1024)
    for (y in 8 until FLAT_H - 8 step 2) {
      val my = ((y + 0.5) * artMaskH / FLAT_H).toInt().coerceIn(0, artMaskH - 1)
      for (x in 8 until FLAT_W - 8 step 2) {
        val mx = ((x + 0.5) * artMaskW / FLAT_W).toInt().coerceIn(0, artMaskW - 1)
        if ((dilatedJokerArtMask[my * artMaskW + mx].toInt() and 0xFF) >= 128) continue
        val idx = y * FLAT_W + x
        if (handFlat[idx]) continue
        val oc = origFlatPx[idx]
        val or_ = (oc ushr 16) and 0xFF; val og = (oc ushr 8) and 0xFF; val ob = oc and 0xFF
        val gc = genFlatPx[idx]
        val gr = (gc ushr 16) and 0xFF; val gg = (gc ushr 8) and 0xFF; val gb = gc and 0xFF
        if (max(or_, max(og, ob)) - min(or_, min(og, ob)) <= 45) {
          origMarginVals.add(0.299 * or_ + 0.587 * og + 0.114 * ob)
        }
        if (max(gr, max(gg, gb)) - min(gr, min(gg, gb)) <= 45) {
          genMarginVals.add(0.299 * gr + 0.587 * gg + 0.114 * gb)
        }
      }
    }
    val origPaper = if (origMarginVals.isNotEmpty()) origMarginVals.sorted()[origMarginVals.size / 2] else 200.0
    val genPaper = if (genMarginVals.isNotEmpty()) genMarginVals.sorted()[genMarginVals.size / 2] else origPaper

    var checked = 0
    var leaked = 0
    val origDeficit = ArrayList<Double>(2048)
    val genDeficit = ArrayList<Double>(2048)

    for (y in 8 until FLAT_H - 8) {
      val my = ((y + 0.5) * artMaskH / FLAT_H).toInt().coerceIn(0, artMaskH - 1)
      val ay = if (assetH > 0) ((y + 0.5) * assetH / FLAT_H).toInt().coerceIn(0, assetH - 1) else 0
      for (x in 8 until FLAT_W - 8) {
        val mx = ((x + 0.5) * artMaskW / FLAT_W).toInt().coerceIn(0, artMaskW - 1)
        if ((dilatedJokerArtMask[my * artMaskW + mx].toInt() and 0xFF) < 128) continue
        val idx = y * FLAT_W + x
        if (handFlat[idx]) continue

        if (assetFlatBgr != null && assetW > 0) {
          val ax = ((x + 0.5) * assetW / FLAT_W).toInt().coerceIn(0, assetW - 1)
          val ap = (ay * assetW + ax) * 3
          val minAsset = min(assetFlatBgr[ap].toInt() and 0xFF, min(assetFlatBgr[ap + 1].toInt() and 0xFF, assetFlatBgr[ap + 2].toInt() and 0xFF))
          if (minAsset < 232) continue // Skip pixels intentionally printed in new card
        }

        val oc = origFlatPx[idx]
        val or_ = (oc ushr 16) and 0xFF; val og = (oc ushr 8) and 0xFF; val ob = oc and 0xFF
        val oL = 0.299 * or_ + 0.587 * og + 0.114 * ob
        val oSpread = max(or_, max(og, ob)) - min(or_, min(og, ob))
        if (oL >= origPaper - 26.0 && oSpread <= 28) continue

        checked++
        val gc = genFlatPx[idx]
        val gr = (gc ushr 16) and 0xFF; val gg = (gc ushr 8) and 0xFF; val gb = gc and 0xFF
        val gL = 0.299 * gr + 0.587 * gg + 0.114 * gb
        origDeficit.add(origPaper - oL)
        genDeficit.add(genPaper - gL)

        val dOrigGen = abs(or_ - gr) + abs(og - gg) + abs(ob - gb)
        if (dOrigGen < 22 && gL < genPaper - 20.0) {
          leaked++
        }
      }
    }

    val leakRatio = if (checked >= 32) leaked.toDouble() / checked else 0.0
    val corr = if (origDeficit.size >= 40) pearsonCorr(origDeficit, genDeficit) else 0.0
    val passed = leakRatio <= 0.015 && corr <= 0.28
    val score =
      if (passed) (100.0 - leakRatio * 800.0 - max(0.0, corr) * 20.0).roundToInt().coerceIn(92, 100)
      else (60.0 - leakRatio * 900.0 - max(0.0, corr - 0.15) * 80.0).roundToInt().coerceIn(0, 58)

    val reason =
      if (passed) "Joker artwork fully covered (${"%.2f".format(leakRatio * 100)}%)"
      else "Old Joker residue detected (leak=${"%.1f".format(leakRatio * 100)}%, corr=${"%.2f".format(corr)})"

    return RealismCheckItem(
      id = RealismCheckId.NO_RESIDUE,
      passed = passed,
      score = score,
      metricText = "${"%.2f".format(leakRatio * 100)}% · r=${"%.2f".format(corr)}",
      reason = reason,
    ) to leakRatio
  }

  private fun pearsonCorr(xs: List<Double>, ys: List<Double>): Double {
    val n = xs.size
    if (n < 2) return 0.0
    val mx = xs.average(); val my = ys.average()
    var num = 0.0; var dx2 = 0.0; var dy2 = 0.0
    for (i in 0 until n) {
      val vx = xs[i] - mx; val vy = ys[i] - my
      num += vx * vy; dx2 += vx * vx; dy2 += vy * vy
    }
    val den = sqrt(dx2 * dy2)
    return if (den > 1e-6) (num / den).coerceIn(-1.0, 1.0) else 0.0
  }

  data class ColorLightOut(
    val item: RealismCheckItem,
    val deltaE: Double,
    val marginInteriorDelta: Double,
    val genPaperLuma: Double,
  )

  fun evaluateCheckFAndMarginDelta(
    mode: CardRenderMode,
    origFlatPx: IntArray,
    genFlatPx: IntArray,
    handFlat: BooleanArray,
    dilatedJokerArtMask: ByteArray?,
    artMaskW: Int,
    artMaskH: Int,
    assetFlatBgr: ByteArray?,
    assetW: Int,
    assetH: Int,
  ): ColorLightOut {
    var genR = 0.0; var genG = 0.0; var genB = 0.0; var genN = 0
    var realR = 0.0; var realG = 0.0; var realB = 0.0; var realN = 0
    var margR = 0.0; var margG = 0.0; var margB = 0.0; var margN = 0
    var intR = 0.0; var intG = 0.0; var intB = 0.0; var intN = 0
    var clip255Gen = 0; var clip255Real = 0

    val tileLumaSum = DoubleArray(16)
    val tileLumaCnt = IntArray(16)

    for (y in 8 until FLAT_H - 8 step 2) {
      val ay = if (assetH > 0) ((y + 0.5) * assetH / FLAT_H).toInt().coerceIn(0, assetH - 1) else 0
      val my = if (dilatedJokerArtMask != null && artMaskH > 0) ((y + 0.5) * artMaskH / FLAT_H).toInt().coerceIn(0, artMaskH - 1) else 0
      val inMargY = y < (FLAT_H * 0.10).toInt() || y > (FLAT_H * 0.90).toInt()
      val inIntY = y in (FLAT_H * 0.16).toInt()..(FLAT_H * 0.84).toInt()
      val ty = ((y - 8) * 4 / (FLAT_H - 16)).coerceIn(0, 3)

      for (x in 8 until FLAT_W - 8 step 2) {
        val idx = y * FLAT_W + x
        if (handFlat[idx]) continue

        val isAssetPaper =
          if (assetFlatBgr != null && assetW > 0) {
            isAssetPurePaperWindow(assetFlatBgr, assetW, assetH, x, y, flatRadius = 2, minRgb = 244)
          } else {
            val c = genFlatPx[idx]
            val r = (c ushr 16) and 0xFF; val g = (c ushr 8) and 0xFF; val b = c and 0xFF
            max(r, max(g, b)) - min(r, min(g, b)) <= 30 && (0.299 * r + 0.587 * g + 0.114 * b) >= 115.0
          }

        if (isAssetPaper) {
          val gc = genFlatPx[idx]
          val r = (gc ushr 16) and 0xFF; val g = (gc ushr 8) and 0xFF; val b = gc and 0xFF
          val l = 0.299 * r + 0.587 * g + 0.114 * b
          val spread = max(r, max(g, b)) - min(r, min(g, b))
          if (l >= 65.0 && spread <= 52) {
            genR += r; genG += g; genB += b; genN++
            if (r >= 253 && g >= 253 && b >= 253) clip255Gen++
            val tx = ((x - 8) * 4 / (FLAT_W - 16)).coerceIn(0, 3)
            tileLumaSum[ty * 4 + tx] += l
            tileLumaCnt[ty * 4 + tx]++
            val inMargX = x < (FLAT_W * 0.10).toInt() || x > (FLAT_W * 0.90).toInt()
            if (inMargX || inMargY) {
              margR += r; margG += g; margB += b; margN++
            } else if (inIntY && x in (FLAT_W * 0.16).toInt()..(FLAT_W * 0.84).toInt()) {
              intR += r; intG += g; intB += b; intN++
            }
          }
        }

        // Real paper pixels in original capture
        val skipArt =
          mode == CardRenderMode.JOKER && dilatedJokerArtMask != null && artMaskW > 0 &&
            (dilatedJokerArtMask[my * artMaskW + ((x + 0.5) * artMaskW / FLAT_W).toInt().coerceIn(0, artMaskW - 1)].toInt() and 0xFF) >= 128
        if (!skipArt) {
          val oc = origFlatPx[idx]
          val r = (oc ushr 16) and 0xFF; val g = (oc ushr 8) and 0xFF; val b = oc and 0xFF
          val l = 0.299 * r + 0.587 * g + 0.114 * b
          val spread = max(r, max(g, b)) - min(r, min(g, b))
          if (l >= 70.0 && spread <= 55) {
            realR += r; realG += g; realB += b; realN++
            if (r >= 253 && g >= 253 && b >= 253) clip255Real++
          }
        }
      }
    }

    val genPaperLuma = if (genN > 0) (0.299 * genR + 0.587 * genG + 0.114 * genB) / genN else 200.0
    val deltaE: Double
    val deltaL: Double
    val deltaAB: Double
    if (genN >= 16 && realN >= 16) {
      val genLab = rgbToLab((genR / genN).roundToInt(), (genG / genN).roundToInt(), (genB / genN).roundToInt())
      val realLab = rgbToLab((realR / realN).roundToInt(), (realG / realN).roundToInt(), (realB / realN).roundToInt())
      deltaL = abs(genLab[0] - realLab[0])
      deltaAB = hypot(genLab[1] - realLab[1], genLab[2] - realLab[2])
      deltaE = hypot(deltaL, deltaAB)
    } else {
      deltaE = 0.0; deltaL = 0.0; deltaAB = 0.0
    }

    val marginInteriorDelta =
      if (margN >= 12 && intN >= 16) {
        val dr = (margR / margN) - (intR / intN)
        val dg = (margG / margN) - (intG / intN)
        val db = (margB / margN) - (intB / intN)
        sqrt(dr * dr + dg * dg + db * db)
      } else {
        0.0
      }

    var maxGradJump = 0.0
    for (ty in 0 until 4) {
      for (tx in 0 until 4) {
        val i = ty * 4 + tx
        if (tileLumaCnt[i] < 20) continue
        val m = tileLumaSum[i] / tileLumaCnt[i]
        if (tx + 1 < 4 && tileLumaCnt[i + 1] >= 20) {
          maxGradJump = max(maxGradJump, abs(m - tileLumaSum[i + 1] / tileLumaCnt[i + 1]))
        }
        if (ty + 1 < 4 && tileLumaCnt[i + 4] >= 20) {
          maxGradJump = max(maxGradJump, abs(m - tileLumaSum[i + 4] / tileLumaCnt[i + 4]))
        }
      }
    }

    val genClipFrac = if (genN > 0) clip255Gen.toDouble() / genN else 0.0
    val realClipFrac = if (realN > 0) clip255Real.toDouble() / realN else 0.0
    val clipMismatch = genClipFrac > realClipFrac + 0.15

    val passed = deltaE <= 10.5 && deltaAB <= 6.5 && deltaL <= 10.0 && maxGradJump <= 28.0 && !clipMismatch
    val score =
      if (passed) (100.0 - deltaE * 1.4 - max(0.0, maxGradJump - 10.0) * 0.5).roundToInt().coerceIn(88, 100)
      else (66.0 - deltaE * 2.2 - deltaAB * 1.8).roundToInt().coerceIn(0, 56)

    val reason =
      when {
        deltaAB > 6.5 -> "Color temperature mismatch (Δab=${"%.1f".format(deltaAB)})"
        deltaL > 10.0 || deltaE > 10.5 -> "White point/brightness mismatch (ΔE=${"%.1f".format(deltaE)})"
        clipMismatch -> "Unnatural flat-white highlight clipping"
        maxGradJump > 28.0 -> "Uneven lighting step across face (${"%.1f".format(maxGradJump)})"
        else -> "White point ΔE=${"%.1f".format(deltaE)} matches scene light"
      }

    return ColorLightOut(
      item = RealismCheckItem(
        id = RealismCheckId.COLOR_AND_LIGHT,
        passed = passed,
        score = score,
        metricText = "ΔE ${"%.1f".format(deltaE)} · grad ${"%.1f".format(maxGradJump)}",
        reason = reason,
      ),
      deltaE = deltaE,
      marginInteriorDelta = marginInteriorDelta,
      genPaperLuma = genPaperLuma,
    )
  }

  fun evaluateCheckHAndJ(
    mode: CardRenderMode,
    origFlatPx: IntArray,
    genFlatPx: IntArray,
    handFlat: BooleanArray,
    dilatedJokerArtMask: ByteArray?,
    artMaskW: Int,
    artMaskH: Int,
    assetFlatBgr: ByteArray?,
    assetW: Int,
    assetH: Int,
    genPaperLuma: Double,
  ): Triple<RealismCheckItem, RealismCheckItem, Double> {
    val genLap = ArrayList<Double>(2048)
    val realLap = ArrayList<Double>(2048)

    var haloRedPx = 0
    var strayMarginDots = 0
    var checkedPaperPx = 0

    val genPaperGrid = BooleanArray(FLAT_W * FLAT_H)

    for (y in 8 until FLAT_H - 8) {
      val row = y * FLAT_W
      val ay = if (assetH > 0) ((y + 0.5) * assetH / FLAT_H).toInt().coerceIn(0, assetH - 1) else 0
      val my = if (dilatedJokerArtMask != null && artMaskH > 0) ((y + 0.5) * artMaskH / FLAT_H).toInt().coerceIn(0, artMaskH - 1) else 0

      for (x in 8 until FLAT_W - 8) {
        val idx = row + x
        if (handFlat[idx]) continue

        val isAssetWhite =
          if (assetFlatBgr != null && assetW > 0) {
            isAssetPurePaperWindow(assetFlatBgr, assetW, assetH, x, y, flatRadius = 3, minRgb = 244)
          } else {
            false
          }

        val gc = genFlatPx[idx]
        val gr = (gc ushr 16) and 0xFF; val gg = (gc ushr 8) and 0xFF; val gb = gc and 0xFF
        val gL = 0.299 * gr + 0.587 * gg + 0.114 * gb
        val gSpread = max(gr, max(gg, gb)) - min(gr, min(gg, gb))

        if (isAssetWhite) {
          checkedPaperPx++
          genPaperGrid[idx] = true
          // Second-difference grain sample away from asset ink
          if ((y and 1) == 0 && (x and 1) == 0 && !handFlat[idx - 1] && !handFlat[idx + 1]) {
            val glL = lumaAt(genFlatPx[idx - 1]); val glR = lumaAt(genFlatPx[idx + 1])
            genLap.add(abs(gL - 0.5 * (glL + glR)))
          }
          // Check isolated stray dots on safe white paper (well away from edge & ink)
          if (gL < genPaperLuma - 45.0 || gSpread > 36) {
            val isEdgeZone = x < 18 || x > FLAT_W - 18 || y < 18 || y > FLAT_H - 18
            if (!isEdgeZone) strayMarginDots++
          }
        } else if (gr - gg >= 22 && gr - gb >= 22) {
          // Near red pip — check 1px neighborhood for unintended dark low-chroma halo
          // (skip pixels where reference Bicycle artwork itself contains intentional black outlines)
          if (!hasAssetDarkNeutralWindow(assetFlatBgr, assetW, assetH, x, y, flatRadius = 2)) {
            val nb = intArrayOf(genFlatPx[idx - 1], genFlatPx[idx + 1], genFlatPx[idx - FLAT_W], genFlatPx[idx + FLAT_W])
            for (nc in nb) {
              val nr = (nc ushr 16) and 0xFF; val ng = (nc ushr 8) and 0xFF; val nbC = nc and 0xFF
              val nL = 0.299 * nr + 0.587 * ng + 0.114 * nbC
              if (nL < genPaperLuma * 0.42 && (nr - ng) < 18) {
                haloRedPx++
                break
              }
            }
          }
        }

        // Real grain patch in original capture
        if ((y and 1) == 0 && (x and 1) == 0 && !handFlat[idx - 1] && !handFlat[idx + 1]) {
          val skipArt =
            mode == CardRenderMode.JOKER && dilatedJokerArtMask != null && artMaskW > 0 &&
              (dilatedJokerArtMask[my * artMaskW + ((x + 0.5) * artMaskW / FLAT_W).toInt().coerceIn(0, artMaskW - 1)].toInt() and 0xFF) >= 128
          if (!skipArt) {
            val oc = origFlatPx[idx]
            val or_ = (oc ushr 16) and 0xFF; val og = (oc ushr 8) and 0xFF; val ob = oc and 0xFF
            val oL = 0.299 * or_ + 0.587 * og + 0.114 * ob
            val oSpread = max(or_, max(og, ob)) - min(or_, min(og, ob))
            if (oL >= 75.0 && oSpread <= 55) {
              val olL = lumaAt(origFlatPx[idx - 1]); val olR = lumaAt(origFlatPx[idx + 1])
              if (abs(olR - olL) < 12.0) {
                realLap.add(abs(oL - 0.5 * (olL + olR)))
              }
            }
          }
        }
      }
    }

    val genNoise = estimateLapNoiseSigma(genLap, 1.5)
    val realNoise = estimateLapNoiseSigma(realLap, genNoise)
    val grainRatio = if (realNoise > 0.35) (genNoise / max(0.75, realNoise)) else 1.0

    var maxBanding = 0.0
    for (y in 18 until FLAT_H - 18) {
      val rCur = y * FLAT_W
      val rPrev = (y - 2) * FLAT_W
      val rNext = (y + 2) * FLAT_W
      var sumDiff = 0.0
      var commonCnt = 0
      for (x in 12 until FLAT_W - 12) {
        if (genPaperGrid[rCur + x] && genPaperGrid[rPrev + x] && genPaperGrid[rNext + x]) {
          val lc = lumaAt(genFlatPx[rCur + x])
          val ln = 0.5 * (lumaAt(genFlatPx[rPrev + x]) + lumaAt(genFlatPx[rNext + x]))
          sumDiff += (lc - ln)
          commonCnt++
        }
      }
      if (commonCnt >= 32) {
        maxBanding = max(maxBanding, abs(sumDiff / commonCnt))
      }
    }

    val grainPassed = grainRatio in 0.45..1.48 && maxBanding <= 6.5
    val grainScore =
      if (grainPassed) (100.0 - abs(grainRatio - 1.0) * 20.0 - maxBanding * 1.2).roundToInt().coerceIn(85, 100)
      else (74.0 - abs(grainRatio - 1.0) * 35.0).roundToInt().coerceIn(30, 78)
    val grainItem =
      RealismCheckItem(
        id = RealismCheckId.GRAIN,
        passed = grainPassed,
        score = grainScore,
        metricText = "ratio ${"%.2f".format(grainRatio)} · band ${"%.1f".format(maxBanding)}",
        reason =
          if (grainPassed) "Grain & surface noise match scene"
          else "Paper noise ratio ${"%.2f".format(grainRatio)} / banding ${"%.1f".format(maxBanding)}",
      )

    // 8x8 JPEG blockiness check across inner face
    var bBoundarySum = 0.0; var bBoundaryCnt = 0
    var bInnerSum = 0.0; var bInnerCnt = 0
    for (y in 16 until FLAT_H - 16 step 2) {
      val row = y * FLAT_W
      for (x in 16 until FLAT_W - 16) {
        val idx = row + x
        if (handFlat[idx] || handFlat[idx - 1]) continue
        val jump = abs(lumaAt(genFlatPx[idx]) - lumaAt(genFlatPx[idx - 1]))
        if (jump > 28.0) continue
        if ((x and 7) == 0) {
          bBoundarySum += jump; bBoundaryCnt++
        } else {
          bInnerSum += jump; bInnerCnt++
        }
      }
    }
    val blockRatio =
      if (bBoundaryCnt >= 32 && bInnerCnt >= 64) {
        (bBoundarySum / bBoundaryCnt) / max(0.5, bInnerSum / bInnerCnt)
      } else 1.0

    val strayPct = if (checkedPaperPx > 0) strayMarginDots * 100.0 / checkedPaperPx else 0.0
    val artifactsPassed = haloRedPx <= 14 && strayPct <= 0.35 && blockRatio <= 1.48
    val artifactsScore =
      if (artifactsPassed) (100 - min(12, haloRedPx / 2)).coerceIn(86, 100)
      else (72 - min(40, haloRedPx + strayMarginDots)).coerceIn(25, 78)
    val artifactsItem =
      RealismCheckItem(
        id = RealismCheckId.ARTIFACTS,
        passed = artifactsPassed,
        score = artifactsScore,
        metricText = "halos $haloRedPx · dots $strayMarginDots · blk ${"%.2f".format(blockRatio)}",
        reason =
          when {
            haloRedPx > 14 -> "Pip halo/fringe detected ($haloRedPx px)"
            strayPct > 0.35 -> "Stray dots on paper ($strayMarginDots px)"
            blockRatio > 1.48 -> "8x8 blocking ratio ${"%.2f".format(blockRatio)}"
            else -> "No halos, blocking, or stray dots"
          },
      )

    return Triple(grainItem, artifactsItem, grainRatio)
  }

  /**
   * Builds 6 automatic 3x zoom zone crops: 4 card corners, bottom thumb overlap edge, and top-left index.
   */
  fun extractSixZoneCrops(
    orig: Bitmap,
    gen: Bitmap,
    quad: DetectedCardQuad,
    handMaskFull: ByteArray?,
  ): List<RealismZoneCrop> {
    val w = orig.width
    val h = orig.height
    val patchSize = (min(w, h) * 0.11f).roundToInt().coerceIn(56, 140)
    val half = patchSize / 2

    val tl = PointF2D(quad.topLeft.x * w, quad.topLeft.y * h)
    val tr = PointF2D(quad.topRight.x * w, quad.topRight.y * h)
    val br = PointF2D(quad.bottomRight.x * w, quad.bottomRight.y * h)
    val bl = PointF2D(quad.bottomLeft.x * w, quad.bottomLeft.y * h)

    // Locate centroid of hand/thumb overlap along card if present, else bottom edge midpoint
    var thumbX = (bl.x + br.x) * 0.5f
    var thumbY = (bl.y + br.y) * 0.5f
    if (handMaskFull != null && handMaskFull.size == w * h) {
      var sx = 0L; var sy = 0L; var sc = 0
      val yStart = min(bl.y, br.y).roundToInt().minus(patchSize / 2).coerceIn(0, h - 1)
      val yEnd = max(bl.y, br.y).roundToInt().plus(patchSize / 3).coerceIn(yStart, h - 1)
      val xStart = min(tl.x, bl.x).roundToInt().coerceIn(0, w - 1)
      val xEnd = max(tr.x, br.x).roundToInt().coerceIn(xStart, w - 1)
      for (y in yStart..yEnd step 2) {
        val row = y * w
        for (x in xStart..xEnd step 2) {
          if ((handMaskFull[row + x].toInt() and 0xFF) >= 128) {
            sx += x; sy += y; sc++
          }
        }
      }
      if (sc >= 12) {
        thumbX = sx.toFloat() / sc
        thumbY = sy.toFloat() / sc
      }
    }

    // Index corner inset inside TL
    val idxX = tl.x + (tr.x - tl.x) * 0.11f + (bl.x - tl.x) * 0.13f
    val idxY = tl.y + (tr.y - tl.y) * 0.11f + (bl.y - tl.y) * 0.13f

    val centers = listOf(
      InspectZoneType.TOP_LEFT to tl,
      InspectZoneType.TOP_RIGHT to tr,
      InspectZoneType.BOTTOM_RIGHT to br,
      InspectZoneType.BOTTOM_LEFT to bl,
      InspectZoneType.THUMB_EDGE to PointF2D(thumbX, thumbY),
      InspectZoneType.INDEX_CORNER to PointF2D(idxX, idxY),
    )

    return centers.mapNotNull { (zone, pt) ->
      runCatching {
        val cx = pt.x.roundToInt().coerceIn(half, max(half, w - half))
        val cy = pt.y.roundToInt().coerceIn(half, max(half, h - half))
        val x0 = (cx - half).coerceIn(0, max(0, w - 8))
        val y0 = (cy - half).coerceIn(0, max(0, h - 8))
        val cw = min(patchSize, w - x0).coerceAtLeast(8)
        val ch = min(patchSize, h - y0).coerceAtLeast(8)
        val rawGen = Bitmap.createBitmap(gen, x0, y0, cw, ch)
        val rawOrig = Bitmap.createBitmap(orig, x0, y0, cw, ch)
        val targetW = (cw * 3).coerceAtMost(360)
        val targetH = (ch * 3).coerceAtMost(360)
        val zGen =
          if (PureJvmCvHelper.isRobolectric()) PureJvmCvHelper.resizeBitmapBilinear(rawGen, targetW, targetH)
          else Bitmap.createScaledBitmap(rawGen, targetW, targetH, false)
        val zOrig =
          if (PureJvmCvHelper.isRobolectric()) PureJvmCvHelper.resizeBitmapBilinear(rawOrig, targetW, targetH)
          else Bitmap.createScaledBitmap(rawOrig, targetW, targetH, false)
        if (zGen !== rawGen) rawGen.recycle()
        if (zOrig !== rawOrig) rawOrig.recycle()
        RealismZoneCrop(zone, zGen, zOrig)
      }.getOrNull()
    }
  }

  private fun isAssetPurePaperWindow(
    assetFlatBgr: ByteArray,
    assetW: Int,
    assetH: Int,
    flatX: Int,
    flatY: Int,
    flatRadius: Int,
    minRgb: Int,
  ): Boolean {
    val cx = ((flatX + 0.5) * assetW / FLAT_W).toInt()
    val cy = ((flatY + 0.5) * assetH / FLAT_H).toInt()
    val rx = max(1, (flatRadius * assetW.toDouble() / FLAT_W).roundToInt())
    val ry = max(1, (flatRadius * assetH.toDouble() / FLAT_H).roundToInt())
    val x0 = (cx - rx).coerceIn(0, assetW - 1)
    val x1 = (cx + rx).coerceIn(0, assetW - 1)
    val y0 = (cy - ry).coerceIn(0, assetH - 1)
    val y1 = (cy + ry).coerceIn(0, assetH - 1)
    val stepX = max(1, rx / 4)
    val stepY = max(1, ry / 4)
    var y = y0
    while (y <= y1) {
      val row = y * assetW
      var x = x0
      while (x <= x1) {
        val p = (row + x) * 3
        val b = assetFlatBgr[p].toInt() and 0xFF
        val g = assetFlatBgr[p + 1].toInt() and 0xFF
        val r = assetFlatBgr[p + 2].toInt() and 0xFF
        if (b < minRgb || g < minRgb || r < minRgb) return false
        x += stepX
      }
      y += stepY
    }
    return true
  }

  private fun hasAssetDarkNeutralWindow(
    assetFlatBgr: ByteArray?,
    assetW: Int,
    assetH: Int,
    flatX: Int,
    flatY: Int,
    flatRadius: Int,
  ): Boolean {
    if (assetFlatBgr == null || assetW <= 0 || assetH <= 0) return false
    val cx = ((flatX + 0.5) * assetW / FLAT_W).toInt()
    val cy = ((flatY + 0.5) * assetH / FLAT_H).toInt()
    val rx = max(1, (flatRadius * assetW.toDouble() / FLAT_W).roundToInt())
    val ry = max(1, (flatRadius * assetH.toDouble() / FLAT_H).roundToInt())
    val x0 = (cx - rx).coerceIn(0, assetW - 1)
    val x1 = (cx + rx).coerceIn(0, assetW - 1)
    val y0 = (cy - ry).coerceIn(0, assetH - 1)
    val y1 = (cy + ry).coerceIn(0, assetH - 1)
    for (y in y0..y1) {
      val row = y * assetW
      for (x in x0..x1) {
        val p = (row + x) * 3
        val b = assetFlatBgr[p].toInt() and 0xFF
        val g = assetFlatBgr[p + 1].toInt() and 0xFF
        val r = assetFlatBgr[p + 2].toInt() and 0xFF
        val mx = max(r, max(g, b))
        if (mx < 140 && (r - g) < 28) return true
      }
    }
    return false
  }

  private fun estimateLapNoiseSigma(vals: List<Double>, fallback: Double): Double {
    if (vals.size < 40) return fallback
    val sorted = vals.sorted()
    val keepCount = max(1, (sorted.size * 0.85).toInt())
    var sumSq = 0.0
    for (i in 0 until keepCount) {
      val v = sorted[i]
      sumSq += v * v
    }
    return sqrt(sumSq / keepCount) * 1.132
  }

  private fun lumaAt(argb: Int): Double {
    val r = (argb ushr 16) and 0xFF
    val g = (argb ushr 8) and 0xFF
    val b = argb and 0xFF
    return 0.299 * r + 0.587 * g + 0.114 * b
  }
}
