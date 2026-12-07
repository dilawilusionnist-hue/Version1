package com.example.magic

/**
 * Single source of truth for all framing guide dimensions, real-time blank-card preview
 * thresholds, ROI cropping, illumination map resolution, hand/occluder masking, and tolerances.
 */
object MagicPipelineConstants {

  // Poker card physical ratio (2.5 x 3.5 inches = 5:7)
  const val CARD_ASPECT_RATIO = 5f / 7f

  // Camera guide zone (70% screen width, exact 5:7 ratio)
  const val GUIDE_WIDTH_FRACTION = 0.70f
  const val GUIDE_HEIGHT_MAX_FRACTION = 0.78f

  // Live CameraX preview analysis (~8-10 fps, ~480px long side)
  const val PREVIEW_ANALYSIS_MAX_DIM = 480
  const val PREVIEW_ANALYSIS_INTERVAL_MS = 105L // ~9.5 fps
  const val READY_HOLD_MS = 300L
  const val AUTO_CAPTURE_HOLD_MS = 500L
  const val PREVIEW_FLAT_W = 140
  const val PREVIEW_FLAT_H = 196

  // Live preview geometric, uniform blank-white & optical readiness thresholds
  const val MIN_CARD_SIZE_RATIO = 0.90f
  const val MAX_CARD_SIZE_RATIO = 1.05f
  const val MAX_CENTER_OFFSET_X_FRAC = 0.11f
  const val MAX_CENTER_OFFSET_Y_FRAC = 0.10f
  const val MAX_TILT_DEGREES = 10f
  const val MAX_SKEW_DEGREES = 8f
  const val MIN_ASPECT_RATIO = 0.62f
  const val MAX_ASPECT_RATIO = 0.81f
  const val MIN_EDGE_SHARPNESS = 0.14
  const val MIN_LAPLACIAN_STD = 5.5
  const val MIN_SCENE_LUMA = 56.0
  const val MIN_CARD_WHITE_LUMA = 104.0
  const val MIN_PREVIEW_EDGE_CONTRAST_SUPPORT = 0.28f

  // Restored Classic (default) permissive live & capture gates for handheld blank cards
  const val CLASSIC_MIN_CARD_SIZE_RATIO = 0.74f
  const val CLASSIC_MAX_CARD_SIZE_RATIO = 1.18f
  const val CLASSIC_MAX_CENTER_OFFSET_X_FRAC = 0.20f
  const val CLASSIC_MAX_CENTER_OFFSET_Y_FRAC = 0.20f
  const val CLASSIC_MAX_TILT_DEGREES = 22f
  const val CLASSIC_MAX_SKEW_DEGREES = 18f
  const val CLASSIC_MIN_CORNER_ANGLE_DEG = 64f
  const val CLASSIC_MAX_CORNER_ANGLE_DEG = 116f
  const val CLASSIC_MIN_ASPECT_RATIO = 0.56f
  const val CLASSIC_MAX_ASPECT_RATIO = 0.88f
  const val CLASSIC_MIN_EDGE_SHARPNESS = 0.075
  const val CLASSIC_MIN_SCENE_LUMA = 44.0
  const val CLASSIC_MIN_CARD_WHITE_LUMA = 80.0
  const val CLASSIC_MIN_PREVIEW_EDGE_CONTRAST_SUPPORT = 0.16f
  const val CLASSIC_LOW_CONFIDENCE_EDGE_THRESHOLD = 0.16f
  const val CLASSIC_BLANK_MAX_LOCAL_INK_RATIO = 0.048
  const val CLASSIC_BLANK_MAX_DETRENDED_LUMA_STD = 18.0
  const val CLASSIC_BLANK_MAX_CHROMA_SPREAD = 78.0
  const val CLASSIC_BLANK_MAX_CHROMA_RATIO = 0.36

  // Blank-card uniformity thresholds (rejects printed faces & textured surfaces)
  const val BLANK_CARD_MAX_INK_RATIO = 0.032
  const val BLANK_CARD_MAX_LUMA_STD = 21.0
  const val BLANK_CARD_MAX_CHROMA_SPREAD = 32.0

  // Capture decoding & ROI processing
  const val WORKING_PHOTO_MAX_DIM = 1600
  const val MAX_SAVE_PHOTO_DIM = 2800
  const val ROI_MARGIN_FRACTION = 0.34f
  const val VERIFY_FLAT_W = 450
  const val VERIFY_FLAT_H = 630

  // Printed card ink layer & lighting maps
  const val FLAT_CARD_W = 1500
  const val FLAT_CARD_H = 2100
  const val ILLUMINATION_MAP_W = 64
  const val ILLUMINATION_MAP_H = 90
  const val ASSET_BORDER_CROP_FRAC = 0.026f

  // Hand & occluder segmentation
  const val HAND_SEGMENTER_MAX_DIM = 256
  const val HAND_CHROMA_WORK_MAX_DIM = 320
  const val HAND_LANDMARK_RADIUS_PX = 15f
  const val HAND_QUAD_PROXIMITY_PX = 15f
  const val HAND_CLOSE_CARD_WIDTH_FRAC = 0.02f
  const val HAND_MASK_CONTOUR_FEATHER_PX = 1.25f
  const val HAND_BOUNDARY_COLLAR_RADIUS_PX = 5
  const val OCCLUDER_LAB_DIST_THRESHOLD = 21.0
  const val HAND_PAPER_CHROMA_DIFF_MIN = 11.5
  const val OCCLUDER_GROW_PX = 2
  const val HAND_MASK_FEATHER_SIGMA = 1.25
  const val PERIMETER_LEFTOVER_RING_PX = 6

  // Finger shadow & card depth realism
  const val FINGER_SHADOW_BLUR_SIGMA = 8.0
  const val FINGER_SHADOW_OPACITY = 0.15f
  const val FINGER_SHADOW_OFFSET_X = 1
  const val FINGER_SHADOW_OFFSET_Y = 2
  const val CONTACT_SHADOW_OPACITY = 0.14f
  const val CONTACT_SHADOW_BLUR_SIGMA = 5.0
  const val CARD_THICKNESS_EDGE_ALPHA = 0.15f

  // Final card edge mask, grain & sharpness matching
  const val CARD_CORNER_RADIUS_FRACTION = 0.035f
  const val MASK_SUPERSAMPLE = 4
  const val FINAL_MASK_INSET_PX = 1.0f
  const val MASK_FEATHER_SIGMA = 0.50
  const val WHITE_EDGE_EXTEND_PX = 1.0f
  const val PREVIEW_QUAD_SMOOTH_FRAMES = 5
  const val MIN_CORNER_ANGLE_DEG = 78f
  const val MAX_CORNER_ANGLE_DEG = 102f
  const val LOW_CONFIDENCE_EDGE_THRESHOLD = 0.28f
  const val GRAIN_INK_SCALE = 0.40f
  const val GRAIN_MAX_SIGMA = 4.2
  const val UNSHARP_AMOUNT = 0.0
  const val INK_EDGE_SOFTNESS_SIGMA = 0.65
  const val PAPER_GRAIN_SHOWTHROUGH_FRAC = 0.45f

  // Feature flags (No-Regression guard: toggleable for A/B verification)
  const val ENABLE_BURST_SHARPNESS_SELECT = true
  const val ENABLE_AE_AF_LOCK = true
  const val ENABLE_GLARE_NONFLAT_HINTS = true
  const val ENABLE_SPECK_INPAINTING = true
  const val ENABLE_PAPER_TEXTURE_REMOVAL = true
  const val ENABLE_REALISTIC_PRINT_FINISH = true

  // Camera burst & blank-card defect thresholds
  const val BURST_CAPTURE_COUNT = 3
  const val BURST_CAPTURE_BUDGET_MS = 320L
  const val GLARE_SATURATED_MAX_FRAC = 0.045
  const val CREASE_SPECK_MAX_WIDTH_FRAC = 0.015
  const val LARGE_STAIN_MAX_FRAC = 0.025
  const val MAX_BORDER_CURVE_DEV_FRAC = 0.042f

  // Verification & hard performance targets
  const val SSIM_EVAL_W = 250
  const val SSIM_EVAL_H = 350
  const val SSIM_PASS_THRESHOLD = 0.82
  const val MAX_PIPELINE_MS = 3000L

  // Debug image file names (saved ONLY in app private storage, never MediaStore)
  val DEBUG_IMAGE_NAMES = listOf(
    "detected_quad.png",
    "flat_card.png",
    "illumination_map.png",
    "occluder_mask.png",
    "final_result.png",
  )

  // Joker Mode (reference-card feature detection & Cover-Not-Multiply replacement)
  const val JOKER_MIN_INLIERS = 20
  const val JOKER_MAX_TILT_DEGREES = 35f
  const val JOKER_MAX_SKEW_DEGREES = 28f
  const val JOKER_MIN_ASPECT_RATIO = 0.48f
  const val JOKER_MAX_ASPECT_RATIO = 0.96f
  const val JOKER_MIN_CORNER_ANGLE_DEG = 50f
  const val JOKER_MAX_CORNER_ANGLE_DEG = 130f
  const val JOKER_MIN_AREA_FRAC = 0.06f
  const val JOKER_MAX_AREA_FRAC = 0.94f
  const val JOKER_READY_HOLD_MS = 200L
  const val JOKER_PREVIEW_MAX_DIM = 640
  const val JOKER_CAPTURE_MAX_DIM = 960
  const val JOKER_LEAK_DILATE_PX = 4

  // Shared unified pipeline speed, geometry, hand-clamp, review & debug-pack thresholds
  const val UNIFIED_MAX_WORK_W = 600
  const val UNIFIED_QUAD_EXPAND_MAX_PX = 1.5f
  const val UNIFIED_HAND_QUAD_RADIUS_PX = 40f
  const val UNIFIED_CARD_MASK_INSET_PX = 0.0f
  const val UNIFIED_CARD_MASK_FEATHER_PX = 1.0f
  const val UNIFIED_INK_CHROMA_BOOST = 1.14f
  const val UNIFIED_INK_BLACK_LIFT_SCALE = 0.16f
  const val REVIEW_OUTLINE_IOU_MIN = 0.99
  const val REVIEW_FACE_REAL_AREA_MAX = 1.03
  const val REVIEW_MARGIN_INTERIOR_MAX_COLOR_DELTA = 14.0
  const val REVIEW_RESIDUE_MAX_RATIO = 0.008
  const val REVIEW_MAX_RETRIES = 2
  const val DEBUG_PACK_MAX_ENTRIES = 20
  const val HARD_PIPELINE_BUDGET_MS = 2000L
  const val TARGET_PIPELINE_BUDGET_MS = 1200L
}
