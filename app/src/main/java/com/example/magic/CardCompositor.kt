package com.example.magic

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.Shader
import com.example.model.CardTransform
import com.example.model.PlayingCard
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/**
 * Composites one of the 52 real Bicycle playing card images onto the spectator photo at the marked
 * position, size, and rotation while preserving the original aspect ratio (no stretching) and
 * adapting ambient luminance, color temperature, directional lighting, cast shadow, and subtle
 * camera grain.
 */
object CardCompositor {

  private data class LightingSample(
    val avgLuma: Float,
    val rScale: Float,
    val gScale: Float,
    val bScale: Float,
    val topLuma: Float,
    val bottomLuma: Float,
    val leftLuma: Float,
    val rightLuma: Float,
  )

  fun compositeCard(
    context: Context,
    source: Bitmap,
    transform: CardTransform,
    card: PlayingCard,
  ): Bitmap {
    val result = source.copy(Bitmap.Config.ARGB_8888, true)
    val canvas = Canvas(result)

    // Load real Bicycle card PNG from assets/cards/ with original quality
    val rawCard = CardAssetLoader.loadCardBitmap(context, card)
    val naturalRatio = rawCard.width.toFloat() / rawCard.height.toFloat().coerceAtLeast(1f)

    // Preserve exact native aspect ratio of the card image (no stretching)
    val cardWidthPx = (transform.widthNorm * source.width).coerceAtLeast(36f)
    val cardHeightPx = cardWidthPx / naturalRatio
    val centerXPx = transform.centerX * source.width
    val centerYPx = transform.centerY * source.height

    val lighting =
      sampleLocalLighting(
        bitmap = source,
        cx = centerXPx,
        cy = centerYPx,
        cardW = cardWidthPx,
        cardH = cardHeightPx,
        angleDeg = transform.rotationDegrees,
      )

    val targetW = cardWidthPx.roundToInt().coerceAtLeast(24)
    val targetH = cardHeightPx.roundToInt().coerceAtLeast(34)
    val scaledCard = Bitmap.createScaledBitmap(rawCard, targetW, targetH, true)
    if (rawCard != scaledCard) {
      rawCard.recycle()
    }

    val litCard = applyPhotographicAdaptation(scaledCard, lighting)
    scaledCard.recycle()

    canvas.save()
    canvas.translate(centerXPx, centerYPx)
    canvas.rotate(transform.rotationDegrees)

    val halfW = targetW / 2f
    val halfH = targetH / 2f
    val cornerRadius = targetW * 0.072f

    // Determine shadow offset opposite to brighter side of scene
    val lightBiasX = (lighting.rightLuma - lighting.leftLuma).coerceIn(-0.25f, 0.25f)
    val lightBiasY = (lighting.bottomLuma - lighting.topLuma).coerceIn(-0.25f, 0.25f)
    val shadowOffsetX = (lightBiasX * targetW * 0.09f) + targetW * 0.014f
    val shadowOffsetY = (lightBiasY * targetH * 0.07f) + targetW * 0.024f

    // 1. Soft cast shadow behind card
    val shadowBlur = max(6f, targetW * 0.045f)
    val shadowPaint =
      Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color =
          Color.argb(
            (88 * (0.4f + lighting.avgLuma * 0.6f)).roundToInt().coerceIn(30, 110),
            0,
            0,
            0,
          )
        maskFilter = BlurMaskFilter(shadowBlur, BlurMaskFilter.Blur.NORMAL)
      }
    canvas.drawRoundRect(
      RectF(
        -halfW + shadowOffsetX,
        -halfH + shadowOffsetY,
        halfW + shadowOffsetX,
        halfH + shadowOffsetY,
      ),
      cornerRadius,
      cornerRadius,
      shadowPaint,
    )

    // 2. Subtle dark contact ambient occlusion along card border
    val contactPaint =
      Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(50, 0, 0, 0)
        maskFilter = BlurMaskFilter(max(2f, targetW * 0.012f), BlurMaskFilter.Blur.NORMAL)
      }
    canvas.drawRoundRect(
      RectF(-halfW - 1f, -halfH - 1f, halfW + 1f, halfH + 1f),
      cornerRadius,
      cornerRadius,
      contactPaint,
    )

    // 3. Draw adapted Bicycle card bitmap
    val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    canvas.drawBitmap(litCard, -halfW, -halfH, cardPaint)
    litCard.recycle()

    canvas.restore()
    return result
  }

  private fun sampleLocalLighting(
    bitmap: Bitmap,
    cx: Float,
    cy: Float,
    cardW: Float,
    cardH: Float,
    angleDeg: Float,
  ): LightingSample {
    val rad = Math.toRadians(angleDeg.toDouble())
    val cosA = cos(rad).toFloat()
    val sinA = sin(rad).toFloat()

    var sumR = 0.0
    var sumG = 0.0
    var sumB = 0.0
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

    val steps = listOf(-0.6f, -0.35f, 0f, 0.35f, 0.6f)
    for (nx in steps) {
      for (ny in steps) {
        val lx = nx * cardW
        val ly = ny * cardH
        val px = (cx + lx * cosA - ly * sinA).roundToInt().coerceIn(0, bitmap.width - 1)
        val py = (cy + lx * sinA + ly * cosA).roundToInt().coerceIn(0, bitmap.height - 1)

        val pixel = bitmap.getPixel(px, py)
        val r = Color.red(pixel) / 255.0
        val g = Color.green(pixel) / 255.0
        val b = Color.blue(pixel) / 255.0
        val luma = 0.299 * r + 0.587 * g + 0.114 * b

        sumR += r
        sumG += g
        sumB += b
        sumLuma += luma
        count++

        if (ny < 0f) {
          topLuma += luma
          topCount++
        } else if (ny > 0f) {
          botLuma += luma
          botCount++
        }
        if (nx < 0f) {
          leftLuma += luma
          leftCount++
        } else if (nx > 0f) {
          rightLuma += luma
          rightCount++
        }
      }
    }

    val safeCount = max(1, count)
    val avgR = (sumR / safeCount).toFloat().coerceAtLeast(0.05f)
    val avgG = (sumG / safeCount).toFloat().coerceAtLeast(0.05f)
    val avgB = (sumB / safeCount).toFloat().coerceAtLeast(0.05f)
    val avgLuma = (sumLuma / safeCount).toFloat().coerceIn(0.18f, 0.95f)

    val meanChannel = (avgR + avgG + avgB) / 3f
    val rawRScale = (avgR / meanChannel).coerceIn(0.84f, 1.16f)
    val rawGScale = (avgG / meanChannel).coerceIn(0.88f, 1.12f)
    val rawBScale = (avgB / meanChannel).coerceIn(0.82f, 1.16f)

    val rScale = 1f + (rawRScale - 1f) * 0.32f
    val gScale = 1f + (rawGScale - 1f) * 0.32f
    val bScale = 1f + (rawBScale - 1f) * 0.32f

    return LightingSample(
      avgLuma = avgLuma,
      rScale = rScale,
      gScale = gScale,
      bScale = bScale,
      topLuma = (topLuma / max(1, topCount)).toFloat(),
      bottomLuma = (botLuma / max(1, botCount)).toFloat(),
      leftLuma = (leftLuma / max(1, leftCount)).toFloat(),
      rightLuma = (rightLuma / max(1, rightCount)).toFloat(),
    )
  }

  private fun applyPhotographicAdaptation(cardBitmap: Bitmap, lighting: LightingSample): Bitmap {
    val w = cardBitmap.width
    val h = cardBitmap.height
    val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(out)

    // Note: real Bicycle sheet stock is already natural warm ivory (~218/255), so scale lightly
    val brightnessFactor = (0.76f + lighting.avgLuma * 0.34f).coerceIn(0.72f, 1.08f)
    val blackLift = ((1f - lighting.avgLuma) * 10f).coerceIn(2f, 12f)

    val cm =
      ColorMatrix(
        floatArrayOf(
          brightnessFactor * lighting.rScale,
          0f,
          0f,
          0f,
          blackLift,
          0f,
          brightnessFactor * lighting.gScale,
          0f,
          0f,
          blackLift,
          0f,
          0f,
          brightnessFactor * lighting.bScale,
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
    canvas.drawBitmap(cardBitmap, 0f, 0f, adaptedPaint)

    // Subtle directional lighting gradient
    val dx = (lighting.leftLuma - lighting.rightLuma).coerceIn(-0.35f, 0.35f)
    val dy = (lighting.topLuma - lighting.bottomLuma).coerceIn(-0.35f, 0.35f)
    val topLeftAlpha = ((0.03f + max(0f, -dx - dy) * 0.20f) * 255f).roundToInt().coerceIn(0, 48)
    val botRightAlpha = ((0.03f + max(0f, dx + dy) * 0.20f) * 255f).roundToInt().coerceIn(0, 48)

    val shadingPaint =
      Paint(Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_ATOP)
        shader =
          LinearGradient(
            0f,
            0f,
            w.toFloat(),
            h.toFloat(),
            intArrayOf(
              Color.argb(topLeftAlpha, 0, 0, 0),
              Color.argb(0, 0, 0, 0),
              Color.argb(botRightAlpha, 0, 0, 0),
            ),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP,
          )
      }
    canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), shadingPaint)

    // Light camera sensor grain
    val grainPaint =
      Paint().apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_ATOP)
      }
    val rng = Random(1337)
    val grainCount = min(2800, (w * h) / 50)
    for (i in 0 until grainCount) {
      val gx = rng.nextFloat() * w
      val gy = rng.nextFloat() * h
      grainPaint.color =
        if (i % 2 == 0) Color.argb(9, 0, 0, 0) else Color.argb(8, 255, 255, 255)
      canvas.drawPoint(gx, gy, grainPaint)
    }

    return out
  }
}
