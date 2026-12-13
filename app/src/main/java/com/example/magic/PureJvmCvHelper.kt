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

  fun resizeBitmapBilinear(src: Bitmap, dstW: Int, dstH: Int): Bitmap {
    if (src.width == dstW && src.height == dstH) return src
    val sw = src.width
    val sh = src.height
    val srcPx = IntArray(sw * sh)
    src.getPixels(srcPx, 0, sw, 0, 0, sw, sh)
    val dstPx = IntArray(dstW * dstH)
    val scaleX = if (dstW > 1) (sw - 1).toFloat() / (dstW - 1) else 0f
    val scaleY = if (dstH > 1) (sh - 1).toFloat() / (dstH - 1) else 0f
    for (y in 0 until dstH) {
      val sy = y * scaleY
      val iy0 = sy.toInt().coerceIn(0, sh - 1)
      val iy1 = min(sh - 1, iy0 + 1)
      val fy = sy - iy0
      val row0 = iy0 * sw
      val row1 = iy1 * sw
      val dstRow = y * dstW
      for (x in 0 until dstW) {
        val sx = x * scaleX
        val ix0 = sx.toInt().coerceIn(0, sw - 1)
        val ix1 = min(sw - 1, ix0 + 1)
        val fx = sx - ix0
        val w00 = (1f - fx) * (1f - fy)
        val w10 = fx * (1f - fy)
        val w01 = (1f - fx) * fy
        val w11 = fx * fy
        val c00 = srcPx[row0 + ix0]
        val c10 = srcPx[row0 + ix1]
        val c01 = srcPx[row1 + ix0]
        val c11 = srcPx[row1 + ix1]
        val a = (((c00 ushr 24) and 0xFF) * w00 + ((c10 ushr 24) and 0xFF) * w10 + ((c01 ushr 24) and 0xFF) * w01 + ((c11 ushr 24) and 0xFF) * w11).roundToInt().coerceIn(0, 255)
        val r = (((c00 ushr 16) and 0xFF) * w00 + ((c10 ushr 16) and 0xFF) * w10 + ((c01 ushr 16) and 0xFF) * w01 + ((c11 ushr 16) and 0xFF) * w11).roundToInt().coerceIn(0, 255)
        val g = (((c00 ushr 8) and 0xFF) * w00 + ((c10 ushr 8) and 0xFF) * w10 + ((c01 ushr 8) and 0xFF) * w01 + ((c11 ushr 8) and 0xFF) * w11).roundToInt().coerceIn(0, 255)
        val b = ((c00 and 0xFF) * w00 + (c10 and 0xFF) * w10 + (c01 and 0xFF) * w01 + (c11 and 0xFF) * w11).roundToInt().coerceIn(0, 255)
        dstPx[dstRow + x] = (a shl 24) or (r shl 16) or (g shl 8) or b
      }
    }
    return Bitmap.createBitmap(dstPx, dstW, dstH, Bitmap.Config.ARGB_8888)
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
    val maxDim = 360
    val scale = min(1f, maxDim.toFloat() / max(source.width, source.height).toFloat())
    val sw = (source.width * scale).roundToInt().coerceAtLeast(48)
    val sh = (source.height * scale).roundToInt().coerceAtLeast(48)
    val fullPx = IntArray(source.width * source.height)
    source.getPixels(fullPx, 0, source.width, 0, 0, source.width, source.height)

    val n = sw * sh
    val bgr = ByteArray(n * 3)
    val gray = IntArray(n)
    val paperScore = IntArray(n)
    val isSkin = BooleanArray(n)

    for (y in 0 until sh) {
      val fy = ((y + 0.5f) * source.height / sh).toInt().coerceIn(0, source.height - 1)
      val srcRow = fy * source.width
      val dstRow = y * sw
      for (x in 0 until sw) {
        val fx = ((x + 0.5f) * source.width / sw).toInt().coerceIn(0, source.width - 1)
        val c = fullPx[srcRow + fx]
        val r = (c ushr 16) and 0xFF
        val g = (c ushr 8) and 0xFF
        val b = c and 0xFF
        val i = dstRow + x
        val p = i * 3
        bgr[p] = b.toByte(); bgr[p + 1] = g.toByte(); bgr[p + 2] = r.toByte()
        val luma = (299 * r + 587 * g + 114 * b) / 1000
        val spread = max(r, max(g, b)) - min(r, min(g, b))
        gray[i] = luma
        paperScore[i] = (luma - (spread * 11) / 10).coerceIn(0, 255)
        val cb = 128f - 0.168736f * r - 0.331264f * g + 0.5f * b
        val cr = 128f + 0.5f * r - 0.418688f * g - 0.081312f * b
        isSkin[i] = r >= b + 16 && cb in 74f..131f && cr in 132f..182f
      }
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

    fun extractMaskForThreshold(
      t: Int,
      breakStrongEdges: Boolean,
      closeRad: Int = if (isJoker) 2 else 1,
      gradThresh: Int = 11,
      openRad: Int = 0,
    ): ByteArray {
      val mask = ByteArray(n)
      val edgeBarrier = if (breakStrongEdges) BooleanArray(n) else null
      for (y in 1 until sh - 1) {
        val row = y * sw
        for (x in 1 until sw - 1) {
          val i = row + x
          if (isSkin[i] || paperScore[i] < t) continue
          if (edgeBarrier != null) {
            val gx = abs(gray[i + 1] - gray[i - 1])
            val gy = abs(gray[i + sw] - gray[i - sw])
            if (max(gx, gy) >= gradThresh) {
              edgeBarrier[i] = true
              continue
            }
          }
          mask[i] = 255.toByte()
        }
      }
      val opened =
        if (openRad > 0) {
          val eroded = MediaPipeHandSegmenter.erodeMaskPure(mask, sw, sh, openRad)
          MediaPipeHandSegmenter.dilateMaskPure(eroded, sw, sh, openRad)
        } else {
          mask
        }
      val closed = MediaPipeHandSegmenter.morphologicalClosePure(opened, sw, sh, closeRad)
      if (edgeBarrier != null) {
        for (i in 0 until n) {
          if (edgeBarrier[i]) closed[i] = 0
        }
      }
      return if (isJoker) {
        MediaPipeHandSegmenter.floodFillHolesPure(
          closed,
          sw,
          sh,
          maxHolePixels = (n * 0.36).toInt().coerceAtLeast(160),
        )
      } else {
        closed
      }
    }

    data class ScoredCandidate(
      val comp: ComponentQuadResult,
      val seedQuad: DetectedCardQuad,
      val validLines: Int,
      val score: Float,
    )

    fun evaluateCandidate(comp: ComponentQuadResult): ScoredCandidate {
      val corners = listOf(
        comp.orientedQuadPx.topLeft,
        comp.orientedQuadPx.topRight,
        comp.orientedQuadPx.bottomRight,
        comp.orientedQuadPx.bottomLeft,
      )
      val orderedCornersPx = DetectedCardQuad.orderPortraitQuad(corners)
      val coarse = DetectedCardQuad(
        topLeft = PointF2D((orderedCornersPx.topLeft.x / sw).coerceIn(0.01f, 0.99f), (orderedCornersPx.topLeft.y / sh).coerceIn(0.01f, 0.99f)),
        topRight = PointF2D((orderedCornersPx.topRight.x / sw).coerceIn(0.01f, 0.99f), (orderedCornersPx.topRight.y / sh).coerceIn(0.01f, 0.99f)),
        bottomRight = PointF2D((orderedCornersPx.bottomRight.x / sw).coerceIn(0.01f, 0.99f), (orderedCornersPx.bottomRight.y / sh).coerceIn(0.01f, 0.99f)),
        bottomLeft = PointF2D((orderedCornersPx.bottomLeft.x / sw).coerceIn(0.01f, 0.99f), (orderedCornersPx.bottomLeft.y / sh).coerceIn(0.01f, 0.99f)),
      )
      val qCx = corners.map { it.x }.average().toFloat()
      val qCy = corners.map { it.y }.average().toFloat()
      val centerGray = gray[qCy.roundToInt().coerceIn(0, sh - 1) * sw + qCx.roundToInt().coerceIn(0, sw - 1)]
      val lines = arrayOfNulls<BlankCardProcessor.FittedLine2D>(4)
      val edgeScan = 8

      for (e in 0 until 4) {
        val a = corners[e]; val b = corners[(e + 1) % 4]
        val edx = b.x - a.x; val edy = b.y - a.y
        val len = hypot(edx, edy).coerceAtLeast(1f)
        var nx = edy / len; var ny = -edx / len
        val mx = (a.x + b.x) * 0.5f; val my = (a.y + b.y) * 0.5f
        if ((mx - qCx) * nx + (my - qCy) * ny < 0f) { nx = -nx; ny = -ny }
        val pts = ArrayList<BlankCardProcessor.EdgeSamplePoint>(24)
        for (k in 0 until 24) {
          val t = 0.12f + 0.76f * k / 23f
          val px = a.x + edx * t; val py = a.y + edy * t
          val cxi = px.roundToInt().coerceIn(0, sw - 1); val cyi = py.roundToInt().coerceIn(0, sh - 1)
          val inxi = (px - nx * 3f).roundToInt().coerceIn(0, sw - 1)
          val inyi = (py - ny * 3f).roundToInt().coerceIn(0, sh - 1)
          if (isSkin[cyi * sw + cxi] && isSkin[inyi * sw + inxi]) continue
          var bestS = 0; var bestScore = 0f
          for (s in -edgeScan..edgeScan) {
            val gx = (px + nx * s).roundToInt().coerceIn(3, sw - 4)
            val gy = (py + ny * s).roundToInt().coerceIn(3, sh - 4)
            val inX = (gx - nx * 2f).roundToInt().coerceIn(0, sw - 1)
            val inY = (gy - ny * 2f).roundToInt().coerceIn(0, sw - 1)
            val outX = (gx + nx * 2f).roundToInt().coerceIn(0, sw - 1)
            val outY = (gy + ny * 2f).roundToInt().coerceIn(0, sw - 1)
            val farOutX = (gx + nx * 4.5f).roundToInt().coerceIn(0, sw - 1)
            val farOutY = (gy + ny * 4.5f).roundToInt().coerceIn(0, sw - 1)
            val gIn = gray[inY * sw + inX]
            val gOut = gray[outY * sw + outX]
            val gFarOut = gray[farOutY * sw + farOutX]
            val pScoreOut = paperScore[outY * sw + outX]
            val pScoreFarOut = paperScore[farOutY * sw + farOutX]
            val step = (gIn - gOut).toFloat()
            val stillWhiteOut = pScoreOut >= centerGray * 0.75f && pScoreFarOut >= centerGray * 0.75f && abs(gIn - gFarOut) < 16
            val score =
              when {
                gIn < centerGray * 0.45f -> 0f
                stillWhiteOut -> step * 0.25f
                else -> step
              }
            if (score > bestScore) { bestScore = score; bestS = s }
          }
          if (bestScore >= 6f) {
            pts.add(BlankCardProcessor.EdgeSamplePoint(px + nx * bestS, py + ny * bestS, bestScore / 15f))
          }
        }
        lines[e] = BlankCardProcessor.fitLineRansac2D(pts, seed = 0x55AA00L + e, inlierThresholdPx = 1.6f, totalStations = 24)
      }

      var seedQuad = coarse
      val l0 = lines[0]; val l1 = lines[1]; val l2 = lines[2]; val l3 = lines[3]
      if (l0 != null && l1 != null && l2 != null && l3 != null) {
        val tl = BlankCardProcessor.intersectLines2D(l3, l0)
        val tr = BlankCardProcessor.intersectLines2D(l0, l1)
        val br = BlankCardProcessor.intersectLines2D(l1, l2)
        val bl = BlankCardProcessor.intersectLines2D(l2, l3)
        if (tl != null && tr != null && br != null && bl != null) {
          val orderedPx = DetectedCardQuad.orderPortraitQuad(listOf(tl, tr, br, bl))
          val normQuad = DetectedCardQuad(
            topLeft = PointF2D((orderedPx.topLeft.x / sw).coerceIn(0.01f, 0.99f), (orderedPx.topLeft.y / sh).coerceIn(0.01f, 0.99f)),
            topRight = PointF2D((orderedPx.topRight.x / sw).coerceIn(0.01f, 0.99f), (orderedPx.topRight.y / sh).coerceIn(0.01f, 0.99f)),
            bottomRight = PointF2D((orderedPx.bottomRight.x / sw).coerceIn(0.01f, 0.99f), (orderedPx.bottomRight.y / sh).coerceIn(0.01f, 0.99f)),
            bottomLeft = PointF2D((orderedPx.bottomLeft.x / sw).coerceIn(0.01f, 0.99f), (orderedPx.bottomLeft.y / sh).coerceIn(0.01f, 0.99f)),
          )
          val x0 = normQuad.topLeft.x; val y0 = normQuad.topLeft.y
          val x1 = normQuad.topRight.x; val y1 = normQuad.topRight.y
          val x2 = normQuad.bottomRight.x; val y2 = normQuad.bottomRight.y
          val x3 = normQuad.bottomLeft.x; val y3 = normQuad.bottomLeft.y
          val areaFrac = 0.5f * abs((x0 * y1 - x1 * y0) + (x1 * y2 - x2 * y1) + (x2 * y3 - x3 * y2) + (x3 * y0 - x0 * y3))
          if (normQuad.isValidConvexQuad() && areaFrac in 0.03f..0.78f) {
            seedQuad = normQuad
          }
        }
      }
      val qw = 0.5f * (
        hypot((seedQuad.topRight.x - seedQuad.topLeft.x) * sw, (seedQuad.topRight.y - seedQuad.topLeft.y) * sh) +
          hypot((seedQuad.bottomRight.x - seedQuad.bottomLeft.x) * sw, (seedQuad.bottomRight.y - seedQuad.bottomLeft.y) * sh)
      )
      val qh = 0.5f * (
        hypot((seedQuad.bottomLeft.x - seedQuad.topLeft.x) * sw, (seedQuad.bottomLeft.y - seedQuad.topLeft.y) * sh) +
          hypot((seedQuad.bottomRight.x - seedQuad.topRight.x) * sw, (seedQuad.bottomRight.y - seedQuad.topRight.y) * sh)
      )
      val qRatio = qw / qh.coerceAtLeast(1f)
      val validLines = lines.count { it != null && it.inlierCount >= 8 }
      val totalInl = lines.sumOf { it?.inlierCount ?: 0 }
      val candScore = validLines * 14f + totalInl * 0.25f - abs(qRatio - MagicPipelineConstants.CARD_ASPECT_RATIO) * 40f
      return ScoredCandidate(
        comp = comp,
        seedQuad = seedQuad,
        validLines = validLines,
        score = candScore,
      )
    }

    var bestCand: ScoredCandidate? = null
    fun consider(cand: ScoredCandidate): Boolean {
      if (bestCand == null || cand.score > bestCand!!.score) {
        bestCand = cand
      }
      val box = cand.comp.bbox
      val br = min(box[2] - box[0] + 1, box[3] - box[1] + 1).toFloat() / max(box[2] - box[0] + 1, box[3] - box[1] + 1).coerceAtLeast(1)
      return cand.validLines >= 3 && br in 0.60f..0.81f
    }

    if (!likelyWhiteWall) {
      val candidateThreshOffsets = listOf(0 to false, -8 to false, 6 to true, 16 to true, 26 to true, -18 to false, 40 to true)
      var crispFound = false
      // Prefer clean cards strictly inside the image borders first so wall/glare blobs cannot win
      for (allowedBorderTouches in listOf(0, 1)) {
        val passOffsets =
          if (allowedBorderTouches == 0) candidateThreshOffsets
          else listOf(6 to true, 16 to true, 26 to true, 40 to true, 0 to false, -8 to false, -18 to false)
        for ((offset, edgeBreak) in passOffsets) {
          val t = (thresh + offset).coerceIn(40, 235)
          val mask = extractMaskForThreshold(t, edgeBreak)
          val comp = findLargestPlausibleCardComponent(
            mask = mask,
            w = sw,
            h = sh,
            minAreaFrac = 0.03f,
            maxAreaFrac = 0.78f,
            minFillRatio = 0.54f,
            maxBorderTouches = allowedBorderTouches,
          )
          if (comp != null && consider(evaluateCandidate(comp))) {
            crispFound = true
            break
          }
        }
        if (crispFound) break
      }
      // If initial candidate had poor aspect ratio or weak edge support (e.g. bright glare touching one edge),
      // try stricter gradient breaks, morphological opening, and higher thresholds before finalizing.
      if (!crispFound) {
        for ((offset, params) in listOf(
          16 to (7 to 1),
          28 to (7 to 1),
          40 to (7 to 1),
          54 to (9 to 1),
          70 to (9 to 1),
        )) {
          val t = (thresh + offset).coerceIn(40, 240)
          val mask = extractMaskForThreshold(t, breakStrongEdges = true, closeRad = 1, gradThresh = params.first, openRad = params.second)
          val comp = findLargestPlausibleCardComponent(
            mask = mask,
            w = sw,
            h = sh,
            minAreaFrac = 0.03f,
            maxAreaFrac = 0.78f,
            minFillRatio = 0.54f,
            maxBorderTouches = 1,
          )
          if (comp != null && consider(evaluateCandidate(comp))) {
            crispFound = true
            break
          }
        }
      }
      if (bestCand == null) {
        for ((offset, edgeBreak) in listOf(6 to true, 16 to true, 0 to false, -14 to false)) {
          val t = (thresh + offset).coerceIn(36, 235)
          val mask = extractMaskForThreshold(t, edgeBreak, closeRad = 3)
          val comp = findLargestPlausibleCardComponent(
            mask = mask,
            w = sw,
            h = sh,
            minAreaFrac = 0.03f,
            maxAreaFrac = 0.80f,
            minFillRatio = 0.42f,
            maxBorderTouches = 1,
          )
          if (comp != null) {
            consider(evaluateCandidate(comp))
            break
          }
        }
      }
    }

    if (bestCand == null && isJoker) {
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
      val closeRad = max(4, min(sw, sh) / 38)
      val closedArt = MediaPipeHandSegmenter.morphologicalClosePure(artMask, sw, sh, closeRad)
      val comp = findLargestPlausibleCardComponent(closedArt, sw, sh, minAreaFrac = 0.015f, maxAreaFrac = 0.65f, expectArtwork = true, minFillRatio = 0.35f)
      if (comp != null) {
        val box = comp.bbox
        val aw = box[2] - box[0] + 1
        val ah = box[3] - box[1] + 1
        val expL = (box[0] - aw * 0.14f).roundToInt().coerceIn(0, sw - 2)
        val expR = (box[2] + aw * 0.14f).roundToInt().coerceIn(expL + 10, sw - 1)
        val expT = (box[1] - ah * 0.10f).roundToInt().coerceIn(0, sh - 2)
        val expB = (box[3] + ah * 0.10f).roundToInt().coerceIn(expT + 14, sh - 1)
        val rectQuad = DetectedCardQuad.orderPortraitQuad(
          listOf(
            PointF2D(expL.toFloat(), expT.toFloat()),
            PointF2D(expR.toFloat(), expT.toFloat()),
            PointF2D(expR.toFloat(), expB.toFloat()),
            PointF2D(expL.toFloat(), expB.toFloat()),
          ),
        )
        consider(evaluateCandidate(ComponentQuadResult(intArrayOf(expL, expT, expR, expB), rectQuad)))
      }
    }

    if (bestCand == null && likelyWhiteWall) {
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
      val comp = findLargestPlausibleCardComponent(ringWall, sw, sh, minAreaFrac = 0.04f, maxAreaFrac = 0.56f, minFillRatio = 0.50f, maxBorderTouches = 1)
      if (comp != null) consider(evaluateCandidate(comp))
    }

    if (bestCand == null) {
      for ((offset, edgeBreak) in listOf(36 to true, 16 to true, -8 to false, 0 to false)) {
        val t = (thresh + offset).coerceIn(36, 235)
        val mask = extractMaskForThreshold(t, edgeBreak, closeRad = 3)
        val comp = findLargestPlausibleCardComponent(mask, sw, sh, minAreaFrac = 0.03f, maxAreaFrac = 0.84f, minFillRatio = 0.40f, maxBorderTouches = 2)
        if (comp != null) {
          consider(evaluateCandidate(comp))
          break
        }
      }
    }

    val chosen = bestCand ?: return guideQuad?.let { refineQuadFullResPure(fullPx, source.width, source.height, it) }
    return refineQuadFullResPure(fullPx, source.width, source.height, chosen.seedQuad)
  }

  private fun refineQuadFullResPure(
    fullPx: IntArray,
    w: Int,
    h: Int,
    quad: DetectedCardQuad,
  ): DetectedCardQuad {
    val corners = listOf(
      PointF2D(quad.topLeft.x * w, quad.topLeft.y * h),
      PointF2D(quad.topRight.x * w, quad.topRight.y * h),
      PointF2D(quad.bottomRight.x * w, quad.bottomRight.y * h),
      PointF2D(quad.bottomLeft.x * w, quad.bottomLeft.y * h),
    )
    val cx = corners.map { it.x }.average().toFloat()
    val cy = corners.map { it.y }.average().toFloat()
    val scanR = max(14, (min(w, h) * 0.030f).roundToInt()).coerceAtMost(32)
    val scanLen = scanR * 2 + 1
    val lines = arrayOfNulls<BlankCardProcessor.FittedLine2D>(4)

    fun lumaAt(px: Int, py: Int): Float {
      val c = fullPx[py * w + px]
      val r = (c ushr 16) and 0xFF
      val g = (c ushr 8) and 0xFF
      val b = c and 0xFF
      return 0.299f * r + 0.587f * g + 0.114f * b
    }

    fun isSkinPixel(px: Int, py: Int): Boolean {
      val c = fullPx[py.coerceIn(0, h - 1) * w + px.coerceIn(0, w - 1)]
      val r = (c ushr 16) and 0xFF
      val g = (c ushr 8) and 0xFF
      val b = c and 0xFF
      if (r < b + 16 || r <= g) return false
      val cb = 128f - 0.168736f * r - 0.331264f * g + 0.5f * b
      val cr = 128f + 0.5f * r - 0.418688f * g - 0.081312f * b
      return cb in 74f..131f && cr in 132f..182f
    }

    // Estimate median cardstock paper brightness inside card (avoiding dark Joker artwork in center)
    val centerSamples = ArrayList<Float>(49)
    for (dy in -3..3) {
      val sy = (cy + dy * min(w, h) * 0.04f).roundToInt().coerceIn(0, h - 1)
      for (dx in -3..3) {
        val sx = (cx + dx * min(w, h) * 0.03f).roundToInt().coerceIn(0, w - 1)
        val c = fullPx[sy * w + sx]
        val r = (c ushr 16) and 0xFF; val g = (c ushr 8) and 0xFF; val b = c and 0xFF
        val sp = max(r, max(g, b)) - min(r, min(g, b))
        if (sp <= 42) centerSamples.add(0.299f * r + 0.587f * g + 0.114f * b)
      }
    }
    val centerLuma =
      if (centerSamples.isNotEmpty()) centerSamples.sorted()[(centerSamples.size * 0.78f).toInt().coerceIn(0, centerSamples.lastIndex)]
      else lumaAt(cx.roundToInt().coerceIn(0, w - 1), cy.roundToInt().coerceIn(0, h - 1))
    val scanScores = FloatArray(scanLen)

    for (e in 0 until 4) {
      val a = corners[e]
      val b = corners[(e + 1) % 4]
      val ex = b.x - a.x
      val ey = b.y - a.y
      val len = hypot(ex, ey)
      if (len < 32f) return quad
      var nx = ey / len
      var ny = -ex / len
      val mx = (a.x + b.x) * 0.5f
      val my = (a.y + b.y) * 0.5f
      if ((mx - cx) * nx + (my - cy) * ny < 0f) {
        nx = -nx; ny = -ny
      }

      val snaps = ArrayList<BlankCardProcessor.EdgeSamplePoint>(36)
      for (k in 0 until 36) {
        val t = 0.10f + 0.80f * (k / 35f)
        val bx = a.x + ex * t
        val by = a.y + ey * t
        val bxi = bx.roundToInt().coerceIn(0, w - 1)
        val byi = by.roundToInt().coerceIn(0, h - 1)
        val inxi = (bx - nx * 6f).roundToInt().coerceIn(0, w - 1)
        val inyi = (by - ny * 6f).roundToInt().coerceIn(0, h - 1)
        // Skip only when genuine overlapping finger covers both the edge and 6px inside the card
        if (isSkinPixel(bxi, byi) && isSkinPixel(inxi, inyi)) continue

        var bestScore = 0f
        var bestIdx = scanR
        for (idx in 0 until scanLen) {
          val s = idx - scanR
          val xCenter = (bx + nx * s).roundToInt()
          val yCenter = (by + ny * s).roundToInt()
          val xIn = (bx + nx * (s - 2.5f)).roundToInt()
          val yIn = (by + ny * (s - 2.5f)).roundToInt()
          val xDeepIn = (bx + nx * (s - 6.0f)).roundToInt()
          val yDeepIn = (by + ny * (s - 6.0f)).roundToInt()
          val xOut = (bx + nx * (s + 2.5f)).roundToInt()
          val yOut = (by + ny * (s + 2.5f)).roundToInt()
          val xFarOut = (bx + nx * (s + 6.0f)).roundToInt()
          val yFarOut = (by + ny * (s + 6.0f)).roundToInt()
          if (xIn !in 1 until w - 1 || yIn !in 1 until h - 1 ||
            xOut !in 1 until w - 1 || yOut !in 1 until h - 1 ||
            xDeepIn !in 1 until w - 1 || yDeepIn !in 1 until h - 1 ||
            xFarOut !in 1 until w - 1 || yFarOut !in 1 until h - 1 ||
            xCenter !in 1 until w - 1 || yCenter !in 1 until h - 1
          ) {
            scanScores[idx] = 0f
            continue
          }

          val cDeepIn = fullPx[yDeepIn * w + xDeepIn]
          val rDeep = (cDeepIn ushr 16) and 0xFF
          val gDeep = (cDeepIn ushr 8) and 0xFF
          val bDeep = cDeepIn and 0xFF
          val lDeep = 0.299f * rDeep + 0.587f * gDeep + 0.114f * bDeep
          val spreadDeep = max(rDeep, max(gDeep, bDeep)) - min(rDeep, min(gDeep, bDeep))
          val insideIsPaper = lDeep >= max(68f, centerLuma * 0.48f) && spreadDeep <= 62

          val cOut = fullPx[yOut * w + xOut]
          val ro = (cOut ushr 16) and 0xFF
          val go = (cOut ushr 8) and 0xFF
          val bo = cOut and 0xFF
          val cFarOut = fullPx[yFarOut * w + xFarOut]
          val rfo = (cFarOut ushr 16) and 0xFF
          val gfo = (cFarOut ushr 8) and 0xFF
          val bfo = cFarOut and 0xFF
          val spreadFarOut = max(rfo, max(gfo, bfo)) - min(rfo, min(gfo, bfo))
          val cIn = fullPx[yIn * w + xIn]
          val rIn = (cIn ushr 16) and 0xFF
          val gIn = (cIn ushr 8) and 0xFF
          val bIn = cIn and 0xFF

          val lIn = 0.299f * rIn + 0.587f * gIn + 0.114f * bIn
          val lOut = 0.299f * ro + 0.587f * go + 0.114f * bo
          val lFarOut = 0.299f * rfo + 0.587f * gfo + 0.114f * bfo
          val lCenter = lumaAt(xCenter, yCenter)
          val diff = lIn - lOut
          val absGrad = abs(rIn - ro) + abs(gIn - go) + abs(bIn - bo)
          val bevelValley = max(0f, min(lIn, lOut) - lCenter)
          // Do not mistake inner artwork border (with white card margin on BOTH sides) for outer card boundary
          val stillWhitePaperOutside =
            lOut >= max(125f, centerLuma * 0.72f) &&
              lFarOut >= max(125f, centerLuma * 0.72f) &&
              spreadFarOut <= 34 &&
              bevelValley < 6f
          val polarityMult =
            when {
              !insideIsPaper -> 0.18f
              stillWhitePaperOutside -> 0.25f
              diff >= 6f -> 1.35f
              abs(diff) < 12f -> 1.0f
              else -> 0.45f
            }
          val stepTerm = if (diff >= 3f) diff * 3.0f + absGrad * 0.5f else absGrad * 0.35f
          val score = (stepTerm + bevelValley * 2.5f) * polarityMult
          scanScores[idx] = score
          if (score > bestScore) {
            bestScore = score
            bestIdx = idx
          }
        }
        if (bestScore > 12f) {
          var subS = (bestIdx - scanR).toFloat()
          if (bestIdx in 1..(scanLen - 2)) {
            val sPrev = scanScores[bestIdx - 1]
            val sNext = scanScores[bestIdx + 1]
            val denom = 2f * (sPrev - 2f * bestScore + sNext)
            if (denom < -1e-3f) {
              subS += ((sPrev - sNext) / denom).coerceIn(-0.5f, 0.5f)
            }
          }
          snaps.add(BlankCardProcessor.EdgeSamplePoint(bx + nx * subS, by + ny * subS, bestScore / 20f))
        }
      }
      lines[e] = BlankCardProcessor.fitLineRansac2D(
        points = snaps,
        seed = 0x77CC00L + e,
        inlierThresholdPx = 1.6f,
        totalStations = 36,
      )
    }

    // Reconstruct 1 thumb-occluded edge from the 3 crisp edges + 5:7 aspect ratio
    val validCount = lines.count { it != null && it.inlierCount >= 8 }
    if (validCount == 3) {
      val weakIdx = lines.indexOfFirst { it == null || it.inlierCount < 8 }
      val oppIdx = (weakIdx + 2) % 4
      val adjA = lines[(weakIdx + 1) % 4]
      val adjB = lines[(weakIdx + 3) % 4]
      val opp = lines[oppIdx]
      if (opp != null && adjA != null && adjB != null) {
        val p1 = BlankCardProcessor.intersectLines2D(opp, adjA)
        val p2 = BlankCardProcessor.intersectLines2D(opp, adjB)
        if (p1 != null && p2 != null) {
          val oppLen = hypot(p2.x - p1.x, p2.y - p1.y)
          val targetSpan =
            if (weakIdx == 0 || weakIdx == 2) oppLen / MagicPipelineConstants.CARD_ASPECT_RATIO
            else oppLen * MagicPipelineConstants.CARD_ASPECT_RATIO
          val oppMidX = (p1.x + p2.x) * 0.5f
          val oppMidY = (p1.y + p2.y) * 0.5f
          val seedMidX = (corners[weakIdx].x + corners[(weakIdx + 1) % 4].x) * 0.5f
          val seedMidY = (corners[weakIdx].y + corners[(weakIdx + 1) % 4].y) * 0.5f
          val sign = if ((seedMidX - oppMidX) * opp.nx + (seedMidY - oppMidY) * opp.ny >= 0f) 1f else -1f
          val dNew = -(opp.nx * (oppMidX + sign * opp.nx * targetSpan) + opp.ny * (oppMidY + sign * opp.ny * targetSpan))
          lines[weakIdx] = BlankCardProcessor.FittedLine2D(opp.nx, opp.ny, dNew, inlierCount = 8, totalSamples = 36)
        }
      }
    }

    val l0 = lines[0]; val l1 = lines[1]; val l2 = lines[2]; val l3 = lines[3]
    if (l0 == null || l1 == null || l2 == null || l3 == null) {
      return quad
    }
    val tl = BlankCardProcessor.intersectLines2D(l3, l0) ?: return quad
    val tr = BlankCardProcessor.intersectLines2D(l0, l1) ?: return quad
    val br = BlankCardProcessor.intersectLines2D(l1, l2) ?: return quad
    val bl = BlankCardProcessor.intersectLines2D(l2, l3) ?: return quad

    val maxShift = max(44f, min(w, h) * 0.08f)
    val refinedPts = listOf(tl, tr, br, bl)
    for (i in 0 until 4) {
      if (hypot(refinedPts[i].x - corners[i].x, refinedPts[i].y - corners[i].y) > maxShift) {
        return quad
      }
    }
    val rw = 0.5f * (hypot(tr.x - tl.x, tr.y - tl.y) + hypot(br.x - bl.x, br.y - bl.y))
    val rh = 0.5f * (hypot(bl.x - tl.x, bl.y - tl.y) + hypot(br.x - tr.x, br.y - tr.y))
    val ratio = rw / rh.coerceAtLeast(1f)
    if (ratio !in 0.54f..0.88f) {
      return quad
    }

    val orderedRefinedPx = DetectedCardQuad.orderPortraitQuad(listOf(tl, tr, br, bl))
    val normRefined = DetectedCardQuad(
      topLeft = PointF2D((orderedRefinedPx.topLeft.x / w).coerceIn(0.01f, 0.99f), (orderedRefinedPx.topLeft.y / h).coerceIn(0.01f, 0.99f)),
      topRight = PointF2D((orderedRefinedPx.topRight.x / w).coerceIn(0.01f, 0.99f), (orderedRefinedPx.topRight.y / h).coerceIn(0.01f, 0.99f)),
      bottomRight = PointF2D((orderedRefinedPx.bottomRight.x / w).coerceIn(0.01f, 0.99f), (orderedRefinedPx.bottomRight.y / h).coerceIn(0.01f, 0.99f)),
      bottomLeft = PointF2D((orderedRefinedPx.bottomLeft.x / w).coerceIn(0.01f, 0.99f), (orderedRefinedPx.bottomLeft.y / h).coerceIn(0.01f, 0.99f)),
    )
    return if (normRefined.isValidConvexQuad()) normRefined else quad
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

  private class ComponentQuadResult(
    val bbox: IntArray,
    val orientedQuadPx: DetectedCardQuad,
  )

  private fun findLargestPlausibleCardComponent(
    mask: ByteArray,
    w: Int,
    h: Int,
    minAreaFrac: Float,
    maxAreaFrac: Float,
    expectArtwork: Boolean = false,
    minFillRatio: Float = 0.56f,
    maxBorderTouches: Int = 1,
  ): ComponentQuadResult? {
    val n = w * h
    val visited = BooleanArray(n)
    val queue = IntArray(n)
    var bestScore = -1.0
    var bestResult: ComponentQuadResult? = null

    for (start in 0 until n) {
      if (visited[start] || (mask[start].toInt() and 0xFF) < 128) continue
      var qh = 0; var qt = 0
      visited[start] = true; queue[qt++] = start
      var minX = w; var maxX = 0; var minY = h; var maxY = 0
      val edgeXs = ArrayList<Float>(128)
      val edgeYs = ArrayList<Float>(128)
      while (qh < qt) {
        val idx = queue[qh++]
        val cx = idx % w; val cy = idx / w
        if (cx < minX) minX = cx; if (cx > maxX) maxX = cx
        if (cy < minY) minY = cy; if (cy > maxY) maxY = cy
        var onBoundary = cx == 0 || cx == w - 1 || cy == 0 || cy == h - 1
        if (cx > 0) {
          if ((mask[idx - 1].toInt() and 0xFF) >= 128) {
            if (!visited[idx - 1]) { visited[idx - 1] = true; queue[qt++] = idx - 1 }
          } else onBoundary = true
        }
        if (cx + 1 < w) {
          if ((mask[idx + 1].toInt() and 0xFF) >= 128) {
            if (!visited[idx + 1]) { visited[idx + 1] = true; queue[qt++] = idx + 1 }
          } else onBoundary = true
        }
        if (cy > 0) {
          if ((mask[idx - w].toInt() and 0xFF) >= 128) {
            if (!visited[idx - w]) { visited[idx - w] = true; queue[qt++] = idx - w }
          } else onBoundary = true
        }
        if (cy + 1 < h) {
          if ((mask[idx + w].toInt() and 0xFF) >= 128) {
            if (!visited[idx + w]) { visited[idx + w] = true; queue[qt++] = idx + w }
          } else onBoundary = true
        }
        if (onBoundary) {
          edgeXs.add(cx.toFloat())
          edgeYs.add(cy.toFloat())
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
        if (borderTouches > maxBorderTouches || borderTouches >= 3 || (borderTouches >= 2 && boxFrac > 0.72f)) continue
        if (fillRatio < minFillRatio) continue
      }
      val ratioPenalty = abs(ratio - MagicPipelineConstants.CARD_ASPECT_RATIO)
      val fillBonus = if (expectArtwork) fillRatio * 0.4 else fillRatio * 1.4
      val score = boxFrac * 2.0 + fillBonus - ratioPenalty * 1.5
      if (score > bestScore) {
        bestScore = score
        val oriented = fitMinAreaRectQuadPure(edgeXs, edgeYs, minX, minY, maxX, maxY)
        bestResult = ComponentQuadResult(intArrayOf(minX, minY, maxX, maxY), oriented)
      }
    }
    return bestResult
  }

  private fun fitMinAreaRectQuadPure(
    xs: List<Float>,
    ys: List<Float>,
    minX: Int,
    minY: Int,
    maxX: Int,
    maxY: Int,
  ): DetectedCardQuad {
    val fallback = DetectedCardQuad.orderPortraitQuad(
      listOf(
        PointF2D(minX.toFloat(), minY.toFloat()),
        PointF2D(maxX.toFloat(), minY.toFloat()),
        PointF2D(maxX.toFloat(), maxY.toFloat()),
        PointF2D(minX.toFloat(), maxY.toFloat()),
      ),
    )
    if (xs.size < 12) return fallback
    var bestArea = Float.MAX_VALUE
    var bestAngleDeg = 0
    var bestU0 = 0f; var bestU1 = 0f; var bestV0 = 0f; var bestV1 = 0f
    // Sweep -35..+35 deg in 1-deg steps to capture tilted playing cards accurately
    for (deg in -35..35) {
      val rad = Math.toRadians(deg.toDouble())
      val c = kotlin.math.cos(rad).toFloat()
      val s = kotlin.math.sin(rad).toFloat()
      var u0 = Float.MAX_VALUE; var u1 = -Float.MAX_VALUE
      var v0 = Float.MAX_VALUE; var v1 = -Float.MAX_VALUE
      for (i in xs.indices) {
        val px = xs[i]; val py = ys[i]
        val u = px * c + py * s
        val v = -px * s + py * c
        if (u < u0) u0 = u; if (u > u1) u1 = u
        if (v < v0) v0 = v; if (v > v1) v1 = v
      }
      val area = (u1 - u0) * (v1 - v0)
      if (area < bestArea) {
        bestArea = area
        bestAngleDeg = deg
        bestU0 = u0; bestU1 = u1; bestV0 = v0; bestV1 = v1
      }
    }
    val rad = Math.toRadians(bestAngleDeg.toDouble())
    val c = kotlin.math.cos(rad).toFloat()
    val s = kotlin.math.sin(rad).toFloat()
    fun toXy(u: Float, v: Float) = PointF2D(u * c - v * s, u * s + v * c)
    return DetectedCardQuad.orderPortraitQuad(
      listOf(toXy(bestU0, bestV0), toXy(bestU1, bestV0), toXy(bestU1, bestV1), toXy(bestU0, bestV1)),
    )
  }
}
