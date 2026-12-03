package com.example.magic

import android.graphics.Bitmap
import android.util.Log
import androidx.core.graphics.scale
import com.example.model.DetectedCardQuad
import com.example.model.PointF2D
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Pure-Kotlin whole-image blank-card locator used as a portable fallback when native OpenCV
 * (`libopencv_java4.so`) is unavailable (for example, in Robolectric JVM tests or unsupported ABIs).
 */
internal object GalleryPureLocator {

  private const val TAG = "GalleryPureLocator"
  private const val PURE_DETECT_MAX_DIM = 480

  private data class Pt(val x: Float, val y: Float)

  fun locate(
    source: Bitmap,
    t0Ns: Long,
  ): BlankCardProcessor.GalleryLocateOutcome {
    val safeSource =
      if (source.config == Bitmap.Config.ARGB_8888) {
        source
      } else {
        try {
          source.copy(Bitmap.Config.ARGB_8888, false)
        } catch (_: OutOfMemoryError) {
          null
        }
      }
        ?: return BlankCardProcessor.GalleryLocateOutcome(
          failure = BlankCardProcessor.GalleryLocateFailure.NOT_FOUND,
          failingStage = "GALLERY_BITMAP_COPY_OOM",
        )

    try {
      val maxDim = max(safeSource.width, safeSource.height)
      val scale =
        if (maxDim > PURE_DETECT_MAX_DIM) PURE_DETECT_MAX_DIM.toFloat() / maxDim.toFloat() else 1f
      val sw = (safeSource.width * scale).roundToInt().coerceAtLeast(64)
      val sh = (safeSource.height * scale).roundToInt().coerceAtLeast(64)
      val small =
        try {
          if (scale < 1f) safeSource.scale(sw, sh) else safeSource
        } catch (_: OutOfMemoryError) {
          return BlankCardProcessor.GalleryLocateOutcome(
            failure = BlankCardProcessor.GalleryLocateFailure.NOT_FOUND,
            failingStage = "GALLERY_DETECT_SCALE_OOM",
          )
        }

      val argb = IntArray(sw * sh)
      small.getPixels(argb, 0, sw, 0, 0, sw, sh)
      if (small !== safeSource) small.recycle()

      val total = sw * sh
      val gray = IntArray(total)
      val hist = IntArray(256)
      var lumaSum = 0L
      for (i in 0 until total) {
        val c = argb[i]
        val r = (c ushr 16) and 0xFF
        val g = (c ushr 8) and 0xFF
        val b = c and 0xFF
        val y = ((299 * r + 587 * g + 114 * b + 500) / 1000).coerceIn(0, 255)
        gray[i] = y
        hist[y]++
        lumaSum += y
      }

      val sceneMeanLuma = lumaSum.toDouble() / total.toDouble()
      if (sceneMeanLuma < MagicPipelineConstants.GALLERY_MIN_SCENE_LUMA) {
        return BlankCardProcessor.GalleryLocateOutcome(
          failure = BlankCardProcessor.GalleryLocateFailure.TOO_DARK_OR_BLURRY,
          failingStage = "GALLERY_SCENE_TOO_DARK",
          debugSummary = "meanLuma=${"%.1f".format(sceneMeanLuma)}",
        )
      }

      val (lapStd, maxGrad) = computeSharpnessStats(gray, sw, sh)
      if (lapStd < 2.2 && maxGrad < 18.0) {
        return BlankCardProcessor.GalleryLocateOutcome(
          failure = BlankCardProcessor.GalleryLocateFailure.TOO_DARK_OR_BLURRY,
          failingStage = "GALLERY_PHOTO_TOO_BLURRY",
          debugSummary = "lapStd=${"%.2f".format(lapStd)},maxGrad=${"%.1f".format(maxGrad)}",
        )
      }

      val otsuT = computeOtsuThreshold(hist, total)
      val masks = buildCandidateMasks(argb, gray, sw, sh, otsuT)

      val imgArea = total.toDouble()
      val scored = ArrayList<Pair<Double, DetectedCardQuad>>()
      val tooSmallScored = ArrayList<Pair<Double, DetectedCardQuad>>()

      for (mask in masks) {
        extractQuadsFromMask(
          mask = mask,
          argb = argb,
          w = sw,
          h = sh,
          imgArea = imgArea,
          outValid = scored,
          outTooSmall = tooSmallScored,
        )
      }

      val deduped = dedupCandidates(scored, limit = 10)
      var sawDarkInterior = false
      var firstDarkQuad: DetectedCardQuad? = null

      val vw = MagicPipelineConstants.VERIFY_FLAT_W
      val vh = MagicPipelineConstants.VERIFY_FLAT_H
      val srcPixels = IntArray(safeSource.width * safeSource.height)
      safeSource.getPixels(srcPixels, 0, safeSource.width, 0, 0, safeSource.width, safeSource.height)

      for (normQuad in deduped) {
        val pxQuad = toPixelQuad(normQuad, safeSource.width, safeSource.height)
        val flatBgr = warpQuadToFlatBgr(srcPixels, safeSource.width, safeSource.height, pxQuad, vw, vh)
        val blankCheck =
          LiveCardAnalyzer.evaluateBlankWhiteFaceBgr(
            flatBgr = flatBgr,
            fw = vw,
            fh = vh,
            minWhiteLuma = MagicPipelineConstants.GALLERY_MIN_CARD_WHITE_LUMA,
          )
        if (blankCheck.isBlankWhiteCard) {
          val detectMs = ((System.nanoTime() - t0Ns) / 1_000_000L).coerceAtLeast(1L)
          Log.d(TAG, "Gallery pure fallback locate OK in ${detectMs}ms")
          return BlankCardProcessor.GalleryLocateOutcome(
            target =
              BlankCardProcessor.VerifiedBlankCardTarget(
                quad = normQuad,
                refinedFromContour = true,
                detectMs = detectMs,
                edgeConfidence = 0.80f,
              ),
            failingStage = "GALLERY_OK",
            attemptedQuad = normQuad,
            debugSummary = "pure=true,candidates=${deduped.size}",
          )
        } else if (
          blankCheck.meanWhiteLuma < MagicPipelineConstants.GALLERY_MIN_CARD_WHITE_LUMA &&
            blankCheck.lumaStd <= MagicPipelineConstants.BLANK_CARD_MAX_LUMA_STD &&
            blankCheck.inkRatio <= MagicPipelineConstants.BLANK_CARD_MAX_INK_RATIO
        ) {
          sawDarkInterior = true
          if (firstDarkQuad == null) firstDarkQuad = normQuad
        }
      }

      val bestSmall =
        dedupCandidates(tooSmallScored, limit = 6).firstOrNull { smallQuad ->
          val pxQuad = toPixelQuad(smallQuad, safeSource.width, safeSource.height)
          val flatBgr = warpQuadToFlatBgr(srcPixels, safeSource.width, safeSource.height, pxQuad, vw, vh)
          LiveCardAnalyzer.evaluateBlankWhiteFaceBgr(
            flatBgr = flatBgr,
            fw = vw,
            fh = vh,
            minWhiteLuma = MagicPipelineConstants.GALLERY_MIN_CARD_WHITE_LUMA,
          ).isBlankWhiteCard
        }

      if (bestSmall != null) {
        return BlankCardProcessor.GalleryLocateOutcome(
          failure = BlankCardProcessor.GalleryLocateFailure.TOO_SMALL,
          failingStage = "GALLERY_CARD_TOO_SMALL",
          attemptedQuad = bestSmall,
          debugSummary = "pure=true,small=${tooSmallScored.size}",
        )
      }

      if (sawDarkInterior) {
        return BlankCardProcessor.GalleryLocateOutcome(
          failure = BlankCardProcessor.GalleryLocateFailure.TOO_DARK_OR_BLURRY,
          failingStage = "GALLERY_CARD_TOO_DARK",
          attemptedQuad = firstDarkQuad ?: deduped.firstOrNull(),
          debugSummary = "pure=true",
        )
      }

      val stage =
        if (deduped.isEmpty()) "GALLERY_NO_CONTOUR_CANDIDATES"
        else "GALLERY_BLANK_FACE_MISMATCH"
      return BlankCardProcessor.GalleryLocateOutcome(
        failure = BlankCardProcessor.GalleryLocateFailure.NOT_FOUND,
        failingStage = stage,
        attemptedQuad = deduped.firstOrNull(),
        debugSummary = "pure=true,candidates=${deduped.size}",
      )
    } finally {
      if (safeSource !== source) safeSource.recycle()
    }
  }

  private fun toPixelQuad(norm: DetectedCardQuad, w: Int, h: Int): DetectedCardQuad =
    DetectedCardQuad(
      topLeft = PointF2D(norm.topLeft.x * w, norm.topLeft.y * h),
      topRight = PointF2D(norm.topRight.x * w, norm.topRight.y * h),
      bottomRight = PointF2D(norm.bottomRight.x * w, norm.bottomRight.y * h),
      bottomLeft = PointF2D(norm.bottomLeft.x * w, norm.bottomLeft.y * h),
    )

  private fun computeSharpnessStats(gray: IntArray, w: Int, h: Int): Pair<Double, Double> {
    if (w < 4 || h < 4) return 0.0 to 0.0
    var count = 0
    var sum = 0.0
    var sumSq = 0.0
    var maxGrad = 0.0
    for (y in 1 until h - 1) {
      val row = y * w
      for (x in 1 until w - 1) {
        val c = gray[row + x]
        val lap =
          (gray[row - w + x] + gray[row + w + x] + gray[row + x - 1] + gray[row + x + 1] - 4 * c).toDouble()
        sum += lap
        sumSq += lap * lap
        count++

        val gx = abs(gray[row + x + 1] - gray[row + x - 1])
        val gy = abs(gray[row + w + x] - gray[row - w + x])
        val grad = 0.5 * (gx + gy)
        if (grad > maxGrad) maxGrad = grad
      }
    }
    if (count == 0) return 0.0 to 0.0
    val mean = sum / count
    val variance = max(0.0, sumSq / count - mean * mean)
    return sqrt(variance) to maxGrad
  }

  private fun computeOtsuThreshold(hist: IntArray, total: Int): Int {
    var sum = 0.0
    for (i in 0 until 256) sum += i * hist[i].toDouble()
    var sumB = 0.0
    var wB = 0
    var maxVar = -1.0
    var bestT = 128
    for (t in 0 until 256) {
      wB += hist[t]
      if (wB == 0) continue
      val wF = total - wB
      if (wF == 0) break
      sumB += t * hist[t].toDouble()
      val mB = sumB / wB
      val mF = (sum - sumB) / wF
      val diff = mB - mF
      val between = wB.toDouble() * wF.toDouble() * diff * diff
      if (between > maxVar) {
        maxVar = between
        bestT = t
      }
    }
    return bestT
  }

  private fun buildCandidateMasks(
    argb: IntArray,
    gray: IntArray,
    w: Int,
    h: Int,
    otsuT: Int,
  ): List<BooleanArray> {
    val total = w * h
    val neutralMask = BooleanArray(total)
    val otsuMask = BooleanArray(total)
    val bright115 = BooleanArray(total)
    val bright155 = BooleanArray(total)
    val bright185 = BooleanArray(total)

    for (i in 0 until total) {
      val c = argb[i]
      val r = (c ushr 16) and 0xFF
      val g = (c ushr 8) and 0xFF
      val b = c and 0xFF
      val spread = max(r, max(g, b)) - min(r, min(g, b))
      val luma = gray[i]
      if (luma >= 92 && spread <= 40) neutralMask[i] = true
      if (luma >= otsuT) otsuMask[i] = true
      if (luma >= 115) bright115[i] = true
      if (luma >= 155) bright155[i] = true
      if (luma >= 185) bright185[i] = true
    }

    val stride = w + 1
    val integral = LongArray((h + 1) * stride)
    for (y in 0 until h) {
      var rowSum = 0L
      val gRow = y * w
      val iRow = (y + 1) * stride
      val prevRow = y * stride
      for (x in 0 until w) {
        rowSum += gray[gRow + x]
        integral[iRow + x + 1] = integral[prevRow + x + 1] + rowSum
      }
    }
    val radius = (min(w, h) / 14).coerceIn(8, 28)
    val adaptiveMask = BooleanArray(total)
    for (y in 0 until h) {
      val y0 = max(0, y - radius)
      val y1 = min(h - 1, y + radius)
      val rowOff = y * w
      for (x in 0 until w) {
        val x0 = max(0, x - radius)
        val x1 = min(w - 1, x + radius)
        val area = ((y1 - y0 + 1) * (x1 - x0 + 1)).toLong()
        val sum =
          integral[(y1 + 1) * stride + (x1 + 1)] -
            integral[y0 * stride + (x1 + 1)] -
            integral[(y1 + 1) * stride + x0] +
            integral[y0 * stride + x0]
        if (gray[rowOff + x] > (sum / area) - 3L) {
          adaptiveMask[rowOff + x] = true
        }
      }
    }

    return listOf(neutralMask, otsuMask, adaptiveMask, bright115, bright155, bright185)
  }

  private fun extractQuadsFromMask(
    mask: BooleanArray,
    argb: IntArray,
    w: Int,
    h: Int,
    imgArea: Double,
    outValid: MutableList<Pair<Double, DetectedCardQuad>>,
    outTooSmall: MutableList<Pair<Double, DetectedCardQuad>>,
  ) {
    val visited = BooleanArray(w * h)
    val queue = IntArray(w * h)
    val minCompPx = (imgArea * 0.004).toInt().coerceAtLeast(36)
    val maxCompPx = (imgArea * MagicPipelineConstants.GALLERY_MAX_AREA_FRACTION).toInt()

    for (start in 0 until w * h) {
      if (!mask[start] || visited[start]) continue
      var head = 0
      var tail = 0
      queue[tail++] = start
      visited[start] = true
      val borderPts = ArrayList<Pt>(512)

      while (head < tail) {
        val idx = queue[head++]
        val x = idx % w
        val y = idx / w
        var isBoundary = (x == 0 || y == 0 || x == w - 1 || y == h - 1)
        if (!isBoundary && (!mask[idx - 1] || !mask[idx + 1] || !mask[idx - w] || !mask[idx + w])) {
          isBoundary = true
        }
        if (isBoundary) borderPts.add(Pt(x.toFloat(), y.toFloat()))

        if (x > 0) {
          val n = idx - 1
          if (mask[n] && !visited[n]) { visited[n] = true; queue[tail++] = n }
        }
        if (x + 1 < w) {
          val n = idx + 1
          if (mask[n] && !visited[n]) { visited[n] = true; queue[tail++] = n }
        }
        if (y > 0) {
          val n = idx - w
          if (mask[n] && !visited[n]) { visited[n] = true; queue[tail++] = n }
        }
        if (y + 1 < h) {
          val n = idx + w
          if (mask[n] && !visited[n]) { visited[n] = true; queue[tail++] = n }
        }
      }

      if (tail < minCompPx || tail > maxCompPx || borderPts.size < 12) continue

      val hull = convexHull(borderPts)
      if (hull.size < 4) continue
      val rect = minAreaRectFromHull(hull) ?: continue
      val orderedPx = DetectedCardQuad.orderPortraitQuad(rect.map { PointF2D(it.x, it.y) })
      if (!GalleryCardLocator.isGalleryQuadGeometryValid(orderedPx)) continue

      val avgW = GalleryCardLocator.quadAvgWidth(orderedPx)
      val avgH = GalleryCardLocator.quadAvgHeight(orderedPx)
      val rectArea = (avgW * avgH).toDouble()
      val compFill = tail.toDouble() / rectArea.coerceAtLeast(1.0)
      if (compFill < 0.62 || compFill > 1.25) continue

      val normQuad =
        DetectedCardQuad(
          topLeft = PointF2D((orderedPx.topLeft.x / w).coerceIn(0f, 1f), (orderedPx.topLeft.y / h).coerceIn(0f, 1f)),
          topRight = PointF2D((orderedPx.topRight.x / w).coerceIn(0f, 1f), (orderedPx.topRight.y / h).coerceIn(0f, 1f)),
          bottomRight = PointF2D((orderedPx.bottomRight.x / w).coerceIn(0f, 1f), (orderedPx.bottomRight.y / h).coerceIn(0f, 1f)),
          bottomLeft = PointF2D((orderedPx.bottomLeft.x / w).coerceIn(0f, 1f), (orderedPx.bottomLeft.y / h).coerceIn(0f, 1f)),
        )
      val longSide = max(avgW, avgH)
      val shortSide = min(avgW, avgH).coerceAtLeast(1f)
      val ratioErr = abs(longSide / shortSide - 1.4f)
      val paperBonus = scoreNeutralWhiteInterior(argb, w, h, orderedPx)
      val areaFrac = rectArea / imgArea
      val score = 10.0 - ratioErr * 5.0 + paperBonus * 6.0 + compFill * 2.5 + min(areaFrac, 0.35) * 3.0

      if (areaFrac < MagicPipelineConstants.GALLERY_MIN_AREA_FRACTION) {
        if (paperBonus >= 0.3f) outTooSmall.add(score to normQuad)
      } else if (areaFrac <= MagicPipelineConstants.GALLERY_MAX_AREA_FRACTION) {
        outValid.add(score to normQuad)
      }
    }
  }

  private fun convexHull(pts: List<Pt>): List<Pt> {
    if (pts.size <= 3) return pts
    val sorted =
      pts.sortedWith { a, b ->
        val cx = a.x.compareTo(b.x)
        if (cx != 0) cx else a.y.compareTo(b.y)
      }
    fun cross(o: Pt, a: Pt, b: Pt): Float = (a.x - o.x) * (b.y - o.y) - (a.y - o.y) * (b.x - o.x)

    val lower = ArrayList<Pt>()
    for (p in sorted) {
      while (lower.size >= 2 && cross(lower[lower.size - 2], lower[lower.size - 1], p) <= 0f) {
        lower.removeAt(lower.size - 1)
      }
      lower.add(p)
    }
    val upper = ArrayList<Pt>()
    for (i in sorted.indices.reversed()) {
      val p = sorted[i]
      while (upper.size >= 2 && cross(upper[upper.size - 2], upper[upper.size - 1], p) <= 0f) {
        upper.removeAt(upper.size - 1)
      }
      upper.add(p)
    }
    lower.removeAt(lower.size - 1)
    upper.removeAt(upper.size - 1)
    lower.addAll(upper)
    return lower
  }

  private fun minAreaRectFromHull(hull: List<Pt>): List<Pt>? {
    if (hull.size < 3) return null
    var bestArea = Double.MAX_VALUE
    var bestCorners: List<Pt>? = null
    for (i in hull.indices) {
      val a = hull[i]
      val b = hull[(i + 1) % hull.size]
      val dx = b.x - a.x
      val dy = b.y - a.y
      val len = hypot(dx, dy)
      if (len < 1e-3f) continue
      val ux = dx / len
      val uy = dy / len
      val vx = -uy
      val vy = ux

      var minU = Float.MAX_VALUE
      var maxU = -Float.MAX_VALUE
      var minV = Float.MAX_VALUE
      var maxV = -Float.MAX_VALUE
      for (p in hull) {
        val u = p.x * ux + p.y * uy
        val v = p.x * vx + p.y * vy
        if (u < minU) minU = u
        if (u > maxU) maxU = u
        if (v < minV) minV = v
        if (v > maxV) maxV = v
      }
      val area = ((maxU - minU).toDouble() * (maxV - minV).toDouble())
      if (area < bestArea) {
        bestArea = area
        bestCorners =
          listOf(
            Pt(ux * minU + vx * minV, uy * minU + vy * minV),
            Pt(ux * maxU + vx * minV, uy * maxU + vy * minV),
            Pt(ux * maxU + vx * maxV, uy * maxU + vy * maxV),
            Pt(ux * minU + vx * maxV, uy * minU + vy * maxV),
          )
      }
    }
    return bestCorners
  }

  private fun scoreNeutralWhiteInterior(argb: IntArray, w: Int, h: Int, q: DetectedCardQuad): Float {
    var whiteSamples = 0
    for (iy in 0 until 4) {
      val v = 0.20f + 0.20f * iy
      val lx = q.topLeft.x + (q.bottomLeft.x - q.topLeft.x) * v
      val ly = q.topLeft.y + (q.bottomLeft.y - q.topLeft.y) * v
      val rx = q.topRight.x + (q.bottomRight.x - q.topRight.x) * v
      val ry = q.topRight.y + (q.bottomRight.y - q.topRight.y) * v
      for (ix in 0 until 4) {
        val u = 0.20f + 0.20f * ix
        val px = (lx + (rx - lx) * u).roundToInt().coerceIn(0, w - 1)
        val py = (ly + (ry - ly) * u).roundToInt().coerceIn(0, h - 1)
        val c = argb[py * w + px]
        val r = (c ushr 16) and 0xFF
        val g = (c ushr 8) and 0xFF
        val b = c and 0xFF
        val luma = 0.299 * r + 0.587 * g + 0.114 * b
        val spread = max(r, max(g, b)) - min(r, min(g, b))
        if (luma >= MagicPipelineConstants.GALLERY_MIN_CARD_WHITE_LUMA && spread <= 40) {
          whiteSamples++
        }
      }
    }
    return whiteSamples / 16f
  }

  private fun dedupCandidates(
    scored: List<Pair<Double, DetectedCardQuad>>,
    limit: Int,
  ): List<DetectedCardQuad> {
    val deduped = ArrayList<DetectedCardQuad>(limit)
    for ((_, q) in scored.sortedByDescending { it.first }) {
      val qCx = (q.topLeft.x + q.topRight.x + q.bottomRight.x + q.bottomLeft.x) * 0.25f
      val qCy = (q.topLeft.y + q.topRight.y + q.bottomRight.y + q.bottomLeft.y) * 0.25f
      val qW = GalleryCardLocator.quadAvgWidth(q)
      val duplicate =
        deduped.any { prev ->
          val pCx = (prev.topLeft.x + prev.topRight.x + prev.bottomRight.x + prev.bottomLeft.x) * 0.25f
          val pCy = (prev.topLeft.y + prev.topRight.y + prev.bottomRight.y + prev.bottomLeft.y) * 0.25f
          val pW = GalleryCardLocator.quadAvgWidth(prev)
          hypot(qCx - pCx, qCy - pCy) < 0.045f && abs(qW - pW) < max(qW, pW) * 0.18f
        }
      if (!duplicate) {
        deduped.add(q)
        if (deduped.size >= limit) break
      }
    }
    return deduped
  }

  private fun warpQuadToFlatBgr(
    srcPixels: IntArray,
    srcW: Int,
    srcH: Int,
    pxQuad: DetectedCardQuad,
    dstW: Int,
    dstH: Int,
  ): ByteArray {
    val dstPts =
      arrayOf(
        Pt(0f, 0f),
        Pt(dstW.toFloat(), 0f),
        Pt(dstW.toFloat(), dstH.toFloat()),
        Pt(0f, dstH.toFloat()),
      )
    val srcPts =
      arrayOf(
        Pt(pxQuad.topLeft.x, pxQuad.topLeft.y),
        Pt(pxQuad.topRight.x, pxQuad.topRight.y),
        Pt(pxQuad.bottomRight.x, pxQuad.bottomRight.y),
        Pt(pxQuad.bottomLeft.x, pxQuad.bottomLeft.y),
      )
    val hMat = computeHomography8(dstPts, srcPts)
    val outBgr = ByteArray(dstW * dstH * 3)
    for (dy in 0 until dstH) {
      for (dx in 0 until dstW) {
        val sx: Float
        val sy: Float
        if (hMat != null) {
          val w = hMat[6] * dx + hMat[7] * dy + 1.0
          val invW = if (abs(w) > 1e-8) 1.0 / w else 1.0
          sx = ((hMat[0] * dx + hMat[1] * dy + hMat[2]) * invW).toFloat()
          sy = ((hMat[3] * dx + hMat[4] * dy + hMat[5]) * invW).toFloat()
        } else {
          val u = dx.toFloat() / dstW.toFloat()
          val v = dy.toFloat() / dstH.toFloat()
          val tx = pxQuad.topLeft.x + (pxQuad.topRight.x - pxQuad.topLeft.x) * u
          val ty = pxQuad.topLeft.y + (pxQuad.topRight.y - pxQuad.topLeft.y) * u
          val bx = pxQuad.bottomLeft.x + (pxQuad.bottomRight.x - pxQuad.bottomLeft.x) * u
          val by = pxQuad.bottomLeft.y + (pxQuad.bottomRight.y - pxQuad.bottomLeft.y) * u
          sx = tx + (bx - tx) * v
          sy = ty + (by - ty) * v
        }
        val ix = sx.roundToInt().coerceIn(0, srcW - 1)
        val iy = sy.roundToInt().coerceIn(0, srcH - 1)
        val c = srcPixels[iy * srcW + ix]
        val p = (dy * dstW + dx) * 3
        outBgr[p] = (c and 0xFF).toByte()
        outBgr[p + 1] = ((c ushr 8) and 0xFF).toByte()
        outBgr[p + 2] = ((c ushr 16) and 0xFF).toByte()
      }
    }
    return outBgr
  }

  private fun computeHomography8(src: Array<Pt>, dst: Array<Pt>): DoubleArray? {
    val a = Array(8) { DoubleArray(9) }
    for (i in 0 until 4) {
      val sx = src[i].x.toDouble()
      val sy = src[i].y.toDouble()
      val dx = dst[i].x.toDouble()
      val dy = dst[i].y.toDouble()

      val r0 = i * 2
      a[r0][0] = sx; a[r0][1] = sy; a[r0][2] = 1.0
      a[r0][6] = -dx * sx; a[r0][7] = -dx * sy; a[r0][8] = dx

      val r1 = r0 + 1
      a[r1][3] = sx; a[r1][4] = sy; a[r1][5] = 1.0
      a[r1][6] = -dy * sx; a[r1][7] = -dy * sy; a[r1][8] = dy
    }
    for (col in 0 until 8) {
      var pivot = col
      var best = abs(a[col][col])
      for (r in col + 1 until 8) {
        val v = abs(a[r][col])
        if (v > best) { best = v; pivot = r }
      }
      if (best < 1e-10) return null
      if (pivot != col) {
        val tmp = a[col]
        a[col] = a[pivot]
        a[pivot] = tmp
      }
      val div = a[col][col]
      for (j in col..8) a[col][j] /= div
      for (r in 0 until 8) {
        if (r == col) continue
        val f = a[r][col]
        if (abs(f) < 1e-12) continue
        for (j in col..8) a[r][j] -= f * a[col][j]
      }
    }
    return DoubleArray(8) { i -> a[i][8] }
  }
}
