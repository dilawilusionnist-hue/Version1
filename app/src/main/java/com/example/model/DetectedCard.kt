package com.example.model

import com.example.magic.MagicPipelineConstants
import kotlin.math.atan2
import kotlin.math.hypot

data class PointF2D(
  val x: Float,
  val y: Float,
)

/**
 * Normalized [0f..1f] 4-corner perspective quad of the detected playing card in the captured photo.
 * Ordered clockwise: topLeft -> topRight -> bottomRight -> bottomLeft.
 */
data class DetectedCardQuad(
  val topLeft: PointF2D,
  val topRight: PointF2D,
  val bottomRight: PointF2D,
  val bottomLeft: PointF2D,
) {
  fun expanded(factor: Float = 0.028f): DetectedCardQuad {
    val cx = (topLeft.x + topRight.x + bottomRight.x + bottomLeft.x) * 0.25f
    val cy = (topLeft.y + topRight.y + bottomRight.y + bottomLeft.y) * 0.25f
    fun push(p: PointF2D): PointF2D =
      PointF2D(
        x = (cx + (p.x - cx) * (1f + factor)).coerceIn(0f, 1f),
        y = (cy + (p.y - cy) * (1f + factor)).coerceIn(0f, 1f),
      )
    return DetectedCardQuad(
      topLeft = push(topLeft),
      topRight = push(topRight),
      bottomRight = push(bottomRight),
      bottomLeft = push(bottomLeft),
    )
  }

  fun isValidConvexQuad(): Boolean {
    val pts = listOf(topLeft, topRight, bottomRight, bottomLeft)
    var pos = 0
    var neg = 0
    for (i in 0 until 4) {
      val a = pts[i]
      val b = pts[(i + 1) % 4]
      val c = pts[(i + 2) % 4]
      val cross = (b.x - a.x) * (c.y - b.y) - (b.y - a.y) * (c.x - a.x)
      if (cross > 1e-5f) pos++ else if (cross < -1e-5f) neg++
    }
    return (pos == 4 || neg == 4)
  }

  companion object {
    const val CARD_ASPECT_RATIO = MagicPipelineConstants.CARD_ASPECT_RATIO

    /**
     * Orders 4 portrait-card corners deterministically as topLeft -> topRight -> bottomRight -> bottomLeft
     * without duplicating ordering logic across analyzers/processors.
     */
    fun orderPortraitQuad(pts: List<PointF2D>): DetectedCardQuad {
      require(pts.size == 4) { "Expected 4 corner points, got ${pts.size}" }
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
}

enum class ProcessingProgressStage(val label: String) {
  DETECTING("Detecting"),
  REPLACING("Printing"),
  FINISHING("Finishing"),
}

data class PipelineTimings(
  val decodeMs: Long,
  val detectMs: Long,
  val warpMs: Long,
  val compositeMs: Long,
  val totalMs: Long,
  val reviewMs: Long = 0L,
) {
  fun formatCompact(): String =
    if (reviewMs > 0L) {
      "decode ${decodeMs}ms · detect ${detectMs}ms · warp ${warpMs}ms · comp ${compositeMs}ms · rev ${reviewMs}ms · total ${totalMs}ms"
    } else {
      "decode ${decodeMs}ms · detect ${detectMs}ms · warp ${warpMs}ms · comp ${compositeMs}ms · total ${totalMs}ms"
    }
}


val DetectedCardQuad.center: PointF2D
  get() = PointF2D(
    (topLeft.x + topRight.x + bottomRight.x + bottomLeft.x) * 0.25f,
    (topLeft.y + topRight.y + bottomRight.y + bottomLeft.y) * 0.25f
  )

data class GuideBoxNormalized(
  val centerX: Float = 0.5f,
  val centerY: Float = 0.5f,
  val width: Float = 0.7f,
  val height: Float = 0.98f,
)

enum class CardReadinessState {
  LOOKING,
  HOLD_STEADY,
  READY,
}

data class LiveAnalysisState(
  val cardDetected: Boolean,
  val smoothedQuad: DetectedCardQuad?,
  val readiness: CardReadinessState,
  val tipText: String,
  val isStableForAutoCapture: Boolean = false,
  val diagnostics: com.example.magic.CardDetectionDebugInfo? = null,
)
