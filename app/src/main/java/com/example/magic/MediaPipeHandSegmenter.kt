package com.example.magic

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import com.example.model.DetectedCardQuad
import com.example.model.PointF2D
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.framework.image.ByteBufferExtractor
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import com.google.mediapipe.tasks.vision.imagesegmenter.ImageSegmenter
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt
import org.opencv.android.Utils
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc

/**
 * Segments fingers and thumb overlapping the playing card using MediaPipe HandLandmarker +
 * ImageSegmenter (selfie_multiclass_256x256) refined with OpenCV morphological/skin boundary
 * segmentation so fingers stay cleanly on top while finger shadows on the paper remain intact.
 */
object MediaPipeHandSegmenter {

  private const val MODEL_HAND_LANDMARKER = "models/hand_landmarker.task"
  private const val MODEL_SEGMENTER = "models/selfie_multiclass_256x256.tflite"
  private const val WORK_MAX_DIM = 420

  data class HandMaskResult(
    val maskBitmap: Bitmap,
    val cropRect: Rect,
  )

  private val HAND_BONES =
    arrayOf(
      intArrayOf(0, 1), intArrayOf(1, 2), intArrayOf(2, 3), intArrayOf(3, 4), // Thumb
      intArrayOf(0, 5), intArrayOf(5, 6), intArrayOf(6, 7), intArrayOf(7, 8), // Index
      intArrayOf(0, 9), intArrayOf(9, 10), intArrayOf(10, 11), intArrayOf(11, 12), // Middle
      intArrayOf(0, 13), intArrayOf(13, 14), intArrayOf(14, 15), intArrayOf(15, 16), // Ring
      intArrayOf(0, 17), intArrayOf(17, 18), intArrayOf(18, 19), intArrayOf(19, 20), // Pinky
      intArrayOf(5, 9), intArrayOf(9, 13), intArrayOf(13, 17), // Palm bridge
    )

  fun segmentHandOverQuad(
    context: Context,
    photo: Bitmap,
    quad: DetectedCardQuad,
  ): HandMaskResult? {
    if (!OpenCvInitializer.ensureLoaded()) return null

    // Crop generous ROI around the card so MediaPipe sees the full holding hand & fingers
    val xs = floatArrayOf(quad.topLeft.x, quad.topRight.x, quad.bottomRight.x, quad.bottomLeft.x)
    val ys = floatArrayOf(quad.topLeft.y, quad.topRight.y, quad.bottomRight.y, quad.bottomLeft.y)
    val minX = xs.min()
    val maxX = xs.max()
    val minY = ys.min()
    val maxY = ys.max()

    val padX = (maxX - minX) * 0.45f
    val padY = (maxY - minY) * 0.45f
    val roiLeft = ((minX - padX) * photo.width).roundToInt().coerceIn(0, photo.width - 1)
    val roiTop = ((minY - padY) * photo.height).roundToInt().coerceIn(0, photo.height - 1)
    val roiRight = ((maxX + padX) * photo.width).roundToInt().coerceIn(roiLeft + 16, photo.width)
    val roiBottom = ((maxY + padY) * photo.height).roundToInt().coerceIn(roiTop + 16, photo.height)

    val roiW = roiRight - roiLeft
    val roiH = roiBottom - roiTop
    val roiBitmap = Bitmap.createBitmap(photo, roiLeft, roiTop, roiW, roiH)

    val scale = min(1f, WORK_MAX_DIM.toFloat() / max(roiW, roiH).toFloat())
    val mw = (roiW * scale).roundToInt().coerceAtLeast(48)
    val mh = (roiH * scale).roundToInt().coerceAtLeast(48)
    val workBitmap = Bitmap.createScaledBitmap(roiBitmap, mw, mh, true)
    roiBitmap.recycle()

    try {
      val mpImage = BitmapImageBuilder(workBitmap).build()

      // 1. MediaPipe ImageSegmenter skin confidence mask (class 2 = body-skin, class 3 = face-skin)
      val segSkinMap = runMediaPipeSkinSegmenter(context, mpImage, mw, mh)

      // 2. MediaPipe HandLandmarker 21-point hand skeleton mask
      val landmarkMask = runMediaPipeHandLandmarker(context, mpImage, mw, mh)

      // 3. Map card quad into work coordinates
      fun toWork(p: PointF2D): PointF2D =
        PointF2D(
          x = ((p.x * photo.width - roiLeft) / roiW.toFloat()) * mw,
          y = ((p.y * photo.height - roiTop) / roiH.toFloat()) * mh,
        )

      val qTL = toWork(quad.topLeft)
      val qTR = toWork(quad.topRight)
      val qBR = toWork(quad.bottomRight)
      val qBL = toWork(quad.bottomLeft)

      // 4. Fuse MediaPipe signals with adaptive local YCbCr skin sampling + boundary-connected BFS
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

          // Weight skin seed sampling strongly where MediaPipe confirms hand/skin outside card
          val isSeedSkin = !inQ && (colorSkin && (segProb > 0.22f || nearHandSkeleton || segSkinMap == null))
          broadSkin[idx] = colorSkin

          if (isSeedSkin) {
            val w = if (nearHandSkeleton || segProb > 0.45f) 2.5f else 1f
            skinCbSum += cb * w
            skinCrSum += cr * w
            skinYSum += yVal * w
            skinWeightSum += w
          }
        }
      }

      if (skinWeightSum < 20f && landmarkMask == null && (segSkinMap == null || segSkinMap.none { it > 0.45f })) {
        return null
      }

      val hasLocalStats = skinWeightSum >= 20f
      val meanCb = if (hasLocalStats) skinCbSum / skinWeightSum else 112f
      val meanCr = if (hasLocalStats) skinCrSum / skinWeightSum else 150f
      val meanY = if (hasLocalStats) skinYSum / skinWeightSum else 145f

      val skinCandidate = BooleanArray(mw * mh)
      for (idx in pixels.indices) {
        val c = pixels[idx]
        val r = Color.red(c)
        val g = Color.green(c)
        val b = Color.blue(c)

        // Never treat bright white cardstock or vivid red card diamond ink as finger skin!
        val neutralWhiteCard = abs(r - g) < 13 && abs(g - b) < 13 && yArr[idx] > 158f
        val vividCardRedInk = (r - g) > 58 && (r - b) > 58 && g < 110 && b < 110
        if (neutralWhiteCard || vividCardRedInk) continue

        val dCb = cbArr[idx] - meanCb
        val dCr = crArr[idx] - meanCr
        val dY = abs(yArr[idx] - meanY)
        val chromaDist = sqrt(dCb * dCb + dCr * dCr)

        val segProb = segSkinMap?.get(idx) ?: 0f
        val inSkeleton = landmarkMask?.get(idx) == true

        val mpSupport =
          (segProb >= 0.42f && (broadSkin[idx] || chromaDist < 22f)) ||
            (inSkeleton && (broadSkin[idx] || (hasLocalStats && chromaDist < 19f && dY < 68f && r > b)))
        val fallbackSkin =
          broadSkin[idx] || (hasLocalStats && chromaDist < 16f && dY < 62f && r > b)

        skinCandidate[idx] = mpSupport || (landmarkMask == null && fallbackSkin) || (!insideCard[idx] && fallbackSkin)
      }

      // Boundary-connected geodesic BFS starting strictly OUTSIDE the card quad
      val fingerMask = ByteArray(mw * mh)
      val visited = BooleanArray(mw * mh)
      val queue = IntArray(mw * mh)
      var head = 0
      var tail = 0

      for (idx in pixels.indices) {
        if (!insideCard[idx] && (skinCandidate[idx] || (segSkinMap?.get(idx) ?: 0f) > 0.55f)) {
          visited[idx] = true
          queue[tail++] = idx
        }
      }

      while (head < tail) {
        val idx = queue[head++]
        val cx = idx % mw
        val cy = idx / mw
        if (insideCard[idx]) {
          fingerMask[idx] = 255.toByte()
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

      val overlapCount = fingerMask.count { it != 0.toByte() }
      if (overlapCount < 14) return null

      // Refine & feather mask using OpenCV (close tiny nail/highlight holes + resize + 2px feather)
      val maskMat = Mat(mh, mw, CvType.CV_8UC1)
      maskMat.put(0, 0, fingerMask)

      val closeKernel = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(5.0, 5.0))
      Imgproc.morphologyEx(maskMat, maskMat, Imgproc.MORPH_CLOSE, closeKernel)
      closeKernel.release()

      val fullMask = Mat()
      Imgproc.resize(maskMat, fullMask, Size(roiW.toDouble(), roiH.toDouble()), 0.0, 0.0, Imgproc.INTER_LINEAR)
      maskMat.release()

      // Soft 2px Gaussian feather for seamless skin edge blending
      Imgproc.GaussianBlur(fullMask, fullMask, Size(5.0, 5.0), 1.6)

      // Convert single-channel alpha Mat to ARGB_8888 alpha mask Bitmap
      val merged = Mat()
      val whiteR = Mat(roiH, roiW, CvType.CV_8UC1, Scalar(255.0))
      org.opencv.core.Core.merge(listOf(whiteR, whiteR, whiteR, fullMask), merged)
      whiteR.release()
      fullMask.release()

      val outMaskBitmap = Bitmap.createBitmap(roiW, roiH, Bitmap.Config.ARGB_8888)
      org.opencv.android.Utils.matToBitmap(merged, outMaskBitmap)
      merged.release()

      return HandMaskResult(
        maskBitmap = outMaskBitmap,
        cropRect = Rect(roiLeft, roiTop, roiRight, roiBottom),
      )
    } finally {
      workBitmap.recycle()
    }
  }

  private fun runMediaPipeSkinSegmenter(
    context: Context,
    mpImage: com.google.mediapipe.framework.image.MPImage,
    w: Int,
    h: Int,
  ): FloatArray? {
    return runCatching {
      val baseOptions = BaseOptions.builder().setModelAssetPath(MODEL_SEGMENTER).build()
      val options =
        ImageSegmenter.ImageSegmenterOptions.builder()
          .setBaseOptions(baseOptions)
          .setRunningMode(RunningMode.IMAGE)
          .setOutputConfidenceMasks(true)
          .setOutputCategoryMask(false)
          .build()
      ImageSegmenter.createFromOptions(context, options).use { segmenter ->
        val result = segmenter.segment(mpImage)
        val masksOpt = result.confidenceMasks()
        if (!masksOpt.isPresent) return@use null
        val masks = masksOpt.get()
        // selfie_multiclass_256x256: class 2 = body-skin, class 3 = face-skin
        val bodyMaskImg = masks.getOrNull(2) ?: return@use null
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

        // Upsample to work resolution via OpenCV bilinear resize
        val smallMat = Mat(mh, mw, CvType.CV_32FC1)
        smallMat.put(0, 0, raw)
        val upMat = Mat()
        Imgproc.resize(smallMat, upMat, Size(w.toDouble(), h.toDouble()), 0.0, 0.0, Imgproc.INTER_LINEAR)
        smallMat.release()
        val out = FloatArray(w * h)
        upMat.get(0, 0, out)
        upMat.release()
        out
      }
    }.getOrNull()
  }

  private fun runMediaPipeHandLandmarker(
    context: Context,
    mpImage: com.google.mediapipe.framework.image.MPImage,
    w: Int,
    h: Int,
  ): BooleanArray? {
    return runCatching {
      val baseOptions = BaseOptions.builder().setModelAssetPath(MODEL_HAND_LANDMARKER).build()
      val options =
        HandLandmarker.HandLandmarkerOptions.builder()
          .setBaseOptions(baseOptions)
          .setRunningMode(RunningMode.IMAGE)
          .setNumHands(2)
          .setMinHandDetectionConfidence(0.28f)
          .setMinHandPresenceConfidence(0.28f)
          .build()
      HandLandmarker.createFromOptions(context, options).use { landmarker ->
        val result = landmarker.detect(mpImage)
        val hands = result.landmarks()
        if (hands.isEmpty()) return@use null

        val boneThickness = max(14.0, max(w, h) * 0.075).roundToInt()
        val skeletonMat = Mat.zeros(h, w, CvType.CV_8UC1)
        for (hand in hands) {
          if (hand.size < 21) continue
          for (bone in HAND_BONES) {
            val a = hand[bone[0]]
            val b = hand[bone[1]]
            Imgproc.line(
              skeletonMat,
              Point((a.x() * w).toDouble(), (a.y() * h).toDouble()),
              Point((b.x() * w).toDouble(), (b.y() * h).toDouble()),
              Scalar(255.0),
              boneThickness,
            )
          }
          // Slightly wider circle at fingertips (4, 8, 12, 16, 20)
          for (tipIdx in intArrayOf(4, 8, 12, 16, 20)) {
            val tip = hand[tipIdx]
            Imgproc.circle(
              skeletonMat,
              Point((tip.x() * w).toDouble(), (tip.y() * h).toDouble()),
              (boneThickness * 0.65).roundToInt(),
              Scalar(255.0),
              -1,
            )
          }
        }
        val bytes = ByteArray(w * h)
        skeletonMat.get(0, 0, bytes)
        skeletonMat.release()
        BooleanArray(w * h) { i -> bytes[i] != 0.toByte() }
      }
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
