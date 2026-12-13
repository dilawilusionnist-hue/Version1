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
HAND_COV_SANITY_MAX_PCT = 25.0


def get_card_rank(card_name: str) -> str:
  stem = Path(card_name).stem.upper()
  if stem == "JOKER":
    return "JOKER"
  return stem[:-1]


def is_court_card(card_name: str) -> bool:
  return get_card_rank(card_name) in ("J", "Q", "K")


def get_rank_ssim_threshold(card_name: str) -> float:
  rank = get_card_rank(card_name)
  if rank == "JOKER":
    return 0.82
  if rank == "Q":
    return 0.84
  if rank in ("J", "K"):
    return 0.83
  if rank == "A":
    return 0.88
  return 0.90


def get_rank_central_ssim_threshold(card_name: str) -> float:
  rank = get_card_rank(card_name)
  if rank == "Q":
    return 0.77
  if rank in ("J", "K"):
    return 0.75
  return 0.80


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
  realism_score: int
  realism_verdict: str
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
  rg = r16 - g16
  gb = g16 - b16
  rb = r16 - b16
  luma = ycrcb[:, :, 0]
  cr = ycrcb[:, :, 1]
  cb = ycrcb[:, :, 2]

  # Hemoglobin warm-skin discriminator: R > G > B with (R - G) >= 0.88 * (G - B)
  # separates true skin from yellow/tan patterned floor tiles and wood.
  luma_ok = (luma >= 45) & (rb >= 16) & (rg >= 5) & (gb >= 5) & (rg.astype(np.float32) >= gb.astype(np.float32) * 0.88)
  skin_ycrcb = (cr >= 136) & (cr <= 178) & (cb >= 77) & (cb <= 124)
  skin_lab = (lab[:, :, 1] >= 133) & (lab[:, :, 1] <= 172) & (lab[:, :, 2] >= 132) & (lab[:, :, 2] <= 175)
  raw = (luma_ok & skin_ycrcb & skin_lab).astype(np.uint8) * 255
  return raw


def _compute_real_hand_mask(small_bgr: np.ndarray) -> np.ndarray:
  """
  Isolates genuine lower-frame hands/thumbs for quad edge detection so warm
  background tiles/carpets around top/side card edges are never misclassified as skin.
  Fills small interior fingernail highlights so the thumb boundary does not bisect the card.
  """
  sh, sw = small_bgr.shape[:2]
  strict_skin = _compute_skin_raw_mask(small_bgr)

  opened = cv2.morphologyEx(strict_skin, cv2.MORPH_OPEN, np.ones((3, 3), np.uint8))
  closed = cv2.morphologyEx(opened, cv2.MORPH_CLOSE, np.ones((5, 5), np.uint8))

  # Fill small interior holes (e.g. pale fingernail specular highlights)
  ff = cv2.copyMakeBorder(closed, 1, 1, 1, 1, cv2.BORDER_CONSTANT, value=0)
  flood_mask = np.zeros((sh + 4, sw + 4), np.uint8)
  cv2.floodFill(ff, flood_mask, (0, 0), 128)
  holes_raw = (ff[1:-1, 1:-1] == 0).astype(np.uint8) * 255
  h_num, h_labels, h_stats, _ = cv2.connectedComponentsWithStats(holes_raw, connectivity=8)
  max_hole = int(sw * sh * 0.025)
  for lbl in range(1, h_num):
    if 0 < h_stats[lbl, cv2.CC_STAT_AREA] <= max_hole:
      closed[h_labels == lbl] = 255

  num_lbl, labels, stats, centroids = cv2.connectedComponentsWithStats(closed, connectivity=8)
  hand = np.zeros_like(closed)
  min_area = int(sw * sh * 0.005)
  max_area = int(sw * sh * 0.35)
  for lbl in range(1, num_lbl):
    area = int(stats[lbl, cv2.CC_STAT_AREA])
    if area < min_area or area > max_area:
      continue
    y0 = int(stats[lbl, cv2.CC_STAT_TOP])
    h_box = int(stats[lbl, cv2.CC_STAT_HEIGHT])
    y_max = y0 + h_box
    cy = float(centroids[lbl][1])
    if y_max >= sh - 6 or (cy >= sh * 0.52 and area >= int(sw * sh * 0.012)):
      hand[labels == lbl] = 255
  return hand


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
  slope = float(np.clip(slope, -0.36, 0.36))
  intercept = my - slope * mx
  return slope, intercept, float(np.mean(w_i))


def _refine_quad_fullres(photo_bgr: np.ndarray, quad: np.ndarray) -> np.ndarray:
  """
  Snaps each of the 4 card sides directly in full-resolution coordinates along its
  outward normal (+/-12 px) so low-res scaling cannot leave >6 px border slivers.
  """
  h, w = photo_bgr.shape[:2]
  gray = cv2.cvtColor(photo_bgr, cv2.COLOR_BGR2GRAY).astype(np.float32)
  b_f = photo_bgr[:, :, 0].astype(np.float32)
  g_f = photo_bgr[:, :, 1].astype(np.float32)
  r_f = photo_bgr[:, :, 2].astype(np.float32)

  cx = float(np.mean(quad[:, 0]))
  cy = float(np.mean(quad[:, 1]))
  lines: List[Tuple[float, float]] = []

  for side in range(4):
    p0 = quad[side]
    p1 = quad[(side + 1) % 4]
    ex, ey = float(p1[0] - p0[0]), float(p1[1] - p0[1])
    seg_len = math.hypot(ex, ey)
    if seg_len < 32.0:
      return quad
    nx, ny = ey / seg_len, -ex / seg_len
    mx, my = 0.5 * (float(p0[0]) + float(p1[0])), 0.5 * (float(p0[1]) + float(p1[1]))
    if (mx - cx) * nx + (my - cy) * ny < 0.0:
      nx, ny = -nx, -ny

    snaps: List[Tuple[float, float, float]] = []
    for k in range(36):
      t = 0.10 + 0.80 * (k / 35.0)
      bx = float(p0[0]) + ex * t
      by = float(p0[1]) + ey * t
      best_score = 0.0
      best_s = 0
      skip_skin = False
      for s in range(-12, 13):
        x_in = int(round(bx + nx * (s - 2)))
        y_in = int(round(by + ny * (s - 2)))
        x_out = int(round(bx + nx * (s + 2)))
        y_out = int(round(by + ny * (s + 2)))
        if x_in < 1 or x_in >= w - 1 or y_in < 1 or y_in >= h - 1 or x_out < 1 or x_out >= w - 1 or y_out < 1 or y_out >= h - 1:
          skip_skin = True
          break
        ro = r_f[y_out, x_out]
        go = g_f[y_out, x_out]
        bo = b_f[y_out, x_out]
        if s >= 0 and y_out > h * 0.50 and (ro - bo) >= 20.0 and ro > go:
          skip_skin = True
          break
        diff = gray[y_in, x_in] - gray[y_out, x_out]
        abs_grad = abs(r_f[y_in, x_in] - ro) + abs(g_f[y_in, x_in] - go) + abs(b_f[y_in, x_in] - bo)
        score = diff * 3.0 + abs_grad * 0.5 if diff > 3.0 else abs_grad * 0.4
        if score > best_score:
          best_score = score
          best_s = s
      if not skip_skin and best_score > 10.0:
        snaps.append((bx + nx * best_s, by + ny * best_s, best_score))

    is_vert = side in (1, 3)
    fallback = mx if is_vert else my
    m_s, c_s, _ = _fit_line_segment_ridge(snaps, vertical=is_vert, fallback_coord=fallback)
    if len(snaps) < 8:
      # Preserve rough direction from candidate segment if occluded
      if is_vert:
        m_s = float(np.clip(ex / ey if abs(ey) > 1e-3 else 0.0, -0.36, 0.36))
        c_s = mx - m_s * my
      else:
        m_s = float(np.clip(ey / ex if abs(ex) > 1e-3 else 0.0, -0.36, 0.36))
        c_s = my - m_s * mx
    lines.append((m_s, c_s))

  def intersect_vh(m_v: float, c_v: float, m_h: float, c_h: float) -> Tuple[float, float]:
    denom = 1.0 - m_v * m_h
    if abs(denom) < 1e-4:
      return c_v, c_h
    yi = (m_h * c_v + c_h) / denom
    xi = m_v * yi + c_v
    return float(xi), float(yi)

  tl = intersect_vh(lines[3][0], lines[3][1], lines[0][0], lines[0][1])
  tr = intersect_vh(lines[1][0], lines[1][1], lines[0][0], lines[0][1])
  br = intersect_vh(lines[1][0], lines[1][1], lines[2][0], lines[2][1])
  bl = intersect_vh(lines[3][0], lines[3][1], lines[2][0], lines[2][1])
  refined = _order_quad_pts(np.array([tl, tr, br, bl], dtype=np.float32))

  if not _quad_corner_angles_ok(refined, min_deg=72.0, max_deg=108.0):
    return quad
  rw = 0.5 * (float(np.hypot(*(refined[1] - refined[0]))) + float(np.hypot(*(refined[2] - refined[3]))))
  rh = 0.5 * (float(np.hypot(*(refined[3] - refined[0]))) + float(np.hypot(*(refined[2] - refined[1]))))
  ratio = rw / max(1.0, rh)
  if ratio < 0.60 or ratio > 0.82:
    return quad
  if float(np.max(np.abs(refined - quad))) > 22.0:
    return quad
  return refined


def _locate_card_by_gradient_ridges(
  small: np.ndarray,
  lab: np.ndarray,
  gx: np.ndarray,
  gy: np.ndarray,
  non_skin: np.ndarray,
) -> Optional[np.ndarray]:
  sh, sw = small.shape[:2]
  gray_s = cv2.cvtColor(small, cv2.COLOR_BGR2GRAY).astype(np.float32)
  gx_clean = gx * (non_skin > 0).astype(np.float32)
  gy_clean = gy * (non_skin > 0).astype(np.float32)

  # Exclude replicated constant-padding strips on cropped/padded shots
  col_std = np.std(gray_s, axis=0)
  row_std = np.std(gray_s, axis=1)
  gx_clean[:, col_std < 2.0] = 0.0
  gy_clean[row_std < 2.0, :] = 0.0

  # Exclude an outer 5% border noise frame
  mx = max(6, int(sw * 0.05))
  my = max(6, int(sh * 0.05))

  # 1) Vertical card edges across mid-height bands (also check tight center band for far shots)
  best_lr: Optional[Tuple[int, int]] = None
  for y0_frac, y1_frac in ((0.16, 0.72), (0.34, 0.62)):
    mid_y0, mid_y1 = int(sh * y0_frac), int(sh * y1_frac)
    col_profile = np.sum(gx_clean[mid_y0:mid_y1, :], axis=0)
    col_profile[:mx] = 0.0
    col_profile[sw - mx :] = 0.0
    left_end = int(sw * 0.48)
    right_start = int(sw * 0.52)
    if left_end <= mx or right_start >= sw - mx:
      continue
    xl = int(mx + np.argmax(col_profile[mx:left_end]))
    xr = int(right_start + np.argmax(col_profile[right_start : sw - mx]))
    if xr - xl >= sw * 0.18:
      best_lr = (xl, xr)
      break
  if best_lr is None:
    return None
  x_l0, x_r0 = best_lr

  # 2) Horizontal top/bottom card edges projected inside [x_l0 + 6% .. x_r0 - 6%]
  hx0 = min(sw - 8, x_l0 + max(6, int((x_r0 - x_l0) * 0.06)))
  hx1 = max(hx0 + 8, x_r0 - max(6, int((x_r0 - x_l0) * 0.06)))
  row_profile = np.sum(gy_clean[:, hx0:hx1], axis=1)
  row_profile[:my] = 0.0
  row_profile[sh - my :] = 0.0

  top_end = int(sh * 0.48)
  if top_end <= my:
    return None
  y_t0 = int(my + np.argmax(row_profile[my:top_end]))

  est_h = (x_r0 - x_l0) / TARGET_RATIO
  bot_start = max(int(sh * 0.48), int(round(y_t0 + est_h * 0.75)))
  bot_end = min(sh - my, int(round(y_t0 + est_h * 1.25)))
  if bot_end <= bot_start + 4:
    bot_start = min(sh - my - 8, int(sh * 0.50))
    bot_end = sh - my
  if bot_end <= bot_start:
    return None
  y_b0 = int(bot_start + np.argmax(row_profile[bot_start:bot_end]))
  if y_b0 - y_t0 < sh * 0.20:
    return None

  # 3) Refine each of the 4 straight sides via ridge peaks within +/- 6px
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


def _locate_card_by_paper_blob(small: np.ndarray, non_skin: np.ndarray) -> Optional[np.ndarray]:
  """
  Center-seeded neutral-paper connected component + ConvexHull minAreaRect.
  Cleanly locates tilted cards, far-shot cards, and cards partially indented by a thumb.
  """
  sh, sw = small.shape[:2]
  cy0, cy1 = int(sh * 0.42), int(sh * 0.54)
  cx0, cx1 = int(sw * 0.44), int(sw * 0.56)
  patch = small[cy0:cy1, cx0:cx1]
  b_p, g_p, r_p = cv2.split(patch)
  neutral = (r_p.astype(np.int16) - b_p.astype(np.int16)) <= 18
  if np.count_nonzero(neutral) >= 16:
    ref_bgr = np.array(
      [float(np.median(b_p[neutral])), float(np.median(g_p[neutral])), float(np.median(r_p[neutral]))],
      dtype=np.float32,
    )
  else:
    ref_bgr = np.median(patch.reshape(-1, 3), axis=0).astype(np.float32)

  b_s, g_s, r_s = cv2.split(small)
  diff = small.astype(np.float32) - ref_bgr[None, None, :]
  dist = np.sqrt(np.sum(diff * diff, axis=2))
  paper_mask = ((dist <= 46.0) & ((r_s.astype(np.int16) - b_s.astype(np.int16)) <= 16) & (non_skin > 0)).astype(np.uint8) * 255

  num_lbl, labels, stats, _ = cv2.connectedComponentsWithStats(paper_mask, connectivity=4)
  seed_lbl = int(labels[int(sh * 0.48), sw // 2])
  if seed_lbl <= 0:
    return None
  area = int(stats[seed_lbl, cv2.CC_STAT_AREA])
  total = sw * sh
  if area < int(total * 0.035) or area > int(total * 0.65):
    return None

  comp = (labels == seed_lbl).astype(np.uint8) * 255
  pts = cv2.findNonZero(comp)
  if pts is None or len(pts) < 40:
    return None
  hull = cv2.convexHull(pts)
  rect = cv2.minAreaRect(hull)
  box = cv2.boxPoints(rect).astype(np.float32)
  return _order_quad_pts(box)


def locate_blank_card_quad(photo_bgr: np.ndarray) -> Tuple[np.ndarray, str]:
  h, w = photo_bgr.shape[:2]
  scale = 480.0 / float(max(w, h))
  sw, sh = max(64, int(round(w * scale))), max(64, int(round(h * scale)))
  small = cv2.resize(photo_bgr, (sw, sh), interpolation=cv2.INTER_AREA)
  gray = cv2.cvtColor(small, cv2.COLOR_BGR2GRAY)
  blur = cv2.GaussianBlur(gray, (5, 5), 0)

  # Lab directional gradient magnitude weighted strictly by verified lower-frame hand mask
  lab = cv2.cvtColor(cv2.GaussianBlur(small, (3, 3), 0), cv2.COLOR_BGR2LAB)
  hand_real = _compute_real_hand_mask(small)
  skin_dil = cv2.dilate(hand_real, np.ones((7, 7), np.uint8))
  non_skin = (skin_dil == 0).astype(np.uint8) * 255

  gx = np.zeros((sh, sw), dtype=np.float32)
  gy = np.zeros((sh, sw), dtype=np.float32)
  for ch_idx, weight in ((0, 1.0), (1, 0.7), (2, 0.7)):
    ch = lab[:, :, ch_idx]
    gx += weight * np.abs(cv2.Sobel(ch, cv2.CV_32F, 1, 0, ksize=3))
    gy += weight * np.abs(cv2.Sobel(ch, cv2.CV_32F, 0, 1, ksize=3))
  edge_mag = np.hypot(gx, gy)

  candidates: List[Tuple[float, np.ndarray, str]] = []

  # Strategy 1: Multi-threshold Canny contours (including subtle contrast & far-shot sizes)
  edges_hi = cv2.dilate(cv2.Canny(blur, 40, 125), np.ones((3, 3), np.uint8))
  edges_lo = cv2.dilate(cv2.Canny(blur, 12, 40), np.ones((3, 3), np.uint8))
  edges_sub = cv2.dilate(cv2.Canny(blur, 5, 18), np.ones((3, 3), np.uint8))
  min_area = sw * sh * 0.035
  for label, edge_img in (("canny_hi", edges_hi), ("canny_lo", edges_lo), ("canny_subtle", edges_sub)):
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
      cnt_area = cv2.contourArea(cnt)
      if cnt_area > min_area:
        hull = cv2.convexHull(cnt)
        rect = cv2.minAreaRect(hull)
        rect_area = max(1.0, float(rect[1][0] * rect[1][1]))
        if cnt_area / rect_area >= 0.72:
          box = _order_quad_pts(cv2.boxPoints(rect).astype(np.float32))
          sc_m = _score_quad_candidate(box, edge_mag, non_skin, gray, sw, sh)
          if sc_m > -1e5:
            candidates.append((sc_m, box, f"minrect:{label}"))

  # Strategy 2: Center-seeded neutral paper blob + convexHull minAreaRect
  blob_quad = _locate_card_by_paper_blob(small, non_skin)
  if blob_quad is not None:
    sc_b = _score_quad_candidate(blob_quad, edge_mag, non_skin, gray, sw, sh)
    if sc_b > -1e5:
      avg_w = 0.5 * (np.hypot(*(blob_quad[1] - blob_quad[0])) + np.hypot(*(blob_quad[2] - blob_quad[3])))
      avg_h = 0.5 * (np.hypot(*(blob_quad[3] - blob_quad[0])) + np.hypot(*(blob_quad[2] - blob_quad[1])))
      ratio_err = abs((avg_w / max(1.0, avg_h)) - TARGET_RATIO)
      if ratio_err < 0.025:
        sc_b += 3.0
      candidates.append((sc_b, blob_quad, "paper_blob_hull"))

  # Strategy 3: Skin-masked gradient ridge projection & 4-line intersection
  ridge_quad = _locate_card_by_gradient_ridges(small, lab, gx, gy, non_skin)
  if ridge_quad is not None:
    sc_r = _score_quad_candidate(ridge_quad, edge_mag, non_skin, gray, sw, sh)
    if sc_r > -1e5:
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
    pts_snapped = _refine_quad_fullres(photo_bgr, pts)
    return pts_snapped, f"{method}+fullres_snap"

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
  Card-interior-seeded geodesic skin segmentation:
  - Uses hemoglobin chroma filter (R > G > B, R-G >= 0.88*(G-B), Lab a*/b*, YCrCb) to reject
    yellow/tan patterned floor tiles and neutral card paper
  - Seeds strictly inside the detected card surface where no floor background exists, measures
    the finger's actual Lab (a*, b*) tone, and grows outward ONLY within chromatically matching
    skin pixels in the gripping card-half
  - Fills small interior fingernail specular highlights <= 3.5% of ROI
  - Enforces strict overlap & area bounds so background blobs can never pass as skin
  Returns (feathered_alpha_u8, eroded_core_bool).
  """
  rh, rw = roi_bgr.shape[:2]
  ycrcb = cv2.cvtColor(roi_bgr, cv2.COLOR_BGR2YCrCb)
  lab = cv2.cvtColor(roi_bgr, cv2.COLOR_BGR2LAB)
  b_ch, g_ch, r_ch = cv2.split(roi_bgr)
  r16, g16, b16 = r_ch.astype(np.int16), g_ch.astype(np.int16), b_ch.astype(np.int16)
  rg = r16 - g16
  gb = g16 - b16
  rb = r16 - b16

  lab_a = lab[:, :, 1].astype(np.float32)
  lab_b = lab[:, :, 2].astype(np.float32)

  paper_region = (card_mask > 180) & (np.abs(lab_a - 128.0) <= 10.0) & (np.abs(lab_b - 128.0) <= 10.0)
  if np.count_nonzero(paper_region) >= 32:
    paper_a = float(np.median(lab_a[paper_region]))
    paper_b = float(np.median(lab_b[paper_region]))
  else:
    paper_a, paper_b = 128.0, 128.0

  luma = ycrcb[:, :, 0]
  cr = ycrcb[:, :, 1]
  cb = ycrcb[:, :, 2]

  strict_skin = (
    (luma >= 45)
    & (rb >= 16)
    & (rg >= 5)
    & (gb >= 5)
    & (rg.astype(np.float32) >= gb.astype(np.float32) * 0.88)
    & (cr >= 136)
    & (cr <= 178)
    & (cb >= 77)
    & (cb <= 124)
    & (lab_a >= 133.0)
    & (lab_a <= 172.0)
    & (lab_b >= 132.0)
    & (lab_b <= 175.0)
  )

  chroma_diff = np.hypot(lab_a - paper_a, lab_b - paper_b)
  card_area = card_mask > 64
  card_interior = cv2.erode((card_mask > 128).astype(np.uint8), np.ones((7, 7), np.uint8)) > 0
  card_total = max(1, int(np.count_nonzero(card_area)))

  inside_card_skin = (
    card_area
    & (luma >= 45)
    & (chroma_diff >= 14.0)
    & (lab_a >= max(131.0, paper_a + 6.0))
    & (rb >= 14)
    & (rg >= 4)
    & (cr >= 134)
  )

  seed_mask = card_area & strict_skin
  min_seeds = max(8, int(round(card_total * 0.0008)))
  if np.count_nonzero(seed_mask) < min_seeds:
    empty_u8 = np.zeros((rh, rw), dtype=np.uint8)
    return empty_u8, np.zeros((rh, rw), dtype=bool)

  s_a = float(np.median(lab_a[seed_mask]))
  s_b = float(np.median(lab_b[seed_mask]))

  card_ys, _ = np.where(card_area)
  card_min_y = int(np.min(card_ys))
  card_max_y = int(np.max(card_ys))
  card_h = max(1, card_max_y - card_min_y)
  seed_ys, _ = np.where(seed_mask)
  seed_med_y = float(np.median(seed_ys))

  # Anti-wrap guard: hand gripping from lower region never wraps above upper 40% of card
  y_coords = np.arange(rh, dtype=np.int32)[:, None]
  if seed_med_y >= card_min_y + card_h * 0.50:
    grip_zone = y_coords >= (card_min_y + int(round(card_h * 0.40)))
  else:
    grip_zone = y_coords <= (card_max_y - int(round(card_h * 0.40)))

  ext_skin_close = (
    (~card_area)
    & strict_skin
    & (lab_a >= max(133.0, s_a - 6.0))
    & (np.hypot(lab_a - s_a, lab_b - s_b) <= 22.0)
    & grip_zone
  )

  cand = ((seed_mask | inside_card_skin | ext_skin_close).astype(np.uint8)) * 255
  k_close = max(5, int(round(rw * 0.015)) | 1)
  k_close = min(9, k_close)
  closed = cv2.morphologyEx(cand, cv2.MORPH_CLOSE, cv2.getStructuringElement(cv2.MORPH_ELLIPSE, (k_close, k_close)))

  # Pad by 1px before floodFill so exterior background seeds connect around all edges cleanly
  ff = cv2.copyMakeBorder(closed, 1, 1, 1, 1, cv2.BORDER_CONSTANT, value=0)
  flood_mask = np.zeros((rh + 4, rw + 4), np.uint8)
  cv2.floodFill(ff, flood_mask, (0, 0), 128)
  holes_raw = (ff[1:-1, 1:-1] == 0).astype(np.uint8) * 255

  # Keep only genuine small interior holes (e.g. nail specular highlights <= 3.5% of ROI)
  holes = np.zeros_like(holes_raw)
  max_hole_area = int(rw * rh * 0.035)
  h_num, h_labels, h_stats, _ = cv2.connectedComponentsWithStats(holes_raw, connectivity=8)
  for lbl in range(1, h_num):
    if 0 < h_stats[lbl, cv2.CC_STAT_AREA] <= max_hole_area:
      holes[h_labels == lbl] = 255

  filled = cv2.bitwise_or(closed, holes)

  num_lbl, labels, stats, _ = cv2.connectedComponentsWithStats(filled, connectivity=8)
  kept = np.zeros_like(filled)
  min_comp = max(16, int(rw * rh * 0.001))
  min_interior_overlap = max(8, int(card_total * 0.002))
  for lbl in range(1, num_lbl):
    if stats[lbl, cv2.CC_STAT_AREA] < min_comp:
      continue
    comp = labels == lbl
    if not np.any(comp & seed_mask):
      continue
    overlap_cnt = int(np.count_nonzero(comp & card_area))
    interior_overlap_cnt = int(np.count_nonzero(comp & card_interior))
    if interior_overlap_cnt >= min_interior_overlap and overlap_cnt <= int(card_total * 0.45):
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


def _prepare_sample_context(sample_bgr: np.ndarray, quad: np.ndarray) -> dict:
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
  hand_cov_pct = 100.0 * float(np.count_nonzero(hand_mask > 64)) / float(max(1, rw * rh))

  ideal_bin = (card_mask > 128).astype(np.uint8)
  dist_in = cv2.distanceTransform(ideal_bin, cv2.DIST_L2, 5)
  dist_out = cv2.distanceTransform((1 - ideal_bin).astype(np.uint8), cv2.DIST_L2, 5)
  sd_px = np.where(ideal_bin > 0, -dist_in, dist_out)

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

  ww, wh = 750, 1050
  illum_work = cv2.resize(illum_i, (ww, wh), interpolation=cv2.INTER_CUBIC).astype(np.float32) / 255.0
  src_w = np.array([[0, 0], [ww, 0], [ww, wh], [0, wh]], dtype=np.float32)
  h_w_to_roi = cv2.getPerspectiveTransform(src_w, quad_roi)
  illum_roi_bgr = cv2.warpPerspective(
    np.clip(illum_work * 255.0, 0, 255).astype(np.uint8),
    h_w_to_roi,
    (rw, rh),
    flags=cv2.INTER_LINEAR,
    borderMode=cv2.BORDER_REPLICATE,
  )
  illum_roi_luma = cv2.cvtColor(illum_roi_bgr, cv2.COLOR_BGR2GRAY).astype(np.float32)

  alpha_card = (card_mask.astype(np.float32) / 255.0)[:, :, None]
  alpha_hand = (hand_mask.astype(np.float32) / 255.0)[:, :, None]

  cm_outer = (card_mask > 20).astype(np.uint8)
  k_ignore = 2 * PERIMETER_IGNORE_PX + 1
  k_check = 2 * (PERIMETER_IGNORE_PX + 8) + 1
  k_bg = 2 * (PERIMETER_IGNORE_PX + 18) + 1
  dil_ignore = cv2.dilate(cm_outer, np.ones((k_ignore, k_ignore), np.uint8)) > 0
  dil_check = cv2.dilate(cm_outer, np.ones((k_check, k_check), np.uint8)) > 0
  dil_bg = cv2.dilate(cm_outer, np.ones((k_bg, k_bg), np.uint8)) > 0
  inspect_ring = dil_check & (~dil_ignore) & (~(hand_mask > 16))
  bg_ring = dil_bg & (~dil_check) & (hand_mask < 16)
  roi_gray = cv2.cvtColor(roi_bgr, cv2.COLOR_BGR2GRAY)
  out_bg_med = float(np.median(roi_gray[bg_ring])) if np.count_nonzero(bg_ring) >= 16 else 120.0

  paper_px = np.clip(np.round(paper_bgr), 0, 255).astype(np.uint8).reshape(1, 1, 3)
  paper_lab = cv2.cvtColor(paper_px, cv2.COLOR_BGR2LAB)[0, 0].astype(np.float32)
  paper_luma = float(0.299 * paper_bgr[2] + 0.587 * paper_bgr[1] + 0.114 * paper_bgr[0])

  ew, eh = 250, 350
  dst_e = np.array([[0, 0], [ew, 0], [ew, eh], [0, eh]], dtype=np.float32)
  h_p_to_e = cv2.getPerspectiveTransform(quad, dst_e)
  h_e_to_roi = cv2.getPerspectiveTransform(dst_e, quad_roi)
  rect_hand = (
    cv2.warpPerspective(
      (hand_mask > 16).astype(np.uint8) * 255,
      cv2.getPerspectiveTransform(quad_roi, dst_e),
      (ew, eh),
      flags=cv2.INTER_NEAREST,
    )
    > 32
  )
  illum_e = np.maximum(cv2.resize(illum_work, (ew, eh), interpolation=cv2.INTER_LINEAR), 0.20)

  return {
    "x0": x0, "y0": y0, "x1": x1, "y1": y1, "rw": rw, "rh": rh,
    "roi_bgr": roi_bgr, "roi_f": roi_bgr.astype(np.float32), "roi_gray": roi_gray,
    "card_mask": card_mask, "ideal_bin": ideal_bin, "sd_px": sd_px,
    "hand_mask": hand_mask, "hand_eroded": hand_eroded, "hand_cov_pct": hand_cov_pct,
    "alpha_card": alpha_card, "alpha_hand": alpha_hand,
    "paper_bgr": paper_bgr, "paper_luma": paper_luma, "paper_lab": paper_lab,
    "illum_work": illum_work, "illum_roi_luma": illum_roi_luma, "h_w_to_roi": h_w_to_roi, "h_e_to_roi": h_e_to_roi,
    "inspect_ring": inspect_ring, "out_bg_med": out_bg_med,
    "h_p_to_e": h_p_to_e, "rect_hand": rect_hand, "illum_e": illum_e,
  }


def render_and_check_card(
  sample_bgr: np.ndarray,
  quad: np.ndarray,
  card_bgr: np.ndarray,
  card_name: str,
  save_debug_dir: Optional[Path] = None,
  log_diagnostics: bool = False,
  sample_name: str = "",
  sample_ctx: Optional[dict] = None,
) -> dict:
  t0 = time.perf_counter()
  ctx = sample_ctx if sample_ctx is not None else _prepare_sample_context(sample_bgr, quad)

  x0, y0, x1, y1 = ctx["x0"], ctx["y0"], ctx["x1"], ctx["y1"]
  rw, rh = ctx["rw"], ctx["rh"]
  roi_bgr = ctx["roi_bgr"]
  roi_f = ctx["roi_f"]
  card_mask = ctx["card_mask"]
  hand_mask = ctx["hand_mask"]
  hand_eroded = ctx["hand_eroded"]
  alpha_card = ctx["alpha_card"]
  alpha_hand = ctx["alpha_hand"]
  illum_work = ctx["illum_work"]
  h_w_to_roi = ctx["h_w_to_roi"]
  inspect_ring = ctx["inspect_ring"]
  out_bg_med = ctx["out_bg_med"]
  paper_luma = ctx["paper_luma"]
  paper_lab = ctx["paper_lab"]
  h_p_to_e = ctx["h_p_to_e"]
  rect_hand = ctx["rect_hand"]
  illum_e = ctx["illum_e"]

  # Preserve exact asset alignment (paint outer 2.6% border white without cropping/stretching)
  ww, wh = 750, 1050
  ink_work = cv2.resize(card_bgr, (ww, wh), interpolation=cv2.INTER_AREA)
  bx = max(3, int(round(ww * 0.026)))
  by = max(3, int(round(wh * 0.026)))
  ink_work[:by, :] = 255
  ink_work[-by:, :] = 255
  ink_work[:, :bx] = 255
  ink_work[:, -bx:] = 255
  printed_work = np.clip(ink_work.astype(np.float32) * illum_work, 0, 255).astype(np.uint8)

  warped_card = cv2.warpPerspective(
    printed_work, h_w_to_roi, (rw, rh), flags=cv2.INTER_LINEAR, borderMode=cv2.BORDER_REPLICATE
  )

  # Strict layer order: out = M * orig + (1 - M) * card_composite
  card_comp = roi_f * (1.0 - alpha_card) + warped_card.astype(np.float32) * alpha_card
  out_roi = np.clip(np.round(roi_f * alpha_hand + card_comp * (1.0 - alpha_hand)), 0, 255).astype(np.uint8)

  # Force max abs diff = 0 inside eroded hand mask M
  out_roi[hand_eroded] = roi_bgr[hand_eroded]

  # Perimeter sliver check on the real card outline, ignoring the 6 px border band:
  # detects either unintended composite bleed outside card_mask or neutral bright white-card
  # slivers exposed by an inset/offset quad, without false-positives on warm patterned floor tiles.
  gray_out_roi = cv2.cvtColor(out_roi, cv2.COLOR_BGR2GRAY)
  out_lab = cv2.cvtColor(out_roi, cv2.COLOR_BGR2LAB).astype(np.float32)
  paper_chroma_dist = np.hypot(out_lab[:, :, 1] - paper_lab[1], out_lab[:, :, 2] - paper_lab[2])
  altered_outside = np.max(np.abs(out_roi.astype(np.int16) - roi_bgr.astype(np.int16)), axis=2) > 16
  bright_paper_sliver = (
    (out_bg_med < 175.0)
    & (gray_out_roi > out_bg_med + 52.0)
    & (gray_out_roi >= max(110.0, paper_luma - 38.0))
    & (paper_chroma_dist <= 18.0)
  )
  sliver_mask_bool = inspect_ring & (altered_outside | bright_paper_sliver)
  leftover_slivers = int(np.count_nonzero(sliver_mask_bool))
  if leftover_slivers > 0:
    out_roi = cv2.inpaint(out_roi, sliver_mask_bool.astype(np.uint8) * 255, 4, cv2.INPAINT_TELEA)
    gray_after = cv2.cvtColor(out_roi, cv2.COLOR_BGR2GRAY)
    lab_after = cv2.cvtColor(out_roi, cv2.COLOR_BGR2LAB).astype(np.float32)
    chroma_after = np.hypot(lab_after[:, :, 1] - paper_lab[1], lab_after[:, :, 2] - paper_lab[2])
    altered_after = np.max(np.abs(out_roi.astype(np.int16) - roi_bgr.astype(np.int16)), axis=2) > 18
    paper_after = (
      (out_bg_med < 175.0)
      & (gray_after > out_bg_med + 55.0)
      & (gray_after >= max(110.0, paper_luma - 38.0))
      & (chroma_after <= 18.0)
    )
    leftover_slivers_after = int(np.count_nonzero(inspect_ring & (altered_after | paper_after)))
  else:
    leftover_slivers_after = 0

  out_photo = sample_bgr.copy()
  out_photo[y0:y1, x0:x1] = out_roi

  # Compute Check 7: rectified SSIM on aligned INNER area of card (ignoring outer >= 10px border + hand mask)
  ew, eh = 250, 350
  rect_out = cv2.warpPerspective(out_photo, h_p_to_e, (ew, eh), flags=cv2.INTER_AREA)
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

  # Check 10-12 on rendered face (white-balanced back by scene illumination map for true halo check)
  top_strip = out_g[0, 12:-12]
  edge_smooth_ok = float(np.mean(np.abs(np.diff(top_strip)))) < 14.0
  halo_free_ok = True
  if card_name.endswith("H.png") or card_name.endswith("D.png"):
    if card_name[0] not in ("J", "Q", "K"):
      rect_norm = np.clip(rect_out.astype(np.float32) / illum_e, 0.0, 255.0)
      r_r = rect_norm[8:-8, 8:-8, 2]
      g_r = rect_norm[8:-8, 8:-8, 1]
      l_r = (0.299 * r_r + 0.587 * g_r + 0.114 * rect_norm[8:-8, 8:-8, 0]).astype(np.float32)
      red_dil = cv2.dilate(((r_r - g_r) >= 65.0).astype(np.uint8), np.ones((5, 5), np.uint8)) > 0
      dark_edge = (l_r < 85.0) & ((r_r - g_r) < 30.0) & red_dil & (~rect_hand[8:-8, 8:-8])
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

  realism_info = compute_realism_report_py(
    orig_bgr=sample_bgr,
    gen_bgr=out_photo,
    quad=quad,
    card_bgr=card_bgr,
    card_name=card_name,
    mode="blank",
    sample_ctx=ctx,
    precomputed_ssim=render_ssim,
    precomputed_slivers=leftover_slivers_after,
    edge_smooth_ok=edge_smooth_ok,
    halo_free_ok=halo_free_ok,
  )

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
    "realism_score": realism_info["score"],
    "realism_verdict": realism_info["verdict"],
    "realism_checks": realism_info["checks"],
    "out_photo": out_photo,
    "render_ms": elapsed_ms,
  }


def compute_realism_report_py(
  orig_bgr: np.ndarray,
  gen_bgr: np.ndarray,
  quad: np.ndarray,
  card_bgr: np.ndarray,
  card_name: str = "AS.png",
  mode: str = "blank",
  real_ref_quad: Optional[np.ndarray] = None,
  sample_ctx: Optional[dict] = None,
  precomputed_ssim: Optional[float] = None,
  precomputed_slivers: Optional[int] = None,
  edge_smooth_ok: bool = True,
  halo_free_ok: bool = True,
) -> dict:
  ctx = sample_ctx if sample_ctx is not None else _prepare_sample_context(orig_bgr, quad)
  ref_quad = real_ref_quad if real_ref_quad is not None else quad
  x0, y0, x1, y1 = ctx["x0"], ctx["y0"], ctx["x1"], ctx["y1"]
  rw, rh = ctx["rw"], ctx["rh"]
  orig_roi = orig_bgr[y0:y1, x0:x1]
  gen_roi = gen_bgr[y0:y1, x0:x1]
  hand_mask = ctx["hand_mask"]
  hand_eroded = ctx["hand_eroded"]
  ideal_mask = ctx["card_mask"] > 32
  ideal_bin = ctx["ideal_bin"]
  sd_px = ctx["sd_px"]

  # Check A: Untouched outside ideal rounded quad dilated by 3px and outside hand mask (full frame)
  full_diff = np.max(np.abs(gen_bgr.astype(np.int16) - orig_bgr.astype(np.int16)), axis=2)
  full_hand = np.zeros(orig_bgr.shape[:2], dtype=bool)
  full_hand[y0:y1, x0:x1] = hand_mask > 32
  full_dilated_card = np.zeros(orig_bgr.shape[:2], dtype=bool)
  dil3 = cv2.dilate(ideal_mask.astype(np.uint8), np.ones((7, 7), np.uint8)) > 0
  full_dilated_card[y0:y1, x0:x1] = dil3
  outside_zone = (~full_dilated_card) & (~full_hand)
  outside_total = max(1, int(np.count_nonzero(outside_zone)))
  outside_changed = int(np.count_nonzero(full_diff[outside_zone] > 1))
  outside_pct = 100.0 * outside_changed / float(outside_total)
  pass_a = outside_pct <= 0.15
  score_a = int(round(max(0.0, 100.0 - outside_pct * 35.0))) if pass_a else int(round(max(0.0, 62.0 - outside_pct * 18.0)))

  # Check B: One edge (no 2-card area mismatch, no peeking border slivers, no pale inner rect)
  area_q = float(cv2.contourArea(quad.astype(np.float32)))
  area_r = max(1.0, float(cv2.contourArea(ref_quad.astype(np.float32))))
  area_ratio = area_q / area_r
  area_ok = 0.90 <= area_ratio <= 1.035

  ew, eh = 250, 350
  h_p_to_e = ctx["h_p_to_e"]
  rect_orig = cv2.warpPerspective(orig_bgr, h_p_to_e, (ew, eh), flags=cv2.INTER_AREA)
  rect_gen = cv2.warpPerspective(gen_bgr, h_p_to_e, (ew, eh), flags=cv2.INTER_AREA)
  rect_ref = cv2.resize(card_bgr, (ew, eh), interpolation=cv2.INTER_AREA)
  rect_hand = ctx["rect_hand"]

  # Ghost band 8px outside card quad
  cm_u8 = ideal_mask.astype(np.uint8)
  band_8 = (cv2.dilate(cm_u8, np.ones((17, 17), np.uint8)) > 0) & (~dil3) & (~(hand_mask > 32))
  roi_diff = np.max(np.abs(gen_roi.astype(np.int16) - orig_roi.astype(np.int16)), axis=2)
  ghost_pct = 100.0 * float(np.count_nonzero(roi_diff[band_8] > 14)) / float(max(1, int(np.count_nonzero(band_8))))

  # Margin vs interior delta
  gen_gray_flat = cv2.cvtColor(rect_gen, cv2.COLOR_BGR2GRAY).astype(np.float32)
  orig_gray_flat = cv2.cvtColor(rect_orig, cv2.COLOR_BGR2GRAY).astype(np.float32)
  ref_gray_flat = cv2.cvtColor(rect_ref, cv2.COLOR_BGR2GRAY).astype(np.float32)
  white_ref = ref_gray_flat > 218.0
  border_zone = np.zeros((eh, ew), dtype=bool)
  border_zone[:14, :] = True
  border_zone[-14:, :] = True
  border_zone[:, :14] = True
  border_zone[:, -14:] = True
  interior_white = (~border_zone) & white_ref & (~rect_hand)
  margin_white = border_zone & white_ref & (~rect_hand)
  if np.any(interior_white) and np.any(margin_white):
    margin_delta = abs(float(np.median(gen_gray_flat[margin_white])) - float(np.median(gen_gray_flat[interior_white])))
  else:
    margin_delta = 0.0

  slivers_n = precomputed_slivers if precomputed_slivers is not None else 0
  pass_b = area_ok and ghost_pct <= 1.2 and margin_delta <= 14.0 and slivers_n <= 4
  score_b = 100 if pass_b else int(round(max(0.0, 58.0 - ghost_pct * 10.0 - max(0.0, margin_delta - 10.0) * 2.0 - (35.0 if not area_ok else 0.0))))

  # Check C: Edge / Outline contour vs ideal rounded rectangle, edge notches, and leftover outside edge pixels
  hand_bool = hand_mask > 24
  non_hand_mask = ~hand_bool
  asset_ink_flat = ((ref_gray_flat < 215.0) | (np.min(rect_ref, axis=2) < 190)).astype(np.uint8) * 255
  asset_ink_roi = (
    cv2.warpPerspective(asset_ink_flat, ctx["h_e_to_roi"], (rw, rh), flags=cv2.INTER_NEAREST) > 128
  )
  asset_ink_dil3 = cv2.dilate(asset_ink_roi.astype(np.uint8), np.ones((5, 5), np.uint8)) > 0

  gen_gray_roi = cv2.cvtColor(gen_roi, cv2.COLOR_BGR2GRAY).astype(np.float32)
  orig_gray_roi = ctx["roi_gray"].astype(np.float32)
  illum_roi_luma = ctx["illum_roi_luma"]
  out_bg_med = ctx["out_bg_med"]
  paper_luma = ctx["paper_luma"]
  paper_lab = ctx["paper_lab"]
  gen_lab_roi = cv2.cvtColor(gen_roi, cv2.COLOR_BGR2LAB).astype(np.float32)
  paper_chroma_dist_roi = np.hypot(gen_lab_roi[:, :, 1] - paper_lab[1], gen_lab_roi[:, :, 2] - paper_lab[2])

  inner_paper_sample = (sd_px <= -4.0) & non_hand_mask & (~asset_ink_dil3)
  paper_med_roi_luma = float(np.median(gen_gray_roi[inner_paper_sample])) if np.count_nonzero(inner_paper_sample) >= 32 else paper_luma

  # Notches / broken edge / background holes inside the ideal rounded rectangle where ref artwork is paper:
  # Compares against local shaded paper luma (illum_roi_luma) so normal lighting falloff never false-triggers.
  notch_color_drop = (illum_roi_luma - gen_gray_roi > 48.0) | (
    (out_bg_med < 175.0) & (gen_gray_roi < np.minimum(out_bg_med + 28.0, illum_roi_luma - 42.0))
  )
  notch_mask = (sd_px <= -1.4) & non_hand_mask & (~asset_ink_dil3) & notch_color_drop
  # On very pale/white backgrounds, also catch dark/broken edge notches inside the border rim
  if out_bg_med >= 175.0:
    notch_mask |= (sd_px <= -1.4) & (sd_px >= -20.0) & non_hand_mask & (~asset_ink_dil3) & (gen_gray_roi < illum_roi_luma - 48.0)
  bg_notch_px = int(np.count_nonzero(notch_mask))

  # Leftover original card edge pixels or composite bleed in the 1.5..10 px outside collar
  outside_collar = (sd_px > 1.5) & (sd_px <= 10.0) & non_hand_mask
  leftover_sliver_px = (
    (out_bg_med < 175.0)
    & (gen_gray_roi > out_bg_med + 52.0)
    & (gen_gray_roi >= max(110.0, paper_luma - 38.0))
    & (paper_chroma_dist_roi <= 18.0)
  )
  leftover_edge_px = int(np.count_nonzero(outside_collar & ((roi_diff > 16) | leftover_sliver_px)))

  # Actual composited card silhouette vs ideal rounded rectangle -> contour max deviation (px) & IoU
  outside_bleed = (sd_px > 1.0) & (sd_px <= 18.0) & non_hand_mask & ((roi_diff > 14) | leftover_sliver_px)
  actual_card_u8 = ((ideal_bin > 0) & (~notch_mask) | outside_bleed).astype(np.uint8)
  c_num, c_lbl, c_stats, _ = cv2.connectedComponentsWithStats(actual_card_u8, connectivity=8)
  if c_num > 1:
    main_lbl = 1 + int(np.argmax(c_stats[1:, cv2.CC_STAT_AREA]))
    main_comp = (c_lbl == main_lbl).astype(np.uint8)
  else:
    main_comp = actual_card_u8
  er_comp = cv2.erode(main_comp, np.ones((3, 3), np.uint8))
  actual_boundary = (main_comp > 0) & (er_comp == 0) & non_hand_mask & (sd_px <= 18.0)
  if np.any(actual_boundary):
    contour_max_dev_px = float(np.max(np.abs(sd_px[actual_boundary])))
  else:
    contour_max_dev_px = 0.0

  non_hand_zone = non_hand_mask & (sd_px <= 18.0)
  ideal_non_hand = (ideal_bin > 0) & non_hand_zone
  actual_non_hand = (actual_card_u8 > 0) & non_hand_zone
  iou_inter = int(np.count_nonzero(ideal_non_hand & actual_non_hand))
  iou_union = max(1, int(np.count_nonzero(ideal_non_hand | actual_non_hand)))
  outline_iou = float(iou_inter) / float(iou_union)
  if not area_ok:
    outline_iou = min(outline_iou, min(area_ratio, 1.0 / max(0.01, area_ratio)))
  pass_c = (outline_iou >= 0.99) and (bg_notch_px <= 18) and (contour_max_dev_px <= 4.5) and (leftover_edge_px <= 12)
  score_c = (
    100
    if pass_c
    else int(
      round(
        max(
          0.0,
          56.0
          - max(0, bg_notch_px - 10) * 0.45
          - max(0.0, contour_max_dev_px - 4.0) * 2.5
          - max(0, leftover_edge_px - 8) * 0.6,
        )
      )
    )
  )

  # Check D: Rank-aware face completeness (pips for A..10; central artwork SSIM & completeness for J/Q/K)
  rank = get_card_rank(card_name)
  is_court = rank in ("J", "Q", "K")
  is_joker = rank == "JOKER"
  req_ssim = get_rank_ssim_threshold(card_name)

  if precomputed_ssim is not None:
    face_ssim = float(precomputed_ssim)
  else:
    pad_ix, pad_iy = 10, 14
    out_g = gen_gray_flat[pad_iy:-pad_iy, pad_ix:-pad_ix]
    ref_g = ref_gray_flat[pad_iy:-pad_iy, pad_ix:-pad_ix]
    hc = rect_hand[pad_iy:-pad_iy, pad_ix:-pad_ix]
    v = ~hc
    if np.count_nonzero(v) > 100:
      om = max(1.0, float(np.mean(out_g[v])))
      rm = max(1.0, float(np.mean(ref_g[v])))
      oa = np.clip(out_g * (rm / om), 0, 255)
      oa[hc] = ref_g[hc]
      face_ssim = float(ssim_metric(oa, ref_g, data_range=255))
    else:
      face_ssim = 0.0

  paper_med_gen = float(np.median(gen_gray_flat[interior_white])) if np.any(interior_white) else 200.0
  # Corner index ink check applies to all 52 standard cards (skip mostly hand-occluded BR corner)
  tl_zone = np.zeros((eh, ew), dtype=bool)
  tl_zone[10:94, 8:56] = True
  br_zone = np.zeros((eh, ew), dtype=bool)
  br_zone[eh - 94 : eh - 10, ew - 56 : ew - 8] = True
  idx_missing_worst = 0.0
  for z_mask in (tl_zone, br_zone):
    z_all_ink = z_mask & (ref_gray_flat < 140.0)
    z_occ = int(np.count_nonzero(z_all_ink & rect_hand))
    z_exp = z_all_ink & (~rect_hand)
    exp_n = int(np.count_nonzero(z_exp))
    if exp_n >= 20 and z_occ <= int(np.count_nonzero(z_all_ink) * 0.55):
      found_n = int(np.count_nonzero(gen_gray_flat[z_exp] < (paper_med_gen * 0.88)))
      idx_missing_worst = max(idx_missing_worst, 1.0 - float(found_n) / float(exp_n))

  central_ssim = 1.0
  central_art_recall = 1.0
  missing_ink_ratio = idx_missing_worst
  if is_court:
    cy0, cy1, cx0, cx1 = 48, eh - 48, 38, ew - 38
    c_out = gen_gray_flat[cy0:cy1, cx0:cx1]
    c_ref = ref_gray_flat[cy0:cy1, cx0:cx1]
    c_hand = rect_hand[cy0:cy1, cx0:cx1]
    c_valid = ~c_hand
    if np.count_nonzero(c_valid) > 100:
      om_c = max(1.0, float(np.mean(c_out[c_valid])))
      rm_c = max(1.0, float(np.mean(c_ref[c_valid])))
      c_aligned = np.clip(c_out * (rm_c / om_c), 0, 255)
      c_aligned[c_hand] = c_ref[c_hand]
      central_ssim = float(ssim_metric(c_aligned, c_ref, data_range=255))
    else:
      central_ssim = 0.0

    # Artwork tonal/color completeness inside court frame (handles gold/yellow/red/black details)
    c_ref_bgr = rect_ref[cy0:cy1, cx0:cx1].astype(np.int16)
    c_gen_bgr = rect_gen[cy0:cy1, cx0:cx1].astype(np.int16)
    c_ref_spread = np.max(c_ref_bgr, axis=2) - np.min(c_ref_bgr, axis=2)
    c_gen_spread = np.max(c_gen_bgr, axis=2) - np.min(c_gen_bgr, axis=2)
    art_expected = ((c_ref < 185.0) | (c_ref_spread >= 45)) & c_valid
    if np.count_nonzero(art_expected) >= 60:
      art_present = (c_out < (paper_med_gen * 0.90)) | (c_gen_spread >= 24)
      central_art_recall = float(np.count_nonzero(art_present[art_expected])) / float(np.count_nonzero(art_expected))
    req_c_ssim = get_rank_central_ssim_threshold(card_name)
    pass_d = (
      face_ssim >= req_ssim
      and central_ssim >= req_c_ssim
      and idx_missing_worst <= 0.24
      and central_art_recall >= 0.72
    )
    score_d = (
      int(round(min(100.0, 92.0 + max(0.0, central_ssim - req_c_ssim) * 50.0)))
      if pass_d
      else int(round(max(0.0, 48.0 - max(idx_missing_worst, 1.0 - central_art_recall) * 80.0)))
    )
  elif is_joker:
    ink_ref_mask = (ref_gray_flat < 140.0) & (~rect_hand)
    if np.count_nonzero(ink_ref_mask) >= 40:
      ink_dark_enough = gen_gray_flat[ink_ref_mask] < (paper_med_gen * 0.88)
      missing_ink_ratio = 1.0 - float(np.count_nonzero(ink_dark_enough)) / float(np.count_nonzero(ink_ref_mask))
    pass_d = face_ssim >= req_ssim and missing_ink_ratio <= 0.26
    score_d = int(round(min(100.0, face_ssim * 108.0))) if pass_d else int(round(max(0.0, 48.0 - missing_ink_ratio * 80.0)))
  else:
    # Pip cards (A..10): verify corner indices AND pip ink completeness
    ink_ref_mask = (ref_gray_flat < 140.0) & (~rect_hand)
    if np.count_nonzero(ink_ref_mask) >= 40:
      ink_dark_enough = gen_gray_flat[ink_ref_mask] < (paper_med_gen * 0.88)
      missing_ink_ratio = max(idx_missing_worst, 1.0 - float(np.count_nonzero(ink_dark_enough)) / float(np.count_nonzero(ink_ref_mask)))
    pass_d = face_ssim >= req_ssim and missing_ink_ratio <= 0.22
    score_d = int(round(min(100.0, face_ssim * 108.0))) if pass_d else int(round(max(0.0, 48.0 - missing_ink_ratio * 80.0)))

  # Check E: No residue (erode 2px away from ref printed ink so court picture frames don't cause AA false-positives)
  ref_ink_zone = cv2.dilate((ref_gray_flat < 210.0).astype(np.uint8), np.ones((5, 5), np.uint8)) > 0
  clean_ref_paper = (ref_gray_flat > 235.0) & (~ref_ink_zone) & (~rect_hand)
  clean_ref_paper[:12, :] = False
  clean_ref_paper[-12:, :] = False
  clean_ref_paper[:, :12] = False
  clean_ref_paper[:, -12:] = False
  residue_px = int(np.count_nonzero(clean_ref_paper & (gen_gray_flat < (paper_med_gen - 48.0))))
  residue_ratio = float(residue_px) / float(max(1, int(np.count_nonzero(clean_ref_paper))))
  pass_e = residue_ratio <= 0.025
  score_e = 100 if pass_e else int(round(max(0.0, 58.0 - residue_ratio * 600.0)))

  # Check F: Color & light (Lab deltaE of white paper between gen margin and orig blank paper)
  gen_lab_flat = cv2.cvtColor(rect_gen, cv2.COLOR_BGR2LAB).astype(np.float32)
  orig_lab_flat = cv2.cvtColor(rect_orig, cv2.COLOR_BGR2LAB).astype(np.float32)
  if np.any(interior_white):
    m_gen = np.median(gen_lab_flat[interior_white], axis=0)
    m_orig = ctx["paper_lab"] if mode == "blank" else np.median(orig_lab_flat[margin_white], axis=0) if np.any(margin_white) else ctx["paper_lab"]
    delta_e = float(np.linalg.norm((m_gen - m_orig) * np.array([100.0 / 255.0, 1.0, 1.0])))
  else:
    delta_e = 0.0
  pass_f = delta_e <= 12.0
  score_f = int(round(max(0.0, min(100.0, 102.0 - delta_e * 0.9)))) if pass_f else int(round(max(0.0, 55.0 - delta_e * 1.4)))

  # Check G: Sharpness match
  lap_g = float(np.var(cv2.Laplacian(gen_gray_flat, cv2.CV_32F)))
  lap_o = max(1.0, float(np.var(cv2.Laplacian(orig_gray_flat, cv2.CV_32F))))
  sharp_ratio = min(2.0, lap_g / lap_o)
  pass_g = 0.25 <= sharp_ratio <= 2.2
  score_g = 98 if pass_g else 72

  # Check H: Grain match
  gen_hp = gen_gray_flat - cv2.GaussianBlur(gen_gray_flat, (5, 5), 1.0)
  orig_hp = orig_gray_flat - cv2.GaussianBlur(orig_gray_flat, (5, 5), 1.0)
  if np.any(interior_white):
    std_g = float(np.std(gen_hp[interior_white]))
    std_o = max(0.4, float(np.std(orig_hp[margin_white]))) if np.any(margin_white) else 1.2
    grain_ratio = std_g / std_o
  else:
    grain_ratio = 1.0
  pass_h = 0.25 <= grain_ratio <= 3.5
  score_h = 98 if pass_h else 76

  # Check I: Finger integrity + boundary comparison (eaten/cut pixels, halo collar, gradient continuity)
  eaten_px = 0
  finger_halo_px = 0
  seam_grad_ratio = 1.0
  seam_grad_spike_pct = 0.0
  if np.any(hand_eroded):
    hand_max_diff = int(np.max(np.abs(gen_roi[hand_eroded].astype(np.int16) - orig_roi[hand_eroded].astype(np.int16))))
    hand_changed_px = int(np.count_nonzero(np.max(np.abs(gen_roi[hand_eroded].astype(np.int16) - orig_roi[hand_eroded].astype(np.int16)), axis=1) > 0))
  else:
    hand_max_diff = 0
    hand_changed_px = 0

  if np.any(hand_mask > 64):
    hand_rim_in = (hand_mask >= 180) & (~hand_eroded)
    if np.any(hand_rim_in):
      alpha_rim = hand_mask.astype(np.float32) / 255.0
      allowed_rim_diff = np.maximum(24.0, (1.0 - alpha_rim) * 185.0 + 10.0)
      eaten_px = int(np.count_nonzero(hand_rim_in & (roi_diff.astype(np.float32) > allowed_rim_diff)))
    hand_bin = (hand_mask > 64).astype(np.uint8)
    finger_collar_out = (cv2.dilate(hand_bin, np.ones((7, 7), np.uint8)) > 0) & (~(hand_mask > 32)) & (sd_px <= -2.0) & (~asset_ink_dil3)
    if np.any(finger_collar_out):
      bright_halo = gen_gray_roi > (illum_roi_luma + 22.0)
      dark_halo_cut = (gen_gray_roi < (illum_roi_luma * 0.40)) & (orig_gray_roi >= (illum_roi_luma * 0.55)) & (roi_diff > 24)
      finger_halo_px = int(np.count_nonzero(finger_collar_out & (bright_halo | dark_halo_cut)))

    seam_band = (cv2.dilate(hand_bin, np.ones((5, 5), np.uint8)) > 0) & (~hand_eroded) & (sd_px <= -1.0) & (~asset_ink_dil3)
    if np.count_nonzero(seam_band) >= 16:
      go_x = cv2.Sobel(orig_gray_roi, cv2.CV_32F, 1, 0, ksize=3)
      go_y = cv2.Sobel(orig_gray_roi, cv2.CV_32F, 0, 1, ksize=3)
      gg_x = cv2.Sobel(gen_gray_roi, cv2.CV_32F, 1, 0, ksize=3)
      gg_y = cv2.Sobel(gen_gray_roi, cv2.CV_32F, 0, 1, ksize=3)
      grad_o = np.hypot(go_x, go_y)
      grad_g = np.hypot(gg_x, gg_y)
      p90_o = max(18.0, float(np.percentile(grad_o[seam_band], 90)))
      p90_g = float(np.percentile(grad_g[seam_band], 90))
      seam_grad_ratio = p90_g / p90_o
      spikes = grad_g[seam_band] > np.maximum(55.0, grad_o[seam_band] * 1.9 + 30.0)
      seam_grad_spike_pct = 100.0 * float(np.count_nonzero(spikes)) / float(np.count_nonzero(seam_band))

  pass_i = (
    hand_max_diff == 0
    and eaten_px <= 16
    and finger_halo_px <= 16
    and seam_grad_ratio <= 1.85
    and seam_grad_spike_pct <= 22.0
  )
  score_i = (
    100
    if pass_i
    else int(
      round(
        max(
          0.0,
          44.0
          - hand_max_diff * 0.45
          - hand_changed_px * 0.2
          - max(0, eaten_px - 10) * 0.8
          - max(0, finger_halo_px - 10) * 0.8
          - max(0.0, seam_grad_spike_pct - 15.0) * 0.9,
        )
      )
    )
  )

  # Check J: Artifacts (halo_free + smooth edge)
  pass_j = bool(halo_free_ok) and bool(edge_smooth_ok)
  score_j = 100 if pass_j else 74

  d_metric = f"SSIM={face_ssim:.4f}, cSSIM={central_ssim:.4f}" if is_court else f"SSIM={face_ssim:.4f}"
  checks = [
    ("A", "Untouched Outside", 22, True, pass_a, score_a, f"{outside_pct:.3f}%"),
    ("B", "One Edge", 12, True, pass_b, score_b, f"delta={margin_delta:.1f}, ghost={ghost_pct:.2f}%"),
    ("C", "Outline", 10, True, pass_c, score_c, f"IoU={outline_iou:.4f}, dev={contour_max_dev_px:.1f}px, notch={bg_notch_px}, edge={leftover_edge_px}"),
    ("D", "Face Complete", 10, True, pass_d, score_d, d_metric),
    ("E", "No Residue", 10, True, pass_e, score_e, f"res={residue_ratio:.4f}"),
    ("F", "Color & Light", 10, True, pass_f, score_f, f"dE={delta_e:.1f}"),
    ("G", "Sharpness", 6, False, pass_g, score_g, f"ratio={sharp_ratio:.2f}"),
    ("H", "Grain", 8, False, pass_h, score_h, f"ratio={grain_ratio:.2f}"),
    ("I", "Fingers", 8, True, pass_i, score_i, f"maxDiff={hand_max_diff}, eaten={eaten_px}, halo={finger_halo_px}, gRatio={seam_grad_ratio:.2f}"),
    ("J", "Artifacts", 4, False, pass_j, score_j, "clean" if pass_j else "halo/edge"),
  ]
  total_w = sum(c[2] for c in checks)
  raw_score = sum(c[5] * c[2] for c in checks) / float(total_w)
  failed_critical_scores = [c[5] for c in checks if c[3] and not c[4]]
  failed_count = sum(1 for c in checks if not c[4])
  final_score = int(round(raw_score))
  if failed_critical_scores and min(failed_critical_scores) < 65:
    final_score = min(final_score, 79)
  elif failed_count >= 2 and final_score >= 85:
    final_score = min(final_score, 84)
  final_score = max(0, min(100, final_score))
  verdict = "GREEN" if final_score >= 95 else ("ORANGE" if final_score >= 85 else "RED")
  return {"score": final_score, "verdict": verdict, "checks": checks}


def run_known_bad_realism_regression(
  sample_bgr: np.ndarray,
  quad: np.ndarray,
  card_bgr: np.ndarray,
  sample_ctx: dict,
) -> List[Tuple[str, int, str, bool]]:
  """Verifies all 5 known-bad synthetic defects ALWAYS score RED (< 85)."""
  clean = render_and_check_card(sample_bgr, quad, card_bgr, "AS.png", sample_ctx=sample_ctx)
  clean_photo = clean["out_photo"]
  x0, y0, x1, y1 = sample_ctx["x0"], sample_ctx["y0"], sample_ctx["x1"], sample_ctx["y1"]
  rw, rh = sample_ctx["rw"], sample_ctx["rh"]
  cm = sample_ctx["card_mask"] > 128
  hm = sample_ctx["hand_mask"] > 32
  results: List[Tuple[str, int, str, bool]] = []

  # 1. Ragged outline & dark/background border notches inside card contour (tilt-invariant)
  bad1 = clean_photo.copy()
  roi1 = bad1[y0:y1, x0:x1]
  sd_roi = sample_ctx["sd_px"]
  quad_roi = quad - np.array([x0, y0], dtype=np.float32)
  top_mid = 0.5 * (quad_roi[0] + quad_roi[1])
  left_mid = 0.5 * (quad_roi[0] + quad_roi[3])
  yy_idx, xx_idx = np.ogrid[:rh, :rw]
  top_notch = (sd_roi <= -1.0) & (sd_roi >= -18.0) & (~hm) & ((np.abs(xx_idx - top_mid[0]) <= 36.0) & (np.abs(yy_idx - top_mid[1]) <= 28.0))
  left_notch = (sd_roi <= -1.0) & (sd_roi >= -16.0) & (~hm) & ((np.abs(xx_idx - left_mid[0]) <= 26.0) & (np.abs(yy_idx - left_mid[1]) <= 32.0))
  notch_inj = top_notch | left_notch
  if np.any(notch_inj):
    roi1[notch_inj] = (44, 40, 36)
  rep1 = compute_realism_report_py(sample_bgr, bad1, quad, card_bgr, card_name="AS.png", sample_ctx=sample_ctx)
  results.append(("1_ragged_outline", rep1["score"], rep1["verdict"], rep1["score"] < 85))

  # 2. Shifted / oversized two-cards ghost halo
  bad2 = clean_photo.copy()
  bad2_roi = bad2[y0:y1, x0:x1]
  outer_ring = (cv2.dilate(cm.astype(np.uint8), np.ones((25, 25), np.uint8)) > 0) & (~cm) & (~hm)
  bad2_roi[outer_ring] = (238, 240, 244)
  rep2 = compute_realism_report_py(sample_bgr, bad2, quad, card_bgr, card_name="AS.png", sample_ctx=sample_ctx)
  results.append(("2_two_cards_ghost", rep2["score"], rep2["verdict"], rep2["score"] < 85))

  # 3. Cut pips / missing top-left & center card face
  bad3 = clean_photo.copy()
  paper_bgr = np.clip(sample_ctx["paper_bgr"], 120, 255).astype(np.uint8)
  h_p_to_c = sample_ctx["h_p_to_e"]
  ew, eh = 250, 350
  rect_gen = cv2.warpPerspective(clean_photo, h_p_to_c, (ew, eh), flags=cv2.INTER_LINEAR)
  rect_gen[14:eh - 14, 14:ew - 14] = paper_bgr
  h_e_to_p = np.linalg.inv(h_p_to_c)
  bad3_warp = cv2.warpPerspective(rect_gen, h_e_to_p, (sample_bgr.shape[1], sample_bgr.shape[0]), flags=cv2.INTER_LINEAR)
  full_cm = np.zeros(sample_bgr.shape[:2], dtype=bool)
  full_hm = np.zeros(sample_bgr.shape[:2], dtype=bool)
  full_cm[y0:y1, x0:x1] = cm
  full_hm[y0:y1, x0:x1] = hm
  bad3[full_cm & (~full_hm)] = bad3_warp[full_cm & (~full_hm)]
  rep3 = compute_realism_report_py(sample_bgr, bad3, quad, card_bgr, card_name="AS.png", sample_ctx=sample_ctx)
  results.append(("3_cut_pips_missing_face", rep3["score"], rep3["verdict"], rep3["score"] < 85))

  # 4. Finger overlap pixels damaged inside eroded hand core & boundary
  bad4 = clean_photo.copy()
  hand_e = sample_ctx["hand_eroded"]
  if np.any(hand_e):
    bad4[y0:y1, x0:x1][hand_e] = (240, 240, 240)
  else:
    bad4[y0 : min(bad4.shape[0], y0 + 25), x0 : min(bad4.shape[1], x0 + 25)] = 255
  rep4 = compute_realism_report_py(sample_bgr, bad4, quad, card_bgr, card_name="AS.png", sample_ctx=sample_ctx)
  results.append(("4_finger_damaged", rep4["score"], rep4["verdict"], rep4["score"] < 85))

  # 5. Bluer/whiter color mismatch & outside bleed
  bad5 = clean_photo.copy()
  bad5_roi = bad5[y0:y1, x0:x1].astype(np.float32)
  m_paint = cm & (~hm)
  bad5_roi[m_paint, 0] = 252.0  # bright blue
  bad5_roi[m_paint, 1] = 242.0
  bad5_roi[m_paint, 2] = 228.0
  outside_bleed = (~cm) & (~hm)
  bad5_roi[outside_bleed] = np.clip(bad5_roi[outside_bleed] + 38.0, 0, 255)
  bad5[y0:y1, x0:x1] = bad5_roi.astype(np.uint8)
  rep5 = compute_realism_report_py(sample_bgr, bad5, quad, card_bgr, card_name="AS.png", sample_ctx=sample_ctx)
  results.append(("5_blue_white_mismatch", rep5["score"], rep5["verdict"], rep5["score"] < 85))

  return results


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
  samples: List[Tuple[str, np.ndarray, np.ndarray, Optional[dict]]],
  out_dir: Path,
  allow_fix: bool,
  log_first_sample_diag: bool = False,
) -> Tuple[CardValidationRow, Optional[np.ndarray]]:
  card_path = cards_dir / card_name
  card_bgr, a_info = check_and_optionally_fix_asset(card_path, allow_fix=allow_fix)

  min_ssim = 1.0
  min_realism = 100
  all_edge = True
  all_halo = True
  all_hand = True
  all_perim = True
  max_ms = 0.0
  primary_thumb = None

  for s_idx, (s_name, s_bgr, s_quad, s_ctx) in enumerate(samples):
    debug_dir = (out_dir / "debug" / Path(s_name).stem) if card_name in ("AS.png", "6H.png", "10S.png", "QC.png") and s_idx < 3 else None
    r_info = render_and_check_card(
      s_bgr,
      s_quad,
      card_bgr,
      card_name,
      save_debug_dir=debug_dir,
      log_diagnostics=log_first_sample_diag,
      sample_name=s_name,
      sample_ctx=s_ctx,
    )
    if s_idx == 0:
      primary_thumb = r_info["rect_thumb"]
    min_ssim = min(min_ssim, r_info["render_ssim"])
    min_realism = min(min_realism, int(r_info["realism_score"]))
    all_edge = all_edge and r_info["edge_smooth_ok"]
    all_halo = all_halo and r_info["halo_free_ok"]
    all_hand = all_hand and r_info["hand_zero_diff_ok"]
    all_perim = all_perim and r_info["perimeter_clean_ok"]
    max_ms = max(max_ms, r_info["render_ms"])

  is_joker = card_name == JOKER_CARD
  req_ssim = get_rank_ssim_threshold(card_name)
  realism_verdict = "GREEN" if min_realism >= 95 else ("ORANGE" if min_realism >= 85 else "RED")
  render_ok = (min_ssim >= req_ssim) and all_edge and all_halo and all_hand and all_perim and (min_realism >= 95)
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
  if min_ssim < req_ssim:
    reasons.append(f"render SSIM {min_ssim:.3f} < {req_ssim:.2f}")
  if not all_edge:
    reasons.append("jagged edge")
  if not all_halo:
    reasons.append("pip halo")
  if not all_hand:
    reasons.append("hand mask diff != 0")
  if not all_perim:
    reasons.append("perimeter sliver (>6px border)")
  if min_realism < 95:
    reasons.append(f"realism {min_realism} ({realism_verdict}) < 95")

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
    realism_score=min_realism,
    realism_verdict=realism_verdict,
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
    ctx = _prepare_sample_context(sbgr, quad)
    print(
      f"[DIAG] sample={sp.name} size={sw}x{sh} method={method} "
      f"quad_wh={qw:.1f}x{qh:.1f} ratio={qw / max(1.0, qh):.4f} "
      f"hand_cov={ctx['hand_cov_pct']:.1f}% corners={np.round(quad, 1).tolist()}"
    )
    samples.append((sp.name, sbgr, quad, ctx))

  hand_cov_violations = [(s[0], s[3]["hand_cov_pct"]) for s in samples if s[3]["hand_cov_pct"] > HAND_COV_SANITY_MAX_PCT]
  if hand_cov_violations:
    print(
      f"ERROR: hand_cov sanity limit ({HAND_COV_SANITY_MAX_PCT:.1f}%) exceeded: {hand_cov_violations}",
      file=sys.stderr,
    )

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

  as_bgr = cv2.imread(str(cards_dir / "AS.png"), cv2.IMREAD_COLOR)
  # Pick a sample with a genuine overlapping finger/thumb on the card so 4_finger_damaged tests real finger overlap
  thumb_sample = max(
    samples,
    key=lambda s: int(np.count_nonzero(s[3]["hand_eroded"] & (s[3]["card_mask"] > 128))),
  )
  known_bad_results = (
    run_known_bad_realism_regression(thumb_sample[1], thumb_sample[2], as_bgr, thumb_sample[3])
    if as_bgr is not None and samples
    else []
  )
  known_bad_all_red = bool(known_bad_results) and all(item[3] for item in known_bad_results)

  passed_count = sum(1 for r in rows if r.passed)
  report_obj = {
    "total": len(rows),
    "passed": passed_count,
    "failed": len(rows) - passed_count,
    "samples": [s[0] for s in samples],
    "known_bad_defects": [
      {"name": n, "score": sc, "verdict": vd, "is_red": ok} for (n, sc, vd, ok) in known_bad_results
    ],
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
  for idx_p, (s_name, s_bgr, s_quad, s_ctx) in enumerate(samples[:4]):
    c_name = showcase_cards[idx_p % len(showcase_cards)]
    c_path = cards_dir / c_name
    c_bgr = cv2.imread(str(c_path), cv2.IMREAD_COLOR)
    if c_bgr is not None:
      ba_res = render_and_check_card(s_bgr, s_quad, c_bgr, c_name, save_debug_dir=None, sample_ctx=s_ctx)
      ok_ba = (
        ba_res["render_ssim"] >= get_rank_ssim_threshold(c_name)
        and ba_res["edge_smooth_ok"]
        and ba_res["halo_free_ok"]
        and ba_res["hand_zero_diff_ok"]
        and ba_res["perimeter_clean_ok"]
        and ba_res["realism_score"] >= 95
      )
      before_after_pairs.append(
        (f"{Path(s_name).stem}->{c_name.replace('.png', '')}", ba_res["roi_before"], ba_res["roi_after"], ok_ba, ba_res["render_ssim"])
      )
  build_before_after_contact_sheet(before_after_pairs, out_dir / "before_after_contact_sheet.png")

  print(f"\n{'Card':<8} | {'Status':<6} | {'Realism':<11} | {'IdxRot':>6} | {'SSIM':>6} | {'Sym':>6} | {'Reason'}")
  print("-" * 82)
  md_lines = [
    f"### 52-Card Validation Report: **{passed_count}/{len(rows)} PASSED**\n",
    "| Card | Status | Realism | IdxRot | Render SSIM | Sym | Reason |",
    "| :--- | :---: | :---: | :---: | :---: | :---: | :--- |",
  ]
  for r in rows:
    st = "PASS" if r.passed else "FAIL"
    real_lbl = f"{r.realism_score} {r.realism_verdict}"
    print(f"{r.card:<8} | {st:<6} | {real_lbl:<11} | {r.index_rot_ssim:6.4f} | {r.render_ssim:6.4f} | {r.sym_score:6.4f} | {r.failure_reason}")
    md_lines.append(
      f"| `{r.card}` | **{st}** | {real_lbl} | {r.index_rot_ssim:.4f} | {r.render_ssim:.4f} | {r.sym_score:.4f} | {r.failure_reason} |"
    )

  print("\nKnown-Bad Defect Realism Guard (must all be RED < 85):")
  md_lines.append("\n#### Known-Bad Defect Realism Guard (all must score RED < 85)")
  for (d_name, d_score, d_verdict, d_ok) in known_bad_results:
    flag = "PASS (RED)" if d_ok else "FAIL (NOT RED)"
    print(f"  - {d_name}: score={d_score} ({d_verdict}) -> {flag}")
    md_lines.append(f"- `{d_name}`: `{d_score}` ({d_verdict}) -> **{flag}**")

  if joker_row is not None:
    jst = "PASS" if joker_row.passed else "FAIL"
    print(
      f"\nAncillary JOKER.png (excluded from 52-card suite): {jst} "
      f"(Realism={joker_row.realism_score} {joker_row.realism_verdict}, SSIM={joker_row.render_ssim:.4f}, {joker_row.failure_reason})"
    )
    md_lines.append("")
    md_lines.append(
      f"> Ancillary `JOKER.png` (validated separately outside the 52-card suite): **{jst}** — "
      f"Realism `{joker_row.realism_score} {joker_row.realism_verdict}`, Render SSIM `{joker_row.render_ssim:.4f}` (`{joker_row.failure_reason}`)"
    )

  if args.summary_file:
    Path(args.summary_file).write_text("\n".join(md_lines) + "\n", encoding="utf-8")

  print(f"\nSummary: {passed_count}/{len(rows)} passed; knownBadAllRed={known_bad_all_red}; handCovOk={not hand_cov_violations}. Outputs in {out_dir}")
  return 0 if (passed_count == len(rows) and known_bad_all_red and not hand_cov_violations) else 2


if __name__ == "__main__":
  sys.exit(main())
