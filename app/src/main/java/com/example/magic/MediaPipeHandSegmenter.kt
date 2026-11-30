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
import java.util.concurrent.CompletableFuture
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc

/**
 * Segments fingers and thumb overlapping the playing card using pre-warmed cached MediaPipe
 * HandLandmarker + ImageSegmenter singletons run in parallel at ~256 px inside the card ROI.
 *
 * Strictly restricts all hand candidates to within ~40 ROI px of detected fingers/thumb so
 * warm backgrounds (wooden desks, walls) can NEVER carve notches along the card's outer borders.
 * Refines the alpha edge at native ROI resolution inside the tight finger bbox so fingers composite
 * smoothly on top of the new card face while the card edge next to the thumb stays geometrically straight.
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

  /**
   * Pre-warms MediaPipe models once when the camera screen opens so capture-time hand masking
   * incurs zero model loading overhead.
   */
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
          .setMinHandDetectionConfidence(0.28f)
          .setMinHandPresenceConfidence(0.28f)
          .build()
      val created = runCatching { HandLandmarker.createFromOptions(context.applicationContext, options) }.getOrNull()
      cachedLandmarker = created
      return created
    }
  }

  /**
   * Pure-Kotlin helper that zeroes any hand mask pixel outside the valid landmark/finger proximity zone.
   */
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

  /**
   * Builds a pure-Kotlin boolean proximity mask within [radiusPx] of the provided finger/thumb
   * polyline segments (used both for unit tests and landmark clamping).
   */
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
   * Segments overlapping fingers/thumb directly inside the card ROI, strictly clamped to within
   * ~40 ROI px of detected fingers/thumb so no background pixels along top/left/right card edges leak.
   */
  fun segmentHandOverQuad(
    context: Context,
    photo: Bitmap,
    quad: DetectedCardQuad,
    targetCropRect: Rect? = null,
  ): HandMaskResult? {
    if (!OpenCvInitializer.ensureLoaded()) return null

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

    val roiW = cropRect.width()
    val roiH = cropRect.height()
    if (roiW < 16 || roiH < 16) return null

    val scale =
      min(
        1f,
        MagicPipelineConstants.HAND_SEGMENTER_MAX_DIM.toFloat() / max(roiW, roiH).toFloat(),
      )
    val mw = (roiW * scale).roundToInt().coerceAtLeast(48)
    val mh = (roiH * scale).roundToInt().coerceAtLeast(48)
    val proximityWorkPx = max(3f, MagicPipelineConstants.HAND_LANDMARK_RADIUS_PX * scale)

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

      val landmarkMask = landmarkData?.skeletonCore
      val landmarkProximity = landmarkData?.proximityZone

      // If HandLandmarker missed (e.g., partial thumb tip only), require high-confidence MediaPipe
      // skin segmentation cores and restrict strictly within ~40 ROI px of those cores.
      val effectiveProximity: BooleanArray =
        landmarkProximity ?: run {
          if (segSkinMap == null) return null
          buildSegCoreProximityMask(segSkinMap, mw, mh, proximityWorkPx) ?: return null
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

      val pixels = IntArray(mw * mh)
      workBitmap.getPixels(pixels, 0, mw, 0, 0, mw, mh)

      val yArr = FloatArray(mw * mh)
      val cbArr = FloatArray(mw * mh)
      val crArr = FloatArray(mw * mh)
      val insideCard = BooleanArray(mw * mh)
      val broadSkin = BooleanArray(mw * mh)

      var skinCbSum = 0f
      var skinCrSum = 0f
      var skinYSum = 0f
      var skinWeightSum = 0f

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

          val chromaSpread = max(r, max(g, b)) - min(r, min(g, b))
          val segProb = segSkinMap?.get(idx) ?: 0f
          val nearHandSkeleton = landmarkMask?.get(idx) == true

          val colorSkin =
            yVal in 30f..238f &&
              cb in 74f..131f &&
              cr in 131f..180f &&
              r > b &&
              r >= g * 0.94f &&
              chromaSpread >= 11f

          broadSkin[idx] = colorSkin

          // Only collect hand skin statistics from pixels strictly inside the finger proximity zone!
          if (!inQ && effectiveProximity[idx] && colorSkin && (nearHandSkeleton || segProb > 0.32f)) {
            val w = if (nearHandSkeleton || segProb > 0.52f) 2.5f else 1f
            skinCbSum += cb * w
            skinCrSum += cr * w
            skinYSum += yVal * w
            skinWeightSum += w
          }
        }
      }

      if (skinWeightSum < 8f && landmarkMask == null && (segSkinMap == null || segSkinMap.none { it > 0.54f })) {
        return null
      }

      val hasLocalStats = skinWeightSum >= 8f
      val meanCb = if (hasLocalStats) skinCbSum / skinWeightSum else 112f
      val meanCr = if (hasLocalStats) skinCrSum / skinWeightSum else 150f
      val meanY = if (hasLocalStats) skinYSum / skinWeightSum else 145f

      val skinCandidate = BooleanArray(mw * mh)
      for (idx in pixels.indices) {
        // Hard restriction: NEVER allow pixels outside ~40 px of detected fingers/thumb!
        if (!effectiveProximity[idx]) continue

        val c = pixels[idx]
        val r = Color.red(c)
        val g = Color.green(c)
        val b = Color.blue(c)

        val segProb = segSkinMap?.get(idx) ?: 0f
        val inSkeleton = landmarkMask?.get(idx) == true

        val neutralWhiteCard = abs(r - g) < 12 && abs(g - b) < 12 && yArr[idx] > 162f
        val vividCardRedInk = (r - g) > 58 && (r - b) > 58 && g < 110 && b < 110
        if (vividCardRedInk) continue
        if (neutralWhiteCard && !inSkeleton && segProb < 0.62f) continue

        val dCb = cbArr[idx] - meanCb
        val dCr = crArr[idx] - meanCr
        val dY = abs(yArr[idx] - meanY)
        val chromaDist = sqrt(dCb * dCb + dCr * dCr)

        val mpSupport =
          (segProb >= 0.48f && (broadSkin[idx] || (hasLocalStats && chromaDist < 19f))) ||
            (inSkeleton && (broadSkin[idx] || (hasLocalStats && chromaDist < 18f && dY < 64f && r >= b)))

        skinCandidate[idx] = mpSupport
      }

      // Boundary-connected geodesic BFS starting strictly outside the card quad & inside finger proximity
      val fingerMask = ByteArray(mw * mh)
      val visited = BooleanArray(mw * mh)
      val queue = IntArray(mw * mh)
      var head = 0
      var tail = 0

      for (idx in pixels.indices) {
        if (!insideCard[idx] && effectiveProximity[idx] && (skinCandidate[idx] || (segSkinMap?.get(idx) ?: 0f) > 0.58f)) {
          visited[idx] = true
          queue[tail++] = idx
        }
      }

      while (head < tail) {
        val idx = queue[head++]
        val cx = idx % mw
        val cy = idx / mw
        if (insideCard[idx] && effectiveProximity[idx]) {
          fingerMask[idx] = 255.toByte()
        }
        for (dy in -1..1) {
          for (dx in -1..1) {
            if (dx == 0 && dy == 0) continue
            val nx = cx + dx
            val ny = cy + dy
            if (nx in 0 until mw && ny in 0 until mh) {
              val nIdx = ny * mw + nx
              if (!visited[nIdx] && effectiveProximity[nIdx] && skinCandidate[nIdx]) {
                visited[nIdx] = true
                queue[tail++] = nIdx
              }
            }
          }
        }
      }

      val overlapCount = fingerMask.count { it != 0.toByte() }
      if (overlapCount < 6) return null

      // Fill strictly interior holes (e.g. fingernail specular highlights) without outward morph dilation
      val maskMat = Mat(mh, mw, CvType.CV_8UC1)
      maskMat.put(0, 0, fingerMask)
      val contours = ArrayList<MatOfPoint>()
      val hierarchy = Mat()
      Imgproc.findContours(maskMat.clone(), contours, hierarchy, Imgproc.RETR_CCOMP, Imgproc.CHAIN_APPROX_SIMPLE)
      hierarchy.release()
      if (contours.isNotEmpty()) {
        // Draw filled contours strictly to remove internal holes without bridging outside gaps
        Imgproc.drawContours(maskMat, contours, -1, Scalar(255.0), -1)
        contours.forEach { it.release() }
      }

      // Enforce proximity mask after hole filling
      val cleanedWorkBytes = ByteArray(mw * mh)
      maskMat.get(0, 0, cleanedWorkBytes)
      val clampedWorkBytes = restrictAlphaMaskToProximity(cleanedWorkBytes, effectiveProximity)
      maskMat.put(0, 0, clampedWorkBytes)

      // Compute tight finger bbox in ROI coordinates so full-res edge refinement runs in < 2ms
      var minWx = mw; var maxWx = -1; var minWy = mh; var maxWy = -1
      for (py in 0 until mh) {
        for (px in 0 until mw) {
          if (clampedWorkBytes[py * mw + px] != 0.toByte()) {
            if (px < minWx) minWx = px
            if (px > maxWx) maxWx = px
            if (py < minWy) minWy = py
            if (py > maxWy) maxWy = py
          }
        }
      }
      if (maxWx < minWx) {
        maskMat.release()
        return null
      }

      // Upscale 256px mask and refine finger edge at native ROI pixel resolution inside the tight finger bbox
      val fullMask = Mat()
      Imgproc.resize(maskMat, fullMask, Size(roiW.toDouble(), roiH.toDouble()), 0.0, 0.0, Imgproc.INTER_LINEAR)
      maskMat.release()

      val alphaMask = ByteArray(roiW * roiH)
      fullMask.get(0, 0, alphaMask)
      fullMask.release()

      val invScale = 1f / scale
      val padRoi = (invScale * 2f).roundToInt().coerceIn(4, 14)
      val rx0 = (minWx * invScale - padRoi).roundToInt().coerceIn(0, roiW - 1)
      val rx1 = (maxWx * invScale + padRoi).roundToInt().coerceIn(rx0, roiW - 1)
      val ry0 = (minWy * invScale - padRoi).roundToInt().coerceIn(0, roiH - 1)
      val ry1 = (maxWy * invScale + padRoi).roundToInt().coerceIn(ry0, roiH - 1)
      val boxW = rx1 - rx0 + 1
      val boxH = ry1 - ry0 + 1

      val roiPx = IntArray(boxW * boxH)
      photo.getPixels(roiPx, 0, boxW, cropRect.left + rx0, cropRect.top + ry0, boxW, boxH)

      // Refine only the upscaled transition band [24..232] at full native ROI resolution against real skin color
      for (by in 0 until boxH) {
        val ry = ry0 + by
        val rowOff = ry * roiW
        val wy = (ry * scale).roundToInt().coerceIn(0, mh - 1)
        for (bx in 0 until boxW) {
          val rx = rx0 + bx
          val idx = rowOff + rx
          if (!effectiveProximity[wy * mw + (rx * scale).roundToInt().coerceIn(0, mw - 1)]) {
            alphaMask[idx] = 0
            continue
          }
          val upA = alphaMask[idx].toInt() and 0xFF
          if (upA == 0) continue

          val c = roiPx[by * boxW + bx]
          val r = Color.red(c).toFloat()
          val g = Color.green(c).toFloat()
          val b = Color.blue(c).toFloat()
          val yVal = 0.299f * r + 0.587f * g + 0.114f * b
          val cb = 128f - 0.168736f * r - 0.331264f * g + 0.5f * b
          val cr = 128f + 0.5f * r - 0.418688f * g - 0.081312f * b
          val dCb = cb - meanCb
          val dCr = cr - meanCr
          val chromaDist = sqrt(dCb * dCb + dCr * dCr)
          val neutralCardPixel = abs(r - g) < 11f && abs(g - b) < 11f && yVal > 165f
          val isSkinAtFullRes = !neutralCardPixel && r >= b && (chromaDist < 20f || (cb in 74f..131f && cr in 131f..180f))

          alphaMask[idx] =
            when {
              upA >= 232 && isSkinAtFullRes -> 255.toByte()
              upA >= 96 && isSkinAtFullRes -> 255.toByte()
              else -> 0
            }
        }
      }

      // Zero everything outside the tight finger bbox so far-away areas are guaranteed 0
      for (y in 0 until roiH) {
        val rowOff = y * roiW
        if (y < ry0 || y > ry1) {
          java.util.Arrays.fill(alphaMask, rowOff, rowOff + roiW, 0.toByte())
        } else {
          if (rx0 > 0) java.util.Arrays.fill(alphaMask, rowOff, rowOff + rx0, 0.toByte())
          if (rx1 + 1 < roiW) java.util.Arrays.fill(alphaMask, rowOff + rx1 + 1, rowOff + roiW, 0.toByte())
        }
      }

      // Strictly 1 px edge feather inside the small finger bbox only
      val fullBoxMat = Mat(boxH, boxW, CvType.CV_8UC1)
      val boxBytes = ByteArray(boxW * boxH)
      for (by in 0 until boxH) {
        System.arraycopy(alphaMask, (ry0 + by) * roiW + rx0, boxBytes, by * boxW, boxW)
      }
      fullBoxMat.put(0, 0, boxBytes)
      Imgproc.GaussianBlur(
        fullBoxMat,
        fullBoxMat,
        Size(3.0, 3.0),
        MagicPipelineConstants.HAND_MASK_FEATHER_SIGMA,
      )
      fullBoxMat.get(0, 0, boxBytes)
      fullBoxMat.release()
      for (by in 0 until boxH) {
        System.arraycopy(boxBytes, by * boxW, alphaMask, (ry0 + by) * roiW + rx0, boxW)
      }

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

  private fun buildSegCoreProximityMask(
    segSkinMap: FloatArray,
    w: Int,
    h: Int,
    proximityPx: Float,
  ): BooleanArray? {
    val core = ByteArray(w * h)
    var coreCount = 0
    for (i in segSkinMap.indices) {
      if (segSkinMap[i] >= 0.56f) {
        core[i] = 255.toByte()
        coreCount++
      }
    }
    if (coreCount < 6) return null
    val mat = Mat(h, w, CvType.CV_8UC1)
    mat.put(0, 0, core)
    val kRad = (proximityPx * 2f + 1f).roundToInt().coerceAtLeast(3).toDouble()
    val k = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(kRad, kRad))
    Imgproc.dilate(mat, mat, k)
    k.release()
    val dilated = ByteArray(w * h)
    mat.get(0, 0, dilated)
    mat.release()
    return BooleanArray(w * h) { i -> dilated[i] != 0.toByte() }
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

      val boneThickness = max(8.0, max(w, h) * 0.06).roundToInt()
      val proxThickness = max(boneThickness + 4, (proximityRadiusPx * 2f).roundToInt())
      val skeletonMat = Mat.zeros(h, w, CvType.CV_8UC1)
      val proximityMat = Mat.zeros(h, w, CvType.CV_8UC1)

      for (hand in hands) {
        if (hand.size < 21) continue
        for (bone in HAND_BONES) {
          val a = hand[bone[0]]
          val b = hand[bone[1]]
          val pA = Point((a.x() * w).toDouble(), (a.y() * h).toDouble())
          val pB = Point((b.x() * w).toDouble(), (b.y() * h).toDouble())
          Imgproc.line(skeletonMat, pA, pB, Scalar(255.0), boneThickness)
          Imgproc.line(proximityMat, pA, pB, Scalar(255.0), proxThickness)
        }
        for (tipIdx in intArrayOf(4, 8, 12, 16, 20)) {
          val tip = hand[tipIdx]
          val pTip = Point((tip.x() * w).toDouble(), (tip.y() * h).toDouble())
          Imgproc.circle(skeletonMat, pTip, (boneThickness * 0.65).roundToInt(), Scalar(255.0), -1)
          Imgproc.circle(proximityMat, pTip, proximityRadiusPx.roundToInt().coerceAtLeast(4), Scalar(255.0), -1)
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
