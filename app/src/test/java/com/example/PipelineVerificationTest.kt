package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.InstagramShareTarget
import com.example.data.MagicRepository
import com.example.magic.BlankCardProcessor
import com.example.magic.CardAssetLoader
import com.example.magic.CardAssetValidator
import com.example.magic.LiveCardAnalyzer
import com.example.magic.MagicPipelineConstants
import com.example.magic.MediaPipeHandSegmenter
import com.example.magic.OpenCvInitializer
import com.example.magic.PipelineVerifier
import com.example.model.DetectedCardQuad
import com.example.model.PerformanceCardType
import com.example.model.PipelineTimings
import com.example.model.PlayingCard
import com.example.model.PointF2D
import com.example.model.ProcessingProgressStage
import com.example.model.Rank
import com.example.model.Suit
import com.example.viewmodel.AppDestination
import com.example.viewmodel.MagicViewModel
import com.example.viewmodel.PerformanceStage
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PipelineVerificationTest {

  @Test
  fun `pipeline constants match blank card rework specs and remove Ace of Diamonds strings`() {
    assertEquals(0.70f, MagicPipelineConstants.GUIDE_WIDTH_FRACTION, 1e-4f)
    assertEquals(5f / 7f, DetectedCardQuad.CARD_ASPECT_RATIO, 1e-5f)
    assertEquals(480, MagicPipelineConstants.PREVIEW_ANALYSIS_MAX_DIM)
    assertEquals(1600, MagicPipelineConstants.WORKING_PHOTO_MAX_DIM)
    assertEquals(64, MagicPipelineConstants.ILLUMINATION_MAP_W)
    assertEquals(90, MagicPipelineConstants.ILLUMINATION_MAP_H)
    assertEquals(256, MagicPipelineConstants.HAND_SEGMENTER_MAX_DIM)
    assertEquals(0.035f, MagicPipelineConstants.CARD_CORNER_RADIUS_FRACTION, 1e-4f)
    assertEquals(4, MagicPipelineConstants.MASK_SUPERSAMPLE)
    assertEquals(1.0f, MagicPipelineConstants.FINAL_MASK_INSET_PX, 1e-4f)
    assertEquals(15f, MagicPipelineConstants.HAND_LANDMARK_RADIUS_PX, 1e-4f)
    assertEquals(15f, MagicPipelineConstants.HAND_QUAD_PROXIMITY_PX, 1e-4f)
    assertEquals(500L, MagicPipelineConstants.AUTO_CAPTURE_HOLD_MS)
    assertEquals(5, MagicPipelineConstants.PREVIEW_QUAD_SMOOTH_FRAMES)
    assertEquals(0.40f, MagicPipelineConstants.GRAIN_INK_SCALE, 1e-4f)
    assertEquals(3000L, MagicPipelineConstants.MAX_PIPELINE_MS)
    assertEquals(
      listOf("detected_quad.png", "flat_card.png", "illumination_map.png", "occluder_mask.png", "final_result.png"),
      MagicPipelineConstants.DEBUG_IMAGE_NAMES,
    )

    val context = ApplicationProvider.getApplicationContext<Context>()
    assertEquals(
      "Blank white card not detected, retake",
      context.getString(R.string.detection_failed_body),
    )
    assertEquals(
      "Edges not clear, use a darker background",
      context.getString(R.string.detection_failed_low_edge_confidence),
    )
    assertEquals("Printing", context.getString(R.string.stage_replacing_title))
    assertEquals("Saved to gallery", context.getString(R.string.saved_to_gallery))
  }

  @Test
  fun `live analyzer exposes all eight red hints including darker background and ready state`() {
    val hints = LiveCardAnalyzer.LiveHint.entries.map { it.text }.toSet()
    assertTrue(hints.contains("Use a darker background"))
    assertTrue(hints.contains("Move closer"))
    assertTrue(hints.contains("Move back"))
    assertTrue(hints.contains("Hold it straight"))
    assertTrue(hints.contains("Center the card"))
    assertTrue(hints.contains("Card not detected"))
    assertTrue(hints.contains("Too blurry"))
    assertTrue(hints.contains("Not enough light"))
    assertTrue(hints.contains("Ready"))
    assertEquals(1, LiveCardAnalyzer.LiveHint.entries.count { it.isReady })
  }

  @Test
  fun `blank card uniformity evaluator accepts clean blank white card and rejects printed faces or dark cards`() {
    val fw = 120
    val fh = 168
    val total = fw * fh

    // 1. Clean blank white card with subtle lighting gradient
    val blankBgr = ByteArray(total * 3)
    for (y in 0 until fh) {
      for (x in 0 until fw) {
        val v = (218 - (y * 16 / fh)).coerceIn(0, 255).toByte()
        val p = (y * fw + x) * 3
        blankBgr[p] = v
        blankBgr[p + 1] = v
        blankBgr[p + 2] = v
      }
    }
    val blankRes = LiveCardAnalyzer.evaluateBlankWhiteFaceBgr(blankBgr, fw, fh)
    assertTrue("Expected blank white card to pass", blankRes.isBlankWhiteCard)
    assertTrue("Expected near-zero ink ratio, got ${blankRes.inkRatio}", blankRes.inkRatio <= 0.01)

    // 2. Card with printed black pips/indices in interior + corners -> rejected
    val printedBgr = blankBgr.copyOf()
    for (y in 20 until 130) {
      for (x in 24 until 96) {
        if (((x / 12) + (y / 14)) % 2 == 0) {
          val p = (y * fw + x) * 3
          printedBgr[p] = 20
          printedBgr[p + 1] = 20
          printedBgr[p + 2] = 20
        }
      }
    }
    val printedRes = LiveCardAnalyzer.evaluateBlankWhiteFaceBgr(printedBgr, fw, fh)
    assertFalse("Expected printed card face to be rejected", printedRes.isBlankWhiteCard)

    // 3. Dark gray surface -> rejected
    val darkBgr = ByteArray(total * 3) { 65.toByte() }
    val darkRes = LiveCardAnalyzer.evaluateBlankWhiteFaceBgr(darkBgr, fw, fh)
    assertFalse("Expected dark surface to be rejected", darkRes.isBlankWhiteCard)
  }

  @Test
  fun `buildConfig version stamp and progress stages are configured`() {
    assertTrue(BuildConfig.VERSION_NAME.startsWith("1.0."))
    assertTrue(BuildConfig.VERSION_CODE >= 1)
    assertTrue(BuildConfig.BUILD_TIME.isNotBlank())

    assertEquals(
      listOf("Detecting", "Printing", "Finishing"),
      ProcessingProgressStage.entries.map { it.label },
    )
    val formatted = PipelineTimings(24, 48, 95, 62, 229).formatCompact()
    assertTrue(formatted.contains("decode 24ms"))
    assertTrue(formatted.contains("detect 48ms"))
    assertTrue(formatted.contains("warp 95ms"))
    assertTrue(formatted.contains("comp 62ms"))
    assertTrue(formatted.contains("total 229ms"))
  }

  @Test
  fun `analytical 4x supersampled geometric mask has 3_5 percent rounded corners, 1px inset, and perfectly straight sides`() {
    val w = 200
    val h = 280
    val ss = MagicPipelineConstants.MASK_SUPERSAMPLE
    val ssW = w * ss
    val ssH = h * ss
    val ssBuf = ByteArray(ssW * ssH)
    val cornerR = w * MagicPipelineConstants.CARD_CORNER_RADIUS_FRACTION * ss
    val inset = MagicPipelineConstants.FINAL_MASK_INSET_PX * ss

    BlankCardProcessor.fillAnalyticalRoundedRectMask(
      out = ssBuf,
      w = ssW,
      h = ssH,
      cornerRadius = cornerR,
      insetPx = inset,
    )

    val mask = ByteArray(w * h)
    for (y in 0 until h) {
      for (x in 0 until w) {
        var sum = 0
        for (sy in 0 until ss) {
          val sRow = (y * ss + sy) * ssW
          for (sx in 0 until ss) {
            sum += ssBuf[sRow + x * ss + sx].toInt() and 0xFF
          }
        }
        mask[y * w + x] = (sum / (ss * ss)).toByte()
      }
    }

    assertEquals(0, mask[0].toInt() and 0xFF)
    assertEquals(0, mask[h / 2 * w + 0].toInt() and 0xFF)
    assertEquals(0, mask[h / 2 * w + (w - 1)].toInt() and 0xFF)
    assertEquals(255, mask[(h / 2) * w + (w / 2)].toInt() and 0xFF)

    val marginY = (w * 0.06f).roundToInt()
    val expectedLeftEdge = (1 until w / 2).first { x -> (mask[marginY * w + x].toInt() and 0xFF) > 0 }
    val expectedRightEdge = (w - 1 downTo w / 2).first { x -> (mask[marginY * w + x].toInt() and 0xFF) > 0 }
    for (y in marginY..(h - marginY)) {
      val leftX = (0 until w / 2).first { x -> (mask[y * w + x].toInt() and 0xFF) > 0 }
      val rightX = (w - 1 downTo w / 2).first { x -> (mask[y * w + x].toInt() and 0xFF) > 0 }
      assertEquals("Left edge notch at y=$y", expectedLeftEdge, leftX)
      assertEquals("Right edge notch at y=$y", expectedRightEdge, rightX)
    }
  }

  @Test
  fun `ransac 4-edge line fitter rejects outliers, averages 5 green preview quads, and validates 90 degree convex geometry`() {
    val frames =
      listOf(-0.004f, -0.002f, 0f, 0.002f, 0.004f).map { dx ->
        DetectedCardQuad(
          PointF2D(0.15f + dx, 0.15f),
          PointF2D(0.85f + dx, 0.15f),
          PointF2D(0.85f + dx, 0.85f),
          PointF2D(0.15f + dx, 0.85f),
        )
      }
    val avg = LiveCardAnalyzer.averageQuads(frames)
    assertNotNull(avg)
    assertEquals(0.15f, avg!!.topLeft.x, 1e-5f)

    val topSamples =
      (0 until 24).map { i ->
        val x = 120f + i * 15f
        val y = if (i == 5 || i == 17) 85f else 100f
        BlankCardProcessor.EdgeSamplePoint(x, y, 1.5f)
      }
    val rightSamples =
      (0 until 24).map { i ->
        val y = 130f + i * 20f
        val x = if (i == 9) 525f else 500f
        BlankCardProcessor.EdgeSamplePoint(x, y, 1.5f)
      }
    val lTop = BlankCardProcessor.fitLineRansac2D(topSamples, seed = 42L)
    val lRight = BlankCardProcessor.fitLineRansac2D(rightSamples, seed = 43L)
    assertNotNull(lTop)
    assertNotNull(lRight)
    val tr = BlankCardProcessor.intersectLines2D(lTop!!, lRight!!)
    assertNotNull(tr)
    assertEquals(500f, tr!!.x, 0.5f)
    assertEquals(100f, tr.y, 0.5f)

    val guide = DetectedCardQuad(
      PointF2D(100f, 100f),
      PointF2D(600f, 100f),
      PointF2D(600f, 800f),
      PointF2D(100f, 800f),
    )
    assertTrue(BlankCardProcessor.validateQuadGeometryAgainstGuide(guide, guide))
    val skewed = DetectedCardQuad(
      PointF2D(100f, 100f),
      PointF2D(600f, 100f),
      PointF2D(460f, 800f),
      PointF2D(100f, 800f),
    )
    assertFalse(BlankCardProcessor.validateQuadGeometryAgainstGuide(skewed, guide))
  }

  @Test
  fun `combined Lab border-connected occluder and 15px quad-restricted hand mask keep fingers in front and grow 1px`() {
    val w = 120
    val h = 168

    // MediaPipe segment proximity at 15px + quad proximity restriction
    val segProx =
      MediaPipeHandSegmenter.buildSegmentProximityMask(
        w = w,
        h = h,
        segments = listOf(PointF2D(60f, 166f) to PointF2D(60f, 142f)),
        tips = listOf(PointF2D(60f, 142f)),
        radiusPx = MagicPipelineConstants.HAND_LANDMARK_RADIUS_PX,
      )
    val quadProx =
      MediaPipeHandSegmenter.buildQuadProximityMask(
        w = w,
        h = h,
        qTL = PointF2D(20f, 20f),
        qTR = PointF2D(100f, 20f),
        qBR = PointF2D(100f, 148f),
        qBL = PointF2D(20f, 148f),
        maxDistToQuadPx = MagicPipelineConstants.HAND_QUAD_PROXIMITY_PX,
      )
    assertTrue("Point on card edge must be allowed in quad proximity", quadProx[20 * w + 60])
    assertFalse("Distant background at y=0,x=0 must be outside quad proximity", quadProx[0])
    assertTrue("Thumb segment proximity must include thumb tip", segProx[144 * w + 60])
    assertFalse("Far left edge must not be inside thumb 15px proximity", segProx[80 * w + 15])

    // Lab border-connected occluder: skin-tone patch entering from bottom edge, plus isolated spot in center
    val flatLab = ByteArray(w * h * 3)
    val illumLab = ByteArray(w * h * 3)
    for (y in 0 until h) {
      for (x in 0 until w) {
        val p = (y * w + x) * 3
        illumLab[p] = 210.toByte(); illumLab[p + 1] = 128.toByte(); illumLab[p + 2] = 128.toByte()
        flatLab[p] = 210.toByte(); flatLab[p + 1] = 128.toByte(); flatLab[p + 2] = 128.toByte()
        // Border-connected thumb from bottom (y >= 145, x in 50..70)
        if (y >= 145 && x in 50..70) {
          flatLab[p] = 145.toByte(); flatLab[p + 1] = 148.toByte(); flatLab[p + 2] = 152.toByte()
        }
        // Isolated dust speck in middle (not connected to card outer border)
        if (y in 60..63 && x in 58..61) {
          flatLab[p] = 130.toByte(); flatLab[p + 1] = 135.toByte(); flatLab[p + 2] = 140.toByte()
        }
      }
    }

    val labOcc = MediaPipeHandSegmenter.buildLabBorderConnectedMaskPure(flatLab, illumLab, w, h)
    assertEquals(255, labOcc[155 * w + 60].toInt() and 0xFF)
    assertEquals("Isolated middle speck must NOT become occluder", 0, labOcc[61 * w + 60].toInt() and 0xFF)

    // Combine + grow 1 px toward card interior
    val grown =
      MediaPipeHandSegmenter.combineAndGrowOccluderMaskPure(
        flatLabOccluderRoi = labOcc,
        mediaPipeHandRoi = null,
        w = w,
        h = h,
        growPx = MagicPipelineConstants.OCCLUDER_GROW_PX,
      )
    assertNotNull(grown)
    assertEquals("Expected 1px upward growth from y=145 to y=144", 255, grown!![144 * w + 60].toInt() and 0xFF)
    assertEquals("2px away from thumb must stay 0", 0, grown[142 * w + 60].toInt() and 0xFF)
  }

  @Test
  fun `multiply blend with deterministic grain preserves illumination map on white, prints ink, and scales grain 40 percent inside ink`() {
    val w = 64
    val h = 64
    val n = w * h
    val inkLayer = ByteArray(n * 3)
    val illumMap = ByteArray(n * 3)
    val out1 = ByteArray(n * 3)
    val out2 = ByteArray(n * 3)

    for (y in 0 until h) {
      for (x in 0 until w) {
        val p = (y * w + x) * 3
        illumMap[p] = 200.toByte(); illumMap[p + 1] = 200.toByte(); illumMap[p + 2] = 200.toByte()
        if (x < w / 2) {
          // Pure white background -> multiplies with illumMap cleanly
          inkLayer[p] = 255.toByte(); inkLayer[p + 1] = 255.toByte(); inkLayer[p + 2] = 255.toByte()
        } else {
          // Red ink -> B=50, G=50, R=210
          inkLayer[p] = 50.toByte(); inkLayer[p + 1] = 50.toByte(); inkLayer[p + 2] = 210.toByte()
        }
      }
    }

    BlankCardProcessor.multiplyBlendWithDeterministicGrain(inkLayer, illumMap, out1, w, h, noiseSigma = 4.0)
    BlankCardProcessor.multiplyBlendWithDeterministicGrain(inkLayer, illumMap, out2, w, h, noiseSigma = 4.0)
    assertArrayEquals(out1, out2)

    val paperDiffs = ArrayList<Double>()
    val inkDiffs = ArrayList<Double>()
    for (y in 0 until h) {
      for (x in 0 until w) {
        val p = (y * w + x) * 3
        val b = out1[p].toInt() and 0xFF
        val g = out1[p + 1].toInt() and 0xFF
        val r = out1[p + 2].toInt() and 0xFF
        if (x < w / 2) {
          assertEquals(b, g)
          assertEquals(g, r)
          paperDiffs.add((b - 200).toDouble())
        } else {
          // Verify multiply baseline on red ink: (50*200/255 ≈ 39, 210*200/255 ≈ 165) + luminance-only grain
          val dB = b - ((50 * 200 + 127) / 255)
          val dG = g - ((50 * 200 + 127) / 255)
          val dR = r - ((210 * 200 + 127) / 255)
          assertEquals("Luminance-only grain must shift B and G equally", dB, dG)
          assertEquals("Luminance-only grain must shift G and R equally", dG, dR)
          inkDiffs.add(dB.toDouble())
        }
      }
    }

    val paperStd = sqrt(paperDiffs.map { it * it }.average())
    val inkStd = sqrt(inkDiffs.map { it * it }.average())
    val ratio = inkStd / paperStd
    assertTrue("Expected ink/paper noise ratio ~0.40, got $ratio", ratio in 0.30..0.52)
  }

  @Test
  fun `six white-background card cases including J, Q, K produce straight clean edges, finger shadow, and pixel-exact fingers`() {
    data class WhiteBgScenario(val label: String, val bgB: Int, val bgG: Int, val bgR: Int, val card: PlayingCard)

    val scenarios =
      listOf(
        WhiteBgScenario("White wall - JS", 218, 222, 226, PlayingCard(Suit.SPADES, Rank.JACK)),
        WhiteBgScenario("White wall - QD", 210, 215, 220, PlayingCard(Suit.DIAMONDS, Rank.QUEEN)),
        WhiteBgScenario("White paper - KC", 232, 234, 236, PlayingCard(Suit.CLUBS, Rank.KING)),
        WhiteBgScenario("White paper - QH", 225, 228, 232, PlayingCard(Suit.HEARTS, Rank.QUEEN)),
        WhiteBgScenario("White table - KD", 204, 212, 218, PlayingCard(Suit.DIAMONDS, Rank.KING)),
        WhiteBgScenario("White table - JC", 198, 206, 214, PlayingCard(Suit.CLUBS, Rank.JACK)),
      )

    val w = 240
    val h = 320
    val cardLeft = 45
    val cardTop = 35
    val cardW = 150
    val cardH = 210
    val cardRight = cardLeft + cardW
    val cardBottom = cardTop + cardH

    val ss = MagicPipelineConstants.MASK_SUPERSAMPLE
    val flatMask1Px = ByteArray(cardW * ss * cardH * ss)
    BlankCardProcessor.fillAnalyticalRoundedRectMask(
      flatMask1Px,
      cardW * ss,
      cardH * ss,
      cardW * MagicPipelineConstants.CARD_CORNER_RADIUS_FRACTION * ss,
      MagicPipelineConstants.FINAL_MASK_INSET_PX * ss,
    )
    val flatMaskOuter = ByteArray(cardW * ss * cardH * ss)
    BlankCardProcessor.fillAnalyticalRoundedRectMask(
      flatMaskOuter,
      cardW * ss,
      cardH * ss,
      cardW * MagicPipelineConstants.CARD_CORNER_RADIUS_FRACTION * ss,
      0f,
    )

    fun downsampleToRoi(ssBuf: ByteArray): ByteArray {
      val roiMask = ByteArray(w * h)
      for (cy in 0 until cardH) {
        for (cx in 0 until cardW) {
          var sum = 0
          for (sy in 0 until ss) {
            val row = (cy * ss + sy) * (cardW * ss)
            for (sx in 0 until ss) sum += ssBuf[row + cx * ss + sx].toInt() and 0xFF
          }
          roiMask[(cardTop + cy) * w + (cardLeft + cx)] = (sum / (ss * ss)).toByte()
        }
      }
      return roiMask
    }

    val roiMask = downsampleToRoi(flatMask1Px)
    val roiOuterMask = downsampleToRoi(flatMaskOuter)

    // Thumb overlapping bottom center [106..134, 225..265]
    val occluderMask = ByteArray(w * h)
    val fingerShadow = ByteArray(w * h)
    for (y in 225..265) for (x in 106..134) occluderMask[y * w + x] = 255.toByte()
    // Soft shadow cast right beside thumb on the printed card face
    for (y in 222..244) for (x in 135..140) fingerShadow[y * w + x] = 180.toByte()

    for (sc in scenarios) {
      val orig = ByteArray(w * h * 3)
      val printed = ByteArray(w * h * 3)
      val out = ByteArray(w * h * 3)

      for (y in 0 until h) {
        for (x in 0 until w) {
          val p = (y * w + x) * 3
          val inOrigCard = x in cardLeft until cardRight && y in cardTop until cardBottom
          val isThumb = (occluderMask[y * w + x].toInt() and 0xFF) > 0
          if (isThumb) {
            orig[p] = 110.toByte(); orig[p + 1] = 135.toByte(); orig[p + 2] = 185.toByte()
          } else if (inOrigCard) {
            orig[p] = 208.toByte(); orig[p + 1] = 210.toByte(); orig[p + 2] = 212.toByte()
          } else {
            orig[p] = sc.bgB.toByte(); orig[p + 1] = sc.bgG.toByte(); orig[p + 2] = sc.bgR.toByte()
          }
          val inArt = x in (cardLeft + 14) until (cardRight - 14) && y in (cardTop + 18) until (cardBottom - 18)
          val sv = if (inArt) 80.toByte() else 196.toByte()
          printed[p] = sv; printed[p + 1] = sv; printed[p + 2] = sv
        }
      }
      System.arraycopy(orig, 0, out, 0, orig.size)
      val workingMask = roiMask.copyOf()
      BlankCardProcessor.applyWhiteOnWhite1PxExtension(
        origBgr = orig,
        cardMask = workingMask,
        outerMask = roiOuterMask,
        handMask = occluderMask,
        strideW = w,
        x0 = cardLeft - 2,
        y0 = cardTop - 2,
        x1 = cardRight + 2,
        y1 = cardBottom + 2,
        paperAvgLuma = 210,
      )
      BlankCardProcessor.compositeRoiWithMasksPure(
        origBgr = orig,
        warpedPrintedBgr = printed,
        cardMask = workingMask,
        outerMask = roiOuterMask,
        contactShadow = null,
        fingerShadow = fingerShadow,
        occluderMask = occluderMask,
        outBgr = out,
        strideW = w,
        x0 = cardLeft - 2,
        y0 = cardTop - 2,
        x1 = cardRight + 2,
        y1 = cardBottom + 2,
      )

      val yBandStart = cardTop + 12
      val yBandEnd = cardBottom - 12
      fun rgbDiffAt(x: Int, y: Int): Int {
        val p = (y * w + x) * 3
        val b = out[p].toInt() and 0xFF
        val g = out[p + 1].toInt() and 0xFF
        val r = out[p + 2].toInt() and 0xFF
        return abs(b - sc.bgB) + abs(g - sc.bgG) + abs(r - sc.bgR)
      }

      val firstLeft = (cardLeft - 1..cardLeft + 4).first { x -> rgbDiffAt(x, yBandStart) > 6 }
      val firstRight = (cardRight + 1 downTo cardRight - 4).first { x -> rgbDiffAt(x, yBandStart) > 6 }

      for (y in yBandStart..yBandEnd) {
        val lx = (cardLeft - 1..cardLeft + 4).first { x -> rgbDiffAt(x, y) > 6 }
        val rx = (cardRight + 1 downTo cardRight - 4).first { x -> rgbDiffAt(x, y) > 6 }
        assertEquals("${sc.label} left edge jagged at y=$y", firstLeft, lx)
        assertEquals("${sc.label} right edge jagged at y=$y", firstRight, rx)
      }

      // Straight bottom edge continues cleanly next to the thumb
      val expectedBottomY = (cardBottom + 1 downTo cardBottom - 4).first { y -> rgbDiffAt(cardLeft + 20, y) > 6 }
      for (x in (cardLeft + 12)..95) {
        val by = (cardBottom + 1 downTo cardBottom - 4).first { y -> rgbDiffAt(x, y) > 6 }
        assertEquals("${sc.label} bottom edge next to thumb jagged at x=$x", expectedBottomY, by)
      }

      // Thumb stays pixel-exact in front
      assertEquals(110, out[((cardBottom - 10) * w + 120) * 3].toInt() and 0xFF)
      // Soft finger shadow slightly darkens card face beside thumb (both points on same white margin y=230)
      val unshadowedPx = out[(230 * w + 165) * 3].toInt() and 0xFF
      val shadowedPx = out[(230 * w + 137) * 3].toInt() and 0xFF
      assertTrue("Expected soft finger shadow next to thumb ($shadowedPx < $unshadowedPx)", shadowedPx < unshadowedPx)
    }
  }

  @Test
  fun `quadratic illumination model rejects local stain and adaptive blur sigma scales smoothly`() {
    val w = 64
    val h = 90
    val real = ByteArray(w * h * 3)
    val mask = BooleanArray(w * h) { true }

    for (y in 0 until h) {
      for (x in 0 until w) {
        val u = x * 2.0 / (w - 1) - 1.0
        val v = y * 2.0 / (h - 1) - 1.0
        var expected = (205.0 - 18.0 * u - 10.0 * v - 6.0 * u * u).toInt()
        val dx = x - 50
        val dy = y - 62
        if (dx * dx + dy * dy <= 25) {
          expected -= 34
        }
        val p = (y * w + x) * 3
        real[p] = expected.toByte()
        real[p + 1] = expected.toByte()
        real[p + 2] = expected.toByte()
      }
    }

    val fitted = BlankCardProcessor.fitRobustQuadraticIllum2D(
      real, mask, w, h, doubleArrayOf(200.0, 200.0, 200.0),
    )
    val u = 50 * 2.0 / (w - 1) - 1.0
    val v = 62 * 2.0 / (h - 1) - 1.0
    val truePaper = (205.0 - 18.0 * u - 10.0 * v - 6.0 * u * u).toInt()
    val recovered = fitted[(62 * w + 50) * 3].toInt() and 0xFF
    assertTrue("Stain leaked into illumination surface: recovered=$recovered vs true=$truePaper", abs(recovered - truePaper) <= 3)

    val sharpSigma = BlankCardProcessor.computeAdaptiveBlurSigma(edgeSharpness = 0.42, lapNormStd = 0.20)
    val midSigma = BlankCardProcessor.computeAdaptiveBlurSigma(edgeSharpness = 0.24, lapNormStd = 0.10)
    val blurrySigma = BlankCardProcessor.computeAdaptiveBlurSigma(edgeSharpness = 0.11, lapNormStd = 0.05)
    assertTrue(sharpSigma < midSigma && midSigma < blurrySigma)
  }

  @Test
  fun `auto capture defaults OFF, auto save defaults ON, gallery filename format is photo_YYYYMMDD_HHMMSS, and dedup prevents duplicates`(): Unit =
    runBlocking {
      val context = ApplicationProvider.getApplicationContext<Context>()
      val repo = MagicRepository(context)
      val vm = MagicViewModel(ApplicationProvider.getApplicationContext())

      assertFalse("Auto capture must default to OFF", repo.autoCaptureEnabled.first())
      assertTrue("Auto-save to gallery must default to ON", repo.autoSaveToGallery.first())
      assertFalse("Online mode must default to Offline (false)", repo.onlineModeEnabled.first())
      assertEquals(InstagramShareTarget.FEED, repo.instagramShareTarget.first())
      assertEquals("", repo.instagramProfileLink.first())
      assertFalse(vm.autoCaptureEnabled.value)
      assertTrue(vm.autoSaveToGallery.value)
      assertFalse(vm.onlineModeEnabled.value)

      repo.setOnlineModeEnabled(true)
      repo.setInstagramShareTarget(InstagramShareTarget.STORY)
      repo.setInstagramProfileLink("@the_dw_magic")
      assertTrue(repo.onlineModeEnabled.first())
      assertEquals(InstagramShareTarget.STORY, repo.instagramShareTarget.first())
      assertEquals("@the_dw_magic", repo.instagramProfileLink.first())
      assertEquals(
        "https://www.instagram.com/the_dw_magic/",
        MagicRepository.normalizeInstagramUrl("@the_dw_magic"),
      )
      assertEquals(
        "https://instagram.com/artist",
        MagicRepository.normalizeInstagramUrl("https://instagram.com/artist"),
      )
      assertEquals(null, MagicRepository.normalizeInstagramUrl("   "))

      vm.openPerformance()
      assertEquals(
        AppDestination.Performance(PerformanceStage.SelectCardType(PerformanceCardType.WHITE_CARD)),
        vm.destination.value,
      )
      vm.startCameraWithCardType(PerformanceCardType.WHITE_CARD)
      assertEquals(
        AppDestination.Performance(PerformanceStage.Camera(PerformanceCardType.WHITE_CARD)),
        vm.destination.value,
      )

      repo.setOnlineModeEnabled(false)
      repo.setInstagramShareTarget(InstagramShareTarget.FEED)
      repo.setInstagramProfileLink("")

      val formatted = MagicRepository.formatGalleryFileName(1_764_500_000_000L)
      assertTrue("Unexpected gallery filename: $formatted", Regex("^photo_\\d{8}_\\d{6}\\.jpg$").matches(formatted))

      // Verify debug files inspect strictly inside app filesDir/debug_pipeline, never cacheDir or MediaStore
      val (_, debugPath) = repo.inspectDebugPipelineFiles()
      assertTrue("Debug path must live in app filesDir: $debugPath", debugPath.startsWith(context.filesDir.absolutePath))

      // Verify deduplicated gallery save on API 28+ or MediaStore insert fallback handling
      val dummyFile = File(context.filesDir, "gallery/perf_1764500000000_test.jpg").apply {
        parentFile?.mkdirs()
        FileOutputStream(this).use { it.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())) }
      }
      val outcome = repo.savePhotoToDevicePictures(dummyFile.name, dummyFile.absolutePath, 1_764_500_000_000L)
      assertTrue("Robolectric SDK 36 MediaStore gallery save should succeed without permissions", outcome.success)
      assertFalse("First save must not report alreadySaved", outcome.alreadySaved)
      assertTrue("Has already saved flag must be set", repo.hasAlreadySavedToGallery(dummyFile.name))

      // Calling save a second time (e.g. Save / Share after Auto-save) must NOT duplicate the MediaStore entry
      val second = repo.savePhotoToDevicePictures(dummyFile.name, dummyFile.absolutePath, 1_764_500_000_000L)
      assertTrue(second.success)
      assertTrue("Second save for same photoId must deduplicate", second.alreadySaved)
      assertEquals(outcome.savedUri, second.savedUri)

      dummyFile.delete()
    }

  @Test
  fun `all 53 Bicycle card assets validate at least 1500x2100 uniform 5_7 clean borders and blank sample photo decodes`(): Unit =
    runBlocking {
      val context = ApplicationProvider.getApplicationContext<Context>()
      val deckSummary = CardAssetValidator.validateAll(context)
      assertEquals(53, deckSummary.totalCount)
      assertEquals(53, deckSummary.validCount)
      assertTrue(deckSummary.expectedWidth >= 1500)
      assertTrue(deckSummary.expectedHeight >= 2100)

      listOf(
        PlayingCard(Suit.DIAMONDS, Rank.EIGHT),
        PlayingCard(Suit.HEARTS, Rank.TEN),
        PlayingCard(Suit.SPADES, Rank.QUEEN),
        PlayingCard(Suit.SPADES, Rank.ACE),
        PlayingCard.JOKER,
      ).forEach { card ->
        val bmp = CardAssetLoader.getCachedCardBitmap(context, card)
        assertTrue("${card.assetFileName} width invalid", bmp.width >= 1500)
        assertTrue("${card.assetFileName} height invalid", bmp.height >= 2100)
      }

      val (sampleBmp, decodeMs) = PipelineVerifier.loadSampleBlankCardPhoto(context)
      try {
        assertTrue(sampleBmp.width > 0 && sampleBmp.height > 0)
        assertTrue(decodeMs >= 1L)

        if (OpenCvInitializer.ensureLoaded()) {
          val report = PipelineVerifier.runAll52Verification(context)
          assertEquals(53, report.results.size)
          val failures =
            report.results
              .filter { !it.passed }
              .joinToString("; ") {
                "${it.card.assetFileName}:ssim=${"%.3f".format(it.ssim)},cov=${it.coverageOk},ms=${it.timings.totalMs}"
              }
          assertEquals("Failed cards: $failures", 53, report.passedCount)
          assertTrue("Max card time ${report.maxCardMs}ms exceeded 3000ms", report.maxCardMs <= 3000L)
        }
      } finally {
        sampleBmp.recycle()
      }
    }

  @Test
  fun `unified chroma hand mask preserves bright specular nail highlights and guarantees zero diff inside eroded core`() {
    val w = 140
    val h = 180
    val cardTop = 20
    val cardBottom = 140
    val cardLeft = 20
    val cardRight = 120

    val argb = IntArray(w * h)
    val insideQuad = BooleanArray(w * h)
    val quadProx = BooleanArray(w * h)
    val landmarkProx = BooleanArray(w * h)
    val landmarkHull = BooleanArray(w * h)

    for (y in 0 until h) {
      for (x in 0 until w) {
        val idx = y * w + x
        val inCard = x in cardLeft..cardRight && y in cardTop..cardBottom
        insideQuad[idx] = inCard
        quadProx[idx] = x in (cardLeft - 10)..(cardRight + 10) && y in (cardTop - 10)..(cardBottom + 10)

        // Thumb entering across card bottom edge y in 110..175, x in 54..86
        val inThumb = x in 54..86 && y in 110..175
        // Bright specular nail highlight inside thumb right above card bottom edge!
        val inNail = x in 63..77 && y in 118..130
        if (inThumb) {
          landmarkProx[idx] = true
          landmarkHull[idx] = true
          argb[idx] =
            if (inNail) (0xFF shl 24) or (246 shl 16) or (242 shl 8) or 240
            else (0xFF shl 24) or (196 shl 16) or (136 shl 8) or 106
        } else if (inCard) {
          argb[idx] = (0xFF shl 24) or (228 shl 16) or (228 shl 8) or 224
        } else {
          argb[idx] = (0xFF shl 24) or (42 shl 16) or (46 shl 8) or 52
        }
      }
    }

    val rawUnified =
      MediaPipeHandSegmenter.buildUnifiedChromaHandMaskPure(
        argbPixels = argb,
        w = w,
        h = h,
        insideQuad = insideQuad,
        quadProximityZone = quadProx,
        segSkinMap = null,
        landmarkHull = landmarkHull,
        landmarkProximityZone = landmarkProx,
        cardWidthPx = (cardRight - cardLeft).toFloat(),
        growPx = MagicPipelineConstants.OCCLUDER_GROW_PX,
      )
    assertNotNull("Expected unified chroma hand mask", rawUnified)

    val feathered = MediaPipeHandSegmenter.featherOuterContourOnlyPure(rawUnified!!, w, h, featherPx = 1.5f)
    // Bright nail center inside thumb MUST stay solid 255 (no notch!)
    assertEquals("Bright specular nail must stay solid 255", 255, feathered[124 * w + 70].toInt() and 0xFF)
    // Core crossing cardBottom line (y=140) MUST stay solid 255 (no horizontal line seam!)
    assertEquals("Card bottom edge crossing thumb must stay solid 255", 255, feathered[140 * w + 70].toInt() and 0xFF)

    // Verify compositing with unified mask produces 0 pixel diff inside eroded thumb core
    val origBgr = ByteArray(w * h * 3)
    val printedBgr = ByteArray(w * h * 3)
    val outBgr = ByteArray(w * h * 3)
    val cardMask = ByteArray(w * h)
    for (i in 0 until w * h) {
      val c = argb[i]
      origBgr[i * 3] = (c and 0xFF).toByte()
      origBgr[i * 3 + 1] = ((c ushr 8) and 0xFF).toByte()
      origBgr[i * 3 + 2] = ((c ushr 16) and 0xFF).toByte()
      printedBgr[i * 3] = 30
      printedBgr[i * 3 + 1] = 30
      printedBgr[i * 3 + 2] = 190.toByte()
      if (insideQuad[i]) cardMask[i] = 255.toByte()
    }
    System.arraycopy(origBgr, 0, outBgr, 0, origBgr.size)
    BlankCardProcessor.compositeRoiWithMasksPure(
      origBgr = origBgr,
      warpedPrintedBgr = printedBgr,
      cardMask = cardMask,
      outerMask = cardMask,
      contactShadow = null,
      fingerShadow = null,
      occluderMask = feathered,
      outBgr = outBgr,
      strideW = w,
      x0 = cardLeft - 2,
      y0 = cardTop - 2,
      x1 = cardRight + 2,
      y1 = cardBottom + 2,
    )

    // Check max abs diff == 0 across nail and bottom-edge thumb interior
    for (y in 118..146) {
      for (x in 60..80) {
        val p = (y * w + x) * 3
        val d = abs((outBgr[p].toInt() and 0xFF) - (origBgr[p].toInt() and 0xFF)) +
          abs((outBgr[p + 1].toInt() and 0xFF) - (origBgr[p + 1].toInt() and 0xFF)) +
          abs((outBgr[p + 2].toInt() and 0xFF) - (origBgr[p + 2].toInt() and 0xFF))
        assertEquals("Expected max abs diff == 0 inside eroded thumb at ($x,$y)", 0, d)
      }
    }
  }

  @Test
  fun `6px perimeter leftover cleanup removes old card sliver outside M without modifying M`() {
    val w = 120
    val h = 140
    val outBgr = ByteArray(w * h * 3)
    val outerMask = ByteArray(w * h)
    val handMask = ByteArray(w * h)

    for (y in 0 until h) {
      for (x in 0 until w) {
        val p = (y * w + x) * 3
        val inCard = x in 20..100 && y in 20..120
        val inHand = x in 48..72 && y in 105..135
        if (inHand) handMask[y * w + x] = 255.toByte()
        if (inCard) outerMask[y * w + x] = 255.toByte()

        if (inHand) {
          outBgr[p] = 100.toByte(); outBgr[p + 1] = 135.toByte(); outBgr[p + 2] = 195.toByte()
        } else if (inCard) {
          outBgr[p] = 205.toByte(); outBgr[p + 1] = 205.toByte(); outBgr[p + 2] = 205.toByte()
        } else {
          outBgr[p] = 42.toByte(); outBgr[p + 1] = 46.toByte(); outBgr[p + 2] = 52.toByte()
        }
      }
    }
    // Inject a 3px leftover bright white sliver just outside left edge (x in 17..19, y in 60..90)
    for (y in 60..90) {
      for (x in 17..19) {
        val p = (y * w + x) * 3
        outBgr[p] = 220.toByte(); outBgr[p + 1] = 222.toByte(); outBgr[p + 2] = 224.toByte()
      }
    }

    BlankCardProcessor.cleanup6PxPerimeterLeftoversPure(
      outBgr = outBgr,
      outerMask = outerMask,
      occluderMask = handMask,
      strideW = w,
      roiH = h,
      x0 = 18,
      y0 = 18,
      x1 = 102,
      y1 = 122,
      paperBgr = doubleArrayOf(205.0, 205.0, 205.0),
    )

    // Leftover bright sliver at (18, 75) should be inpainted cleanly toward dark desk background
    val fixedLuma = (outBgr[(75 * w + 18) * 3].toInt() and 0xFF)
    assertTrue("Expected leftover sliver at (18,75) to be replaced with dark bg, got $fixedLuma", fixedLuma < 85)
    // Pixel inside M near card bottom (60, 120) must remain strictly untouched
    assertEquals(100, outBgr[(120 * w + 60) * 3].toInt() and 0xFF)
  }

  @Test
  fun `PipelineVerifier exportReportJson writes valid report strictly inside app filesDir`(): Unit =
    runBlocking {
      val context = ApplicationProvider.getApplicationContext<Context>()
      val repo = MagicRepository(context)
      val dummyBmp = android.graphics.Bitmap.createBitmap(16, 16, android.graphics.Bitmap.Config.ARGB_8888)
      val sampleCard = PlayingCard(Suit.HEARTS, Rank.SIX)
      val dummyReport =
        PipelineVerifier.All52VerificationReport(
          results =
            listOf(
              PipelineVerifier.CardPipelineTestResult(
                card = sampleCard,
                outputFaceThumb = dummyBmp,
                ssim = 0.94,
                timings = PipelineTimings(20, 40, 110, 60, 230),
                coverageOk = true,
                edgeSmoothOk = true,
                haloFreeOk = true,
                handIntegrityOk = true,
                passed = true,
                failureReason = null,
              ),
            ),
          passedCount = 1,
          totalElapsedMs = 230L,
          minSsim = 0.94,
          avgSsim = 0.94,
          maxCardMs = 230L,
          avgCardMs = 230L,
        )
      val savedFile = repo.exportAll52Report(dummyReport)
      dummyBmp.recycle()
      assertTrue("Report must stay in private filesDir", savedFile.absolutePath.startsWith(context.filesDir.absolutePath))
      assertTrue(savedFile.exists())
      val jsonText = savedFile.readText()
      assertTrue(jsonText.contains("\"6H.png\""))
      assertTrue(jsonText.contains("\"passedCount\": 1"))
      savedFile.delete()
    }

  @Test
  fun `full-res boundary collar refinement snaps upsampled finger contour to skin edge and sharp camera shots stay unblurred`() {
    // 1. Sharp camera photo with low blank interior laplacian std MUST stay 0.0 blur (no soft smear)
    val sharpBlankSigma = BlankCardProcessor.computeAdaptiveBlurSigma(edgeSharpness = 0.31, lapNormStd = 0.04)
    assertEquals(0.0, sharpBlankSigma, 1e-6)

    // 2. Boundary collar refinement removes 3px pale upsample bleed over bright white card while keeping thumb core intact
    val w = 80
    val h = 80
    val argb = IntArray(w * h)
    val noisyMask = ByteArray(w * h)
    val trueFingerRight = 40
    for (y in 0 until h) {
      for (x in 0 until w) {
        val idx = y * w + x
        val isTrueFinger = x <= trueFingerRight
        argb[idx] =
          if (isTrueFinger) (0xFF shl 24) or (196 shl 16) or (136 shl 8) or 106
          else (0xFF shl 24) or (240 shl 16) or (240 shl 8) or 238
        // Simulated upsampled 320px mask bleeding 3px onto white card (x <= 43)
        if (x <= trueFingerRight + 3) {
          noisyMask[idx] = 255.toByte()
        }
      }
    }

    val refined = MediaPipeHandSegmenter.refineMaskBoundaryCollarPure(
      roiArgbPixels = argb,
      binaryMask = noisyMask,
      w = w,
      h = h,
      collarRadiusPx = MagicPipelineConstants.HAND_BOUNDARY_COLLAR_RADIUS_PX,
    )

    // Eroded interior skin strictly preserved
    assertEquals(255, refined[40 * w + 25].toInt() and 0xFF)
    // True finger edge at x=40 stays foreground
    assertEquals(255, refined[40 * w + trueFingerRight].toInt() and 0xFF)
    // Over-upsampled white card bleed at x=42..43 cleanly snapped back to background 0
    assertEquals(0, refined[40 * w + (trueFingerRight + 2)].toInt() and 0xFF)
    assertEquals(0, refined[40 * w + (trueFingerRight + 3)].toInt() and 0xFF)
  }

  @Test
  fun `camera burst sharpness metric and glare-stain-nonflat diagnostics distinguish sharp, glared, speckled, and stained cards`() {
    // 1. Burst sharpness ranking (sharp center pattern > blurred pattern)
    val sharpBmp = android.graphics.Bitmap.createBitmap(120, 160, android.graphics.Bitmap.Config.ARGB_8888)
    val blurryBmp = android.graphics.Bitmap.createBitmap(120, 160, android.graphics.Bitmap.Config.ARGB_8888)
    for (y in 0 until 160) {
      for (x in 0 until 120) {
        val sharpV = if (((x / 4) + (y / 4)) % 2 == 0) 240 else 40
        sharpBmp.setPixel(x, y, (0xFF shl 24) or (sharpV shl 16) or (sharpV shl 8) or sharpV)
        val blurryV = 135 + ((x + y) % 5)
        blurryBmp.setPixel(x, y, (0xFF shl 24) or (blurryV shl 16) or (blurryV shl 8) or blurryV)
      }
    }
    val sharpScore = com.example.ui.screens.measureBitmapCenterLaplacianVariance(sharpBmp)
    val blurryScore = com.example.ui.screens.measureBitmapCenterLaplacianVariance(blurryBmp)
    sharpBmp.recycle()
    blurryBmp.recycle()
    assertTrue("Sharp score ($sharpScore) must clearly exceed blurry score ($blurryScore)", sharpScore > blurryScore * 4.0)

    // 2. Live hints include glare, non-flat, and stain states while keeping single Ready state
    assertFalse(LiveCardAnalyzer.LiveHint.GLARE_DETECTED.isReady)
    assertFalse(LiveCardAnalyzer.LiveHint.CARD_NOT_FLAT.isReady)
    assertFalse(LiveCardAnalyzer.LiveHint.CARD_STAINED.isReady)
    assertEquals(1, LiveCardAnalyzer.LiveHint.entries.count { it.isReady })

    // 3. Blank card evaluator: accepts small dust specks, rejects glare hotspot & large stain with explicit failingStage
    val fw = 120
    val fh = 168
    val baseBlank = ByteArray(fw * fh * 3) { 212.toByte() }

    // 3a. Small 2x2 dust speck -> still accepted for auto-clean
    val speckled = baseBlank.copyOf()
    for (y in 44..45) for (x in 52..53) {
      val p = (y * fw + x) * 3
      speckled[p] = 75; speckled[p + 1] = 75; speckled[p + 2] = 75
    }
    val speckRes = LiveCardAnalyzer.evaluateBlankWhiteFaceBgr(speckled, fw, fh)
    assertTrue("Blank card with small dust speck must pass scan", speckRes.isBlankWhiteCard)

    // 3b. Strong specular glare hotspot -> flagged via softWarningStage without blocking capture/Ready
    val glared = baseBlank.copyOf()
    for (y in 40..72) for (x in 36..72) {
      val p = (y * fw + x) * 3
      glared[p] = 254.toByte(); glared[p + 1] = 254.toByte(); glared[p + 2] = 254.toByte()
    }
    val glareRes = LiveCardAnalyzer.evaluateBlankWhiteFaceBgr(glared, fw, fh)
    assertTrue("Glare hotspot must remain non-blocking", glareRes.isBlankWhiteCard)
    assertEquals("glare_hotspot", glareRes.softWarningStage)

    // 3c. Large stain -> flagged via softWarningStage without blocking soft-hint modes
    val stained = baseBlank.copyOf()
    for (y in 42..76) for (x in 38..74) {
      val p = (y * fw + x) * 3
      stained[p] = 115; stained[p + 1] = 120; stained[p + 2] = 125
    }
    val stainRes = LiveCardAnalyzer.evaluateBlankWhiteFaceBgr(stained, fw, fh)
    assertEquals("large_stain", stainRes.softWarningStage)

    // 4. Speck & hairline crease inpainting cleans minor defects without touching hand or large mark
    val cw = 160
    val ch = 224
    val cleanTarget = ByteArray(cw * ch * 3) { 210.toByte() }
    val handMask = BooleanArray(cw * ch)
    // Dust speck at (40, 40)
    for (y in 40..41) for (x in 40..41) {
      val p = (y * cw + x) * 3
      cleanTarget[p] = 60; cleanTarget[p + 1] = 60; cleanTarget[p + 2] = 60
    }
    // Hairline crease y = 80, x = 50..74
    for (x in 50..74) {
      val p = (80 * cw + x) * 3
      cleanTarget[p] = 135.toByte(); cleanTarget[p + 1] = 135.toByte(); cleanTarget[p + 2] = 135.toByte()
    }
    // Protected hand pixel inside handExcluded
    handMask[190 * cw + 80] = true
    cleanTarget[(190 * cw + 80) * 3] = 110.toByte()
    cleanTarget[(190 * cw + 80) * 3 + 1] = 135.toByte()
    cleanTarget[(190 * cw + 80) * 3 + 2] = 185.toByte()

    val cleanReport = BlankCardProcessor.cleanSmallBlankCardDefectsPure(cleanTarget, cw, ch, handMask)
    assertTrue("Expected dust + crease components cleaned", cleanReport.cleanedComponents >= 2)
    assertTrue("Dust speck should blend back to paper (>=190)", (cleanTarget[(40 * cw + 40) * 3].toInt() and 0xFF) >= 190)
    assertTrue("Hairline crease should blend back to paper (>=190)", (cleanTarget[(80 * cw + 60) * 3].toInt() and 0xFF) >= 190)
    assertEquals("Protected hand pixel must remain untouched", 110, cleanTarget[(190 * cw + 80) * 3].toInt() and 0xFF)

    // 5. Realistic finish softness constant separated from sharp adaptive blur invariant
    assertTrue(MagicPipelineConstants.INK_EDGE_SOFTNESS_SIGMA in 0.4..0.9)
    assertTrue(MagicPipelineConstants.PAPER_GRAIN_SHOWTHROUGH_FRAC in 0.3f..0.6f)
  }

  @Test
  fun `cleaned AS and 2S assets preserve resolution, crisp pure white margins, and zero dark border artifacts`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    listOf(PlayingCard(Suit.SPADES, Rank.ACE), PlayingCard(Suit.SPADES, Rank.TWO)).forEach { card ->
      val bmp = CardAssetLoader.getCachedCardBitmap(context, card)
      assertEquals(1500, bmp.width)
      assertEquals(2100, bmp.height)
      val pixels = IntArray(bmp.width * bmp.height)
      bmp.getPixels(pixels, 0, bmp.width, 0, 0, bmp.width, bmp.height)

      var borderNonWhite = 0
      for (y in 0 until bmp.height) {
        val row = y * bmp.width
        for (x in 0 until bmp.width) {
          if (y < 12 || y >= bmp.height - 12 || x < 12 || x >= bmp.width - 12) {
            val c = pixels[row + x]
            val r = (c ushr 16) and 0xFF
            val g = (c ushr 8) and 0xFF
            val b = c and 0xFF
            if (r < 250 || g < 250 || b < 250) borderNonWhite++
          }
        }
      }
      assertEquals("${card.assetFileName} 12px outer border must be spotless white", 0, borderNonWhite)
    }
  }
}
