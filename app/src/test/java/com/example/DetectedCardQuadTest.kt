package com.example

import com.example.model.DetectedCardQuad
import com.example.model.PointF2D
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DetectedCardQuadTest {

  @Test
  fun expandedQuadPushesCornersOutwardAndClampsToBounds() {
    val quad =
      DetectedCardQuad(
        topLeft = PointF2D(0.30f, 0.30f),
        topRight = PointF2D(0.70f, 0.30f),
        bottomRight = PointF2D(0.70f, 0.70f),
        bottomLeft = PointF2D(0.30f, 0.70f),
      )
    val expanded = quad.expanded(0.05f)
    assertTrue(expanded.topLeft.x < quad.topLeft.x)
    assertTrue(expanded.topLeft.y < quad.topLeft.y)
    assertTrue(expanded.topRight.x > quad.topRight.x)
    assertTrue(expanded.bottomRight.y > quad.bottomRight.y)
    assertEquals(0.29f, expanded.topLeft.x, 1e-4f)
    assertEquals(0.71f, expanded.bottomRight.x, 1e-4f)
  }

  @Test
  fun cardAspectRatioMatchesFiveBySevenPokerStandard() {
    assertEquals(5f / 7f, DetectedCardQuad.CARD_ASPECT_RATIO, 1e-5f)
  }
}
