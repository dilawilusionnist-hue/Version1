package com.example.model

/**
 * Position, scale, and orientation of the playing card frame relative to the captured photo bitmap.
 * - centerX, centerY: normalized [0f..1f] coordinates within the photo bitmap
 * - widthNorm: card width as a fraction of the photo bitmap width
 * - rotationDegrees: clockwise rotation around (centerX, centerY)
 */
data class CardTransform(
  val centerX: Float = 0.5f,
  val centerY: Float = 0.5f,
  val widthNorm: Float = 0.30f,
  val rotationDegrees: Float = 0f,
) {
  companion object {
    const val CARD_ASPECT_RATIO = 2.5f / 3.5f // Width / Height
  }
}
