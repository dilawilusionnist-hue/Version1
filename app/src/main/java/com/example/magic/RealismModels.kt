package com.example.magic

import android.graphics.Bitmap

enum class RealismVerdict(val label: String) {
  GREEN("GREEN"),
  ORANGE("ORANGE"),
  RED("RED"),
}

enum class RealismCheckId(val code: String, val displayName: String, val weight: Int, val critical: Boolean) {
  UNTOUCHED_OUTSIDE("A", "Untouched Outside", 22, true),
  ONE_EDGE("B", "One Edge", 12, true),
  OUTLINE("C", "Outline", 10, true),
  FACE_COMPLETE("D", "Face Complete", 10, true),
  NO_RESIDUE("E", "No Residue", 10, true),
  COLOR_AND_LIGHT("F", "Color & Light", 10, true),
  SHARPNESS("G", "Sharpness", 6, false),
  GRAIN("H", "Grain", 8, false),
  FINGERS("I", "Fingers", 8, true),
  ARTIFACTS("J", "Artifacts", 4, false),
}

data class RealismCheckItem(
  val id: RealismCheckId,
  val passed: Boolean,
  val score: Int,
  val metricText: String,
  val reason: String,
)

enum class InspectZoneType(val shortLabel: String) {
  TOP_LEFT("TL Corner"),
  TOP_RIGHT("TR Corner"),
  BOTTOM_RIGHT("BR Corner"),
  BOTTOM_LEFT("BL Corner"),
  THUMB_EDGE("Thumb Edge"),
  INDEX_CORNER("Index 3x"),
}

data class RealismZoneCrop(
  val zone: InspectZoneType,
  val generatedCrop: Bitmap,
  val originalCrop: Bitmap,
)

data class RealismReport(
  val score: Int,
  val verdict: RealismVerdict,
  val checks: List<RealismCheckItem>,
  val heatmapBitmap: Bitmap?,
  val zoneCrops: List<RealismZoneCrop>,
  val outsideChangedPct: Double,
  val outlineIoU: Double,
  val faceSsim: Double,
  val residueRatio: Double,
  val colorDeltaE: Double,
  val sharpnessRatio: Double,
  val grainRatio: Double,
  val handCoreMaxDiff: Int,
  val checkMs: Long,
  val attemptsUsed: Int = 1,
) {
  val failedChecks: List<RealismCheckItem>
    get() = checks.filter { !it.passed }

  val failureSummary: String
    get() =
      if (failedChecks.isEmpty()) "All checks passed"
      else failedChecks.joinToString(" | ") { "${it.id.code}. ${it.id.displayName}: ${it.reason}" }
}
