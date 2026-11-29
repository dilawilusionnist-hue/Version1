package com.example.model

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

  companion object {
    const val CARD_ASPECT_RATIO = 2.5f / 3.5f
  }
}
