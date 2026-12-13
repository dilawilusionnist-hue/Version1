package com.example.magic

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.util.Log
import com.example.model.DetectedCardQuad
import com.example.model.PointF2D
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.framework.image.ByteBufferExtractor
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import com.google.mediapipe.tasks.vision.imagesegmenter.ImageSegmenter
import java.util.Arrays
import java.util.concurrent.CompletableFuture
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cbrt
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc

/**
 * Unified ROI hand & finger segmenter classified strictly by CHROMA (never brightness):
 * 1) Computes ONE unified mask M in full ROI coordinates (never stitching separate inside/outside
 *    card pieces) as the union of:
 *    (a) MediaPipe ImageSegmenter multiclass "body-skin" + HandLandmarker finger/thumb hull,
 *    (b) YCrCb / CIE Lab skin chroma mask (with NO upper brightness cutoff),
 *    (c) pixels whose Lab (a*, b*) chroma differs from white-balanced neutral paper.
 * 2) Post-processes in unified ROI coordinates:
 *    - Morphological close (~2% of card width) so nail beds/gaps join surrounding skin
 *    - Flood-fill ALL interior holes so bright specular nails/highlights become solid 255
 *    - Keep only connected components that touch the card quad and contain hand landmarks (when detected)
 *    - Remove small isolated blobs
 *    - Dilate 1-2 px toward the card side
 * 3) Upsamples to full ROI size, binarizes, fills any residual holes, and feathers ONLY the outer
 *    contour by ~1.5 px so alpha == 255 (1.0) everywhere inside the eroded mask.
 */
object MediaPipeHandSegmenter {

  private const val TAG = "MediaPipeHandSegmenter"
  private const val MODEL_HAND_LANDMARKER = "models/hand_landmarker.task"
  private const val MODEL_SEGMENTER = "models/selfie_multiclass_256x256.tflite"

  data class HandMaskResult(
    val alphaMask: ByteArray,
    val width: Int,
    val height: Int,
    val cropRect: Rect,
  ) {
    override fun equals(other: Any?): Boolean =
      this === other ||
        (other is HandMaskResult &&
          width == other.width &&
          height == other.height &&
          cropRect == other.cropRect &&
          alphaMask.contentEquals(other.alphaMask))

    override fun hashCode(): Int {
      var result = alphaMask.contentHashCode()
      result = 31 * result + width
      result = 31 * result + height
      result = 31 * result + cropRect.hashCode()
      return result
    }
  }

  private val HAND_BONES =
    arrayOf(
      intArrayOf(0, 1), intArrayOf(1, 2), intArrayOf(2, 3), intArrayOf(3, 4),
      intArrayOf(0, 5), intArrayOf(5, 6), intArrayOf(6, 7), intArrayOf(7, 8),
      intArrayOf(0, 9), intArrayOf(9, 10), intArrayOf(10, 11), intArrayOf(11, 12),
      intArrayOf(0, 13), intArrayOf(13, 14), intArrayOf(14, 15), intArrayOf(15, 16),
      intArrayOf(0, 17), intArrayOf(17, 18), intArrayOf(18, 19), intArrayOf(19, 20),
      intArrayOf(5, 9), intArrayOf(9, 13), intArrayOf(13, 17),
    )

  private val segmenterLock = Any()
  private val landmarkerLock = Any()

  @Volatile private var cachedSegmenter: ImageSegmenter? = null
  @Volatile private var cachedLandmarker: HandLandmarker? = null

  fun warmUp(context: Context) {
    val appCtx = context.applicationContext
    val t0 = System.currentTimeMillis()
    runCatching { getOrCreateSegmenter(appCtx) }
    runCatching { getOrCreateLandmarker(appCtx) }
    Log.d(TAG, "MediaPipe hand models warmed in ${System.currentTimeMillis() - t0}ms")
  }

  private fun getOrCreateSegmenter(context: Context): ImageSegmenter? {
    cachedSegmenter?.let { return it }
    synchronized(segmenterLock) {
      cachedSegmenter?.let { return it }
      val baseOptions = BaseOptions.builder().setModelAssetPath(MODEL_SEGMENTER).build()
      val options =
        ImageSegmenter.ImageSegmenterOptions.builder()
          .setBaseOptions(baseOptions)
          .setRunningMode(RunningMode.IMAGE)
          .setOutputConfidenceMasks(true)
          .setOutputCategoryMask(false)
          .build()
      val created = runCatching { ImageSegmenter.createFromOptions(context.applicationContext, options) }.getOrNull()
      cachedSegmenter = created
      return created
    }
  }

  private fun getOrCreateLandmarker(context: Context): HandLandmarker? {
    cachedLandmarker?.let { return it }
    synchronized(landmarkerLock) {
      cachedLandmarker?.let { return it }
      val baseOptions = BaseOptions.builder().setModelAssetPath(MODEL_HAND_LANDMARKER).build()
      val options =
        HandLandmarker.HandLandmarkerOptions.builder()
          .setBaseOptions(baseOptions)
          .setRunningMode(RunningMode.IMAGE)
          .setNumHands(2)
          .setMinHandDetectionConfidence(0.24f)
          .setMinHandPresenceConfidence(0.24f)
          .build()
      val created = runCatching { HandLandmarker.createFromOptions(context.applicationContext, options) }.getOrNull()
      cachedLandmarker = created
      return created
    }
  }

  internal fun restrictAlphaMaskToProximity(
    alphaMask: ByteArray,
    proximityZone: BooleanArray,
  ): ByteArray {
    val out = ByteArray(alphaMask.size)
    for (i in alphaMask.indices) {
      out[i] = if (i < proximityZone.size && proximityZone[i]) alphaMask[i] else 0
    }
    return out
  }

  internal fun buildQuadProximityMask(
    w: Int,
    h: Int,
    qTL: PointF2D,
    qTR: PointF2D,
    qBR: PointF2D,
    qBL: PointF2D,
    maxDistToQuadPx: Float,
  ): BooleanArray {
    val out = BooleanArray(w * h)
    val edges = listOf(qTL to qTR, qTR to qBR, qBR to qBL, qBL to qTL)
    val maxInSq = maxDistToQuadPx * maxDistToQuadPx

    for (y in 0 until h) {
      val py = y + 0.5f
      for (x in 0 until w) {
        val px = x + 0.5f
        if (isPointInQuad(px, py, qTL, qTR, qBR, qBL)) {
          out[y * w + x] = true
          continue
        }
        var minEdgeSq = Float.MAX_VALUE
        for ((a, b) in edges) {
          val dSq = distPointToSegmentSq(px, py, a.x, a.y, b.x, b.y)
          if (dSq < minEdgeSq) minEdgeSq = dSq
        }
        if (minEdgeSq <= maxInSq) {
          out[y * w + x] = true
        }
      }
    }
    return out
  }

  internal fun buildSegmentProximityMask(
    w: Int,
    h: Int,
    segments: List<Pair<PointF2D, PointF2D>>,
    tips: List<PointF2D>,
    radiusPx: Float,
  ): BooleanArray {
    val out = BooleanArray(w * h)
    if (segments.isEmpty() && tips.isEmpty()) return out
    val rSq = radiusPx * radiusPx
    for (y in 0 until h) {
      val py = y + 0.5f
      for (x in 0 until w) {
        val px = x + 0.5f
        var minDistSq = Float.MAX_VALUE
        for ((a, b) in segments) {
          val dSq = distPointToSegmentSq(px, py, a.x, a.y, b.x, b.y)
          if (dSq < minDistSq) minDistSq = dSq
          if (minDistSq <= rSq) break
        }
        if (minDistSq > rSq) {
          for (t in tips) {
            val dx = px - t.x
            val dy = py - t.y
            val dSq = dx * dx + dy * dy
            if (dSq < minDistSq) minDistSq = dSq
            if (minDistSq <= rSq) break
          }
        }
        if (minDistSq <= rSq) {
          out[y * w + x] = true
        }
      }
    }
    return out
  }

  /**
   * Pure-Kotlin sRGB (0..255) -> CIE Lab (OpenCV 8-bit compatible scaling: L in 0..255, a*, b* centered at 128).
   */
  internal fun rgbToLab8(r: Int, g: Int, b: Int): Triple<Float, Float, Float> {
    fun linearize(v: Int): Float {
      val s = v / 255f
      return if (s <= 0.04045f) s / 12.92f else Math.pow(((s + 0.055f) / 1.055f).toDouble(), 2.4).toFloat()
    }
    val lr = linearize(r)
    val lg = linearize(g)
    val lb = linearize(b)

    val x = (0.412453f * lr + 0.357580f * lg + 0.180423f * lb) / 0.950456f
    val y = 0.212671f * lr + 0.715160f * lg + 0.072169f * lb
    val z = (0.019334f * lr + 0.119193f * lg + 0.950227f * lb) / 1.088754f

    fun fLab(t: Float): Float =
      if (t > 0.008856f) cbrt(t.toDouble()).toFloat() else (7.787f * t + 16f / 116f)

    val fx = fLab(x)
    val fy = fLab(y)
    val fz = fLab(z)

    val l = (116f * fy - 16f) * (255f / 100f)
    val a = 500f * (fx - fy) + 128f
    val bLab = 200f * (fy - fz) + 128f
    return Triple(l.coerceIn(0f, 255f), a.coerceIn(0f, 255f), bLab.coerceIn(0f, 255f))
  }

  /**
   * Estimates white-balanced neutral paper Lab (a*, b*) directly from bright, low-saturation pixels inside the card quad.
   */
  internal fun estimateNeutralPaperLabChromaPure(
    argbPixels: IntArray,
    insideQuad: BooleanArray,
  ): Pair<Float, Float> {
    val aVals = ArrayList<Float>(512)
    val bVals = ArrayList<Float>(512)
    val warmAVals = ArrayList<Float>(512)
    val warmBVals = ArrayList<Float>(512)
    val step = max(1, argbPixels.size / 4096)
    var i = 0
    while (i < argbPixels.size) {
      if (insideQuad[i]) {
        val c = argbPixels[i]
        val r = (c ushr 16) and 0xFF
        val g = (c ushr 8) and 0xFF
        val b = c and 0xFF
        val spread = max(r, max(g, b)) - min(r, min(g, b))
        val luma = 0.299f * r + 0.587f * g + 0.114f * b
        if (luma >= 115f && spread <= 48) {
          val (_, aLab, bLab) = rgbToLab8(r, g, b)
          warmAVals.add(aLab)
          warmBVals.add(bLab)
          if (spread <= 26) {
            aVals.add(aLab)
            bVals.add(bLab)
          }
        }
      }
      i += step
    }
    if (aVals.size >= 8) {
      aVals.sort()
      bVals.sort()
      return aVals[aVals.size / 2] to bVals[bVals.size / 2]
    }
    if (warmAVals.size >= 8) {
      warmAVals.sort()
      warmBVals.sort()
      return warmAVals[warmAVals.size / 2] to warmBVals[warmBVals.size / 2]
    }
    return 128f to 128f
  }

  /**
   * Flood-fills all exterior background pixels (4/8-connected to ROI border) so any enclosed bright
   * nail specular highlight / glint hole inside a finger contour becomes solid 255.
   */
  internal fun floodFillHolesPure(
    binaryMask: ByteArray,
    w: Int,
    h: Int,
    maxHolePixels: Int = Int.MAX_VALUE,
  ): ByteArray {
    val n = w * h
    if (n == 0) return binaryMask.copyOf()
    val visitedBg = BooleanArray(n)
    val queue = IntArray(n)
    var head = 0
    var tail = 0

    fun trySeed(idx: Int) {
      if (!visitedBg[idx] && (binaryMask[idx].toInt() and 0xFF) < 128) {
        visitedBg[idx] = true
        queue[tail++] = idx
      }
    }

    for (x in 0 until w) {
      trySeed(x)
      trySeed((h - 1) * w + x)
    }
    for (y in 0 until h) {
      trySeed(y * w)
      trySeed(y * w + (w - 1))
    }

    while (head < tail) {
      val idx = queue[head++]
      val cx = idx % w
      val cy = idx / w
      if (cx > 0) trySeed(idx - 1)
      if (cx + 1 < w) trySeed(idx + 1)
      if (cy > 0) trySeed(idx - w)
      if (cy + 1 < h) trySeed(idx + w)
    }

    val out = ByteArray(n)
    if (maxHolePixels >= n) {
      for (i in 0 until n) {
        out[i] = if (!visitedBg[i]) 255.toByte() else 0.toByte()
      }
      return out
    }

    for (i in 0 until n) {
      if ((binaryMask[i].toInt() and 0xFF) >= 128) {
        out[i] = 255.toByte()
      }
    }
    val comp = IntArray(n)
    for (start in 0 until n) {
      if (visitedBg[start] || (binaryMask[start].toInt() and 0xFF) >= 128) continue
      var cHead = 0
      var cTail = 0
      visitedBg[start] = true
      queue[cTail++] = start
      while (cHead < cTail) {
        val idx = queue[cHead++]
        comp[cHead - 1] = idx
        val cx = idx % w
        val cy = idx / w
        if (cx > 0 && !visitedBg[idx - 1] && (binaryMask[idx - 1].toInt() and 0xFF) < 128) {
          visitedBg[idx - 1] = true; queue[cTail++] = idx - 1
        }
        if (cx + 1 < w && !visitedBg[idx + 1] && (binaryMask[idx + 1].toInt() and 0xFF) < 128) {
          visitedBg[idx + 1] = true; queue[cTail++] = idx + 1
        }
        if (cy > 0 && !visitedBg[idx - w] && (binaryMask[idx - w].toInt() and 0xFF) < 128) {
          visitedBg[idx - w] = true; queue[cTail++] = idx - w
        }
        if (cy + 1 < h && !visitedBg[idx + w] && (binaryMask[idx + w].toInt() and 0xFF) < 128) {
          visitedBg[idx + w] = true; queue[cTail++] = idx + w
        }
      }
      if (cTail <= maxHolePixels) {
        for (k in 0 until cTail) out[comp[k]] = 255.toByte()
      }
    }
    return out
  }

  /**
   * Morphological close (dilate then erode with elliptical/box kernel of radius [radiusPx]) in pure Kotlin.
   */
  internal fun morphologicalClosePure(
    binaryMask: ByteArray,
    w: Int,
    h: Int,
    radiusPx: Int,
  ): ByteArray {
    if (radiusPx <= 0) return binaryMask.copyOf()
    val dilated = dilateMaskPure(binaryMask, w, h, radiusPx)
    return erodeMaskPure(dilated, w, h, radiusPx)
  }

  internal fun dilateMaskPure(
    binaryMask: ByteArray,
    w: Int,
    h: Int,
    radiusPx: Int,
  ): ByteArray {
    if (radiusPx <= 0) return binaryMask.copyOf()
    val rSq = radiusPx * radiusPx + 1
    val out = ByteArray(w * h)
    for (y in 0 until h) {
      val row = y * w
      for (x in 0 until w) {
        if ((binaryMask[row + x].toInt() and 0xFF) >= 128) {
          out[row + x] = 255.toByte()
          continue
        }
        var hit = false
        for (dy in -radiusPx..radiusPx) {
          val ny = y + dy
          if (ny !in 0 until h) continue
          val nRow = ny * w
          val dySq = dy * dy
          for (dx in -radiusPx..radiusPx) {
            if (dx * dx + dySq > rSq) continue
            val nx = x + dx
            if (nx in 0 until w && (binaryMask[nRow + nx].toInt() and 0xFF) >= 128) {
              hit = true
              break
            }
          }
          if (hit) break
        }
        if (hit) out[row + x] = 255.toByte()
      }
    }
    return out
  }

  internal fun erodeMaskPure(
    binaryMask: ByteArray,
    w: Int,
    h: Int,
    radiusPx: Int,
  ): ByteArray {
    if (radiusPx <= 0) return binaryMask.copyOf()
    val rSq = radiusPx * radiusPx + 1
    val out = ByteArray(w * h)
    for (y in 0 until h) {
      val row = y * w
      for (x in 0 until w) {
        if ((binaryMask[row + x].toInt() and 0xFF) < 128) continue
        var allSet = true
        for (dy in -radiusPx..radiusPx) {
          val ny = y + dy
          if (ny !in 0 until h) {
            allSet = false
            break
          }
          val nRow = ny * w
          val dySq = dy * dy
          for (dx in -radiusPx..radiusPx) {
            if (dx * dx + dySq > rSq) continue
            val nx = x + dx
            if (nx !in 0 until w || (binaryMask[nRow + nx].toInt() and 0xFF) < 128) {
              allSet = false
              break
            }
          }
          if (!allSet) break
        }
        if (allSet) out[row + x] = 255.toByte()
      }
    }
    return out
  }

  /**
   * Keeps ONLY connected components in [binaryMask] that:
   * - Touch/overlap the card quad ([insideQuad] or [quadNear]) with at least [minQuadTouchPx] pixels,
   * - Contain hand landmarks if [landmarkMask] is non-null, and
   * - Exceed [minComponentArea] pixels (drops small isolated blobs).
   */
  internal fun keepQuadAndLandmarkComponentsPure(
    binaryMask: ByteArray,
    w: Int,
    h: Int,
    insideQuad: BooleanArray,
    landmarkMask: BooleanArray?,
    minComponentArea: Int = 18,
    minQuadOverlapPx: Int = 4,
  ): ByteArray {
    val n = w * h
    val visited = BooleanArray(n)
    val out = ByteArray(n)
    val queue = IntArray(n)
    val compPixels = IntArray(n)

    for (start in 0 until n) {
      if (visited[start] || (binaryMask[start].toInt() and 0xFF) < 128) continue
      var head = 0
      var tail = 0
      var compSize = 0
      var quadOverlap = 0
      var exteriorCount = 0
      var hitsLandmark = false

      visited[start] = true
      queue[tail++] = start

      while (head < tail) {
        val idx = queue[head++]
        compPixels[compSize++] = idx
        if (insideQuad[idx]) quadOverlap++ else exteriorCount++
        if (landmarkMask != null && landmarkMask[idx]) hitsLandmark = true

        val cx = idx % w
        val cy = idx / w
        for (dy in -1..1) {
          val ny = cy + dy
          if (ny !in 0 until h) continue
          val nRow = ny * w
          for (dx in -1..1) {
            if (dx == 0 && dy == 0) continue
            val nx = cx + dx
            if (nx in 0 until w) {
              val nIdx = nRow + nx
              if (!visited[nIdx] && (binaryMask[nIdx].toInt() and 0xFF) >= 128) {
                visited[nIdx] = true
                queue[tail++] = nIdx
              }
            }
          }
        }
      }

      val landmarkOk =
        landmarkMask == null ||
          hitsLandmark ||
          (exteriorCount >= 8 && quadOverlap >= minQuadOverlapPx)
      if (compSize >= minComponentArea && quadOverlap >= minQuadOverlapPx && landmarkOk) {
        for (k in 0 until compSize) {
          out[compPixels[k]] = 255.toByte()
        }
      }
    }
    return out
  }

  /**
   * Filters components in [binaryMask] to keep ONLY connected regions that touch the outside of
   * [insideQuad] (e.g. a real finger/thumb crossing across the card edge from the hand outside),
   * rejecting purely interior printed card artwork blobs when no hand landmarks were detected.
   */
  internal fun filterComponentsCrossingExterior(
    binaryMask: ByteArray,
    insideQuad: BooleanArray,
    w: Int,
    h: Int,
  ): ByteArray? {
    val n = w * h
    if (n == 0 || binaryMask.size != n || insideQuad.size != n) return null
    val visited = BooleanArray(n)
    val out = ByteArray(n)
    val queue = IntArray(n)
    val comp = IntArray(n)
    var keptTotal = 0

    for (start in 0 until n) {
      if (visited[start] || (binaryMask[start].toInt() and 0xFF) < 128) continue
      var head = 0
      var tail = 0
      var compSize = 0
      var exteriorCount = 0
      var interiorCount = 0
      visited[start] = true
      queue[tail++] = start

      while (head < tail) {
        val idx = queue[head++]
        comp[compSize++] = idx
        if (insideQuad[idx]) interiorCount++ else exteriorCount++
        val cx = idx % w
        val cy = idx / w
        for (dy in -1..1) {
          val ny = cy + dy
          if (ny !in 0 until h) continue
          val nRow = ny * w
          for (dx in -1..1) {
            if (dx == 0 && dy == 0) continue
            val nx = cx + dx
            if (nx in 0 until w) {
              val nIdx = nRow + nx
              if (!visited[nIdx] && (binaryMask[nIdx].toInt() and 0xFF) >= 128) {
                visited[nIdx] = true
                queue[tail++] = nIdx
              }
            }
          }
        }
      }

      if (exteriorCount >= 2 && interiorCount >= 2) {
        for (k in 0 until compSize) {
          out[comp[k]] = 255.toByte()
        }
        keptTotal += compSize
      }
    }
    return if (keptTotal >= 6) out else null
  }

  /**
   * Feathers ONLY the outer contour (~1.5 px) of a binary mask [binaryMask].
   * Every pixel inside the eroded core mask stays strictly 255 (1.0) so no pale border or
   * semi-transparent nail notch can ever appear.
   */
  internal fun featherOuterContourOnlyPure(
    binaryMask: ByteArray,
    w: Int,
    h: Int,
    featherPx: Float = MagicPipelineConstants.HAND_MASK_CONTOUR_FEATHER_PX,
  ): ByteArray {
    val n = w * h
    val normBinary = ByteArray(n) { i -> if ((binaryMask[i].toInt() and 0xFF) >= 128) 255.toByte() else 0.toByte() }
    val coreRadius = ceil(featherPx.toDouble()).toInt().coerceIn(1, 4)
    val erodedCore = erodeMaskPure(normBinary, w, h, coreRadius)

    val sigma = featherPx.toDouble().coerceIn(0.6, 2.5)
    val kRad = ceil(sigma * 2.0).toInt().coerceIn(1, 4)
    val kernel = FloatArray(kRad * 2 + 1)
    var kSum = 0f
    for (i in -kRad..kRad) {
      val v = kotlin.math.exp(-(i * i) / (2.0 * sigma * sigma)).toFloat()
      kernel[i + kRad] = v
      kSum += v
    }
    for (i in kernel.indices) kernel[i] /= kSum

    val tmp = FloatArray(n)
    for (y in 0 until h) {
      val row = y * w
      for (x in 0 until w) {
        var acc = 0f
        for (dx in -kRad..kRad) {
          val sx = (x + dx).coerceIn(0, w - 1)
          acc += (normBinary[row + sx].toInt() and 0xFF) * kernel[dx + kRad]
        }
        tmp[row + x] = acc
      }
    }

    val out = ByteArray(n)
    for (y in 0 until h) {
      val row = y * w
      for (x in 0 until w) {
        val idx = row + x
        if ((erodedCore[idx].toInt() and 0xFF) >= 128) {
          out[idx] = 255.toByte()
        } else {
          var acc = 0f
          for (dy in -kRad..kRad) {
            val sy = (y + dy).coerceIn(0, h - 1)
            acc += tmp[sy * w + x] * kernel[dy + kRad]
          }
          val blurred = acc.roundToInt().coerceIn(0, 255)
          out[idx] =
            if ((normBinary[idx].toInt() and 0xFF) >= 128) {
              blurred.coerceIn(192, 255).toByte()
            } else {
              blurred.coerceIn(0, 127).toByte()
            }
        }
      }
    }
    return out
  }

  /**
   * Pure-Kotlin unified ROI chroma-only hand mask builder (union of MediaPipe skin/landmark hull +
   * YCrCb/Lab skin chroma + Lab chroma difference from white-balanced neutral paper).
   * Never rejects bright specular nail highlights by brightness; instead closes (~2% card width),
   * flood-fills all interior holes solid 255, keeps connected components touching card quad &
   * landmarks, removes small blobs, and dilates by [growPx].
   */
  internal fun buildUnifiedChromaHandMaskPure(
    argbPixels: IntArray,
    w: Int,
    h: Int,
    insideQuad: BooleanArray,
    quadProximityZone: BooleanArray,
    segSkinMap: FloatArray?,
    landmarkHull: BooleanArray?,
    landmarkProximityZone: BooleanArray?,
    cardWidthPx: Float,
    growPx: Int = MagicPipelineConstants.OCCLUDER_GROW_PX,
    suppressInteriorMask: BooleanArray? = null,
  ): ByteArray? {
    val n = w * h
    if (n == 0 || argbPixels.size != n) return null

    val (paperA, paperB) = estimateNeutralPaperLabChromaPure(argbPixels, insideQuad)
    val minPaperChromaDiff = MagicPipelineConstants.HAND_PAPER_CHROMA_DIFF_MIN.toFloat()

    // Chroma cues (a) U (b) U (c), with NO upper brightness cutoff on nails/highlights
    val unionMask = ByteArray(n)
    var unionCount = 0

    for (i in 0 until n) {
      val nearHandOrCard =
        insideQuad[i] ||
          quadProximityZone[i] ||
          (landmarkProximityZone?.get(i) == true) ||
          ((segSkinMap?.get(i) ?: 0f) >= 0.42f && (landmarkHull?.get(i) == true || quadProximityZone[i]))
      if (!nearHandOrCard) continue
      if (suppressInteriorMask != null && suppressInteriorMask[i] && landmarkHull?.get(i) != true) continue

      val c = argbPixels[i]
      val r = (c ushr 16) and 0xFF
      val g = (c ushr 8) and 0xFF
      val b = c and 0xFF

      val yVal = 0.299f * r + 0.587f * g + 0.114f * b
      val cb = 128f - 0.168736f * r - 0.331264f * g + 0.5f * b
      val cr = 128f + 0.5f * r - 0.418688f * g - 0.081312f * b
      val (_, labA, labB) = rgbToLab8(r, g, b)

      val paperChromaDist = hypot(labA - paperA, labB - paperB)
      val skinChromaMatch =
        yVal >= 12f &&
          r >= b + 9 &&
          !(yVal >= 182f && max(r, max(g, b)) - min(r, min(g, b)) <= 42) &&
          ((cb in 71f..131f && cr in 131f..186f) ||
            (labA in 131f..182f && labB in 122f..178f && cr >= 131f))

      val mpProb = segSkinMap?.get(i) ?: 0f
      val inHull = landmarkHull?.get(i) == true
      val nearQuadEdge = insideQuad[i] || quadProximityZone[i]
      val distinctFromPaper = !insideQuad[i] || paperChromaDist >= minPaperChromaDiff * 0.82f

      // (a) MediaPipe body-skin OR dilated landmark hull (when touching skin/chroma, never blank white away from nail)
      val cueMp = mpProb >= 0.44f || (inHull && (skinChromaMatch || paperChromaDist >= 9.0f))
      // (b) Pure skin chroma (no brightness rejection, never matches neutral/warm card paper)
      val cueSkinChroma =
        skinChromaMatch &&
          (distinctFromPaper || mpProb >= 0.30f || inHull) &&
          (landmarkProximityZone?.get(i) != false || nearQuadEdge || mpProb >= 0.20f)
      // (c) Distinct Lab (a*, b*) chroma diff from white-balanced paper (only inside card quad or on confirmed skin)
      val cuePaperChromaDiff =
        (insideQuad[i] || inHull || mpProb >= 0.30f || skinChromaMatch) &&
          nearQuadEdge &&
          paperChromaDist >= minPaperChromaDiff &&
          (skinChromaMatch || r >= b + 10) &&
          (landmarkProximityZone?.get(i) != false || inHull || mpProb >= 0.25f || skinChromaMatch)

      if (cueMp || cueSkinChroma || cuePaperChromaDiff) {
        unionMask[i] = 255.toByte()
        unionCount++
      }
    }

    if (unionCount < 8) return null

    // Morphological close (~2% of card width) so nail gaps/creases join surrounding skin
    val closeRad = max(2, (cardWidthPx * MagicPipelineConstants.HAND_CLOSE_CARD_WIDTH_FRAC * 0.5f).roundToInt()).coerceAtMost(8)
    val closed = morphologicalClosePure(unionMask, w, h, closeRad)

    // Flood-fill interior finger/nail holes only (never fill an enclosed full-card region)
    val maxNailHolePx = (cardWidthPx * cardWidthPx * 0.08f).roundToInt().coerceAtLeast(36)
    val filled = floodFillHolesPure(closed, w, h, maxHolePixels = maxNailHolePx)

    // Keep only connected components that touch the card quad and contain hand landmarks (when detected), drop small blobs
    val minArea = max(12, (cardWidthPx * cardWidthPx * 0.0008f).roundToInt())
    val filtered =
      keepQuadAndLandmarkComponentsPure(
        binaryMask = filled,
        w = w,
        h = h,
        insideQuad = insideQuad,
        landmarkMask = landmarkHull,
        minComponentArea = minArea,
        minQuadOverlapPx = 3,
      )

    var keptCount = 0
    for (b in filtered) if (b != 0.toByte()) keptCount++
    if (keptCount < 8) return null

    // Dilate 1-2 px toward the card side in working coords if growPx > 0
    val workGrow = if (growPx > 0) 1 else 0
    return if (workGrow > 0) dilateMaskPure(filtered, w, h, workGrow) else filtered
  }

  /**
   * Full-ROI-resolution boundary-band refinement around the upsampled [binaryMask] contour.
   * Only pixels within [collarRadiusPx] of the mask boundary (outside guaranteed interior
   * eroded core and inside dilated band) are re-evaluated against full-resolution skin vs
   * local neutral card paper RGB + chroma prototypes. Eliminates coarse ~4-5px upsampling
   * stair-steps and pale seam halos along thumb/finger edges without slowing ROI processing.
   */
  internal fun refineMaskBoundaryCollarPure(
    roiArgbPixels: IntArray,
    binaryMask: ByteArray,
    w: Int,
    h: Int,
    collarRadiusPx: Int = MagicPipelineConstants.HAND_BOUNDARY_COLLAR_RADIUS_PX,
  ): ByteArray {
    val n = w * h
    if (n == 0 || roiArgbPixels.size != n || binaryMask.size != n || collarRadiusPx <= 0) {
      return binaryMask.copyOf()
    }

    val r = collarRadiusPx.coerceIn(2, 8)
    val rowDil = ByteArray(n)
    val dilated = ByteArray(n)
    val rowEr = ByteArray(n)
    val eroded = ByteArray(n)

    // Fast separable 1D box dilate / erode in O(w * h)
    for (y in 0 until h) {
      val rowOff = y * w
      var runSum = 0
      for (x in 0 until min(w, r)) {
        if ((binaryMask[rowOff + x].toInt() and 0xFF) >= 128) runSum++
      }
      for (x in 0 until w) {
        val addX = x + r
        if (addX < w && (binaryMask[rowOff + addX].toInt() and 0xFF) >= 128) runSum++
        val remX = x - r - 1
        if (remX >= 0 && (binaryMask[rowOff + remX].toInt() and 0xFF) >= 128) runSum--
        val span = min(w - 1, x + r) - max(0, x - r) + 1
        rowDil[rowOff + x] = if (runSum > 0) 1 else 0
        rowEr[rowOff + x] = if (runSum >= span) 1 else 0
      }
    }

    for (x in 0 until w) {
      var dilSum = 0
      var erSum = 0
      for (y in 0 until min(h, r)) {
        val idx = y * w + x
        if (rowDil[idx].toInt() != 0) dilSum++
        if (rowEr[idx].toInt() != 0) erSum++
      }
      for (y in 0 until h) {
        val addY = y + r
        if (addY < h) {
          val aIdx = addY * w + x
          if (rowDil[aIdx].toInt() != 0) dilSum++
          if (rowEr[aIdx].toInt() != 0) erSum++
        }
        val remY = y - r - 1
        if (remY >= 0) {
          val rIdx = remY * w + x
          if (rowDil[rIdx].toInt() != 0) dilSum--
          if (rowEr[rIdx].toInt() != 0) erSum--
        }
        val span = min(h - 1, y + r) - max(0, y - r) + 1
        val idx = y * w + x
        dilated[idx] = if (dilSum > 0) 1 else 0
        eroded[idx] = if (erSum >= span) 1 else 0
      }
    }

    // Build coarse local prototypes for guaranteed interior skin (eroded) and exterior background (!dilated)
    val cell = 24
    val gw = (w + cell - 1) / cell
    val gh = (h + cell - 1) / cell
    val gCount = gw * gh
    val sSumR = LongArray(gCount); val sSumG = LongArray(gCount); val sSumB = LongArray(gCount); val sCnt = IntArray(gCount)
    val bSumR = LongArray(gCount); val bSumG = LongArray(gCount); val bSumB = LongArray(gCount); val bCnt = IntArray(gCount)
    val paperAList = ArrayList<Float>(256)
    val paperBList = ArrayList<Float>(256)

    var gSkinR = 0L; var gSkinG = 0L; var gSkinB = 0L; var gSkinN = 0
    var gBgR = 0L; var gBgG = 0L; var gBgB = 0L; var gBgN = 0

    for (y in 0 until h step 2) {
      val gy = y / cell
      val rowOff = y * w
      for (x in 0 until w step 2) {
        val idx = rowOff + x
        val gi = gy * gw + (x / cell)
        val c = roiArgbPixels[idx]
        val cr = (c ushr 16) and 0xFF
        val cg = (c ushr 8) and 0xFF
        val cb = c and 0xFF
        if (eroded[idx].toInt() != 0) {
          sSumR[gi] += cr; sSumG[gi] += cg; sSumB[gi] += cb; sCnt[gi]++
          gSkinR += cr; gSkinG += cg; gSkinB += cb; gSkinN++
        } else if (dilated[idx].toInt() == 0) {
          bSumR[gi] += cr; bSumG[gi] += cg; bSumB[gi] += cb; bCnt[gi]++
          gBgR += cr; gBgG += cg; gBgB += cb; gBgN++
          val spread = max(cr, max(cg, cb)) - min(cr, min(cg, cb))
          val luma = 0.299f * cr + 0.587f * cg + 0.114f * cb
          if (luma >= 120f && spread <= 26 && paperAList.size < 512) {
            val (_, pa, pb) = rgbToLab8(cr, cg, cb)
            paperAList.add(pa)
            paperBList.add(pb)
          }
        }
      }
    }

    if (gSkinN < 8 || gBgN < 8) return binaryMask.copyOf()
    val defSkinR = gSkinR.toFloat() / gSkinN
    val defSkinG = gSkinG.toFloat() / gSkinN
    val defSkinB = gSkinB.toFloat() / gSkinN
    val defBgR = gBgR.toFloat() / gBgN
    val defBgG = gBgG.toFloat() / gBgN
    val defBgB = gBgB.toFloat() / gBgN

    val paperA: Float
    val paperB: Float
    if (paperAList.size >= 8) {
      paperAList.sort()
      paperBList.sort()
      paperA = paperAList[paperAList.size / 2]
      paperB = paperBList[paperBList.size / 2]
    } else {
      paperA = 128f
      paperB = 128f
    }

    val out = ByteArray(n)
    for (i in 0 until n) {
      out[i] = if (eroded[i].toInt() != 0) 255.toByte() else 0.toByte()
    }

    // Re-evaluate ONLY narrow collar pixels (dilated && !eroded) at full ROI resolution
    for (y in 0 until h) {
      val rowOff = y * w
      val gy = y / cell
      for (x in 0 until w) {
        val idx = rowOff + x
        if (dilated[idx].toInt() == 0 || eroded[idx].toInt() != 0) continue

        val gx = x / cell
        var lsR = 0L; var lsG = 0L; var lsB = 0L; var lsN = 0
        var lbR = 0L; var lbG = 0L; var lbB = 0L; var lbN = 0
        for (dy in -1..1) {
          val ny = gy + dy
          if (ny !in 0 until gh) continue
          for (dx in -1..1) {
            val nx = gx + dx
            if (nx !in 0 until gw) continue
            val ni = ny * gw + nx
            if (sCnt[ni] > 0) { lsR += sSumR[ni]; lsG += sSumG[ni]; lsB += sSumB[ni]; lsN += sCnt[ni] }
            if (bCnt[ni] > 0) { lbR += bSumR[ni]; lbG += bSumG[ni]; lbB += bSumB[ni]; lbN += bCnt[ni] }
          }
        }
        val skinR = if (lsN >= 4) lsR.toFloat() / lsN else defSkinR
        val skinG = if (lsN >= 4) lsG.toFloat() / lsN else defSkinG
        val skinB = if (lsN >= 4) lsB.toFloat() / lsN else defSkinB
        val bgR = if (lbN >= 4) lbR.toFloat() / lbN else defBgR
        val bgG = if (lbN >= 4) lbG.toFloat() / lbN else defBgG
        val bgB = if (lbN >= 4) lbB.toFloat() / lbN else defBgB

        val c = roiArgbPixels[idx]
        val cr = (c ushr 16) and 0xFF
        val cg = (c ushr 8) and 0xFF
        val cb = c and 0xFF

        val dSkin = sqrt(
          (cr - skinR) * (cr - skinR) +
            (cg - skinG) * (cg - skinG) +
            (cb - skinB) * (cb - skinB),
        )
        val dBg = sqrt(
          (cr - bgR) * (cr - bgR) +
            (cg - bgG) * (cg - bgG) +
            (cb - bgB) * (cb - bgB),
        )

        val yVal = 0.299f * cr + 0.587f * cg + 0.114f * cb
        val skinLuma = 0.299f * skinR + 0.587f * skinG + 0.114f * skinB
        val bgLuma = 0.299f * bgR + 0.587f * bgG + 0.114f * bgB
        val scR = skinR - skinLuma; val scB = skinB - skinLuma
        val bcR = bgR - bgLuma; val bcB = bgB - bgLuma
        val ccR = cr - yVal; val ccB = cb - yVal
        val dSkinChroma = sqrt(
          0.32f * (yVal - skinLuma) * (yVal - skinLuma) +
            1.85f * ((ccR - scR) * (ccR - scR) + (ccB - scB) * (ccB - scB)),
        )
        val dBgChroma = sqrt(
          0.32f * (yVal - bgLuma) * (yVal - bgLuma) +
            1.85f * ((ccR - bcR) * (ccR - bcR) + (ccB - bcB) * (ccB - bcB)),
        )

        val ycbcrCb = 128f - 0.168736f * cr - 0.331264f * cg + 0.5f * cb
        val ycbcrCr = 128f + 0.5f * cr - 0.418688f * cg - 0.081312f * cb
        val (_, labA, labB) = rgbToLab8(cr, cg, cb)
        val chromaDiff = hypot(labA - paperA, labB - paperB)
        val pxSpread = max(cr, max(cg, cb)) - min(cr, min(cg, cb))

        val hasSkinChroma =
          yVal >= 18f &&
            ((ycbcrCb in 74f..131f && ycbcrCr in 131f..182f && cr >= cb) ||
              (labA in 133f..180f && labB in 126f..178f && cr >= cb) ||
              (chromaDiff >= 10.0f && cr >= cb - 2))

        val bgSpread = max(bgR, max(bgG, bgB)) - min(bgR, min(bgG, bgB))
        val clearlyNeutralWhiteCard =
          bgSpread <= 32f &&
            pxSpread <= 10 &&
            yVal >= max(168f, bgLuma - 12f) &&
            chromaDiff < 5.0f &&
            dBg <= dSkin * 0.90f
        val isFg =
          !clearlyNeutralWhiteCard &&
            if (bgSpread <= 32f) {
              dSkin + 6f < dBg ||
                dSkinChroma + 4.5f < dBgChroma ||
                (hasSkinChroma && dSkin <= dBg * 1.12f)
            } else {
              hasSkinChroma || (dSkin + 10f < dBg) || (dSkinChroma + 6f < dBgChroma)
            }
        if (isFg) {
          out[idx] = 255.toByte()
        }
      }
    }

    // Light 3x3 majority cleanup strictly inside the collar to avoid single-pixel jagged spurs
    val smoothed = out.copyOf()
    for (y in 1 until h - 1) {
      val rowOff = y * w
      for (x in 1 until w - 1) {
        val idx = rowOff + x
        if (dilated[idx].toInt() == 0 || eroded[idx].toInt() != 0) continue
        var neighbors = 0
        for (dy in -1..1) {
          val nRow = (y + dy) * w
          for (dx in -1..1) {
            if (dx == 0 && dy == 0) continue
            if ((out[nRow + x + dx].toInt() and 0xFF) >= 128) neighbors++
          }
        }
        val self = (out[idx].toInt() and 0xFF) >= 128
        if (self && neighbors <= 2) smoothed[idx] = 0.toByte()
        else if (!self && neighbors >= 6) smoothed[idx] = 255.toByte()
      }
    }
    return smoothed
  }

  /**
   * Kept for unit-test compatibility: flat-card Lab border-connected occluder helper.
   */
  internal fun buildLabBorderConnectedMaskPure(
    flatLab: ByteArray,
    illumLab: ByteArray,
    w: Int,
    h: Int,
    labDistThreshold: Double = MagicPipelineConstants.OCCLUDER_LAB_DIST_THRESHOLD,
  ): ByteArray {
    val n = w * h
    val threshSq = labDistThreshold * labDistThreshold
    val candidate = BooleanArray(n)

    for (i in 0 until n) {
      val p = i * 3
      val l = (flatLab[p].toInt() and 0xFF).toDouble()
      val a = (flatLab[p + 1].toInt() and 0xFF).toDouble()
      val b = (flatLab[p + 2].toInt() and 0xFF).toDouble()

      val il = (illumLab[p].toInt() and 0xFF).toDouble()
      val ia = (illumLab[p + 1].toInt() and 0xFF).toDouble()
      val ib = (illumLab[p + 2].toInt() and 0xFF).toDouble()

      val dL = l - il
      val dA = (a - ia) * 1.25
      val dB = (b - ib) * 1.15
      val distSq = dL * dL + dA * dA + dB * dB
      candidate[i] = distSq >= threshSq
    }

    val out = ByteArray(n)
    val visited = BooleanArray(n)
    val queue = IntArray(n)
    var head = 0
    var tail = 0

    fun trySeed(idx: Int) {
      if (!visited[idx] && candidate[idx]) {
        visited[idx] = true
        queue[tail++] = idx
      }
    }

    for (x in 0 until w) {
      trySeed(x)
      trySeed((h - 1) * w + x)
    }
    for (y in 0 until h) {
      trySeed(y * w)
      trySeed(y * w + (w - 1))
    }

    while (head < tail) {
      val idx = queue[head++]
      out[idx] = 255.toByte()
      val cx = idx % w
      val cy = idx / w
      for (dy in -1..1) {
        val ny = cy + dy
        if (ny !in 0 until h) continue
        val nRow = ny * w
        for (dx in -1..1) {
          if (dx == 0 && dy == 0) continue
          val nx = cx + dx
          if (nx in 0 until w) {
            val nIdx = nRow + nx
            if (!visited[nIdx] && candidate[nIdx]) {
              visited[nIdx] = true
              queue[tail++] = nIdx
            }
          }
        }
      }
    }
    return out
  }

  internal fun combineAndGrowOccluderMaskPure(
    flatLabOccluderRoi: ByteArray?,
    mediaPipeHandRoi: ByteArray?,
    w: Int,
    h: Int,
    growPx: Int = MagicPipelineConstants.OCCLUDER_GROW_PX,
  ): ByteArray? {
    val n = w * h
    if (flatLabOccluderRoi == null && mediaPipeHandRoi == null) return null

    val binary = ByteArray(n)
    var count = 0
    for (i in 0 until n) {
      val f = if (flatLabOccluderRoi != null) (flatLabOccluderRoi[i].toInt() and 0xFF) else 0
      val m = if (mediaPipeHandRoi != null) (mediaPipeHandRoi[i].toInt() and 0xFF) else 0
      if (max(f, m) >= 120) {
        binary[i] = 255.toByte()
        count++
      }
    }
    if (count < 6) return null
    val filled = floodFillHolesPure(binary, w, h)
    return if (growPx > 0) dilateMaskPure(filled, w, h, growPx) else filled
  }

  private fun distPointToSegmentSq(
    px: Float,
    py: Float,
    ax: Float,
    ay: Float,
    bx: Float,
    by: Float,
  ): Float {
    val dx = bx - ax
    val dy = by - ay
    val lenSq = dx * dx + dy * dy
    if (lenSq <= 1e-4f) {
      val ex = px - ax
      val ey = py - ay
      return ex * ex + ey * ey
    }
    val t = (((px - ax) * dx + (py - ay) * dy) / lenSq).coerceIn(0f, 1f)
    val projX = ax + t * dx
    val projY = ay + t * dy
    val ex = px - projX
    val ey = py - projY
    return ex * ex + ey * ey
  }

  /**
   * Builds ONE unified hand mask M in full ROI coordinates by:
   * - Running MediaPipe HandLandmarker + ImageSegmenter in parallel on the ROI,
   * - Combining chroma cues (a) U (b) U (c) in unified ROI space (never splitting at card border),
   * - Morphological close (~2% of card width) + Flood-fill ALL holes + Quad/Landmark component filter,
   * - Upsampling to full ROI resolution, binarizing, refilling any holes, dilating 1-2 px,
   * - Feathering ONLY the outer contour by ~1.5 px (eroded core guaranteed strictly 255).
   */
  fun segmentHandOverQuad(
    context: Context,
    photo: Bitmap,
    quad: DetectedCardQuad,
    targetCropRect: Rect? = null,
    roiSuppressMask: ByteArray? = null,
    requireExteriorConnection: Boolean = false,
    clampRadiusPx: Float = MagicPipelineConstants.UNIFIED_HAND_QUAD_RADIUS_PX,
  ): HandMaskResult? {
    val cropRect =
      targetCropRect ?: run {
        val xs = floatArrayOf(quad.topLeft.x, quad.topRight.x, quad.bottomRight.x, quad.bottomLeft.x)
        val ys = floatArrayOf(quad.topLeft.y, quad.topRight.y, quad.bottomRight.y, quad.bottomLeft.y)
        val minX = xs.min()
        val maxX = xs.max()
        val minY = ys.min()
        val maxY = ys.max()
        val padX = (maxX - minX) * MagicPipelineConstants.ROI_MARGIN_FRACTION
        val padY = (maxY - minY) * MagicPipelineConstants.ROI_MARGIN_FRACTION
        val left = ((minX - padX) * photo.width).roundToInt().coerceIn(0, photo.width - 2)
        val top = ((minY - padY) * photo.height).roundToInt().coerceIn(0, photo.height - 2)
        val right = ((maxX + padX) * photo.width).roundToInt().coerceIn(left + 16, photo.width)
        val bottom = ((maxY + padY) * photo.height).roundToInt().coerceIn(top + 16, photo.height)
        Rect(left, top, right, bottom)
      }

    if (!OpenCvInitializer.ensureLoaded()) {
      return if (PureJvmCvHelper.isRobolectric()) {
        segmentHandOverQuadPureFallback(photo, quad, cropRect, requireExteriorConnection, clampRadiusPx)
      } else {
        null
      }
    }

    val roiW = cropRect.width()
    val roiH = cropRect.height()
    if (roiW < 16 || roiH < 16) return null

    val workMaxDim = MagicPipelineConstants.HAND_CHROMA_WORK_MAX_DIM
    val scale = min(1f, workMaxDim.toFloat() / max(roiW, roiH).toFloat())
    val mw = (roiW * scale).roundToInt().coerceAtLeast(48)
    val mh = (roiH * scale).roundToInt().coerceAtLeast(48)
    val proximityWorkPx = max(3.0f, MagicPipelineConstants.HAND_LANDMARK_RADIUS_PX * scale)

    val workBitmap = Bitmap.createBitmap(mw, mh, Bitmap.Config.ARGB_8888)
    Canvas(workBitmap).drawBitmap(
      photo,
      cropRect,
      Rect(0, 0, mw, mh),
      Paint(Paint.FILTER_BITMAP_FLAG),
    )

    try {
      val mpImage = BitmapImageBuilder(workBitmap).build()
      val bgExecutor = Dispatchers.Default.asExecutor()
      val segFuture = CompletableFuture.supplyAsync({ runMediaPipeSkinSegmenter(context, mpImage, mw, mh) }, bgExecutor)
      val lmFuture = CompletableFuture.supplyAsync({ runMediaPipeHandLandmarker(context, mpImage, mw, mh, proximityWorkPx) }, bgExecutor)
      val segSkinMap = segFuture.join()
      val landmarkData = lmFuture.join()

      fun toWork(p: PointF2D): PointF2D =
        PointF2D(
          x = ((p.x * photo.width - cropRect.left) / roiW.toFloat()) * mw,
          y = ((p.y * photo.height - cropRect.top) / roiH.toFloat()) * mh,
        )

      val qTL = toWork(quad.topLeft)
      val qTR = toWork(quad.topRight)
      val qBR = toWork(quad.bottomRight)
      val qBL = toWork(quad.bottomLeft)
      val cardWidthWork = ((hypot(qTR.x - qTL.x, qTR.y - qTL.y) + hypot(qBR.x - qBL.x, qBR.y - qBL.y)) * 0.5f).coerceAtLeast(24f)

      val insideQuad = BooleanArray(mw * mh)
      for (y in 0 until mh) {
        val py = y + 0.5f
        for (x in 0 until mw) {
          insideQuad[y * mw + x] = isPointInQuad(x + 0.5f, py, qTL, qTR, qBR, qBL)
        }
      }
      val effClampRadius = min(MagicPipelineConstants.HAND_QUAD_PROXIMITY_PX, clampRadiusPx).coerceAtLeast(4f)
      val quadProxWorkPx = max(3.0f, effClampRadius * scale)
      val quadProx = buildQuadProximityMask(mw, mh, qTL, qTR, qBR, qBL, quadProxWorkPx)

      val pixels = IntArray(mw * mh)
      workBitmap.getPixels(pixels, 0, mw, 0, 0, mw, mh)

      val workSuppress =
        if (roiSuppressMask != null && roiSuppressMask.size == roiW * roiH) {
          val supMat = Mat(roiH, roiW, CvType.CV_8UC1).apply { put(0, 0, roiSuppressMask) }
          val smallSup = Mat()
          Imgproc.resize(supMat, smallSup, Size(mw.toDouble(), mh.toDouble()), 0.0, 0.0, Imgproc.INTER_NEAREST)
          val bytes = ByteArray(mw * mh)
          smallSup.get(0, 0, bytes)
          supMat.release(); smallSup.release()
          BooleanArray(mw * mh) { idx -> (bytes[idx].toInt() and 0xFF) >= 128 }
        } else {
          null
        }

      var unifiedWorkMask =
        buildUnifiedChromaHandMaskPure(
          argbPixels = pixels,
          w = mw,
          h = mh,
          insideQuad = insideQuad,
          quadProximityZone = quadProx,
          segSkinMap = segSkinMap,
          landmarkHull = landmarkData?.skeletonCore,
          landmarkProximityZone = landmarkData?.proximityZone,
          cardWidthPx = cardWidthWork,
          growPx = 0, // keep crisp contour without pushing white paper halo onto card
          suppressInteriorMask = workSuppress,
        ) ?: return null

      // Keep only components connected across/outside card border or matching landmarks
      if (requireExteriorConnection && landmarkData?.skeletonCore == null) {
        unifiedWorkMask = filterComponentsCrossingExterior(unifiedWorkMask, insideQuad, mw, mh) ?: return null
      }

      // Strictly clamp work mask within clampRadiusPx around quad BEFORE full-ROI collar processing
      val workClampProx =
        if (clampRadiusPx > effClampRadius + 1f) {
          buildQuadProximityMask(mw, mh, qTL, qTR, qBR, qBL, clampRadiusPx * scale)
        } else {
          quadProx
        }
      var workMinX = mw; var workMaxX = -1
      var workMinY = mh; var workMaxY = -1
      for (wy in 0 until mh) {
        val wRow = wy * mw
        for (wx in 0 until mw) {
          val wi = wRow + wx
          if ((unifiedWorkMask[wi].toInt() and 0xFF) >= 128) {
            if (!insideQuad[wi] && !workClampProx[wi]) {
              unifiedWorkMask[wi] = 0
            } else {
              if (wx < workMinX) workMinX = wx
              if (wx > workMaxX) workMaxX = wx
              if (wy < workMinY) workMinY = wy
              if (wy > workMaxY) workMaxY = wy
            }
          }
        }
      }
      if (workMaxX < workMinX || workMaxY < workMinY) return null

      // Compute tight padded foreground bounding box in full ROI coordinates for ~10x faster boundary refinement
      val padRoi = 14
      val invScale = 1f / scale
      val subX0 = ((workMinX * invScale).roundToInt() - padRoi).coerceIn(0, roiW - 1)
      val subY0 = ((workMinY * invScale).roundToInt() - padRoi).coerceIn(0, roiH - 1)
      val subX1 = ((workMaxX * invScale).roundToInt() + padRoi).coerceIn(subX0 + 1, roiW - 1)
      val subY1 = ((workMaxY * invScale).roundToInt() + padRoi).coerceIn(subY0 + 1, roiH - 1)
      val subW = subX1 - subX0 + 1
      val subH = subY1 - subY0 + 1

      // Upsample ONLY the tight foreground region cleanly
      val workMat = Mat(mh, mw, CvType.CV_8UC1)
      workMat.put(0, 0, unifiedWorkMask)
      val fullMat = Mat()
      Imgproc.resize(workMat, fullMat, Size(roiW.toDouble(), roiH.toDouble()), 0.0, 0.0, Imgproc.INTER_LINEAR)
      workMat.release()

      val subMat = fullMat.submat(subY0, subY1 + 1, subX0, subX1 + 1)
      val subBin = ByteArray(subW * subH)
      subMat.get(0, 0, subBin)
      for (i in subBin.indices) {
        subBin[i] = if ((subBin[i].toInt() and 0xFF) >= 128) 255.toByte() else 0.toByte()
      }
      val subRoiPixels = IntArray(subW * subH)
      photo.getPixels(subRoiPixels, 0, subW, cropRect.left + subX0, cropRect.top + subY0, subW, subH)
      val refinedCollar = refineMaskBoundaryCollarPure(subRoiPixels, subBin, subW, subH)
      val subFilled = floodFillHolesPure(refinedCollar, subW, subH, maxHolePixels = (roiW * roiH * 0.06f).roundToInt().coerceAtLeast(120))
      val subWorkMat = Mat(subH, subW, CvType.CV_8UC1).apply { put(0, 0, subFilled) }
      subMat.release()
      fullMat.release()

      val featherPx = min(1.05, MagicPipelineConstants.HAND_MASK_CONTOUR_FEATHER_PX.toDouble())
      val erodeK = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(3.0, 3.0))
      val coreMat = Mat()
      Imgproc.erode(subWorkMat, coreMat, erodeK)
      erodeK.release()

      val blurredMat = Mat()
      Imgproc.GaussianBlur(subWorkMat, blurredMat, Size(0.0, 0.0), featherPx, featherPx, Core.BORDER_CONSTANT)
      subWorkMat.release()

      val subAlpha = ByteArray(subW * subH)
      val subCore = ByteArray(subW * subH)
      blurredMat.get(0, 0, subAlpha)
      coreMat.get(0, 0, subCore)
      blurredMat.release()
      coreMat.release()

      val alphaMask = ByteArray(roiW * roiH)
      var hasForeground = false
      for (sy in 0 until subH) {
        val dstRow = (subY0 + sy) * roiW + subX0
        val srcRow = sy * subW
        for (sx in 0 until subW) {
          val si = srcRow + sx
          val v: Byte
          if ((subCore[si].toInt() and 0xFF) >= 128) {
            v = 255.toByte()
            hasForeground = true
          } else {
            var a = subAlpha[si].toInt() and 0xFF
            if ((subFilled[si].toInt() and 0xFF) >= 128) {
              a = a.coerceIn(192, 255)
              hasForeground = true
            } else if (a > 0) {
              a = a.coerceIn(0, 127)
              val px = subRoiPixels[si]
              val pr = (px ushr 16) and 0xFF
              val pg = (px ushr 8) and 0xFF
              val pb = px and 0xFF
              val spread = max(pr, max(pg, pb)) - min(pr, min(pg, pb))
              val luma = 0.299f * pr + 0.587f * pg + 0.114f * pb
              if (luma >= 138f && spread <= 22) {
                a /= 4
              }
              if (a > 0) hasForeground = true
            }
            v = a.toByte()
          }
          alphaMask[dstRow + sx] = v
        }
      }
      if (!hasForeground) return null

      return HandMaskResult(
        alphaMask = alphaMask,
        width = roiW,
        height = roiH,
        cropRect = cropRect,
      )
    } finally {
      workBitmap.recycle()
    }
  }

  private fun segmentHandOverQuadPureFallback(
    photo: Bitmap,
    quad: DetectedCardQuad,
    cropRect: Rect,
    requireExteriorConnection: Boolean,
    clampRadiusPx: Float,
  ): HandMaskResult? {
    val roiW = cropRect.width()
    val roiH = cropRect.height()
    if (roiW < 16 || roiH < 16) return null

    val workMaxDim = MagicPipelineConstants.HAND_CHROMA_WORK_MAX_DIM
    val scale = min(1f, workMaxDim.toFloat() / max(roiW, roiH).toFloat())
    val mw = (roiW * scale).roundToInt().coerceAtLeast(48)
    val mh = (roiH * scale).roundToInt().coerceAtLeast(48)

    val roiPixels = IntArray(roiW * roiH)
    photo.getPixels(roiPixels, 0, roiW, cropRect.left, cropRect.top, roiW, roiH)
    val pixels = IntArray(mw * mh)
    for (wy in 0 until mh) {
      val ry = ((wy + 0.5f) * roiH / mh).toInt().coerceIn(0, roiH - 1)
      val srcRow = ry * roiW
      val dstRow = wy * mw
      for (wx in 0 until mw) {
        val rx = ((wx + 0.5f) * roiW / mw).toInt().coerceIn(0, roiW - 1)
        pixels[dstRow + wx] = roiPixels[srcRow + rx]
      }
    }

    fun toWork(p: PointF2D): PointF2D =
      PointF2D(
        x = ((p.x * photo.width - cropRect.left) / roiW.toFloat()) * mw,
        y = ((p.y * photo.height - cropRect.top) / roiH.toFloat()) * mh,
      )

    val qTL = toWork(quad.topLeft)
    val qTR = toWork(quad.topRight)
    val qBR = toWork(quad.bottomRight)
    val qBL = toWork(quad.bottomLeft)
    val cardWidthWork = ((hypot(qTR.x - qTL.x, qTR.y - qTL.y) + hypot(qBR.x - qBL.x, qBR.y - qBL.y)) * 0.5f).coerceAtLeast(24f)

    val insideQuad = BooleanArray(mw * mh)
    for (y in 0 until mh) {
      val py = y + 0.5f
      for (x in 0 until mw) {
        insideQuad[y * mw + x] = isPointInQuad(x + 0.5f, py, qTL, qTR, qBR, qBL)
      }
    }
    val effClampRadius = min(MagicPipelineConstants.HAND_QUAD_PROXIMITY_PX, clampRadiusPx).coerceAtLeast(4f)
    val quadProx = buildQuadProximityMask(mw, mh, qTL, qTR, qBR, qBL, max(3.0f, effClampRadius * scale))

    var unifiedWorkMask =
      buildUnifiedChromaHandMaskPure(
        argbPixels = pixels,
        w = mw,
        h = mh,
        insideQuad = insideQuad,
        quadProximityZone = quadProx,
        segSkinMap = null,
        landmarkHull = null,
        landmarkProximityZone = null,
        cardWidthPx = cardWidthWork,
        growPx = 0,
      ) ?: return null

    if (requireExteriorConnection) {
      unifiedWorkMask = filterComponentsCrossingExterior(unifiedWorkMask, insideQuad, mw, mh) ?: return null
    }

    // Upsample binary mask directly in pure Kotlin nearest to tight ROI bbox
    val workClampProx =
      if (clampRadiusPx > effClampRadius + 1f) buildQuadProximityMask(mw, mh, qTL, qTR, qBR, qBL, clampRadiusPx * scale)
      else quadProx

    var workMinX = mw; var workMaxX = -1
    var workMinY = mh; var workMaxY = -1
    for (wy in 0 until mh) {
      val wRow = wy * mw
      for (wx in 0 until mw) {
        val wi = wRow + wx
        if ((unifiedWorkMask[wi].toInt() and 0xFF) >= 128) {
          if (!insideQuad[wi] && !workClampProx[wi]) unifiedWorkMask[wi] = 0
          else {
            if (wx < workMinX) workMinX = wx; if (wx > workMaxX) workMaxX = wx
            if (wy < workMinY) workMinY = wy; if (wy > workMaxY) workMaxY = wy
          }
        }
      }
    }
    if (workMaxX < workMinX || workMaxY < workMinY) return null

    val padRoi = 12
    val invScale = 1f / scale
    val subX0 = ((workMinX * invScale).roundToInt() - padRoi).coerceIn(0, roiW - 1)
    val subY0 = ((workMinY * invScale).roundToInt() - padRoi).coerceIn(0, roiH - 1)
    val subX1 = ((workMaxX * invScale).roundToInt() + padRoi).coerceIn(subX0 + 1, roiW - 1)
    val subY1 = ((workMaxY * invScale).roundToInt() + padRoi).coerceIn(subY0 + 1, roiH - 1)
    val subW = subX1 - subX0 + 1
    val subH = subY1 - subY0 + 1

    val subBin = ByteArray(subW * subH)
    for (sy in 0 until subH) {
      val wy = (((subY0 + sy).toFloat() / roiH) * mh).roundToInt().coerceIn(0, mh - 1)
      val wRow = wy * mw
      val sRow = sy * subW
      for (sx in 0 until subW) {
        val wx = (((subX0 + sx).toFloat() / roiW) * mw).roundToInt().coerceIn(0, mw - 1)
        if ((unifiedWorkMask[wRow + wx].toInt() and 0xFF) >= 128) subBin[sRow + sx] = 255.toByte()
      }
    }
    val subRoiPixels = IntArray(subW * subH)
    for (sy in 0 until subH) {
      System.arraycopy(roiPixels, (subY0 + sy) * roiW + subX0, subRoiPixels, sy * subW, subW)
    }
    val refinedCollar = refineMaskBoundaryCollarPure(subRoiPixels, subBin, subW, subH)
    val subFilled = floodFillHolesPure(refinedCollar, subW, subH, maxHolePixels = (roiW * roiH * 0.06f).roundToInt().coerceAtLeast(120))
    val subFeathered = featherOuterContourOnlyPure(subFilled, subW, subH, min(1.05f, MagicPipelineConstants.HAND_MASK_CONTOUR_FEATHER_PX))

    val alphaMask = ByteArray(roiW * roiH)
    var hasFg = false
    for (sy in 0 until subH) {
      val dstRow = (subY0 + sy) * roiW + subX0
      val srcRow = sy * subW
      for (sx in 0 until subW) {
        val v = subFeathered[srcRow + sx]
        if ((v.toInt() and 0xFF) > 0) hasFg = true
        alphaMask[dstRow + sx] = v
      }
    }
    if (!hasFg) return null
    return HandMaskResult(alphaMask, roiW, roiH, cropRect)
  }

  private fun runMediaPipeSkinSegmenter(
    context: Context,
    mpImage: com.google.mediapipe.framework.image.MPImage,
    w: Int,
    h: Int,
  ): FloatArray? {
    val segmenter = getOrCreateSegmenter(context) ?: return null
    return runCatching {
      val result = synchronized(segmenterLock) { segmenter.segment(mpImage) }
      val masksOpt = result.confidenceMasks()
      if (!masksOpt.isPresent) return@runCatching null
      val masks = masksOpt.get()
      val bodyMaskImg = masks.getOrNull(2) ?: return@runCatching null
      val mw = bodyMaskImg.width
      val mh = bodyMaskImg.height
      val fb = ByteBufferExtractor.extract(bodyMaskImg).asFloatBuffer()
      val raw = FloatArray(mw * mh)
      fb.get(raw)

      val faceMaskImg = masks.getOrNull(3)
      if (faceMaskImg != null) {
        val ffb = ByteBufferExtractor.extract(faceMaskImg).asFloatBuffer()
        val faceRaw = FloatArray(mw * mh)
        ffb.get(faceRaw)
        for (i in raw.indices) {
          raw[i] = max(raw[i], faceRaw[i])
        }
      }

      val smallMat = Mat(mh, mw, CvType.CV_32FC1)
      smallMat.put(0, 0, raw)
      val upMat = Mat()
      Imgproc.resize(smallMat, upMat, Size(w.toDouble(), h.toDouble()), 0.0, 0.0, Imgproc.INTER_LINEAR)
      smallMat.release()
      val out = FloatArray(w * h)
      upMat.get(0, 0, out)
      upMat.release()
      out
    }.getOrNull()
  }

  private data class LandmarkMasks(
    val skeletonCore: BooleanArray,
    val proximityZone: BooleanArray,
  )

  private fun runMediaPipeHandLandmarker(
    context: Context,
    mpImage: com.google.mediapipe.framework.image.MPImage,
    w: Int,
    h: Int,
    proximityRadiusPx: Float,
  ): LandmarkMasks? {
    val landmarker = getOrCreateLandmarker(context) ?: return null
    return runCatching {
      val result = synchronized(landmarkerLock) { landmarker.detect(mpImage) }
      val hands = result.landmarks()
      if (hands.isEmpty()) return@runCatching null

      val fingerWidth = max(10.0, max(w, h) * 0.075).roundToInt()
      val proxThickness = max(fingerWidth + 8, (proximityRadiusPx * 2.4f).roundToInt())
      val skeletonMat = Mat.zeros(h, w, CvType.CV_8UC1)
      val proximityMat = Mat.zeros(h, w, CvType.CV_8UC1)

      for (hand in hands) {
        if (hand.size < 21) continue
        // Fill palm hull across wrist & MCP joints + dilate finger bones by estimated finger width
        val palmPts =
          arrayOf(
            Point((hand[0].x() * w).toDouble(), (hand[0].y() * h).toDouble()),
            Point((hand[1].x() * w).toDouble(), (hand[1].y() * h).toDouble()),
            Point((hand[5].x() * w).toDouble(), (hand[5].y() * h).toDouble()),
            Point((hand[9].x() * w).toDouble(), (hand[9].y() * h).toDouble()),
            Point((hand[13].x() * w).toDouble(), (hand[13].y() * h).toDouble()),
            Point((hand[17].x() * w).toDouble(), (hand[17].y() * h).toDouble()),
          )
        Imgproc.fillConvexPoly(skeletonMat, org.opencv.core.MatOfPoint(*palmPts), Scalar(255.0))

        for (bone in HAND_BONES) {
          val a = hand[bone[0]]
          val b = hand[bone[1]]
          val pA = Point((a.x() * w).toDouble(), (a.y() * h).toDouble())
          val pB = Point((b.x() * w).toDouble(), (b.y() * h).toDouble())
          Imgproc.line(skeletonMat, pA, pB, Scalar(255.0), fingerWidth)
          Imgproc.line(proximityMat, pA, pB, Scalar(255.0), proxThickness)
        }
        for (tipIdx in intArrayOf(4, 8, 12, 16, 20)) {
          val tip = hand[tipIdx]
          val pTip = Point((tip.x() * w).toDouble(), (tip.y() * h).toDouble())
          Imgproc.circle(skeletonMat, pTip, (fingerWidth * 0.72).roundToInt(), Scalar(255.0), -1)
          Imgproc.circle(proximityMat, pTip, (proximityRadiusPx * 1.2f).roundToInt().coerceAtLeast(6), Scalar(255.0), -1)
        }
      }

      val skelBytes = ByteArray(w * h)
      val proxBytes = ByteArray(w * h)
      skeletonMat.get(0, 0, skelBytes)
      proximityMat.get(0, 0, proxBytes)
      skeletonMat.release()
      proximityMat.release()

      LandmarkMasks(
        skeletonCore = BooleanArray(w * h) { i -> skelBytes[i] != 0.toByte() },
        proximityZone = BooleanArray(w * h) { i -> proxBytes[i] != 0.toByte() },
      )
    }.getOrNull()
  }

  internal fun isPointInQuad(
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
