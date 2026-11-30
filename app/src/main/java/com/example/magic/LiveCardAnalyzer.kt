package com.example.magic

import androidx.camera.core.ImageProxy
import com.example.model.DetectedCardQuad
import com.example.model.PointF2D
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfDouble
import org.opencv.core.MatOfPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Rect
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc

/**
 * Real-time CameraX ImageAnalysis analyzer (~8-10 fps, ~480 px frames, background thread)
 * that verifies all readiness criteria inside the centered 5:7 guide zone:
 * - Sufficient scene lighting ("Not enough light")
 * - 4-corner card contour via OpenCV + white cardstock + red ink in the 3 Ace spots ("Card not detected")
 * - Sharpness via Laplacian variance ("Too blurry")
 * - Card size 90%-105% of guide zone ("Move closer" / "Move back")
 * - Card centered inside zone ("Center the card")
 * - Aspect ratio ~5:7 & tilt < 10 deg ("Hold it straight")
 */
object LiveCardAnalyzer {

  enum class LiveHint(val text: String, val isReady: Boolean) {
    NOT_ENOUGH_LIGHT("Not enough light", false),
    CARD_NOT_DETECTED("Card not detected", false),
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
  )

  fun analyzePreviewFrame(
    image: ImageProxy,
    mirror: Boolean,
    viewWidth: Float,
    viewHeight: Float,
    frameWidth: Float,
    frameHeight: Float,
  ): LiveHint =
    analyzePreviewFrameWithQuad(
      image = image,
      mirror = mirror,
      viewWidth = viewWidth,
      viewHeight = viewHeight,
      frameWidth = frameWidth,
      frameHeight = frameHeight,
    ).hint

  fun analyzePreviewFrameWithQuad(
    image: ImageProxy,
    mirror: Boolean,
    viewWidth: Float,
    viewHeight: Float,
    frameWidth: Float,
    frameHeight: Float,
  ): LiveAnalysisResult {
    if (!OpenCvInitializer.ensureLoaded()) return LiveAnalysisResult(LiveHint.CARD_NOT_DETECTED)
    if (viewWidth <= 1f || viewHeight <= 1f || frameWidth <= 1f || frameHeight <= 1f) {
      return LiveAnalysisResult(LiveHint.CARD_NOT_DETECTED)
    }

    val bgr = yuvImageProxyToUprightBgr(image, mirror) ?: return LiveAnalysisResult(LiveHint.CARD_NOT_DETECTED)
    try {
      return analyzeUprightBgrMatWithQuad(
        bgr = bgr,
        viewWidth = viewWidth,
        viewHeight = viewHeight,
        frameWidth = frameWidth,
        frameHeight = frameHeight,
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
  ): LiveHint =
    analyzeUprightBgrMatWithQuad(
      bgr = bgr,
      viewWidth = viewWidth,
      viewHeight = viewHeight,
      frameWidth = frameWidth,
      frameHeight = frameHeight,
    ).hint

  internal fun analyzeUprightBgrMatWithQuad(
    bgr: Mat,
    viewWidth: Float,
    viewHeight: Float,
    frameWidth: Float,
    frameHeight: Float,
  ): LiveAnalysisResult {
    val imgW = bgr.cols()
    val imgH = bgr.rows()
    if (imgW < 64 || imgH < 64) return LiveAnalysisResult(LiveHint.CARD_NOT_DETECTED)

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

    // ROI around the centered 70% zone
    val padX = zoneW * 0.25f
    val padY = zoneH * 0.22f
    val rx = (zoneLeft - padX).roundToInt().coerceIn(0, imgW - 2)
    val ry = (zoneTop - padY).roundToInt().coerceIn(0, imgH - 2)
    val rx2 = (zoneRight + padX).roundToInt().coerceIn(rx + 16, imgW)
    val ry2 = (zoneBottom + padY).roundToInt().coerceIn(ry + 16, imgH)

    val roi = bgr.submat(ry, ry2, rx, rx2)
    val gray = Mat()
    Imgproc.cvtColor(roi, gray, Imgproc.COLOR_BGR2GRAY)

    val sceneMeanLuma = Core.mean(gray).`val`[0]
    if (sceneMeanLuma < MagicPipelineConstants.MIN_SCENE_LUMA) {
      gray.release()
      roi.release()
      return LiveAnalysisResult(LiveHint.NOT_ENOUGH_LIGHT)
    }

    val blurred = Mat()
    val edges = Mat()
    val otsu = Mat()
    Imgproc.GaussianBlur(gray, blurred, Size(5.0, 5.0), 0.0)
    Imgproc.Canny(blurred, edges, 42.0, 130.0)
    Imgproc.threshold(blurred, otsu, 0.0, 255.0, Imgproc.THRESH_BINARY + Imgproc.THRESH_OTSU)

    val closeK = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(3.0, 3.0))
    Imgproc.dilate(edges, edges, closeK)
    Imgproc.morphologyEx(otsu, otsu, Imgproc.MORPH_CLOSE, closeK)
    closeK.release()

    var bestQuad: DetectedCardQuad? = null
    var bestScore = -1e9
    var bestArea = 0.0

    for (binMat in listOf(otsu, edges)) {
      val contours = ArrayList<MatOfPoint>()
      val hierarchy = Mat()
      Imgproc.findContours(binMat, contours, hierarchy, Imgproc.RETR_LIST, Imgproc.CHAIN_APPROX_SIMPLE)
      hierarchy.release()

      for (cnt in contours) {
        val area = Imgproc.contourArea(cnt)
        if (area < zoneArea * 0.30 || area > zoneArea * 1.65) {
          cnt.release()
          continue
        }
        val cnt2f = MatOfPoint2f(*cnt.toArray())
        cnt.release()
        val peri = Imgproc.arcLength(cnt2f, true)
        for (epsFactor in doubleArrayOf(0.02, 0.032)) {
          val approx = MatOfPoint2f()
          Imgproc.approxPolyDP(cnt2f, approx, epsFactor * peri, true)
          if (approx.total() == 4L) {
            val pts = approx.toArray()
            val intMat = MatOfPoint(*pts)
            val isConvex = Imgproc.isContourConvex(intMat)
            intMat.release()

            if (isConvex) {
              val ordered =
                DetectedCardQuad.orderPortraitQuad(
                  pts.map { PointF2D((it.x + rx).toFloat(), (it.y + ry).toFloat()) },
                )
              val qCx =
                (ordered.topLeft.x + ordered.topRight.x + ordered.bottomRight.x + ordered.bottomLeft.x) * 0.25f
              val qCy =
                (ordered.topLeft.y + ordered.topRight.y + ordered.bottomRight.y + ordered.bottomLeft.y) * 0.25f
              val dist = hypot(qCx - zoneCx, qCy - zoneCy)
              val avgW =
                (hypot(ordered.topRight.x - ordered.topLeft.x, ordered.topRight.y - ordered.topLeft.y) +
                  hypot(ordered.bottomRight.x - ordered.bottomLeft.x, ordered.bottomRight.y - ordered.bottomLeft.y)) * 0.5f
              val avgH =
                (hypot(ordered.bottomLeft.x - ordered.topLeft.x, ordered.bottomLeft.y - ordered.topLeft.y) +
                  hypot(ordered.bottomRight.x - ordered.topRight.x, ordered.bottomRight.y - ordered.topRight.y)) * 0.5f
              val ratio = avgW / avgH.coerceAtLeast(1f)
              if (ratio in 0.48f..0.95f && dist < max(zoneW, zoneH) * 0.42f) {
                val score =
                  10.0 -
                    abs(ratio - MagicPipelineConstants.CARD_ASPECT_RATIO) * 3.5 -
                    abs(area - zoneArea) / zoneArea -
                    (dist / max(zoneW, zoneH)) * 2.5
                if (score > bestScore) {
                  bestScore = score
                  bestQuad = ordered
                  bestArea = area
                }
              }
            }
          }
          approx.release()
        }
        cnt2f.release()
      }
    }

    roi.release()
    gray.release()
    blurred.release()
    edges.release()
    otsu.release()

    val quad = bestQuad ?: return LiveAnalysisResult(LiveHint.CARD_NOT_DETECTED)

    // Card size check: 90% - 105% of guide zone
    val sizeRatio = sqrt((bestArea / zoneArea).coerceAtLeast(0.01)).toFloat()
    if (sizeRatio < MagicPipelineConstants.MIN_CARD_SIZE_RATIO) {
      return LiveAnalysisResult(LiveHint.MOVE_CLOSER)
    }
    if (sizeRatio > MagicPipelineConstants.MAX_CARD_SIZE_RATIO) {
      return LiveAnalysisResult(LiveHint.MOVE_BACK)
    }

    // Centering check inside zone
    val qCx = (quad.topLeft.x + quad.topRight.x + quad.bottomRight.x + quad.bottomLeft.x) * 0.25f
    val qCy = (quad.topLeft.y + quad.topRight.y + quad.bottomRight.y + quad.bottomLeft.y) * 0.25f
    if (
      abs(qCx - zoneCx) > zoneW * MagicPipelineConstants.MAX_CENTER_OFFSET_X_FRAC ||
        abs(qCy - zoneCy) > zoneH * MagicPipelineConstants.MAX_CENTER_OFFSET_Y_FRAC
    ) {
      return LiveAnalysisResult(LiveHint.CENTER_CARD)
    }

    // 5:7 aspect ratio & tilt < 10 deg check
    val avgW =
      (hypot(quad.topRight.x - quad.topLeft.x, quad.topRight.y - quad.topLeft.y) +
        hypot(quad.bottomRight.x - quad.bottomLeft.x, quad.bottomRight.y - quad.bottomLeft.y)) * 0.5f
    val avgH =
      (hypot(quad.bottomLeft.x - quad.topLeft.x, quad.bottomLeft.y - quad.topLeft.y) +
        hypot(quad.bottomRight.x - quad.topRight.x, quad.bottomRight.y - quad.topRight.y)) * 0.5f
    val ratio = avgW / avgH.coerceAtLeast(1f)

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
    if (
      maxTilt > MagicPipelineConstants.MAX_TILT_DEGREES ||
        skew > MagicPipelineConstants.MAX_SKEW_DEGREES ||
        ratio !in MagicPipelineConstants.MIN_ASPECT_RATIO..MagicPipelineConstants.MAX_ASPECT_RATIO
    ) {
      return LiveAnalysisResult(LiveHint.HOLD_STRAIGHT)
    }

    // Warp candidate quad to compact 140x196 patch for blur, lighting, white cardstock & 3 Ace marks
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
      val flatGray = Mat()
      Imgproc.cvtColor(flat, flatGray, Imgproc.COLOR_BGR2GRAY)
      val lap = Mat()
      Imgproc.Laplacian(flatGray, lap, CvType.CV_64F)
      val lMean = MatOfDouble()
      val lStd = MatOfDouble()
      Core.meanStdDev(lap, lMean, lStd)
      val lapStd = lStd.get(0, 0)[0]
      lap.release()
      lMean.release()
      lStd.release()
      flatGray.release()

      if (lapStd < MagicPipelineConstants.MIN_LAPLACIAN_STD) {
        return LiveAnalysisResult(LiveHint.TOO_BLURRY)
      }

      val hsv = Mat()
      val lab = Mat()
      Imgproc.cvtColor(flat, hsv, Imgproc.COLOR_BGR2HSV)
      Imgproc.cvtColor(flat, lab, Imgproc.COLOR_BGR2Lab)

      val interior = lab.submat(Rect(16, 20, fw - 32, fh - 40))
      val ch = ArrayList<Mat>(3)
      Core.split(interior, ch)
      val meanL = Core.mean(ch[0]).`val`[0]
      ch.forEach { it.release() }
      interior.release()

      if (meanL < MagicPipelineConstants.MIN_CARD_WHITE_LUMA) {
        hsv.release()
        lab.release()
        val hint = if (meanL < MagicPipelineConstants.MIN_SCENE_LUMA) LiveHint.NOT_ENOUGH_LIGHT else LiveHint.CARD_NOT_DETECTED
        return LiveAnalysisResult(hint)
      }

      val redA = Mat()
      val redB = Mat()
      val hsvRed = Mat()
      val labRed = Mat()
      val redMask = Mat()
      Core.inRange(hsv, Scalar(0.0, 44.0, 38.0), Scalar(17.0, 255.0, 255.0), redA)
      Core.inRange(hsv, Scalar(161.0, 44.0, 38.0), Scalar(180.0, 255.0, 255.0), redB)
      Core.bitwise_or(redA, redB, hsvRed)
      redA.release()
      redB.release()
      Core.inRange(lab, Scalar(25.0, 136.0, 105.0), Scalar(252.0, 255.0, 228.0), labRed)
      Core.bitwise_and(hsvRed, labRed, redMask)
      hsvRed.release()
      labRed.release()
      hsv.release()
      lab.release()

      val tlRect = Rect(2, 3, (fw * 0.23).roundToInt(), (fh * 0.25).roundToInt())
      val brRect = Rect(fw - 2 - (fw * 0.23).roundToInt(), fh - 3 - (fh * 0.25).roundToInt(), (fw * 0.23).roundToInt(), (fh * 0.25).roundToInt())
      val centerRect = Rect((fw * 0.29).roundToInt(), (fh * 0.32).roundToInt(), (fw * 0.42).roundToInt(), (fh * 0.36).roundToInt())

      val tlSub = redMask.submat(tlRect)
      val brSub = redMask.submat(brRect)
      val cSub = redMask.submat(centerRect)
      val tlRatio = Core.countNonZero(tlSub).toDouble() / (tlRect.width * tlRect.height)
      val brRatio = Core.countNonZero(brSub).toDouble() / (brRect.width * brRect.height)
      val cRatio = Core.countNonZero(cSub).toDouble() / (centerRect.width * centerRect.height)
      tlSub.release()
      brSub.release()
      cSub.release()
      redMask.release()

      val hasAceMarks = tlRatio >= 0.004 && brRatio >= 0.004 && cRatio in 0.015..0.44
      return if (hasAceMarks) {
        val invW = 1f / imgW.toFloat()
        val invH = 1f / imgH.toFloat()
        val normalized =
          DetectedCardQuad(
            topLeft = PointF2D((quad.topLeft.x * invW).coerceIn(0f, 1f), (quad.topLeft.y * invH).coerceIn(0f, 1f)),
            topRight = PointF2D((quad.topRight.x * invW).coerceIn(0f, 1f), (quad.topRight.y * invH).coerceIn(0f, 1f)),
            bottomRight = PointF2D((quad.bottomRight.x * invW).coerceIn(0f, 1f), (quad.bottomRight.y * invH).coerceIn(0f, 1f)),
            bottomLeft = PointF2D((quad.bottomLeft.x * invW).coerceIn(0f, 1f), (quad.bottomLeft.y * invH).coerceIn(0f, 1f)),
          )
        LiveAnalysisResult(LiveHint.READY, normalized)
      } else {
        LiveAnalysisResult(LiveHint.CARD_NOT_DETECTED)
      }
    } finally {
      flat.release()
    }
  }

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

  private fun yuvImageProxyToUprightBgr(image: ImageProxy, mirror: Boolean): Mat? {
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
