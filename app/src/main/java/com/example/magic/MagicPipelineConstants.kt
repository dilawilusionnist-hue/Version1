package com.example.magic

/**
 * Single source of truth for all framing guide dimensions, real-time preview thresholds,
 * ROI cropping, illumination map resolution, hand segmentation size, and pipeline tolerances.
 */
object MagicPipelineConstants {

  // Poker card physical ratio (2.5 x 3.5 inches = 5:7)
  const val CARD_ASPECT_RATIO = 5f / 7f

  // Camera guide zone (~70% screen width, exact 5:7 ratio)
  const val GUIDE_WIDTH_FRACTION = 0.70f
  const val GUIDE_HEIGHT_MAX_FRACTION = 0.78f

  // Live CameraX preview analysis (~8-10 fps, ~480px long side)
  const val PREVIEW_ANALYSIS_MAX_DIM = 480
  const val PREVIEW_ANALYSIS_INTERVAL_MS = 105L // ~9.5 fps
  const val READY_HOLD_MS = 300L
  const val PREVIEW_FLAT_W = 140
  const val PREVIEW_FLAT_H = 196

  // Live preview geometric & optical readiness thresholds
  const val MIN_CARD_SIZE_RATIO = 0.90f
  const val MAX_CARD_SIZE_RATIO = 1.05f
  const val MAX_CENTER_OFFSET_X_FRAC = 0.11f
  const val MAX_CENTER_OFFSET_Y_FRAC = 0.10f
  const val MAX_TILT_DEGREES = 10f
  const val MAX_SKEW_DEGREES = 8f
  const val MIN_ASPECT_RATIO = 0.62f
  const val MAX_ASPECT_RATIO = 0.81f
  const val MIN_LAPLACIAN_STD = 8.5
  const val MIN_SCENE_LUMA = 56.0
  const val MIN_CARD_WHITE_LUMA = 104.0

  // Capture decoding & ROI processing
  const val WORKING_PHOTO_MAX_DIM = 1600
  const val MAX_SAVE_PHOTO_DIM = 2800
  const val ROI_MARGIN_FRACTION = 0.34f
  const val VERIFY_FLAT_W = 450
  const val VERIFY_FLAT_H = 630

  // Replacement assets & lighting maps
  const val FLAT_CARD_W = 1500
  const val FLAT_CARD_H = 2100
  const val ILLUMINATION_MAP_W = 64
  const val ILLUMINATION_MAP_H = 90

  // Hand segmentation
  const val HAND_SEGMENTER_MAX_DIM = 256

  // Final card edge mask, hand proximity, grain & sharpness matching
  const val CARD_CORNER_RADIUS_FRACTION = 0.035f
  const val MASK_SUPERSAMPLE = 4
  const val FINAL_MASK_INSET_PX = 1.0f
  const val MASK_FEATHER_SIGMA = 0.65
  const val WHITE_EDGE_EXTEND_PX = 1.0f
  const val HAND_LANDMARK_RADIUS_PX = 40f
  const val HAND_MASK_FEATHER_SIGMA = 0.65
  const val PREVIEW_QUAD_SMOOTH_FRAMES = 5
  const val MIN_CORNER_ANGLE_DEG = 78f
  const val MAX_CORNER_ANGLE_DEG = 102f
  const val LOW_CONFIDENCE_EDGE_THRESHOLD = 0.28f
  const val GRAIN_INK_SCALE = 0.40f
  const val GRAIN_MAX_SIGMA = 4.2
  const val UNSHARP_AMOUNT = 0.18
  const val COVERAGE_DILATE_KERNEL = 7 // radius 3 px around old Ace red ink
  const val COVERAGE_EXPAND_PX = 2.0f

  // Verification & hard performance targets
  const val SSIM_EVAL_W = 250
  const val SSIM_EVAL_H = 350
  const val SSIM_PASS_THRESHOLD = 0.82
  const val MAX_PIPELINE_MS = 3000L
}
