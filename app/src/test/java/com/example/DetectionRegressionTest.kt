package com.example

import android.content.Context
import android.graphics.BitmapFactory
import androidx.test.core.app.ApplicationProvider
import com.example.data.MagicRepository
import com.example.magic.BlankCardProcessor
import com.example.magic.DetectionMode
import com.example.magic.LiveCardAnalyzer
import com.example.magic.LiveCardAnalyzer.LiveHint
import com.example.magic.OpenCvInitializer
import com.example.magic.PipelineVerifier
import com.example.model.DetectedCardQuad
import com.example.model.PointF2D
import com.example.viewmodel.MagicViewModel
import java.io.File
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Regression test suite verifying that all four real-world blank-card scenarios that previously
 * regressed since v1.0.25 (clean blank card, thumb on bottom edge, tilted card, and pinkish/warm
 * lighting) pass in BOTH Classic (default) and Enhanced modes without Enhanced soft hints ever
 * blocking Ready/capture, while genuinely dark scenes, saturated backs, and printed cards fail.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DetectionRegressionTest {

  private fun generateBlankCardPatch(): ByteArray {
    val fw = 140
    val fh = 196
    val buf = ByteArray(fw * fh * 3)
    for (y in 0 until fh) {
      for (x in 0 until fw) {
        val v = (220 - (y * 14 / fh)).coerceIn(0, 255).toByte()
        val p = (y * fw + x) * 3
        buf[p] = v
        buf[p + 1] = v
        buf[p + 2] = v
      }
    }
    return buf
  }

  private fun generateThumbOnBottomEdgePatch(): ByteArray {
    val fw = 140
    val fh = 196
    val buf = ByteArray(fw * fh * 3)
    for (y in 0 until fh) {
      for (x in 0 until fw) {
        val p = (y * fw + x) * 3
        val inThumb = y >= (fh * 0.72f) && x in (fw * 0.28f).toInt()..(fw * 0.72f).toInt()
        if (inThumb) {
          // Natural skin color BGR
          buf[p] = 104.toByte()
          buf[p + 1] = 138.toByte()
          buf[p + 2] = 192.toByte()
        } else {
          // Soft thumb shadow ramp just above thumb
          val dy = (fh * 0.72f - y).coerceAtLeast(0f)
          val shadowDrop = if (y >= fh * 0.50f) ((45f * (1f - (dy / (fh * 0.24f)).coerceIn(0f, 1f)))).toInt() else 0
          val l = (218 - shadowDrop - (y * 12 / fh)).coerceIn(110, 255).toByte()
          buf[p] = l
          buf[p + 1] = l
          buf[p + 2] = l
        }
      }
    }
    return buf
  }

  private fun generateTiltedShadingPatch(): ByteArray {
    val fw = 140
    val fh = 196
    val buf = ByteArray(fw * fh * 3)
    for (y in 0 until fh) {
      for (x in 0 until fw) {
        val l = (232 - (x * 38 / fw) - (y * 28 / fh)).coerceIn(120, 255).toByte()
        val p = (y * fw + x) * 3
        buf[p] = l
        buf[p + 1] = l
        buf[p + 2] = l
      }
    }
    return buf
  }

  private fun generatePinkishLightPatch(): ByteArray {
    val fw = 140
    val fh = 196
    val buf = ByteArray(fw * fh * 3)
    for (y in 0 until fh) {
      for (x in 0 until fw) {
        val p = (y * fw + x) * 3
        val shade = (y * 16 / fh)
        // Warm pinkish indoor light (R significantly higher than G & B, spread ~48 > old 32 cutoff)
        buf[p] = (178 - shade).coerceIn(0, 255).toByte()
        buf[p + 1] = (184 - shade).coerceIn(0, 255).toByte()
        buf[p + 2] = (228 - shade).coerceIn(0, 255).toByte()
      }
    }
    return buf
  }

  @Test
  fun `classic and enhanced both accept clean blank, thumb on bottom edge, tilted shading, and pinkish light`() {
    val fw = 140
    val fh = 196
    val cases =
      listOf(
        "clean blank card" to generateBlankCardPatch(),
        "blank card with thumb on bottom edge" to generateThumbOnBottomEdgePatch(),
        "tilted blank card shading" to generateTiltedShadingPatch(),
        "pinkish warm indoor light" to generatePinkishLightPatch(),
      )

    for (mode in listOf(DetectionMode.CLASSIC, DetectionMode.ENHANCED)) {
      for ((label, patch) in cases) {
        val res = LiveCardAnalyzer.evaluateBlankWhiteFaceBgr(patch, fw, fh, mode = mode)
        assertTrue(
          "Mode=${mode.label} rejected valid '$label': stage=${res.failingStage}, reason=${res.failureReason}, luma=${res.meanWhiteLuma}, ink=${res.inkRatio}, chroma=${res.medianChromaSpread}",
          res.isBlankWhiteCard,
        )
        assertNull("Accepted blank card must have null failingStage in $mode ($label)", res.failingStage)
      }
    }
  }

  @Test
  fun `tilted 15 degree quad and gentle perspective pass Classic and Enhanced geometry validation`() {
    val guide =
      DetectedCardQuad(
        PointF2D(100f, 100f),
        PointF2D(450f, 100f),
        PointF2D(450f, 590f),
        PointF2D(100f, 590f),
      )

    val cx = 275f
    val cy = 345f
    val angleRad = Math.toRadians(15.0)
    val c = cos(angleRad).toFloat()
    val s = sin(angleRad).toFloat()
    fun rot(pt: PointF2D): PointF2D {
      val dx = pt.x - cx
      val dy = pt.y - cy
      return PointF2D(cx + dx * c - dy * s, cy + dx * s + dy * c)
    }

    val tiltedQuad =
      DetectedCardQuad(
        topLeft = rot(guide.topLeft),
        topRight = rot(guide.topRight),
        bottomRight = PointF2D(rot(guide.bottomRight).x - 8f, rot(guide.bottomRight).y),
        bottomLeft = PointF2D(rot(guide.bottomLeft).x + 8f, rot(guide.bottomLeft).y),
      )

    for (mode in listOf(DetectionMode.CLASSIC, DetectionMode.ENHANCED)) {
      assertTrue(
        "Mode=${mode.label} must accept 15 deg tilted blank card quad",
        BlankCardProcessor.validateQuadGeometryAgainstGuide(tiltedQuad, guide, mode),
      )
    }
  }

  @Test
  fun `printed cards, dark surfaces, and saturated backs remain rejected in Classic and Enhanced`() {
    val fw = 140
    val fh = 196
    val total = fw * fh

    // 1. Printed card with black indices & dark pips
    val printed = generateBlankCardPatch()
    for (y in 20 until 140) {
      for (x in 22 until 118) {
        if (((x / 10) + (y / 12)) % 2 == 0) {
          val p = (y * fw + x) * 3
          printed[p] = 24
          printed[p + 1] = 24
          printed[p + 2] = 24
        }
      }
    }
    // 2. Dark gray surface
    val dark = ByteArray(total * 3) { 60.toByte() }
    // 3. Saturated blue card back
    val blueBack = ByteArray(total * 3)
    for (i in 0 until total) {
      blueBack[i * 3] = 190.toByte()
      blueBack[i * 3 + 1] = 85.toByte()
      blueBack[i * 3 + 2] = 35.toByte()
    }

    for (mode in listOf(DetectionMode.CLASSIC, DetectionMode.ENHANCED)) {
      assertFalse(LiveCardAnalyzer.evaluateBlankWhiteFaceBgr(printed, fw, fh, mode = mode).isBlankWhiteCard)
      assertFalse(LiveCardAnalyzer.evaluateBlankWhiteFaceBgr(dark, fw, fh, mode = mode).isBlankWhiteCard)
      assertFalse(LiveCardAnalyzer.evaluateBlankWhiteFaceBgr(blueBack, fw, fh, mode = mode).isBlankWhiteCard)
    }
  }

  @Test
  fun `detectionMode defaults to CLASSIC, persists in DataStore, and updates ViewModel`(): Unit =
    runBlocking {
      val context = ApplicationProvider.getApplicationContext<Context>()
      val repo = MagicRepository(context)
      assertEquals(DetectionMode.CLASSIC, repo.detectionMode.first())

      val vm = MagicViewModel(ApplicationProvider.getApplicationContext())
      assertEquals(DetectionMode.CLASSIC, vm.detectionMode.value)

      repo.setDetectionMode(DetectionMode.ENHANCED)
      assertEquals(DetectionMode.ENHANCED, repo.detectionMode.first())

      repo.setDetectionMode(DetectionMode.CLASSIC)
      assertEquals(DetectionMode.CLASSIC, repo.detectionMode.first())
    }

  @Test
  fun `full live preview and capture pipeline accept synthetic and bundled blank, thumb, tilted, and pinkish samples`() {
    if (!OpenCvInitializer.ensureLoaded()) return

    val context = ApplicationProvider.getApplicationContext<Context>()
    val imgW = 360
    val imgH = 480
    val viewW = 1080f
    val viewH = 1920f
    val frameW = viewW * 0.70f
    val frameH = frameW / (5f / 7f)

    // Render synthetic preview scenes (card inside guide box)
    fun buildSceneMat(
      bgB: Int = 36,
      bgG: Int = 40,
      bgR: Int = 46,
      cardB: Int = 225,
      cardG: Int = 225,
      cardR: Int = 225,
      withThumb: Boolean = false,
      tiltDeg: Double = 0.0,
    ): Mat {
      val mat = Mat(imgH, imgW, CvType.CV_8UC3)
      val data = ByteArray(imgW * imgH * 3)
      val fillScale = maxOf(viewW / imgW, viewH / imgH)
      val zw = frameW / fillScale
      val zh = frameH / fillScale
      val cx = imgW * 0.5
      val cy = imgH * 0.5
      val rad = Math.toRadians(-tiltDeg)
      val cosA = cos(rad)
      val sinA = sin(rad)
      val halfW = zw * 0.48
      val halfH = zh * 0.48

      for (y in 0 until imgH) {
        for (x in 0 until imgW) {
          val dx = x - cx
          val dy = y - cy
          val rx = dx * cosA - dy * sinA
          val ry = dx * sinA + dy * cosA
          val p = (y * imgW + x) * 3
          val inCard = rx in -halfW..halfW && ry in -halfH..halfH
          val inThumb =
            withThumb &&
              (x - cx) in (-zw * 0.14)..(zw * 0.14) &&
              y >= (cy + zh * 0.30).roundToInt() &&
              y <= (cy + zh * 0.62).roundToInt()

          if (inThumb) {
            data[p] = 104.toByte()
            data[p + 1] = 138.toByte()
            data[p + 2] = 192.toByte()
          } else if (inCard) {
            data[p] = cardB.toByte()
            data[p + 1] = cardG.toByte()
            data[p + 2] = cardR.toByte()
          } else {
            data[p] = bgB.toByte()
            data[p + 1] = bgG.toByte()
            data[p + 2] = bgR.toByte()
          }
        }
      }
      mat.put(0, 0, data)
      return mat
    }

    val scenarios =
      listOf(
        "clean blank card" to buildSceneMat(),
        "thumb on bottom edge" to buildSceneMat(withThumb = true),
        "tilted 14 deg card" to buildSceneMat(tiltDeg = 14.0),
        "pinkish indoor light" to buildSceneMat(bgB = 40, bgG = 38, bgR = 56, cardB = 182, cardG = 186, cardR = 228),
      )

    try {
      for ((label, sceneMat) in scenarios) {
        val classicRes =
          LiveCardAnalyzer.analyzeUprightBgrMatWithQuad(
            bgr = sceneMat,
            viewWidth = viewW,
            viewHeight = viewH,
            frameWidth = frameW,
            frameHeight = frameH,
            mode = DetectionMode.CLASSIC,
          )
        assertEquals(
          "Classic live analyzer failed on '$label' (gate=${classicRes.debugInfo.failingGate})",
          LiveHint.READY,
          classicRes.hint,
        )
        assertNull("Classic must not emit Enhanced soft hints", classicRes.softHint)
        assertEquals(4, classicRes.debugInfo.cornersFound)

        val enhancedRes =
          LiveCardAnalyzer.analyzeUprightBgrMatWithQuad(
            bgr = sceneMat,
            viewWidth = viewW,
            viewHeight = viewH,
            frameWidth = frameW,
            frameHeight = frameH,
            mode = DetectionMode.ENHANCED,
          )
        assertEquals(
          "Enhanced mode MUST NOT block READY / green state on '$label' (gate=${enhancedRes.debugInfo.failingGate})",
          LiveHint.READY,
          enhancedRes.hint,
        )
      }

      // Check bundled sample photo & test_samples if present on workspace
      val (sampleBmp, _) = PipelineVerifier.loadSampleBlankCardPhoto(context)
      try {
        val guideQuad =
          DetectedCardQuad(
            PointF2D(0.15f, 0.21f),
            PointF2D(0.85f, 0.21f),
            PointF2D(0.85f, 0.79f),
            PointF2D(0.15f, 0.79f),
          )
        val classicLocate = BlankCardProcessor.locateAndVerifyDetailed(sampleBmp, guideQuad, mode = DetectionMode.CLASSIC)
        assertNotNull("Classic capture detection failed on bundled sample: ${classicLocate.failingStage}", classicLocate.target)
        val enhancedLocate = BlankCardProcessor.locateAndVerifyDetailed(sampleBmp, guideQuad, mode = DetectionMode.ENHANCED)
        assertNotNull("Enhanced capture detection failed on bundled sample: ${enhancedLocate.failingStage}", enhancedLocate.target)
      } finally {
        sampleBmp.recycle()
      }

      listOf(
        "test_samples/sample_thumb_dark_bg.jpg",
        "../test_samples/sample_thumb_dark_bg.jpg",
      ).map(::File).firstOrNull { it.exists() }?.let { sampleFile ->
        BitmapFactory.decodeFile(sampleFile.absolutePath)?.let { thumbBmp ->
          try {
            val guideQuad =
              DetectedCardQuad(
                PointF2D(0.15f, 0.21f),
                PointF2D(0.85f, 0.21f),
                PointF2D(0.85f, 0.79f),
                PointF2D(0.15f, 0.79f),
              )
            val classicThumb = BlankCardProcessor.locateAndVerifyDetailed(thumbBmp, guideQuad, mode = DetectionMode.CLASSIC)
            assertNotNull("Classic failed on ${sampleFile.name}: ${classicThumb.failingStage}", classicThumb.target)
            val enhancedThumb = BlankCardProcessor.locateAndVerifyDetailed(thumbBmp, guideQuad, mode = DetectionMode.ENHANCED)
            assertNotNull("Enhanced failed on ${sampleFile.name}: ${enhancedThumb.failingStage}", enhancedThumb.target)
          } finally {
            thumbBmp.recycle()
          }
        }
      }
    } finally {
      scenarios.forEach { it.second.release() }
    }
  }
}
