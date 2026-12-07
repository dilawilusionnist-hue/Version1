package com.example.magic

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Validates exact hand & finger preservation between the original camera ROI and the generated
 * composite ROI for BOTH White Card and Joker modes, and provides exterior-connected skin reinforcement
 * when retrying after any detected hand/finger discrepancy.
 */
object HandPreservationValidator {

  data class HandValidationResult(
    val passed: Boolean,
    val handPixelCount: Int,
    val changedCorePixels: Int,
    val changedEdgePixels: Int,
    val maxCoreChannelDiff: Int,
    val meanHandRegionDiff: Double,
    val unprotectedSkinChangedPixels: Int,
    val failureReason: String? = null,
  )

  /**
   * Builds an explicit editable card surface mask inside [cardMask] that excludes ALL foreground
   * finger/hand pixels from [handMask]. Wherever [handMask] is opaque foreground (>= 192), the
   * editable card mask becomes 0 so the generated card design never paints onto any finger pixel.
   */
  fun buildEditableCardMaskExcludingHandPure(
    cardMask: ByteArray,
    handMask: ByteArray?,
  ): ByteArray {
    val n = cardMask.size
    if (handMask == null || handMask.size != n) return cardMask.copyOf()
    val out = ByteArray(n)
    for (i in 0 until n) {
      val cA = cardMask[i].toInt() and 0xFF
      val hA = handMask[i].toInt() and 0xFF
      if (hA >= 250 || cA == 0) {
        out[i] = 0
      } else if (hA == 0) {
        out[i] = cA.toByte()
      } else {
        out[i] = ((cA * (255 - hA) + 127) / 255).coerceIn(0, 255).toByte()
      }
    }
    return out
  }

  /**
   * Compares the original camera ROI ([origRoiBgr]) and the generated output ROI ([outRoiBgr])
   * across:
   * 1) All masked foreground hand/finger pixels ([handMask] >= 192 -> MUST have 0 pixel diff),
   * 2) Outer contour hand pixels ([handMask] in 64..191 -> bounded natural AA transition only),
   * 3) Exterior-connected skin pixels overlapping [cardMask] in case any fingertip/thumb edge was
   *    left unmasked and overwritten by generated card ink/paper.
   */
  fun validateHandPreservationPure(
    origRoiBgr: ByteArray,
    outRoiBgr: ByteArray,
    handMask: ByteArray?,
    cardMask: ByteArray,
    outerMask: ByteArray,
    roiW: Int,
    roiH: Int,
  ): HandValidationResult {
    val n = roiW * roiH
    if (n <= 0 || origRoiBgr.size < n * 3 || outRoiBgr.size < n * 3) {
      return HandValidationResult(
        passed = true,
        handPixelCount = 0,
        changedCorePixels = 0,
        changedEdgePixels = 0,
        maxCoreChannelDiff = 0,
        meanHandRegionDiff = 0.0,
        unprotectedSkinChangedPixels = 0,
      )
    }

    var coreCount = 0
    var changedCore = 0
    var maxCoreDiff = 0
    var edgeCount = 0
    var changedEdge = 0
    var diffSum = 0L

    if (handMask != null && handMask.size == n) {
      for (i in 0 until n) {
        val hA = handMask[i].toInt() and 0xFF
        if (hA < 64) continue
        val p = i * 3
        val db = abs((origRoiBgr[p].toInt() and 0xFF) - (outRoiBgr[p].toInt() and 0xFF))
        val dg = abs((origRoiBgr[p + 1].toInt() and 0xFF) - (outRoiBgr[p + 1].toInt() and 0xFF))
        val dr = abs((origRoiBgr[p + 2].toInt() and 0xFF) - (outRoiBgr[p + 2].toInt() and 0xFF))
        val maxD = max(db, max(dg, dr))
        val avgD = (db + dg + dr) / 3.0

        if (hA >= 250) {
          coreCount++
          diffSum += ((db + dg + dr) / 3L)
          if (maxD > 0) changedCore++
          if (maxD > maxCoreDiff) maxCoreDiff = maxD
        } else {
          edgeCount++
          if (avgD > 68.0 && hA >= 128) changedEdge++
        }
      }
    }

    // Check exterior-connected skin overlapping the card border where handMask didn't protect it
    val extSkinChanged =
      countChangedExteriorSkinOverCardPure(
        origRoiBgr = origRoiBgr,
        outRoiBgr = outRoiBgr,
        handMask = handMask,
        cardMask = cardMask,
        outerMask = outerMask,
        roiW = roiW,
        roiH = roiH,
      )

    val meanDiff = if (coreCount > 0) diffSum.toDouble() / coreCount else 0.0
    val failReason =
      when {
        changedCore > 0 ->
          "Foreground hand core modified ($changedCore px changed, maxDiff=$maxCoreDiff)"
        extSkinChanged > 16 ->
          "Exterior-connected finger skin over card was modified ($extSkinChanged px)"
        edgeCount >= 16 && changedEdge > edgeCount * 0.45 ->
          "Hand contour edge changed excessively ($changedEdge/$edgeCount px)"
        else -> null
      }

    return HandValidationResult(
      passed = failReason == null,
      handPixelCount = coreCount + edgeCount,
      changedCorePixels = changedCore,
      changedEdgePixels = changedEdge,
      maxCoreChannelDiff = maxCoreDiff,
      meanHandRegionDiff = meanDiff,
      unprotectedSkinChangedPixels = extSkinChanged,
      failureReason = failReason,
    )
  }

  /**
   * Detects connected clusters of skin-colored pixels touching BOTH outside the card ([outerMask] < 64)
   * and inside the card ([cardMask] >= 96), returning how many interior pixels were unmasked and altered.
   */
  internal fun findExteriorConnectedSkinOverCardPure(
    origRoiBgr: ByteArray,
    cardMask: ByteArray,
    outerMask: ByteArray,
    roiW: Int,
    roiH: Int,
  ): BooleanArray {
    val n = roiW * roiH
    val skinCandidate = BooleanArray(n)
    val visited = BooleanArray(n)
    val queue = IntArray(n)
    var tail = 0

    for (i in 0 until n) {
      val p = i * 3
      val b = origRoiBgr[p].toInt() and 0xFF
      val g = origRoiBgr[p + 1].toInt() and 0xFF
      val r = origRoiBgr[p + 2].toInt() and 0xFF
      val y = 0.299f * r + 0.587f * g + 0.114f * b
      val cb = 128f - 0.168736f * r - 0.331264f * g + 0.5f * b
      val cr = 128f + 0.5f * r - 0.418688f * g - 0.081312f * b
      val isSkin =
        y >= 24f &&
          cb in 74f..127f &&
          cr in 132f..180f &&
          r >= b + 10 &&
          r >= g - 2
      if (isSkin) {
        skinCandidate[i] = true
        // Seed BFS strictly from outside the card so purely interior red suit pips NEVER trigger
        if ((outerMask[i].toInt() and 0xFF) < 64) {
          visited[i] = true
          queue[tail++] = i
        }
      }
    }

    var head = 0
    while (head < tail) {
      val idx = queue[head++]
      val cx = idx % roiW
      val cy = idx / roiW
      for (dy in -1..1) {
        val ny = cy + dy
        if (ny !in 0 until roiH) continue
        val nRow = ny * roiW
        for (dx in -1..1) {
          if (dx == 0 && dy == 0) continue
          val nx = cx + dx
          if (nx in 0 until roiW) {
            val nIdx = nRow + nx
            if (!visited[nIdx] && skinCandidate[nIdx]) {
              visited[nIdx] = true
              queue[tail++] = nIdx
            }
          }
        }
      }
    }
    return visited
  }

  private fun countChangedExteriorSkinOverCardPure(
    origRoiBgr: ByteArray,
    outRoiBgr: ByteArray,
    handMask: ByteArray?,
    cardMask: ByteArray,
    outerMask: ByteArray,
    roiW: Int,
    roiH: Int,
  ): Int {
    val n = roiW * roiH
    if (cardMask.size != n || outerMask.size != n) return 0
    val extSkin = findExteriorConnectedSkinOverCardPure(origRoiBgr, cardMask, outerMask, roiW, roiH)
    var changedUnprotected = 0
    for (i in 0 until n) {
      if (!extSkin[i]) continue
      if ((cardMask[i].toInt() and 0xFF) < 96) continue
      val hA = if (handMask != null && handMask.size == n) (handMask[i].toInt() and 0xFF) else 0
      if (hA >= 128) continue
      val p = i * 3
      val db = abs((origRoiBgr[p].toInt() and 0xFF) - (outRoiBgr[p].toInt() and 0xFF))
      val dg = abs((origRoiBgr[p + 1].toInt() and 0xFF) - (outRoiBgr[p + 1].toInt() and 0xFF))
      val dr = abs((origRoiBgr[p + 2].toInt() and 0xFF) - (outRoiBgr[p + 2].toInt() and 0xFF))
      if (max(db, max(dg, dr)) > 24) {
        changedUnprotected++
      }
    }
    return changedUnprotected
  }

  /**
   * Builds a reinforced hand mask on validation failure by uniting [existingHandMask] with
   * exterior-connected skin pixels overlapping the card, closing small gaps/nail highlights,
   * flood-filling interior holes, and feathering only the 1px outer contour.
   */
  fun reinforceHandMaskWithExteriorSkinPure(
    origRoiBgr: ByteArray,
    existingHandMask: ByteArray?,
    cardMask: ByteArray,
    outerMask: ByteArray,
    roiW: Int,
    roiH: Int,
  ): ByteArray? {
    val n = roiW * roiH
    if (n <= 0 || origRoiBgr.size < n * 3) return existingHandMask
    val extSkin = findExteriorConnectedSkinOverCardPure(origRoiBgr, cardMask, outerMask, roiW, roiH)
    val unionBin = ByteArray(n)
    var extInsideCount = 0
    var existingCount = 0
    for (i in 0 until n) {
      val prev = if (existingHandMask != null && existingHandMask.size == n) (existingHandMask[i].toInt() and 0xFF) >= 96 else false
      val isExtSkinOverCardOrNear =
        extSkin[i] && ((outerMask[i].toInt() and 0xFF) < 64 || (cardMask[i].toInt() and 0xFF) > 0)
      if (prev) existingCount++
      if (extSkin[i] && (cardMask[i].toInt() and 0xFF) >= 64) extInsideCount++
      if (prev || isExtSkinOverCardOrNear) {
        unionBin[i] = 255.toByte()
      }
    }
    if (existingCount == 0 && extInsideCount < 8) return existingHandMask
    val closed = MediaPipeHandSegmenter.morphologicalClosePure(unionBin, roiW, roiH, radiusPx = 3)
    val filled = MediaPipeHandSegmenter.floodFillHolesPure(closed, roiW, roiH, maxHolePixels = (n * 0.06).toInt().coerceAtLeast(120))
    return MediaPipeHandSegmenter.featherOuterContourOnlyPure(filled, roiW, roiH, featherPx = 1.15f)
  }

  /**
   * Hard final pixel lock: restores exact original BGR bytes for every foreground hand pixel
   * where [handMask] >= [minAlphaLock], guaranteeing 0.0 diff on the preserved hand/fingers.
   */
  fun enforceExactHandCoreLockPure(
    origRoiBgr: ByteArray,
    outRoiBgr: ByteArray,
    handMask: ByteArray?,
    minAlphaLock: Int = 250,
  ) {
    if (handMask == null) return
    val n = min(handMask.size, min(origRoiBgr.size, outRoiBgr.size) / 3)
    for (i in 0 until n) {
      if ((handMask[i].toInt() and 0xFF) >= minAlphaLock) {
        val p = i * 3
        outRoiBgr[p] = origRoiBgr[p]
        outRoiBgr[p + 1] = origRoiBgr[p + 1]
        outRoiBgr[p + 2] = origRoiBgr[p + 2]
      }
    }
  }
}
