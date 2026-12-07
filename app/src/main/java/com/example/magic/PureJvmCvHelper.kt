package com.example.magic

import android.graphics.Bitmap
import android.os.Build
import com.example.model.DetectedCardQuad
import com.example.model.PointF2D
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure-Kotlin / Bitmap computer-vision helpers used strictly in Robolectric host-JVM tests when
 * native Android OpenCV (`libopencv_java4.so`) is unavailable on the Linux host JVM.
 * Production Android devices always load native OpenCV and never take these fallbacks.
 */
internal object PureJvmCvHelper {

  fun isRobolectric(): Boolean = "robolectric".equals(Build.FINGERPRINT, ignoreCase = true)

  fun hasNonZeroSamplePixels(bmp: Bitmap): Boolean {
    if (bmp.width <= 0 || bmp.height <= 0) return false
    val xs = intArrayOf(0, bmp.width / 2, bmp.width - 1, bmp.width / 4, (bmp.width * 3) / 4)
    val ys = intArrayOf(0, bmp.height / 2, bmp.height - 1, bmp.height / 4, (bmp.height * 3) / 4)
    for (i in xs.indices) {
      if (bmp.getPixel(xs[i], ys[i]) != 0) return true
    }
    return false
  }

  fun rotateBitmapByExif(src: Bitmap, exifOrientation: Int): Bitmap {
    val w = src.width
    val h = src.height
    val srcPx = IntArray(w * h)
    src.getPixels(srcPx, 0, w, 0, 0, w, h)
    val (dw, dh) = when (exifOrientation) {
      5, 6, 7, 8 -> h to w
      2, 3, 4 -> w to h
      else -> return src
    }
    val dstPx = IntArray(dw * dh)
    for (y in 0 until h) {
      val sRow = y * w
      for (x in 0 until w) {
        val px = srcPx[sRow + x]
        val (dx, dy) = when (exifOrientation) {
          6 -> (h - 1 - y) to x                  // ROTATE_90
          3 -> (w - 1 - x) to (h - 1 - y)        // ROTATE_180
          8 -> y to (w - 1 - x)                  // ROTATE_270
          2 -> (w - 1 - x) to y                  // FLIP_HORIZONTAL
          4 -> x to (h - 1 - y)                  // FLIP_VERTICAL
          5 -> y to x                            // TRANSPOSE
          7 -> (h - 1 - y) to (w - 1 - x)        // TRANSVERSE
          else -> x to y
        }
        dstPx[dy * dw + dx] = px
      }
    }
    return Bitmap.createBitmap(dstPx, dw, dh, Bitmap.Config.ARGB_8888)
  }

  fun bitmapToBgrBytes(bmp: Bitmap): ByteArray {
    val w = bmp.width
    val h = bmp.height
    val argb = IntArray(w * h)
    bmp.getPixels(argb, 0, w, 0, 0, w, h)
    val bgr = ByteArray(w * h * 3)
    for (i in argb.indices) {
      val c = argb[i]
      val p = i * 3
      bgr[p] = (c and 0xFF).toByte()
      bgr[p + 1] = ((c ushr 8) and 0xFF).toByte()
      bgr[p + 2] = ((c ushr 16) and 0xFF).toByte()
    }
    return bgr
  }

  fun bgrBytesToIntArgb(bgr: ByteArray, pixelCount: Int): IntArray {
    val out = IntArray(pixelCount)
    for (i in 0 until pixelCount) {
      val p = i * 3
      val b = bgr[p].toInt() and 0xFF
      val g = bgr[p + 1].toInt() and 0xFF
      val r = bgr[p + 2].toInt() and 0xFF
      out[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }
    return out
  }

  fun computeHomography(src: Array<PointF2D>, dst: Array<PointF2D>): DoubleArray {
    val a = Array(8) { DoubleArray(8) }
    val b = DoubleArray(8)
    for (i in 0 until 4) {
      val sx = src[i].x.toDouble()
      val sy = src[i].y.toDouble()
      val dx = dst[i].x.toDouble()
      val dy = dst[i].y.toDouble()
      val r0 = i * 2
      a[r0][0] = sx; a[r0][1] = sy; a[r0][2] = 1.0
      a[r0][6] = -dx * sx; a[r0][7] = -dx * sy
      b[r0] = dx

      val r1 = r0 + 1
      a[r1][3] = sx; a[r1][4] = sy; a[r1][5] = 1.0
      a[r1][6] = -dy * sx; a[r1][7] = -dy * sy
      b[r1] = dy
    }
    val sol = solveLinear8x8(a, b) ?: return doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0)
    return doubleArrayOf(sol[0], sol[1], sol[2], sol[3], sol[4], sol[5], sol[6], sol[7], 1.0)
  }

  private fun solveLinear8x8(a: Array<DoubleArray>, b: DoubleArray): DoubleArray? {
    val n = 8
    val m = Array(n) { r -> DoubleArray(n + 1) { c -> if (c < n) a[r][c] else b[r] } }
    for (col in 0 until n) {
      var pivot = col
      for (r in col + 1 until n) if (abs(m[r][col]) > abs(m[pivot][col])) pivot = r
      if (abs(m[pivot][col]) < 1e-10) return null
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

  fun warpPerspectiveBgr(
    src: ByteArray,
    sw: Int,
    sh: Int,
    dstW: Int,
    dstH: Int,
    hDstToSrc: DoubleArray,
    dx0: Int = 0,
    dy0: Int = 0,
    dx1: Int = dstW - 1,
    dy1: Int = dstH - 1,
  ): ByteArray {
    val out = ByteArray(dstW * dstH * 3)
    val h0 = hDstToSrc[0]; val h1 = hDstToSrc[1]; val h2 = hDstToSrc[2]
    val h3 = hDstToSrc[3]; val h4 = hDstToSrc[4]; val h5 = hDstToSrc[5]
    val h6 = hDstToSrc[6]; val h7 = hDstToSrc[7]; val h8 = hDstToSrc[8]
    val maxSx = sw - 1
    val maxSy = sh - 1
    val xStart = dx0.coerceIn(0, dstW - 1)
    val yStart = dy0.coerceIn(0, dstH - 1)
    val xEnd = dx1.coerceIn(xStart, dstW - 1)
    val yEnd = dy1.coerceIn(yStart, dstH - 1)

    for (y in yStart..yEnd) {
      val dstRow = y * dstW
      var xNum = h0 * xStart + h1 * y + h2
      var yNum = h3 * xStart + h4 * y + h5
      var denom = h6 * xStart + h7 * y + h8
      for (x in xStart..xEnd) {
        val invD = 1.0 / (if (abs(denom) > 1e-7) denom else 1e-7)
        val sx = (xNum * invD).toFloat().coerceIn(0f, maxSx.toFloat())
        val sy = (yNum * invD).toFloat().coerceIn(0f, maxSy.toFloat())
        val ix0 = sx.toInt().coerceIn(0, maxSx)
        val iy0 = sy.toInt().coerceIn(0, maxSy)
        val ix1 = min(maxSx, ix0 + 1)
        val iy1 = min(maxSy, iy0 + 1)
        val fx = sx - ix0
        val fy = sy - iy0
        val w00 = (1f - fx) * (1f - fy)
        val w10 = fx * (1f - fy)
        val w01 = (1f - fx) * fy
        val w11 = fx * fy

        val p00 = (iy0 * sw + ix0) * 3
        val p10 = (iy0 * sw + ix1) * 3
        val p01 = (iy1 * sw + ix0) * 3
        val p11 = (iy1 * sw + ix1) * 3
        val dp = (dstRow + x) * 3

        for (c in 0 until 3) {
          val v =
            (src[p00 + c].toInt() and 0xFF) * w00 +
              (src[p10 + c].toInt() and 0xFF) * w10 +
              (src[p01 + c].toInt() and 0xFF) * w01 +
              (src[p11 + c].toInt() and 0xFF) * w11
          out[dp + c] = v.roundToInt().coerceIn(0, 255).toByte()
        }

        xNum += h0; yNum += h3; denom += h6
      }
    }
    return out
  }

  fun warpMaskNearestAndDilate(
    srcMask: ByteArray?,
    sw: Int,
    sh: Int,
    dstW: Int,
    dstH: Int,
    hDstToSrc: DoubleArray,
    dilateRadPx: Int,
  ): BooleanArray? {
    if (srcMask == null || srcMask.size != sw * sh) return null
    val h0 = hDstToSrc[0]; val h1 = hDstToSrc[1]; val h2 = hDstToSrc[2]
    val h3 = hDstToSrc[3]; val h4 = hDstToSrc[4]; val h5 = hDstToSrc[5]
    val h6 = hDstToSrc[6]; val h7 = hDstToSrc[7]; val h8 = hDstToSrc[8]
    val bin = ByteArray(dstW * dstH)

    for (y in 0 until dstH) {
      val dstRow = y * dstW
      var xNum = h1 * y + h2
      var yNum = h4 * y + h5
      var denom = h7 * y + h8
      for (x in 0 until dstW) {
        val invD = 1.0 / (if (abs(denom) > 1e-7) denom else 1e-7)
        val sx = (xNum * invD).roundToInt()
        val sy = (yNum * invD).roundToInt()
        if (sx in 0 until sw && sy in 0 until sh && (srcMask[sy * sw + sx].toInt() and 0xFF) >= 32) {
          bin[dstRow + x] = 255.toByte()
        }
        xNum += h0; yNum += h3; denom += h6
      }
    }
    val dilated = if (dilateRadPx > 0) MediaPipeHandSegmenter.dilateMaskPure(bin, dstW, dstH, dilateRadPx) else bin
    return BooleanArray(dstW * dstH) { idx -> (dilated[idx].toInt() and 0xFF) >= 128 }
  }

  fun resizeBgrBilinear(src: ByteArray, sw: Int, sh: Int, dw: Int, dh: Int): ByteArray {
    if (sw == dw && sh == dh) return src.copyOf()
    val out = ByteArray(dw * dh * 3)
    val scaleX = if (dw > 1) (sw - 1).toFloat() / (dw - 1) else 0f
    val scaleY = if (dh > 1) (sh - 1).toFloat() / (dh - 1) else 0f
    for (y in 0 until dh) {
      val sy = y * scaleY
      val iy0 = sy.toInt().coerceIn(0, sh - 1)
      val iy1 = min(sh - 1, iy0 + 1)
      val fy = sy - iy0
      val dstRow = y * dw
      for (x in 0 until dw) {
        val sx = x * scaleX
        val ix0 = sx.toInt().coerceIn(0, sw - 1)
        val ix1 = min(sw - 1, ix0 + 1)
        val fx = sx - ix0
        val w00 = (1f - fx) * (1f - fy)
        val w10 = fx * (1f - fy)
        val w01 = (1f - fx) * fy
        val w11 = fx * fy
        val p00 = (iy0 * sw + ix0) * 3
        val p10 = (iy0 * sw + ix1) * 3
        val p01 = (iy1 * sw + ix0) * 3
        val p11 = (iy1 * sw + ix1) * 3
        val dp = (dstRow + x) * 3
        for (c in 0 until 3) {
          val v =
            (src[p00 + c].toInt() and 0xFF) * w00 +
              (src[p10 + c].toInt() and 0xFF) * w10 +
              (src[p01 + c].toInt() and 0xFF) * w01 +
              (src[p11 + c].toInt() and 0xFF) * w11
          out[dp + c] = v.roundToInt().coerceIn(0, 255).toByte()
        }
      }
    }
    return out
  }

  fun gaussianBlurBgr(src: ByteArray, w: Int, h: Int, sigma: Double): ByteArray {
    if (sigma <= 0.15) return src.copyOf()
    val kRad = ceil(sigma * 2.2).toInt().coerceIn(1, 8)
    val k = FloatArray(kRad * 2 + 1)
    var kSum = 0f
    for (i in -kRad..kRad) {
      val v = exp(-(i * i) / (2.0 * sigma * sigma)).toFloat()
      k[i + kRad] = v; kSum += v
    }
    for (i in k.indices) k[i] /= kSum

    val tmp = FloatArray(w * h * 3)
    for (y in 0 until h) {
      val rowOff = y * w
      for (x in 0 until w) {
        var sb = 0f; var sg = 0f; var sr = 0f
        for (dx in -kRad..kRad) {
          val sx = (x + dx).coerceIn(0, w - 1)
          val p = (rowOff + sx) * 3
          val wt = k[dx + kRad]
          sb += (src[p].toInt() and 0xFF) * wt
          sg += (src[p + 1].toInt() and 0xFF) * wt
          sr += (src[p + 2].toInt() and 0xFF) * wt
        }
        val dp = (rowOff + x) * 3
        tmp[dp] = sb; tmp[dp + 1] = sg; tmp[dp + 2] = sr
      }
    }

    val out = ByteArray(w * h * 3)
    for (y in 0 until h) {
      val rowOff = y * w
      for (x in 0 until w) {
        var sb = 0f; var sg = 0f; var sr = 0f
        for (dy in -kRad..kRad) {
          val sy = (y + dy).coerceIn(0, h - 1)
          val p = (sy * w + x) * 3
          val wt = k[dy + kRad]
          sb += tmp[p] * wt; sg += tmp[p + 1] * wt; sr += tmp[p + 2] * wt
        }
        val dp = (rowOff + x) * 3
        out[dp] = sb.roundToInt().coerceIn(0, 255).toByte()
        out[dp + 1] = sg.roundToInt().coerceIn(0, 255).toByte()
        out[dp + 2] = sr.roundToInt().coerceIn(0, 255).toByte()
      }
    }
    return out
  }

  fun blurredShiftMask(
    srcMask: ByteArray,
    w: Int,
    h: Int,
    dx: Int,
    dy: Int,
    sigma: Double,
  ): ByteArray {
    val shifted = ByteArray(w * h)
    for (y in 0 until h) {
      val sy = y - dy
      if (sy !in 0 until h) continue
      val dstRow = y * w
      val srcRow = sy * w
      for (x in 0 until w) {
        val sx = x - dx
        if (sx in 0 until w) shifted[dstRow + x] = srcMask[srcRow + sx]
      }
    }
    val kRad = ceil(sigma * 2.0).toInt().coerceIn(1, 8)
    val k = FloatArray(kRad * 2 + 1)
    var kSum = 0f
    for (i in -kRad..kRad) {
      val v = exp(-(i * i) / (2.0 * sigma * sigma)).toFloat()
      k[i + kRad] = v; kSum += v
    }
    for (i in k.indices) k[i] /= kSum

    val tmp = FloatArray(w * h)
    for (y in 0 until h) {
      val row = y * w
      for (x in 0 until w) {
        var acc = 0f
        for (kx in -kRad..kRad) {
          val sx = x + kx
          if (sx in 0 until w) acc += (shifted[row + sx].toInt() and 0xFF) * k[kx + kRad]
        }
        tmp[row + x] = acc
      }
    }
    val out = ByteArray(w * h)
    for (y in 0 until h) {
      val row = y * w
      for (x in 0 until w) {
        var acc = 0f
        for (ky in -kRad..kRad) {
          val sy = y + ky
          if (sy in 0 until h) acc += tmp[sy * w + x] * k[ky + kRad]
        }
        out[row + x] = acc.roundToInt().coerceIn(0, 255).toByte()
      }
    }
    return out
  }

  /**
   * Pure-Kotlin card quad locator for Robolectric host-JVM benchmark & integration tests when native
   * OpenCV `.so` is absent. Locates both Blank white cards and printed Joker cards (via hole-filled
   * neutral paper mask + 4-edge gradient refinement + Otsu white-wall ink/bevel fallback).
   */
  fun locateCardQuadPure(
    source: Bitmap,
    guideQuad: DetectedCardQuad? = null,
    isJoker: Boolean = false,
  ): DetectedCardQuad? {
    val maxDim = 240
    val scale = min(1f, maxDim.toFloat() / max(source.width, source.height).toFloat())
    val sw = (source.width * scale).roundToInt().coerceAtLeast(48)
    val sh = (source.height * scale).roundToInt().coerceAtLeast(48)
    val small = Bitmap.createScaledBitmap(source, sw, sh, true)
    val bgr = bitmapToBgrBytes(small)
    small.recycle()

    val n = sw * sh
    val gray = IntArray(n)
    val paperScore = IntArray(n)
    val isSkin = BooleanArray(n)

    for (i in 0 until n) {
      val p = i * 3
      val b = bgr[p].toInt() and 0xFF
      val g = bgr[p + 1].toInt() and 0xFF
      val r = bgr[p + 2].toInt() and 0xFF
      val luma = (299 * r + 587 * g + 114 * b) / 1000
      val spread = max(r, max(g, b)) - min(r, min(g, b))
      gray[i] = luma
      paperScore[i] = (luma - (spread * 11) / 10).coerceIn(0, 255)
      val cb = 128f - 0.168736f * r - 0.331264f * g + 0.5f * b
      val cr = 128f + 0.5f * r - 0.418688f * g - 0.081312f * b
      isSkin[i] = r >= b + 16 && cb in 74f..131f && cr in 132f..182f
    }

    val thresh = computeOtsuThreshold(paperScore)
    var brightFrac = 0
    var borderBright = 0
    var borderTotal = 0
    val borderW = max(4, (sw * 0.08f).roundToInt())
    val borderH = max(4, (sh * 0.08f).roundToInt())
    for (y in 0 until sh) {
      val rowOff = y * sw
      val inBorderY = y < borderH || y >= sh - borderH
      for (x in 0 until sw) {
        val i = rowOff + x
        val isB = !isSkin[i] && paperScore[i] >= thresh
        if (isB) brightFrac++
        if (inBorderY || x < borderW || x >= sw - borderW) {
          borderTotal++
          if (isB) borderBright++
        }
      }
    }

    val brightRatio = brightFrac.toFloat() / n
    val borderBrightRatio = if (borderTotal > 0) borderBright.toFloat() / borderTotal else 0f
    val likelyWhiteWall = brightRatio > 0.62f && borderBrightRatio > 0.56f

    fun extractMaskForThreshold(t: Int, breakStrongEdges: Boolean): ByteArray {
      val mask = ByteArray(n)
      for (y in 1 until sh - 1) {
        val row = y * sw
        for (x in 1 until sw - 1) {
          val i = row + x
          if (isSkin[i] || paperScore[i] < t) continue
          if (breakStrongEdges) {
            val gx = abs(gray[i + 1] - gray[i - 1])
            val gy = abs(gray[i + sw] - gray[i - sw])
            if (max(gx, gy) >= 10) continue
          }
          mask[i] = 255.toByte()
        }
      }
      val closed = MediaPipeHandSegmenter.morphologicalClosePure(mask, sw, sh, 1)
      return if (isJoker) {
        MediaPipeHandSegmenter.floodFillHolesPure(
          closed,
          sw,
          sh,
          maxHolePixels = (n * 0.25).toInt().coerceAtLeast(120),
        )
      } else {
        closed
      }
    }

    var bestBox: IntArray? = null
    if (!likelyWhiteWall) {
      val candidateThreshOffsets = listOf(24 to true, 12 to true, 0 to true, 44 to true, 24 to false, 12 to false, 0 to false, -14 to true)
      for ((offset, edgeBreak) in candidateThreshOffsets) {
        val t = (thresh + offset).coerceIn(45, 235)
        val mask = extractMaskForThreshold(t, edgeBreak)
        val box = findLargestPlausibleCardComponent(mask, sw, sh, minAreaFrac = 0.03f, maxAreaFrac = 0.74f)
        if (box != null) {
          bestBox = box
          break
        }
      }
    }

    if (bestBox == null && likelyWhiteWall && isJoker) {
      val artMask = ByteArray(n)
      for (y in 4 until sh - 4) {
        for (x in 4 until sw - 4) {
          val idx = y * sw + x
          if (isSkin[idx]) continue
          val p = idx * 3
          val b = bgr[p].toInt() and 0xFF
          val g = bgr[p + 1].toInt() and 0xFF
          val r = bgr[p + 2].toInt() and 0xFF
          val spread = max(r, max(g, b)) - min(r, min(g, b))
          if (gray[idx] < 178 || spread >= 26) artMask[idx] = 255.toByte()
        }
      }
      val closeRad = max(6, min(sw, sh) / 22)
      val closedArt = MediaPipeHandSegmenter.morphologicalClosePure(artMask, sw, sh, closeRad)
      val box = findLargestPlausibleCardComponent(closedArt, sw, sh, minAreaFrac = 0.015f, maxAreaFrac = 0.65f, expectArtwork = true)
      if (box != null) {
        val aw = box[2] - box[0] + 1
        val ah = box[3] - box[1] + 1
        val expL = (box[0] - aw * 0.14f).roundToInt().coerceIn(0, sw - 2)
        val expR = (box[2] + aw * 0.14f).roundToInt().coerceIn(expL + 10, sw - 1)
        val expT = (box[1] - ah * 0.10f).roundToInt().coerceIn(0, sh - 2)
        val expB = (box[3] + ah * 0.10f).roundToInt().coerceIn(expT + 14, sh - 1)
        bestBox = intArrayOf(expL, expT, expR, expB)
      }
    }

    if (bestBox == null && likelyWhiteWall) {
      val ringWall = ByteArray(n)
      val medLuma = gray.sorted()[n / 2]
      for (y in 2 until sh - 2) {
        for (x in 2 until sw - 2) {
          val idx = y * sw + x
          if (!isSkin[idx] && gray[idx] >= medLuma - 2) {
            val gx = abs(gray[idx + 1] - gray[idx - 1])
            val gy = abs(gray[idx + sw] - gray[idx - sw])
            if (gx < 10 && gy < 10) ringWall[idx] = 255.toByte()
          }
        }
      }
      bestBox = findLargestPlausibleCardComponent(ringWall, sw, sh, minAreaFrac = 0.04f, maxAreaFrac = 0.56f)
    }

    if (bestBox == null) {
      // Final relaxed edge-broken paper pass (accepts cards filling large frames or with slight glare/tilt)
      for ((offset, edgeBreak) in listOf(36 to true, -8 to true, 16 to false, 0 to false)) {
        val t = (thresh + offset).coerceIn(45, 235)
        val mask = extractMaskForThreshold(t, edgeBreak)
        val box = findLargestPlausibleCardComponent(mask, sw, sh, minAreaFrac = 0.03f, maxAreaFrac = 0.80f)
        if (box != null) {
          bestBox = box
          break
        }
      }
    }

    if (bestBox == null) {
      return guideQuad
    }

    val bx0 = bestBox[0].toFloat() / sw
    val by0 = bestBox[1].toFloat() / sh
    val bx1 = bestBox[2].toFloat() / sw
    val by1 = bestBox[3].toFloat() / sh
    val coarse = DetectedCardQuad.orderPortraitQuad(
      listOf(
        PointF2D(bx0, by0),
        PointF2D(bx1, by0),
        PointF2D(bx1, by1),
        PointF2D(bx0, by1),
      ),
    )

    // Refine 4 edges with fast RANSAC line fitting at low res when not white-wall
    val corners = listOf(
      PointF2D(bestBox[0].toFloat(), bestBox[1].toFloat()),
      PointF2D(bestBox[2].toFloat(), bestBox[1].toFloat()),
      PointF2D(bestBox[2].toFloat(), bestBox[3].toFloat()),
      PointF2D(bestBox[0].toFloat(), bestBox[3].toFloat()),
    )
    val qCx = corners.map { it.x }.average().toFloat()
    val qCy = corners.map { it.y }.average().toFloat()
    val lines = arrayOfNulls<BlankCardProcessor.FittedLine2D>(4)
    val edgeScan = 6

    for (e in 0 until 4) {
      val a = corners[e]; val b = corners[(e + 1) % 4]
      val edx = b.x - a.x; val edy = b.y - a.y
      val len = hypot(edx, edy).coerceAtLeast(1f)
      var nx = edy / len; var ny = -edx / len
      val mx = (a.x + b.x) * 0.5f; val my = (a.y + b.y) * 0.5f
      if ((mx - qCx) * nx + (my - qCy) * ny < 0f) { nx = -nx; ny = -ny }
      val pts = ArrayList<BlankCardProcessor.EdgeSamplePoint>(20)
      for (k in 0 until 20) {
        val t = 0.14f + 0.72f * k / 19f
        val px = a.x + edx * t; val py = a.y + edy * t
        val cxi = px.roundToInt().coerceIn(0, sw - 1); val cyi = py.roundToInt().coerceIn(0, sh - 1)
        if (isSkin[cyi * sw + cxi]) continue
        var bestS = 0; var bestScore = 0f
        for (s in -edgeScan..edgeScan) {
          val gx = (px + nx * s).roundToInt().coerceIn(2, sw - 3)
          val gy = (py + ny * s).roundToInt().coerceIn(2, sh - 3)
          val inX = (gx - nx * 2f).roundToInt().coerceIn(0, sw - 1)
          val inY = (gy - ny * 2f).roundToInt().coerceIn(0, sh - 1)
          val outX = (gx + nx * 2f).roundToInt().coerceIn(0, sw - 1)
          val outY = (gy + ny * 2f).roundToInt().coerceIn(0, sh - 1)
          val gIn = gray[inY * sw + inX]
          val gOut = gray[outY * sw + outX]
          val gMid = gray[gy * sw + gx]
          val score = max((gIn - gOut).toFloat(), min(gIn, gOut) - gMid.toFloat())
          if (score > bestScore) { bestScore = score; bestS = s }
        }
        if (bestScore >= 6f) {
          pts.add(BlankCardProcessor.EdgeSamplePoint(px + nx * bestS, py + ny * bestS, bestScore / 15f))
        }
      }
      lines[e] = BlankCardProcessor.fitLineRansac2D(pts, seed = 0x55AA00L + e, inlierThresholdPx = 1.6f, totalStations = 20)
    }

    val l0 = lines[0]; val l1 = lines[1]; val l2 = lines[2]; val l3 = lines[3]
    if (l0 != null && l1 != null && l2 != null && l3 != null) {
      val tl = BlankCardProcessor.intersectLines2D(l3, l0)
      val tr = BlankCardProcessor.intersectLines2D(l0, l1)
      val br = BlankCardProcessor.intersectLines2D(l1, l2)
      val bl = BlankCardProcessor.intersectLines2D(l2, l3)
      if (tl != null && tr != null && br != null && bl != null) {
        val normQuad = DetectedCardQuad.orderPortraitQuad(
          listOf(
            PointF2D((tl.x / sw).coerceIn(0.01f, 0.99f), (tl.y / sh).coerceIn(0.01f, 0.99f)),
            PointF2D((tr.x / sw).coerceIn(0.01f, 0.99f), (tr.y / sh).coerceIn(0.01f, 0.99f)),
            PointF2D((br.x / sw).coerceIn(0.01f, 0.99f), (br.y / sh).coerceIn(0.01f, 0.99f)),
            PointF2D((bl.x / sw).coerceIn(0.01f, 0.99f), (bl.y / sh).coerceIn(0.01f, 0.99f)),
          ),
        )
        val x0 = normQuad.topLeft.x; val y0 = normQuad.topLeft.y
        val x1 = normQuad.topRight.x; val y1 = normQuad.topRight.y
        val x2 = normQuad.bottomRight.x; val y2 = normQuad.bottomRight.y
        val x3 = normQuad.bottomLeft.x; val y3 = normQuad.bottomLeft.y
        val areaFrac = 0.5f * abs((x0 * y1 - x1 * y0) + (x1 * y2 - x2 * y1) + (x2 * y3 - x3 * y2) + (x3 * y0 - x0 * y3))
        if (normQuad.isValidConvexQuad() && areaFrac in 0.03f..0.78f) {
          return normQuad
        }
      }
    }
    return coarse
  }

  private fun computeOtsuThreshold(values: IntArray): Int {
    val hist = IntArray(256)
    for (v in values) hist[v.coerceIn(0, 255)]++
    val total = values.size.toDouble()
    var sum = 0.0
    for (i in 0..255) sum += i * hist[i]
    var sumB = 0.0; var wB = 0.0; var maxVar = -1.0; var bestT = 128
    for (t in 0..255) {
      wB += hist[t]
      if (wB <= 0.0) continue
      val wF = total - wB
      if (wF <= 0.0) break
      sumB += t * hist[t]
      val mB = sumB / wB
      val mF = (sum - sumB) / wF
      val between = wB * wF * (mB - mF) * (mB - mF)
      if (between > maxVar) { maxVar = between; bestT = t }
    }
    return bestT
  }

  private fun findLargestPlausibleCardComponent(
    mask: ByteArray,
    w: Int,
    h: Int,
    minAreaFrac: Float,
    maxAreaFrac: Float,
    expectArtwork: Boolean = false,
  ): IntArray? {
    val n = w * h
    val visited = BooleanArray(n)
    val queue = IntArray(n)
    var bestScore = -1.0
    var bestBox: IntArray? = null

    for (start in 0 until n) {
      if (visited[start] || (mask[start].toInt() and 0xFF) < 128) continue
      var qh = 0; var qt = 0
      visited[start] = true; queue[qt++] = start
      var minX = w; var maxX = 0; var minY = h; var maxY = 0
      while (qh < qt) {
        val idx = queue[qh++]
        val cx = idx % w; val cy = idx / w
        if (cx < minX) minX = cx; if (cx > maxX) maxX = cx
        if (cy < minY) minY = cy; if (cy > maxY) maxY = cy
        if (cx > 0 && !visited[idx - 1] && (mask[idx - 1].toInt() and 0xFF) >= 128) {
          visited[idx - 1] = true; queue[qt++] = idx - 1
        }
        if (cx + 1 < w && !visited[idx + 1] && (mask[idx + 1].toInt() and 0xFF) >= 128) {
          visited[idx + 1] = true; queue[qt++] = idx + 1
        }
        if (cy > 0 && !visited[idx - w] && (mask[idx - w].toInt() and 0xFF) >= 128) {
          visited[idx - w] = true; queue[qt++] = idx - w
        }
        if (cy + 1 < h && !visited[idx + w] && (mask[idx + w].toInt() and 0xFF) >= 128) {
          visited[idx + w] = true; queue[qt++] = idx + w
        }
      }
      val bw = maxX - minX + 1
      val bh = maxY - minY + 1
      if (bw < 16 || bh < 20) continue
      val areaFrac = qt.toFloat() / n
      if (areaFrac < minAreaFrac || areaFrac > maxAreaFrac) continue
      val boxFrac = (bw * bh).toFloat() / n
      val fillRatio = qt.toFloat() / (bw * bh)
      val ratio = min(bw, bh).toFloat() / max(bw, bh).toFloat()
      if (ratio < 0.35f) continue
      if (!expectArtwork) {
        val borderTouches =
          (if (minX <= 2) 1 else 0) +
            (if (maxX >= w - 3) 1 else 0) +
            (if (minY <= 2) 1 else 0) +
            (if (maxY >= h - 3) 1 else 0)
        if (borderTouches >= 3 || (borderTouches >= 2 && boxFrac > 0.78f)) continue
        if (fillRatio < 0.58f) continue
      }
      val ratioPenalty = abs(ratio - MagicPipelineConstants.CARD_ASPECT_RATIO)
      val fillBonus = if (expectArtwork) fillRatio * 0.4 else fillRatio * 1.4
      val score = boxFrac * 2.0 + fillBonus - ratioPenalty * 1.5
      if (score > bestScore) {
        bestScore = score
        bestBox = intArrayOf(minX, minY, maxX, maxY)
      }
    }
    return bestBox
  }
}
