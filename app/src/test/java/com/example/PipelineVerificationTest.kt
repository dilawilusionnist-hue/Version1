package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.magic.AceOfDiamondsProcessor
import com.example.magic.LiveCardAnalyzer
import com.example.magic.MagicPipelineConstants
import com.example.magic.OpenCvInitializer
import com.example.magic.PipelineVerifier
import com.example.model.DetectedCardQuad
import com.example.model.PipelineTimings
import com.example.model.ProcessingProgressStage
import kotlinx.coroutines.runBlocking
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
  fun `pipeline constants enforce 70 percent width 5x7 ratio and speed resolutions`() {
    assertEquals(0.70f, MagicPipelineConstants.GUIDE_WIDTH_FRACTION, 1e-4f)
    assertEquals(5f / 7f, DetectedCardQuad.CARD_ASPECT_RATIO, 1e-5f)
    assertEquals(480, MagicPipelineConstants.PREVIEW_ANALYSIS_MAX_DIM)
    assertEquals(1600, MagicPipelineConstants.WORKING_PHOTO_MAX_DIM)
    assertEquals(64, MagicPipelineConstants.ILLUMINATION_MAP_W)
    assertEquals(90, MagicPipelineConstants.ILLUMINATION_MAP_H)
    assertEquals(256, MagicPipelineConstants.HAND_SEGMENTER_MAX_DIM)
    assertEquals(0.90f, MagicPipelineConstants.MIN_CARD_SIZE_RATIO, 1e-4f)
    assertEquals(1.05f, MagicPipelineConstants.MAX_CARD_SIZE_RATIO, 1e-4f)
    assertEquals(10f, MagicPipelineConstants.MAX_TILT_DEGREES, 1e-4f)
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
  fun `verify full replacement pipeline on all 52 cards when OpenCV native is available`() =
    runBlocking {
      val context = ApplicationProvider.getApplicationContext<Context>()
      val (sampleBmp, decodeMs) = PipelineVerifier.loadSampleAcePhoto(context)
      try {
        assertTrue(sampleBmp.width > 0 && sampleBmp.height > 0)
        assertTrue(decodeMs >= 1L)

        // OpenCV JNI is Android-targeted; skip native execution cleanly only if JVM lacks Android .so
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
          assertTrue("Max card time ${report.maxCardMs}ms exceeded 5000ms", report.maxCardMs <= 5000L)
        }
      } finally {
        sampleBmp.recycle()
      }
    }
}
