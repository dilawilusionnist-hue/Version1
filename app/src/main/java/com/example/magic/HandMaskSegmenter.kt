package com.example.magic

import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import com.example.model.DetectedCardQuad
import com.example.model.PointF2D
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Segments fingers and thumb overlapping the detected playing card quad so the replacement card
 * composites naturally BEHIND the hand. Uses adaptive local YCbCr skin-tone sampling from around
 * the card perimeter combined with boundary-connected geodesic flood-fill so red suit pips or
 * court figures inside the card are never misclassified as fingers.
 */
object HandMaskSegmenter {

  private const val MASK_MAX_DIM = 420

  data class HandMaskResult(
    val maskBitmap: Bitmap,
    val cropRect: Rect,
  )

  fun segmentOverlappingHand(
    photo: Bitmap,
    quad: DetectedCardQuad,
  ): HandMaskResult? {
    val expandedQuad = quad.expanded(0.06f)
    val minX =
      min(
        min(expandedQuad.topLeft.x, expandedQuad.topRight.x),
        min(expandedQuad.bottomLeft.x, expandedQuad.bottomRight.x),
      )
    val maxX =
      max(
        max(expandedQuad.topLeft.x, expandedQuad.topRight.x),
        max(expandedQuad.bottomLeft.x, expandedQuad.bottomRight.x),
      )
    val minY =
      min(
        min(expandedQuad.topLeft.y, expandedQuad.topRight.y),
        min(expandedQuad.bottomLeft.y, expandedQuad.bottomRight.y),
      )
    val maxY =
      max(
        max(expandedQuad.topLeft.y, expandedQuad.topRight.y),
        max(expandedQuad.bottomLeft.y, expandedQuad.bottomRight.y),
      )

    // Include a generous 20% perimeter ring outside the card to sample real skin tones & anchor seeds
    val padX = (maxX - minX) * 0.22f
    val padY = (maxY - minY) * 0.22f
    val roiLeft = ((minX - padX) * photo.width).roundToInt().coerceIn(0, photo.width - 1)
    val roiTop = ((minY - padY) * photo.height).roundToInt().coerceIn(0, photo.height - 1)
    val roiRight = ((maxX + padX) * photo.width).roundToInt().coerceIn(roiLeft + 8, photo.width)
    val roiBottom = ((maxY + padY) * photo.height).roundToInt().coerceIn(roiTop + 8, photo.height)

    val roiW = roiRight - roiLeft
    val roiH = roiBottom - roiTop
    val roiCrop = Bitmap.createBitmap(photo, roiLeft, roiTop, roiW, roiH)

    val scale = min(1f, MASK_MAX_DIM.toFloat() / max(roiW, roiH).toFloat())
    val mw = (roiW * scale).roundToInt().coerceAtLeast(32)
    val mh = (roiH * scale).roundToInt().coerceAtLeast(32)
    val work = Bitmap.createScaledBitmap(roiCrop, mw, mh, true)
    if (roiCrop != work) roiCrop.recycle()

    try {
      val pixels = IntArray(mw * mh)
      work.getPixels(pixels, 0, mw, 0, 0, mw, mh)

      // Map card quad into work coordinates
      fun toWork(p: PointF2D): PointF2D =
        PointF2D(
          x = ((p.x * photo.width - roiLeft) / roiW.toFloat()) * mw,
          y = ((p.y * photo.height - roiTop) / roiH.toFloat()) * mh,
        )

      val qTL = toWork(quad.topLeft)
      val qTR = toWork(quad.topRight)
      val qBR = toWork(quad.bottomRight)
      val qBL = toWork(quad.bottomLeft)

      // Compute YCbCr channels and identify pixels outside the card quad
      val yArr = FloatArray(mw * mh)
      val cbArr = FloatArray(mw * mh)
      val crArr = FloatArray(mw * mh)
      val insideCard = BooleanArray(mw * mh)
      val universalSkin = BooleanArray(mw * mh)

      var skinCbSum = 0f
      var skinCrSum = 0f
      var skinYSum = 0f
      var skinCount = 0

      for (py in 0 until mh) {
        for (px in 0 until mw) {
          val idx = py * mw + px
          val c = pixels[idx]
          val r = Color.red(c).toFloat()
          val g = Color.green(c).toFloat()
          val b = Color.blue(c).toFloat()

          val yVal = 0.299f * r + 0.587f * g + 0.114f * b
          val cb = 128f - 0.168736f * r - 0.331264f * g + 0.5f * b
          val cr = 128f + 0.5f * r - 0.418688f * g - 0.081312f * b
          yArr[idx] = yVal
          cbArr[idx] = cb
          crArr[idx] = cr

          val inQ = isPointInQuad(px.toFloat(), py.toFloat(), qTL, qTR, qBR, qBL)
          insideCard[idx] = inQ

          // Standard broad YCbCr + RGB skin-tone predicate (excludes neutral white/gray card stock)
          val chromaSpread = max(r, max(g, b)) - min(r, min(g, b))
          val isSkin =
            yVal in 32f..235f &&
              cb in 74f..130f &&
              cr in 132f..178f &&
              r > b &&
              r >= g * 0.96f &&
              chromaSpread >= 12f
          universalSkin[idx] = isSkin

          if (!inQ && isSkin) {
            skinCbSum += cb
            skinCrSum += cr
            skinYSum += yVal
            skinCount++
          }
        }
      }

      if (skinCount < 25) {
        // No hand skin detected touching/holding the card
        return null
      }

      val meanCb = skinCbSum / skinCount
      val meanCr = skinCrSum / skinCount
      val meanY = skinYSum / skinCount

      // Refine skin mask using distance to the person's actual sampled skin tone
      val skinCandidate = BooleanArray(mw * mh)
      for (idx in pixels.indices) {
        val dCb = cbArr[idx] - meanCb
        val dCr = crArr[idx] - meanCr
        val dY = abs(yArr[idx] - meanY)
        val chromaDist = sqrt(dCb * dCb + dCr * dCr)
        val c = pixels[idx]
        val r = Color.red(c)
        val g = Color.green(c)
        val b = Color.blue(c)
        val neutralWhiteCard = abs(r - g) < 12 && abs(g - b) < 12 && yArr[idx] > 165f
        skinCandidate[idx] =
          !neutralWhiteCard &&
            (universalSkin[idx] || (chromaDist < 18f && dY < 68f && r > b))
      }

      // Boundary-connected geodesic BFS starting from skin pixels OUTSIDE the card quad
      val fingerMask = BooleanArray(mw * mh)
      val visited = BooleanArray(mw * mh)
      val queue = IntArray(mw * mh)
      var head = 0
      var tail = 0

      for (idx in pixels.indices) {
        if (!insideCard[idx] && skinCandidate[idx]) {
          visited[idx] = true
          queue[tail++] = idx
        }
      }

      while (head < tail) {
        val idx = queue[head++]
        val cx = idx % mw
        val cy = idx / mw
        if (insideCard[idx]) {
          fingerMask[idx] = true
        }
        for (dy in -1..1) {
          for (dx in -1..1) {
            if (dx == 0 && dy == 0) continue
            val nx = cx + dx
            val ny = cy + dy
            if (nx in 0 until mw && ny in 0 until mh) {
              val nIdx = ny * mw + nx
              if (!visited[nIdx] && skinCandidate[nIdx]) {
                visited[nIdx] = true
                queue[tail++] = nIdx
              }
            }
          }
        }
      }

      // Verify at least a tiny finger overlap exists before generating mask bitmap
      val overlapCount = fingerMask.count { it }
      if (overlapCount < 15) return null

      // Build soft feathered alpha mask at full ROI resolution
      val smallAlpha = Bitmap.createBitmap(mw, mh, Bitmap.Config.ARGB_8888)
      val alphaPixels = IntArray(mw * mh)
      for (i in alphaPixels.indices) {
        alphaPixels[i] = if (fingerMask[i]) Color.WHITE else Color.TRANSPARENT
      }
      smallAlpha.setPixels(alphaPixels, 0, mw, 0, 0, mw, mh)

      val scaledMask = Bitmap.createScaledBitmap(smallAlpha, roiW, roiH, true)
      smallAlpha.recycle()

      // Softly feather mask edges (~3px Gaussian blur) for seamless skin blending
      val feathered = Bitmap.createBitmap(roiW, roiH, Bitmap.Config.ARGB_8888)
      val fCanvas = Canvas(feathered)
      val blurPaint =
        Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
          maskFilter = BlurMaskFilter(max(2.5f, roiW * 0.005f), BlurMaskFilter.Blur.NORMAL)
        }
      fCanvas.drawBitmap(scaledMask, 0f, 0f, blurPaint)
      scaledMask.recycle()

      return HandMaskResult(
        maskBitmap = feathered,
        cropRect = Rect(roiLeft, roiTop, roiRight, roiBottom),
      )
    } finally {
      work.recycle()
    }
  }

  private fun isPointInQuad(
    px: Float,
    py: Float,
    a: PointF2D,
    b: PointF2D,
    c: PointF2D,
    d: PointF2D,
  ): Boolean {
    fun cross(p1: PointF2D, p2: PointF2D): Float =
      (p2.x - p1.x) * (py - p1.y) - (p2.y - p1.y) * (px - p1.x)
    val c1 = cross(a, b)
    val c2 = cross(b, c)
    val c3 = cross(c, d)
    val c4 = cross(d, a)
    val allNonNeg = c1 >= 0f && c2 >= 0f && c3 >= 0f && c4 >= 0f
    val allNonPos = c1 <= 0f && c2 <= 0f && c3 <= 0f && c4 <= 0f
    return allNonNeg || allNonPos
  }
}
