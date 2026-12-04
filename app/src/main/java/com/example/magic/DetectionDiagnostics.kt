package com.example.magic

/**
 * Detection behavior selector:
 * - [CLASSIC] (default): Restored permissive pre-hardening live red/green gates and blank-card
 *   checks so valid hand-held blank white cards (including bottom thumb holds, natural tilt, and
 *   warm/pinkish indoor light) pass reliably.
 * - [ENHANCED]: Runs additional glare, border-flatness, stain, and tight framing checks as strictly
 *   non-blocking soft advisories that never block the green Ready state or camera shutter.
 */
enum class DetectionMode(val label: String) {
  CLASSIC("Blank white card"),
  ENHANCED("Enhanced"),
  JOKER("Joker"),
  ;

  companion object {
    fun fromStorage(raw: String?): DetectionMode =
      entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: CLASSIC
  }
}

data class CardDetectionDebugInfo(
  val mode: DetectionMode = DetectionMode.CLASSIC,
  val thresholdSummary: String = "Canny 28/88 | White>=80",
  val cornersFound: Int = 0,
  val aspectRatio: Float = 0f,
  val tiltDeg: Float = 0f,
  val skewDeg: Float = 0f,
  val areaPercentOfGuide: Float = 0f,
  val areaPercentOfFrame: Float = 0f,
  val edgeSupport: Float = 0f,
  val edgeSharpness: Double? = null,
  val curvatureFrac: Float = 0f,
  val blankScore: String = "n/a",
  val failingGate: String = "NONE",
  val softAdvisory: String? = null,
)
