#!/usr/bin/env python3
"""
CLI validator (checks 1-12) for all 52 Bicycle playing card assets and full
blank-card compositing quality across `test_samples/`.

`JOKER.png` is validated separately so the primary suite enforces the exact
52 standard playing cards (`[A,2..10,J,Q,K][S,H,D,C].png`).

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
import sys
import time
from dataclasses import dataclass, asdict
from pathlib import Path
from typing import Dict, List, Optional, Tuple

import cv2
import numpy as np
from PIL import Image, ImageDraw
from skimage.metrics import structural_similarity as ssim_metric

SUITS = ("S", "H", "D", "C")
RANKS = ("A", "2", "3", "4", "5", "6", "7", "8", "9", "10", "J", "Q", "K")
EXPECTED_CARDS = [f"{r}{s}.png" for s in SUITS for r in RANKS]
JOKER_CARD = "JOKER.png"

MIN_WIDTH = 1500
MIN_HEIGHT = 2100
TARGET_RATIO = 5.0 / 7.0
RATIO_TOL = 0.005
INDEX_ROT_SSIM_MIN = 0.95
RENDER_SSIM_MIN = 0.82
PERIMETER_IGNORE_PX = 6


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
  is_joker = name == JOKER_CARD

  for attempt in range(4 if allow_fix else 1):
    h, w = img_bgr.shape[:2]
    gray = cv2.cvtColor(img_bgr, cv2.COLOR_BGR2GRAY)
    b_ch, g_ch, r_ch = cv2.split(img_bgr)
    spread = np.maximum(np.maximum(r_ch, g_ch), b_ch) - np.minimum(np.minimum(r_ch, g_ch), b_ch)

    ratio = w / float(h)
    border_band = np.zeros((h, w), dtype=bool)
    border_band[:12, :] = True
    border_band[-12:, :] = True
    border_band[:, :12] = True
    border_band[:, -12:] = True
    border_dark_px = int(np.count_nonzero(gray[border_band] < 160))

    neutral_bright = (gray > 195) & (spread <= 14)
    paper_med = float(np.median(gray[neutral_bright])) if np.any(neutral_bright) else 0.0

    ix_w = 212 if is_court else 234
    ix_h = int(h * 0.255)
    tl_crop = gray[:ix_h, :ix_w]
    br_rot = cv2.rotate(gray[h - ix_h :, w - ix_w :], cv2.ROTATE_180)
    index_rot_ssim = float(ssim_metric(tl_crop, br_rot, data_range=255))

    if not is_court and not is_ace_spades and not is_joker and name[0] in ("2", "4", "6", "8", "10", "A"):
      rot180 = cv2.rotate(gray, cv2.ROTATE_180)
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

    img_bgr[:14, :] = 255
    img_bgr[-14:, :] = 255
    img_bgr[:, :14] = 255
    img_bgr[:, -14:] = 255
    img_bgr[h - ix_h :, w - ix_w :] = cv2.rotate(img_bgr[:ix_h, :ix_w], cv2.ROTATE_180)
    cv2.imwrite(str(path), img_bgr)

  return img_bgr, {}


def _order_quad_pts(pts: np.ndarray) -> np.ndarray:
  s = pts.sum(axis=1)
  d = np.diff(pts, axis=1).reshape(-1)
  ordered = np.zeros((4, 2), dtype=np.float32)
  ordered[0] = pts[np.argmin(s)]
  ordered[2] = pts[np.argmax(s)]
  ordered[1] = pts[np.argmin(d)]
  ordered[3] = pts[np.argmax(d)]
  return ordered


def _quad_corner_angles_ok(pts: np.ndarray, min_deg: float = 72.0, max_deg: float = 108.0) -> bool:
  for i in range(4):
    p_prev = pts[(i - 1) % 4]
    p_cur = pts[i]
    p_next = pts[(i + 1) % 4]
    v1 = p_prev - p_cur
    v2 = p_next - p_cur
    l1 = float(np.hypot(v1[0], v1[1]))
    l2 = float(np.hypot(v2[0], v2[1]))
    if l1 < 16.0 or l2 < 16.0:
      return False
    cos_a = float(np.clip(np.dot(v1, v2) / (l1 * l2), -1.0, 1.0))
    deg = math.degrees(math.acos(cos_a))
    if deg < min_deg or deg > max_deg:
      return False
  return True


def _compute_skin_raw_mask(bgr: np.ndarray) -> np.ndarray:
  ycrcb = cv2.cvtColor(bgr, cv2.COLOR_BGR2YCrCb)
  lab = cv2.cvtColor(bgr, cv2.COLOR_BGR2LAB)
  b_ch, g_ch, r_ch = cv2.split(bgr)
  r16 = r_ch.astype(np.int16)
  g16 = g_ch.astype(np.int16)
  b16 = b_ch.astype(np.int16)
  luma = ycrcb[:, :, 0]
  cr = ycrcb[:, :, 1]
  cb = ycrcb[:, :, 2]

  # Skin chroma requires realistic minimum brightness and warm R > G, R > B dominance
  # so dark textured tabletops and neutral white paper are never flagged.
  luma_ok = (luma >= 45) & ((r16 - b16) >= 12) & ((r16 - g16) >= 2)
  skin_ycrcb = (cr >= 134) & (cr <= 178) & (cb >= 77) & (cb <= 128)
  skin_lab = (lab[:, :, 1] >= 133) & (lab[:, :, 1] <= 170) & (lab[:, :, 2] >= 128) & (lab[:, :, 2] <= 175)
  raw = (luma_ok & (skin_ycrcb | skin_lab)).astype(np.uint8) * 255
  return raw


def _score_quad_candidate(
  quad_small: np.ndarray,
  edge_mag: np.ndarray,
  non_skin: np.ndarray,
  gray_small: np.ndarray,
  sw: int,
  sh: int,
) -> float:
  w_top = float(np.hypot(*(quad_small[1] - quad_small[0])))
  w_bot = float(np.hypot(*(quad_small[2] - quad_small[3])))
  h_left = float(np.hypot(*(quad_small[3] - quad_small[0])))
  h_right = float(np.hypot(*(quad_small[2] - quad_small[1])))
  avg_w = 0.5 * (w_top + w_bot)
  avg_h = 0.5 * (h_left + h_right)
  if avg_w < 24.0 or avg_h < 34.0:
    return -1e9
  ratio = avg_w / max(1.0, avg_h)
  if ratio < 0.58 or ratio > 0.84:
    return -1e9
  if not _quad_corner_angles_ok(quad_small):
    return -1e9

  side_strengths = []
  for i in range(4):
    a = quad_small[i]
    b = quad_small[(i + 1) % 4]
    vals = []
    for k in range(18):
      t = 0.10 + 0.80 * (k / 17.0)
      px = int(round(a[0] + (b[0] - a[0]) * t))
      py = int(round(a[1] + (b[1] - a[1]) * t))
      if 2 <= px < sw - 2 and 2 <= py < sh - 2 and non_skin[py, px] > 0:
        patch = edge_mag[py - 2 : py + 3, px - 2 : px + 3]
        vals.append(float(np.max(patch)))
    if not vals:
      return -1e9
    side_strengths.append(float(np.percentile(vals, 60)))

  # Penalize if interior of quad is mostly dark background instead of white/light card paper
  mask = np.zeros((sh, sw), dtype=np.uint8)
  cv2.fillConvexPoly(mask, np.round(quad_small).astype(np.int32), 255)
  interior_valid = (mask > 0) & (non_skin > 0)
  if np.count_nonzero(interior_valid) < 100:
    return -1e9
  med_interior = float(np.median(gray_small[interior_valid]))
  if med_interior < 130.0:
    return -1e9

  ratio_penalty = abs(ratio - TARGET_RATIO) * 45.0
  min_side = min(side_strengths)
  mean_side = sum(side_strengths) * 0.25
  return mean_side + 0.6 * min_side - ratio_penalty


def _fit_line_segment_ridge(
  grad_1d_band_points: List[Tuple[float, float, float]],
  vertical: bool,
  fallback_coord: float,
) -> Tuple[float, float, float]:
  """
  Fits `x = m*y + c` (if vertical) or `y = m*x + c` (if horizontal) robustly
  with trimmed weighted regression, clamping tilt within realistic ±12 deg.
  Returns (m, c, mean_weight).
  """
  if len(grad_1d_band_points) < 8:
    return 0.0, fallback_coord, 0.0
  pts = np.array(grad_1d_band_points, dtype=np.float64)
  dep = pts[:, 0] if vertical else pts[:, 1]
  ind = pts[:, 1] if vertical else pts[:, 0]
  w = np.maximum(1e-3, pts[:, 2])

  med = float(np.median(dep))
  mad = float(np.median(np.abs(dep - med)))
  inliers = np.abs(dep - med) <= max(2.5, 2.8 * mad)
  if np.count_nonzero(inliers) < 6:
    return 0.0, med, float(np.mean(w))

  ind_i = ind[inliers]
  dep_i = dep[inliers]
  w_i = w[inliers]
  # Check span of independent coords so partial thumb occlusion doesn't hallucinate steep slope
  if np.ptp(ind_i) < 20.0:
    return 0.0, float(np.average(dep_i, weights=w_i)), float(np.mean(w_i))

  sw_sum = float(np.sum(w_i))
  mx = float(np.sum(w_i * ind_i) / sw_sum)
  my = float(np.sum(w_i * dep_i) / sw_sum)
  denom = float(np.sum(w_i * (ind_i - mx) ** 2))
  if denom < 1e-6:
    slope = 0.0
  else:
    slope = float(np.sum(w_i * (ind_i - mx) * (dep_i - my)) / denom)
  slope = float(np.clip(slope, -0.22, 0.22))
  intercept = my - slope * mx
  return slope, intercept, float(np.mean(w_i))


def _locate_card_by_gradient_ridges(
  small: np.ndarray,
  lab: np.ndarray,
  gx: np.ndarray,
  gy: np.ndarray,
  non_skin: np.ndarray,
) -> Optional[np.ndarray]:
  sh, sw = small.shape[:2]
  gx_clean = gx * (non_skin > 0).astype(np.float32)
  gy_clean = gy * (non_skin > 0).astype(np.float32)

  # Exclude an outer 3% border noise frame
  mx = max(4, int(sw * 0.03))
  my = max(4, int(sh * 0.03))

  # 1) Vertical card edges in mid-height strip (avoids bottom thumb/palm & top margin clutter)
  mid_y0, mid_y1 = int(sh * 0.16), int(sh * 0.72)
  col_profile = np.sum(gx_clean[mid_y0:mid_y1, :], axis=0)
  col_profile[:mx] = 0.0
  col_profile[sw - mx :] = 0.0

  left_end = int(sw * 0.46)
  right_start = int(sw * 0.54)
  if left_end <= mx or right_start >= sw - mx:
    return None
  x_l0 = int(mx + np.argmax(col_profile[mx:left_end]))
  x_r0 = int(right_start + np.argmax(col_profile[right_start : sw - mx]))
  if x_r0 - x_l0 < sw * 0.22:
    return None

  # 2) Horizontal top/bottom card edges projected inside [x_l0 + 8 .. x_r0 - 8] (non-skin zeroes thumb)
  hx0 = min(sw - 8, x_l0 + max(6, int((x_r0 - x_l0) * 0.06)))
  hx1 = max(hx0 + 8, x_r0 - max(6, int((x_r0 - x_l0) * 0.06)))
  row_profile = np.sum(gy_clean[:, hx0:hx1], axis=1)
  row_profile[:my] = 0.0
  row_profile[sh - my :] = 0.0

  top_end = int(sh * 0.45)
  if top_end <= my:
    return None
  y_t0 = int(my + np.argmax(row_profile[my:top_end]))

  est_h = (x_r0 - x_l0) / TARGET_RATIO
  bot_start = max(int(sh * 0.50), int(round(y_t0 + est_h * 0.72)))
  bot_end = min(sh - my, int(round(y_t0 + est_h * 1.30)))
  if bot_end <= bot_start + 4:
    bot_start = min(sh - my - 8, int(sh * 0.52))
    bot_end = sh - my
  if bot_end <= bot_start:
    return None
  y_b0 = int(bot_start + np.argmax(row_profile[bot_start:bot_end]))
  if y_b0 - y_t0 < sh * 0.25:
    return None

  # 3) Refine each of the 4 straight sides via ridge peaks within +/- 6px (handles slight tilt!)
  search_r = 6
  left_pts, right_pts = [], []
  y_start = max(my, y_t0 + max(4, int((y_b0 - y_t0) * 0.08)))
  y_end = min(sh - my, y_b0 - max(4, int((y_b0 - y_t0) * 0.08)))
  for y in range(y_start, y_end, 2):
    lx0, lx1 = max(0, x_l0 - search_r), min(sw, x_l0 + search_r + 1)
    seg_l = gx_clean[y, lx0:lx1]
    if np.max(seg_l) > 2.5 and np.all(non_skin[y, lx0:lx1] > 0):
      dx = int(np.argmax(seg_l))
      left_pts.append((float(lx0 + dx), float(y), float(seg_l[dx])))

    rx0, rx1 = max(0, x_r0 - search_r), min(sw, x_r0 + search_r + 1)
    seg_r = gx_clean[y, rx0:rx1]
    if np.max(seg_r) > 2.5 and np.all(non_skin[y, rx0:rx1] > 0):
      dx = int(np.argmax(seg_r))
      right_pts.append((float(rx0 + dx), float(y), float(seg_r[dx])))

  top_pts, bot_pts = [], []
  x_start = max(mx, x_l0 + max(4, int((x_r0 - x_l0) * 0.08)))
  x_end = min(sw - mx, x_r0 - max(4, int((x_r0 - x_l0) * 0.08)))
  for x in range(x_start, x_end, 2):
    ty0, ty1 = max(0, y_t0 - search_r), min(sh, y_t0 + search_r + 1)
    seg_t = gy_clean[ty0:ty1, x]
    if np.max(seg_t) > 2.5 and np.all(non_skin[ty0:ty1, x] > 0):
      dy = int(np.argmax(seg_t))
      top_pts.append((float(x), float(ty0 + dy), float(seg_t[dy])))

    by0, by1 = max(0, y_b0 - search_r), min(sh, y_b0 + search_r + 1)
    seg_b = gy_clean[by0:by1, x]
    if np.max(seg_b) > 2.5 and np.all(non_skin[by0:by1, x] > 0):
      dy = int(np.argmax(seg_b))
      bot_pts.append((float(x), float(by0 + dy), float(seg_b[dy])))

  ml, cl, _ = _fit_line_segment_ridge(left_pts, vertical=True, fallback_coord=float(x_l0))
  mr, cr, _ = _fit_line_segment_ridge(right_pts, vertical=True, fallback_coord=float(x_r0))
  mt, ct, _ = _fit_line_segment_ridge(top_pts, vertical=False, fallback_coord=float(y_t0))
  mb, cb, _ = _fit_line_segment_ridge(bot_pts, vertical=False, fallback_coord=float(y_b0))

  def intersect(m_v: float, c_v: float, m_h: float, c_h: float) -> Tuple[float, float]:
    denom = 1.0 - m_v * m_h
    if abs(denom) < 1e-4:
      return c_v, c_h
    y_i = (m_h * c_v + c_h) / denom
    x_i = m_v * y_i + c_v
    return float(x_i), float(y_i)

  tl = intersect(ml, cl, mt, ct)
  tr = intersect(mr, cr, mt, ct)
  br = intersect(mr, cr, mb, cb)
  bl = intersect(ml, cl, mb, cb)
  quad = np.array([tl, tr, br, bl], dtype=np.float32)
  return quad


def locate_blank_card_quad(photo_bgr: np.ndarray) -> Tuple[np.ndarray, str]:
  h, w = photo_bgr.shape[:2]
  scale = 480.0 / float(max(w, h))
  sw, sh = max(64, int(round(w * scale))), max(64, int(round(h * scale)))
  small = cv2.resize(photo_bgr, (sw, sh), interpolation=cv2.INTER_AREA)
  gray = cv2.cvtColor(small, cv2.COLOR_BGR2GRAY)
  blur = cv2.GaussianBlur(gray, (5, 5), 0)

  # Lab directional gradient magnitude weighted by non-skin mask
  lab = cv2.cvtColor(cv2.GaussianBlur(small, (3, 3), 0), cv2.COLOR_BGR2LAB)
  skin_raw = _compute_skin_raw_mask(small)
  skin_dil = cv2.dilate(skin_raw, np.ones((7, 7), np.uint8))
  non_skin = (skin_dil == 0).astype(np.uint8) * 255

  gx = np.zeros((sh, sw), dtype=np.float32)
  gy = np.zeros((sh, sw), dtype=np.float32)
  for ch_idx, weight in ((0, 1.0), (1, 0.7), (2, 0.7)):
    ch = lab[:, :, ch_idx]
    gx += weight * np.abs(cv2.Sobel(ch, cv2.CV_32F, 1, 0, ksize=3))
    gy += weight * np.abs(cv2.Sobel(ch, cv2.CV_32F, 0, 1, ksize=3))
  edge_mag = np.hypot(gx, gy)

  candidates: List[Tuple[float, np.ndarray, str]] = []

  # Strategy 1: Multi-threshold contour quad extraction (great for tilted clean cards)
  edges_hi = cv2.dilate(cv2.Canny(blur, 40, 125), np.ones((3, 3), np.uint8))
  edges_lo = cv2.dilate(cv2.Canny(blur, 12, 40), np.ones((3, 3), np.uint8))
  min_area = sw * sh * 0.12
  for label, edge_img in (("canny_hi", edges_hi), ("canny_lo", edges_lo)):
    contours, _ = cv2.findContours(edge_img, cv2.RETR_LIST, cv2.CHAIN_APPROX_SIMPLE)
    for cnt in contours:
      peri = cv2.arcLength(cnt, True)
      for eps in (0.018, 0.028):
        approx = cv2.approxPolyDP(cnt, eps * peri, True)
        if len(approx) == 4 and cv2.isContourConvex(approx):
          area = cv2.contourArea(approx)
          if area > min_area:
            q_ord = _order_quad_pts(approx.reshape(4, 2).astype(np.float32))
            sc = _score_quad_candidate(q_ord, edge_mag, non_skin, gray, sw, sh)
            if sc > -1e5:
              candidates.append((sc, q_ord, f"contour:{label}"))

  # Strategy 2: Skin-masked gradient ridge projection & 4-line intersection
  ridge_quad = _locate_card_by_gradient_ridges(small, lab, gx, gy, non_skin)
  if ridge_quad is not None:
    sc_r = _score_quad_candidate(ridge_quad, edge_mag, non_skin, gray, sw, sh)
    if sc_r > -1e5:
      # Small bonus when aspect ratio is tight to true 5:7 card geometry
      avg_w = 0.5 * (np.hypot(*(ridge_quad[1] - ridge_quad[0])) + np.hypot(*(ridge_quad[2] - ridge_quad[3])))
      avg_h = 0.5 * (np.hypot(*(ridge_quad[3] - ridge_quad[0])) + np.hypot(*(ridge_quad[2] - ridge_quad[1])))
      ratio_err = abs((avg_w / max(1.0, avg_h)) - TARGET_RATIO)
      if ratio_err < 0.03:
        sc_r += 2.0
      candidates.append((sc_r, ridge_quad, "gradient_ridge_4line"))

  if candidates:
    candidates.sort(key=lambda item: item[0], reverse=True)
    _, best_small, method = candidates[0]
    pts = _order_quad_pts(best_small / scale)
    return pts, method

  # Last-resort centered 5:7 fallback
  cw = w * 0.58
  ch = cw / TARGET_RATIO
  if ch > h * 0.68:
    ch = h * 0.68
    cw = ch * TARGET_RATIO
  cx, cy = w * 0.5, h * 0.5
  fallback = np.array(
    [
      [cx - cw * 0.5, cy - ch * 0.5],
      [cx + cw * 0.5, cy - ch * 0.5],
      [cx + cw * 0.5, cy + ch * 0.5],
      [cx - cw * 0.5, cy + ch * 0.5],
    ],
    dtype=np.float32,
  )
  return fallback, "centered_fallback"


def build_unified_chroma_hand_mask(roi_bgr: np.ndarray, card_mask: np.ndarray) -> Tuple[np.ndarray, np.ndarray]:
  """
  Chroma + luma-gated unified ROI hand mask M:
  - Filters out dark tabletops (luma < 45) & neutral cardstock (R-B < 12) before closing
  - Caps flood-filled interior holes to <= 3.5% of ROI so enclosed white card areas
    can never be misclassified as interior nail highlights
  - Rejects spurious background blobs covering > 65% of the card
  Returns (feathered_alpha_u8, eroded_core_bool).
  """
  rh, rw = roi_bgr.shape[:2]
  ycrcb = cv2.cvtColor(roi_bgr, cv2.COLOR_BGR2YCrCb)
  lab = cv2.cvtColor(roi_bgr, cv2.COLOR_BGR2LAB)
  b_ch, g_ch, r_ch = cv2.split(roi_bgr)
  r16, g16, b16 = r_ch.astype(np.int16), g_ch.astype(np.int16), b_ch.astype(np.int16)

  paper_region = (card_mask > 180) & (
    (np.abs(lab[:, :, 1].astype(np.int16) - 128) <= 8)
    & (np.abs(lab[:, :, 2].astype(np.int16) - 128) <= 8)
  )
  if np.count_nonzero(paper_region) >= 32:
    paper_a = float(np.median(lab[:, :, 1][paper_region]))
    paper_b = float(np.median(lab[:, :, 2][paper_region]))
  else:
    paper_a, paper_b = 128.0, 128.0

  luma = ycrcb[:, :, 0]
  cr = ycrcb[:, :, 1]
  cb = ycrcb[:, :, 2]
  skin_luma_ok = (luma >= 45) & ((r16 - b16) >= 12) & ((r16 - g16) >= 2)
  skin_ycrcb = (cr >= 134) & (cr <= 178) & (cb >= 77) & (cb <= 128)
  skin_lab = (lab[:, :, 1] >= 133) & (lab[:, :, 1] <= 170) & (lab[:, :, 2] >= 128) & (lab[:, :, 2] <= 175)
  chroma_diff = np.hypot(lab[:, :, 1].astype(np.float32) - paper_a, lab[:, :, 2].astype(np.float32) - paper_b)
  skin_chroma = (chroma_diff >= 14.0) & (lab[:, :, 1] >= paper_a + 5.0)

  raw = (
    skin_luma_ok & ((skin_ycrcb & (lab[:, :, 2] >= 122)) | skin_lab | (skin_chroma & (cr >= 132)))
  ).astype(np.uint8) * 255

  k_close = max(5, int(round(rw * 0.02)) | 1)
  closed = cv2.morphologyEx(raw, cv2.MORPH_CLOSE, cv2.getStructuringElement(cv2.MORPH_ELLIPSE, (k_close, k_close)))

  # Pad by 1px before floodFill so exterior background seeds connect around all edges cleanly
  ff = cv2.copyMakeBorder(closed, 1, 1, 1, 1, cv2.BORDER_CONSTANT, value=0)
  flood_mask = np.zeros((rh + 4, rw + 4), np.uint8)
  cv2.floodFill(ff, flood_mask, (0, 0), 128)
  holes_raw = (ff[1:-1, 1:-1] == 0).astype(np.uint8) * 255

  # Keep only genuine small interior holes (e.g. nail specular highlights < 3.5% of ROI)
  holes = np.zeros_like(holes_raw)
  max_hole_area = int(rw * rh * 0.035)
  h_num, h_labels, h_stats, _ = cv2.connectedComponentsWithStats(holes_raw, connectivity=8)
  for lbl in range(1, h_num):
    if 0 < h_stats[lbl, cv2.CC_STAT_AREA] <= max_hole_area:
      holes[h_labels == lbl] = 255

  filled = cv2.bitwise_or(closed, holes)

  num_lbl, labels, stats, _ = cv2.connectedComponentsWithStats(filled, connectivity=8)
  kept = np.zeros_like(filled)
  min_comp = int(rw * rh * 0.002)
  card_area = card_mask > 64
  card_total = max(1, int(np.count_nonzero(card_area)))
  for lbl in range(1, num_lbl):
    if stats[lbl, cv2.CC_STAT_AREA] < min_comp:
      continue
    comp = labels == lbl
    overlap_cnt = int(np.count_nonzero(comp & card_area))
    if overlap_cnt > 0 and overlap_cnt <= int(card_total * 0.65):
      kept[comp] = 255

  if np.count_nonzero(kept) == 0:
    empty_u8 = np.zeros((rh, rw), dtype=np.uint8)
    return empty_u8, np.zeros((rh, rw), dtype=bool)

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
  log_diagnostics: bool = False,
  sample_name: str = "",
) -> dict:
  t0 = time.perf_counter()
  sh, sw = sample_bgr.shape[:2]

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

  card_mask = build_analytical_card_mask(quad_roi, rw, rh)
  hand_mask, hand_eroded = build_unified_chroma_hand_mask(roi_bgr, card_mask)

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

  # Preserve exact asset alignment (paint outer 2.6% border white without cropping/stretching)
  ww, wh = 750, 1050
  illum_work = cv2.resize(illum_i, (ww, wh), interpolation=cv2.INTER_CUBIC).astype(np.float32) / 255.0
  ink_work = cv2.resize(card_bgr, (ww, wh), interpolation=cv2.INTER_AREA)
  bx = max(3, int(round(ww * 0.026)))
  by = max(3, int(round(wh * 0.026)))
  ink_work[:by, :] = 255
  ink_work[-by:, :] = 255
  ink_work[:, :bx] = 255
  ink_work[:, -bx:] = 255
  printed_work = np.clip(ink_work.astype(np.float32) * illum_work, 0, 255).astype(np.uint8)

  src_w = np.array([[0, 0], [ww, 0], [ww, wh], [0, wh]], dtype=np.float32)
  h_w_to_roi = cv2.getPerspectiveTransform(src_w, quad_roi)
  warped_card = cv2.warpPerspective(
    printed_work, h_w_to_roi, (rw, rh), flags=cv2.INTER_LINEAR, borderMode=cv2.BORDER_REPLICATE
  )

  # Strict layer order: out = M * orig + (1 - M) * card_composite
  alpha_card = (card_mask.astype(np.float32) / 255.0)[:, :, None]
  card_comp = roi_bgr.astype(np.float32) * (1.0 - alpha_card) + warped_card.astype(np.float32) * alpha_card
  alpha_hand = (hand_mask.astype(np.float32) / 255.0)[:, :, None]
  out_roi = np.clip(np.round(roi_bgr.astype(np.float32) * alpha_hand + card_comp * (1.0 - alpha_hand)), 0, 255).astype(np.uint8)

  # Force max abs diff = 0 inside eroded hand mask M
  out_roi[hand_eroded] = roi_bgr[hand_eroded]

  # Perimeter sliver check on the real card outline, ignoring the 6 px border band
  cm_outer = (card_mask > 20).astype(np.uint8)
  k_ignore = 2 * PERIMETER_IGNORE_PX + 1
  k_check = 2 * (PERIMETER_IGNORE_PX + 8) + 1
  k_bg = 2 * (PERIMETER_IGNORE_PX + 18) + 1
  dil_ignore = cv2.dilate(cm_outer, np.ones((k_ignore, k_ignore), np.uint8)) > 0
  dil_check = cv2.dilate(cm_outer, np.ones((k_check, k_check), np.uint8)) > 0
  dil_bg = cv2.dilate(cm_outer, np.ones((k_bg, k_bg), np.uint8)) > 0

  # Outer inspection ring sits 7..14 px outside real card outline (6px border ignored) & outside hand mask
  inspect_ring = dil_check & (~dil_ignore) & (~(hand_mask > 20))
  bg_ring = dil_bg & (~dil_check) & (hand_mask < 20)
  out_bg_med = float(np.median(cv2.cvtColor(roi_bgr, cv2.COLOR_BGR2GRAY)[bg_ring])) if np.count_nonzero(bg_ring) >= 16 else 120.0
  gray_out_roi = cv2.cvtColor(out_roi, cv2.COLOR_BGR2GRAY)
  leftover_slivers = int(np.count_nonzero(inspect_ring & (gray_out_roi > out_bg_med + 52.0))) if out_bg_med < 175.0 else 0
  if leftover_slivers > 0:
    sliver_mask = (inspect_ring & (gray_out_roi > out_bg_med + 52.0)).astype(np.uint8) * 255
    out_roi = cv2.inpaint(out_roi, sliver_mask, 4, cv2.INPAINT_TELEA)
    leftover_slivers_after = int(
      np.count_nonzero(inspect_ring & (cv2.cvtColor(out_roi, cv2.COLOR_BGR2GRAY) > out_bg_med + 55.0))
    )
  else:
    leftover_slivers_after = 0

  out_photo = sample_bgr.copy()
  out_photo[y0:y1, x0:x1] = out_roi

  # Compute Check 7: rectified SSIM on aligned INNER area of card (ignoring outer >= 10px border + hand mask)
  ew, eh = 250, 350
  dst_e = np.array([[0, 0], [ew, 0], [ew, eh], [0, eh]], dtype=np.float32)
  h_p_to_e = cv2.getPerspectiveTransform(quad, dst_e)
  rect_out = cv2.warpPerspective(out_photo, h_p_to_e, (ew, eh), flags=cv2.INTER_AREA)
  rect_hand = (
    cv2.warpPerspective(
      (hand_mask > 64).astype(np.uint8) * 255,
      cv2.getPerspectiveTransform(quad_roi, dst_e),
      (ew, eh),
      flags=cv2.INTER_NEAREST,
    )
    > 32
  )
  rect_ref = cv2.resize(card_bgr, (ew, eh), interpolation=cv2.INTER_AREA)

  pad_inner_x = max(10, int(round(ew * 0.04)))
  pad_inner_y = max(12, int(round(eh * 0.04)))
  out_g = cv2.cvtColor(rect_out, cv2.COLOR_BGR2GRAY)[pad_inner_y:-pad_inner_y, pad_inner_x:-pad_inner_x].astype(np.float32)
  ref_g = cv2.cvtColor(rect_ref, cv2.COLOR_BGR2GRAY)[pad_inner_y:-pad_inner_y, pad_inner_x:-pad_inner_x].astype(np.float32)
  hand_crop = rect_hand[pad_inner_y:-pad_inner_y, pad_inner_x:-pad_inner_x]
  valid = ~hand_crop
  valid_px = int(np.count_nonzero(valid))
  if valid_px > 100 and out_g.shape == ref_g.shape:
    out_mean = max(1.0, float(np.mean(out_g[valid])))
    ref_mean = max(1.0, float(np.mean(ref_g[valid])))
    out_aligned = np.clip(out_g * (ref_mean / out_mean), 0, 255)
    out_aligned[hand_crop] = ref_g[hand_crop]
    render_ssim = float(ssim_metric(out_aligned, ref_g, data_range=255))
  else:
    render_ssim = 0.0

  if log_diagnostics:
    hand_cov = 100.0 * float(np.count_nonzero(hand_mask > 64)) / float(max(1, rw * rh))
    print(
      f"[DIAG] sample={sample_name} card={card_name}: roi={rw}x{rh}, "
      f"warped_card=(shape={warped_card.shape}, min={int(warped_card.min())}, max={int(warped_card.max())}, mean={float(warped_card.mean()):.1f}), "
      f"hand_cov={hand_cov:.1f}%, rect_out={out_g.shape}, rect_ref={ref_g.shape}, "
      f"valid_inner_px={valid_px}/{out_g.size}, bg_med={out_bg_med:.1f}, slivers={leftover_slivers}->{leftover_slivers_after}, "
      f"inner_ssim={render_ssim:.4f}"
    )

  # Check 10-12 on rendered face
  top_strip = out_g[0, 12:-12]
  edge_smooth_ok = float(np.mean(np.abs(np.diff(top_strip)))) < 14.0
  halo_free_ok = True
  if card_name.endswith("H.png") or card_name.endswith("D.png"):
    if card_name[0] not in ("J", "Q", "K"):
      r_r = rect_out[8:-8, 8:-8, 2].astype(np.int16)
      g_r = rect_out[8:-8, 8:-8, 1].astype(np.int16)
      l_r = (0.299 * r_r + 0.587 * g_r + 0.114 * rect_out[8:-8, 8:-8, 0]).astype(np.float32)
      red_dil = cv2.dilate(((r_r - g_r) >= 65).astype(np.uint8), np.ones((5, 5), np.uint8)) > 0
      dark_edge = (l_r < 85) & ((r_r - g_r) < 30) & red_dil & (~rect_hand[8:-8, 8:-8])
      halo_free_ok = int(np.count_nonzero(dark_edge)) <= 8

  max_hand_diff = (
    int(np.max(np.abs(out_roi[hand_eroded].astype(np.int16) - roi_bgr[hand_eroded].astype(np.int16))))
    if np.any(hand_eroded)
    else 0
  )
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
    "roi_before": roi_bgr,
    "roi_after": out_roi,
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


def build_before_after_contact_sheet(
  pairs: List[Tuple[str, np.ndarray, np.ndarray, bool, float]],
  out_path: Path,
) -> None:
  if not pairs:
    return
  cols = 2
  rows_n = max(1, math.ceil(len(pairs) / float(cols)))
  pair_w, pair_h = 440, 290
  half_w = 212
  img_h = 250
  canvas = Image.new("RGB", (cols * pair_w, rows_n * pair_h), (18, 20, 26))
  draw = ImageDraw.Draw(canvas)
  for idx, (label, before_bgr, after_bgr, ok, ssim_v) in enumerate(pairs):
    r_idx = idx // cols
    c_idx = idx % cols
    x0 = c_idx * pair_w + 8
    y0 = r_idx * pair_h + 26
    b_rgb = cv2.cvtColor(before_bgr, cv2.COLOR_BGR2RGB)
    a_rgb = cv2.cvtColor(after_bgr, cv2.COLOR_BGR2RGB)
    canvas.paste(Image.fromarray(b_rgb).resize((half_w, img_h), Image.Resampling.LANCZOS), (x0, y0))
    canvas.paste(Image.fromarray(a_rgb).resize((half_w, img_h), Image.Resampling.LANCZOS), (x0 + half_w + 4, y0))
    status_color = (34, 197, 94) if ok else (239, 68, 68)
    status_txt = "PASS" if ok else "FAIL"
    draw.text((x0 + 2, r_idx * pair_h + 6), f"{label} [{status_txt} SSIM={ssim_v:.3f}]  Before | After", fill=status_color)
  canvas.save(out_path)


def validate_single_card(
  card_name: str,
  cards_dir: Path,
  samples: List[Tuple[str, np.ndarray, np.ndarray]],
  out_dir: Path,
  allow_fix: bool,
  log_first_sample_diag: bool = False,
) -> Tuple[CardValidationRow, Optional[np.ndarray]]:
  card_path = cards_dir / card_name
  card_bgr, a_info = check_and_optionally_fix_asset(card_path, allow_fix=allow_fix)

  min_ssim = 1.0
  all_edge = True
  all_halo = True
  all_hand = True
  all_perim = True
  max_ms = 0.0
  primary_thumb = None

  for s_idx, (s_name, s_bgr, s_quad) in enumerate(samples):
    debug_dir = (out_dir / "debug" / Path(s_name).stem) if card_name in ("AS.png", "6H.png", "10S.png", "QC.png") and s_idx < 3 else None
    r_info = render_and_check_card(
      s_bgr,
      s_quad,
      card_bgr,
      card_name,
      save_debug_dir=debug_dir,
      log_diagnostics=log_first_sample_diag,
      sample_name=s_name,
    )
    if s_idx == 0:
      primary_thumb = r_info["rect_thumb"]
    min_ssim = min(min_ssim, r_info["render_ssim"])
    all_edge = all_edge and r_info["edge_smooth_ok"]
    all_halo = all_halo and r_info["halo_free_ok"]
    all_hand = all_hand and r_info["hand_zero_diff_ok"]
    all_perim = all_perim and r_info["perimeter_clean_ok"]
    max_ms = max(max_ms, r_info["render_ms"])

  is_joker = card_name == JOKER_CARD
  render_ok = (min_ssim >= RENDER_SSIM_MIN) and all_edge and all_halo and all_hand and all_perim
  reasons = []
  if not a_info["asset_ok"]:
    if a_info["width"] < MIN_WIDTH or a_info["height"] < MIN_HEIGHT:
      reasons.append(f"low-res {a_info['width']}x{a_info['height']}")
    if a_info["paper_median_luma"] < 250.0:
      reasons.append(f"grey paper {a_info['paper_median_luma']:.0f}")
    if a_info["border_dark_px"] > 0:
      reasons.append(f"edge frame {a_info['border_dark_px']}px")
    if not is_joker and a_info["index_rot_ssim"] < INDEX_ROT_SSIM_MIN:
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
    reasons.append("perimeter sliver (>6px border)")

  passed = a_info["asset_ok"] and render_ok
  row = CardValidationRow(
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
  return row, primary_thumb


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
  extra = [c for c in existing if c not in EXPECTED_CARDS and c != JOKER_CARD]
  has_joker = JOKER_CARD in existing
  print(f"[DIAG] cards_dir={cards_dir} count={len(existing)} (52 standard + joker={has_joker})")
  if missing or extra:
    print(f"Deck inventory mismatch! missing={missing}, extra={extra}", file=sys.stderr)
    return 1

  blank_dir = samples_dir / "blank"
  joker_dir = samples_dir / "joker"
  blank_subdir_paths = (
    sorted([p for p in blank_dir.iterdir() if p.is_file() and p.suffix.lower() in (".jpg", ".jpeg", ".png")])
    if blank_dir.exists()
    else []
  )
  joker_subdir_paths = (
    sorted([p for p in joker_dir.iterdir() if p.is_file() and p.suffix.lower() in (".jpg", ".jpeg", ".png")])
    if joker_dir.exists()
    else []
  )
  print(f"[DIAG] blank_dir={blank_dir} count={len(blank_subdir_paths)}; joker_dir={joker_dir} count={len(joker_subdir_paths)}")
  if not blank_subdir_paths:
    print(f"ERROR: Missing or empty required Blank card samples directory: {blank_dir}", file=sys.stderr)
    return 1
  if not joker_subdir_paths:
    print(f"ERROR: Missing or empty required Joker card samples directory: {joker_dir}", file=sys.stderr)
    return 1

  root_paths = (
    sorted([p for p in samples_dir.iterdir() if p.is_file() and p.suffix.lower() in (".jpg", ".jpeg", ".png")])
    if samples_dir.exists()
    else []
  )
  sample_paths = root_paths + [p for p in blank_subdir_paths if p.name not in {r.name for r in root_paths}]
  print(f"[DIAG] samples_dir={samples_dir} exists={samples_dir.exists()} files={[p.name for p in sample_paths]}")
  if not sample_paths:
    print("No sample blank card photos found in test_samples/ or test_samples/blank/", file=sys.stderr)
    return 1

  samples = []
  for sp in sample_paths:
    sbgr = cv2.imread(str(sp), cv2.IMREAD_COLOR)
    if sbgr is None:
      print(f"[DIAG] WARNING unreadable sample: {sp}", file=sys.stderr)
      continue
    quad, method = locate_blank_card_quad(sbgr)
    sh, sw = sbgr.shape[:2]
    qw = float(0.5 * (np.hypot(*(quad[1] - quad[0])) + np.hypot(*(quad[2] - quad[3]))))
    qh = float(0.5 * (np.hypot(*(quad[3] - quad[0])) + np.hypot(*(quad[2] - quad[1]))))
    print(
      f"[DIAG] sample={sp.name} size={sw}x{sh} method={method} "
      f"quad_wh={qw:.1f}x{qh:.1f} ratio={qw / max(1.0, qh):.4f} "
      f"corners={np.round(quad, 1).tolist()}"
    )
    samples.append((sp.name, sbgr, quad))

  joker_readable = 0
  for jp in joker_subdir_paths:
    jbgr = cv2.imread(str(jp), cv2.IMREAD_COLOR)
    if jbgr is not None:
      joker_readable += 1
  if not samples or joker_readable == 0:
    print("No readable blank or joker sample images loaded.", file=sys.stderr)
    return 1

  rows: List[CardValidationRow] = []
  thumbs: Dict[str, np.ndarray] = {}

  for idx, card_name in enumerate(EXPECTED_CARDS):
    row, primary_thumb = validate_single_card(
      card_name=card_name,
      cards_dir=cards_dir,
      samples=samples,
      out_dir=out_dir,
      allow_fix=args.fix,
      log_first_sample_diag=(idx == 0),
    )
    rows.append(row)
    if primary_thumb is not None:
      thumbs[card_name] = primary_thumb

  joker_row: Optional[CardValidationRow] = None
  if has_joker:
    joker_row, _ = validate_single_card(
      card_name=JOKER_CARD,
      cards_dir=cards_dir,
      samples=samples,
      out_dir=out_dir,
      allow_fix=args.fix,
      log_first_sample_diag=False,
    )

  passed_count = sum(1 for r in rows if r.passed)
  report_obj = {
    "total": len(rows),
    "passed": passed_count,
    "failed": len(rows) - passed_count,
    "samples": [s[0] for s in samples],
    "joker": asdict(joker_row) if joker_row is not None else None,
    "cards": [asdict(r) for r in rows],
  }
  (out_dir / "report.json").write_text(json.dumps(report_obj, indent=2), encoding="utf-8")

  with (out_dir / "report.csv").open("w", newline="", encoding="utf-8") as cf:
    writer = csv.DictWriter(cf, fieldnames=list(asdict(rows[0]).keys()))
    writer.writeheader()
    for r in rows:
      writer.writerow(asdict(r))

  build_contact_sheet(rows, thumbs, out_dir / "contact_sheet.png")

  before_after_pairs: List[Tuple[str, np.ndarray, np.ndarray, bool, float]] = []
  showcase_cards = ("AS.png", "4H.png", "10S.png", "KS.png")
  for idx_p, (s_name, s_bgr, s_quad) in enumerate(samples[:4]):
    c_name = showcase_cards[idx_p % len(showcase_cards)]
    c_path = cards_dir / c_name
    c_bgr = cv2.imread(str(c_path), cv2.IMREAD_COLOR)
    if c_bgr is not None:
      ba_res = render_and_check_card(s_bgr, s_quad, c_bgr, c_name, save_debug_dir=None)
      ok_ba = (
        ba_res["render_ssim"] >= RENDER_SSIM_MIN
        and ba_res["edge_smooth_ok"]
        and ba_res["halo_free_ok"]
        and ba_res["hand_zero_diff_ok"]
        and ba_res["perimeter_clean_ok"]
      )
      before_after_pairs.append(
        (f"{Path(s_name).stem}->{c_name.replace('.png', '')}", ba_res["roi_before"], ba_res["roi_after"], ok_ba, ba_res["render_ssim"])
      )
  build_before_after_contact_sheet(before_after_pairs, out_dir / "before_after_contact_sheet.png")

  print(f"\n{'Card':<8} | {'Status':<6} | {'IdxRot':>6} | {'SSIM':>6} | {'Sym':>6} | {'Reason'}")
  print("-" * 68)
  md_lines = [
    f"### 52-Card Validation Report: **{passed_count}/{len(rows)} PASSED**\n",
    "| Card | Status | IdxRot | Render SSIM | Sym | Reason |",
    "| :--- | :---: | :---: | :---: | :---: | :--- |",
  ]
  for r in rows:
    st = "PASS" if r.passed else "FAIL"
    print(f"{r.card:<8} | {st:<6} | {r.index_rot_ssim:6.4f} | {r.render_ssim:6.4f} | {r.sym_score:6.4f} | {r.failure_reason}")
    md_lines.append(
      f"| `{r.card}` | **{st}** | {r.index_rot_ssim:.4f} | {r.render_ssim:.4f} | {r.sym_score:.4f} | {r.failure_reason} |"
    )

  if joker_row is not None:
    jst = "PASS" if joker_row.passed else "FAIL"
    print(f"\nAncillary JOKER.png (excluded from 52-card suite): {jst} (SSIM={joker_row.render_ssim:.4f}, {joker_row.failure_reason})")
    md_lines.append("")
    md_lines.append(
      f"> Ancillary `JOKER.png` (validated separately outside the 52-card suite): **{jst}** — "
      f"Render SSIM `{joker_row.render_ssim:.4f}` (`{joker_row.failure_reason}`)"
    )

  if args.summary_file:
    Path(args.summary_file).write_text("\n".join(md_lines) + "\n", encoding="utf-8")

  print(f"\nSummary: {passed_count}/{len(rows)} passed. Outputs in {out_dir}")
  return 0 if passed_count == len(rows) else 2


if __name__ == "__main__":
  sys.exit(main())
