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
 * Real-time CameraX ImageAnalysis analyzer (5-10 fps, background thread) that checks
 * whether the Ace of Diamonds is properly framed inside the centered 5:7 zone:
 * 1) 4-corner card contour via OpenCV
 * 2) Size ~85%-110% of the zone
 * 3) Card centered in the zone
 * 4) Ratio close to 5:7 & tilt below ~15 degrees
 * 5) Image not blurry (Laplacian variance)
 * 6) White cardstock interior
 * 7) Red ink in the 3 expected places (TL corner index, BR corner index, center diamond target)
 */
object LiveCardAnalyzer {

  enum class LiveHint(val text: String, val isReady: Boolean) {
    CARD_NOT_DETECTED("Card not detected", false),
    TOO_BLURRY("Too blurry", false),
    MOVE_CLOSER("Move closer", false),
    CENTER_CARD("Center the card", false),
    HOLD_STRAIGHT("Hold it straight", false),
    READY("Ready", true),
  }

  private const val PREVIEW_FLAT_W = 150
  private const val PREVIEW_FLAT_H = 210

  fun analyzePreviewFrame(
    image: ImageProxy,
    mirror: Boolean,
    viewWidth: Float,
    viewHeight: Float,
    frameWidth: Float,
    frameHeight: Float,
  ): LiveHint {
    if (!OpenCvInitializer.ensureLoaded()) return LiveHint.CARD_NOT_DETECTED
    if (viewWidth <= 1f || viewHeight <= 1f || frameWidth <= 1f || frameHeight <= 1f) {
      return LiveHint.CARD_NOT_DETECTED
    }

    val bgr = yuvImageProxyToUprightBgr(image, mirror) ?: return LiveHint.CARD_NOT_DETECTED
    try {
      val imgW = bgr.cols()
      val imgH = bgr.rows()
      if (imgW < 64 || imgH < 64) return LiveHint.CARD_NOT_DETECTED

      // Map centered 5:7 screen guide frame under FILL_CENTER into upright preview frame coords
      val fillScale = max(viewWidth / imgW.toFloat(), viewHeight / imgH.toFloat())
      val zoneW = (frameWidth / fillScale).coerceIn(36f, imgW * 0.90f)
      val zoneH = (frameHeight / fillScale).coerceIn(50f, imgH * 0.90f)
      val zoneCx = imgW * 0.5f
      val zoneCy = imgH * 0.5f
      val zoneLeft = zoneCx - zoneW * 0.5f
      val zoneTop = zoneCy - zoneH * 0.5f
      val zoneRight = zoneCx + zoneW * 0.5f
      val zoneBottom = zoneCy + zoneH * 0.5f
      val zoneArea = zoneW * zoneH

      // Crop generous search ROI around the centered zone for fast OpenCV contour analysis
      val padX = zoneW * 0.34f
      val padY = zoneH * 0.28f
      val rx = (zoneLeft - padX).roundToInt().coerceIn(0, imgW - 2)
      val ry = (zoneTop - padY).roundToInt().coerceIn(0, imgH - 2)
      val rx2 = (zoneRight + padX).roundToInt().coerceIn(rx + 16, imgW)
      val ry2 = (zoneBottom + padY).roundToInt().coerceIn(ry + 16, imgH)

      val roi = bgr.submat(ry, ry2, rx, rx2)
      val gray = Mat()
      val blurred = Mat()
      val edges = Mat()
      val otsu = Mat()

      Imgproc.cvtColor(roi, gray, Imgproc.COLOR_BGR2GRAY)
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
          if (area < zoneArea * 0.24 || area > zoneArea * 1.75) {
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
                  orderPortraitQuad(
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
                if (ratio in 0.48f..0.95f && dist < max(zoneW, zoneH) * 0.45f) {
                  val score =
                    10.0 -
                      abs(ratio - DetectedCardQuad.CARD_ASPECT_RATIO) * 3.5 -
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

      val quad = bestQuad ?: return LiveHint.CARD_NOT_DETECTED

      // Check size relative to guide zone: ~85%-110%
      val sizeRatio = sqrt((bestArea / zoneArea).coerceAtLeast(0.01)).toFloat()
      if (sizeRatio < 0.85f) {
        return LiveHint.MOVE_CLOSER
      }
      if (sizeRatio > 1.12f) {
        return LiveHint.CENTER_CARD
      }

      // Check centered inside guide zone
      val qCx = (quad.topLeft.x + quad.topRight.x + quad.bottomRight.x + quad.bottomLeft.x) * 0.25f
      val qCy = (quad.topLeft.y + quad.topRight.y + quad.bottomRight.y + quad.bottomLeft.y) * 0.25f
      if (abs(qCx - zoneCx) > zoneW * 0.14f || abs(qCy - zoneCy) > zoneH * 0.12f) {
        return LiveHint.CENTER_CARD
      }

      // Check 5:7 ratio & tilt below ~15 degrees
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
      if (maxTilt > 15f || skew > 11f || ratio !in 0.61f..0.82f) {
        return LiveHint.HOLD_STRAIGHT
      }

      // Warp candidate quad to compact flat 150x210 patch for sharpness, cardstock whiteness & 3 red Ace checks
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
          Point(PREVIEW_FLAT_W.toDouble(), 0.0),
          Point(PREVIEW_FLAT_W.toDouble(), PREVIEW_FLAT_H.toDouble()),
          Point(0.0, PREVIEW_FLAT_H.toDouble()),
        )
      val hMat = Imgproc.getPerspectiveTransform(srcPts, dstPts)
      val flat = Mat()
      Imgproc.warpPerspective(
        bgr,
        flat,
        hMat,
        Size(PREVIEW_FLAT_W.toDouble(), PREVIEW_FLAT_H.toDouble()),
        Imgproc.INTER_LINEAR,
        Core.BORDER_REPLICATE,
      )
      srcPts.release()
      dstPts.release()
      hMat.release()

      try {
        // Blur check on card face via Laplacian std-dev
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

        if (lapStd < 8.5) {
          return LiveHint.TOO_BLURRY
        }

        // Verify white cardstock + red ink in the 3 Ace of Diamonds spots (TL, BR, Center target)
        val hsv = Mat()
        val lab = Mat()
        Imgproc.cvtColor(flat, hsv, Imgproc.COLOR_BGR2HSV)
        Imgproc.cvtColor(flat, lab, Imgproc.COLOR_BGR2Lab)

        val interior = lab.submat(Rect(18, 22, PREVIEW_FLAT_W - 36, PREVIEW_FLAT_H - 44))
        val ch = ArrayList<Mat>(3)
        Core.split(interior, ch)
        val meanL = Core.mean(ch[0]).`val`[0]
        ch.forEach { it.release() }
        interior.release()

        if (meanL < 86.0) {
          hsv.release()
          lab.release()
          return LiveHint.CARD_NOT_DETECTED
        }

        val redA = Mat()
        val redB = Mat()
        val hsvRed = Mat()
        val labRed = Mat()
        val redMask = Mat()
        Core.inRange(hsv, Scalar(0.0, 46.0, 40.0), Scalar(17.0, 255.0, 255.0), redA)
        Core.inRange(hsv, Scalar(161.0, 46.0, 40.0), Scalar(180.0, 255.0, 255.0), redB)
        Core.bitwise_or(redA, redB, hsvRed)
        redA.release()
        redB.release()
        Core.inRange(lab, Scalar(25.0, 138.0, 105.0), Scalar(252.0, 255.0, 228.0), labRed)
        Core.bitwise_and(hsvRed, labRed, redMask)
        hsvRed.release()
        labRed.release()
        hsv.release()
        lab.release()

        val tlRect = Rect(2, 4, 34, 52)
        val brRect = Rect(PREVIEW_FLAT_W - 36, PREVIEW_FLAT_H - 56, 34, 52)
        val centerRect = Rect(45, 68, 60, 74)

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
        return if (hasAceMarks) LiveHint.READY else LiveHint.CARD_NOT_DETECTED
      } finally {
        flat.release()
      }
    } finally {
      bgr.release()
    }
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

    val maxDim = max(rotated.cols(), rotated.rows())
    if (maxDim > 640) {
      val scale = 640.0 / maxDim.toDouble()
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

  private fun orderPortraitQuad(pts: List<PointF2D>): DetectedCardQuad {
    val cx = pts.map { it.x }.average().toFloat()
    val cy = pts.map { it.y }.average().toFloat()
    val cw = pts.sortedBy { atan2(it.y - cy, it.x - cx) }

    val d01 = hypot(cw[1].x - cw[0].x, cw[1].y - cw[0].y)
    val d12 = hypot(cw[2].x - cw[1].x, cw[2].y - cw[1].y)

    val ordered =
      if (d01 <= d12) {
        if (cw[0].y + cw[1].y <= cw[2].y + cw[3].y) {
          listOf(cw[0], cw[1], cw[2], cw[3])
        } else {
          listOf(cw[2], cw[3], cw[0], cw[1])
        }
      } else {
        if (cw[1].y + cw[2].y <= cw[3].y + cw[0].y) {
          listOf(cw[1], cw[2], cw[3], cw[0])
        } else {
          listOf(cw[3], cw[0], cw[1], cw[2])
        }
      }

    return DetectedCardQuad(
      topLeft = ordered[0],
      topRight = ordered[1],
      bottomRight = ordered[2],
      bottomLeft = ordered[3],
    )
  }
}
