package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.magic.AceOfDiamondsProcessor
import com.example.magic.CardAssetLoader
import com.example.magic.LiveCardAnalyzer
import com.example.magic.MagicPipelineConstants
import com.example.magic.OpenCvInitializer
import com.example.magic.PipelineVerifier
import com.example.model.DetectedCardQuad
import com.example.model.PipelineTimings
import com.example.model.PlayingCard
import com.example.model.ProcessingProgressStage
import com.example.model.Rank
import com.example.model.Suit
import kotlin.math.abs
import kotlin.math.sqrt
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PipelineVerificationTest {

  @Test
  fun `pipeline constants enforce 70 percent width 5x7 ratio and 3s target`() {
    assertEquals(0.70f, MagicPipelineConstants.GUIDE_WIDTH_FRACTION, 1e-4f)
    assertEquals(5f / 7f, DetectedCardQuad.CARD_ASPECT_RATIO, 1e-5f)
    assertEquals(480, MagicPipelineConstants.PREVIEW_ANALYSIS_MAX_DIM)
    assertEquals(1600, MagicPipelineConstants.WORKING_PHOTO_MAX_DIM)
    assertEquals(64, MagicPipelineConstants.ILLUMINATION_MAP_W)
    assertEquals(90, MagicPipelineConstants.ILLUMINATION_MAP_H)
    assertEquals(256, MagicPipelineConstants.HAND_SEGMENTER_MAX_DIM)
    assertEquals(1.0f, MagicPipelineConstants.FINAL_MASK_INSET_PX, 1e-4f)
    assertEquals(2, MagicPipelineConstants.BORDER_INPAINT_RING_PX)
    assertEquals(0.40f, MagicPipelineConstants.GRAIN_INK_SCALE, 1e-4f)
    assertEquals(3000L, MagicPipelineConstants.MAX_PIPELINE_MS)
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
  fun `deterministic luminance grain is repeatable, luminance-only, and 40 percent inside ink`() {
    val w = 64
    val h = 64
    val n = w * h
    val orig = ByteArray(n * 3) { 20 }
    val unshaded = ByteArray(n * 3)
    val shaded = ByteArray(n * 3)
    val cardMask = ByteArray(n) { 255.toByte() }
    val handMask = ByteArray(n) { 0 }

    // Left half = pure paper (255), Right half = dark ink (40)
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
    // Fixed seed determinism
    assertArrayEquals(out1, out2)

    // Check luminance-only noise (zero chroma delta) & 40% ink noise attenuation & opaque hand override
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

    // Covered hand region must match original pixels identically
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
        // Smooth true room gradient
        var expected = (205.0 - 18.0 * u - 10.0 * v - 6.0 * u * u).toInt()
        // Inject a local round stain on the right side (like the user photo smudge)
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
    // At stain center (50, 62), clean polynomial should restore underlying paper (~176) without stain (-34)
    val u = 50 * 2.0 / (w - 1) - 1.0
    val v = 62 * 2.0 / (h - 1) - 1.0
    val truePaper = (205.0 - 18.0 * u - 10.0 * v - 6.0 * u * u).toInt()
    val recovered = fitted[(62 * w + 50) * 3].toInt() and 0xFF
    assertTrue("Stain leaked into illumination surface: recovered=$recovered vs true=$truePaper", abs(recovered - truePaper) <= 3)

    // Continuous adaptive blur sigma check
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
