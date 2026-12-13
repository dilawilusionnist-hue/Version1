package com.example.magic

import com.example.model.*

import com.example.model.DetectedCardQuad
import com.example.model.PointF2D
import java.util.ArrayDeque

import android.content.Context
import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import org.opencv.android.Utils
import org.opencv.calib3d.Calib3d
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfDMatch
import org.opencv.core.MatOfKeyPoint
import org.opencv.core.MatOfPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Rect
import org.opencv.core.Size
import org.opencv.features2d.AKAZE
import org.opencv.features2d.BFMatcher
import org.opencv.features2d.DescriptorMatcher
import org.opencv.imgproc.Imgproc

/**
 * Reference-card feature detector (AKAZE + Lowe ratio + RANSAC homography) for **Joker Mode**.
 *
 * Works in both real-time camera preview (with multi-frame corner smoothing & 0.3s stability
 * "Ready" tracking) and full-resolution capture/gallery detection (with optional straight-edge line
 * refinement when all 4 card edges are visible, falling back directly to the feature homography
 * when fingers/thumbs/weak contrast obscure card borders).
 */
class JokerReferenceDetector {

  data class JokerMatchResult(
    val quad: DetectedCardQuad,
    val homographyRefToImg: DoubleArray, // 3x3 from canonical [0..CANONICAL_W, 0..CANONICAL_H] -> normalized [0..1] * imgW/H
    val inlierCount: Int,
    val goodMatchCount: Int,
    val aspectRatio: Float,
    val minCornerAngleDeg: Float,
    val maxCornerAngleDeg: Float,
    val tiltDeg: Float,
    val areaFraction: Float,
    val refinedEdgesCount: Int,
    val confidence: Float,
    val hint: String? = null,
  ) {
    val isPlausibleQuad: Boolean
      get() =
        inlierCount >= MagicPipelineConstants.JOKER_MIN_INLIERS &&
          aspectRatio in MagicPipelineConstants.JOKER_MIN_ASPECT_RATIO..MagicPipelineConstants.JOKER_MAX_ASPECT_RATIO &&
          minCornerAngleDeg >= MagicPipelineConstants.JOKER_MIN_CORNER_ANGLE_DEG &&
          maxCornerAngleDeg <= MagicPipelineConstants.JOKER_MAX_CORNER_ANGLE_DEG &&
          tiltDeg <= MagicPipelineConstants.JOKER_MAX_TILT_DEGREES &&
          areaFraction in MagicPipelineConstants.JOKER_MIN_AREA_FRAC..MagicPipelineConstants.JOKER_MAX_AREA_FRAC
  }

  private val smoothWindow = ArrayList<DetectedCardQuad>()
  private var stableSinceMs: Long = 0L
  private var lastMatchSeenMs: Long = 0L

  fun resetPreviewSmoothing() {
    smoothWindow.clear()
    stableSinceMs = 0L
    lastMatchSeenMs = 0L
  }


  fun analyzeUprightMat(
    context: Context,
    bgr: Mat,
    guideBox: GuideBoxNormalized = GuideBoxNormalized(),
    nowMs: Long = System.currentTimeMillis(),
  ): LiveAnalysisState {
    val model = JokerReferenceManager.ensureReady(context)
      ?: return LiveAnalysisState(
        cardDetected = false,
        smoothedQuad = null,
        readiness = CardReadinessState.LOOKING,
        tipText = "Preparing Joker reference…",
      )
    val rawMatch = detectJokerInMat(bgr, model, MagicPipelineConstants.JOKER_PREVIEW_MAX_DIM, refineEdges = false)
    if (rawMatch == null || !rawMatch.isPlausibleQuad) {
      if (nowMs - lastMatchSeenMs > 280L) {
        smoothWindow.clear()
        stableSinceMs = 0L
      }
      val tip =
        when {
          rawMatch != null && rawMatch.inlierCount in 12 until MagicPipelineConstants.JOKER_MIN_INLIERS ->
            "Hold Joker steadier inside frame"
          rawMatch != null && rawMatch.tiltDeg > MagicPipelineConstants.JOKER_MAX_TILT_DEGREES ->
            "Tilt card closer to facing camera"
          else -> "Point camera at the Joker card"
        }
      return LiveAnalysisState(
        cardDetected = smoothWindow.isNotEmpty(),
        smoothedQuad = computeSmoothedQuad(),
        readiness = CardReadinessState.LOOKING,
        tipText = tip,
        diagnostics = CardDetectionDebugInfo(
          mode = DetectionMode.JOKER,
          thresholdSummary = "JOKER_AKAZE",
          cornersFound = rawMatch?.inlierCount ?: 0,
          aspectRatio = rawMatch?.aspectRatio ?: 0f,
          tiltDeg = rawMatch?.tiltDeg ?: 0f,
          areaPercentOfGuide = (rawMatch?.areaFraction ?: 0f) * 100f,
          failingGate = rawMatch?.hint ?: "Inliers ${rawMatch?.inlierCount ?: 0}/${MagicPipelineConstants.JOKER_MIN_INLIERS}",
        ),
      )
    }
    lastMatchSeenMs = nowMs
    if (smoothWindow.size >= MagicPipelineConstants.PREVIEW_QUAD_SMOOTH_FRAMES) {
      smoothWindow.removeAt(0)
    }
    smoothWindow.add(rawMatch.quad)
    val smoothed = computeSmoothedQuad() ?: rawMatch.quad
    val maxJump =
      if (smoothWindow.size >= 2) maxCornerJump(smoothWindow.last(), smoothWindow[smoothWindow.size - 2])
      else 0f
    if (stableSinceMs == 0L || maxJump > 0.045f) {
      stableSinceMs = nowMs
    }
    val holdElapsed = nowMs - stableSinceMs
    val isReady = holdElapsed >= MagicPipelineConstants.JOKER_READY_HOLD_MS
    val centeredOk =
      abs(smoothed.center.x - guideBox.centerX) <= 0.24f &&
        abs(smoothed.center.y - guideBox.centerY) <= 0.24f
    val tip =
      when {
        isReady -> "Ready"
        !centeredOk -> "Center the Joker in guide"
        else -> "Hold steady…"
      }
    return LiveAnalysisState(
      cardDetected = true,
      smoothedQuad = smoothed,
      readiness = if (isReady) CardReadinessState.READY else CardReadinessState.HOLD_STEADY,
      tipText = tip,
      isStableForAutoCapture = isReady && holdElapsed >= MagicPipelineConstants.AUTO_CAPTURE_HOLD_MS,
      diagnostics = CardDetectionDebugInfo(
        mode = DetectionMode.JOKER,
        thresholdSummary = "JOKER_AKAZE",
        cornersFound = rawMatch.inlierCount,
        aspectRatio = rawMatch.aspectRatio,
        tiltDeg = rawMatch.tiltDeg,
        areaPercentOfGuide = rawMatch.areaFraction * 100f,
        failingGate = if (isReady) "Ready" else "Stabilizing",
      ),
    )
  }

  fun analyzePreviewFrame(
    context: Context,
    frameBitmap: Bitmap,
    guideBox: GuideBoxNormalized,
    nowMs: Long = System.currentTimeMillis(),
  ): LiveAnalysisState {
    val model = JokerReferenceManager.ensureReady(context)
      ?: return LiveAnalysisState(
        cardDetected = false,
        smoothedQuad = null,
        readiness = CardReadinessState.LOOKING,
        tipText = "Preparing Joker reference…",
      )

    val rawMatch = detectJokerInBitmap(frameBitmap, model, MagicPipelineConstants.JOKER_PREVIEW_MAX_DIM, refineEdges = false)
    if (rawMatch == null || !rawMatch.isPlausibleQuad) {
      if (nowMs - lastMatchSeenMs > 280L) {
        smoothWindow.clear()
        stableSinceMs = 0L
      }
      val tip =
        when {
          rawMatch != null && rawMatch.inlierCount in 12 until MagicPipelineConstants.JOKER_MIN_INLIERS ->
            "Hold Joker steadier inside frame"
          rawMatch != null && rawMatch.tiltDeg > MagicPipelineConstants.JOKER_MAX_TILT_DEGREES ->
            "Tilt card closer to facing camera"
          else -> "Point camera at the Joker card"
        }
      return LiveAnalysisState(
        cardDetected = smoothWindow.isNotEmpty(),
        smoothedQuad = computeSmoothedQuad(),
        readiness = CardReadinessState.LOOKING,
        tipText = tip,
        diagnostics = CardDetectionDebugInfo(
          mode = DetectionMode.JOKER,
          thresholdSummary = "JOKER_AKAZE",
          cornersFound = rawMatch?.inlierCount ?: 0,
          aspectRatio = rawMatch?.aspectRatio ?: 0f,
          tiltDeg = rawMatch?.tiltDeg ?: 0f,
          areaPercentOfGuide = (rawMatch?.areaFraction ?: 0f) * 100f,
          failingGate = rawMatch?.hint ?: "Inliers ${rawMatch?.inlierCount ?: 0}/${MagicPipelineConstants.JOKER_MIN_INLIERS}",
        ),
      )
    }

    lastMatchSeenMs = nowMs
    if (smoothWindow.size >= MagicPipelineConstants.PREVIEW_QUAD_SMOOTH_FRAMES) {
      smoothWindow.removeAt(0)
    }
    smoothWindow.add(rawMatch.quad)
    val smoothed = computeSmoothedQuad() ?: rawMatch.quad

    val maxJump =
      if (smoothWindow.size >= 2) maxCornerJump(smoothWindow.last(), smoothWindow[smoothWindow.size - 2])
      else 0f
    if (stableSinceMs == 0L || maxJump > 0.045f) {
      stableSinceMs = nowMs
    }

    val holdElapsed = nowMs - stableSinceMs
    val isReady = holdElapsed >= MagicPipelineConstants.JOKER_READY_HOLD_MS
    val centeredOk =
      abs(smoothed.center.x - guideBox.centerX) <= 0.24f &&
        abs(smoothed.center.y - guideBox.centerY) <= 0.24f
    val tip =
      when {
        isReady -> "Ready"
        !centeredOk -> "Center the Joker in guide"
        else -> "Hold steady…"
      }

    return LiveAnalysisState(
      cardDetected = true,
      smoothedQuad = smoothed,
      readiness = if (isReady) CardReadinessState.READY else CardReadinessState.HOLD_STEADY,
      tipText = tip,
      isStableForAutoCapture = isReady && holdElapsed >= MagicPipelineConstants.AUTO_CAPTURE_HOLD_MS,
      diagnostics = CardDetectionDebugInfo(
        mode = DetectionMode.JOKER,
        thresholdSummary = "JOKER_AKAZE",
        cornersFound = rawMatch.inlierCount,
        aspectRatio = rawMatch.aspectRatio,
        tiltDeg = rawMatch.tiltDeg,
        areaPercentOfGuide = rawMatch.areaFraction * 100f,
        failingGate = if (isReady) "Ready" else "Stabilizing",
      ),
    )
  }

  private fun computeSmoothedQuad(): DetectedCardQuad? {
    if (smoothWindow.isEmpty()) return null
    var tlX = 0f; var tlY = 0f
    var trX = 0f; var trY = 0f
    var brX = 0f; var brY = 0f
    var blX = 0f; var blY = 0f
    var wSum = 0f
    smoothWindow.forEachIndexed { idx, q ->
      val w = (idx + 1).toFloat()
      tlX += q.topLeft.x * w; tlY += q.topLeft.y * w
      trX += q.topRight.x * w; trY += q.topRight.y * w
      brX += q.bottomRight.x * w; brY += q.bottomRight.y * w
      blX += q.bottomLeft.x * w; blY += q.bottomLeft.y * w
      wSum += w
    }
    val inv = 1f / wSum
    return DetectedCardQuad(
      PointF2D(tlX * inv, tlY * inv),
      PointF2D(trX * inv, trY * inv),
      PointF2D(brX * inv, brY * inv),
      PointF2D(blX * inv, blY * inv),
    )
  }

  private fun maxCornerJump(a: DetectedCardQuad, b: DetectedCardQuad): Float =
    max(
      max(hypot(a.topLeft.x - b.topLeft.x, a.topLeft.y - b.topLeft.y), hypot(a.topRight.x - b.topRight.x, a.topRight.y - b.topRight.y)),
      max(hypot(a.bottomRight.x - b.bottomRight.x, a.bottomRight.y - b.bottomRight.y), hypot(a.bottomLeft.x - b.bottomLeft.x, a.bottomLeft.y - b.bottomLeft.y)),
    )

  companion object {
    /**
     * Detects the registered Joker card inside [source] via AKAZE feature matching + RANSAC
     * homography. Optionally refines the 4 corners at full resolution using visible edge line-fit
     * (trusting the feature homography whenever `< 4` edges have strong crisp support).
     */
    fun detectJokerInBitmap(
      source: Bitmap,
      model: JokerReferenceManager.ReferenceModel,
      maxDetectDim: Int = MagicPipelineConstants.JOKER_CAPTURE_MAX_DIM,
      refineEdges: Boolean = true,
    ): JokerMatchResult? {
      if (source.width < 64 || source.height < 64) return null
      if (!OpenCvInitializer.ensureLoaded()) return null

      val rgba = Mat()
      val fullBgr = Mat()
      Utils.bitmapToMat(source, rgba)
      Imgproc.cvtColor(rgba, fullBgr, Imgproc.COLOR_RGBA2BGR)
      rgba.release()

      try {
        return detectJokerInMat(fullBgr, model, maxDetectDim, refineEdges)
      } finally {
        fullBgr.release()
      }
    }

    internal fun detectJokerInMat(
      fullBgr: Mat,
      model: JokerReferenceManager.ReferenceModel,
      maxDetectDim: Int,
      refineEdges: Boolean,
    ): JokerMatchResult? {
      val imgW = fullBgr.cols()
      val imgH = fullBgr.rows()
      val longSide = max(imgW, imgH).toFloat()
      val scale = min(1f, maxDetectDim / longSide)
      val dw = (imgW * scale).roundToInt().coerceAtLeast(64)
      val dh = (imgH * scale).roundToInt().coerceAtLeast(64)

      val detBgr = Mat()
      if (scale < 0.999f) {
        Imgproc.resize(fullBgr, detBgr, Size(dw.toDouble(), dh.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
      } else {
        fullBgr.copyTo(detBgr)
      }

      val detGray = Mat()
      Imgproc.cvtColor(detBgr, detGray, Imgproc.COLOR_BGR2GRAY)
      val clahe = Imgproc.createCLAHE(2.2, Size(8.0, 8.0))
      val eqGray = Mat()
      clahe.apply(detGray, eqGray)
      detGray.release()
      detBgr.release()

      val akaze = AKAZE.create()
      val sceneKpMat = MatOfKeyPoint()
      val sceneDesc = Mat()
      akaze.detectAndCompute(eqGray, Mat(), sceneKpMat, sceneDesc)
      eqGray.release()
      val sceneKps = sceneKpMat.toList()
      sceneKpMat.release()

      if (sceneKps.size < 20 || sceneDesc.empty()) {
        sceneDesc.release()
        return null
      }

      val trainDesc = model.descriptors ?: run {
        sceneDesc.release()
        return null
      }
      // Match query=scene descriptors against train=reference descriptors using Hamming distance
      val matcher = BFMatcher.create(DescriptorMatcher.BRUTEFORCE_HAMMING, false)
      val knnMatches = ArrayList<MatOfDMatch>()
      matcher.knnMatch(sceneDesc, trainDesc, knnMatches, 2)
      sceneDesc.release()

      val goodRefPts = ArrayList<Point>(knnMatches.size)
      val goodScenePts = ArrayList<Point>(knnMatches.size)
      val scaleToFullX = imgW.toDouble() / dw.toDouble()
      val scaleToFullY = imgH.toDouble() / dh.toDouble()
      val featToCanX = model.featureW.toDouble() / JokerReferenceManager.CANONICAL_W.toDouble()
      val featToCanY = model.featureH.toDouble() / JokerReferenceManager.CANONICAL_H.toDouble()

      for (mMat in knnMatches) {
        val arr = mMat.toArray()
        mMat.release()
        if (arr.size < 2) continue
        val m0 = arr[0]
        val m1 = arr[1]
        if (m0.distance < 0.78f * m1.distance) {
          val refKp = model.keyPoints[m0.trainIdx]
          val scnKp = sceneKps[m0.queryIdx]
          // Canonical [CANONICAL_W x CANONICAL_H] -> Full image pixels
          goodRefPts.add(Point(refKp.pt.x / featToCanX, refKp.pt.y / featToCanY))
          goodScenePts.add(Point(scnKp.pt.x * scaleToFullX, scnKp.pt.y * scaleToFullY))
        }
      }

      if (goodRefPts.size < MagicPipelineConstants.JOKER_MIN_INLIERS) {
        return JokerMatchResult(
          quad = DetectedCardQuad(PointF2D(0f, 0f), PointF2D(1f, 0f), PointF2D(1f, 1f), PointF2D(0f, 1f)),
          homographyRefToImg = DoubleArray(9),
          inlierCount = goodRefPts.size,
          goodMatchCount = goodRefPts.size,
          aspectRatio = 0f,
          minCornerAngleDeg = 0f,
          maxCornerAngleDeg = 0f,
          tiltDeg = 90f,
          areaFraction = 0f,
          refinedEdgesCount = 0,
          confidence = 0f,
          hint = "Too few good matches (${goodRefPts.size})",
        )
      }

      val srcMat = MatOfPoint2f().apply { fromList(goodRefPts) }
      val dstMat = MatOfPoint2f().apply { fromList(goodScenePts) }
      val inlierMask = Mat()
      val reprojThresh = (max(imgW, imgH) * 0.0055).coerceIn(4.0, 14.0)
      val hMat = Calib3d.findHomography(srcMat, dstMat, Calib3d.RANSAC, reprojThresh, inlierMask, 2500, 0.995)
      srcMat.release()
      dstMat.release()

      if (hMat.empty()) {
        inlierMask.release()
        hMat.release()
        return null
      }

      val maskBytes = ByteArray(inlierMask.rows())
      inlierMask.get(0, 0, maskBytes)
      inlierMask.release()
      val inliers = maskBytes.count { it != 0.toByte() }

      // Refit least-squares homography over RANSAC inliers for sharper stability
      val inlierRef = ArrayList<Point>(inliers)
      val inlierScn = ArrayList<Point>(inliers)
      for (i in maskBytes.indices) {
        if (maskBytes[i] != 0.toByte()) {
          inlierRef.add(goodRefPts[i])
          inlierScn.add(goodScenePts[i])
        }
      }

      val finalH =
        if (inlierRef.size >= 8) {
          val rMat = MatOfPoint2f().apply { fromList(inlierRef) }
          val sMat = MatOfPoint2f().apply { fromList(inlierScn) }
          val refit = Calib3d.findHomography(rMat, sMat, 0)
          rMat.release(); sMat.release()
          if (!refit.empty()) {
            hMat.release()
            refit
          } else {
            refit.release()
            hMat
          }
        } else {
          hMat
        }

      val cw = JokerReferenceManager.CANONICAL_W.toDouble()
      val ch = JokerReferenceManager.CANONICAL_H.toDouble()
      val refCorners = MatOfPoint2f(Point(0.0, 0.0), Point(cw, 0.0), Point(cw, ch), Point(0.0, ch))
      val imgCorners = MatOfPoint2f()
      Core.perspectiveTransform(refCorners, imgCorners, finalH)
      val ptsPx = imgCorners.toArray()
      refCorners.release()
      imgCorners.release()

      val hArr = DoubleArray(9)
      finalH.get(0, 0, hArr)
      finalH.release()

      if (ptsPx.size != 4) return null

      var quadNorm = DetectedCardQuad(
        topLeft = PointF2D((ptsPx[0].x / imgW).toFloat(), (ptsPx[0].y / imgH).toFloat()),
        topRight = PointF2D((ptsPx[1].x / imgW).toFloat(), (ptsPx[1].y / imgH).toFloat()),
        bottomRight = PointF2D((ptsPx[2].x / imgW).toFloat(), (ptsPx[2].y / imgH).toFloat()),
        bottomLeft = PointF2D((ptsPx[3].x / imgW).toFloat(), (ptsPx[3].y / imgH).toFloat()),
      )

      val metrics = evaluateQuadGeometry(quadNorm, imgW, imgH)
      if (!metrics.isConvex) {
        return JokerMatchResult(
          quad = quadNorm,
          homographyRefToImg = hArr,
          inlierCount = 0,
          goodMatchCount = goodRefPts.size,
          aspectRatio = metrics.aspectRatio,
          minCornerAngleDeg = metrics.minAngleDeg,
          maxCornerAngleDeg = metrics.maxAngleDeg,
          tiltDeg = metrics.tiltDeg,
          areaFraction = metrics.areaFrac,
          refinedEdgesCount = 0,
          confidence = 0f,
          hint = "Non-convex homography",
        )
      }

      var refinedEdges = 0
      var finalHArr = hArr
      if (refineEdges &&
        inliers >= MagicPipelineConstants.JOKER_MIN_INLIERS &&
        metrics.aspectRatio in MagicPipelineConstants.JOKER_MIN_ASPECT_RATIO..MagicPipelineConstants.JOKER_MAX_ASPECT_RATIO
      ) {
        val edgeRefine = refineCornersAtFullResIfAll4Visible(fullBgr, ptsPx)
        refinedEdges = edgeRefine.second
        if (edgeRefine.first != null && refinedEdges >= 3) {
          val rPts = edgeRefine.first!!
          val rNorm = DetectedCardQuad(
            topLeft = PointF2D((rPts[0].x / imgW).toFloat(), (rPts[0].y / imgH).toFloat()),
            topRight = PointF2D((rPts[1].x / imgW).toFloat(), (rPts[1].y / imgH).toFloat()),
            bottomRight = PointF2D((rPts[2].x / imgW).toFloat(), (rPts[2].y / imgH).toFloat()),
            bottomLeft = PointF2D((rPts[3].x / imgW).toFloat(), (rPts[3].y / imgH).toFloat()),
          )
          val rm = evaluateQuadGeometry(rNorm, imgW, imgH)
          if (rm.isConvex &&
            rm.aspectRatio in MagicPipelineConstants.JOKER_MIN_ASPECT_RATIO..MagicPipelineConstants.JOKER_MAX_ASPECT_RATIO &&
            rm.minAngleDeg >= MagicPipelineConstants.JOKER_MIN_CORNER_ANGLE_DEG &&
            rm.maxAngleDeg <= MagicPipelineConstants.JOKER_MAX_CORNER_ANGLE_DEG
          ) {
            quadNorm = rNorm
            // Update homography from canonical reference to refined full-res corners
            val cMat = MatOfPoint2f(Point(0.0, 0.0), Point(cw, 0.0), Point(cw, ch), Point(0.0, ch))
            val dstR = MatOfPoint2f(rPts[0], rPts[1], rPts[2], rPts[3])
            val hRefined = Imgproc.getPerspectiveTransform(cMat, dstR)
            val newH = DoubleArray(9)
            hRefined.get(0, 0, newH)
            cMat.release(); dstR.release(); hRefined.release()
            finalHArr = newH
          }
        }
      }

      val finalMetrics = evaluateQuadGeometry(quadNorm, imgW, imgH)
      val conf = (inliers / 60f).coerceIn(0f, 1f)
      return JokerMatchResult(
        quad = quadNorm,
        homographyRefToImg = finalHArr,
        inlierCount = inliers,
        goodMatchCount = goodRefPts.size,
        aspectRatio = finalMetrics.aspectRatio,
        minCornerAngleDeg = finalMetrics.minAngleDeg,
        maxCornerAngleDeg = finalMetrics.maxAngleDeg,
        tiltDeg = finalMetrics.tiltDeg,
        areaFraction = finalMetrics.areaFrac,
        refinedEdgesCount = refinedEdges,
        confidence = conf,
      )
    }

    /**
     * Searches along the 4 edges predicted by RANSAC homography in full-res luminance space.
     * Returns `(refinedCorners, countOfCrispVisibleEdges)`.
     * Only replaces corners when all 4 edges have crisp support AND corner shift is bounded;
     * otherwise returns `(null, visibleCount)` so the caller trusts the feature homography directly.
     */
    internal fun refineCornersAtFullResIfAll4Visible(
      fullBgr: Mat,
      coarsePtsPx: Array<Point>,
    ): Pair<Array<Point>?, Int> {
      val w = fullBgr.cols()
      val h = fullBgr.rows()
      val gray = Mat()
      Imgproc.cvtColor(fullBgr, gray, Imgproc.COLOR_BGR2GRAY)
      val gData = ByteArray(w * h)
      gray.get(0, 0, gData)
      gray.release()
      val bgrData = ByteArray(w * h * 3)
      fullBgr.get(0, 0, bgrData)

      val cardLong = max(
        hypot(coarsePtsPx[3].x - coarsePtsPx[0].x, coarsePtsPx[3].y - coarsePtsPx[0].y),
        hypot(coarsePtsPx[2].x - coarsePtsPx[1].x, coarsePtsPx[2].y - coarsePtsPx[1].y),
      )
      val searchHalf = (cardLong * 0.012).roundToInt().coerceIn(4, 12)
      val minContrastStep = 14.0

      val cx = coarsePtsPx.sumOf { it.x } * 0.25
      val cy = coarsePtsPx.sumOf { it.y } * 0.25

      data class EdgeLine(val nx: Double, val ny: Double, val d: Double)

      fun gAt(x: Double, y: Double): Double {
        val xi = x.roundToInt().coerceIn(0, w - 1)
        val yi = y.roundToInt().coerceIn(0, h - 1)
        return (gData[yi * w + xi].toInt() and 0xFF).toDouble()
      }

      fun isSkinAt(x: Double, y: Double): Boolean {
        val xi = x.roundToInt().coerceIn(0, w - 1)
        val yi = y.roundToInt().coerceIn(0, h - 1)
        val p = (yi * w + xi) * 3
        val b = bgrData[p].toInt() and 0xFF
        val g = bgrData[p + 1].toInt() and 0xFF
        val r = bgrData[p + 2].toInt() and 0xFF
        val yLuma = 0.299f * r + 0.587f * g + 0.114f * b
        val cb = 128f - 0.168736f * r - 0.331264f * g + 0.5f * b
        val cr = 128f + 0.5f * r - 0.418688f * g - 0.081312f * b
        return yLuma >= 24f && cb in 74f..128f && cr in 131f..182f && r >= b + 9 && r >= g - 3
      }

      val fittedLines = arrayOfNulls<EdgeLine>(4)
      var crispEdges = 0

      for (edgeIdx in 0 until 4) {
        val a = coarsePtsPx[edgeIdx]
        val b = coarsePtsPx[(edgeIdx + 1) % 4]
        val dx = b.x - a.x
        val dy = b.y - a.y
        val len = hypot(dx, dy)
        if (len < 30.0) continue
        // Outward normal pointing away from card center
        var nx = -dy / len
        var ny = dx / len
        val midX = (a.x + b.x) * 0.5
        val midY = (a.y + b.y) * 0.5
        if (nx * (midX - cx) + ny * (midY - cy) < 0.0) {
          nx = -nx; ny = -ny
        }

        val samples = ArrayList<Point>(24)
        val nSteps = 24
        for (i in 0 until nSteps) {
          val t = 0.12 + 0.76 * (i.toDouble() / (nSteps - 1))
          val sx = a.x + dx * t
          val sy = a.y + dy * t
          if (sx < 4 || sx >= w - 4 || sy < 4 || sy >= h - 4) continue
          if (isSkinAt(sx, sy) || isSkinAt(sx - nx * 4.0, sy - ny * 4.0) || isSkinAt(sx + nx * 4.0, sy + ny * 4.0)) {
            continue
          }

          var bestOff = 0
          var bestScore = 0.0
          for (off in -searchHalf..searchHalf) {
            val px = sx + nx * off
            val py = sy + ny * off
            if (isSkinAt(px, py)) continue
            // Inside (-2.5 px) must stay clean card paper side while outside (+2.5 px) contrasts
            val gIn = gAt(px - nx * 2.5, py - ny * 2.5)
            val gCenter = gAt(px, py)
            val gOut = gAt(px + nx * 2.5, py + ny * 2.5)
            val gFarOut = gAt(px + nx * 5.5, py + ny * 5.5)
            val step = gIn - gOut
            val bevelValley = max(0.0, min(gIn, gFarOut) - gCenter)
            val stillWhiteOutside = gOut >= 150.0 && gFarOut >= 150.0 && abs(gIn - gFarOut) < 16.0 && bevelValley < 5.0
            val mag =
              when {
                gIn < 90.0 -> abs(step) * 0.30 // Avoid slipping outside onto dark background
                stillWhiteOutside -> abs(step) * 0.35 // Avoid snapping inward onto inner Joker frame
                step >= 8.0 -> step * 1.25 + bevelValley * 1.2
                else -> abs(step) * 0.72 + bevelValley * 1.4
              }
            if (mag > bestScore) {
              bestScore = mag
              bestOff = off
            }
          }
          if (bestScore >= minContrastStep) {
            samples.add(Point(sx + nx * bestOff, sy + ny * bestOff))
          }
        }

        if (samples.size >= 11) {
          // Strict 2.0px median outlier rejection relative to coarse normal projection
          val projs = samples.map { p -> (p.x - a.x) * nx + (p.y - a.y) * ny }.sorted()
          val medProj = projs[projs.size / 2]
          val filtered = samples.filter { p -> abs((p.x - a.x) * nx + (p.y - a.y) * ny - medProj) <= 2.0 }
          if (filtered.size >= 11) {
            val mx = filtered.sumOf { it.x } / filtered.size
            val my = filtered.sumOf { it.y } / filtered.size
            var sxx = 0.0; var sxy = 0.0; var syy = 0.0
            for (p in filtered) {
              val ux = p.x - mx; val uy = p.y - my
              sxx += ux * ux; sxy += ux * uy; syy += uy * uy
            }
            // Eigenvector of smallest eigenvalue of covariance
            val trace = sxx + syy
            val det = sxx * syy - sxy * sxy
            val disc = sqrtSafe(trace * trace * 0.25 - det)
            val lambdaMin = trace * 0.5 - disc
            var lnx: Double
            var lny: Double
            if (abs(sxy) > 1e-6) {
              lnx = lambdaMin - syy
              lny = sxy
            } else if (sxx < syy) {
              lnx = 1.0; lny = 0.0
            } else {
              lnx = 0.0; lny = 1.0
            }
            val nLen = hypot(lnx, lny)
            if (nLen > 1e-6) {
              lnx /= nLen; lny /= nLen
              val ld = lnx * mx + lny * my
              fittedLines[edgeIdx] = EdgeLine(lnx, lny, ld)
              crispEdges++
            }
          }
        }
      }

      fun intersect(l1: EdgeLine, l2: EdgeLine): Point? {
        val det = l1.nx * l2.ny - l2.nx * l1.ny
        if (abs(det) < 1e-4) return null
        val ix = (l1.d * l2.ny - l2.d * l1.ny) / det
        val iy = (l1.nx * l2.d - l2.nx * l1.d) / det
        return Point(ix, iy)
      }

      // If 1 edge (e.g. bottom edge occluded by thumb) wasn't crisp, extrapolate it from opposite + 5:7 aspect ratio
      if (crispEdges == 3) {
        val weakIdx = fittedLines.indexOfFirst { it == null }
        val oppIdx = (weakIdx + 2) % 4
        val adjA = fittedLines[(weakIdx + 1) % 4]
        val adjB = fittedLines[(weakIdx + 3) % 4]
        val opp = fittedLines[oppIdx]
        if (weakIdx >= 0 && opp != null && adjA != null && adjB != null) {
          val p1 = intersect(opp, adjA)
          val p2 = intersect(opp, adjB)
          if (p1 != null && p2 != null) {
            val oppLen = hypot(p2.x - p1.x, p2.y - p1.y)
            val targetSpan =
              if (weakIdx == 0 || weakIdx == 2) oppLen / MagicPipelineConstants.CARD_ASPECT_RATIO.toDouble()
              else oppLen * MagicPipelineConstants.CARD_ASPECT_RATIO.toDouble()
            val oppMidX = (p1.x + p2.x) * 0.5
            val oppMidY = (p1.y + p2.y) * 0.5
            val seedMidX = (coarsePtsPx[weakIdx].x + coarsePtsPx[(weakIdx + 1) % 4].x) * 0.5
            val seedMidY = (coarsePtsPx[weakIdx].y + coarsePtsPx[(weakIdx + 1) % 4].y) * 0.5
            val sign = if ((seedMidX - oppMidX) * opp.nx + (seedMidY - oppMidY) * opp.ny >= 0.0) 1.0 else -1.0
            val newD = opp.nx * (oppMidX + sign * opp.nx * targetSpan) + opp.ny * (oppMidY + sign * opp.ny * targetSpan)
            fittedLines[weakIdx] = EdgeLine(opp.nx, opp.ny, newD)
          }
        }
      }

      if (crispEdges < 3 || fittedLines.any { it == null }) return Pair(null, crispEdges)

      val lTop = fittedLines[0]!!
      val lRight = fittedLines[1]!!
      val lBot = fittedLines[2]!!
      val lLeft = fittedLines[3]!!

      val tl = intersect(lTop, lLeft) ?: return Pair(null, crispEdges)
      val tr = intersect(lTop, lRight) ?: return Pair(null, crispEdges)
      val br = intersect(lBot, lRight) ?: return Pair(null, crispEdges)
      val bl = intersect(lBot, lLeft) ?: return Pair(null, crispEdges)
      val refined = arrayOf(tl, tr, br, bl)

      val maxShiftAllowed = (cardLong * 0.022).coerceIn(5.0, 20.0)
      for (i in 0 until 4) {
        if (hypot(refined[i].x - coarsePtsPx[i].x, refined[i].y - coarsePtsPx[i].y) > maxShiftAllowed) {
          return Pair(null, crispEdges)
        }
      }
      return Pair(refined, crispEdges)
    }

    /**
     * Detects a flat Joker card placed on a dark background (used by the hidden "Register card"
     * screen to rectify the user's photographed Joker into an upright 5:7 reference bitmap).
     */
    fun extractFlatCardFromDarkBackground(photo: Bitmap): Bitmap? {
      if (!OpenCvInitializer.ensureLoaded()) return null
      val rgba = Mat()
      val bgr = Mat()
      Utils.bitmapToMat(photo, rgba)
      Imgproc.cvtColor(rgba, bgr, Imgproc.COLOR_RGBA2BGR)
      rgba.release()

      val gray = Mat()
      Imgproc.cvtColor(bgr, gray, Imgproc.COLOR_BGR2GRAY)
      val blurred = Mat()
      Imgproc.GaussianBlur(gray, blurred, Size(7.0, 7.0), 1.5)
      gray.release()

      val thresh = Mat()
      Imgproc.threshold(blurred, thresh, 0.0, 255.0, Imgproc.THRESH_BINARY + Imgproc.THRESH_OTSU)
      blurred.release()

      val closeK = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(11.0, 11.0))
      Imgproc.morphologyEx(thresh, thresh, Imgproc.MORPH_CLOSE, closeK)
      closeK.release()

      val contours = ArrayList<MatOfPoint>()
      val hierarchy = Mat()
      Imgproc.findContours(thresh, contours, hierarchy, Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)
      thresh.release()
      hierarchy.release()

      val imgArea = bgr.cols().toDouble() * bgr.rows().toDouble()
      var bestQuad: Array<Point>? = null
      var bestArea = 0.0

      for (c in contours) {
        val area = Imgproc.contourArea(c)
        if (area > imgArea * 0.12 && area < imgArea * 0.96 && area > bestArea) {
          val c2f = MatOfPoint2f(*c.toArray())
          val peri = Imgproc.arcLength(c2f, true)
          val approx = MatOfPoint2f()
          Imgproc.approxPolyDP(c2f, approx, peri * 0.02, true)
          c2f.release()
          val pts = approx.toArray()
          approx.release()
          if (pts.size == 4) {
            bestArea = area
            bestQuad = orderQuadPointsClockwise(pts)
          }
        }
        c.release()
      }

      if (bestQuad == null) {
        bgr.release()
        return null
      }

      // Refine on full-res straight edges so rounded corners don't shrink card margins
      val refined = refineCornersAtFullResIfAll4Visible(bgr, bestQuad).first ?: bestQuad

      val dstW = JokerReferenceManager.CANONICAL_W
      val dstH = JokerReferenceManager.CANONICAL_H
      val srcMat = MatOfPoint2f(*refined)
      val dstMat = MatOfPoint2f(
        Point(0.0, 0.0),
        Point(dstW.toDouble(), 0.0),
        Point(dstW.toDouble(), dstH.toDouble()),
        Point(0.0, dstH.toDouble()),
      )
      val h = Imgproc.getPerspectiveTransform(srcMat, dstMat)
      val flatBgr = Mat()
      Imgproc.warpPerspective(bgr, flatBgr, h, Size(dstW.toDouble(), dstH.toDouble()), Imgproc.INTER_CUBIC, Core.BORDER_REPLICATE)
      srcMat.release(); dstMat.release(); h.release(); bgr.release()

      // If card was laid sideways (width edge longer than height edge in photo), ensure 5:7 upright
      val outBmp = BlankCardProcessor.matBgrToBitmap(flatBgr)
      flatBgr.release()
      return outBmp
    }

    private fun orderQuadPointsClockwise(pts: Array<Point>): Array<Point> {
      val sortedBySum = pts.sortedBy { it.x + it.y }
      val tl = sortedBySum.first()
      val br = sortedBySum.last()
      val sortedByDiff = pts.sortedBy { it.x - it.y }
      val bl = sortedByDiff.first()
      val tr = sortedByDiff.last()
      val topEdge = hypot(tr.x - tl.x, tr.y - tl.y)
      val leftEdge = hypot(bl.x - tl.x, bl.y - tl.y)
      // Ensure topEdge is shorter side (portrait 5:7)
      return if (topEdge > leftEdge * 1.15) {
        arrayOf(tr, br, bl, tl)
      } else {
        arrayOf(tl, tr, br, bl)
      }
    }

    internal data class QuadMetrics(
      val isConvex: Boolean,
      val aspectRatio: Float,
      val minAngleDeg: Float,
      val maxAngleDeg: Float,
      val tiltDeg: Float,
      val areaFrac: Float,
    )

    internal fun evaluateQuadGeometry(q: DetectedCardQuad, imgW: Int, imgH: Int): QuadMetrics {
      val p = arrayOf(
        Point(q.topLeft.x * imgW.toDouble(), q.topLeft.y * imgH.toDouble()),
        Point(q.topRight.x * imgW.toDouble(), q.topRight.y * imgH.toDouble()),
        Point(q.bottomRight.x * imgW.toDouble(), q.bottomRight.y * imgH.toDouble()),
        Point(q.bottomLeft.x * imgW.toDouble(), q.bottomLeft.y * imgH.toDouble()),
      )
      var pos = 0
      var neg = 0
      for (i in 0 until 4) {
        val a = p[i]; val b = p[(i + 1) % 4]; val c = p[(i + 2) % 4]
        val cross = (b.x - a.x) * (c.y - b.y) - (b.y - a.y) * (c.x - b.x)
        if (cross > 1.0) pos++ else if (cross < -1.0) neg++
      }
      val isConvex = (pos == 4 || neg == 4)

      val topW = hypot(p[1].x - p[0].x, p[1].y - p[0].y)
      val botW = hypot(p[2].x - p[3].x, p[2].y - p[3].y)
      val leftH = hypot(p[3].x - p[0].x, p[3].y - p[0].y)
      val rightH = hypot(p[2].x - p[1].x, p[2].y - p[1].y)
      val meanW = (topW + botW) * 0.5
      val meanH = (leftH + rightH) * 0.5
      val aspect = if (meanH > 1.0) (meanW / meanH).toFloat() else 0f

      var minAng = 180f
      var maxAng = 0f
      for (i in 0 until 4) {
        val prev = p[(i + 3) % 4]; val cur = p[i]; val next = p[(i + 1) % 4]
        val v1x = prev.x - cur.x; val v1y = prev.y - cur.y
        val v2x = next.x - cur.x; val v2y = next.y - cur.y
        val d = hypot(v1x, v1y) * hypot(v2x, v2y)
        if (d > 1e-4) {
          val cosA = ((v1x * v2x + v1y * v2y) / d).coerceIn(-1.0, 1.0)
          val deg = Math.toDegrees(acos(cosA)).toFloat()
          if (deg < minAng) minAng = deg
          if (deg > maxAng) maxAng = deg
        }
      }

      // Estimate out-of-plane perspective tilt from foreshortened side asymmetry + aspect shift
      val maxDimRatioH = max(leftH, rightH).coerceAtLeast(1.0)
      val maxDimRatioW = max(topW, botW).coerceAtLeast(1.0)
      val asymH = abs(leftH - rightH) / maxDimRatioH
      val asymW = abs(topW - botW) / maxDimRatioW
      val tiltFromSym = Math.toDegrees(acos((1.0 - max(asymH, asymW) * 1.4).coerceIn(0.35, 1.0))).toFloat()
      val angleDev = max(abs(90f - minAng), abs(maxAng - 90f)) * 0.85f
      val tiltDeg = max(tiltFromSym, angleDev)

      val area = 0.5 * abs(
        p[0].x * p[1].y - p[1].x * p[0].y +
          p[1].x * p[2].y - p[2].x * p[1].y +
          p[2].x * p[3].y - p[3].x * p[2].y +
          p[3].x * p[0].y - p[0].x * p[3].y,
      )
      val areaFrac = (area / (imgW.toDouble() * imgH.toDouble())).toFloat()
      return QuadMetrics(isConvex, aspect, minAng, maxAng, tiltDeg, areaFrac)
    }

    private fun sqrtSafe(v: Double): Double = kotlin.math.sqrt(max(0.0, v))
  }
}
