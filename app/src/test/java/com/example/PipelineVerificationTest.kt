package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.magic.AceOfDiamondsProcessor
import com.example.magic.CardAssetLoader
import com.example.magic.LiveCardAnalyzer
import com.example.magic.MagicPipelineConstants
import com.example.magic.MediaPipeHandSegmenter
import com.example.magic.OpenCvInitializer
import com.example.magic.PipelineVerifier
import com.example.model.DetectedCardQuad
import com.example.model.PipelineTimings
import com.example.model.PlayingCard
import com.example.model.PointF2D
import com.example.model.ProcessingProgressStage
import com.example.model.Rank
import com.example.model.Suit
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt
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
  fun `pipeline constants enforce 70 percent width, 3_5 percent geometric corner radius, 4x supersample, and 3s target`() {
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
    assertEquals(40f, MagicPipelineConstants.HAND_LANDMARK_RADIUS_PX, 1e-4f)
    assertEquals(5, MagicPipelineConstants.PREVIEW_QUAD_SMOOTH_FRAMES)
    assertEquals(0.40f, MagicPipelineConstants.GRAIN_INK_SCALE, 1e-4f)
    assertEquals(3000L, MagicPipelineConstants.MAX_PIPELINE_MS)

    val context = ApplicationProvider.getApplicationContext<Context>()
    assertEquals(
      "Edges not clear, retake with a darker background",
      context.getString(R.string.detection_failed_low_edge_confidence),
    )
  }

  @Test
  fun `live analyzer exposes all seven red hints and ready state`() {
    val hints = LiveCardAnalyzer.LiveHint.entries.map { it.text }.toSet()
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
  fun `buildConfig version stamp and progress stages are configured`() {
    assertTrue(BuildConfig.VERSION_NAME.startsWith("1.0."))
    assertTrue(BuildConfig.VERSION_CODE >= 1)
    assertTrue(BuildConfig.BUILD_TIME.isNotBlank())

    assertEquals(
      listOf("Detecting", "Replacing", "Finishing"),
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

    AceOfDiamondsProcessor.fillAnalyticalRoundedRectMask(
      out = ssBuf,
      w = ssW,
      h = ssH,
      cornerRadius = cornerR,
      insetPx = inset,
    )

    // Downsample 4x4 area average exactly like INTER_AREA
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

    // 1 px inset border must remain 0 outside; interior (>= 3px inside) must be strictly 255
    assertEquals(0, mask[0].toInt() and 0xFF)
    assertEquals(0, mask[h / 2 * w + 0].toInt() and 0xFF)
    assertEquals(0, mask[h / 2 * w + (w - 1)].toInt() and 0xFF)
    assertEquals(255, mask[(h / 2) * w + (w / 2)].toInt() and 0xFF)

    // Every straight vertical side row between corner arcs must align identically with zero jagged notches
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
    // 5-frame preview averaging eliminates jitter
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

    // RANSAC fits exact card edges even with background outlier points
    val topSamples =
      (0 until 24).map { i ->
        val x = 120f + i * 15f
        val y = if (i == 5 || i == 17) 85f else 100f // inject 2 outliers at 15px off
        AceOfDiamondsProcessor.EdgeSamplePoint(x, y, 1.5f)
      }
    val rightSamples =
      (0 until 24).map { i ->
        val y = 130f + i * 20f
        val x = if (i == 9) 525f else 500f
        AceOfDiamondsProcessor.EdgeSamplePoint(x, y, 1.5f)
      }
    val lTop = AceOfDiamondsProcessor.fitLineRansac2D(topSamples, seed = 42L)
    val lRight = AceOfDiamondsProcessor.fitLineRansac2D(rightSamples, seed = 43L)
    assertNotNull(lTop)
    assertNotNull(lRight)
    val tr = AceOfDiamondsProcessor.intersectLines2D(lTop!!, lRight!!)
    assertNotNull(tr)
    assertEquals(500f, tr!!.x, 0.5f)
    assertEquals(100f, tr.y, 0.5f)

    // Geometry validator accepts clean 5:7 quad and rejects heavily skewed / wrong-angle quad
    val guide = DetectedCardQuad(
      PointF2D(100f, 100f),
      PointF2D(600f, 100f),
      PointF2D(600f, 800f),
      PointF2D(100f, 800f),
    )
    assertTrue(AceOfDiamondsProcessor.validateQuadGeometryAgainstGuide(guide, guide))
    val skewed = DetectedCardQuad(
      PointF2D(100f, 100f),
      PointF2D(600f, 100f),
      PointF2D(460f, 800f),
      PointF2D(100f, 800f),
    )
    assertFalse(AceOfDiamondsProcessor.validateQuadGeometryAgainstGuide(skewed, guide))
  }

  @Test
  fun `hand mask stays strictly within 40px of thumb landmarks and never notches top, left, or right card borders`() {
    val w = 240
    val h = 320
    // Thumb overlaps only bottom center around (120, 260) -> (120, 295)
    val thumbSegments = listOf(PointF2D(120f, 295f) to PointF2D(120f, 255f))
    val prox =
      MediaPipeHandSegmenter.buildSegmentProximityMask(
        w = w,
        h = h,
        segments = thumbSegments,
        tips = listOf(PointF2D(120f, 255f)),
        radiusPx = MagicPipelineConstants.HAND_LANDMARK_RADIUS_PX,
      )

    // Simulated raw segmentation with background false-positives along top/left/right card edges
    val rawHand = ByteArray(w * h)
    for (x in 40 until 200) rawHand[30 * w + x] = 255.toByte() // false positive on top edge
    for (y in 40 until 200) rawHand[y * w + 35] = 255.toByte() // false positive on left edge
    for (y in 40 until 200) rawHand[y * w + 205] = 255.toByte() // false positive on right edge
    for (y in 250..290) {
      for (x in 105..135) rawHand[y * w + x] = 255.toByte() // genuine thumb
    }

    val clamped = MediaPipeHandSegmenter.restrictAlphaMaskToProximity(rawHand, prox)
    // Top, upper-left, and right borders must be strictly 0
    for (x in 40 until 200) assertEquals(0, clamped[30 * w + x].toInt() and 0xFF)
    for (y in 40 until 200) assertEquals(0, clamped[y * w + 35].toInt() and 0xFF)
    for (y in 40 until 200) assertEquals(0, clamped[y * w + 205].toInt() and 0xFF)
    // Real thumb pixels inside 40px remain intact
    assertEquals(255, clamped[265 * w + 120].toInt() and 0xFF)
  }

  @Test
  fun `six white-background card cases including J, Q, K produce straight clean geometric edges with zero notches`() {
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
    AceOfDiamondsProcessor.fillAnalyticalRoundedRectMask(
      flatMask1Px,
      cardW * ss,
      cardH * ss,
      cardW * MagicPipelineConstants.CARD_CORNER_RADIUS_FRACTION * ss,
      MagicPipelineConstants.FINAL_MASK_INSET_PX * ss,
    )
    val flatMaskOuter = ByteArray(cardW * ss * cardH * ss)
    AceOfDiamondsProcessor.fillAnalyticalRoundedRectMask(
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

    // Thumb only on bottom center [105..135, 225..265], restricted within 40px of thumb landmark
    val prox =
      MediaPipeHandSegmenter.buildSegmentProximityMask(
        w = w,
        h = h,
        segments = listOf(PointF2D(120f, 270f) to PointF2D(120f, 232f)),
        tips = listOf(PointF2D(120f, 232f)),
        radiusPx = MagicPipelineConstants.HAND_LANDMARK_RADIUS_PX,
      )
    val rawHand = ByteArray(w * h)
    for (y in 225..265) for (x in 106..134) rawHand[y * w + x] = 255.toByte()
    val handMask = MediaPipeHandSegmenter.restrictAlphaMaskToProximity(rawHand, prox)

    val reportLines = ArrayList<String>(scenarios.size)
    for (sc in scenarios) {
      val orig = ByteArray(w * h * 3)
      val unshaded = ByteArray(w * h * 3)
      val shaded = ByteArray(w * h * 3)
      val out = ByteArray(w * h * 3)

      for (y in 0 until h) {
        for (x in 0 until w) {
          val p = (y * w + x) * 3
          val inOrigCard = x in cardLeft until cardRight && y in cardTop until cardBottom
          val isThumb = (handMask[y * w + x].toInt() and 0xFF) > 0
          if (isThumb) {
            orig[p] = 110.toByte(); orig[p + 1] = 135.toByte(); orig[p + 2] = 185.toByte()
          } else if (inOrigCard) {
            // Original white card slightly different from white background
            orig[p] = 208.toByte(); orig[p + 1] = 210.toByte(); orig[p + 2] = 212.toByte()
          } else {
            orig[p] = sc.bgB.toByte(); orig[p + 1] = sc.bgG.toByte(); orig[p + 2] = sc.bgR.toByte()
          }
          // Replacement dark-bordered card interior (distinct from white background for crisp edge test)
          val inArt = x in (cardLeft + 14) until (cardRight - 14) && y in (cardTop + 18) until (cardBottom - 18)
          val v = if (inArt) 90.toByte() else 214.toByte()
          unshaded[p] = v; unshaded[p + 1] = v; unshaded[p + 2] = v
          val sv = if (inArt) 80.toByte() else 196.toByte()
          shaded[p] = sv; shaded[p + 1] = sv; shaded[p + 2] = sv
        }
      }
      System.arraycopy(orig, 0, out, 0, orig.size)
      val workingMask = roiMask.copyOf()
      AceOfDiamondsProcessor.applyWhiteOnWhite1PxExtension(
        origBgr = orig,
        cardMask = workingMask,
        outerMask = roiOuterMask,
        handMask = handMask,
        strideW = w,
        x0 = cardLeft - 2,
        y0 = cardTop - 2,
        x1 = cardRight + 2,
        y1 = cardBottom + 2,
        paperAvgLuma = 210,
      )
      AceOfDiamondsProcessor.compositeBboxDeterministicLuminanceGrain(
        origBgr = orig,
        unshadedCardBgr = unshaded,
        shadedCardBgr = shaded,
        cardMask = workingMask,
        handMask = handMask,
        outBgr = out,
        strideW = w,
        x0 = cardLeft - 2,
        y0 = cardTop - 2,
        x1 = cardRight + 2,
        y1 = cardBottom + 2,
        noiseSigma = 1.5,
      )

      // Verify analytical mask + composited RGB boundary are completely straight with 0 notches
      val yBandStart = cardTop + 12
      val yBandEnd = cardBottom - 12
      fun rgbDiffAt(x: Int, y: Int): Int {
        val p = (y * w + x) * 3
        val b = out[p].toInt() and 0xFF
        val g = out[p + 1].toInt() and 0xFF
        val r = out[p + 2].toInt() and 0xFF
        return abs(b - sc.bgB) + abs(g - sc.bgG) + abs(r - sc.bgR)
      }

      val firstMaskLeft = (cardLeft - 1..cardLeft + 4).first { x -> (workingMask[yBandStart * w + x].toInt() and 0xFF) > 0 }
      val firstMaskRight = (cardRight + 1 downTo cardRight - 4).first { x -> (workingMask[yBandStart * w + x].toInt() and 0xFF) > 0 }
      val firstLeft = (cardLeft - 1..cardLeft + 4).first { x -> rgbDiffAt(x, yBandStart) > 6 }
      val firstRight = (cardRight + 1 downTo cardRight - 4).first { x -> rgbDiffAt(x, yBandStart) > 6 }

      for (y in yBandStart..yBandEnd) {
        val mlx = (cardLeft - 1..cardLeft + 4).first { x -> (workingMask[y * w + x].toInt() and 0xFF) > 0 }
        val mrx = (cardRight + 1 downTo cardRight - 4).first { x -> (workingMask[y * w + x].toInt() and 0xFF) > 0 }
        assertEquals("${sc.label} mask left edge jagged at y=$y", firstMaskLeft, mlx)
        assertEquals("${sc.label} mask right edge jagged at y=$y", firstMaskRight, mrx)

        val lx = (cardLeft - 1..cardLeft + 4).first { x -> rgbDiffAt(x, y) > 6 }
        val rx = (cardRight + 1 downTo cardRight - 4).first { x -> rgbDiffAt(x, y) > 6 }
        assertEquals("${sc.label} left edge jagged at y=$y", firstLeft, lx)
        assertEquals("${sc.label} right edge jagged at y=$y", firstRight, rx)
      }

      // Verify straight bottom edge next to the thumb (x in [cardLeft+12 .. 95])
      val expectedBottomY = (cardBottom + 1 downTo cardBottom - 4).first { y -> rgbDiffAt(cardLeft + 20, y) > 6 }
      for (x in (cardLeft + 12)..95) {
        val by = (cardBottom + 1 downTo cardBottom - 4).first { y -> rgbDiffAt(x, y) > 6 }
        assertEquals("${sc.label} bottom edge next to thumb jagged at x=$x", expectedBottomY, by)
      }
      // Verify thumb stays intact where overlapping bottom center
      assertEquals(110, out[((cardBottom - 10) * w + 120) * 3].toInt() and 0xFF)
      reportLines.add("${sc.label}: PASS")
    }
    assertEquals(6, reportLines.size)
  }

  @Test
  fun `deterministic luminance grain is repeatable, luminance-only, and 40 percent inside ink`() {
    val w = 64
    val h = 64
    val n = w * h
    val orig = ByteArray(n * 3) { 20 }
    val unshaded = ByteArray(n * 3)
    val shaded = ByteArray(n * 3)
    val cardMask = ByteArray(n) { 255.toByte() }
    val handMask = ByteArray(n) { 0 }

    for (y in 0 until h) {
      for (x in 0 until w) {
        val idx = y * w + x
        val p = idx * 3
        val isPaper = x < w / 2
        val v = if (isPaper) 250.toByte() else 40.toByte()
        unshaded[p] = v; unshaded[p + 1] = v; unshaded[p + 2] = v
        val sv = if (isPaper) 200.toByte() else 90.toByte()
        shaded[p] = sv; shaded[p + 1] = sv; shaded[p + 2] = sv
        if (y >= 56 && x < 16) {
          handMask[idx] = 255.toByte()
        }
      }
    }

    val out1 = ByteArray(n * 3)
    val out2 = ByteArray(n * 3)
    AceOfDiamondsProcessor.compositeBboxDeterministicLuminanceGrain(
      orig, unshaded, shaded, cardMask, handMask, out1, w, 0, 0, w - 1, h - 1, noiseSigma = 4.0,
    )
    AceOfDiamondsProcessor.compositeBboxDeterministicLuminanceGrain(
      orig, unshaded, shaded, cardMask, handMask, out2, w, 0, 0, w - 1, h - 1, noiseSigma = 4.0,
    )
    assertArrayEquals(out1, out2)

    val paperDiffs = ArrayList<Double>()
    val inkDiffs = ArrayList<Double>()
    for (y in 0 until 50) {
      for (x in 0 until w) {
        val idx = y * w + x
        val p = idx * 3
        val b = out1[p].toInt() and 0xFF
        val g = out1[p + 1].toInt() and 0xFF
        val r = out1[p + 2].toInt() and 0xFF
        assertEquals(b, g)
        assertEquals(g, r)
        val base = shaded[p].toInt() and 0xFF
        val diff = (b - base).toDouble()
        assertTrue("Grain outlier too large: $diff", abs(diff) <= 12.0)
        if (x < w / 2) paperDiffs.add(diff) else inkDiffs.add(diff)
      }
    }
    val paperStd = sqrt(paperDiffs.map { it * it }.average())
    val inkStd = sqrt(inkDiffs.map { it * it }.average())
    val ratio = inkStd / paperStd
    assertTrue("Expected ink/paper noise ratio ~0.40, got $ratio", ratio in 0.30..0.52)

    val handIdx = (58 * w + 4) * 3
    assertEquals(20, out1[handIdx].toInt() and 0xFF)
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

    val fitted = AceOfDiamondsProcessor.fitRobustQuadraticIllum2D(
      real, mask, w, h, doubleArrayOf(200.0, 200.0, 200.0),
    )
    val u = 50 * 2.0 / (w - 1) - 1.0
    val v = 62 * 2.0 / (h - 1) - 1.0
    val truePaper = (205.0 - 18.0 * u - 10.0 * v - 6.0 * u * u).toInt()
    val recovered = fitted[(62 * w + 50) * 3].toInt() and 0xFF
    assertTrue("Stain leaked into illumination surface: recovered=$recovered vs true=$truePaper", abs(recovered - truePaper) <= 3)

    val sharpSigma = AceOfDiamondsProcessor.computeAdaptiveBlurSigma(edgeSharpness = 0.42, lapNormStd = 0.20)
    val midSigma = AceOfDiamondsProcessor.computeAdaptiveBlurSigma(edgeSharpness = 0.24, lapNormStd = 0.10)
    val blurrySigma = AceOfDiamondsProcessor.computeAdaptiveBlurSigma(edgeSharpness = 0.11, lapNormStd = 0.05)
    assertTrue(sharpSigma < midSigma && midSigma < blurrySigma)
  }

  @Test
  fun `target cards 8D 10H QS load cleanly and pipeline verifies all 52 when OpenCV native is available`() =
    runBlocking {
      val context = ApplicationProvider.getApplicationContext<Context>()
      listOf(
        PlayingCard(Suit.DIAMONDS, Rank.EIGHT),
        PlayingCard(Suit.HEARTS, Rank.TEN),
        PlayingCard(Suit.SPADES, Rank.QUEEN),
      ).forEach { card ->
        val bmp = CardAssetLoader.getCachedCardBitmap(context, card)
        assertTrue("${card.assetFileName} width invalid", bmp.width >= 1000)
        assertTrue("${card.assetFileName} height invalid", bmp.height >= 1400)
      }

      val (sampleBmp, decodeMs) = PipelineVerifier.loadSampleAcePhoto(context)
      try {
        assertTrue(sampleBmp.width > 0 && sampleBmp.height > 0)
        assertTrue(decodeMs >= 1L)

        if (OpenCvInitializer.ensureLoaded()) {
          val report = PipelineVerifier.runAll52Verification(context)
          assertEquals(52, report.results.size)
          val failures =
            report.results
              .filter { !it.passed }
              .joinToString("; ") {
                "${it.card.assetFileName}:ssim=${"%.3f".format(it.ssim)},red=${it.uncoveredOldRedPixels},ms=${it.timings.totalMs}"
              }
          assertEquals("Failed cards: $failures", 52, report.passedCount)
          assertTrue("Max card time ${report.maxCardMs}ms exceeded 3000ms", report.maxCardMs <= 3000L)
        }
      } finally {
        sampleBmp.recycle()
      }
    }
}
