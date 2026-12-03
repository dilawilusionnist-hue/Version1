package com.example.magic

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.Log
import androidx.core.graphics.scale
import com.example.model.DetectedCardQuad
import com.example.model.PointF2D
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfDouble
import org.opencv.core.MatOfInt
import org.opencv.core.MatOfPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc

/**
 * Whole-image blank-card locator dedicated to picked gallery images (camera roll, screenshots,
 * downloaded WebP/PNG/HEIC/JPEG images). Never applies live-camera gates (90-105% guide framing,
 * center offset, <10 deg tilt, or live-camera sharpness gate).
 */
internal object GalleryCardLocator {

  private const val TAG = "GalleryCardLocator"

  private data class GallerySearchResult(
    val candidates: List<DetectedCardQuad>,
    val bestGeoQuad: DetectedCardQuad? = null,
    val bestTooSmallQuad: DetectedCardQuad? = null,
    val sceneTooDarkOrBlurry: String? = null,
    val debugNotes: String = "",
  )

  fun locate(source: Bitmap): BlankCardProcessor.GalleryLocateOutcome {
    val t0Ns = System.nanoTime()
    if (source.width < 64 || source.height < 64) {
      return BlankCardProcessor.GalleryLocateOutcome(
        failure = BlankCardProcessor.GalleryLocateFailure.NOT_FOUND,
        failingStage = "GALLERY_SOURCE_TOO_NARROW",
        debugSummary = "dim=${source.width}x${source.height}",
      )
    }
    if (!OpenCvInitializer.ensureLoaded()) {
      return GalleryPureLocator.locate(source, t0Ns)
    }

    val safeSource =
      if (source.config == Bitmap.Config.ARGB_8888) {
        source
      } else {
        try {
          source.copy(Bitmap.Config.ARGB_8888, false)
        } catch (_: OutOfMemoryError) {
          null
        }
      }
        ?: return BlankCardProcessor.GalleryLocateOutcome(
          failure = BlankCardProcessor.GalleryLocateFailure.NOT_FOUND,
          failingStage = "GALLERY_BITMAP_COPY_OOM",
        )

    try {
      val search = findFullFrameOpenCvCandidates(safeSource)
      if (search.sceneTooDarkOrBlurry != null) {
        Log.w(TAG, "Gallery locate stopped at stage=${search.sceneTooDarkOrBlurry}")
        return BlankCardProcessor.GalleryLocateOutcome(
          failure = BlankCardProcessor.GalleryLocateFailure.TOO_DARK_OR_BLURRY,
          failingStage = search.sceneTooDarkOrBlurry,
          attemptedQuad = search.bestGeoQuad,
          debugSummary = search.debugNotes,
        )
      }

      var sawDarkInterior = false
      var firstDarkQuad: DetectedCardQuad? = null

      for (candNorm in search.candidates) {
        val roiBounds = BlankCardProcessor.computeRoiBounds(safeSource.width, safeSource.height, candNorm)
        val roiBitmap =
          Bitmap.createBitmap(
            safeSource,
            roiBounds.left,
            roiBounds.top,
            roiBounds.width(),
            roiBounds.height(),
          )
        val roiRgba = Mat()
        val roiBgr = Mat()
        Utils.bitmapToMat(roiBitmap, roiRgba)
        roiBitmap.recycle()
        Imgproc.cvtColor(roiRgba, roiBgr, Imgproc.COLOR_RGBA2BGR)
        roiRgba.release()

        try {
          val localSeed =
            BlankCardProcessor.toRoiQuad(candNorm, roiBounds, safeSource.width, safeSource.height)
          val detection = refineCardQuadGallery(roiBgr, localSeed)
          val vw = MagicPipelineConstants.VERIFY_FLAT_W
          val vh = MagicPipelineConstants.VERIFY_FLAT_H

          val trials = ArrayList<Pair<DetectedCardQuad, Boolean>>(2)
          detection.ransacQuad?.let { trials.add(it to true) }
          trials.add(localSeed to false)

          for ((candLocal, isRefined) in trials) {
            if (!isGalleryQuadGeometryValid(candLocal)) continue
            val warped = BlankCardProcessor.warpRoiToFlat(roiBgr, candLocal, vw, vh)
            try {
              val flatBytes = ByteArray(vw * vh * 3)
              warped.get(0, 0, flatBytes)
              val blankCheck =
                LiveCardAnalyzer.evaluateBlankWhiteFaceBgr(
                  flatBgr = flatBytes,
                  fw = vw,
                  fh = vh,
                  minWhiteLuma = MagicPipelineConstants.GALLERY_MIN_CARD_WHITE_LUMA,
                )
              if (blankCheck.isBlankWhiteCard) {
                val globalQuad =
                  BlankCardProcessor.toGlobalNormalizedQuad(
                    candLocal,
                    roiBounds,
                    safeSource.width,
                    safeSource.height,
                  )
                val detectMs = ((System.nanoTime() - t0Ns) / 1_000_000L).coerceAtLeast(1L)
                Log.d(
                  TAG,
                  "Gallery locate OK in ${detectMs}ms refined=$isRefined conf=${"%.2f".format(detection.edgeConfidence)}",
                )
                return BlankCardProcessor.GalleryLocateOutcome(
                  target =
                    BlankCardProcessor.VerifiedBlankCardTarget(
                      quad = globalQuad,
                      refinedFromContour = isRefined,
                      detectMs = detectMs,
                      edgeConfidence = detection.edgeConfidence.coerceAtLeast(0.35f),
                    ),
                  failingStage = "GALLERY_OK",
                  attemptedQuad = globalQuad,
                  debugSummary = "candidates=${search.candidates.size};refined=$isRefined;${search.debugNotes}",
                )
              } else if (
                blankCheck.meanWhiteLuma < MagicPipelineConstants.GALLERY_MIN_CARD_WHITE_LUMA &&
                  blankCheck.lumaStd <= MagicPipelineConstants.BLANK_CARD_MAX_LUMA_STD &&
                  blankCheck.inkRatio <= MagicPipelineConstants.BLANK_CARD_MAX_INK_RATIO
              ) {
                sawDarkInterior = true
                if (firstDarkQuad == null) {
                  firstDarkQuad =
                    BlankCardProcessor.toGlobalNormalizedQuad(
                      candLocal,
                      roiBounds,
                      safeSource.width,
                      safeSource.height,
                    )
                }
              }
            } finally {
              warped.release()
            }
          }
        } finally {
          roiBgr.release()
        }
      }

      if (search.bestTooSmallQuad != null) {
        val stage = "GALLERY_CARD_TOO_SMALL"
        Log.w(TAG, "Gallery locate failed at stage=$stage")
        return BlankCardProcessor.GalleryLocateOutcome(
          failure = BlankCardProcessor.GalleryLocateFailure.TOO_SMALL,
          failingStage = stage,
          attemptedQuad = search.bestTooSmallQuad,
          debugSummary = search.debugNotes,
        )
      }

      if (sawDarkInterior) {
        val stage = "GALLERY_CARD_TOO_DARK"
        Log.w(TAG, "Gallery locate failed at stage=$stage")
        return BlankCardProcessor.GalleryLocateOutcome(
          failure = BlankCardProcessor.GalleryLocateFailure.TOO_DARK_OR_BLURRY,
          failingStage = stage,
          attemptedQuad = firstDarkQuad ?: search.bestGeoQuad,
          debugSummary = search.debugNotes,
        )
      }

      val stage =
        if (search.candidates.isEmpty()) "GALLERY_NO_CONTOUR_CANDIDATES"
        else "GALLERY_BLANK_FACE_MISMATCH"
      Log.w(TAG, "Gallery locate failed at stage=$stage candidates=${search.candidates.size}")
      return BlankCardProcessor.GalleryLocateOutcome(
        failure = BlankCardProcessor.GalleryLocateFailure.NOT_FOUND,
        failingStage = stage,
        attemptedQuad = search.bestGeoQuad,
        debugSummary = "candidates=${search.candidates.size};${search.debugNotes}",
      )
    } finally {
      if (safeSource !== source) safeSource.recycle()
    }
  }

  private fun refineCardQuadGallery(
    roiBgr: Mat,
    localSeed: DetectedCardQuad,
  ): BlankCardProcessor.RansacEdgeFitOutcome {
    val gray = Mat()
    Imgproc.cvtColor(roiBgr, gray, Imgproc.COLOR_BGR2GRAY)
    val channels = ArrayList<Mat>(3)
    Core.split(roiBgr, channels)

    val blurredGray = Mat()
    Imgproc.GaussianBlur(gray, blurredGray, Size(3.0, 3.0), 0.0)
    val multiEdge = Mat()
    Imgproc.Canny(blurredGray, multiEdge, 24.0, 76.0)

    val chBlur = Mat()
    val chEdge = Mat()
    for (ch in channels) {
      Imgproc.GaussianBlur(ch, chBlur, Size(3.0, 3.0), 0.0)
      Imgproc.Canny(chBlur, chEdge, 24.0, 76.0)
      Core.bitwise_or(multiEdge, chEdge, multiEdge)
      ch.release()
    }
    chBlur.release()
    chEdge.release()
    blurredGray.release()

    return try {
      val fit =
        BlankCardProcessor.fitFourCardEdgesRansac(
          roiBgr = roiBgr,
          gray = gray,
          multiEdge = multiEdge,
          seedQuad = localSeed,
          guideQuad = localSeed,
          useGalleryGeometry = true,
        )
      val boundaryConf = BlankCardProcessor.measureMultiEdgeBoundarySupport(multiEdge, localSeed)
      BlankCardProcessor.RansacEdgeFitOutcome(
        quad = fit.quad,
        confidence = max(fit.confidence, boundaryConf),
      )
    } finally {
      gray.release()
      multiEdge.release()
    }
  }

  private fun findFullFrameOpenCvCandidates(source: Bitmap): GallerySearchResult {
    val maxDim = max(source.width, source.height)
    val scale =
      if (maxDim > MagicPipelineConstants.GALLERY_DETECT_MAX_DIM) {
        MagicPipelineConstants.GALLERY_DETECT_MAX_DIM.toFloat() / maxDim.toFloat()
      } else {
        1f
      }
    val sw = (source.width * scale).roundToInt().coerceAtLeast(64)
    val sh = (source.height * scale).roundToInt().coerceAtLeast(64)

    val smallBmp =
      try {
        if (scale < 1f) source.scale(sw, sh) else source
      } catch (_: OutOfMemoryError) {
        return GallerySearchResult(emptyList(), debugNotes = "OOM scaling detect image")
      }
    val rgba = Mat()
    val bgr = Mat()
    Utils.bitmapToMat(smallBmp, rgba)
    if (smallBmp !== source) smallBmp.recycle()
    Imgproc.cvtColor(rgba, bgr, Imgproc.COLOR_RGBA2BGR)
    rgba.release()

    val gray = Mat()
    Imgproc.cvtColor(bgr, gray, Imgproc.COLOR_BGR2GRAY)

    val sceneMeanLuma = Core.mean(gray).`val`[0]
    if (sceneMeanLuma < MagicPipelineConstants.GALLERY_MIN_SCENE_LUMA) {
      gray.release()
      bgr.release()
      return GallerySearchResult(
        candidates = emptyList(),
        sceneTooDarkOrBlurry = "GALLERY_SCENE_TOO_DARK",
        debugNotes = "meanLuma=${"%.1f".format(sceneMeanLuma)}",
      )
    }

    val lap16 = Mat()
    val lMean = MatOfDouble()
    val lStd = MatOfDouble()
    Imgproc.Laplacian(gray, lap16, CvType.CV_16S)
    Core.meanStdDev(lap16, lMean, lStd)
    val lapStd = lStd.get(0, 0)[0]
    lap16.release(); lMean.release(); lStd.release()

    val sobelX = Mat(); val sobelY = Mat()
    val absX = Mat(); val absY = Mat(); val gradMag = Mat()
    Imgproc.Sobel(gray, sobelX, CvType.CV_16S, 1, 0, 3)
    Imgproc.Sobel(gray, sobelY, CvType.CV_16S, 0, 1, 3)
    Core.convertScaleAbs(sobelX, absX)
    Core.convertScaleAbs(sobelY, absY)
    Core.addWeighted(absX, 0.5, absY, 0.5, 0.0, gradMag)
    val maxGrad = Core.minMaxLoc(gradMag).maxVal
    sobelX.release(); sobelY.release(); absX.release(); absY.release(); gradMag.release()

    if (lapStd < 2.2 && maxGrad < 18.0) {
      gray.release()
      bgr.release()
      return GallerySearchResult(
        candidates = emptyList(),
        sceneTooDarkOrBlurry = "GALLERY_PHOTO_TOO_BLURRY",
        debugNotes = "lapStd=${"%.2f".format(lapStd)},maxGrad=${"%.1f".format(maxGrad)}",
      )
    }

    val blurred = Mat()
    Imgproc.GaussianBlur(gray, blurred, Size(5.0, 5.0), 0.0)

    val multiCanny = Mat()
    Imgproc.Canny(blurred, multiCanny, 22.0, 72.0)
    val channels = ArrayList<Mat>(3)
    Core.split(bgr, channels)
    val chBlur = Mat(); val chEdge = Mat()
    for (ch in channels) {
      Imgproc.GaussianBlur(ch, chBlur, Size(3.0, 3.0), 0.0)
      Imgproc.Canny(chBlur, chEdge, 24.0, 76.0)
      Core.bitwise_or(multiCanny, chEdge, multiCanny)
      ch.release()
    }
    chBlur.release(); chEdge.release()

    val k3 = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(3.0, 3.0))
    val k5 = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(5.0, 5.0))
    val closedCanny3 = Mat(); Imgproc.dilate(multiCanny, closedCanny3, k3)
    val closedCanny5 = Mat(); Imgproc.dilate(multiCanny, closedCanny5, k5)

    val otsu = Mat()
    Imgproc.threshold(blurred, otsu, 0.0, 255.0, Imgproc.THRESH_BINARY + Imgproc.THRESH_OTSU)
    Imgproc.morphologyEx(otsu, otsu, Imgproc.MORPH_CLOSE, k3)

    val bright115 = Mat()
    Imgproc.threshold(blurred, bright115, 115.0, 255.0, Imgproc.THRESH_BINARY)
    Imgproc.morphologyEx(bright115, bright115, Imgproc.MORPH_CLOSE, k3)

    val bright150 = Mat()
    Imgproc.threshold(blurred, bright150, 150.0, 255.0, Imgproc.THRESH_BINARY)
    Imgproc.morphologyEx(bright150, bright150, Imgproc.MORPH_CLOSE, k3)

    val bright185 = Mat()
    Imgproc.threshold(blurred, bright185, 185.0, 255.0, Imgproc.THRESH_BINARY)
    Imgproc.morphologyEx(bright185, bright185, Imgproc.MORPH_CLOSE, k3)

    val blockRaw = (min(sw, sh) / 14).coerceIn(15, 51)
    val blockSize = if (blockRaw % 2 == 1) blockRaw else blockRaw + 1
    val adaptive = Mat()
    Imgproc.adaptiveThreshold(
      blurred,
      adaptive,
      255.0,
      Imgproc.ADAPTIVE_THRESH_GAUSSIAN_C,
      Imgproc.THRESH_BINARY,
      blockSize,
      3.0,
    )
    Imgproc.morphologyEx(adaptive, adaptive, Imgproc.MORPH_CLOSE, k3)

    val whitePaperMask = buildNeutralWhitePaperMask(bgr, sw, sh)
    Imgproc.morphologyEx(whitePaperMask, whitePaperMask, Imgproc.MORPH_OPEN, k3)
    Imgproc.morphologyEx(whitePaperMask, whitePaperMask, Imgproc.MORPH_CLOSE, k5)

    val bgrBytes = ByteArray(sw * sh * 3)
    bgr.get(0, 0, bgrBytes)

    val imgArea = (sw * sh).toDouble()
    val scored = ArrayList<Pair<Double, DetectedCardQuad>>()
    val tooSmallCandidates = ArrayList<Pair<Double, DetectedCardQuad>>()

    fun evaluateCandidateQuad(orderedPx: DetectedCardQuad, contourArea: Double) {
      if (!isGalleryQuadGeometryValid(orderedPx)) return
      val qArea = contourArea.coerceAtLeast((quadAvgWidth(orderedPx) * quadAvgHeight(orderedPx)).toDouble())
      val normQuad =
        DetectedCardQuad(
          topLeft = PointF2D((orderedPx.topLeft.x / sw).coerceIn(0f, 1f), (orderedPx.topLeft.y / sh).coerceIn(0f, 1f)),
          topRight = PointF2D((orderedPx.topRight.x / sw).coerceIn(0f, 1f), (orderedPx.topRight.y / sh).coerceIn(0f, 1f)),
          bottomRight = PointF2D((orderedPx.bottomRight.x / sw).coerceIn(0f, 1f), (orderedPx.bottomRight.y / sh).coerceIn(0f, 1f)),
          bottomLeft = PointF2D((orderedPx.bottomLeft.x / sw).coerceIn(0f, 1f), (orderedPx.bottomLeft.y / sh).coerceIn(0f, 1f)),
        )
      val avgW = quadAvgWidth(orderedPx)
      val avgH = quadAvgHeight(orderedPx)
      val ratioLongShort = max(avgW, avgH) / min(avgW, avgH).coerceAtLeast(1f)
      val ratioErr = abs(ratioLongShort - 1.4f)
      val edgeSupport = BlankCardProcessor.measureMultiEdgeBoundarySupport(multiCanny, orderedPx)
      val paperBonus = scoreQuadNeutralWhiteInterior(bgrBytes, sw, sh, orderedPx)
      val areaFrac = qArea / imgArea
      val score =
        10.0 - ratioErr * 5.0 +
          edgeSupport * 4.5 +
          paperBonus * 6.0 +
          min(areaFrac, 0.35) * 3.0

      if (qArea < imgArea * MagicPipelineConstants.GALLERY_MIN_AREA_FRACTION) {
        if (qArea >= imgArea * 0.004 && paperBonus >= 0.3f) tooSmallCandidates.add(score to normQuad)
        return
      }
      if (qArea > imgArea * MagicPipelineConstants.GALLERY_MAX_AREA_FRACTION) return
      scored.add(score to normQuad)
    }

    val binMats =
      listOf(otsu, adaptive, whitePaperMask, bright115, bright150, bright185, closedCanny3, closedCanny5)
    for (binMat in binMats) {
      val contours = ArrayList<MatOfPoint>()
      val hierarchy = Mat()
      Imgproc.findContours(binMat, contours, hierarchy, Imgproc.RETR_LIST, Imgproc.CHAIN_APPROX_SIMPLE)
      hierarchy.release()

      for (cnt in contours) {
        val area = Imgproc.contourArea(cnt)
        if (area < imgArea * 0.004 || area > imgArea * MagicPipelineConstants.GALLERY_MAX_AREA_FRACTION) {
          cnt.release()
          continue
        }
        val ptsArr = cnt.toArray()
        val cnt2f = MatOfPoint2f(*ptsArr)
        val peri = Imgproc.arcLength(cnt2f, true)

        for (eps in doubleArrayOf(0.015, 0.025, 0.040, 0.060)) {
          val approx = MatOfPoint2f()
          Imgproc.approxPolyDP(cnt2f, approx, eps * peri, true)
          if (approx.total() == 4L) {
            val pts = approx.toArray()
            val intMat = MatOfPoint(*pts)
            val convex = Imgproc.isContourConvex(intMat)
            intMat.release()
            if (convex) {
              val ordered = DetectedCardQuad.orderPortraitQuad(pts.map { PointF2D(it.x.toFloat(), it.y.toFloat()) })
              evaluateCandidateQuad(ordered, area)
            }
          }
          approx.release()
        }

        val hullIdx = MatOfInt()
        Imgproc.convexHull(cnt, hullIdx)
        val hullIndices = hullIdx.toArray()
        hullIdx.release()
        cnt.release()

        if (hullIndices.size >= 4) {
          val hullPts = Array(hullIndices.size) { i -> ptsArr[hullIndices[i]] }
          val hullMat = MatOfPoint(*hullPts)
          val hullArea = Imgproc.contourArea(hullMat)
          hullMat.release()
          if (hullArea in (imgArea * 0.004)..(imgArea * MagicPipelineConstants.GALLERY_MAX_AREA_FRACTION)) {
            val hull2f = MatOfPoint2f(*hullPts)
            val hullPeri = Imgproc.arcLength(hull2f, true)
            for (eps in doubleArrayOf(0.018, 0.032, 0.052)) {
              val approx = MatOfPoint2f()
              Imgproc.approxPolyDP(hull2f, approx, eps * hullPeri, true)
              if (approx.total() == 4L) {
                val pts = approx.toArray()
                val ordered = DetectedCardQuad.orderPortraitQuad(pts.map { PointF2D(it.x.toFloat(), it.y.toFloat()) })
                evaluateCandidateQuad(ordered, hullArea)
              }
              approx.release()
            }
            val rotRect = Imgproc.minAreaRect(hull2f)
            val rectArea = rotRect.size.width * rotRect.size.height
            if (rectArea > 1.0 && hullArea / rectArea >= 0.72) {
              val boxPts = Array(4) { Point() }
              rotRect.points(boxPts)
              val ordered = DetectedCardQuad.orderPortraitQuad(boxPts.map { PointF2D(it.x.toFloat(), it.y.toFloat()) })
              evaluateCandidateQuad(ordered, rectArea)
            }
            hull2f.release()
          }
        }
        cnt2f.release()
      }
    }

    k3.release(); k5.release()
    multiCanny.release(); closedCanny3.release(); closedCanny5.release()
    otsu.release(); bright115.release(); bright150.release(); bright185.release()
    adaptive.release(); whitePaperMask.release()
    blurred.release(); gray.release(); bgr.release()

    val deduped = ArrayList<DetectedCardQuad>(10)
    for ((_, q) in scored.sortedByDescending { it.first }) {
      val qCx = (q.topLeft.x + q.topRight.x + q.bottomRight.x + q.bottomLeft.x) * 0.25f
      val qCy = (q.topLeft.y + q.topRight.y + q.bottomRight.y + q.bottomLeft.y) * 0.25f
      val qW = quadAvgWidth(q)
      val dup =
        deduped.any { prev ->
          val pCx = (prev.topLeft.x + prev.topRight.x + prev.bottomRight.x + prev.bottomLeft.x) * 0.25f
          val pCy = (prev.topLeft.y + prev.topRight.y + prev.bottomRight.y + prev.bottomLeft.y) * 0.25f
          val pW = quadAvgWidth(prev)
          hypot(qCx - pCx, qCy - pCy) < 0.045f && abs(qW - pW) < max(qW, pW) * 0.18f
        }
      if (!dup) {
        deduped.add(q)
        if (deduped.size >= 10) break
      }
    }

    val bestTooSmall =
      tooSmallCandidates
        .sortedByDescending { it.first }
        .take(6)
        .firstOrNull { (_, smallQ) -> verifySmallCandidateIsWhiteCard(source, smallQ) }
        ?.second

    return GallerySearchResult(
      candidates = deduped,
      bestGeoQuad = deduped.firstOrNull() ?: bestTooSmall,
      bestTooSmallQuad = bestTooSmall,
      debugNotes = "luma=${"%.1f".format(sceneMeanLuma)},lap=${"%.2f".format(lapStd)},grad=${"%.1f".format(maxGrad)},small=${tooSmallCandidates.size}",
    )
  }

  private fun verifySmallCandidateIsWhiteCard(source: Bitmap, normQuad: DetectedCardQuad): Boolean {
    val roiBounds = BlankCardProcessor.computeRoiBounds(source.width, source.height, normQuad)
    val roiBitmap =
      Bitmap.createBitmap(
        source,
        roiBounds.left,
        roiBounds.top,
        roiBounds.width(),
        roiBounds.height(),
      )
    val roiRgba = Mat(); val roiBgr = Mat()
    Utils.bitmapToMat(roiBitmap, roiRgba)
    roiBitmap.recycle()
    Imgproc.cvtColor(roiRgba, roiBgr, Imgproc.COLOR_RGBA2BGR)
    roiRgba.release()
    return try {
      val localQ = BlankCardProcessor.toRoiQuad(normQuad, roiBounds, source.width, source.height)
      val fw = 90; val fh = 126
      val warped = BlankCardProcessor.warpRoiToFlat(roiBgr, localQ, fw, fh)
      try {
        val bytes = ByteArray(fw * fh * 3)
        warped.get(0, 0, bytes)
        LiveCardAnalyzer.evaluateBlankWhiteFaceBgr(
          flatBgr = bytes,
          fw = fw,
          fh = fh,
          minWhiteLuma = MagicPipelineConstants.GALLERY_MIN_CARD_WHITE_LUMA,
        ).isBlankWhiteCard
      } finally {
        warped.release()
      }
    } finally {
      roiBgr.release()
    }
  }

  private fun buildNeutralWhitePaperMask(bgr: Mat, w: Int, h: Int): Mat {
    val data = ByteArray(w * h * 3)
    bgr.get(0, 0, data)
    val maskBytes = ByteArray(w * h)
    for (i in 0 until w * h) {
      val p = i * 3
      val b = data[p].toInt() and 0xFF
      val g = data[p + 1].toInt() and 0xFF
      val r = data[p + 2].toInt() and 0xFF
      val luma = 0.299 * r + 0.587 * g + 0.114 * b
      val spread = max(r, max(g, b)) - min(r, min(g, b))
      if (luma >= 92.0 && spread <= 40) maskBytes[i] = 255.toByte()
    }
    return Mat(h, w, CvType.CV_8UC1).apply { put(0, 0, maskBytes) }
  }

  private fun scoreQuadNeutralWhiteInterior(
    bgrBytes: ByteArray,
    w: Int,
    h: Int,
    q: DetectedCardQuad,
  ): Float {
    var whiteSamples = 0
    for (iy in 0 until 4) {
      val v = 0.20f + 0.20f * iy
      val lx = q.topLeft.x + (q.bottomLeft.x - q.topLeft.x) * v
      val ly = q.topLeft.y + (q.bottomLeft.y - q.topLeft.y) * v
      val rx = q.topRight.x + (q.bottomRight.x - q.topRight.x) * v
      val ry = q.topRight.y + (q.bottomRight.y - q.topRight.y) * v
      for (ix in 0 until 4) {
        val u = 0.20f + 0.20f * ix
        val px = (lx + (rx - lx) * u).roundToInt().coerceIn(0, w - 1)
        val py = (ly + (ry - ly) * u).roundToInt().coerceIn(0, h - 1)
        val p = (py * w + px) * 3
        val b = bgrBytes[p].toInt() and 0xFF
        val g = bgrBytes[p + 1].toInt() and 0xFF
        val r = bgrBytes[p + 2].toInt() and 0xFF
        val luma = 0.299 * r + 0.587 * g + 0.114 * b
        val spread = max(r, max(g, b)) - min(r, min(g, b))
        if (luma >= MagicPipelineConstants.GALLERY_MIN_CARD_WHITE_LUMA && spread <= 40) {
          whiteSamples++
        }
      }
    }
    return whiteSamples / 16f
  }

  internal fun isGalleryQuadGeometryValid(quad: DetectedCardQuad): Boolean {
    val pts = listOf(quad.topLeft, quad.topRight, quad.bottomRight, quad.bottomLeft)
    var sign = 0
    for (i in 0 until 4) {
      val a = pts[i]
      val b = pts[(i + 1) % 4]
      val c = pts[(i + 2) % 4]
      val cross = (b.x - a.x) * (c.y - b.y) - (b.y - a.y) * (c.x - b.x)
      if (abs(cross) < 1e-4f) return false
      val s = if (cross > 0f) 1 else -1
      if (sign == 0) sign = s else if (sign != s) return false
    }

    for (i in 0 until 4) {
      val prev = pts[(i + 3) % 4]
      val cur = pts[i]
      val next = pts[(i + 1) % 4]
      val v1x = prev.x - cur.x; val v1y = prev.y - cur.y
      val v2x = next.x - cur.x; val v2y = next.y - cur.y
      val l1 = hypot(v1x, v1y); val l2 = hypot(v2x, v2y)
      if (l1 < 12f || l2 < 12f) return false
      val cosA = ((v1x * v2x + v1y * v2y) / (l1 * l2)).coerceIn(-1f, 1f)
      val deg = Math.toDegrees(acos(cosA.toDouble())).toFloat()
      if (
        deg < MagicPipelineConstants.GALLERY_MIN_CORNER_ANGLE_DEG ||
          deg > MagicPipelineConstants.GALLERY_MAX_CORNER_ANGLE_DEG
      ) {
        return false
      }
    }

    val avgW = quadAvgWidth(quad)
    val avgH = quadAvgHeight(quad)
    val shortSide = min(avgW, avgH)
    val longSide = max(avgW, avgH)
    val ratioLongShort = longSide / shortSide.coerceAtLeast(1f)
    if (
      ratioLongShort !in
        MagicPipelineConstants.GALLERY_MIN_LONG_SHORT_RATIO..MagicPipelineConstants.GALLERY_MAX_LONG_SHORT_RATIO
    ) {
      return false
    }

    fun tiltFromAxisDeg(dx: Float, dy: Float): Float {
      val raw = abs(Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat())
      val mod90 = raw % 90f
      return min(mod90, 90f - mod90)
    }
    val topTilt = tiltFromAxisDeg(quad.topRight.x - quad.topLeft.x, quad.topRight.y - quad.topLeft.y)
    val botTilt = tiltFromAxisDeg(quad.bottomRight.x - quad.bottomLeft.x, quad.bottomRight.y - quad.bottomLeft.y)
    val leftTilt = tiltFromAxisDeg(quad.bottomLeft.x - quad.topLeft.x, quad.bottomLeft.y - quad.topLeft.y)
    val rightTilt = tiltFromAxisDeg(quad.bottomRight.x - quad.topRight.x, quad.bottomRight.y - quad.topRight.y)
    return maxOf(topTilt, botTilt, leftTilt, rightTilt) <= MagicPipelineConstants.GALLERY_MAX_TILT_DEGREES
  }

  fun renderQuadDebugOverlay(
    source: Bitmap,
    quad: DetectedCardQuad?,
    stageLabel: String,
  ): Bitmap {
    val maxSide = 1200
    val longest = max(source.width, source.height).coerceAtLeast(1)
    val scale = if (longest > maxSide) maxSide.toFloat() / longest.toFloat() else 1f
    val dw = (source.width * scale).roundToInt().coerceAtLeast(64)
    val dh = (source.height * scale).roundToInt().coerceAtLeast(64)
    val scaled =
      if (scale < 1f) source.scale(dw, dh)
      else source.copy(Bitmap.Config.ARGB_8888, true)
    val out =
      if (scaled.config == Bitmap.Config.ARGB_8888 && scaled.isMutable) scaled
      else scaled.copy(Bitmap.Config.ARGB_8888, true).also { if (scaled !== source) scaled.recycle() }

    val canvas = Canvas(out)
    if (quad != null) {
      val linePaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
          color = Color.GREEN
          style = Paint.Style.STROKE
          strokeWidth = (max(dw, dh) * 0.006f).coerceIn(3f, 9f)
        }
      val cornerPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
          color = Color.YELLOW
          style = Paint.Style.FILL
        }
      val pts = listOf(quad.topLeft, quad.topRight, quad.bottomRight, quad.bottomLeft)
      val path = Path()
      pts.forEachIndexed { idx, pt ->
        val px = pt.x * dw
        val py = pt.y * dh
        if (idx == 0) path.moveTo(px, py) else path.lineTo(px, py)
        canvas.drawCircle(px, py, (max(dw, dh) * 0.01f).coerceIn(6f, 16f), cornerPaint)
      }
      path.close()
      canvas.drawPath(path, linePaint)
    }

    val textPaint =
      Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = (dh * 0.028f).coerceIn(20f, 36f)
        setShadowLayer(4f, 1f, 1f, Color.BLACK)
      }
    canvas.drawText(stageLabel.take(64), 18f, (dh * 0.05f).coerceAtLeast(32f), textPaint)
    return out
  }

  internal fun quadAvgWidth(q: DetectedCardQuad): Float =
    (hypot(q.topRight.x - q.topLeft.x, q.topRight.y - q.topLeft.y) +
      hypot(q.bottomRight.x - q.bottomLeft.x, q.bottomRight.y - q.bottomLeft.y)) * 0.5f

  internal fun quadAvgHeight(q: DetectedCardQuad): Float =
    (hypot(q.bottomLeft.x - q.topLeft.x, q.bottomLeft.y - q.topLeft.y) +
      hypot(q.bottomRight.x - q.topRight.x, q.bottomRight.y - q.topRight.y)) * 0.5f
}
