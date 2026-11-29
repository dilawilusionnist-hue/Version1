package com.example.magic

import android.graphics.Bitmap
import android.graphics.Color
import com.example.model.DetectedCardQuad
import com.example.model.PointF2D
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Automatically detects the 4 perspective corners (TL, TR, BR, BL) of a playing card in a captured
 * photo using adaptive luminance segmentation, convex/boundary contour extraction, rotating
 * calipers orientation estimation, and 4-edge gradient line refinement.
 */
object CardCornerDetector {

  private const val WORK_MAX_DIM = 420

  fun detectCardQuad(bitmap: Bitmap): DetectedCardQuad? {
    val scale = WORK_MAX_DIM.toFloat() / max(bitmap.width, bitmap.height).toFloat()
    val w = (bitmap.width * scale).roundToInt().coerceAtLeast(64)
    val h = (bitmap.height * scale).roundToInt().coerceAtLeast(64)
    val work = Bitmap.createScaledBitmap(bitmap, w, h, true)

    try {
      val pixels = IntArray(w * h)
      work.getPixels(pixels, 0, w, 0, 0, w, h)

      val luma = FloatArray(w * h)
      val sat = FloatArray(w * h)
      for (i in pixels.indices) {
        val p = pixels[i]
        val r = Color.red(p)
        val g = Color.green(p)
        val b = Color.blue(p)
        luma[i] = 0.299f * r + 0.587f * g + 0.114f * b
        val mx = max(r, max(g, b))
        val mn = min(r, min(g, b))
        sat[i] = if (mx > 0) (mx - mn).toFloat() / mx.toFloat() else 0f
      }

      // Compute Sobel gradient magnitude
      val grad = FloatArray(w * h)
      for (y in 1 until h - 1) {
        for (x in 1 until w - 1) {
          val gx =
            -luma[(y - 1) * w + (x - 1)] +
              luma[(y - 1) * w + (x + 1)] -
              2f * luma[y * w + (x - 1)] +
              2f * luma[y * w + (x + 1)] -
              luma[(y + 1) * w + (x - 1)] +
              luma[(y + 1) * w + (x + 1)]
          val gy =
            -luma[(y - 1) * w + (x - 1)] -
              2f * luma[(y - 1) * w + x] -
              luma[(y - 1) * w + (x + 1)] +
              luma[(y + 1) * w + (x - 1)] +
              2f * luma[(y + 1) * w + x] +
              luma[(y + 1) * w + (x + 1)]
          grad[y * w + x] = sqrt(gx * gx + gy * gy)
        }
      }

      // Estimate bright card stock threshold from the central framing region (x: 20%..80%, y: 20%..80%)
      val centerSamples = ArrayList<Float>((w * h) / 4)
      for (y in (h * 0.20f).toInt() until (h * 0.80f).toInt()) {
        for (x in (w * 0.20f).toInt() until (w * 0.80f).toInt()) {
          val idx = y * w + x
          // Prefer low-saturation bright cardstock or card pixels
          if (sat[idx] < 0.36f) {
            centerSamples.add(luma[idx])
          }
        }
      }
      if (centerSamples.size < 100) return null
      centerSamples.sort()
      val cardHigh = centerSamples[(centerSamples.size * 0.82f).toInt()]
      val bgLow = centerSamples[(centerSamples.size * 0.15f).toInt()]
      val contrastSpan = cardHigh - bgLow
      if (contrastSpan < 18f) return null

      // Adaptive threshold between outer background and card stock
      val threshold = bgLow + contrastSpan * 0.48f

      val mask = BooleanArray(w * h)
      for (y in 2 until h - 2) {
        for (x in 2 until w - 2) {
          val idx = y * w + x
          // Card stock is bright and relatively neutral-saturated (or darker ink pips inside bright card)
          if (luma[idx] >= threshold && sat[idx] < 0.42f) {
            mask[idx] = true
          }
        }
      }

      // Morphological close (3x3 dilate then erode) to fill pips/court art inside the card
      val closed = morphClose(mask, w, h, passes = 2)

      // Find largest connected component intersecting the center framing region
      val bestComponent = findBestCardComponent(closed, w, h) ?: return null
      if (bestComponent.size < (w * h * 0.022f).toInt()) return null

      // Extract boundary pixels of the component
      val boundary = ArrayList<PointF2D>()
      val compSet = BooleanArray(w * h)
      for (idx in bestComponent) compSet[idx] = true
      for (idx in bestComponent) {
        val x = idx % w
        val y = idx / w
        if (x <= 1 || x >= w - 2 || y <= 1 || y >= h - 2) continue
        if (
          !compSet[idx - 1] ||
            !compSet[idx + 1] ||
            !compSet[idx - w] ||
            !compSet[idx + w]
        ) {
          boundary.add(PointF2D(x.toFloat(), y.toFloat()))
        }
      }
      if (boundary.size < 40) return null

      // Estimate card orientation via minimum-area bounding box over boundary points
      val minRect = fitMinAreaRect(boundary) ?: return null

      // Refine the 4 sides using strong gradient points near each edge to recover exact perspective
      val refinedQuad = refineQuadWithEdges(minRect, grad, w, h)

      // Order corners consistently: TL, TR, BR, BL in upright orientation (height >= width)
      val ordered = orderCornersAsPortraitCard(refinedQuad)

      // Validate quad geometry: area & 5:7-compatible aspect ratio
      val topW = dist(ordered.topLeft, ordered.topRight)
      val botW = dist(ordered.bottomLeft, ordered.bottomRight)
      val leftH = dist(ordered.topLeft, ordered.bottomLeft)
      val rightH = dist(ordered.topRight, ordered.bottomRight)
      val avgW = (topW + botW) * 0.5f
      val avgH = (leftH + rightH) * 0.5f
      if (avgW < w * 0.10f || avgH < h * 0.14f) return null

      val ratio = avgW / avgH.coerceAtLeast(1f)
      if (ratio < 0.44f || ratio > 0.96f) return null

      // Normalize to [0..1]
      return DetectedCardQuad(
        topLeft = PointF2D((ordered.topLeft.x / w).coerceIn(0f, 1f), (ordered.topLeft.y / h).coerceIn(0f, 1f)),
        topRight = PointF2D((ordered.topRight.x / w).coerceIn(0f, 1f), (ordered.topRight.y / h).coerceIn(0f, 1f)),
        bottomRight = PointF2D((ordered.bottomRight.x / w).coerceIn(0f, 1f), (ordered.bottomRight.y / h).coerceIn(0f, 1f)),
        bottomLeft = PointF2D((ordered.bottomLeft.x / w).coerceIn(0f, 1f), (ordered.bottomLeft.y / h).coerceIn(0f, 1f)),
      )
    } finally {
      if (work != bitmap) work.recycle()
    }
  }

  private fun morphClose(src: BooleanArray, w: Int, h: Int, passes: Int): BooleanArray {
    var curr = src.copyOf()
    repeat(passes) {
      val dilated = BooleanArray(w * h)
      for (y in 1 until h - 1) {
        for (x in 1 until w - 1) {
          var any = false
          for (dy in -1..1) {
            for (dx in -1..1) {
              if (curr[(y + dy) * w + (x + dx)]) {
                any = true
                break
              }
            }
            if (any) break
          }
          dilated[y * w + x] = any
        }
      }
      curr = dilated
    }
    repeat(passes) {
      val eroded = BooleanArray(w * h)
      for (y in 1 until h - 1) {
        for (x in 1 until w - 1) {
          var all = true
          for (dy in -1..1) {
            for (dx in -1..1) {
              if (!curr[(y + dy) * w + (x + dx)]) {
                all = false
                break
              }
            }
            if (!all) break
          }
          eroded[y * w + x] = all
        }
      }
      curr = eroded
    }
    return curr
  }

  private fun findBestCardComponent(mask: BooleanArray, w: Int, h: Int): IntArray? {
    val visited = BooleanArray(w * h)
    val queue = IntArray(w * h)
    var bestComp: IntArray? = null
    var bestScore = -1f

    val centerX = w * 0.5f
    val centerY = h * 0.5f

    for (y in (h * 0.15f).toInt() until (h * 0.85f).toInt()) {
      for (x in (w * 0.15f).toInt() until (w * 0.85f).toInt()) {
        val start = y * w + x
        if (!mask[start] || visited[start]) continue

        var head = 0
        var tail = 0
        queue[tail++] = start
        visited[start] = true

        var sumX = 0f
        var sumY = 0f
        while (head < tail) {
          val idx = queue[head++]
          val cx = idx % w
          val cy = idx / w
          sumX += cx
          sumY += cy

          val neighbors = intArrayOf(idx - 1, idx + 1, idx - w, idx + w)
          for (n in neighbors) {
            if (n in 0 until w * h && !visited[n] && mask[n]) {
              val nx = n % w
              val ny = n / w
              if (abs(nx - cx) <= 1 && abs(ny - cy) <= 1) {
                visited[n] = true
                queue[tail++] = n
              }
            }
          }
        }

        if (tail < (w * h * 0.020f).toInt()) continue
        val meanX = sumX / tail
        val meanY = sumY / tail
        val distToCenter = hypot(meanX - centerX, meanY - centerY)
        val score = tail.toFloat() / (1f + distToCenter * 0.06f)
        if (score > bestScore) {
          bestScore = score
          bestComp = queue.copyOf(tail)
        }
      }
    }
    return bestComp
  }

  private fun fitMinAreaRect(points: List<PointF2D>): List<PointF2D>? {
    if (points.size < 4) return null
    var bestArea = Float.MAX_VALUE
    var bestCorners: List<PointF2D>? = null

    // Coarse-to-fine angle search across [0..90) degrees
    for (degStep in 0 until 90 step 2) {
      val rad = degStep * (PI / 180.0)
      val c = cos(rad).toFloat()
      val s = sin(rad).toFloat()
      var minU = Float.MAX_VALUE
      var maxU = -Float.MAX_VALUE
      var minV = Float.MAX_VALUE
      var maxV = -Float.MAX_VALUE
      for (p in points) {
        val u = p.x * c + p.y * s
        val v = -p.x * s + p.y * c
        if (u < minU) minU = u
        if (u > maxU) maxU = u
        if (v < minV) minV = v
        if (v > maxV) maxV = v
      }
      val area = (maxU - minU) * (maxV - minV)
      if (area < bestArea) {
        bestArea = area
        bestCorners =
          listOf(
            PointF2D(minU * c - minV * s, minU * s + minV * c),
            PointF2D(maxU * c - minV * s, maxU * s + minV * c),
            PointF2D(maxU * c - maxV * s, maxU * s + maxV * c),
            PointF2D(minU * c - maxV * s, minU * s + maxV * c),
          )
      }
    }
    return bestCorners
  }

  private fun refineQuadWithEdges(
    approxCorners: List<PointF2D>,
    grad: FloatArray,
    w: Int,
    h: Int,
  ): List<PointF2D> {
    // Fit 4 straight lines along the gradient peaks near each approximate side
    val lines = ArrayList<Pair<PointF2D, PointF2D>>(4)
    for (i in 0 until 4) {
      val a = approxCorners[i]
      val b = approxCorners[(i + 1) % 4]
      lines.add(fitGradientLineAlongSide(a, b, grad, w, h))
    }

    val refined = ArrayList<PointF2D>(4)
    for (i in 0 until 4) {
      val prevLine = lines[(i + 3) % 4]
      val currLine = lines[i]
      val inter = intersectLines(prevLine.first, prevLine.second, currLine.first, currLine.second)
      refined.add(inter ?: approxCorners[i])
    }
    return refined
  }

  private fun fitGradientLineAlongSide(
    a: PointF2D,
    b: PointF2D,
    grad: FloatArray,
    w: Int,
    h: Int,
  ): Pair<PointF2D, PointF2D> {
    val dx = b.x - a.x
    val dy = b.y - a.y
    val len = hypot(dx, dy).coerceAtLeast(1f)
    // Normal vector perpendicular to edge
    val nx = -dy / len
    val ny = dx / len

    val samples = ArrayList<PointF2D>()
    val steps = 20
    val searchRadius = max(4, (len * 0.055f).roundToInt()).coerceAtMost(12)

    for (s in 2 until steps - 1) {
      val t = s.toFloat() / steps.toFloat()
      val bx = a.x + dx * t
      val by = a.y + dy * t

      var bestG = 0f
      var bestPt: PointF2D? = null
      for (off in -searchRadius..searchRadius) {
        val px = (bx + nx * off).roundToInt()
        val py = (by + ny * off).roundToInt()
        if (px in 1 until w - 1 && py in 1 until h - 1) {
          val g = grad[py * w + px]
          if (g > bestG) {
            bestG = g
            bestPt = PointF2D(px.toFloat(), py.toFloat())
          }
        }
      }
      if (bestPt != null && bestG > 24f) {
        samples.add(bestPt)
      }
    }

    if (samples.size < 6) return Pair(a, b)

    // Orthogonal total-least-squares line fit on strongest edge points
    val meanX = samples.map { it.x }.average().toFloat()
    val meanY = samples.map { it.y }.average().toFloat()
    var sxx = 0.0
    var syy = 0.0
    var sxy = 0.0
    for (p in samples) {
      val ux = (p.x - meanX).toDouble()
      val uy = (p.y - meanY).toDouble()
      sxx += ux * ux
      syy += uy * uy
      sxy += ux * uy
    }
    val theta = 0.5 * atan2(2.0 * sxy, sxx - syy)
    val dirX = cos(theta).toFloat()
    val dirY = sin(theta).toFloat()
    return Pair(
      PointF2D(meanX - dirX * 50f, meanY - dirY * 50f),
      PointF2D(meanX + dirX * 50f, meanY + dirY * 50f),
    )
  }

  private fun intersectLines(
    p1: PointF2D,
    p2: PointF2D,
    p3: PointF2D,
    p4: PointF2D,
  ): PointF2D? {
    val denom = (p1.x - p2.x) * (p3.y - p4.y) - (p1.y - p2.y) * (p3.x - p4.x)
    if (abs(denom) < 1e-3f) return null
    val pre = p1.x * p2.y - p1.y * p2.x
    val post = p3.x * p4.y - p3.y * p4.x
    val x = (pre * (p3.x - p4.x) - (p1.x - p2.x) * post) / denom
    val y = (pre * (p3.y - p4.y) - (p1.y - p2.y) * post) / denom
    return PointF2D(x, y)
  }

  private fun orderCornersAsPortraitCard(corners: List<PointF2D>): DetectedCardQuad {
    // Sort clockwise around centroid
    val cx = corners.map { it.x }.average().toFloat()
    val cy = corners.map { it.y }.average().toFloat()
    val cw = corners.sortedBy { atan2(it.y - cy, it.x - cx) }

    // Rotate list so the shorter top edge is first and upright (topLeft has smaller y)
    val d01 = dist(cw[0], cw[1])
    val d12 = dist(cw[1], cw[2])
    val candidates =
      if (d01 <= d12) {
        // Side 0-1 is a short edge (either top or bottom)
        if (cw[0].y + cw[1].y <= cw[2].y + cw[3].y) {
          listOf(cw[0], cw[1], cw[2], cw[3])
        } else {
          listOf(cw[2], cw[3], cw[0], cw[1])
        }
      } else {
        // Side 1-2 is a short edge (either top or bottom)
        if (cw[1].y + cw[2].y <= cw[3].y + cw[0].y) {
          listOf(cw[1], cw[2], cw[3], cw[0])
        } else {
          listOf(cw[3], cw[0], cw[1], cw[2])
        }
      }

    return DetectedCardQuad(
      topLeft = candidates[0],
      topRight = candidates[1],
      bottomRight = candidates[2],
      bottomLeft = candidates[3],
    )
  }

  private fun dist(a: PointF2D, b: PointF2D): Float = hypot(a.x - b.x, a.y - b.y)
}
