package com.example.magic

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import com.example.model.DetectedCardQuad
import com.example.model.PlayingCard
import com.example.model.PointF2D
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Rect
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import org.opencv.photo.Photo

/**
 * Specialized Ace of Diamonds pipeline:
 * 1) Refine 4 card corners around the 5:7 guide frame using OpenCV (contour + approxPolyDP),
 *    falling back to the exact guide frame if not confident, and warp to 750x1050.
 * 2) Verify Ace of Diamonds (red ink in top-left index, bottom-right index, center diamond;
 *    rotate 180 deg if upside down; fail if not Ace of Diamonds).
 * 3) Erase ONLY the old red ink in the 3 known areas via HSV/Lab mask + 2-3px dilation +
 *    inpainting + smooth Gaussian fill + original paper noise restoration.
 * 4) Crop Bicycle asset border/rounded corners, normalize cardstock to white, place with real
 *    margins on flat 5:7 canvas, match photo blur/contrast/color-temp/noise, and multiply blend:
 *    result = paper_illumination_map * new_ink_layer.
 * 5) Warp back with inverse homography + 1-2px feathered interior mask keeping real card edge,
 *    corners, thickness, shadows, and background 100% original.
 * 6) Composite MediaPipe segmented fingers/thumb on top while preserving finger shadows on paper.
 */
object AceOfDiamondsProcessor {

  const val FLAT_W = 750
  const val FLAT_H = 1050

  data class VerifiedAceTarget(
    val quad: DetectedCardQuad,
    val refinedFromContour: Boolean,
  )

  fun locateAndVerify(
    source: Bitmap,
    guideQuad: DetectedCardQuad,
  ): VerifiedAceTarget? {
    if (!OpenCvInitializer.ensureLoaded()) return null

    val srcRgba = Mat()
    val srcBgr = Mat()
    Utils.bitmapToMat(source, srcRgba)
    Imgproc.cvtColor(srcRgba, srcBgr, Imgproc.COLOR_RGBA2BGR)
    srcRgba.release()

    try {
      val refinedQuad = refineCardQuadWithOpenCv(srcBgr, guideQuad)
      val activeQuad = refinedQuad ?: guideQuad

      val warped = warpToFlat5x7(srcBgr, activeQuad)
      try {
        val verification = verifyAceOfDiamonds(warped)
        if (!verification.isValid) {
          // Retry with exact guide frame if contour refinement happened to shift off-card
          if (refinedQuad != null) {
            val fallbackWarped = warpToFlat5x7(srcBgr, guideQuad)
            try {
              val fallbackVerify = verifyAceOfDiamonds(fallbackWarped)
              if (fallbackVerify.isValid) {
                val finalQuad =
                  if (fallbackVerify.needsRotate180) rotateQuad180(guideQuad) else guideQuad
                return VerifiedAceTarget(quad = finalQuad, refinedFromContour = false)
              }
            } finally {
              fallbackWarped.release()
            }
          }
          return null
        }

        val finalQuad =
          if (verification.needsRotate180) rotateQuad180(activeQuad) else activeQuad
        return VerifiedAceTarget(quad = finalQuad, refinedFromContour = refinedQuad != null)
      } finally {
        warped.release()
      }
    } finally {
      srcBgr.release()
    }
  }

  fun renderReplacement(
    context: Context,
    source: Bitmap,
    target: VerifiedAceTarget,
    chosenCard: PlayingCard,
  ): Bitmap {
    if (!OpenCvInitializer.ensureLoaded()) {
      return source.copy(Bitmap.Config.ARGB_8888, true)
    }

    val srcRgba = Mat()
    val srcBgr = Mat()
    Utils.bitmapToMat(source, srcRgba)
    Imgproc.cvtColor(srcRgba, srcBgr, Imgproc.COLOR_RGBA2BGR)
    srcRgba.release()

    // 6a) Pre-segment fingers/thumb via MediaPipe so ink-erasure ignores overlapping skin
    val handMask = MediaPipeHandSegmenter.segmentHandOverQuad(context, source, target.quad)

    // 1) Warp original card to flat 750x1050 using exact verified homography
    val srcQuadMat = quadToMatOfPoint2f(target.quad, source.width, source.height)
    val flatDstMat =
      MatOfPoint2f(
        Point(0.0, 0.0),
        Point(FLAT_W.toDouble(), 0.0),
        Point(FLAT_W.toDouble(), FLAT_H.toDouble()),
        Point(0.0, FLAT_H.toDouble()),
      )
    val homography = Imgproc.getPerspectiveTransform(srcQuadMat, flatDstMat)
    val invHomography = Imgproc.getPerspectiveTransform(flatDstMat, srcQuadMat)

    val flatBgr = Mat()
    Imgproc.warpPerspective(
      srcBgr,
      flatBgr,
      homography,
      Size(FLAT_W.toDouble(), FLAT_H.toDouble()),
      Imgproc.INTER_LINEAR,
      Core.BORDER_REPLICATE,
    )

    // Project hand mask into flat card space to protect overlapping fingers from ink erasure
    val flatHandProtect = Mat.zeros(FLAT_H, FLAT_W, CvType.CV_8UC1)
    if (handMask != null) {
      val fullHand = Mat.zeros(source.height, source.width, CvType.CV_8UC1)
      val roiMaskRgba = Mat()
      Utils.bitmapToMat(handMask.maskBitmap, roiMaskRgba)
      val ch = ArrayList<Mat>(4)
      Core.split(roiMaskRgba, ch)
      if (ch.size >= 4) {
        val dstSub =
          fullHand.submat(
            handMask.cropRect.top,
            handMask.cropRect.bottom,
            handMask.cropRect.left,
            handMask.cropRect.right,
          )
        ch[3].copyTo(dstSub)
        dstSub.release()
      }
      ch.forEach { it.release() }
      roiMaskRgba.release()

      Imgproc.warpPerspective(
        fullHand,
        flatHandProtect,
        homography,
        Size(FLAT_W.toDouble(), FLAT_H.toDouble()),
        Imgproc.INTER_NEAREST,
        Core.BORDER_CONSTANT,
      )
      fullHand.release()
    }

    // 3) Erase old Ace of Diamonds red ink in the 3 known areas & rebuild paper illumination map
    val paperIlluminationMap = eraseAceRedInkAndRestorePaper(flatBgr, flatHandProtect)
    val sceneStats = measureFlatCardSceneStats(paperIlluminationMap)
    flatBgr.release()
    flatHandProtect.release()

    // 4) Load Bicycle card, crop white border/corners, build ink layer, match photo & multiply blend
    val rawCard = CardAssetLoader.loadCardBitmap(context, chosenCard)
    val newInkLayer = buildMatchedNewInkLayer(rawCard, sceneStats)
    rawCard.recycle()

    val compositedFlat = multiplyInkOntoPaper(paperIlluminationMap, newInkLayer, sceneStats.noiseSigma)
    paperIlluminationMap.release()
    newInkLayer.release()

    // 5) Warp composited interior back with inverse homography + 1-2px feathered interior mask
    val interiorMask = buildFeatheredInteriorMask(FLAT_W, FLAT_H)
    val warpedFlat = Mat.zeros(source.height, source.width, CvType.CV_8UC3)
    val warpedMask = Mat.zeros(source.height, source.width, CvType.CV_8UC1)

    Imgproc.warpPerspective(
      compositedFlat,
      warpedFlat,
      invHomography,
      Size(source.width.toDouble(), source.height.toDouble()),
      Imgproc.INTER_LINEAR,
      Core.BORDER_CONSTANT,
    )
    Imgproc.warpPerspective(
      interiorMask,
      warpedMask,
      invHomography,
      Size(source.width.toDouble(), source.height.toDouble()),
      Imgproc.INTER_LINEAR,
      Core.BORDER_CONSTANT,
    )

    compositedFlat.release()
    interiorMask.release()
    srcQuadMat.release()
    flatDstMat.release()
    homography.release()
    invHomography.release()

    val blendedBgr = alphaBlendMats(srcBgr, warpedFlat, warpedMask)
    srcBgr.release()
    warpedFlat.release()
    warpedMask.release()

    val outRgba = Mat()
    Imgproc.cvtColor(blendedBgr, outRgba, Imgproc.COLOR_BGR2RGBA)
    blendedBgr.release()

    val outBitmap = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
    Utils.matToBitmap(outRgba, outBitmap)
    outRgba.release()

    // 6b) Composite MediaPipe segmented fingers & thumb cleanly on top (keeping finger shadows on card)
    if (handMask != null) {
      try {
        val canvas = Canvas(outBitmap)
        val r = handMask.cropRect
        val origCrop = Bitmap.createBitmap(source, r.left, r.top, r.width(), r.height())
        val maskedHand = Bitmap.createBitmap(r.width(), r.height(), Bitmap.Config.ARGB_8888)
        val hc = Canvas(maskedHand)
        hc.drawBitmap(origCrop, 0f, 0f, null)
        origCrop.recycle()

        val dstInPaint =
          Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
          }
        hc.drawBitmap(handMask.maskBitmap, 0f, 0f, dstInPaint)

        val drawPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(maskedHand, r.left.toFloat(), r.top.toFloat(), drawPaint)
        maskedHand.recycle()
      } finally {
        handMask.maskBitmap.recycle()
      }
    }

    return outBitmap
  }

  /**
   * Step 1: Refine card corners near the guide frame using OpenCV contour + approxPolyDP.
   * Returns null if no confident 4-corner 5:7 card contour is found (caller falls back to guideQuad).
   */
  private fun refineCardQuadWithOpenCv(
    srcBgr: Mat,
    guideQuad: DetectedCardQuad,
  ): DetectedCardQuad? {
    val imgW = srcBgr.cols()
    val imgH = srcBgr.rows()

    val gxMin = min(guideQuad.topLeft.x, guideQuad.bottomLeft.x) * imgW
    val gxMax = max(guideQuad.topRight.x, guideQuad.bottomRight.x) * imgW
    val gyMin = min(guideQuad.topLeft.y, guideQuad.topRight.y) * imgH
    val gyMax = max(guideQuad.bottomLeft.y, guideQuad.bottomRight.y) * imgH
    val gW = (gxMax - gxMin).coerceAtLeast(24f)
    val gH = (gyMax - gyMin).coerceAtLeast(24f)
    val gArea = gW * gH
    val gCx = (gxMin + gxMax) * 0.5f
    val gCy = (gyMin + gyMax) * 0.5f

    // Search in a small window around the guide frame
    val padX = gW * 0.28f
    val padY = gH * 0.22f
    val rx = (gxMin - padX).roundToInt().coerceIn(0, imgW - 2)
    val ry = (gyMin - padY).roundToInt().coerceIn(0, imgH - 2)
    val rx2 = (gxMax + padX).roundToInt().coerceIn(rx + 16, imgW)
    val ry2 = (gyMax + padY).roundToInt().coerceIn(ry + 16, imgH)

    val roi = srcBgr.submat(ry, ry2, rx, rx2)
    val gray = Mat()
    val blurred = Mat()
    val edges = Mat()
    val otsu = Mat()
    val combined = Mat()

    Imgproc.cvtColor(roi, gray, Imgproc.COLOR_BGR2GRAY)
    Imgproc.GaussianBlur(gray, blurred, Size(5.0, 5.0), 0.0)
    Imgproc.Canny(blurred, edges, 45.0, 140.0)
    Imgproc.threshold(blurred, otsu, 0.0, 255.0, Imgproc.THRESH_BINARY + Imgproc.THRESH_OTSU)

    val closeK = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(3.0, 3.0))
    Imgproc.dilate(edges, edges, closeK)
    Imgproc.morphologyEx(otsu, otsu, Imgproc.MORPH_CLOSE, closeK)
    closeK.release()

    val candidates = ArrayList<Pair<Double, DetectedCardQuad>>()

    for (binMat in listOf(otsu, edges)) {
      val contours = ArrayList<MatOfPoint>()
      val hierarchy = Mat()
      Imgproc.findContours(binMat, contours, hierarchy, Imgproc.RETR_LIST, Imgproc.CHAIN_APPROX_SIMPLE)
      hierarchy.release()

      for (cnt in contours) {
        val area = Imgproc.contourArea(cnt)
        if (area < gArea * 0.40 || area > gArea * 1.65) {
          cnt.release()
          continue
        }
        val cnt2f = MatOfPoint2f(*cnt.toArray())
        cnt.release()
        val peri = Imgproc.arcLength(cnt2f, true)

        for (epsFactor in doubleArrayOf(0.02, 0.03)) {
          val approx = MatOfPoint2f()
          Imgproc.approxPolyDP(cnt2f, approx, epsFactor * peri, true)
          if (approx.total() == 4L) {
            val pts = approx.toArray()
            val intMat = MatOfPoint(*pts)
            val isConvex = Imgproc.isContourConvex(intMat)
            intMat.release()

            if (isConvex) {
              val ordered = orderPortraitQuad(pts.map { PointF2D((it.x + rx).toFloat(), (it.y + ry).toFloat()) })
              val avgW =
                (hypot(ordered.topRight.x - ordered.topLeft.x, ordered.topRight.y - ordered.topLeft.y) +
                  hypot(ordered.bottomRight.x - ordered.bottomLeft.x, ordered.bottomRight.y - ordered.bottomLeft.y)) * 0.5f
              val avgH =
                (hypot(ordered.bottomLeft.x - ordered.topLeft.x, ordered.bottomLeft.y - ordered.topLeft.y) +
                  hypot(ordered.bottomRight.x - ordered.topRight.x, ordered.bottomRight.y - ordered.topRight.y)) * 0.5f
              val ratio = avgW / avgH.coerceAtLeast(1f)
              val qCx = (ordered.topLeft.x + ordered.topRight.x + ordered.bottomRight.x + ordered.bottomLeft.x) * 0.25f
              val qCy = (ordered.topLeft.y + ordered.topRight.y + ordered.bottomRight.y + ordered.bottomLeft.y) * 0.25f
              val centerDist = hypot(qCx - gCx, qCy - gCy)

              // Confident match: 5:7 compatible ratio, similar size, centered inside search box
              if (ratio in 0.56f..0.86f && centerDist < max(gW, gH) * 0.20f) {
                val ratioPenalty = abs(ratio - DetectedCardQuad.CARD_ASPECT_RATIO) * 4.0
                val sizeDiff = abs(area - gArea) / gArea
                val distPenalty = centerDist / max(gW, gH)
                val score = 10.0 - ratioPenalty - sizeDiff * 1.6 - distPenalty * 3.0
                val normQuad =
                  DetectedCardQuad(
                    topLeft = PointF2D((ordered.topLeft.x / imgW).coerceIn(0f, 1f), (ordered.topLeft.y / imgH).coerceIn(0f, 1f)),
                    topRight = PointF2D((ordered.topRight.x / imgW).coerceIn(0f, 1f), (ordered.topRight.y / imgH).coerceIn(0f, 1f)),
                    bottomRight = PointF2D((ordered.bottomRight.x / imgW).coerceIn(0f, 1f), (ordered.bottomRight.y / imgH).coerceIn(0f, 1f)),
                    bottomLeft = PointF2D((ordered.bottomLeft.x / imgW).coerceIn(0f, 1f), (ordered.bottomLeft.y / imgH).coerceIn(0f, 1f)),
                  )
                candidates.add(score to normQuad)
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
    combined.release()

    return candidates.maxByOrNull { it.first }?.second
  }

  private fun warpToFlat5x7(srcBgr: Mat, quad: DetectedCardQuad): Mat {
    val srcMat = quadToMatOfPoint2f(quad, srcBgr.cols(), srcBgr.rows())
    val dstMat =
      MatOfPoint2f(
        Point(0.0, 0.0),
        Point(FLAT_W.toDouble(), 0.0),
        Point(FLAT_W.toDouble(), FLAT_H.toDouble()),
        Point(0.0, FLAT_H.toDouble()),
      )
    val h = Imgproc.getPerspectiveTransform(srcMat, dstMat)
    val flat = Mat()
    Imgproc.warpPerspective(
      srcBgr,
      flat,
      h,
      Size(FLAT_W.toDouble(), FLAT_H.toDouble()),
      Imgproc.INTER_LINEAR,
      Core.BORDER_REPLICATE,
    )
    srcMat.release()
    dstMat.release()
    h.release()
    return flat
  }

  private data class VerificationOutcome(
    val isValid: Boolean,
    val needsRotate180: Boolean,
  )

  /**
   * Step 2: Verifies that the flat 750x1050 card is the Ace of Diamonds with red ink in:
   * - Top-left index ("A" + small diamond)
   * - Bottom-right index (180-deg rotated "A" + small diamond)
   * - Center large red diamond
   * Also checks if the card is upside down (rotates 180 deg if so).
   */
  private fun verifyAceOfDiamonds(flatBgr: Mat): VerificationOutcome {
    val hsv = Mat()
    val lab = Mat()
    Imgproc.cvtColor(flatBgr, hsv, Imgproc.COLOR_BGR2HSV)
    Imgproc.cvtColor(flatBgr, lab, Imgproc.COLOR_BGR2Lab)

    val redMask = buildRedInkMask(hsv, lab, strict = true)

    // Verify white paper cardstock exists inside the card interior
    val interiorLab = lab.submat(Rect(90, 110, 570, 830))
    val labChannels = ArrayList<Mat>(3)
    Core.split(interiorLab, labChannels)
    val meanLuma = Core.mean(labChannels[0]).`val`[0]
    labChannels.forEach { it.release() }
    interiorLab.release()

    if (meanLuma < 85.0) {
      redMask.release()
      hsv.release()
      lab.release()
      return VerificationOutcome(isValid = false, needsRotate180 = false)
    }

    val tlRect = Rect(10, 18, 165, 260)
    val brRect = Rect(FLAT_W - 175, FLAT_H - 278, 165, 260)
    val centerRect = Rect(220, 325, 310, 400)
    val centerCoreRect = Rect(290, 420, 170, 210)

    val tlSub = redMask.submat(tlRect)
    val brSub = redMask.submat(brRect)
    val centerSub = redMask.submat(centerRect)
    val centerCoreSub = redMask.submat(centerCoreRect)

    val tlRatio = Core.countNonZero(tlSub).toDouble() / (tlRect.width * tlRect.height)
    val brRatio = Core.countNonZero(brSub).toDouble() / (brRect.width * brRect.height)
    val centerRatio = Core.countNonZero(centerSub).toDouble() / (centerRect.width * centerRect.height)
    val centerCoreRatio = Core.countNonZero(centerCoreSub).toDouble() / (centerCoreRect.width * centerCoreRect.height)

    // Check non-AD card areas (top-right, bottom-left, top-center, bottom-center) do not contain
    // vivid saturated card pips (ignoring muted warm skin tones from fingers near corners)
    val vividRedA = Mat()
    val vividRedB = Mat()
    val vividHsvRed = Mat()
    val vividLabRed = Mat()
    val vividCardRed = Mat()
    Core.inRange(hsv, Scalar(0.0, 92.0, 42.0), Scalar(14.0, 255.0, 255.0), vividRedA)
    Core.inRange(hsv, Scalar(165.0, 92.0, 42.0), Scalar(180.0, 255.0, 255.0), vividRedB)
    Core.bitwise_or(vividRedA, vividRedB, vividHsvRed)
    vividRedA.release()
    vividRedB.release()
    Core.inRange(lab, Scalar(25.0, 148.0, 115.0), Scalar(250.0, 255.0, 225.0), vividLabRed)
    Core.bitwise_and(vividHsvRed, vividLabRed, vividCardRed)
    vividHsvRed.release()
    vividLabRed.release()

    val emptyZones =
      listOf(
        Rect(FLAT_W - 170, 25, 145, 220), // Top-Right
        Rect(25, FLAT_H - 245, 145, 220), // Bottom-Left
        Rect(245, 70, 260, 185), // Top-Center
        Rect(245, FLAT_H - 255, 260, 185), // Bottom-Center
      )
    val gray = Mat()
    Imgproc.cvtColor(flatBgr, gray, Imgproc.COLOR_BGR2GRAY)
    var hasExtraCardPips = false
    for (ez in emptyZones) {
      val ezRed = vividCardRed.submat(ez)
      val ezRedRatio = Core.countNonZero(ezRed).toDouble() / (ez.width * ez.height)
      ezRed.release()
      if (ezRedRatio > 0.040) {
        hasExtraCardPips = true
        break
      }
      // Also check for dark black ink pips (Spades / Clubs)
      val ezGray = gray.submat(ez)
      val blackInk = Mat()
      Imgproc.threshold(ezGray, blackInk, 72.0, 255.0, Imgproc.THRESH_BINARY_INV)
      val ezBlackRatio = Core.countNonZero(blackInk).toDouble() / (ez.width * ez.height)
      blackInk.release()
      ezGray.release()
      if (ezBlackRatio > 0.065) {
        hasExtraCardPips = true
        break
      }
    }
    vividCardRed.release()
    gray.release()

    val hasThreeExpectedPlaces =
      tlRatio >= 0.004 &&
        brRatio >= 0.004 &&
        centerRatio in 0.015..0.42 &&
        centerCoreRatio >= 0.040 &&
        !hasExtraCardPips

    if (!hasThreeExpectedPlaces) {
      tlSub.release()
      brSub.release()
      centerSub.release()
      centerCoreSub.release()
      redMask.release()
      hsv.release()
      lab.release()
      return VerificationOutcome(isValid = false, needsRotate180 = false)
    }

    // Check upright vs 180-deg inverted orientation using the "A" glyph shape in top-left index:
    // Find largest upper-corner red contour ("A") inside TL (y in 24..165) and compare top vs bottom mass.
    // Upright "A" is narrow at the top apex and wider at the crossbar/legs in the lower half.
    val needsRotate180 = isAceIndexInverted180(tlSub)

    tlSub.release()
    brSub.release()
    centerSub.release()
    centerCoreSub.release()
    redMask.release()
    hsv.release()
    lab.release()

    return VerificationOutcome(isValid = true, needsRotate180 = needsRotate180)
  }

  private fun isAceIndexInverted180(tlRedMask: Mat): Boolean {
    // Upper ~58% of TL index box contains the "A" glyph (165x260 -> rows 0..150)
    val letterH = (tlRedMask.rows() * 0.58).roundToInt().coerceIn(20, tlRedMask.rows())
    val letterRoi = tlRedMask.submat(Rect(0, 0, tlRedMask.cols(), letterH))
    val letterClone = letterRoi.clone()
    val contours = ArrayList<MatOfPoint>()
    val hierarchy = Mat()
    Imgproc.findContours(letterClone, contours, hierarchy, Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)
    letterClone.release()
    hierarchy.release()

    val bestBox =
      contours
        .map { c ->
          val r = Imgproc.boundingRect(c)
          c.release()
          r
        }
        .filter { it.width >= 8 && it.height >= 14 }
        .maxByOrNull { it.width * it.height }

    if (bestBox == null) {
      letterRoi.release()
      return false
    }

    val thirdH = (bestBox.height / 3).coerceAtLeast(3)
    val topSlice = letterRoi.submat(Rect(bestBox.x, bestBox.y, bestBox.width, thirdH))
    val botSlice = letterRoi.submat(Rect(bestBox.x, bestBox.y + bestBox.height - thirdH, bestBox.width, thirdH))
    val topPixels = Core.countNonZero(topSlice)
    val botPixels = Core.countNonZero(botSlice)
    topSlice.release()
    botSlice.release()
    letterRoi.release()

    // Inverted "A" has its wide crossbar/two legs in top third and narrow apex in bottom third
    return topPixels > botPixels * 1.45
  }

  /**
   * Step 3: Build a red mask (HSV + Lab) strictly inside the 3 Ace of Diamonds ink zones,
   * dilate by 2-3 px for anti-aliased edges, inpaint from surrounding white paper, apply
   * smooth Gaussian fill, and restore the original paper grain inside the erased regions.
   */
  private fun eraseAceRedInkAndRestorePaper(
    flatBgr: Mat,
    flatHandProtect: Mat,
  ): Mat {
    val hsv = Mat()
    val lab = Mat()
    Imgproc.cvtColor(flatBgr, hsv, Imgproc.COLOR_BGR2HSV)
    Imgproc.cvtColor(flatBgr, lab, Imgproc.COLOR_BGR2Lab)

    val coreRed = buildRedInkMask(hsv, lab, strict = true)
    val fringeRed = buildRedInkMask(hsv, lab, strict = false)

    // Limit mask strictly to the 3 known Ace of Diamonds ink zones
    val zoneMask = Mat.zeros(FLAT_H, FLAT_W, CvType.CV_8UC1)
    val zones =
      listOf(
        Rect(8, 14, 174, 274), // Top-Left index ("A" + diamond)
        Rect(FLAT_W - 182, FLAT_H - 288, 174, 274), // Bottom-Right index
        Rect(212, 316, 326, 418), // Center large diamond
      )
    for (z in zones) {
      Imgproc.rectangle(zoneMask, Point(z.x.toDouble(), z.y.toDouble()), Point((z.x + z.width).toDouble(), (z.y + z.height).toDouble()), Scalar(255.0), -1)
    }

    // Hysteresis: dilate core red slightly inside zones and intersect with wider fringe red
    val coreDilated = Mat()
    val kCore = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(5.0, 5.0))
    Imgproc.dilate(coreRed, coreDilated, kCore)
    kCore.release()

    val combinedRed = Mat()
    Core.bitwise_and(coreDilated, fringeRed, combinedRed)
    Core.bitwise_or(combinedRed, coreRed, combinedRed)
    Core.bitwise_and(combinedRed, zoneMask, combinedRed)

    // Protect any pixels belonging to overlapping fingers
    val nonHandMask = Mat()
    Core.bitwise_not(flatHandProtect, nonHandMask)
    Core.bitwise_and(combinedRed, nonHandMask, combinedRed)

    // Dilate by 2-3 px to cover anti-aliased edge halos completely
    val eraseMask = Mat()
    val kDilate = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(7.0, 7.0)) // 3px radius
    Imgproc.dilate(combinedRed, eraseMask, kDilate)
    kDilate.release()
    Core.bitwise_and(eraseMask, zoneMask, eraseMask)
    Core.bitwise_and(eraseMask, nonHandMask, eraseMask)

    coreRed.release()
    fringeRed.release()
    coreDilated.release()
    combinedRed.release()
    zoneMask.release()
    nonHandMask.release()
    hsv.release()
    lab.release()

    // 1. Inpaint erased ink from surrounding white cardstock
    val inpainted = Mat()
    Photo.inpaint(flatBgr, eraseMask, inpainted, 5.0, Photo.INPAINT_TELEA)

    // 2. Smooth Gaussian fill blended over inpainted patches
    val smoothPaper = Mat()
    Imgproc.GaussianBlur(inpainted, smoothPaper, Size(21.0, 21.0), 0.0)
    val smoothBlend = Mat()
    Core.addWeighted(inpainted, 0.58, smoothPaper, 0.42, 0.0, smoothBlend)

    // 3. Measure original paper high-frequency grain from clean unmasked white cardstock
    val paperLowPass = Mat()
    Imgproc.GaussianBlur(flatBgr, paperLowPass, Size(9.0, 9.0), 0.0)
    val paperDiff = Mat()
    Core.subtract(flatBgr, paperLowPass, paperDiff, Mat(), CvType.CV_16SC3)

    // Sample std-dev across clean paper strip near center-top/bottom
    val cleanMask = Mat()
    Core.bitwise_not(eraseMask, cleanMask)
    val meanStdDevMean = org.opencv.core.MatOfDouble()
    val meanStdDevStd = org.opencv.core.MatOfDouble()
    Core.meanStdDev(paperDiff, meanStdDevMean, meanStdDevStd, cleanMask)
    val noiseSigma = meanStdDevStd.toArray().average().coerceIn(2.0, 9.0)
    meanStdDevMean.release()
    meanStdDevStd.release()
    paperLowPass.release()
    paperDiff.release()
    cleanMask.release()

    // Synthesize realistic matching paper grain & add it back ONLY inside erased ink areas
    val noiseMat = Mat(FLAT_H, FLAT_W, CvType.CV_16SC3)
    Core.randn(noiseMat, 0.0, noiseSigma)
    val smooth16 = Mat()
    smoothBlend.convertTo(smooth16, CvType.CV_16SC3)
    Core.add(smooth16, noiseMat, smooth16)
    val noisyFill = Mat()
    smooth16.convertTo(noisyFill, CvType.CV_8UC3)

    noiseMat.release()
    smooth16.release()
    smoothPaper.release()
    smoothBlend.release()
    inpainted.release()

    // Feather eraseMask 1.5px and composite cleaned noisy paper back onto flatBgr
    val featherMask = Mat()
    Imgproc.GaussianBlur(eraseMask, featherMask, Size(5.0, 5.0), 1.3)
    eraseMask.release()

    val resultPaper = alphaBlendMats(flatBgr, noisyFill, featherMask)
    noisyFill.release()
    featherMask.release()

    return resultPaper
  }

  private fun buildRedInkMask(hsv: Mat, lab: Mat, strict: Boolean): Mat {
    val satMin = if (strict) 46.0 else 28.0
    val valMin = if (strict) 40.0 else 36.0
    val labAMin = if (strict) 138.0 else 132.0

    val redA = Mat()
    val redB = Mat()
    val hsvRed = Mat()
    Core.inRange(hsv, Scalar(0.0, satMin, valMin), Scalar(17.0, 255.0, 255.0), redA)
    Core.inRange(hsv, Scalar(161.0, satMin, valMin), Scalar(180.0, 255.0, 255.0), redB)
    Core.bitwise_or(redA, redB, hsvRed)
    redA.release()
    redB.release()

    val labRed = Mat()
    Core.inRange(lab, Scalar(25.0, labAMin, 105.0), Scalar(252.0, 255.0, 228.0), labRed)

    val out = Mat()
    Core.bitwise_and(hsvRed, labRed, out)
    hsvRed.release()
    labRed.release()
    return out
  }

  private data class FlatCardSceneStats(
    val paperB: Double,
    val paperG: Double,
    val paperR: Double,
    val shadowFloor: Double,
    val blurSigma: Double,
    val noiseSigma: Double,
  )

  private fun measureFlatCardSceneStats(paperFlatBgr: Mat): FlatCardSceneStats {
    val interior = paperFlatBgr.submat(Rect(80, 100, FLAT_W - 160, FLAT_H - 200))
    val mean = Core.mean(interior).`val`

    val gray = Mat()
    Imgproc.cvtColor(interior, gray, Imgproc.COLOR_BGR2GRAY)
    val lap = Mat()
    Imgproc.Laplacian(gray, lap, CvType.CV_64F)
    val lapMean = org.opencv.core.MatOfDouble()
    val lapStd = org.opencv.core.MatOfDouble()
    Core.meanStdDev(lap, lapMean, lapStd)
    val lapVar = lapStd.get(0, 0)[0]

    val lowPass = Mat()
    val diff = Mat()
    Imgproc.GaussianBlur(gray, lowPass, Size(9.0, 9.0), 0.0)
    Core.subtract(gray, lowPass, diff, Mat(), CvType.CV_16SC1)
    val nMean = org.opencv.core.MatOfDouble()
    val nStd = org.opencv.core.MatOfDouble()
    Core.meanStdDev(diff, nMean, nStd)
    val noiseSigma = nStd.get(0, 0)[0].coerceIn(1.5, 8.0)
    lowPass.release()
    diff.release()
    nMean.release()
    nStd.release()

    val minMax = Core.minMaxLoc(gray)
    val shadowFloor = minMax.minVal.coerceIn(14.0, 62.0)

    val blurSigma =
      when {
        lapVar < 7.0 -> 0.95
        lapVar < 13.0 -> 0.72
        else -> 0.55
      }

    lap.release()
    lapMean.release()
    lapStd.release()
    gray.release()
    interior.release()

    return FlatCardSceneStats(
      paperB = mean[0].coerceIn(60.0, 250.0),
      paperG = mean[1].coerceIn(60.0, 250.0),
      paperR = mean[2].coerceIn(60.0, 250.0),
      shadowFloor = shadowFloor,
      blurSigma = blurSigma,
      noiseSigma = noiseSigma,
    )
  }

  /**
   * Step 4: Load chosen Bicycle card, crop white border & rounded corners so ONLY printed content
   * remains, normalize cardstock to pure white (255,255,255), place on a 750x1050 flat card with
   * real card margins, and match photo blur, contrast, black floor, color temp & subtle noise.
   */
  private fun buildMatchedNewInkLayer(
    rawCard: Bitmap,
    sceneStats: FlatCardSceneStats,
  ): Mat {
    val rgba = Mat()
    val bgr = Mat()
    Utils.bitmapToMat(rawCard, rgba)
    Imgproc.cvtColor(rgba, bgr, Imgproc.COLOR_RGBA2BGR)
    rgba.release()

    // Crop outer edge & rounded corners (~3.6% horizontal, ~3.2% vertical) leaving printed area only
    val cropX = (bgr.cols() * 0.036).roundToInt().coerceAtLeast(2)
    val cropY = (bgr.rows() * 0.032).roundToInt().coerceAtLeast(2)
    val cropW = (bgr.cols() - 2 * cropX).coerceAtLeast(16)
    val cropH = (bgr.rows() - 2 * cropY).coerceAtLeast(16)
    val printedCrop = bgr.submat(Rect(cropX, cropY, cropW, cropH)).clone()
    bgr.release()

    // Place onto flat 750x1050 pure white card preserving exact aspect ratio (never stretching)
    val marginX = (FLAT_W * 0.036).roundToInt() // ~27px
    val marginY = (FLAT_H * 0.032).roundToInt() // ~34px
    val maxBoxW = FLAT_W - marginX * 2
    val maxBoxH = FLAT_H - marginY * 2
    val cropAspect = cropW.toDouble() / cropH.toDouble().coerceAtLeast(1.0)
    val dstW: Int
    val dstH: Int
    if (maxBoxW.toDouble() / maxBoxH.toDouble() <= cropAspect) {
      dstW = maxBoxW
      dstH = (dstW / cropAspect).roundToInt().coerceAtMost(maxBoxH)
    } else {
      dstH = maxBoxH
      dstW = (dstH * cropAspect).roundToInt().coerceAtMost(maxBoxW)
    }

    val resizedPrinted = Mat()
    Imgproc.resize(printedCrop, resizedPrinted, Size(dstW.toDouble(), dstH.toDouble()), 0.0, 0.0, Imgproc.INTER_CUBIC)
    printedCrop.release()

    // Normalize asset cardstock background pixels to pure (255, 255, 255) for clean multiply blend
    val stockBgr = estimateCardStockColor(resizedPrinted)
    val normFloat = Mat()
    resizedPrinted.convertTo(normFloat, CvType.CV_32FC3)
    resizedPrinted.release()

    val nPixels = normFloat.rows() * normFloat.cols()
    val buf = FloatArray(nPixels * 3)
    normFloat.get(0, 0, buf)

    val gainB = (255f / stockBgr[0].coerceAtLeast(120f))
    val gainG = (255f / stockBgr[1].coerceAtLeast(120f))
    val gainR = (255f / stockBgr[2].coerceAtLeast(120f))

    // Lift blacks slightly to match scene's shadow dynamic range relative to paper white
    val paperAvg = ((sceneStats.paperB + sceneStats.paperG + sceneStats.paperR) / 3.0).toFloat().coerceAtLeast(90f)
    val blackLift = ((sceneStats.shadowFloor.toFloat() / paperAvg) * 0.42f * 255f).coerceIn(8f, 44f)

    // Subtle ink color-temperature tilt from scene paper white balance
    val avgStock = ((sceneStats.paperB + sceneStats.paperG + sceneStats.paperR) / 3.0).toFloat().coerceAtLeast(1f)
    val wbB = (sceneStats.paperB.toFloat() / avgStock).coerceIn(0.88f, 1.12f)
    val wbG = (sceneStats.paperG.toFloat() / avgStock).coerceIn(0.88f, 1.12f)
    val wbR = (sceneStats.paperR.toFloat() / avgStock).coerceIn(0.88f, 1.12f)

    for (i in 0 until nPixels) {
      val o = i * 3
      var b = (buf[o] * gainB).coerceIn(0f, 255f)
      var g = (buf[o + 1] * gainG).coerceIn(0f, 255f)
      var r = (buf[o + 2] * gainR).coerceIn(0f, 255f)

      // Smoothly snap clean off-white cardstock background to pure 255 so multiply keeps paper 100% original
      val luma = 0.114f * b + 0.587f * g + 0.299f * r
      val satSpread = max(r, max(g, b)) - min(r, min(g, b))
      if (luma >= 232f && satSpread < 20f) {
        b = 255f
        g = 255f
        r = 255f
      } else {
        // Match ink shadow floor & mild scene color-temp so ink looks printed in this room light
        val inkStrength = (1f - luma / 255f).coerceIn(0f, 1f)
        b = (blackLift + (b / 255f) * (255f - blackLift)) * (1f - 0.15f * inkStrength + 0.15f * inkStrength * wbB)
        g = (blackLift + (g / 255f) * (255f - blackLift)) * (1f - 0.15f * inkStrength + 0.15f * inkStrength * wbG)
        r = (blackLift + (r / 255f) * (255f - blackLift)) * (1f - 0.15f * inkStrength + 0.15f * inkStrength * wbR)
      }

      buf[o] = b.coerceIn(0f, 255f)
      buf[o + 1] = g.coerceIn(0f, 255f)
      buf[o + 2] = r.coerceIn(0f, 255f)
    }

    val adjustedCrop = Mat(dstH, dstW, CvType.CV_32FC3)
    adjustedCrop.put(0, 0, buf)
    normFloat.release()

    val adjustedCrop8 = Mat()
    adjustedCrop.convertTo(adjustedCrop8, CvType.CV_8UC3)
    adjustedCrop.release()

    // Place centered on pure white 750x1050 flat canvas
    val fullInkLayer = Mat(FLAT_H, FLAT_W, CvType.CV_8UC3, Scalar(255.0, 255.0, 255.0))
    val offsetX = (FLAT_W - dstW) / 2
    val offsetY = (FLAT_H - dstH) / 2
    val sub = fullInkLayer.submat(Rect(offsetX, offsetY, dstW, dstH))
    adjustedCrop8.copyTo(sub)
    sub.release()
    adjustedCrop8.release()

    // Apply very slight edge softness / camera blur matching the photographed card
    val softInkLayer = Mat()
    Imgproc.GaussianBlur(fullInkLayer, softInkLayer, Size(3.0, 3.0), sceneStats.blurSigma)
    fullInkLayer.release()

    return softInkLayer
  }

  private fun estimateCardStockColor(cardBgr: Mat): FloatArray {
    val w = cardBgr.cols()
    val h = cardBgr.rows()
    val reds = ArrayList<Int>()
    val greens = ArrayList<Int>()
    val blues = ArrayList<Int>()

    val data = ByteArray(w * h * 3)
    cardBgr.get(0, 0, data)
    val step = max(1, (w * h) / 1800)
    var i = 0
    while (i < w * h) {
      val b = data[i * 3].toInt() and 0xFF
      val g = data[i * 3 + 1].toInt() and 0xFF
      val r = data[i * 3 + 2].toInt() and 0xFF
      val luma = 0.299f * r + 0.587f * g + 0.114f * b
      if (luma > 175f && abs(r - g) < 18 && abs(g - b) < 18) {
        blues.add(b)
        greens.add(g)
        reds.add(r)
      }
      i += step
    }
    if (reds.size < 10) return floatArrayOf(216f, 220f, 220f)
    blues.sort()
    greens.sort()
    reds.sort()
    val idx = (reds.size * 0.78f).toInt().coerceIn(0, reds.lastIndex)
    return floatArrayOf(blues[idx].toFloat(), greens[idx].toFloat(), reds[idx].toFloat())
  }

  /**
   * Multiply blend: result = paper_illumination_map * (new_ink_layer / 255f),
   * plus subtle matched sensor noise on printed ink regions so dark inks retain natural grain.
   */
  private fun multiplyInkOntoPaper(
    paperBgr: Mat,
    inkLayerBgr: Mat,
    noiseSigma: Double,
  ): Mat {
    val paperF = Mat()
    val inkF = Mat()
    paperBgr.convertTo(paperF, CvType.CV_32FC3)
    inkLayerBgr.convertTo(inkF, CvType.CV_32FC3, 1.0 / 255.0)

    val prod = Mat()
    Core.multiply(paperF, inkF, prod)

    // Add gentle sensor grain scaled by ink presence so dark/colored ink doesn't look overly smooth
    val inkGray = Mat()
    Imgproc.cvtColor(inkLayerBgr, inkGray, Imgproc.COLOR_BGR2GRAY)
    val onesMat = Mat(FLAT_H, FLAT_W, CvType.CV_32FC1, Scalar(1.0))
    val inkPresence = Mat()
    inkGray.convertTo(inkGray, CvType.CV_32FC1, 1.0 / 255.0)
    Core.subtract(onesMat, inkGray, inkPresence)
    onesMat.release()
    inkGray.release()

    val noise = Mat(FLAT_H, FLAT_W, CvType.CV_32FC3)
    Core.randn(noise, 0.0, noiseSigma * 0.55)
    val inkPres3 = Mat()
    Core.merge(listOf(inkPresence, inkPresence, inkPresence), inkPres3)
    Core.multiply(noise, inkPres3, noise)
    Core.add(prod, noise, prod)
    inkPresence.release()
    inkPres3.release()
    noise.release()

    val out = Mat()
    prod.convertTo(out, CvType.CV_8UC3)

    paperF.release()
    inkF.release()
    prod.release()
    return out
  }

  /**
   * Step 5: Interior mask inset cleanly from physical card edges/rounded corners and feathered 1.5-2px
   * so original card outer border, corners, card thickness, and shadows stay 100% untouched.
   */
  private fun buildFeatheredInteriorMask(w: Int, h: Int): Mat {
    val mask = Mat.zeros(h, w, CvType.CV_8UC1)
    val insetX = (w * 0.014).roundToInt() // ~10px
    val insetY = (h * 0.013).roundToInt() // ~14px
    val cornerR = (w * 0.044).roundToInt() // ~33px

    val x0 = insetX
    val y0 = insetY
    val x1 = w - insetX
    val y1 = h - insetY

    // Draw rounded rectangle on mask
    Imgproc.rectangle(mask, Point((x0 + cornerR).toDouble(), y0.toDouble()), Point((x1 - cornerR).toDouble(), y1.toDouble()), Scalar(255.0), -1)
    Imgproc.rectangle(mask, Point(x0.toDouble(), (y0 + cornerR).toDouble()), Point(x1.toDouble(), (y1 - cornerR).toDouble()), Scalar(255.0), -1)
    Imgproc.circle(mask, Point((x0 + cornerR).toDouble(), (y0 + cornerR).toDouble()), cornerR, Scalar(255.0), -1)
    Imgproc.circle(mask, Point((x1 - cornerR).toDouble(), (y0 + cornerR).toDouble()), cornerR, Scalar(255.0), -1)
    Imgproc.circle(mask, Point((x1 - cornerR).toDouble(), (y1 - cornerR).toDouble()), cornerR, Scalar(255.0), -1)
    Imgproc.circle(mask, Point((x0 + cornerR).toDouble(), (y1 - cornerR).toDouble()), cornerR, Scalar(255.0), -1)

    val feathered = Mat()
    Imgproc.GaussianBlur(mask, feathered, Size(5.0, 5.0), 1.5)
    mask.release()
    return feathered
  }

  private fun alphaBlendMats(bgBgr: Mat, fgBgr: Mat, alphaMask1C: Mat): Mat {
    val bgF = Mat()
    val fgF = Mat()
    val alphaF = Mat()
    bgBgr.convertTo(bgF, CvType.CV_32FC3)
    fgBgr.convertTo(fgF, CvType.CV_32FC3)
    alphaMask1C.convertTo(alphaF, CvType.CV_32FC1, 1.0 / 255.0)

    val alpha3 = Mat()
    Core.merge(listOf(alphaF, alphaF, alphaF), alpha3)
    val invAlpha3 = Mat(bgBgr.rows(), bgBgr.cols(), CvType.CV_32FC3, Scalar(1.0, 1.0, 1.0))
    Core.subtract(invAlpha3, alpha3, invAlpha3)

    val fgPart = Mat()
    val bgPart = Mat()
    Core.multiply(fgF, alpha3, fgPart)
    Core.multiply(bgF, invAlpha3, bgPart)
    Core.add(fgPart, bgPart, fgPart)

    val out = Mat()
    fgPart.convertTo(out, CvType.CV_8UC3)

    bgF.release()
    fgF.release()
    alphaF.release()
    alpha3.release()
    invAlpha3.release()
    fgPart.release()
    bgPart.release()
    return out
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

  private fun rotateQuad180(q: DetectedCardQuad): DetectedCardQuad =
    DetectedCardQuad(
      topLeft = q.bottomRight,
      topRight = q.bottomLeft,
      bottomRight = q.topLeft,
      bottomLeft = q.topRight,
    )

  private fun quadToMatOfPoint2f(quad: DetectedCardQuad, w: Int, h: Int): MatOfPoint2f =
    MatOfPoint2f(
      Point((quad.topLeft.x * w).toDouble(), (quad.topLeft.y * h).toDouble()),
      Point((quad.topRight.x * w).toDouble(), (quad.topRight.y * h).toDouble()),
      Point((quad.bottomRight.x * w).toDouble(), (quad.bottomRight.y * h).toDouble()),
      Point((quad.bottomLeft.x * w).toDouble(), (quad.bottomLeft.y * h).toDouble()),
    )
}
