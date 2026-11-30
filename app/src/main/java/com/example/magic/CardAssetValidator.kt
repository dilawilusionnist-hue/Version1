package com.example.magic

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.util.Log
import com.example.model.DetectedCardQuad
import com.example.model.PlayingCard
import com.example.model.Rank
import com.example.model.Suit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Validates all 52 Bicycle card assets in assets/cards/:
 * - File exists & decodes cleanly
 * - Exact 5:7 aspect ratio
 * - Identical pixel dimensions across all 52 cards (target 1500x2100)
 * - No printed corner indices or pips touching the outer card edge
 */
object CardAssetValidator {

  private const val TAG = "CardAssetValidator"

  data class CardAssetReport(
    val card: PlayingCard,
    val exists: Boolean,
    val width: Int,
    val height: Int,
    val hasExact5x7Ratio: Boolean,
    val uniformSizeMatches: Boolean,
    val borderClear: Boolean,
    val issueReason: String?,
  ) {
    val isValid: Boolean
      get() = exists && hasExact5x7Ratio && uniformSizeMatches && borderClear && issueReason == null
  }

  data class DeckValidationSummary(
    val totalCount: Int,
    val validCount: Int,
    val expectedWidth: Int,
    val expectedHeight: Int,
    val reports: List<CardAssetReport>,
  ) {
    val allValid: Boolean
      get() = totalCount == 52 && validCount == 52
  }

  fun validateAll(context: Context): DeckValidationSummary {
    val allCards =
      Suit.entries.flatMap { suit ->
        Rank.entries.map { rank -> PlayingCard(suit = suit, rank = rank) }
      }

    data class RawCheck(
      val card: PlayingCard,
      val exists: Boolean,
      val width: Int,
      val height: Int,
      val ratioOk: Boolean,
      val borderOk: Boolean,
      val borderIssue: String?,
    )

    val rawChecks =
      allCards.map { card ->
        val path = "cards/${card.assetFileName}"
        try {
          val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
          context.assets.open(path).use { BitmapFactory.decodeStream(it, null, bounds) }
          val w = bounds.outWidth
          val h = bounds.outHeight
          if (w <= 0 || h <= 0) {
            return@map RawCheck(card, false, 0, 0, false, false, "Unreadable image bounds")
          }

          val aspect = w.toFloat() / h.toFloat()
          val ratioOk = abs(aspect - DetectedCardQuad.CARD_ASPECT_RATIO) <= 0.012f

          val decodeOpts =
            BitmapFactory.Options().apply {
              inScaled = false
              inSampleSize = 1
              inPreferredConfig = Bitmap.Config.ARGB_8888
            }
          val decoded =
            context.assets.open(path).use { BitmapFactory.decodeStream(it, null, decodeOpts) }
          val (borderOk, borderIssue) =
            if (decoded == null) {
              false to "Failed bitmap decode"
            } else {
              try {
                checkBorderClear(decoded)
              } finally {
                decoded.recycle()
              }
            }

          val minResOk = w >= MagicPipelineConstants.FLAT_CARD_W && h >= MagicPipelineConstants.FLAT_CARD_H
          RawCheck(card, true, w, h, ratioOk && minResOk, borderOk, borderIssue)
        } catch (_: Exception) {
          RawCheck(card, false, 0, 0, false, false, "Missing asset $path")
        }
      }

    val validDims = rawChecks.filter { it.exists && it.width > 0 && it.height > 0 }
    val expectedSize =
      validDims
        .groupingBy { it.width to it.height }
        .eachCount()
        .maxByOrNull { it.value }
        ?.key ?: (MagicPipelineConstants.FLAT_CARD_W to MagicPipelineConstants.FLAT_CARD_H)

    val reports =
      rawChecks.map { raw ->
        val sameSize = raw.exists && raw.width == expectedSize.first && raw.height == expectedSize.second
        val minResOk = raw.width >= MagicPipelineConstants.FLAT_CARD_W && raw.height >= MagicPipelineConstants.FLAT_CARD_H
        val reason =
          when {
            !raw.exists -> raw.borderIssue ?: "Missing asset"
            !minResOk -> "Resolution ${raw.width}x${raw.height} below ${MagicPipelineConstants.FLAT_CARD_W}x${MagicPipelineConstants.FLAT_CARD_H}"
            !sameSize -> "Size ${raw.width}x${raw.height} != ${expectedSize.first}x${expectedSize.second}"
            !raw.ratioOk -> "Aspect ratio ${raw.width}x${raw.height} is not 5:7"
            !raw.borderOk -> raw.borderIssue ?: "Ink touches card edge"
            else -> null
          }
        CardAssetReport(
          card = raw.card,
          exists = raw.exists,
          width = raw.width,
          height = raw.height,
          hasExact5x7Ratio = raw.ratioOk,
          uniformSizeMatches = sameSize,
          borderClear = raw.borderOk,
          issueReason = reason,
        )
      }

    val validCount = reports.count { it.isValid }
    return DeckValidationSummary(
      totalCount = reports.size,
      validCount = validCount,
      expectedWidth = expectedSize.first,
      expectedHeight = expectedSize.second,
      reports = reports,
    )
  }

  fun validateAllInDebug(context: Context): DeckValidationSummary {
    val summary = validateAll(context)
    if (summary.allValid) {
      Log.d(
        TAG,
        "Deck verification PASSED: ${summary.validCount}/${summary.totalCount} cards " +
          "(${summary.expectedWidth}x${summary.expectedHeight}, 5:7 ratio, clean borders).",
      )
    } else {
      val issues =
        summary.reports
          .filter { !it.isValid }
          .joinToString("; ") { "${it.card.assetFileName}: ${it.issueReason}" }
      Log.e(
        TAG,
        "Deck verification FAILED (${summary.validCount}/${summary.totalCount} valid): $issues",
      )
    }
    return summary
  }

  /**
   * Checks that no printed rank/suit ink touches the outermost border strip (~1.1-1.3% rim).
   * Reads only interior sample points and the 4 thin edge strips for fast, memory-light scanning.
   */
  private fun checkBorderClear(bmp: Bitmap): Pair<Boolean, String?> {
    val w = bmp.width
    val h = bmp.height

    // Estimate cardstock background luminance from interior center bands
    var lumasSum = 0.0
    var lumasCount = 0
    val stepY = max(4, h / 20)
    val stepX = max(4, w / 20)
    var y = h / 6
    while (y < (h * 5) / 6) {
      var x = w / 6
      while (x < (w * 5) / 6) {
        val c = bmp.getPixel(x, y)
        val r = Color.red(c)
        val g = Color.green(c)
        val b = Color.blue(c)
        val luma = 0.299 * r + 0.587 * g + 0.114 * b
        if (luma > 165.0 && abs(r - g) < 20 && abs(g - b) < 20) {
          lumasSum += luma
          lumasCount++
        }
        x += stepX
      }
      y += stepY
    }
    val stockLuma = if (lumasCount > 10) lumasSum / lumasCount else 214.0

    val edgeThicknessX = (w * 0.013f).roundToInt().coerceAtLeast(2)
    val edgeThicknessY = (h * 0.011f).roundToInt().coerceAtLeast(2)
    var inkTouchCount = 0

    fun scanStrip(pixels: IntArray, count: Int) {
      for (i in 0 until count) {
        val c = pixels[i]
        val r = Color.red(c)
        val g = Color.green(c)
        val b = Color.blue(c)
        val luma = 0.299 * r + 0.587 * g + 0.114 * b
        val sat = max(r, max(g, b)) - min(r, min(g, b))
        if ((luma < stockLuma - 48.0) || (sat > 42 && luma < stockLuma - 14.0)) {
          inkTouchCount++
        }
      }
    }

    val topBottomBuf = IntArray(w * edgeThicknessY)
    bmp.getPixels(topBottomBuf, 0, w, 0, 0, w, edgeThicknessY)
    scanStrip(topBottomBuf, topBottomBuf.size)
    bmp.getPixels(topBottomBuf, 0, w, 0, h - edgeThicknessY, w, edgeThicknessY)
    scanStrip(topBottomBuf, topBottomBuf.size)

    val midH = (h - 2 * edgeThicknessY).coerceAtLeast(0)
    if (midH > 0) {
      val leftRightBuf = IntArray(edgeThicknessX * midH)
      bmp.getPixels(leftRightBuf, 0, edgeThicknessX, 0, edgeThicknessY, edgeThicknessX, midH)
      scanStrip(leftRightBuf, leftRightBuf.size)
      bmp.getPixels(
        leftRightBuf,
        0,
        edgeThicknessX,
        w - edgeThicknessX,
        edgeThicknessY,
        edgeThicknessX,
        midH,
      )
      scanStrip(leftRightBuf, leftRightBuf.size)
    }

    val maxAllowedTouchPx = ((w.toLong() * h.toLong()) / 80_000L).toInt().coerceAtLeast(16)
    return if (inkTouchCount > maxAllowedTouchPx) {
      false to "Ink touches border ($inkTouchCount px)"
    } else {
      true to null
    }
  }
}
