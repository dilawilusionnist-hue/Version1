package com.example.magic

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import com.example.model.PlayingCard
import com.example.model.Rank
import com.example.model.Suit
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * Renders any of the 52 playing cards at 750x1050 resolution with realistic linen-ivory card
 * stock, authentic vector pips, traditional pip layouts, Ace of Spades filigree, and court frames.
 */
object PlayingCardRenderer {

  private const val CARD_WIDTH = 750
  private const val CARD_HEIGHT = 1050

  private val inkBlack = Color.rgb(22, 22, 27)
  private val inkRed = Color.rgb(186, 26, 36)
  private val goldRoyal = Color.rgb(196, 152, 56)
  private val navyRoyal = Color.rgb(32, 48, 92)
  private val stockCenter = Color.rgb(249, 246, 238)
  private val stockEdge = Color.rgb(237, 232, 220)

  fun renderCard(card: PlayingCard): Bitmap {
    val bitmap = Bitmap.createBitmap(CARD_WIDTH, CARD_HEIGHT, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    val w = CARD_WIDTH.toFloat()
    val h = CARD_HEIGHT.toFloat()
    val cornerRadius = w * 0.062f

    // 1. Clip to rounded card outline
    val cardPath =
      Path().apply {
        addRoundRect(RectF(0f, 0f, w, h), cornerRadius, cornerRadius, Path.Direction.CW)
      }
    canvas.save()
    canvas.clipPath(cardPath)

    // 2. Warm ivory card stock with subtle radial shading
    val bgPaint =
      Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader =
          RadialGradient(
            w * 0.5f,
            h * 0.45f,
            h * 0.72f,
            intArrayOf(stockCenter, Color.rgb(245, 241, 231), stockEdge),
            floatArrayOf(0f, 0.72f, 1f),
            Shader.TileMode.CLAMP,
          )
      }
    canvas.drawRect(0f, 0f, w, h, bgPaint)

    // Subtle linen micro-texture
    drawSubtleLinenTexture(canvas, w, h)

    // Faint inner edge highlight/bevel
    val edgePaint =
      Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
        color = Color.argb(40, 140, 130, 112)
      }
    canvas.drawRoundRect(
      RectF(1.5f, 1.5f, w - 1.5f, h - 1.5f),
      cornerRadius,
      cornerRadius,
      edgePaint,
    )

    val suitColor = if (card.suit.isRed) inkRed else inkBlack

    // 3. Draw top-left & bottom-right corner indices
    drawCornerIndex(canvas, card, suitColor, w, h, topLeft = true)
    drawCornerIndex(canvas, card, suitColor, w, h, topLeft = false)

    // 4. Draw center pips or court artwork
    when (card.rank) {
      Rank.ACE -> drawAceCenter(canvas, card.suit, suitColor, w, h)
      Rank.JACK, Rank.QUEEN, Rank.KING -> drawCourtCard(canvas, card, suitColor, w, h)
      else -> drawNumberPips(canvas, card.rank, card.suit, suitColor, w, h)
    }

    canvas.restore()
    return bitmap
  }

  private fun drawSubtleLinenTexture(canvas: Canvas, w: Float, h: Float) {
    val linePaint =
      Paint().apply {
        strokeWidth = 1f
        color = Color.argb(7, 80, 70, 55)
      }
    var y = 0f
    while (y < h) {
      canvas.drawLine(0f, y, w, y, linePaint)
      y += 4f
    }
    var x = 0f
    while (x < w) {
      canvas.drawLine(x, 0f, x, h, linePaint)
      x += 4f
    }
    val speckPaint = Paint()
    val rng = Random(42)
    for (i in 0 until 450) {
      speckPaint.color =
        if (i % 2 == 0) Color.argb(9, 0, 0, 0) else Color.argb(11, 255, 255, 255)
      canvas.drawPoint(rng.nextFloat() * w, rng.nextFloat() * h, speckPaint)
    }
  }

  private fun drawCornerIndex(
    canvas: Canvas,
    card: PlayingCard,
    color: Int,
    w: Float,
    h: Float,
    topLeft: Boolean,
  ) {
    canvas.save()
    if (!topLeft) {
      canvas.rotate(180f, w / 2f, h / 2f)
    }

    val indexCenterX = w * 0.095f
    val rankBaselineY = h * 0.102f
    val textPaint =
      Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
        textSize = if (card.rank == Rank.TEN) w * 0.092f else w * 0.102f
        if (card.rank == Rank.TEN) {
          textScaleX = 0.78f
        }
      }
    canvas.drawText(card.rank.cornerLabel, indexCenterX, rankBaselineY, textPaint)

    drawSuitPip(
      canvas = canvas,
      suit = card.suit,
      cx = indexCenterX,
      cy = h * 0.145f,
      size = w * 0.072f,
      color = color,
    )

    canvas.restore()
  }

  private fun drawAceCenter(canvas: Canvas, suit: Suit, color: Int, w: Float, h: Float) {
    if (suit == Suit.SPADES) {
      // Ornate Ace of Spades filigree ring + large spade
      val ringPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
          style = Paint.Style.STROKE
          strokeWidth = 4f
          this.color = Color.argb(180, 35, 35, 42)
        }
      canvas.drawCircle(w * 0.5f, h * 0.5f, w * 0.23f, ringPaint)
      ringPaint.strokeWidth = 1.5f
      canvas.drawCircle(w * 0.5f, h * 0.5f, w * 0.25f, ringPaint)

      // Small decorative diamond points around ring
      val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = goldRoyal }
      for (i in 0 until 12) {
        val angle = i * (2.0 * PI / 12.0)
        val dx = (w * 0.5f + cos(angle) * w * 0.24f).toFloat()
        val dy = (h * 0.5f + sin(angle) * w * 0.24f).toFloat()
        canvas.drawCircle(dx, dy, 4f, dotPaint)
      }

      drawSuitPip(canvas, Suit.SPADES, w * 0.5f, h * 0.5f, w * 0.31f, color)

      // Subtle inner gold highlight inside Ace of Spades
      drawSuitPip(canvas, Suit.SPADES, w * 0.5f, h * 0.505f, w * 0.11f, stockCenter)
      drawSuitPip(canvas, Suit.SPADES, w * 0.5f, h * 0.505f, w * 0.07f, goldRoyal)
    } else {
      drawSuitPip(canvas, suit, w * 0.5f, h * 0.5f, w * 0.25f, color)
    }
  }

  private fun drawNumberPips(
    canvas: Canvas,
    rank: Rank,
    suit: Suit,
    color: Int,
    w: Float,
    h: Float,
  ) {
    val leftX = 0.305f
    val centerX = 0.50f
    val rightX = 0.695f

    val topY = 0.21f
    val midTopY = 0.39f
    val midY = 0.50f
    val midBotY = 0.61f
    val botY = 0.79f

    val q1Y = 0.21f
    val q2Y = 0.405f
    val q3Y = 0.595f
    val q4Y = 0.79f

    // Pair of (xNorm, yNorm, inverted)
    data class PipPos(val x: Float, val y: Float, val inverted: Boolean = false)

    val positions =
      when (rank) {
        Rank.TWO -> listOf(PipPos(centerX, topY), PipPos(centerX, botY, true))
        Rank.THREE ->
          listOf(PipPos(centerX, topY), PipPos(centerX, midY), PipPos(centerX, botY, true))
        Rank.FOUR ->
          listOf(
            PipPos(leftX, topY),
            PipPos(rightX, topY),
            PipPos(leftX, botY, true),
            PipPos(rightX, botY, true),
          )
        Rank.FIVE ->
          listOf(
            PipPos(leftX, topY),
            PipPos(rightX, topY),
            PipPos(centerX, midY),
            PipPos(leftX, botY, true),
            PipPos(rightX, botY, true),
          )
        Rank.SIX ->
          listOf(
            PipPos(leftX, topY),
            PipPos(rightX, topY),
            PipPos(leftX, midY),
            PipPos(rightX, midY),
            PipPos(leftX, botY, true),
            PipPos(rightX, botY, true),
          )
        Rank.SEVEN ->
          listOf(
            PipPos(leftX, topY),
            PipPos(rightX, topY),
            PipPos(centerX, 0.34f),
            PipPos(leftX, midY),
            PipPos(rightX, midY),
            PipPos(leftX, botY, true),
            PipPos(rightX, botY, true),
          )
        Rank.EIGHT ->
          listOf(
            PipPos(leftX, topY),
            PipPos(rightX, topY),
            PipPos(centerX, 0.34f),
            PipPos(leftX, midY),
            PipPos(rightX, midY),
            PipPos(centerX, 0.66f, true),
            PipPos(leftX, botY, true),
            PipPos(rightX, botY, true),
          )
        Rank.NINE ->
          listOf(
            PipPos(leftX, q1Y),
            PipPos(rightX, q1Y),
            PipPos(leftX, q2Y),
            PipPos(rightX, q2Y),
            PipPos(centerX, midY),
            PipPos(leftX, q3Y, true),
            PipPos(rightX, q3Y, true),
            PipPos(leftX, q4Y, true),
            PipPos(rightX, q4Y, true),
          )
        Rank.TEN ->
          listOf(
            PipPos(leftX, q1Y),
            PipPos(rightX, q1Y),
            PipPos(centerX, 0.305f),
            PipPos(leftX, q2Y),
            PipPos(rightX, q2Y),
            PipPos(leftX, q3Y, true),
            PipPos(rightX, q3Y, true),
            PipPos(centerX, 0.695f, true),
            PipPos(leftX, q4Y, true),
            PipPos(rightX, q4Y, true),
          )
        else -> emptyList()
      }

    val pipSize = w * 0.145f
    positions.forEach { pos ->
      canvas.save()
      val px = w * pos.x
      val py = h * pos.y
      if (pos.inverted) {
        canvas.rotate(180f, px, py)
      }
      drawSuitPip(canvas, suit, px, py, pipSize, color)
      canvas.restore()
    }
  }

  private fun drawCourtCard(
    canvas: Canvas,
    card: PlayingCard,
    suitColor: Int,
    w: Float,
    h: Float,
  ) {
    val frameRect = RectF(w * 0.18f, h * 0.13f, w * 0.82f, h * 0.87f)
    val innerRect = RectF(w * 0.198f, h * 0.145f, w * 0.802f, h * 0.855f)

    // Subtle royal background fill inside court frame
    val courtBgPaint =
      Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader =
          LinearGradient(
            frameRect.left,
            frameRect.top,
            frameRect.right,
            frameRect.bottom,
            intArrayOf(
              Color.argb(26, 196, 152, 56),
              Color.argb(14, 32, 48, 92),
              Color.argb(26, 196, 152, 56),
            ),
            null,
            Shader.TileMode.CLAMP,
          )
      }
    canvas.drawRect(innerRect, courtBgPaint)

    // Double royal frame
    val outerBorder =
      Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4f
        color = navyRoyal
      }
    val innerBorder =
      Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
        color = goldRoyal
      }
    canvas.drawRect(frameRect, outerBorder)
    canvas.drawRect(innerRect, innerBorder)

    // Diagonal divider band across the center (classic mirrored playing card aesthetic)
    val dividerPaint =
      Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
        color = Color.argb(130, 196, 152, 56)
      }
    canvas.drawLine(innerRect.left, h * 0.525f, innerRect.right, h * 0.475f, dividerPaint)

    // Draw mirrored top & bottom court figures
    drawCourtHalf(canvas, card, suitColor, w, h, inverted = false)
    drawCourtHalf(canvas, card, suitColor, w, h, inverted = true)
  }

  private fun drawCourtHalf(
    canvas: Canvas,
    card: PlayingCard,
    suitColor: Int,
    w: Float,
    h: Float,
    inverted: Boolean,
  ) {
    canvas.save()
    if (inverted) {
      canvas.rotate(180f, w / 2f, h / 2f)
    }

    val accentColor = if (card.suit.isRed) navyRoyal else inkRed

    // Stylized royal cloak / shoulders
    val cloakPath =
      Path().apply {
        moveTo(w * 0.25f, h * 0.495f)
        cubicTo(w * 0.27f, h * 0.34f, w * 0.38f, h * 0.32f, w * 0.50f, h * 0.32f)
        cubicTo(w * 0.62f, h * 0.32f, w * 0.73f, h * 0.34f, w * 0.75f, h * 0.495f)
        close()
      }
    val cloakPaint =
      Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = if (card.rank == Rank.KING) accentColor else suitColor
        alpha = 215
      }
    canvas.drawPath(cloakPath, cloakPaint)

    // Gold sash / collar trim
    val sashPaint =
      Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 7f
        color = goldRoyal
      }
    canvas.drawLine(w * 0.37f, h * 0.35f, w * 0.63f, h * 0.485f, sashPaint)

    // Inner medallion shield
    val shieldPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = stockCenter }
    canvas.drawCircle(w * 0.50f, h * 0.415f, w * 0.088f, shieldPaint)
    val shieldRing =
      Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4f
        color = goldRoyal
      }
    canvas.drawCircle(w * 0.50f, h * 0.415f, w * 0.088f, shieldRing)
    drawSuitPip(canvas, card.suit, w * 0.50f, h * 0.415f, w * 0.095f, suitColor)

    // Royal Crown / Diadem / Cap
    val crownPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = goldRoyal }
    val crownStroke =
      Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
        color = inkBlack
      }
    val crownPath = Path()
    when (card.rank) {
      Rank.KING -> {
        crownPath.moveTo(w * 0.38f, h * 0.285f)
        crownPath.lineTo(w * 0.36f, h * 0.205f)
        crownPath.lineTo(w * 0.435f, h * 0.245f)
        crownPath.lineTo(w * 0.50f, h * 0.185f)
        crownPath.lineTo(w * 0.565f, h * 0.245f)
        crownPath.lineTo(w * 0.64f, h * 0.205f)
        crownPath.lineTo(w * 0.62f, h * 0.285f)
        crownPath.close()
      }
      Rank.QUEEN -> {
        crownPath.moveTo(w * 0.395f, h * 0.285f)
        crownPath.lineTo(w * 0.38f, h * 0.22f)
        crownPath.lineTo(w * 0.45f, h * 0.25f)
        crownPath.lineTo(w * 0.50f, h * 0.195f)
        crownPath.lineTo(w * 0.55f, h * 0.25f)
        crownPath.lineTo(w * 0.62f, h * 0.22f)
        crownPath.lineTo(w * 0.605f, h * 0.285f)
        crownPath.close()
      }
      else -> {
        // Jack feathered cap / heraldic crest
        crownPath.moveTo(w * 0.38f, h * 0.285f)
        crownPath.quadTo(w * 0.48f, h * 0.19f, w * 0.63f, h * 0.22f)
        crownPath.lineTo(w * 0.61f, h * 0.285f)
        crownPath.close()
      }
    }
    canvas.drawPath(crownPath, crownPaint)
    canvas.drawPath(crownPath, crownStroke)

    // Small suit pip in upper right inside court frame
    drawSuitPip(canvas, card.suit, w * 0.72f, h * 0.205f, w * 0.068f, suitColor)

    canvas.restore()
  }

  private fun drawSuitPip(
    canvas: Canvas,
    suit: Suit,
    cx: Float,
    cy: Float,
    size: Float,
    color: Int,
  ) {
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
    val half = size * 0.5f
    val path = Path()

    when (suit) {
      Suit.DIAMONDS -> {
        path.moveTo(cx, cy - half * 1.15f)
        path.quadTo(cx + half * 0.35f, cy - half * 0.35f, cx + half * 0.92f, cy)
        path.quadTo(cx + half * 0.35f, cy + half * 0.35f, cx, cy + half * 1.15f)
        path.quadTo(cx - half * 0.35f, cy + half * 0.35f, cx - half * 0.92f, cy)
        path.quadTo(cx - half * 0.35f, cy - half * 0.35f, cx, cy - half * 1.15f)
        path.close()
      }
      Suit.HEARTS -> {
        val topDip = cy - half * 0.38f
        path.moveTo(cx, cy + half * 0.95f)
        path.cubicTo(
          cx - half * 1.15f,
          cy + half * 0.25f,
          cx - half * 1.15f,
          cy - half * 0.95f,
          cx,
          topDip,
        )
        path.cubicTo(
          cx + half * 1.15f,
          cy - half * 0.95f,
          cx + half * 1.15f,
          cy + half * 0.25f,
          cx,
          cy + half * 0.95f,
        )
        path.close()
      }
      Suit.SPADES -> {
        // Upper spade blade
        path.moveTo(cx, cy - half * 1.05f)
        path.cubicTo(
          cx + half * 1.25f,
          cy - half * 0.15f,
          cx + half * 1.05f,
          cy + half * 0.72f,
          cx + half * 0.14f,
          cy + half * 0.38f,
        )
        // Stem right
        path.quadTo(cx + half * 0.16f, cy + half * 0.78f, cx + half * 0.42f, cy + half * 0.98f)
        path.lineTo(cx - half * 0.42f, cy + half * 0.98f)
        // Stem left
        path.quadTo(cx - half * 0.16f, cy + half * 0.78f, cx - half * 0.14f, cy + half * 0.38f)
        // Left blade
        path.cubicTo(
          cx - half * 1.05f,
          cy + half * 0.72f,
          cx - half * 1.25f,
          cy - half * 0.15f,
          cx,
          cy - half * 1.05f,
        )
        path.close()
      }
      Suit.CLUBS -> {
        val r = size * 0.24f
        // Top lobe
        path.addCircle(cx, cy - r * 1.12f, r, Path.Direction.CW)
        // Bottom-left lobe
        path.addCircle(cx - r * 1.02f, cy + r * 0.48f, r, Path.Direction.CW)
        // Bottom-right lobe
        path.addCircle(cx + r * 1.02f, cy + r * 0.48f, r, Path.Direction.CW)
        // Center bridge + stem
        val stemPath =
          Path().apply {
            moveTo(cx - r * 0.4f, cy)
            lineTo(cx + r * 0.4f, cy)
            lineTo(cx + r * 0.38f, cy + half * 0.68f)
            lineTo(cx + r * 0.85f, cy + half * 0.98f)
            lineTo(cx - r * 0.85f, cy + half * 0.98f)
            lineTo(cx - r * 0.38f, cy + half * 0.68f)
            close()
          }
        path.addPath(stemPath)
      }
    }

    canvas.drawPath(path, paint)
  }
}
