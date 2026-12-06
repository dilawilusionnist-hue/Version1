package com.example.magic

import androidx.camera.core.ImageProxy
import com.example.model.DetectedCardQuad
import com.example.model.PointF2D
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Rect
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc

/**
 * Real-time CameraX ImageAnalysis analyzer (~8-10 fps, ~480 px frames, background thread)
 * tuned for a BLANK WHITE-FACE playing card inside the centered 70%-width 5:7 guide zone:
 * - Multi-channel Canny edges (luminance + B, G, R) + 4-edge line fit & intersection
 * - Geometry validation: 4 corners, convex, ~90 deg angles, ~5:7 ratio, tilt < 10 deg, 90-105% size, centered
 * - White-on-white weak-edge warning ("Use a darker background")
 * - Card-edge sharpness check ("Too blurry")
 * - Uniform blank white face check: low interior texture & neutral cardstock ("Card not detected")
 */
object LiveCardAnalyzer {

  enum class LiveHint(val text: String, val isReady: Boolean) {
    NOT_ENOUGH_LIGHT("Not enough light", false),
    CARD_NOT_DETECTED("Card not detected", false),
    USE_DARKER_BACKGROUND("Use a darker background", false),
    GLARE_DETECTED("Reduce glare / reflection", false),
    CARD_NOT_FLAT("Keep card flat", false),
    CARD_STAINED("Large mark or stain on card", false),
    TOO_BLURRY("Too blurry", false),
    MOVE_CLOSER("Move closer", false),
    MOVE_BACK("Move back", false),
    CENTER_CARD("Center the card", false),
    HOLD_STRAIGHT("Hold it straight", false),
    READY("Ready", true),
  }

  data class LiveAnalysisResult(
    val hint: LiveHint,
    val normalizedQuad: DetectedCardQuad? = null,
    val softHint: LiveHint? = null,
    val debugInfo: CardDetectionDebugInfo = CardDetectionDebugInfo(),
  )

  fun analyzePreviewFrame(
    image: ImageProxy,
    mirror: Boolean,
    viewWidth: Float,
    viewHeight: Float,
    frameWidth: Float,
    frameHeight: Float,
    mode: DetectionMode = DetectionMode.CLASSIC,
  ): LiveHint =
    analyzePreviewFrameWithQuad(
      image = image,
      mirror = mirror,
      viewWidth = viewWidth,
      viewHeight = viewHeight,
      frameWidth = frameWidth,
      frameHeight = frameHeight,
      mode = mode,
    ).hint

  fun analyzePreviewFrameWithQuad(
    image: ImageProxy,
    mirror: Boolean,
    viewWidth: Float,
    viewHeight: Float,
    frameWidth: Float,
    frameHeight: Float,
    mode: DetectionMode = DetectionMode.CLASSIC,
  ): LiveAnalysisResult {
    if (!OpenCvInitializer.ensureLoaded()) {
      return LiveAnalysisResult(
        hint = LiveHint.CARD_NOT_DETECTED,
        debugInfo = CardDetectionDebugInfo(mode = mode, failingGate = "OPENCV_NOT_LOADED"),
      )
    }
    if (viewWidth <= 1f || viewHeight <= 1f || frameWidth <= 1f || frameHeight <= 1f) {
      return LiveAnalysisResult(
        hint = LiveHint.CARD_NOT_DETECTED,
        debugInfo = CardDetectionDebugInfo(mode = mode, failingGate = "VIEW_NOT_MEASURED"),
      )
    }

    val bgr = yuvImageProxyToUprightBgr(image, mirror)
      ?: return LiveAnalysisResult(
        hint = LiveHint.CARD_NOT_DETECTED,
        debugInfo = CardDetectionDebugInfo(mode = mode, failingGate = "YUV_DECODE_FAILED"),
      )
    try {
      return analyzeUprightBgrMatWithQuad(
        bgr = bgr,
        viewWidth = viewWidth,
        viewHeight = viewHeight,
        frameWidth = frameWidth,
        frameHeight = frameHeight,
        mode = mode,
      )
    } finally {
      bgr.release()
    }
  }

  internal fun analyzeUprightBgrMat(
    bgr: Mat,
    viewWidth: Float,
    viewHeight: Float,
    frameWidth: Float,
    frameHeight: Float,
    mode: DetectionMode = DetectionMode.CLASSIC,
  ): LiveHint =
    analyzeUprightBgrMatWithQuad(
      bgr = bgr,
      viewWidth = viewWidth,
      viewHeight = viewHeight,
      frameWidth = frameWidth,
      frameHeight = frameHeight,
      mode = mode,
    ).hint

  internal fun analyzeUprightBgrMatWithQuad(
    bgr: Mat,
    viewWidth: Float,
    viewHeight: Float,
    frameWidth: Float,
    frameHeight: Float,
    mode: DetectionMode = DetectionMode.CLASSIC,
  ): LiveAnalysisResult {
    val imgW = bgr.cols()
    val imgH = bgr.rows()
    if (imgW < 64 || imgH < 64) {
      return LiveAnalysisResult(
        hint = LiveHint.CARD_NOT_DETECTED,
        debugInfo = CardDetectionDebugInfo(mode = mode, failingGate = "FRAME_TOO_SMALL"),
      )
    }

    val fillScale = max(viewWidth / imgW.toFloat(), viewHeight / imgH.toFloat())
    val zoneW = (frameWidth / fillScale).coerceIn(36f, imgW * 0.96f)
    val zoneH = (frameHeight / fillScale).coerceIn(50f, imgH * 0.96f)
    val zoneCx = imgW * 0.5f
    val zoneCy = imgH * 0.5f
    val zoneLeft = zoneCx - zoneW * 0.5f
    val zoneTop = zoneCy - zoneH * 0.5f
    val zoneRight = zoneCx + zoneW * 0.5f
    val zoneBottom = zoneCy + zoneH * 0.5f
    val zoneArea = zoneW * zoneH
    val frameArea = (imgW * imgH).toFloat().coerceAtLeast(1f)

    val padX = zoneW * 0.28f
    val padY = zoneH * 0.25f
    val rx = (zoneLeft - padX).roundToInt().coerceIn(0, imgW - 2)
    val ry = (zoneTop - padY).roundToInt().coerceIn(0, imgH - 2)
    val rx2 = (zoneRight + padX).roundToInt().coerceIn(rx + 16, imgW)
    val ry2 = (zoneBottom + padY).roundToInt().coerceIn(ry + 16, imgH)

    val roi = bgr.submat(ry, ry2, rx, rx2)
    val roiW = roi.cols()
    val roiH = roi.rows()
    val gray = Mat()
    Imgproc.cvtColor(roi, gray, Imgproc.COLOR_BGR2GRAY)

    val sceneMeanLuma = Core.mean(gray).`val`[0]
    if (sceneMeanLuma < MagicPipelineConstants.CLASSIC_MIN_SCENE_LUMA) {
      gray.release()
      roi.release()
      return LiveAnalysisResult(
        hint = LiveHint.NOT_ENOUGH_LIGHT,
        debugInfo = CardDetectionDebugInfo(
          mode = mode,
          thresholdSummary = "SceneLuma=${sceneMeanLuma.roundToInt()}<${MagicPipelineConstants.CLASSIC_MIN_SCENE_LUMA.toInt()}",
          cornersFound = 0,
          blankScore = "dark (L=${sceneMeanLuma.roundToInt()})",
          failingGate = "NOT_ENOUGH_LIGHT",
        ),
      )
    }

    // Multi-channel Canny on luminance + per-channel B, G, R
    val blurred = Mat()
    Imgproc.GaussianBlur(gray, blurred, Size(3.0, 3.0), 0.0)
    val multiEdge = Mat()
    Imgproc.Canny(blurred, multiEdge, 24.0, 80.0)

    val channels = ArrayList<Mat>(3)
    Core.split(roi, channels)
    val chBlur = Mat()
    val chEdge = Mat()
    for (ch in channels) {
      Imgproc.GaussianBlur(ch, chBlur, Size(3.0, 3.0), 0.0)
      Imgproc.Canny(chBlur, chEdge, 24.0, 80.0)
      Core.bitwise_or(multiEdge, chEdge, multiEdge)
      ch.release()
    }
    chBlur.release()
    chEdge.release()

    val otsu = Mat()
    val edgesClosed = Mat()
    val closeK = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(3.0, 3.0))
    Imgproc.dilate(multiEdge, edgesClosed, closeK)
    val otsuThresh = Imgproc.threshold(blurred, otsu, 0.0, 255.0, Imgproc.THRESH_BINARY + Imgproc.THRESH_OTSU)
    Imgproc.morphologyEx(otsu, otsu, Imgproc.MORPH_CLOSE, closeK)
    closeK.release()
    blurred.release()

    val threshSummary = "Otsu=${otsuThresh.roundToInt()} Canny=24/80 White>=${MagicPipelineConstants.CLASSIC_MIN_CARD_WHITE_LUMA.toInt()}"

    var coarseQuad: DetectedCardQuad? = null
    var bestScore = -1e9

    fun considerCandidatePts(pts: Array<Point>, area: Double) {
      val intMat = MatOfPoint(*pts)
      val isConvex = Imgproc.isContourConvex(intMat)
      intMat.release()
      if (!isConvex) return
      val ordered =
        DetectedCardQuad.orderPortraitQuad(
          pts.map { PointF2D(it.x.toFloat(), it.y.toFloat()) },
        )
      if (!hasRough90DegCorners(ordered, MagicPipelineConstants.CLASSIC_MIN_CORNER_ANGLE_DEG, MagicPipelineConstants.CLASSIC_MAX_CORNER_ANGLE_DEG)) {
        return
      }
      val qCx = (ordered.topLeft.x + ordered.topRight.x + ordered.bottomRight.x + ordered.bottomLeft.x) * 0.25f + rx
      val qCy = (ordered.topLeft.y + ordered.topRight.y + ordered.bottomRight.y + ordered.bottomLeft.y) * 0.25f + ry
      val dist = hypot(qCx - zoneCx, qCy - zoneCy)
      val avgW = quadAvgWidth(ordered)
      val avgH = quadAvgHeight(ordered)
      val ratio = avgW / avgH.coerceAtLeast(1f)
      if (ratio in 0.48f..0.98f && dist < max(zoneW, zoneH) * 0.50f) {
        val score =
          10.0 -
            abs(ratio - MagicPipelineConstants.CARD_ASPECT_RATIO) * 3.5 -
            abs(area - zoneArea) / zoneArea -
            (dist / max(zoneW, zoneH)) * 2.5
        if (score > bestScore) {
          bestScore = score
          coarseQuad = ordered
        }
      }
    }

    for (binMat in listOf(otsu, edgesClosed)) {
      val contours = ArrayList<MatOfPoint>()
      val hierarchy = Mat()
      Imgproc.findContours(binMat, contours, hierarchy, Imgproc.RETR_LIST, Imgproc.CHAIN_APPROX_SIMPLE)
      hierarchy.release()

      for (cnt in contours) {
        val area = Imgproc.contourArea(cnt)
        if (area < zoneArea * 0.28 || area > zoneArea * 1.75) {
          cnt.release()
          continue
        }
        val rawArr = cnt.toArray()
        val cnt2f = MatOfPoint2f(*rawArr)
        val peri = Imgproc.arcLength(cnt2f, true)
        var foundDirectQuad = false
        for (epsFactor in doubleArrayOf(0.018, 0.032, 0.045)) {
          val approx = MatOfPoint2f()
          Imgproc.approxPolyDP(cnt2f, approx, epsFactor * peri, true)
          if (approx.total() == 4L) {
            considerCandidatePts(approx.toArray(), area)
            foundDirectQuad = true
          }
          approx.release()
        }
        cnt2f.release()

        // Convex hull fallback bridges across a thumb indenting the bottom or side edge
        if (!foundDirectQuad && rawArr.size >= 4) {
          val hullIndices = org.opencv.core.MatOfInt()
          Imgproc.convexHull(cnt, hullIndices)
          val idxArr = hullIndices.toArray()
          hullIndices.release()
          if (idxArr.size >= 4) {
            val hullPts = Array(idxArr.size) { i -> rawArr[idxArr[i]] }
            val hull2f = MatOfPoint2f(*hullPts)
            val hullPeri = Imgproc.arcLength(hull2f, true)
            val hullArea = Imgproc.contourArea(hull2f)
            if (hullArea in (zoneArea * 0.28)..(zoneArea * 1.75)) {
              for (epsFactor in doubleArrayOf(0.020, 0.035)) {
                val approx = MatOfPoint2f()
                Imgproc.approxPolyDP(hull2f, approx, epsFactor * hullPeri, true)
                if (approx.total() == 4L) {
                  considerCandidatePts(approx.toArray(), hullArea)
                }
                approx.release()
              }
            }
            hull2f.release()
          }
        }
        cnt.release()
      }
    }

    val guideLocal =
      DetectedCardQuad(
        topLeft = PointF2D(zoneLeft - rx, zoneTop - ry),
        topRight = PointF2D(zoneRight - rx, zoneTop - ry),
        bottomRight = PointF2D(zoneRight - rx, zoneBottom - ry),
        bottomLeft = PointF2D(zoneLeft - rx, zoneBottom - ry),
      )

    // Refine 4 corners via skin-aware 4-edge line fitting & 3-edge geometric recovery
    val edgeFit =
      fitFourEdgesLineIntersectionPreview(
        roiBgr = roi,
        roiGray = gray,
        multiEdge = multiEdge,
        seedLocal = coarseQuad ?: guideLocal,
      )
    val refinedLocal = edgeFit.quad ?: coarseQuad

    val roiData = ByteArray(roiW * roiH)
    gray.get(0, 0, roiData)
    val edgeSharpness =
      refinedLocal?.let { measurePreviewEdgeSharpness(roiData, roiW, roiH, it) }
        ?: measurePreviewEdgeSharpness(roiData, roiW, roiH, guideLocal)

    roi.release()
    gray.release()
    multiEdge.release()
    edgesClosed.release()
    otsu.release()

    if (refinedLocal == null) {
      val brightCenterWhite = isZoneCenterBrightWhite(bgr, zoneCx.roundToInt(), zoneCy.roundToInt())
      val hint =
        if (brightCenterWhite && edgeFit.edgeSupport < MagicPipelineConstants.CLASSIC_MIN_PREVIEW_EDGE_CONTRAST_SUPPORT) {
          LiveHint.USE_DARKER_BACKGROUND
        } else {
          LiveHint.CARD_NOT_DETECTED
        }
      return LiveAnalysisResult(
        hint = hint,
        debugInfo = CardDetectionDebugInfo(
          mode = mode,
          thresholdSummary = threshSummary,
          cornersFound = 0,
          edgeSupport = edgeFit.edgeSupport,
          edgeSharpness = edgeSharpness,
          curvatureFrac = edgeFit.maxEdgeCurvatureFrac,
          blankScore = "no quad",
          failingGate = if (hint == LiveHint.USE_DARKER_BACKGROUND) "WEAK_EDGES_WHITE_BG" else "NO_4_CORNERS",
        ),
      )
    }

    val quad =
      DetectedCardQuad(
        topLeft = PointF2D(refinedLocal.topLeft.x + rx, refinedLocal.topLeft.y + ry),
        topRight = PointF2D(refinedLocal.topRight.x + rx, refinedLocal.topRight.y + ry),
        bottomRight = PointF2D(refinedLocal.bottomRight.x + rx, refinedLocal.bottomRight.y + ry),
        bottomLeft = PointF2D(refinedLocal.bottomLeft.x + rx, refinedLocal.bottomLeft.y + ry),
      )

    val qAvgW = quadAvgWidth(quad)
    val qAvgH = quadAvgHeight(quad)
    val quadArea = qAvgW * qAvgH
    val areaPctGuide = (quadArea / zoneArea.coerceAtLeast(1f)) * 100f
    val areaPctFrame = (quadArea / frameArea) * 100f
    val sizeRatio = sqrt((quadArea / zoneArea).coerceAtLeast(0.01f))
    val qCx = (quad.topLeft.x + quad.topRight.x + quad.bottomRight.x + quad.bottomLeft.x) * 0.25f
    val qCy = (quad.topLeft.y + quad.topRight.y + quad.bottomRight.y + quad.bottomLeft.y) * 0.25f
    val ratio = qAvgW / qAvgH.coerceAtLeast(1f)

    val topTiltDeg =
      Math.toDegrees(atan2((quad.topRight.y - quad.topLeft.y).toDouble(), (quad.topRight.x - quad.topLeft.x).toDouble())).toFloat()
    val botTiltDeg =
      Math.toDegrees(atan2((quad.bottomRight.y - quad.bottomLeft.y).toDouble(), (quad.bottomRight.x - quad.bottomLeft.x).toDouble())).toFloat()
    val leftTiltDeg =
      Math.toDegrees(atan2((quad.bottomLeft.x - quad.topLeft.x).toDouble(), (quad.bottomLeft.y - quad.topLeft.y).toDouble())).toFloat()
    val rightTiltDeg =
      Math.toDegrees(atan2((quad.bottomRight.x - quad.topRight.x).toDouble(), (quad.bottomRight.y - quad.topRight.y).toDouble())).toFloat()
    val maxTilt = maxOf(abs(topTiltDeg), abs(botTiltDeg), abs(leftTiltDeg), abs(rightTiltDeg))
    val skew = max(abs(topTiltDeg - botTiltDeg), abs(leftTiltDeg - rightTiltDeg))

    fun baseDebug(blankScore: String, failingGate: String, softAdvisory: String? = null) =
      CardDetectionDebugInfo(
        mode = mode,
        thresholdSummary = threshSummary,
        cornersFound = 4,
        aspectRatio = ratio,
        tiltDeg = maxTilt,
        skewDeg = skew,
        areaPercentOfGuide = areaPctGuide,
        areaPercentOfFrame = areaPctFrame,
        edgeSupport = edgeFit.edgeSupport,
        edgeSharpness = edgeSharpness,
        curvatureFrac = edgeFit.maxEdgeCurvatureFrac,
        blankScore = blankScore,
        failingGate = failingGate,
        softAdvisory = softAdvisory,
      )

    if (edgeFit.edgeSupport < MagicPipelineConstants.CLASSIC_MIN_PREVIEW_EDGE_CONTRAST_SUPPORT) {
      return LiveAnalysisResult(
        hint = LiveHint.USE_DARKER_BACKGROUND,
        debugInfo = baseDebug("pending", "WEAK_EDGES (${"%.2f".format(edgeFit.edgeSupport)})"),
      )
    }

    if (sizeRatio < MagicPipelineConstants.CLASSIC_MIN_CARD_SIZE_RATIO) {
      return LiveAnalysisResult(
        hint = LiveHint.MOVE_CLOSER,
        debugInfo = baseDebug("pending", "SIZE_TOO_SMALL (${"%.2f".format(sizeRatio)})"),
      )
    }
    if (sizeRatio > MagicPipelineConstants.CLASSIC_MAX_CARD_SIZE_RATIO) {
      return LiveAnalysisResult(
        hint = LiveHint.MOVE_BACK,
        debugInfo = baseDebug("pending", "SIZE_TOO_LARGE (${"%.2f".format(sizeRatio)})"),
      )
    }

    if (
      abs(qCx - zoneCx) > zoneW * MagicPipelineConstants.CLASSIC_MAX_CENTER_OFFSET_X_FRAC ||
        abs(qCy - zoneCy) > zoneH * MagicPipelineConstants.CLASSIC_MAX_CENTER_OFFSET_Y_FRAC
    ) {
      return LiveAnalysisResult(
        hint = LiveHint.CENTER_CARD,
        debugInfo = baseDebug("pending", "OFF_CENTER"),
      )
    }

    val classicCornersOk =
      hasRough90DegCorners(
        quad = quad,
        minAngleDeg = MagicPipelineConstants.CLASSIC_MIN_CORNER_ANGLE_DEG,
        maxAngleDeg = MagicPipelineConstants.CLASSIC_MAX_CORNER_ANGLE_DEG,
      )
    if (
      !classicCornersOk ||
        maxTilt > MagicPipelineConstants.CLASSIC_MAX_TILT_DEGREES ||
        skew > MagicPipelineConstants.CLASSIC_MAX_SKEW_DEGREES ||
        ratio !in MagicPipelineConstants.CLASSIC_MIN_ASPECT_RATIO..MagicPipelineConstants.CLASSIC_MAX_ASPECT_RATIO
    ) {
      return LiveAnalysisResult(
        hint = LiveHint.HOLD_STRAIGHT,
        debugInfo = baseDebug("pending", "TILT_SKEW_OR_RATIO"),
      )
    }

    if (edgeSharpness != null && edgeSharpness < MagicPipelineConstants.CLASSIC_MIN_EDGE_SHARPNESS) {
      return LiveAnalysisResult(
        hint = LiveHint.TOO_BLURRY,
        debugInfo = baseDebug("pending", "TOO_BLURRY (${"%.2f".format(edgeSharpness)})"),
      )
    }

    // Warp candidate quad to compact 140x196 patch to check lighting & blank white face
    val fw = MagicPipelineConstants.PREVIEW_FLAT_W
    val fh = MagicPipelineConstants.PREVIEW_FLAT_H
    val srcPts =
      MatOfPoint2f(
        Point(quad.topLeft.x.toDouble(), quad.topLeft.y.toDouble()),
        Point(quad.topRight.x.toDouble(), quad.topRight.y.toDouble()),
        Point(quad.bottomRight.x.toDouble(), quad.bottomRight.y.toDouble()),
        Point(quad.bottomLeft.x.toDouble(), quad.bottomLeft.y.toDouble()),
      )
    val dstPts =
      MatOfPoint2f(
        Point(0.0, 0.0),
        Point(fw.toDouble(), 0.0),
        Point(fw.toDouble(), fh.toDouble()),
        Point(0.0, fh.toDouble()),
      )
    val hMat = Imgproc.getPerspectiveTransform(srcPts, dstPts)
    val flat = Mat()
    Imgproc.warpPerspective(
      bgr,
      flat,
      hMat,
      Size(fw.toDouble(), fh.toDouble()),
      Imgproc.INTER_LINEAR,
      Core.BORDER_REPLICATE,
    )
    srcPts.release()
    dstPts.release()
    hMat.release()

    try {
      val flatBytes = ByteArray(fw * fh * 3)
      flat.get(0, 0, flatBytes)
      val uniformity =
        evaluateBlankWhiteFaceBgr(
          flatBgr = flatBytes,
          fw = fw,
          fh = fh,
          minWhiteLuma = MagicPipelineConstants.CLASSIC_MIN_CARD_WHITE_LUMA,
          mode = mode,
        )

      val scoreSummary =
        "L=${uniformity.meanWhiteLuma.roundToInt()} σ=${"%.1f".format(uniformity.lumaStd)} ink=${"%.1f".format(uniformity.inkRatio * 100)}% c=${uniformity.medianChromaSpread.roundToInt()}"

      if (uniformity.meanWhiteLuma < MagicPipelineConstants.CLASSIC_MIN_SCENE_LUMA) {
        return LiveAnalysisResult(
          hint = LiveHint.NOT_ENOUGH_LIGHT,
          debugInfo = baseDebug("FAIL ($scoreSummary)", "LOW_CARD_LUMA"),
        )
      }
      if (!uniformity.isBlankWhiteCard) {
        val hint =
          when (uniformity.failingStage) {
            "low_light" -> LiveHint.NOT_ENOUGH_LIGHT
            else -> LiveHint.CARD_NOT_DETECTED
          }
        return LiveAnalysisResult(
          hint = hint,
          debugInfo = baseDebug("FAIL ($scoreSummary)", uniformity.failingStage?.uppercase() ?: "BLANK_CHECK_FAILED"),
        )
      }

      // Classic passed! In Enhanced mode, run new hardening checks ONLY as non-blocking soft hints.
      val softHint: LiveHint? =
        if (mode == DetectionMode.ENHANCED) {
          when {
            edgeFit.maxEdgeCurvatureFrac > MagicPipelineConstants.MAX_BORDER_CURVE_DEV_FRAC -> LiveHint.CARD_NOT_FLAT
            uniformity.glareRatio >= MagicPipelineConstants.GLARE_SATURATED_MAX_FRAC -> LiveHint.GLARE_DETECTED
            uniformity.softWarningStage == "large_stain" -> LiveHint.CARD_STAINED
            sizeRatio < MagicPipelineConstants.MIN_CARD_SIZE_RATIO -> LiveHint.MOVE_CLOSER
            sizeRatio > MagicPipelineConstants.MAX_CARD_SIZE_RATIO -> LiveHint.MOVE_BACK
            maxTilt > MagicPipelineConstants.MAX_TILT_DEGREES || skew > MagicPipelineConstants.MAX_SKEW_DEGREES -> LiveHint.HOLD_STRAIGHT
            edgeSharpness != null && edgeSharpness < MagicPipelineConstants.MIN_EDGE_SHARPNESS -> LiveHint.TOO_BLURRY
            else -> null
          }
        } else {
          null
        }

      val invW = 1f / imgW.toFloat()
      val invH = 1f / imgH.toFloat()
      val normalized =
        DetectedCardQuad(
          topLeft = PointF2D((quad.topLeft.x * invW).coerceIn(0f, 1f), (quad.topLeft.y * invH).coerceIn(0f, 1f)),
          topRight = PointF2D((quad.topRight.x * invW).coerceIn(0f, 1f), (quad.topRight.y * invH).coerceIn(0f, 1f)),
          bottomRight = PointF2D((quad.bottomRight.x * invW).coerceIn(0f, 1f), (quad.bottomRight.y * invH).coerceIn(0f, 1f)),
          bottomLeft = PointF2D((quad.bottomLeft.x * invW).coerceIn(0f, 1f), (quad.bottomLeft.y * invH).coerceIn(0f, 1f)),
        )
      return LiveAnalysisResult(
        hint = LiveHint.READY,
        normalizedQuad = normalized,
        softHint = softHint,
        debugInfo = baseDebug("PASS ($scoreSummary)", "NONE", softHint?.text),
      )
    } finally {
      flat.release()
    }
  }

  internal data class BlankCardUniformityResult(
    val isBlankWhiteCard: Boolean,
    val meanWhiteLuma: Double,
    val lumaStd: Double,
    val inkRatio: Double,
    val medianChromaSpread: Double,
    val glareRatio: Double = 0.0,
    val smallSpeckCount: Int = 0,
    val largeDefectRatio: Double = 0.0,
    val failureReason: String? = null,
    val failureTip: String? = null,
    val failingStage: String? = null,
    val softWarningStage: String? = null,
  )

  /**
   * Pure-Kotlin evaluator verifying a warped flat card image is a BLANK WHITE-FACE card.
   * Restores forgiving Classic handling:
   * - Tolerates natural thumb-on-bottom-edge holds & soft cast thumb/vignette shadows via coarse
   *   4x5 local paper references instead of penalizing smooth illumination falloff as ink.
   * - Tolerates warm/pinkish indoor light while still rejecting deeply saturated non-white backs,
   *   dark surfaces, and printed card faces (pips/indices/patterns).
   * - Computes glare/stain diagnostics without blocking Ready or capture in Classic or Enhanced.
   */
  internal fun evaluateBlankWhiteFaceBgr(
    flatBgr: ByteArray,
    fw: Int,
    fh: Int,
    minWhiteLuma: Double = MagicPipelineConstants.CLASSIC_MIN_CARD_WHITE_LUMA,
    mode: DetectionMode = DetectionMode.CLASSIC,
  ): BlankCardUniformityResult {
    val x0 = (fw * 0.10f).roundToInt().coerceIn(2, fw - 4)
    val x1 = (fw * 0.90f).roundToInt().coerceIn(x0 + 2, fw - 2)
    val y0 = (fh * 0.08f).roundToInt().coerceIn(2, fh - 4)
    val y1 = (fh * 0.80f).roundToInt().coerceIn(y0 + 2, fh - 2)

    val boxW = x1 - x0
    val boxH = y1 - y0
    val count = boxW * boxH
    if (count < 24) {
      return BlankCardUniformityResult(
        isBlankWhiteCard = false,
        meanWhiteLuma = 0.0,
        lumaStd = 99.0,
        inkRatio = 1.0,
        medianChromaSpread = 99.0,
        failureReason = "Blank white card not detected",
        failureTip = "Center the blank card inside the frame and retake",
        failingStage = "card_roi_too_small",
      )
    }

    val lumas = DoubleArray(count)
    val spreads = DoubleArray(count)
    val maxChans = DoubleArray(count)
    val warmDiffs = DoubleArray(count)
    var idx = 0
    for (y in y0 until y1) {
      val row = y * fw
      for (x in x0 until x1) {
        val p = (row + x) * 3
        val b = flatBgr[p].toInt() and 0xFF
        val g = flatBgr[p + 1].toInt() and 0xFF
        val r = flatBgr[p + 2].toInt() and 0xFF
        val luma = 0.299 * r + 0.587 * g + 0.114 * b
        val maxC = max(r, max(g, b))
        val minC = min(r, min(g, b))
        lumas[idx] = luma
        spreads[idx] = (maxC - minC).toDouble()
        maxChans[idx] = maxC.toDouble()
        warmDiffs[idx] = (r - b).toDouble()
        idx++
      }
    }

    val sortedLumas = lumas.copyOf().apply { sort() }
    val sortedSpreads = spreads.copyOf().apply { sort() }
    val sortedMax = maxChans.copyOf().apply { sort() }
    val upperPaperLuma = sortedLumas[((count - 1) * 0.70).roundToInt().coerceIn(0, count - 1)]
    val medianLuma = sortedLumas[count / 2]
    val medianSpread = sortedSpreads[count / 2]
    val medianMaxChan = sortedMax[count / 2].coerceAtLeast(1.0)
    val medianChromaRatio = medianSpread / medianMaxChan

    // Mask out bottom-grip skin encroachments (if distinctly warmer & darker than upper paper)
    val bottomGripY = (boxH * 0.68).roundToInt()
    val excludedGrip = BooleanArray(count)
    for (by in bottomGripY until boxH) {
      for (bx in 0 until boxW) {
        val i = by * boxW + bx
        if (lumas[i] < upperPaperLuma - 22.0 && warmDiffs[i] > medianSpread + 10.0) {
          excludedGrip[i] = true
        }
      }
    }

    // Coarse 4x5 grid paper reference: distinguishes smooth thumb/tilt gradients from printed ink
    val gridCols = 4
    val gridRows = 5
    val cellPaperLuma = Array(gridRows) { DoubleArray(gridCols) }
    val cellPaperSpread = Array(gridRows) { DoubleArray(gridCols) }
    val cellBuf = ArrayList<Double>(count / 15 + 4)
    val cellSpreadBuf = ArrayList<Double>(count / 15 + 4)
    for (gr in 0 until gridRows) {
      val cy0 = (gr * boxH) / gridRows
      val cy1 = ((gr + 1) * boxH) / gridRows
      for (gc in 0 until gridCols) {
        val cx0 = (gc * boxW) / gridCols
        val cx1 = ((gc + 1) * boxW) / gridCols
        cellBuf.clear()
        cellSpreadBuf.clear()
        for (by in cy0 until cy1) {
          val rowOff = by * boxW
          for (bx in cx0 until cx1) {
            val i = rowOff + bx
            if (!excludedGrip[i]) {
              cellBuf.add(lumas[i])
              cellSpreadBuf.add(spreads[i])
            }
          }
        }
        if (cellBuf.isNotEmpty()) {
          cellBuf.sort()
          cellSpreadBuf.sort()
          val p80 = ((cellBuf.size - 1) * 0.80).roundToInt().coerceIn(0, cellBuf.size - 1)
          cellPaperLuma[gr][gc] = max(cellBuf[p80], upperPaperLuma * 0.62)
          cellPaperSpread[gr][gc] = cellSpreadBuf[cellSpreadBuf.size / 2]
        } else {
          cellPaperLuma[gr][gc] = upperPaperLuma
          cellPaperSpread[gr][gc] = medianSpread
        }
      }
    }

    fun bilinearCellPaper(bx: Int, by: Int): Pair<Double, Double> {
      val fy = ((by + 0.5) / boxH * gridRows - 0.5).coerceIn(0.0, (gridRows - 1).toDouble())
      val fx = ((bx + 0.5) / boxW * gridCols - 0.5).coerceIn(0.0, (gridCols - 1).toDouble())
      val r0 = fy.toInt().coerceIn(0, gridRows - 1)
      val c0 = fx.toInt().coerceIn(0, gridCols - 1)
      val r1 = (r0 + 1).coerceAtMost(gridRows - 1)
      val c1 = (c0 + 1).coerceAtMost(gridCols - 1)
      val ty = fy - r0
      val tx = fx - c0
      val l0 = cellPaperLuma[r0][c0] * (1.0 - tx) + cellPaperLuma[r0][c1] * tx
      val l1 = cellPaperLuma[r1][c0] * (1.0 - tx) + cellPaperLuma[r1][c1] * tx
      val s0 = cellPaperSpread[r0][c0] * (1.0 - tx) + cellPaperSpread[r0][c1] * tx
      val s1 = cellPaperSpread[r1][c0] * (1.0 - tx) + cellPaperSpread[r1][c1] * tx
      return (l0 * (1.0 - ty) + l1 * ty) to (s0 * (1.0 - ty) + s1 * ty)
    }

    var detrendedVarSum = 0.0
    var activeCount = 0
    var localInkCount = 0
    var globalInkCount = 0
    var glareCount = 0
    val isDefect = BooleanArray(count)

    for (by in 0 until boxH) {
      val rowOff = by * boxW
      for (bx in 0 until boxW) {
        val i = rowOff + bx
        if (excludedGrip[i]) continue
        activeCount++
        val (localRef, localSpread) = bilinearCellPaper(bx, by)
        val dev = lumas[i] - localRef
        detrendedVarSum += dev * dev

        val isSharpDarkInk = lumas[i] < localRef - 32.0 || lumas[i] < upperPaperLuma * 0.50
        val isSharpColoredInk = spreads[i] > localSpread + 32.0 && spreads[i] > 42.0
        if (isSharpDarkInk || isSharpColoredInk) {
          localInkCount++
        }

        val isGlobalDark = lumas[i] < medianLuma - 34.0
        val isGlobalColor = spreads[i] > medianSpread + 28.0 && spreads[i] > 38.0
        if (isGlobalDark || isGlobalColor) {
          globalInkCount++
          isDefect[i] = true
        }

        if (lumas[i] >= 250.0 && medianLuma <= 240.0 && (lumas[i] - medianLuma) >= 12.0 && spreads[i] <= 8.0) {
          glareCount++
        }
      }
    }

    val effCount = activeCount.coerceAtLeast(1)
    val lumaStd = sqrt(detrendedVarSum / effCount.toDouble())
    val inkRatio = localInkCount.toDouble() / effCount.toDouble()
    val globalInkRatio = globalInkCount.toDouble() / effCount.toDouble()
    val glareRatio = glareCount.toDouble() / effCount.toDouble()

    var smallSpeckCount = 0
    var maxClusterPx = 0
    var largeClusterPx = 0
    val maxSpeckDim = (fw * MagicPipelineConstants.CREASE_SPECK_MAX_WIDTH_FRAC).roundToInt().coerceAtLeast(3)
    val visited = BooleanArray(count)
    val q = IntArray(count)
    for (i in 0 until count) {
      if (!isDefect[i] || visited[i]) continue
      var qh = 0
      var qt = 0
      q[qt++] = i
      visited[i] = true
      var cMinX = i % boxW
      var cMaxX = cMinX
      var cMinY = i / boxW
      var cMaxY = cMinY
      while (qh < qt) {
        val cur = q[qh++]
        val cx = cur % boxW
        val cy = cur / boxW
        if (cx < cMinX) cMinX = cx
        if (cx > cMaxX) cMaxX = cx
        if (cy < cMinY) cMinY = cy
        if (cy > cMaxY) cMaxY = cy
        if (cx > 0 && isDefect[cur - 1] && !visited[cur - 1]) { visited[cur - 1] = true; q[qt++] = cur - 1 }
        if (cx + 1 < boxW && isDefect[cur + 1] && !visited[cur + 1]) { visited[cur + 1] = true; q[qt++] = cur + 1 }
        if (cy > 0 && isDefect[cur - boxW] && !visited[cur - boxW]) { visited[cur - boxW] = true; q[qt++] = cur - boxW }
        if (cy + 1 < boxH && isDefect[cur + boxW] && !visited[cur + boxW]) { visited[cur + boxW] = true; q[qt++] = cur + boxW }
      }
      val cw = cMaxX - cMinX + 1
      val ch = cMaxY - cMinY + 1
      if (qt > maxClusterPx) maxClusterPx = qt
      if (cw <= maxSpeckDim && ch <= maxSpeckDim) {
        smallSpeckCount++
      } else if (qt.toDouble() / effCount.toDouble() >= 0.018 && cw > maxSpeckDim * 2 && ch > maxSpeckDim * 2) {
        largeClusterPx += qt
      }
    }
    val largeDefectRatio = max(largeClusterPx, maxClusterPx).toDouble() / effCount.toDouble()

    // Soft diagnostics only (Enhanced mode displays soft advisory without ever blocking capture/Green)
    val softWarningStage =
      when {
        glareRatio >= MagicPipelineConstants.GLARE_SATURATED_MAX_FRAC -> "glare_hotspot"
        largeDefectRatio >= MagicPipelineConstants.LARGE_STAIN_MAX_FRAC && globalInkRatio > MagicPipelineConstants.BLANK_CARD_MAX_INK_RATIO -> "large_stain"
        else -> null
      }

    // Core Classic blocking criteria (shared baseline in BOTH Classic & Enhanced)
    val effectivePaperLuma = max(medianLuma, upperPaperLuma * 0.92)
    var failingStage: String? = null
    var failureReason: String? = null
    var failureTip: String? = null
    when {
      effectivePaperLuma < MagicPipelineConstants.CLASSIC_MIN_SCENE_LUMA -> {
        failingStage = "low_light"
        failureReason = "Photo too dark"
        failureTip = "Move to brighter lighting and retake"
      }
      effectivePaperLuma < minWhiteLuma ||
        medianSpread > MagicPipelineConstants.CLASSIC_BLANK_MAX_CHROMA_SPREAD ||
        medianChromaRatio > MagicPipelineConstants.CLASSIC_BLANK_MAX_CHROMA_RATIO -> {
        failingStage = "non_white_card"
        failureReason = "Blank white card not detected"
        failureTip = "Hold a blank white card inside the frame and retake"
      }
      inkRatio > MagicPipelineConstants.CLASSIC_BLANK_MAX_LOCAL_INK_RATIO ||
        lumaStd > MagicPipelineConstants.CLASSIC_BLANK_MAX_DETRENDED_LUMA_STD -> {
        failingStage = "printed_or_textured_face"
        failureReason = "Printed or marked card detected"
        failureTip = "Use a blank white-face card with no markings and retake"
      }
    }

    return BlankCardUniformityResult(
      isBlankWhiteCard = failingStage == null,
      meanWhiteLuma = medianLuma,
      lumaStd = lumaStd,
      inkRatio = inkRatio,
      medianChromaSpread = medianSpread,
      glareRatio = glareRatio,
      smallSpeckCount = smallSpeckCount,
      largeDefectRatio = largeDefectRatio,
      failureReason = failureReason,
      failureTip = failureTip,
      failingStage = failingStage,
      softWarningStage = softWarningStage,
    )
  }

  private data class PreviewEdgeFitResult(
    val quad: DetectedCardQuad?,
    val edgeSupport: Float,
    val maxEdgeCurvatureFrac: Float = 0f,
  )

  private fun fitFourEdgesLineIntersectionPreview(
    roiBgr: Mat,
    roiGray: Mat,
    multiEdge: Mat,
    seedLocal: DetectedCardQuad,
  ): PreviewEdgeFitResult {
    val w = roiGray.cols()
    val h = roiGray.rows()
    val grayData = ByteArray(w * h)
    val bgrData = ByteArray(w * h * 3)
    val edgeData = ByteArray(w * h)
    roiGray.get(0, 0, grayData)
    roiBgr.get(0, 0, bgrData)
    multiEdge.get(0, 0, edgeData)

    fun gAt(x: Float, y: Float): Int {
      val xi = x.roundToInt().coerceIn(0, w - 1)
      val yi = y.roundToInt().coerceIn(0, h - 1)
      return grayData[yi * w + xi].toInt() and 0xFF
    }

    fun bgrDiff(x1: Float, y1: Float, x2: Float, y2: Float): Float {
      val p1 = (y1.roundToInt().coerceIn(0, h - 1) * w + x1.roundToInt().coerceIn(0, w - 1)) * 3
      val p2 = (y2.roundToInt().coerceIn(0, h - 1) * w + x2.roundToInt().coerceIn(0, w - 1)) * 3
      val db = abs((bgrData[p1].toInt() and 0xFF) - (bgrData[p2].toInt() and 0xFF))
      val dg = abs((bgrData[p1 + 1].toInt() and 0xFF) - (bgrData[p2 + 1].toInt() and 0xFF))
      val dr = abs((bgrData[p1 + 2].toInt() and 0xFF) - (bgrData[p2 + 2].toInt() and 0xFF))
      return (db + dg + dr) / 3f
    }

    fun isSkinChromaAt(x: Float, y: Float): Boolean {
      val xi = x.roundToInt().coerceIn(0, w - 1)
      val yi = y.roundToInt().coerceIn(0, h - 1)
      val p = (yi * w + xi) * 3
      val b = bgrData[p].toInt() and 0xFF
      val g = bgrData[p + 1].toInt() and 0xFF
      val r = bgrData[p + 2].toInt() and 0xFF
      val luma = 0.299f * r + 0.587f * g + 0.114f * b
      val cb = 128f - 0.168736f * r - 0.331264f * g + 0.5f * b
      val cr = 128f + 0.5f * r - 0.418688f * g - 0.081312f * b
      return luma < 210f && r >= b + 20 && cb in 74f..131f && cr in 134f..182f
    }

    fun hasCannyNear(x: Float, y: Float): Boolean {
      val xi = x.roundToInt().coerceIn(0, w - 1)
      val yi = y.roundToInt().coerceIn(0, h - 1)
      for (dy in -1..1) {
        val row = (yi + dy).coerceIn(0, h - 1) * w
        for (dx in -1..1) {
          if (edgeData[row + (xi + dx).coerceIn(0, w - 1)] != 0.toByte()) return true
        }
      }
      return false
    }

    val corners = listOf(seedLocal.topLeft, seedLocal.topRight, seedLocal.bottomRight, seedLocal.bottomLeft)
    val qCx = corners.map { it.x }.average().toFloat()
    val qCy = corners.map { it.y }.average().toFloat()
    val lines = arrayOfNulls<BlankCardProcessor.FittedLine2D>(4)
    val confs = FloatArray(4)
    val skinSkipped = IntArray(4)
    val allEdgeSamples = Array<List<BlankCardProcessor.EdgeSamplePoint>>(4) { emptyList() }
    var cardShortSide = 120f
    val stations = 18

    for (edgeIdx in 0 until 4) {
      val a = corners[edgeIdx]
      val b = corners[(edgeIdx + 1) % 4]
      val edx = b.x - a.x
      val edy = b.y - a.y
      val len = hypot(edx, edy)
      if (len < 20f) return PreviewEdgeFitResult(null, 0f)
      cardShortSide = if (edgeIdx == 0) len else min(cardShortSide, len)
      var nx = edy / len
      var ny = -edx / len
      val midX = (a.x + b.x) * 0.5f
      val midY = (a.y + b.y) * 0.5f
      if ((midX - qCx) * nx + (midY - qCy) * ny < 0f) {
        nx = -nx
        ny = -ny
      }

      val samples = ArrayList<BlankCardProcessor.EdgeSamplePoint>(stations)
      for (k in 0 until stations) {
        val t = 0.12f + (0.76f * k / (stations - 1))
        val bx = a.x + edx * t
        val by = a.y + edy * t
        if (isSkinChromaAt(bx, by) || (isSkinChromaAt(bx - nx * 4f, by - ny * 4f) && isSkinChromaAt(bx + nx * 4f, by + ny * 4f))) {
          skinSkipped[edgeIdx]++
          continue
        }
        var bestS = 0f
        var bestScore = 0f
        for (s in -14..14) {
          val gx = bx + nx * s
          val gy = by + ny * s
          if (isSkinChromaAt(gx, gy)) continue
          val gIn = gAt(gx - nx * 2f, gy - ny * 2f)
          val gCenter = gAt(gx, gy)
          val gOut = gAt(gx + nx * 2f, gy + ny * 2f)
          val gFarOut = gAt(gx + nx * 4f, gy + ny * 4f)
          val colorStep = bgrDiff(gx - nx * 2f, gy - ny * 2f, gx + nx * 2f, gy + ny * 2f)
          val lumaStep = abs(gIn - gOut).toFloat()
          val valley = max(0, min(gIn, gFarOut) - gCenter).toFloat()
          val cannyBonus = if (hasCannyNear(gx, gy)) 7f else 0f
          val score = (max(lumaStep, colorStep * 1.3f) + valley + cannyBonus) * (if (gIn >= 72) 1f else 0.55f)
          if (score > bestScore) {
            bestScore = score
            bestS = s.toFloat()
          }
        }
        if (bestScore >= 9.5f) {
          samples.add(BlankCardProcessor.EdgeSamplePoint(bx + nx * bestS, by + ny * bestS, (bestScore / 18f).coerceIn(0.5f, 3f)))
        }
      }
      allEdgeSamples[edgeIdx] = samples
      val fitted = BlankCardProcessor.fitLineRansac2D(samples, seed = 0x51L + edgeIdx, inlierThresholdPx = 2.1f, iterations = 28, totalStations = stations)
      lines[edgeIdx] = fitted
      confs[edgeIdx] = fitted?.confidence ?: (samples.size / stations.toFloat() * 0.4f)
    }

    // 3-edge recovery when 1 edge (e.g., bottom thumb edge) is occluded
    val validCount = lines.count { it != null && it.inlierCount >= 5 }
    if (validCount == 3) {
      val weakIdx = lines.indexOfFirst { it == null || it.inlierCount < 5 }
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
          val seedEdgeMidX = (corners[weakIdx].x + corners[(weakIdx + 1) % 4].x) * 0.5f
          val seedEdgeMidY = (corners[weakIdx].y + corners[(weakIdx + 1) % 4].y) * 0.5f
          val oppMidX = (p1.x + p2.x) * 0.5f
          val oppMidY = (p1.y + p2.y) * 0.5f
          val sign = if ((seedEdgeMidX - oppMidX) * opp.nx + (seedEdgeMidY - oppMidY) * opp.ny >= 0f) 1f else -1f
          val dNew = -(opp.nx * (oppMidX + sign * opp.nx * targetSpan) + opp.ny * (oppMidY + sign * opp.ny * targetSpan))
          lines[weakIdx] = BlankCardProcessor.FittedLine2D(opp.nx, opp.ny, dNew, inlierCount = 6, totalSamples = stations)
          if (skinSkipped[weakIdx] >= 3) {
            confs[weakIdx] = ((confs[oppIdx] + confs[(weakIdx + 1) % 4] + confs[(weakIdx + 3) % 4]) / 3f) * 0.85f
          }
        }
      }
    }

    val avgSupport = (confs[0] + confs[1] + confs[2] + confs[3]) * 0.25f
    var maxCurvatureFrac = 0f
    for (edgeIdx in 0 until 4) {
      val line = lines[edgeIdx] ?: continue
      val pts = allEdgeSamples[edgeIdx]
      if (pts.size >= 10 && cardShortSide > 20f) {
        val devs = pts.map { abs(line.nx * it.x + line.ny * it.y + line.d) }.sorted()
        val p90Dev = devs[(devs.size * 0.90f).toInt().coerceIn(0, devs.lastIndex)]
        val devFrac = p90Dev / cardShortSide
        if (devFrac > maxCurvatureFrac) maxCurvatureFrac = devFrac
      }
    }

    val l0 = lines[0]; val l1 = lines[1]; val l2 = lines[2]; val l3 = lines[3]
    if (l0 == null || l1 == null || l2 == null || l3 == null) {
      return PreviewEdgeFitResult(null, avgSupport, maxCurvatureFrac)
    }
    val tl = BlankCardProcessor.intersectLines2D(l3, l0) ?: return PreviewEdgeFitResult(null, avgSupport, maxCurvatureFrac)
    val tr = BlankCardProcessor.intersectLines2D(l0, l1) ?: return PreviewEdgeFitResult(null, avgSupport, maxCurvatureFrac)
    val br = BlankCardProcessor.intersectLines2D(l1, l2) ?: return PreviewEdgeFitResult(null, avgSupport, maxCurvatureFrac)
    val bl = BlankCardProcessor.intersectLines2D(l2, l3) ?: return PreviewEdgeFitResult(null, avgSupport, maxCurvatureFrac)
    val ordered = DetectedCardQuad.orderPortraitQuad(listOf(tl, tr, br, bl))
    return PreviewEdgeFitResult(ordered, avgSupport, maxCurvatureFrac)
  }

  private fun measurePreviewEdgeSharpness(
    grayData: ByteArray,
    w: Int,
    h: Int,
    quad: DetectedCardQuad,
  ): Double? {
    fun gAt(x: Float, y: Float): Int =
      grayData[y.roundToInt().coerceIn(0, h - 1) * w + x.roundToInt().coerceIn(0, w - 1)].toInt() and 0xFF

    val pts = listOf(quad.topLeft, quad.topRight, quad.bottomRight, quad.bottomLeft)
    val qCx = pts.map { it.x }.average().toFloat()
    val qCy = pts.map { it.y }.average().toFloat()
    val slopes = ArrayList<Double>(32)

    for (edgeIdx in 0 until 4) {
      val a = pts[edgeIdx]
      val b = pts[(edgeIdx + 1) % 4]
      val edx = b.x - a.x; val edy = b.y - a.y
      val len = hypot(edx, edy)
      if (len < 24f) continue
      var nx = edy / len; var ny = -edx / len
      val midX = (a.x + b.x) * 0.5f; val midY = (a.y + b.y) * 0.5f
      if ((midX - qCx) * nx + (midY - qCy) * ny < 0f) { nx = -nx; ny = -ny }

      for (k in 0 until 8) {
        val t = 0.18f + (0.64f * k / 7f)
        val bx = a.x + edx * t
        val by = a.y + edy * t
        val gIn = gAt(bx - nx * 4f, by - ny * 4f)
        val gOut = gAt(bx + nx * 4f, by + ny * 4f)
        val step = abs(gIn - gOut)
        if (step < 18) continue
        var maxLocal = 0.0
        for (s in -2..2) {
          val gPrev = gAt(bx + nx * (s - 1), by + ny * (s - 1))
          val gNext = gAt(bx + nx * (s + 1), by + ny * (s + 1))
          val sl = abs(gPrev - gNext) * 0.5
          if (sl > maxLocal) maxLocal = sl
        }
        slopes.add((maxLocal / step.toDouble()).coerceIn(0.05, 0.55))
      }
    }
    if (slopes.size < 4) return null
    slopes.sort()
    return slopes[slopes.size / 2]
  }

  private fun isZoneCenterBrightWhite(bgr: Mat, cx: Int, cy: Int): Boolean {
    val half = 18
    val x0 = (cx - half).coerceIn(0, bgr.cols() - 2)
    val y0 = (cy - half).coerceIn(0, bgr.rows() - 2)
    val x1 = (cx + half).coerceIn(x0 + 2, bgr.cols())
    val y1 = (cy + half).coerceIn(y0 + 2, bgr.rows())
    val sub = bgr.submat(Rect(x0, y0, x1 - x0, y1 - y0))
    val m = Core.mean(sub).`val`
    sub.release()
    val spread = max(m[0], max(m[1], m[2])) - min(m[0], min(m[1], m[2]))
    val luma = 0.114 * m[0] + 0.587 * m[1] + 0.299 * m[2]
    return luma >= 115.0 && spread <= 62.0
  }

  private fun hasRough90DegCorners(
    quad: DetectedCardQuad,
    minAngleDeg: Float = MagicPipelineConstants.CLASSIC_MIN_CORNER_ANGLE_DEG,
    maxAngleDeg: Float = MagicPipelineConstants.CLASSIC_MAX_CORNER_ANGLE_DEG,
  ): Boolean {
    val pts = listOf(quad.topLeft, quad.topRight, quad.bottomRight, quad.bottomLeft)
    for (i in 0 until 4) {
      val prev = pts[(i + 3) % 4]
      val cur = pts[i]
      val next = pts[(i + 1) % 4]
      val v1x = prev.x - cur.x; val v1y = prev.y - cur.y
      val v2x = next.x - cur.x; val v2y = next.y - cur.y
      val l1 = hypot(v1x, v1y); val l2 = hypot(v2x, v2y)
      if (l1 < 10f || l2 < 10f) return false
      val cosA = ((v1x * v2x + v1y * v2y) / (l1 * l2)).coerceIn(-1f, 1f)
      val deg = Math.toDegrees(acos(cosA.toDouble())).toFloat()
      if (deg < minAngleDeg || deg > maxAngleDeg) {
        return false
      }
    }
    return true
  }

  private fun quadAvgWidth(q: DetectedCardQuad): Float =
    (hypot(q.topRight.x - q.topLeft.x, q.topRight.y - q.topLeft.y) +
      hypot(q.bottomRight.x - q.bottomLeft.x, q.bottomRight.y - q.bottomLeft.y)) * 0.5f

  private fun quadAvgHeight(q: DetectedCardQuad): Float =
    (hypot(q.bottomLeft.x - q.topLeft.x, q.bottomLeft.y - q.topLeft.y) +
      hypot(q.bottomRight.x - q.topRight.x, q.bottomRight.y - q.topRight.y)) * 0.5f

  /**
   * Averages up to the last N detected green-frame quads component-wise to eliminate jitter.
   */
  fun averageQuads(quads: List<DetectedCardQuad>): DetectedCardQuad? {
    if (quads.isEmpty()) return null
    val inv = 1f / quads.size.toFloat()
    var tlx = 0f; var tly = 0f
    var trx = 0f; var try_ = 0f
    var brx = 0f; var bry = 0f
    var blx = 0f; var bly = 0f
    for (q in quads) {
      tlx += q.topLeft.x; tly += q.topLeft.y
      trx += q.topRight.x; try_ += q.topRight.y
      brx += q.bottomRight.x; bry += q.bottomRight.y
      blx += q.bottomLeft.x; bly += q.bottomLeft.y
    }
    return DetectedCardQuad(
      topLeft = PointF2D((tlx * inv).coerceIn(0f, 1f), (tly * inv).coerceIn(0f, 1f)),
      topRight = PointF2D((trx * inv).coerceIn(0f, 1f), (try_ * inv).coerceIn(0f, 1f)),
      bottomRight = PointF2D((brx * inv).coerceIn(0f, 1f), (bry * inv).coerceIn(0f, 1f)),
      bottomLeft = PointF2D((blx * inv).coerceIn(0f, 1f), (bly * inv).coerceIn(0f, 1f)),
    )
  }

  internal fun yuvImageProxyToUprightBgr(image: ImageProxy, mirror: Boolean): Mat? {
    val w = image.width
    val h = image.height
    if (w <= 0 || h <= 0 || image.planes.size < 3) return null

    val yPlane = image.planes[0]
    val uPlane = image.planes[1]
    val vPlane = image.planes[2]

    val nv21 = ByteArray(w * h + (w * h) / 2)
    val yBuf = yPlane.buffer.duplicate().apply { rewind() }
    val yRowStride = yPlane.rowStride
    if (yRowStride == w) {
      yBuf.get(nv21, 0, w * h)
    } else {
      val rowBytes = ByteArray(yRowStride)
      for (row in 0 until h) {
        yBuf.position(row * yRowStride)
        yBuf.get(rowBytes, 0, min(yRowStride, yBuf.remaining()))
        System.arraycopy(rowBytes, 0, nv21, row * w, w)
      }
    }

    val chromaH = h / 2
    val chromaW = w / 2
    val uBuf = uPlane.buffer.duplicate().apply { rewind() }
    val vBuf = vPlane.buffer.duplicate().apply { rewind() }
    val uRowStride = uPlane.rowStride
    val vRowStride = vPlane.rowStride
    val uPixelStride = uPlane.pixelStride
    val vPixelStride = vPlane.pixelStride

    var outIdx = w * h
    for (row in 0 until chromaH) {
      val uRowBase = row * uRowStride
      val vRowBase = row * vRowStride
      for (col in 0 until chromaW) {
        val vPos = vRowBase + col * vPixelStride
        val uPos = uRowBase + col * uPixelStride
        nv21[outIdx++] = if (vPos < vBuf.limit()) vBuf.get(vPos) else 128.toByte()
        nv21[outIdx++] = if (uPos < uBuf.limit()) uBuf.get(uPos) else 128.toByte()
      }
    }

    val yuvMat = Mat(h + h / 2, w, CvType.CV_8UC1)
    yuvMat.put(0, 0, nv21)
    val bgr = Mat()
    Imgproc.cvtColor(yuvMat, bgr, Imgproc.COLOR_YUV2BGR_NV21)
    yuvMat.release()

    val rotated = Mat()
    when (image.imageInfo.rotationDegrees) {
      90 -> Core.rotate(bgr, rotated, Core.ROTATE_90_CLOCKWISE)
      180 -> Core.rotate(bgr, rotated, Core.ROTATE_180)
      270 -> Core.rotate(bgr, rotated, Core.ROTATE_90_COUNTERCLOCKWISE)
      else -> bgr.copyTo(rotated)
    }
    bgr.release()

    if (mirror) {
      Core.flip(rotated, rotated, 1)
    }

    val targetLong = MagicPipelineConstants.PREVIEW_ANALYSIS_MAX_DIM
    val maxDim = max(rotated.cols(), rotated.rows())
    if (maxDim > targetLong) {
      val scale = targetLong.toDouble() / maxDim.toDouble()
      val resized = Mat()
      Imgproc.resize(
        rotated,
        resized,
        Size((rotated.cols() * scale).roundToInt().toDouble(), (rotated.rows() * scale).roundToInt().toDouble()),
        0.0,
        0.0,
        Imgproc.INTER_AREA,
      )
      rotated.release()
      return resized
    }
    return rotated
  }
}
