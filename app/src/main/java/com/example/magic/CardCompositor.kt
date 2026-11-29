package com.example.magic

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.Shader
import com.example.model.DetectedCardQuad
import com.example.model.PlayingCard
import com.example.model.PointF2D
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * Composites one of the 52 real Bicycle playing card images onto the captured photo using full
 * 4-corner perspective homography (Matrix.setPolyToPoly), edge inpainting to erase any residual
 * old-card slivers, scene-matched white balance/contrast/blur/noise, cast & finger-contact shadows,
 * subtle lighting gloss, and feathered hand/finger occlusion on top.
 */
object CardCompositor {

  private data class PhotometricStats(
    val rScale: Float,
    val gScale: Float,
    val bScale: Float,
    val avgLuma: Float,
    val topLuma: Float,
    val bottomLuma: Float,
    val leftLuma: Float,
    val rightLuma: Float,
    val softnessFactor: Float,
    val grainAmplitude: Float,
  )

  fun compositeCard(
    context: Context,
    source: Bitmap,
    quad: DetectedCardQuad,
    card: PlayingCard,
  ): Bitmap {
    val result = source.copy(Bitmap.Config.ARGB_8888, true)
    val canvas = Canvas(result)

    // Slightly expand target quad (~3%) so the replacement covers the original card completely
    val coverQuad = quad.expanded(0.032f)

    // 1. Load real Bicycle card PNG from assets/cards/
    val rawCard = CardAssetLoader.loadCardBitmap(context, card)

    // Upscale smoothly to crisp working resolution proportional to target card width
    val dstTL = toPx(coverQuad.topLeft, source.width, source.height)
    val dstTR = toPx(coverQuad.topRight, source.width, source.height)
    val dstBR = toPx(coverQuad.bottomRight, source.width, source.height)
    val dstBL = toPx(coverQuad.bottomLeft, source.width, source.height)

    val targetW = max(hypot(dstTR.x - dstTL.x, dstTR.y - dstTL.y), hypot(dstBR.x - dstBL.x, dstBR.y - dstBL.y))
    val naturalRatio = rawCard.width.toFloat() / rawCard.height.toFloat().coerceAtLeast(1f)
    val workW = targetW.roundToInt().coerceIn(180, 900)
    val workH = (workW / naturalRatio).roundToInt().coerceIn(250, 1260)

    val scaledCard = Bitmap.createScaledBitmap(rawCard, workW, workH, true)
    val assetStockRgb = sampleAssetCardStock(scaledCard)
    if (rawCard != scaledCard) rawCard.recycle()

    // 2. Measure scene lighting, white balance, softness, and grain from the real card in the photo
    val stats = sampleScenePhotometrics(source, quad, assetStockRgb)

    // 3. Inpaint any bright white old-card edge/stack slivers just outside coverQuad
    inpaintResidualCardEdges(result, source, coverQuad)

    // 4. Segment hand/fingers overlapping the card BEFORE compositing
    val handMask = HandMaskSegmenter.segmentOverlappingHand(source, coverQuad)

    // 5. Adapt card bitmap to scene exposure, color temperature, blur/softness, directional gloss, and grain
    val adaptedCard = adaptCardToScene(scaledCard, stats)
    scaledCard.recycle()

    // 6. Soft cast shadow behind card
    val avgCardW = targetW.coerceAtLeast(40f)
    val lightBiasX = (stats.rightLuma - stats.leftLuma).coerceIn(-0.25f, 0.25f)
    val lightBiasY = (stats.bottomLuma - stats.topLuma).coerceIn(-0.25f, 0.25f)
    val shadowDx = (lightBiasX * avgCardW * 0.08f) + avgCardW * 0.012f
    val shadowDy = (lightBiasY * avgCardW * 0.09f) + avgCardW * 0.020f

    val shadowPath =
      Path().apply {
        moveTo(dstTL.x + shadowDx, dstTL.y + shadowDy)
        lineTo(dstTR.x + shadowDx, dstTR.y + shadowDy)
        lineTo(dstBR.x + shadowDx, dstBR.y + shadowDy)
        lineTo(dstBL.x + shadowDx, dstBL.y + shadowDy)
        close()
      }
    val shadowPaint =
      Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb((76 * (0.4f + stats.avgLuma * 0.6f)).roundToInt().coerceIn(28, 96), 0, 0, 0)
        maskFilter = BlurMaskFilter(max(5f, avgCardW * 0.036f), BlurMaskFilter.Blur.NORMAL)
      }
    canvas.drawPath(shadowPath, shadowPaint)

    // Thin physical card thickness / bevel edge on shaded bottom-right sides
    val thicknessPaint =
      Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = max(1.4f, avgCardW * 0.0045f)
        color = Color.argb(95, 198, 194, 184)
      }
    val thicknessPath =
      Path().apply {
        moveTo(dstTR.x + 1f, dstTR.y + 1f)
        lineTo(dstBR.x + 1.5f, dstBR.y + 1.5f)
        lineTo(dstBL.x + 1f, dstBL.y + 1f)
      }
    canvas.drawPath(thicknessPath, thicknessPaint)

    // 7. Perspective Homography Warp (Matrix.setPolyToPoly with 4 exact corners)
    val srcPts =
      floatArrayOf(
        0f,
        0f,
        adaptedCard.width.toFloat(),
        0f,
        adaptedCard.width.toFloat(),
        adaptedCard.height.toFloat(),
        0f,
        adaptedCard.height.toFloat(),
      )
    val dstPts =
      floatArrayOf(
        dstTL.x,
        dstTL.y,
        dstTR.x,
        dstTR.y,
        dstBR.x,
        dstBR.y,
        dstBL.x,
        dstBL.y,
      )
    val homography = Matrix().apply { setPolyToPoly(srcPts, 0, dstPts, 0, 4) }

    val warpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    canvas.drawBitmap(adaptedCard, homography, warpPaint)
    adaptedCard.recycle()

    // 8. Composite segmented fingers & thumb ON TOP with finger-contact shadow
    if (handMask != null) {
      try {
        val rect = handMask.cropRect
        val maskBmp = handMask.maskBitmap

        // Finger contact shadow cast onto the new card
        val contactShadowPaint =
          Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            colorFilter = PorterDuffColorFilter(Color.argb(64, 0, 0, 0), PorterDuff.Mode.SRC_IN)
          }
        val fShadowDx = (lightBiasX * avgCardW * 0.025f) + 2f
        val fShadowDy = (lightBiasY * avgCardW * 0.025f) + 3f
        canvas.drawBitmap(
          maskBmp,
          rect.left + fShadowDx,
          rect.top + fShadowDy,
          contactShadowPaint,
        )

        // Extract original hand/finger pixels masked by the feathered alpha mask
        val origCrop = Bitmap.createBitmap(source, rect.left, rect.top, rect.width(), rect.height())
        val maskedHand = Bitmap.createBitmap(rect.width(), rect.height(), Bitmap.Config.ARGB_8888)
        val handCanvas = Canvas(maskedHand)
        handCanvas.drawBitmap(origCrop, 0f, 0f, null)
        origCrop.recycle()

        val maskApplyPaint =
          Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
          }
        handCanvas.drawBitmap(maskBmp, 0f, 0f, maskApplyPaint)

        canvas.drawBitmap(maskedHand, rect.left.toFloat(), rect.top.toFloat(), warpPaint)
        maskedHand.recycle()
      } finally {
        handMask.maskBitmap.recycle()
      }
    }

    return result
  }

  private fun sampleAssetCardStock(cardBitmap: Bitmap): FloatArray {
    // Sample bright neutral pixels near center/margins of Bicycle card asset
    var rSum = 0.0
    var gSum = 0.0
    var bSum = 0.0
    var count = 0
    val stepX = max(1, cardBitmap.width / 18)
    val stepY = max(1, cardBitmap.height / 24)
    for (y in 4 until cardBitmap.height - 4 step stepY) {
      for (x in 4 until cardBitmap.width - 4 step stepX) {
        val p = cardBitmap.getPixel(x, y)
        if (Color.alpha(p) < 240) continue
        val r = Color.red(p)
        val g = Color.green(p)
        val b = Color.blue(p)
        val luma = 0.299f * r + 0.587f * g + 0.114f * b
        if (luma > 180f && abs(r - g) < 16 && abs(g - b) < 16) {
          rSum += r
          gSum += g
          bSum += b
          count++
        }
      }
    }
    if (count == 0) return floatArrayOf(218f, 218f, 213f)
    return floatArrayOf(
      (rSum / count).toFloat(),
      (gSum / count).toFloat(),
      (bSum / count).toFloat(),
    )
  }

  private fun sampleScenePhotometrics(
    photo: Bitmap,
    quad: DetectedCardQuad,
    assetStockRgb: FloatArray,
  ): PhotometricStats {
    val whiteSamples = ArrayList<Int>()
    var sumLuma = 0.0
    var count = 0

    var topLuma = 0.0
    var topCount = 0
    var botLuma = 0.0
    var botCount = 0
    var leftLuma = 0.0
    var leftCount = 0
    var rightLuma = 0.0
    var rightCount = 0

    var laplacianSum = 0.0
    var noiseSum = 0.0
    var gradSamples = 0

    // Sample bilinearly inside the detected real card quad
    for (iv in 1..11) {
      val v = iv / 12f
      for (iu in 1..9) {
        val u = iu / 10f
        val pt = bilerpQuad(quad, u, v)
        val px = (pt.x * photo.width).roundToInt().coerceIn(1, photo.width - 2)
        val py = (pt.y * photo.height).roundToInt().coerceIn(1, photo.height - 2)
        val c = photo.getPixel(px, py)
        val r = Color.red(c)
        val g = Color.green(c)
        val b = Color.blue(c)
        val luma = 0.299 * r + 0.587 * g + 0.114 * b

        sumLuma += luma / 255.0
        count++
        if (v < 0.5f) {
          topLuma += luma / 255.0
          topCount++
        } else {
          botLuma += luma / 255.0
          botCount++
        }
        if (u < 0.5f) {
          leftLuma += luma / 255.0
          leftCount++
        } else {
          rightLuma += luma / 255.0
          rightCount++
        }

        // Neutral card stock sample for exact white balance matching
        if (abs(r - g) < 28 && abs(g - b) < 28 && luma > 95.0) {
          whiteSamples.add(c)
        }

        // Local high-frequency sharpness & sensor grain
        val cL = Color.red(photo.getPixel(px - 1, py))
        val cR = Color.red(photo.getPixel(px + 1, py))
        val cU = Color.red(photo.getPixel(px, py - 1))
        val cD = Color.red(photo.getPixel(px, py + 1))
        val lap = abs(4 * r - cL - cR - cU - cD)
        laplacianSum += lap
        if (lap < 18) noiseSum += lap
        gradSamples++
      }
    }

    val avgLuma = (sumLuma / max(1, count)).toFloat().coerceIn(0.20f, 0.96f)

    // Estimate original card's cardstock RGB under room light (upper quartile of neutral card pixels)
    val (photoR, photoG, photoB) =
      if (whiteSamples.size >= 6) {
        val sorted =
          whiteSamples.sortedBy { c ->
            0.299f * Color.red(c) + 0.587f * Color.green(c) + 0.114f * Color.blue(c)
          }
        val slice = sorted.subList((sorted.size * 0.55f).toInt(), (sorted.size * 0.90f).toInt().coerceAtLeast((sorted.size * 0.55f).toInt() + 1))
        val mr = slice.map { Color.red(it) }.average().toFloat()
        val mg = slice.map { Color.green(it) }.average().toFloat()
        val mb = slice.map { Color.blue(it) }.average().toFloat()
        Triple(mr, mg, mb)
      } else {
        val est = (avgLuma * 255f).coerceIn(95f, 240f)
        Triple(est, est, est)
      }

    // Exact RGB scale to match real card brightness & color temperature (blended smoothly)
    val rawRScale = (photoR / assetStockRgb[0].coerceAtLeast(40f)).coerceIn(0.55f, 1.18f)
    val rawGScale = (photoG / assetStockRgb[1].coerceAtLeast(40f)).coerceIn(0.55f, 1.18f)
    val rawBScale = (photoB / assetStockRgb[2].coerceAtLeast(40f)).coerceIn(0.55f, 1.18f)

    val meanLap = (laplacianSum / max(1, gradSamples)).toFloat()
    val softnessFactor =
      when {
        meanLap < 8f -> 0.55f
        meanLap < 14f -> 0.72f
        else -> 0.88f
      }
    val grainAmp = (noiseSum / max(1, gradSamples)).toFloat().coerceIn(3f, 12f)

    return PhotometricStats(
      rScale = rawRScale,
      gScale = rawGScale,
      bScale = rawBScale,
      avgLuma = avgLuma,
      topLuma = (topLuma / max(1, topCount)).toFloat(),
      bottomLuma = (botLuma / max(1, botCount)).toFloat(),
      leftLuma = (leftLuma / max(1, leftCount)).toFloat(),
      rightLuma = (rightLuma / max(1, rightCount)).toFloat(),
      softnessFactor = softnessFactor,
      grainAmplitude = grainAmp,
    )
  }

  private fun inpaintResidualCardEdges(
    target: Bitmap,
    source: Bitmap,
    coverQuad: DetectedCardQuad,
  ) {
    // Any bright neutral white edge pixels in a thin band just outside coverQuad (from original card)
    // are smoothly replaced using nearby non-white background pixels just outside that band.
    val outerBand = coverQuad.expanded(0.085f)
    val refOuter = coverQuad.expanded(0.125f)

    val minX =
      (min(
        min(outerBand.topLeft.x, outerBand.topRight.x),
        min(outerBand.bottomLeft.x, outerBand.bottomRight.x),
      ) * source.width)
        .roundToInt()
        .coerceIn(2, source.width - 3)
    val maxX =
      (max(
        max(outerBand.topLeft.x, outerBand.topRight.x),
        max(outerBand.bottomLeft.x, outerBand.bottomRight.x),
      ) * source.width)
        .roundToInt()
        .coerceIn(minX + 1, source.width - 3)
    val minY =
      (min(
        min(outerBand.topLeft.y, outerBand.topRight.y),
        min(outerBand.bottomLeft.y, outerBand.bottomRight.y),
      ) * source.height)
        .roundToInt()
        .coerceIn(2, source.height - 3)
    val maxY =
      (max(
        max(outerBand.topLeft.y, outerBand.topRight.y),
        max(outerBand.bottomLeft.y, outerBand.bottomRight.y),
      ) * source.height)
        .roundToInt()
        .coerceIn(minY + 1, source.height - 3)

    val coverTL = toPx(coverQuad.topLeft, source.width, source.height)
    val coverTR = toPx(coverQuad.topRight, source.width, source.height)
    val coverBR = toPx(coverQuad.bottomRight, source.width, source.height)
    val coverBL = toPx(coverQuad.bottomLeft, source.width, source.height)

    val bandTL = toPx(outerBand.topLeft, source.width, source.height)
    val bandTR = toPx(outerBand.topRight, source.width, source.height)
    val bandBR = toPx(outerBand.bottomRight, source.width, source.height)
    val bandBL = toPx(outerBand.bottomLeft, source.width, source.height)

    val centerX = (coverTL.x + coverTR.x + coverBR.x + coverBL.x) * 0.25f
    val centerY = (coverTL.y + coverTR.y + coverBR.y + coverBL.y) * 0.25f
    val pushDist = max(8f, hypot(coverTR.x - coverTL.x, coverTR.y - coverTL.y) * 0.055f)

    for (py in minY..maxY) {
      for (px in minX..maxX) {
        val fpx = px.toFloat()
        val fpy = py.toFloat()
        if (isPointInQuad(fpx, fpy, coverTL, coverTR, coverBR, coverBL)) continue
        if (!isPointInQuad(fpx, fpy, bandTL, bandTR, bandBR, bandBL)) continue

        val c = source.getPixel(px, py)
        val r = Color.red(c)
        val g = Color.green(c)
        val b = Color.blue(c)
        val luma = 0.299f * r + 0.587f * g + 0.114f * b
        // Only inpaint neutral bright white/gray card-edge slivers (preserve skin & dark bg)
        if (luma > 155f && abs(r - g) < 18 && abs(g - b) < 18) {
          val dx = fpx - centerX
          val dy = fpy - centerY
          val len = hypot(dx, dy).coerceAtLeast(1f)
          val sx = (fpx + (dx / len) * pushDist).roundToInt().coerceIn(0, source.width - 1)
          val sy = (fpy + (dy / len) * pushDist).roundToInt().coerceIn(0, source.height - 1)
          val bgColor = source.getPixel(sx, sy)
          val bgLuma =
            0.299f * Color.red(bgColor) +
              0.587f * Color.green(bgColor) +
              0.114f * Color.blue(bgColor)
          if (bgLuma < luma - 12f) {
            target.setPixel(px, py, bgColor)
          }
        }
      }
    }
  }

  private fun adaptCardToScene(cardBitmap: Bitmap, stats: PhotometricStats): Bitmap {
    val w = cardBitmap.width
    val h = cardBitmap.height

    // Subtle blur/softness match via down-up bilinear pass if photo is softer than crisp card asset
    val softened =
      if (stats.softnessFactor < 0.85f) {
        val dw = (w * stats.softnessFactor).roundToInt().coerceAtLeast(48)
        val dh = (h * stats.softnessFactor).roundToInt().coerceAtLeast(64)
        val down = Bitmap.createScaledBitmap(cardBitmap, dw, dh, true)
        val up = Bitmap.createScaledBitmap(down, w, h, true)
        down.recycle()
        up
      } else {
        cardBitmap.copy(Bitmap.Config.ARGB_8888, true)
      }

    val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(out)

    val blackLift = ((1f - stats.avgLuma) * 11f).coerceIn(2f, 13f)
    val cm =
      ColorMatrix(
        floatArrayOf(
          stats.rScale,
          0f,
          0f,
          0f,
          blackLift,
          0f,
          stats.gScale,
          0f,
          0f,
          blackLift,
          0f,
          0f,
          stats.bScale,
          0f,
          blackLift,
          0f,
          0f,
          0f,
          1f,
          0f,
        ),
      )

    val adaptedPaint =
      Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
        colorFilter = ColorMatrixColorFilter(cm)
      }
    canvas.drawBitmap(softened, 0f, 0f, adaptedPaint)
    softened.recycle()

    // Directional scene lighting gradient + very light gloss sheen
    val dx = (stats.leftLuma - stats.rightLuma).coerceIn(-0.35f, 0.35f)
    val dy = (stats.topLuma - stats.bottomLuma).coerceIn(-0.35f, 0.35f)
    val sheenAlpha = (14 * stats.avgLuma).roundToInt().coerceIn(4, 18)
    val shadeAlpha = (24 + abs(dx + dy) * 35f).roundToInt().coerceIn(12, 46)

    val lightingOverlay =
      Paint(Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_ATOP)
        shader =
          LinearGradient(
            if (dx >= 0f) 0f else w.toFloat(),
            if (dy >= 0f) 0f else h.toFloat(),
            if (dx >= 0f) w.toFloat() else 0f,
            if (dy >= 0f) h.toFloat() else 0f,
            intArrayOf(
              Color.argb(sheenAlpha, 255, 255, 255),
              Color.argb(0, 0, 0, 0),
              Color.argb(shadeAlpha, 0, 0, 0),
            ),
            floatArrayOf(0f, 0.48f, 1f),
            Shader.TileMode.CLAMP,
          )
      }
    canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), lightingOverlay)

    // Matching subtle camera sensor grain
    val grainPaint =
      Paint().apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_ATOP)
      }
    val rng = Random(2026)
    val grainAlpha = stats.grainAmplitude.roundToInt().coerceIn(6, 16)
    val grainCount = min(4500, (w * h) / 36)
    for (i in 0 until grainCount) {
      val gx = rng.nextFloat() * w
      val gy = rng.nextFloat() * h
      grainPaint.color =
        if (i % 2 == 0) Color.argb(grainAlpha, 0, 0, 0)
        else Color.argb((grainAlpha * 0.8f).roundToInt(), 255, 255, 255)
      canvas.drawPoint(gx, gy, grainPaint)
    }

    return out
  }

  private fun bilerpQuad(quad: DetectedCardQuad, u: Float, v: Float): PointF2D {
    val topX = quad.topLeft.x + (quad.topRight.x - quad.topLeft.x) * u
    val topY = quad.topLeft.y + (quad.topRight.y - quad.topLeft.y) * u
    val botX = quad.bottomLeft.x + (quad.bottomRight.x - quad.bottomLeft.x) * u
    val botY = quad.bottomLeft.y + (quad.bottomRight.y - quad.bottomLeft.y) * u
    return PointF2D(
      x = topX + (botX - topX) * v,
      y = topY + (botY - topY) * v,
    )
  }

  private fun toPx(pt: PointF2D, w: Int, h: Int): PointF2D =
    PointF2D(pt.x * w.toFloat(), pt.y * h.toFloat())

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
    return (c1 >= 0f && c2 >= 0f && c3 >= 0f && c4 >= 0f) ||
      (c1 <= 0f && c2 <= 0f && c3 <= 0f && c4 <= 0f)
  }
}
