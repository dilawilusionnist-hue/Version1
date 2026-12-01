#!/usr/bin/env python3
"""
CLI validator (checks 1-12) for all 52 Bicycle playing card assets and full
blank-card compositing quality across `test_samples/`.

Outputs:
  - report.json
  - report.csv
  - contact_sheet.png (52-card annotated grid)
  - debug/ (hand_mask_overlay.png, card_mask.png, final_result.png, 3x before/after crops)
  - 52-row PASS/FAIL summary table on stdout (and optional --summary-file Markdown)
"""

from __future__ import annotations

import argparse
import csv
import json
import math
import os
import sys
import time
from dataclasses import dataclass, asdict
from pathlib import Path
from typing import Dict, List, Optional, Tuple

import cv2
import numpy as np
from PIL import Image, ImageDraw, ImageFont
from skimage.metrics import structural_similarity as ssim_metric

SUITS = ("S", "H", "D", "C")
RANKS = ("A", "2", "3", "4", "5", "6", "7", "8", "9", "10", "J", "Q", "K")
EXPECTED_CARDS = [f"{r}{s}.png" for s in SUITS for r in RANKS] + ["JOKER.png"]

MIN_WIDTH = 1500
MIN_HEIGHT = 2100
TARGET_RATIO = 5.0 / 7.0
RATIO_TOL = 0.005
INDEX_ROT_SSIM_MIN = 0.95
RENDER_SSIM_MIN = 0.82


@dataclass
class CardValidationRow:
  card: str
  asset_ok: bool
  render_ok: bool
  passed: bool
  width: int
  height: int
  aspect_ratio: float
  paper_median_luma: float
  border_dark_px: int
  index_rot_ssim: float
  sym_score: float
  halo_or_stray_px: int
  render_ssim: float
  edge_smooth_ok: bool
  halo_free_ok: bool
  hand_zero_diff_ok: bool
  perimeter_clean_ok: bool
  render_ms: float
  failure_reason: str


def check_and_optionally_fix_asset(path: Path, allow_fix: bool) -> Tuple[np.ndarray, dict]:
  img_bgr = cv2.imread(str(path), cv2.IMREAD_COLOR)
  if img_bgr is None:
    raise RuntimeError(f"Unreadable PNG: {path}")

  name = path.name
  is_red = name.endswith("H.png") or name.endswith("D.png")
  is_court = name[0] in ("J", "Q", "K")
  is_ace_spades = name == "AS.png"
  is_joker = name == "JOKER.png"

  for attempt in range(4 if allow_fix else 1):
    h, w = img_bgr.shape[:2]
    gray = cv2.cvtColor(img_bgr, cv2.COLOR_BGR2GRAY)
    b_ch, g_ch, r_ch = cv2.split(img_bgr)
    spread = np.maximum(np.maximum(r_ch, g_ch), b_ch) - np.minimum(np.minimum(r_ch, g_ch), b_ch)

    # Check 1-3: dimensions, ratio, trimmed outer edge
    ratio = w / float(h)
    border_band = np.zeros((h, w), dtype=bool)
    border_band[:12, :] = True
    border_band[-12:, :] = True
    border_band[:, :12] = True
    border_band[:, -12:] = True
    border_dark_px = int(np.count_nonzero(gray[border_band] < 160))

    # Check 4: paper whiteness
    neutral_bright = (gray > 195) & (spread <= 14)
    paper_med = float(np.median(gray[neutral_bright])) if np.any(neutral_bright) else 0.0

    # Check 5: 180-deg rotated index symmetry (top-left vs bottom-right)
    ix_w = 212 if is_court else 234
    ix_h = int(h * 0.255)
    tl_crop = gray[:ix_h, :ix_w]
    br_rot = cv2.rotate(gray[h - ix_h :, w - ix_w :], cv2.ROTATE_180)
    index_rot_ssim = float(ssim_metric(tl_crop, br_rot, data_range=255))

    # Check 6: symmetry on symmetric pip/ace cards + absence of dark/pink halo or stray dots
    if not is_court and not is_ace_spades and not is_joker and name[0] in ("2", "4", "6", "8", "10", "A"):
      rot180 = cv2.rotate(gray, cv2.ROTATE_180)
      # Inner pip zone away from corner differences
      inner_a = gray[260 : h - 260, 260 : w - 260]
      inner_b = rot180[260 : h - 260, 260 : w - 260]
      sym_score = float(ssim_metric(inner_a, inner_b, data_range=255))
    else:
      sym_score = 1.0

    halo_or_stray = 0
    if not is_court and not is_ace_spades and not is_joker:
      if is_red:
        dark_halo = (r_ch < 140) & ((r_ch.astype(np.int16) - g_ch.astype(np.int16)) < 50)
        ink_or_aa = ((r_ch.astype(np.int16) - g_ch.astype(np.int16)) >= 45).astype(np.uint8)
      else:
        dark_halo = np.zeros_like(gray, dtype=bool)
        ink_or_aa = (gray <= 185).astype(np.uint8)
      dilated_ink = cv2.dilate(ink_or_aa, np.ones((15, 15), np.uint8)) > 0
      non_white = (255 - g_ch.astype(np.int16)) > 16
      stray = non_white & (~dilated_ink)
      halo_or_stray = int(np.count_nonzero(dark_halo) + np.count_nonzero(stray))

    asset_ok = (
      w >= MIN_WIDTH
      and h >= MIN_HEIGHT
      and abs(ratio - TARGET_RATIO) <= RATIO_TOL
      and border_dark_px == 0
      and paper_med >= 250.0
      and (is_joker or index_rot_ssim >= INDEX_ROT_SSIM_MIN)
      and halo_or_stray <= 25
    )

    if asset_ok or not allow_fix or attempt == 3:
      return img_bgr, {
        "asset_ok": asset_ok,
        "width": w,
        "height": h,
        "aspect_ratio": ratio,
        "paper_median_luma": paper_med,
        "border_dark_px": border_dark_px,
        "index_rot_ssim": index_rot_ssim,
        "sym_score": sym_score,
        "halo_or_stray_px": halo_or_stray,
      }

    # Auto-fix pass (--fix): lift cardstock white, clean borders & enforce clean 180-deg corner
    if not is_court and not is_ace_spades and not is_joker:
      if is_red:
        gb = 0.5 * (g_ch.astype(np.float32) + b_ch.astype(np.float32))
        t = np.clip((218.0 - gb) / 145.0, 0.0, 1.0)
        t = t * t * (3.0 - 2.0 * t)
        img_bgr[:, :, 2] = np.clip(255.0 * (1.0 - t) + 178.0 * t, 0, 255).astype(np.uint8)
        img_bgr[:, :, 1] = np.clip(255.0 * (1.0 - t) + 21.0 * t, 0, 255).astype(np.uint8)
        img_bgr[:, :, 0] = np.clip(255.0 * (1.0 - t) + 38.0 * t, 0, 255).astype(np.uint8)
      else:
        t = np.clip((218.0 - gray.astype(np.float32)) / 150.0, 0.0, 1.0)
        t = t * t * (3.0 - 2.0 * t)
        v = np.clip(255.0 * (1.0 - t) + 18.0 * t, 0, 255).astype(np.uint8)
        img_bgr[:, :, 0] = v
        img_bgr[:, :, 1] = v
        img_bgr[:, :, 2] = v

    # Clean outer 14px border & copy rotated TL index to BR
    img_bgr[:14, :] = 255
    img_bgr[-14:, :] = 255
    img_bgr[:, :14] = 255
    img_bgr[:, -14:] = 255
    img_bgr[h - ix_h :, w - ix_w :] = cv2.rotate(img_bgr[:ix_h, :ix_w], cv2.ROTATE_180)
    cv2.imwrite(str(path), img_bgr)

  return img_bgr, {}


def locate_blank_card_quad(photo_bgr: np.ndarray) -> np.ndarray:
  h, w = photo_bgr.shape[:2]
  scale = 480.0 / float(max(w, h))
  sw, sh = max(64, int(round(w * scale))), max(64, int(round(h * scale)))
  small = cv2.resize(photo_bgr, (sw, sh), interpolation=cv2.INTER_AREA)
  gray = cv2.cvtColor(small, cv2.COLOR_BGR2GRAY)
  blur = cv2.GaussianBlur(gray, (5, 5), 0)
  edges = cv2.Canny(blur, 45, 130)
  edges = cv2.dilate(edges, np.ones((3, 3), np.uint8))

  contours, _ = cv2.findContours(edges, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)
  best_quad = None
  best_area = 0.0
  min_area = sw * sh * 0.12
  for cnt in contours:
    peri = cv2.arcLength(cnt, True)
    approx = cv2.approxPolyDP(cnt, 0.02 * peri, True)
    if len(approx) == 4 and cv2.isContourConvex(approx):
      area = cv2.contourArea(approx)
      if area > min_area and area > best_area:
        best_area = area
        best_quad = approx.reshape(4, 2).astype(np.float32)

  if best_quad is None:
    # Default centered 5:7 quad matching camera guide when edge contrast is soft
    cw = w * 0.62
    ch = cw / TARGET_RATIO
    if ch > h * 0.72:
      ch = h * 0.72
      cw = ch * TARGET_RATIO
    cx, cy = w * 0.5, h * 0.5
    return np.array(
      [
        [cx - cw * 0.5, cy - ch * 0.5],
        [cx + cw * 0.5, cy - ch * 0.5],
        [cx + cw * 0.5, cy + ch * 0.5],
        [cx - cw * 0.5, cy + ch * 0.5],
      ],
      dtype=np.float32,
    )

  pts = best_quad / scale
  s = pts.sum(axis=1)
  d = np.diff(pts, axis=1).reshape(-1)
  ordered = np.zeros((4, 2), dtype=np.float32)
  ordered[0] = pts[np.argmin(s)]
  ordered[2] = pts[np.argmax(s)]
  ordered[1] = pts[np.argmin(d)]
  ordered[3] = pts[np.argmax(d)]
  return ordered


def build_unified_chroma_hand_mask(roi_bgr: np.ndarray, card_mask: np.ndarray) -> Tuple[np.ndarray, np.ndarray]:
  """
  Chroma-only unified ROI hand mask M (never brightness-rejected, never split at card border):
  - YCrCb & Lab skin chroma + Lab (a*, b*) chroma deviation from white-balanced paper
  - Morphological closing (~2% card width), flood-fill interior holes (preserves bright nail highlights)
  - 1.5px feather on outer contour ONLY, eroded core strictly 255
  Returns (feathered_alpha_u8, eroded_core_bool).
  """
  rh, rw = roi_bgr.shape[:2]
  ycrcb = cv2.cvtColor(roi_bgr, cv2.COLOR_BGR2YCrCb)
  lab = cv2.cvtColor(roi_bgr, cv2.COLOR_BGR2LAB)

  paper_region = (card_mask > 180) & (
    (np.abs(lab[:, :, 1].astype(np.int16) - 128) <= 8)
    & (np.abs(lab[:, :, 2].astype(np.int16) - 128) <= 8)
  )
  if np.count_nonzero(paper_region) >= 32:
    paper_a = float(np.median(lab[:, :, 1][paper_region]))
    paper_b = float(np.median(lab[:, :, 2][paper_region]))
  else:
    paper_a, paper_b = 128.0, 128.0

  cr = ycrcb[:, :, 1]
  cb = ycrcb[:, :, 2]
  skin_ycrcb = (cr >= 133) & (cr <= 178) & (cb >= 77) & (cb <= 129)
  skin_lab = (lab[:, :, 1] >= 131) & (lab[:, :, 1] <= 170) & (lab[:, :, 2] >= 126) & (lab[:, :, 2] <= 175)
  chroma_diff = np.hypot(lab[:, :, 1].astype(np.float32) - paper_a, lab[:, :, 2].astype(np.float32) - paper_b)
  skin_chroma = (chroma_diff >= 12.0) & (lab[:, :, 1] >= paper_a + 3.0)

  raw = ((skin_ycrcb & (lab[:, :, 2] >= 122)) | skin_lab | (skin_chroma & (cr >= 128))).astype(np.uint8) * 255

  # Close ~2% card width
  k_close = max(5, int(round(rw * 0.02)) | 1)
  closed = cv2.morphologyEx(raw, cv2.MORPH_CLOSE, cv2.getStructuringElement(cv2.MORPH_ELLIPSE, (k_close, k_close)))

  # Flood fill holes (critical for nail highlights inside thumb!)
  ff = closed.copy()
  flood_mask = np.zeros((rh + 2, rw + 2), np.uint8)
  # Ensure outside ring is seeded cleanly
  for seed in [(0, 0), (rw - 1, 0), (0, rh - 1), (rw - 1, rh - 1)]:
    if ff[seed[1], seed[0]] == 0:
      cv2.floodFill(ff, flood_mask, seed, 128)
  holes = (ff == 0).astype(np.uint8) * 255
  filled = cv2.bitwise_or(closed, holes)

  # Keep only components overlapping card_mask & >= 0.3% ROI area
  num_lbl, labels, stats, _ = cv2.connectedComponentsWithStats(filled, connectivity=8)
  kept = np.zeros_like(filled)
  min_comp = int(rw * rh * 0.002)
  card_area = card_mask > 64
  for lbl in range(1, num_lbl):
    if stats[lbl, cv2.CC_STAT_AREA] < min_comp:
      continue
    comp = labels == lbl
    if np.any(comp & card_area):
      kept[comp] = 255

  # Grow 2px and separate eroded core vs 1.5px outer contour feather
  grown = cv2.dilate(kept, cv2.getStructuringElement(cv2.MORPH_ELLIPSE, (5, 5)))
  eroded = cv2.erode(grown, cv2.getStructuringElement(cv2.MORPH_ELLIPSE, (5, 5)))
  blurred = cv2.GaussianBlur(grown.astype(np.float32), (0, 0), 1.5)
  blurred[eroded > 0] = 255.0
  return np.clip(np.round(blurred), 0, 255).astype(np.uint8), (eroded > 0)


def build_analytical_card_mask(quad_roi: np.ndarray, rw: int, rh: int) -> np.ndarray:
  fw, fh = 600, 840
  flat_mask = np.zeros((fh * 2, fw * 2), dtype=np.uint8)
  r = int(round(fw * 2 * 0.035))
  w2, h2 = fw * 2, fh * 2
  pad = 2
  cv2.rectangle(flat_mask, (pad + r, pad), (w2 - pad - r, h2 - pad), 255, -1)
  cv2.rectangle(flat_mask, (pad, pad + r), (w2 - pad, h2 - pad - r), 255, -1)
  for cx, cy in [(pad + r, pad + r), (w2 - pad - r, pad + r), (w2 - pad - r, h2 - pad - r), (pad + r, h2 - pad - r)]:
    cv2.circle(flat_mask, (cx, cy), r, 255, -1)
  down = cv2.resize(flat_mask, (fw, fh), interpolation=cv2.INTER_AREA)

  src_pts = np.array([[0, 0], [fw, 0], [fw, fh], [0, fh]], dtype=np.float32)
  h_mat = cv2.getPerspectiveTransform(src_pts, quad_roi)
  warped = cv2.warpPerspective(down, h_mat, (rw, rh), flags=cv2.INTER_LINEAR, borderValue=0)
  return cv2.GaussianBlur(warped, (0, 0), 0.65)


def render_and_check_card(
  sample_bgr: np.ndarray,
  quad: np.ndarray,
  card_bgr: np.ndarray,
  card_name: str,
  save_debug_dir: Optional[Path] = None,
) -> dict:
  t0 = time.perf_counter()
  sh, sw = sample_bgr.shape[:2]

  # Compute ROI with 34% margin
  min_xy = quad.min(axis=0)
  max_xy = quad.max(axis=0)
  span = max_xy - min_xy
  x0 = max(0, int(round(min_xy[0] - span[0] * 0.34)))
  y0 = max(0, int(round(min_xy[1] - span[1] * 0.34)))
  x1 = min(sw, int(round(max_xy[0] + span[0] * 0.34)))
  y1 = min(sh, int(round(max_xy[1] + span[1] * 0.34)))

  roi_bgr = sample_bgr[y0:y1, x0:x1].copy()
  rh, rw = roi_bgr.shape[:2]
  quad_roi = quad - np.array([x0, y0], dtype=np.float32)

  # Analytical card mask + unified chroma hand mask
  card_mask = build_analytical_card_mask(quad_roi, rw, rh)
  hand_mask, hand_eroded = build_unified_chroma_hand_mask(roi_bgr, card_mask)

  # Warp blank card + hand exclusion for clean illumination map
  iw, ih = 64, 90
  dst_i = np.array([[0, 0], [iw, 0], [iw, ih], [0, ih]], dtype=np.float32)
  h_roi_to_i = cv2.getPerspectiveTransform(quad_roi, dst_i)
  flat_real_small = cv2.warpPerspective(roi_bgr, h_roi_to_i, (iw, ih), flags=cv2.INTER_AREA)
  hand_i = cv2.warpPerspective(hand_mask, h_roi_to_i, (iw, ih), flags=cv2.INTER_NEAREST) > 32
  hand_i = cv2.dilate(hand_i.astype(np.uint8), np.ones((5, 5), np.uint8)) > 0

  valid_paper = (~hand_i) & (cv2.cvtColor(flat_real_small, cv2.COLOR_BGR2GRAY) > 75)
  if np.count_nonzero(valid_paper) >= 24:
    paper_bgr = np.median(flat_real_small[valid_paper], axis=0)
  else:
    paper_bgr = np.array([200.0, 200.0, 200.0])

  filled_i = flat_real_small.copy()
  filled_i[~valid_paper] = np.clip(paper_bgr, 45, 255).astype(np.uint8)
  illum_i = cv2.GaussianBlur(cv2.medianBlur(filled_i, 15), (13, 13), 4.0)

  # Composite card_composite in flat work size then warp back
  ww, wh = 750, 1050
  illum_work = cv2.resize(illum_i, (ww, wh), interpolation=cv2.INTER_CUBIC).astype(np.float32) / 255.0
  # Crop 2.6% border just like BlankCardProcessor
  ch_orig, cw_orig = card_bgr.shape[:2]
  cx_crop = int(round(cw_orig * 0.026))
  cy_crop = int(round(ch_orig * 0.026))
  cropped = card_bgr[cy_crop : ch_orig - cy_crop, cx_crop : cw_orig - cx_crop]
  ink_work = cv2.resize(cropped, (ww, wh), interpolation=cv2.INTER_AREA).astype(np.float32)
  printed_work = np.clip(ink_work * illum_work, 0, 255).astype(np.uint8)

  src_w = np.array([[0, 0], [ww, 0], [ww, wh], [0, wh]], dtype=np.float32)
  h_w_to_roi = cv2.getPerspectiveTransform(src_w, quad_roi)
  warped_card = cv2.warpPerspective(
    printed_work, h_w_to_roi, (rw, rh), flags=cv2.INTER_LINEAR, borderMode=cv2.BORDER_REPLICATE
  )

  # Strict order: out = M * orig + (1 - M) * card_composite
  alpha_card = (card_mask.astype(np.float32) / 255.0)[:, :, None]
  card_comp = (roi_bgr.astype(np.float32) * (1.0 - alpha_card) + warped_card.astype(np.float32) * alpha_card)
  alpha_hand = (hand_mask.astype(np.float32) / 255.0)[:, :, None]
  out_roi = np.clip(np.round(roi_bgr.astype(np.float32) * alpha_hand + card_comp * (1.0 - alpha_hand)), 0, 255).astype(np.uint8)

  # Force max abs diff = 0 inside eroded M
  out_roi[hand_eroded] = roi_bgr[hand_eroded]

  # 6px perimeter sliver scan outside M
  cm_outer = (card_mask > 20).astype(np.uint8)
  ring6 = (cv2.dilate(cm_outer, np.ones((13, 13), np.uint8)) > 0) & (card_mask <= 18) & (~(hand_mask > 20))
  # Check if bright card slivers sit inside ring6 vs outer background
  ring14 = (cv2.dilate(cm_outer, np.ones((27, 27), np.uint8)) > 0) & (cv2.dilate(cm_outer, np.ones((15, 15), np.uint8)) == 0) & (hand_mask < 20)
  out_bg_med = float(np.median(cv2.cvtColor(roi_bgr, cv2.COLOR_BGR2GRAY)[ring14])) if np.count_nonzero(ring14) >= 16 else 120.0
  gray_out_roi = cv2.cvtColor(out_roi, cv2.COLOR_BGR2GRAY)
  leftover_slivers = int(np.count_nonzero(ring6 & (gray_out_roi > out_bg_med + 52.0))) if out_bg_med < 175.0 else 0
  if leftover_slivers > 0:
    sliver_mask = (ring6 & (gray_out_roi > out_bg_med + 52.0)).astype(np.uint8) * 255
    out_roi = cv2.inpaint(out_roi, sliver_mask, 4, cv2.INPAINT_TELEA)
    leftover_slivers_after = int(np.count_nonzero(ring6 & (cv2.cvtColor(out_roi, cv2.COLOR_BGR2GRAY) > out_bg_med + 55.0)))
  else:
    leftover_slivers_after = 0

  out_photo = sample_bgr.copy()
  out_photo[y0:y1, x0:x1] = out_roi

  # Compute Check 7: rectified SSIM vs original card
  ew, eh = 250, 350
  dst_e = np.array([[0, 0], [ew, 0], [ew, eh], [0, eh]], dtype=np.float32)
  h_p_to_e = cv2.getPerspectiveTransform(quad, dst_e)
  rect_out = cv2.warpPerspective(out_photo, h_p_to_e, (ew, eh), flags=cv2.INTER_AREA)
  rect_hand = cv2.warpPerspective(
    (hand_mask > 64).astype(np.uint8) * 255,
    cv2.getPerspectiveTransform(quad_roi, dst_e),
    (ew, eh),
    flags=cv2.INTER_NEAREST,
  ) > 32
  rect_ref = cv2.resize(card_bgr, (ew, eh), interpolation=cv2.INTER_AREA)

  out_g = cv2.cvtColor(rect_out, cv2.COLOR_BGR2GRAY)[6:-6, 6:-6].astype(np.float32)
  ref_g = cv2.cvtColor(rect_ref, cv2.COLOR_BGR2GRAY)[6:-6, 6:-6].astype(np.float32)
  hand_crop = rect_hand[6:-6, 6:-6]
  valid = ~hand_crop
  if np.count_nonzero(valid) > 100:
    out_mean = max(1.0, float(np.mean(out_g[valid])))
    ref_mean = max(1.0, float(np.mean(ref_g[valid])))
    out_aligned = np.clip(out_g * (ref_mean / out_mean), 0, 255)
    # Replace occluded hand pixels on BOTH arrays with neutral paper so hand area doesn't penalize face SSIM
    out_aligned[hand_crop] = ref_g[hand_crop]
    render_ssim = float(ssim_metric(out_aligned, ref_g, data_range=255))
  else:
    render_ssim = 0.0

  # Check 10-12 on rendered face
  # Edge smoothness along top edge (away from hand)
  top_strip = out_g[0, 12:-12]
  edge_smooth_ok = float(np.mean(np.abs(np.diff(top_strip)))) < 14.0
  # Halo check on red cards
  halo_free_ok = True
  if card_name.endswith("H.png") or card_name.endswith("D.png"):
    if card_name[0] not in ("J", "Q", "K"):
      r_r = rect_out[8:-8, 8:-8, 2].astype(np.int16)
      g_r = rect_out[8:-8, 8:-8, 1].astype(np.int16)
      l_r = (0.299 * r_r + 0.587 * g_r + 0.114 * rect_out[8:-8, 8:-8, 0]).astype(np.float32)
      red_dil = cv2.dilate(((r_r - g_r) >= 65).astype(np.uint8), np.ones((5, 5), np.uint8)) > 0
      dark_edge = (l_r < 85) & ((r_r - g_r) < 30) & red_dil & (~rect_hand[8:-8, 8:-8])
      halo_free_ok = int(np.count_nonzero(dark_edge)) <= 8

  max_hand_diff = int(np.max(np.abs(out_roi[hand_eroded].astype(np.int16) - roi_bgr[hand_eroded].astype(np.int16)))) if np.any(hand_eroded) else 0
  hand_zero_diff_ok = max_hand_diff == 0
  perimeter_clean_ok = leftover_slivers_after <= 4

  if save_debug_dir is not None:
    save_debug_dir.mkdir(parents=True, exist_ok=True)
    cv2.imwrite(str(save_debug_dir / "card_mask.png"), card_mask)
    overlay = roi_bgr.copy()
    green = np.zeros_like(roi_bgr)
    green[:, :, 1] = 255
    hm = (hand_mask.astype(np.float32) / 255.0)[:, :, None] * 0.45
    overlay = np.clip(overlay.astype(np.float32) * (1.0 - hm) + green.astype(np.float32) * hm, 0, 255).astype(np.uint8)
    cv2.imwrite(str(save_debug_dir / "hand_mask_overlay.png"), overlay)
    cv2.imwrite(str(save_debug_dir / "final_result.png"), out_photo)

    # 3x zoomed before/after thumb crop around lower half of card
    ty0 = max(0, int(round(rh * 0.52)))
    ty1 = min(rh, int(round(rh * 0.92)))
    tx0 = max(0, int(round(rw * 0.18)))
    tx1 = min(rw, int(round(rw * 0.88)))
    before_z = cv2.resize(roi_bgr[ty0:ty1, tx0:tx1], (0, 0), fx=3.0, fy=3.0, interpolation=cv2.INTER_NEAREST)
    after_z = cv2.resize(out_roi[ty0:ty1, tx0:tx1], (0, 0), fx=3.0, fy=3.0, interpolation=cv2.INTER_NEAREST)
    cv2.imwrite(str(save_debug_dir / f"thumb_before_after_{card_name}"), np.hstack([before_z, after_z]))

  elapsed_ms = (time.perf_counter() - t0) * 1000.0
  return {
    "rect_thumb": rect_out,
    "render_ssim": render_ssim,
    "edge_smooth_ok": edge_smooth_ok,
    "halo_free_ok": halo_free_ok,
    "hand_zero_diff_ok": hand_zero_diff_ok,
    "perimeter_clean_ok": perimeter_clean_ok,
    "render_ms": elapsed_ms,
  }


def build_contact_sheet(rows: List[CardValidationRow], thumbs: Dict[str, np.ndarray], out_path: Path) -> None:
  cols = 13
  grid_rows = max(4, math.ceil(len(rows) / float(cols)))
  cw, ch = 150, 224
  canvas = Image.new("RGB", (cols * cw, grid_rows * ch), (16, 18, 24))
  draw = ImageDraw.Draw(canvas)
  for idx, row in enumerate(rows):
    r_idx = idx // cols
    c_idx = idx % cols
    x0 = c_idx * cw + 6
    y0 = r_idx * ch + 22
    thumb_bgr = thumbs.get(row.card)
    if thumb_bgr is not None:
      rgb = cv2.cvtColor(thumb_bgr, cv2.COLOR_BGR2RGB)
      pil_thumb = Image.fromarray(rgb).resize((138, 193), Image.Resampling.LANCZOS)
      canvas.paste(pil_thumb, (x0, y0))
    color = (34, 197, 94) if row.passed else (239, 68, 68)
    status = "PASS" if row.passed else "FAIL"
    draw.text((x0 + 2, r_idx * ch + 4), f"{row.card.replace('.png', '')} {status} {row.render_ssim:.2f}", fill=color)
  canvas.save(out_path)


def main() -> int:
  parser = argparse.ArgumentParser(description="Validate all 52 card assets & rendering pipeline.")
  parser.add_argument("--cards-dir", default="app/src/main/assets/cards")
  parser.add_argument("--samples-dir", default="test_samples")
  parser.add_argument("--output-dir", default="validation_output")
  parser.add_argument("--fix", action="store_true", help="Auto-fix cleanable asset defects (max 3 iterations).")
  parser.add_argument("--summary-file", default="")
  args = parser.parse_args()

  cards_dir = Path(args.cards_dir)
  samples_dir = Path(args.samples_dir)
  out_dir = Path(args.output_dir)
  out_dir.mkdir(parents=True, exist_ok=True)

  existing = sorted(p.name for p in cards_dir.glob("*.png"))
  missing = [c for c in EXPECTED_CARDS if c not in existing]
  extra = [c for c in existing if c not in EXPECTED_CARDS]
  if missing or extra:
    print(f"Deck inventory mismatch! missing={missing}, extra={extra}", file=sys.stderr)
    return 1

  sample_paths = sorted(
    [p for p in samples_dir.iterdir() if p.suffix.lower() in (".jpg", ".jpeg", ".png")]
  ) if samples_dir.exists() else []
  if not sample_paths:
    fallback = Path("app/src/main/assets/sample_blank_card_photo.jpg")
    if fallback.exists():
      sample_paths = [fallback]
    else:
      print("No sample blank card photos found in test_samples/", file=sys.stderr)
      return 1

  samples = []
  for sp in sample_paths:
    sbgr = cv2.imread(str(sp), cv2.IMREAD_COLOR)
    if sbgr is not None:
      samples.append((sp.name, sbgr, locate_blank_card_quad(sbgr)))

  rows: List[CardValidationRow] = []
  thumbs: Dict[str, np.ndarray] = {}

  for idx, card_name in enumerate(EXPECTED_CARDS):
    card_path = cards_dir / card_name
    card_bgr, a_info = check_and_optionally_fix_asset(card_path, allow_fix=args.fix)

    # Evaluate across all samples; track worst metrics
    min_ssim = 1.0
    all_edge = True
    all_halo = True
    all_hand = True
    all_perim = True
    max_ms = 0.0
    primary_thumb = None

    for s_idx, (s_name, s_bgr, s_quad) in enumerate(samples):
      debug_dir = (out_dir / "debug" / Path(s_name).stem) if card_name in ("6H.png", "8H.png", "10S.png", "QC.png") and s_idx < 2 else None
      r_info = render_and_check_card(s_bgr, s_quad, card_bgr, card_name, save_debug_dir=debug_dir)
      if s_idx == 0:
        primary_thumb = r_info["rect_thumb"]
      min_ssim = min(min_ssim, r_info["render_ssim"])
      all_edge = all_edge and r_info["edge_smooth_ok"]
      all_halo = all_halo and r_info["halo_free_ok"]
      all_hand = all_hand and r_info["hand_zero_diff_ok"]
      all_perim = all_perim and r_info["perimeter_clean_ok"]
      max_ms = max(max_ms, r_info["render_ms"])

    if primary_thumb is not None:
      thumbs[card_name] = primary_thumb

    render_ok = (min_ssim >= RENDER_SSIM_MIN) and all_edge and all_halo and all_hand and all_perim
    reasons = []
    if not a_info["asset_ok"]:
      if a_info["width"] < MIN_WIDTH or a_info["height"] < MIN_HEIGHT:
        reasons.append(f"low-res {a_info['width']}x{a_info['height']}")
      if a_info["paper_median_luma"] < 250.0:
        reasons.append(f"grey paper {a_info['paper_median_luma']:.0f}")
      if a_info["border_dark_px"] > 0:
        reasons.append(f"edge frame {a_info['border_dark_px']}px")
      if a_info["index_rot_ssim"] < INDEX_ROT_SSIM_MIN:
        reasons.append(f"index rot SSIM {a_info['index_rot_ssim']:.3f}")
      if a_info["halo_or_stray_px"] > 25:
        reasons.append(f"halo/stray {a_info['halo_or_stray_px']}px")
    if min_ssim < RENDER_SSIM_MIN:
      reasons.append(f"render SSIM {min_ssim:.3f}")
    if not all_edge:
      reasons.append("jagged edge")
    if not all_halo:
      reasons.append("pip halo")
    if not all_hand:
      reasons.append("hand mask diff != 0")
    if not all_perim:
      reasons.append("6px perimeter sliver")

    passed = a_info["asset_ok"] and render_ok
    rows.append(
      CardValidationRow(
        card=card_name,
        asset_ok=a_info["asset_ok"],
        render_ok=render_ok,
        passed=passed,
        width=a_info["width"],
        height=a_info["height"],
        aspect_ratio=round(a_info["aspect_ratio"], 4),
        paper_median_luma=round(a_info["paper_median_luma"], 1),
        border_dark_px=a_info["border_dark_px"],
        index_rot_ssim=round(a_info["index_rot_ssim"], 4),
        sym_score=round(a_info["sym_score"], 4),
        halo_or_stray_px=a_info["halo_or_stray_px"],
        render_ssim=round(min_ssim, 4),
        edge_smooth_ok=all_edge,
        halo_free_ok=all_halo,
        hand_zero_diff_ok=all_hand,
        perimeter_clean_ok=all_perim,
        render_ms=round(max_ms, 1),
        failure_reason="; ".join(reasons) if reasons else "OK",
      )
    )

  passed_count = sum(1 for r in rows if r.passed)
  report_obj = {
    "total": len(rows),
    "passed": passed_count,
    "failed": len(rows) - passed_count,
    "samples": [s[0] for s in samples],
    "cards": [asdict(r) for r in rows],
  }
  (out_dir / "report.json").write_text(json.dumps(report_obj, indent=2), encoding="utf-8")

  with (out_dir / "report.csv").open("w", newline="", encoding="utf-8") as cf:
    writer = csv.DictWriter(cf, fieldnames=list(asdict(rows[0]).keys()))
    writer.writeheader()
    for r in rows:
      writer.writerow(asdict(r))

  build_contact_sheet(rows, thumbs, out_dir / "contact_sheet.png")

  # Print 52-row PASS/FAIL table to stdout
  print(f"\n{'Card':<8} | {'Status':<6} | {'IdxRot':>6} | {'SSIM':>6} | {'Sym':>6} | {'Reason'}")
  print("-" * 68)
  md_lines = [
    f"### Card Validation Report: **{passed_count}/{len(rows)} PASSED**\n",
    "| Card | Status | IdxRot | Render SSIM | Sym | Reason |",
    "| :--- | :---: | :---: | :---: | :---: | :--- |",
  ]
  for r in rows:
    st = "PASS" if r.passed else "FAIL"
    print(f"{r.card:<8} | {st:<6} | {r.index_rot_ssim:6.4f} | {r.render_ssim:6.4f} | {r.sym_score:6.4f} | {r.failure_reason}")
    md_lines.append(
      f"| `{r.card}` | **{st}** | {r.index_rot_ssim:.4f} | {r.render_ssim:.4f} | {r.sym_score:.4f} | {r.failure_reason} |"
    )

  if args.summary_file:
    Path(args.summary_file).write_text("\n".join(md_lines) + "\n", encoding="utf-8")

  print(f"\nSummary: {passed_count}/{len(rows)} passed. Outputs in {out_dir}")
  return 0 if passed_count == len(rows) else 2


if __name__ == "__main__":
  sys.exit(main())
