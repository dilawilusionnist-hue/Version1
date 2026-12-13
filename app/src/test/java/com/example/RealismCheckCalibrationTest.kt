package com.example

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.example.data.MagicRepository
import com.example.magic.BlankCardProcessor
import com.example.magic.CardRenderMode
import com.example.magic.DebugPackManager
import com.example.magic.DetectionMode
import com.example.magic.JokerCardProcessor
import com.example.magic.JokerReferenceDetector
import com.example.magic.JokerReferenceManager
import com.example.magic.MagicPipelineConstants
import com.example.magic.OpenCvInitializer
import com.example.magic.RealismCheckId
import com.example.magic.RealismCheckItem
import com.example.magic.RealismEvaluator
import com.example.magic.RealismReport
import com.example.magic.RealismVerdict
import com.example.magic.RealismZoneCrop
import com.example.magic.InspectZoneType
import com.example.magic.UnifiedCardPipeline
import com.example.model.DetectedCardQuad
import com.example.model.GalleryPhoto
import com.example.model.GuideBoxNormalized
import com.example.model.PipelineTimings
import com.example.model.PlayingCard
import com.example.model.PointF2D
import com.example.model.Rank
import com.example.model.Suit
import com.example.model.VerifiedCardTarget
import com.example.ui.screens.ResultScreen
import com.example.ui.theme.ArcanaTheme
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RealismCheckCalibrationTest {

  @get:Rule val composeTestRule = createComposeRule()

  private fun resolveDir(rel: String): File? =
    listOf(File(rel), File("../$rel")).firstOrNull { it.exists() && it.isDirectory }

  private fun guideQuadDefault(): DetectedCardQuad =
    DetectedCardQuad(
      topLeft = PointF2D(0.15f, 0.21f),
      topRight = PointF2D(0.85f, 0.21f),
      bottomRight = PointF2D(0.85f, 0.79f),
      bottomLeft = PointF2D(0.15f, 0.79f),
    )

  /**
   * Builds a clean synthetic tabletop blank-card scene with warm textured background and a crisp
   * foreground thumb overlapping the bottom card border — deterministic for known-bad defect injection.
   */
  private fun createSyntheticHandCardPhoto(w: Int = 540, h: Int = 720): Pair<Bitmap, DetectedCardQuad> {
    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    val px = IntArray(w * h)
    val cardL = (w * 0.20f).roundToInt()
    val cardT = (h * 0.16f).roundToInt()
    val cardR = (w * 0.80f).roundToInt()
    val cardB = (h * 0.78f).roundToInt()
    val thumbCx = w * 0.52f
    val thumbCy = cardB + 8f
    val thumbRx = w * 0.085f
    val thumbRy = h * 0.145f

    for (y in 0 until h) {
      for (x in 0 until w) {
        val pattern = ((x * 7 + y * 13) and 15) - 8
        val bgR = (52 + pattern).coerceIn(20, 90)
        val bgG = (44 + pattern).coerceIn(20, 80)
        val bgB = (40 + pattern).coerceIn(20, 75)
        var c = Color.rgb(bgR, bgG, bgB)
        if (x in cardL..cardR && y in cardT..cardB) {
          val paperNoise = (((x * 73856093) xor (y * 19349663)) and 3) - 1
          val pr = 228 + paperNoise
          val pg = 224 + paperNoise
          val pb = 218 + paperNoise
          val onEdge = x == cardL || x == cardR || y == cardT || y == cardB
          c = if (onEdge) Color.rgb((pr + bgR) / 2, (pg + bgG) / 2, (pb + bgB) / 2) else Color.rgb(pr, pg, pb)
        }
        val dx = (x - thumbCx) / thumbRx
        val dy = (y - thumbCy) / thumbRy
        if (dx * dx + dy * dy <= 1.0f && y >= cardB - (h * 0.09f)) {
          val skinShade = ((x + y) and 3) - 1
          c = Color.rgb(198 + skinShade, 138 + skinShade, 108 + skinShade)
        }
        px[y * w + x] = c
      }
    }
    bmp.setPixels(px, 0, w, 0, 0, w, h)
    val quad =
      DetectedCardQuad(
        topLeft = PointF2D(cardL.toFloat() / w, cardT.toFloat() / h),
        topRight = PointF2D(cardR.toFloat() / w, cardT.toFloat() / h),
        bottomRight = PointF2D(cardR.toFloat() / w, cardB.toFloat() / h),
        bottomLeft = PointF2D(cardL.toFloat() / w, cardB.toFloat() / h),
      )
    return bmp to quad
  }

  @Test
  fun `all 52 cards in Blank and Joker modes score GREEN 95+ and verify debug pack outputs`(): Unit =
    runBlocking {
      OpenCvInitializer.ensureLoaded()
      val context = ApplicationProvider.getApplicationContext<Context>()
      val repo = MagicRepository(context)

      val blankDir = resolveDir("test_samples/blank")
      val jokerDir = resolveDir("test_samples/joker")
      assertNotNull("Missing test_samples/blank directory", blankDir)
      assertNotNull("Missing test_samples/joker directory", jokerDir)

      val blankFile = blankDir!!.listFiles { f -> f.isFile && f.extension.lowercase() in setOf("jpg", "jpeg", "png") }
        ?.sortedBy { it.name }
        ?.firstOrNull()
      val jokerFile = jokerDir!!.listFiles { f -> f.isFile && f.extension.lowercase() in setOf("jpg", "jpeg", "png") }
        ?.sortedBy { it.name }
        ?.firstOrNull()
      assertNotNull(blankFile)
      assertNotNull(jokerFile)

      val blankDecoded = repo.decodeFileToScaledBitmap(blankFile!!, MagicPipelineConstants.WORKING_PHOTO_MAX_DIM)
      val jokerDecoded = repo.decodeFileToScaledBitmap(jokerFile!!, MagicPipelineConstants.WORKING_PHOTO_MAX_DIM)
      val blankBmp = blankDecoded.bitmap!!
      val jokerBmp = jokerDecoded.bitmap!!

      try {
        val blankTarget =
          BlankCardProcessor.locateAndVerifyDetailed(
            source = blankBmp,
            guideQuad = guideQuadDefault(),
            mode = DetectionMode.CLASSIC,
          ).target
        assertNotNull("Blank card detection failed on ${blankFile.name}", blankTarget)

        JokerReferenceManager.ensureReady(context)
        val jokerDetector = JokerReferenceDetector()
        val jokerLive = jokerDetector.analyzePreviewFrame(context, jokerBmp, GuideBoxNormalized())
        val jokerTarget =
          JokerCardProcessor.locateAndVerify(
            context = context,
            source = jokerBmp,
            previewQuad = jokerLive.smoothedQuad,
          ).target
        assertNotNull("Joker card detection failed on ${jokerFile.name}", jokerTarget)

        val packRoot = File(context.filesDir, "debug_pack")
        packRoot.deleteRecursively()

        val blankScores = ArrayList<Int>(52)
        val blankTimes = ArrayList<Long>(52)
        val blankFailures = ArrayList<String>()

        for ((idx, card) in PlayingCard.ALL_52.withIndex()) {
          val out =
            BlankCardProcessor.renderPrintedCard(
              context = context,
              source = blankBmp,
              target = blankTarget!!,
              chosenCard = card,
              decodeMs = 10L,
              recordDebugPack = (idx == 0),
            )
          val rep = out.realismReport
          assertNotNull("Missing RealismReport for Blank ${card.assetFileName}", rep)
          blankScores.add(rep!!.score)
          blankTimes.add(rep.checkMs)
          if (rep.score < 95 || rep.verdict != RealismVerdict.GREEN) {
            blankFailures.add("${card.assetFileName}=${rep.score}(${rep.verdict}): ${rep.failureSummary}")
          }
          if (!out.resultBitmap.isRecycled) out.resultBitmap.recycle()
        }

        val jokerScores = ArrayList<Int>(52)
        val jokerTimes = ArrayList<Long>(52)
        val jokerFailures = ArrayList<String>()

        for ((idx, card) in PlayingCard.ALL_52.withIndex()) {
          val out =
            JokerCardProcessor.renderPrintedCard(
              context = context,
              source = jokerBmp,
              target = jokerTarget!!,
              chosenCard = card,
              decodeMs = 10L,
              recordDebugPack = (idx == 0),
            )
          val rep = out.realismReport
          assertNotNull("Missing RealismReport for Joker ${card.assetFileName}", rep)
          jokerScores.add(rep!!.score)
          jokerTimes.add(rep.checkMs)
          if (rep.score < 95 || rep.verdict != RealismVerdict.GREEN) {
            jokerFailures.add("${card.assetFileName}=${rep.score}(${rep.verdict}): ${rep.failureSummary}")
          }
          if (!out.resultBitmap.isRecycled) out.resultBitmap.recycle()
        }

        println(
          "[CALIBRATION-52-BLANK] min=${blankScores.minOrNull()} avg=${"%.1f".format(blankScores.average())} " +
            "avgCheckMs=${"%.1f".format(blankTimes.average())} maxCheckMs=${blankTimes.maxOrNull()}",
        )
        println(
          "[CALIBRATION-52-JOKER] min=${jokerScores.minOrNull()} avg=${"%.1f".format(jokerScores.average())} " +
            "avgCheckMs=${"%.1f".format(jokerTimes.average())} maxCheckMs=${jokerTimes.maxOrNull()}",
        )

        assertTrue("Blank 52-card calibration failures: $blankFailures", blankFailures.isEmpty())
        assertTrue("Joker 52-card calibration failures: $jokerFailures", jokerFailures.isEmpty())

        // Verify average Realism Check latency budget (< 300ms target)
        assertTrue("Blank avg checkMs=${blankTimes.average()} exceeded 300ms", blankTimes.average() <= 300.0)
        assertTrue("Joker avg checkMs=${jokerTimes.average()} exceeded 300ms", jokerTimes.average() <= 300.0)

        // Verify DebugPack artifacts from Realism Check (heatmap, 6x 3x-crops, metrics.json block)
        val shots = DebugPackManager.listShotDirs(context)
        assertTrue("Expected at least 2 recorded debug shots", shots.size >= 2)
        val latestShot = shots.first()
        assertTrue("Expected realism_heatmap.png in debug pack", File(latestShot, "realism_heatmap.png").exists())
        val metricsJson = File(latestShot, "metrics.json").readText()
        assertTrue("Expected \"realism\" block in metrics.json", metricsJson.contains("\"realism\""))
        for (zone in InspectZoneType.entries) {
          val tag = zone.name.lowercase()
          assertTrue("Missing gen crop for $tag", File(latestShot, "crop_${tag}_gen.png").exists())
          assertTrue("Missing orig crop for $tag", File(latestShot, "crop_${tag}_orig.png").exists())
        }
        packRoot.deleteRecursively()
      } finally {
        if (!blankBmp.isRecycled) blankBmp.recycle()
        if (!jokerBmp.isRecycled) jokerBmp.recycle()
      }
    }

  @Test
  fun `five known-bad synthetic defect photos always score RED below 85 with specific failure reasons`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val (origBmp, quad) = createSyntheticHandCardPhoto()
    val roi = BlankCardProcessor.computeRoiBounds(origBmp.width, origBmp.height, quad)

    try {
      val cleanOutcome =
        UnifiedCardPipeline.render(
          context = context,
          source = origBmp,
          quad = quad,
          realRefQuad = quad,
          chosenCard = PlayingCard(Suit.SPADES, Rank.ACE),
          mode = CardRenderMode.BLANK,
          recordDebugPack = false,
        )
      val cleanGen = cleanOutcome.resultBitmap ?: cleanOutcome.candidateBitmapForDebug
      assertNotNull("Expected clean baseline render", cleanGen)
      val cleanRep = cleanOutcome.realismReport!!
      assertTrue("Clean baseline must be GREEN >= 95 (was ${cleanRep.score}: ${cleanRep.failureSummary})", cleanRep.score >= 95)

      val w = origBmp.width
      val h = origBmp.height
      val cardL = (quad.topLeft.x * w).roundToInt()
      val cardT = (quad.topLeft.y * h).roundToInt()
      val cardR = (quad.bottomRight.x * w).roundToInt()
      val cardB = (quad.bottomRight.y * h).roundToInt()

      // Build known finger core mask matching synthetic thumb so Defect 4 targets exact finger overlap
      val handMaskRoi = ByteArray(roi.width() * roi.height())
      val thumbCx = w * 0.52f
      val thumbCy = cardB + 8f
      val thumbRx = w * 0.085f
      val thumbRy = h * 0.145f
      for (ry in 0 until roi.height()) {
        val y = roi.top + ry
        for (rx in 0 until roi.width()) {
          val x = roi.left + rx
          val dx = (x - thumbCx) / thumbRx
          val dy = (y - thumbCy) / thumbRy
          if (dx * dx + dy * dy <= 1.0f && y >= cardB - (h * 0.09f)) {
            handMaskRoi[ry * roi.width() + rx] = 255.toByte()
          }
        }
      }

      // 1) Ragged outline / dark background notches inside card outline (Check C / Check B)
      val bad1 = cleanGen!!.copy(Bitmap.Config.ARGB_8888, true)
      for (y in (cardT + 14) until (cardT + 54)) {
        for (x in (cardL + 10) until (cardL + 60)) {
          bad1.setPixel(x, y, Color.rgb(36, 30, 28))
        }
      }
      val rep1 =
        RealismEvaluator.evaluateFullRes(
          context = context,
          original = origBmp,
          generated = bad1,
          quad = quad,
          chosenCard = PlayingCard(Suit.SPADES, Rank.ACE),
          mode = CardRenderMode.BLANK,
          roiRect = roi,
          handMaskRoi = handMaskRoi,
        )
      println("[DEFECT-1] ragged_outline score=${rep1.score} verdict=${rep1.verdict} summary=${rep1.failureSummary}")
      assertTrue("Defect 1 (ragged outline) must score RED < 85, got ${rep1.score}", rep1.score < 85 && rep1.verdict == RealismVerdict.RED)
      bad1.recycle()

      // 2) Two-cards double edge / oversized ghost rectangle behind face (Check A / Check B)
      val bad2 = cleanGen.copy(Bitmap.Config.ARGB_8888, true)
      for (y in (cardT - 12) until (cardB + 10)) {
        for (x in (cardL - 12) until (cardR + 12)) {
          if (x < cardL - 2 || x > cardR + 2 || y < cardT - 2) {
            bad2.setPixel(x.coerceIn(0, w - 1), y.coerceIn(0, h - 1), Color.rgb(240, 240, 242))
          }
        }
      }
      val oversizedQuad =
        DetectedCardQuad(
          topLeft = PointF2D((cardL - 12).toFloat() / w, (cardT - 12).toFloat() / h),
          topRight = PointF2D((cardR + 12).toFloat() / w, (cardT - 12).toFloat() / h),
          bottomRight = PointF2D((cardR + 12).toFloat() / w, (cardB + 6).toFloat() / h),
          bottomLeft = PointF2D((cardL - 12).toFloat() / w, (cardB + 6).toFloat() / h),
        )
      val rep2 =
        RealismEvaluator.evaluateFullRes(
          context = context,
          original = origBmp,
          generated = bad2,
          quad = oversizedQuad,
          realRefQuad = quad,
          chosenCard = PlayingCard(Suit.SPADES, Rank.ACE),
          mode = CardRenderMode.BLANK,
          roiRect = roi,
          handMaskRoi = handMaskRoi,
        )
      println("[DEFECT-2] two_cards_ghost score=${rep2.score} verdict=${rep2.verdict} summary=${rep2.failureSummary}")
      assertTrue("Defect 2 (two-cards double edge) must score RED < 85, got ${rep2.score}", rep2.score < 85 && rep2.verdict == RealismVerdict.RED)
      bad2.recycle()

      // 3) Cut pips & missing face/indices (Check D)
      val bad3 = cleanGen.copy(Bitmap.Config.ARGB_8888, true)
      for (y in (cardT + 12) until (cardB - 60)) {
        for (x in (cardL + 12) until (cardR - 12)) {
          bad3.setPixel(x, y, Color.rgb(228, 224, 218))
        }
      }
      val rep3 =
        RealismEvaluator.evaluateFullRes(
          context = context,
          original = origBmp,
          generated = bad3,
          quad = quad,
          chosenCard = PlayingCard(Suit.SPADES, Rank.ACE),
          mode = CardRenderMode.BLANK,
          roiRect = roi,
          handMaskRoi = handMaskRoi,
        )
      println("[DEFECT-3] cut_pips score=${rep3.score} verdict=${rep3.verdict} summary=${rep3.failureSummary}")
      assertTrue("Defect 3 (missing pips/indices) must score RED < 85, got ${rep3.score}", rep3.score < 85 && rep3.verdict == RealismVerdict.RED)
      assertFalse("Defect 3 must fail Check D", rep3.checks.first { it.id == RealismCheckId.FACE_COMPLETE }.passed)
      bad3.recycle()

      // 4) Damaged overlapping finger pixels inside hand core (Check I)
      val bad4 = cleanGen.copy(Bitmap.Config.ARGB_8888, true)
      for (ry in 0 until roi.height()) {
        val y = roi.top + ry
        for (rx in 0 until roi.width()) {
          val x = roi.left + rx
          if ((handMaskRoi[ry * roi.width() + rx].toInt() and 0xFF) == 255) {
            bad4.setPixel(x, y, Color.rgb(245, 245, 245))
          }
        }
      }
      val rep4 =
        RealismEvaluator.evaluateFullRes(
          context = context,
          original = origBmp,
          generated = bad4,
          quad = quad,
          chosenCard = PlayingCard(Suit.SPADES, Rank.ACE),
          mode = CardRenderMode.BLANK,
          roiRect = roi,
          handMaskRoi = handMaskRoi,
        )
      println("[DEFECT-4] damaged_finger score=${rep4.score} verdict=${rep4.verdict} summary=${rep4.failureSummary}")
      assertTrue("Defect 4 (damaged finger) must score RED < 85, got ${rep4.score}", rep4.score < 85 && rep4.verdict == RealismVerdict.RED)
      assertFalse("Defect 4 must fail Check I", rep4.checks.first { it.id == RealismCheckId.FINGERS }.passed)
      bad4.recycle()

      // 5) Whiter/bluer color mismatch + outside bleed (Check F + Check A)
      val bad5 = cleanGen.copy(Bitmap.Config.ARGB_8888, true)
      for (y in (cardT - 18) until (cardB + 14)) {
        for (x in (cardL - 18) until (cardR + 18)) {
          val cx = x.coerceIn(0, w - 1)
          val cy = y.coerceIn(0, h - 1)
          val rx = cx - roi.left
          val ry = cy - roi.top
          val inHand = rx in 0 until roi.width() && ry in 0 until roi.height() && (handMaskRoi[ry * roi.width() + rx].toInt() and 0xFF) > 0
          if (!inHand) {
            if (x in cardL..cardR && y in cardT..cardB) {
              val cur = bad5.getPixel(cx, cy)
              // Paint neutral paper bright cold blue-white
              if (Color.red(cur) > 150) bad5.setPixel(cx, cy, Color.rgb(222, 238, 255))
            } else {
              bad5.setPixel(cx, cy, Color.rgb(120, 130, 150))
            }
          }
        }
      }
      val rep5 =
        RealismEvaluator.evaluateFullRes(
          context = context,
          original = origBmp,
          generated = bad5,
          quad = quad,
          chosenCard = PlayingCard(Suit.SPADES, Rank.ACE),
          mode = CardRenderMode.BLANK,
          roiRect = roi,
          handMaskRoi = handMaskRoi,
        )
      println("[DEFECT-5] blue_white_mismatch score=${rep5.score} verdict=${rep5.verdict} summary=${rep5.failureSummary}")
      assertTrue("Defect 5 (color mismatch + bleed) must score RED < 85, got ${rep5.score}", rep5.score < 85 && rep5.verdict == RealismVerdict.RED)
      assertFalse("Defect 5 must fail Check F", rep5.checks.first { it.id == RealismCheckId.COLOR_AND_LIGHT }.passed)
      bad5.recycle()

      if (!cleanGen.isRecycled) cleanGen.recycle()
    } finally {
      origBmp.recycle()
    }
  }

  @Test
  fun `rank-aware court card completeness and finger boundary-only defects behave strictly`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val (origBmp, quad) = createSyntheticHandCardPhoto()
    val roi = BlankCardProcessor.computeRoiBounds(origBmp.width, origBmp.height, quad)

    try {
      val queen = PlayingCard(Suit.SPADES, Rank.QUEEN)
      val cleanOut =
        UnifiedCardPipeline.render(
          context = context,
          source = origBmp,
          quad = quad,
          realRefQuad = quad,
          chosenCard = queen,
          mode = CardRenderMode.BLANK,
          recordDebugPack = false,
        )
      val cleanGen = cleanOut.resultBitmap ?: cleanOut.candidateBitmapForDebug
      assertNotNull("Expected clean Queen render", cleanGen)
      val cleanRep = cleanOut.realismReport!!
      assertTrue("Queen baseline must pass GREEN >= 95 (was ${cleanRep.score}: ${cleanRep.failureSummary})", cleanRep.score >= 95)
      assertTrue("Queen Check D must pass", cleanRep.checks.first { it.id == RealismCheckId.FACE_COMPLETE }.passed)

      val w = origBmp.width
      val h = origBmp.height
      val cardL = (quad.topLeft.x * w).roundToInt()
      val cardT = (quad.topLeft.y * h).roundToInt()
      val cardR = (quad.bottomRight.x * w).roundToInt()
      val cardB = (quad.bottomRight.y * h).roundToInt()

      val handMaskRoi = ByteArray(roi.width() * roi.height())
      val thumbCx = w * 0.52f
      val thumbCy = cardB + 8f
      val thumbRx = w * 0.085f
      val thumbRy = h * 0.145f
      for (ry in 0 until roi.height()) {
        val y = roi.top + ry
        for (rx in 0 until roi.width()) {
          val x = roi.left + rx
          val dx = (x - thumbCx) / thumbRx
          val dy = (y - thumbCy) / thumbRy
          if (dx * dx + dy * dy <= 1.0f && y >= cardB - (h * 0.09f)) {
            handMaskRoi[ry * roi.width() + rx] = 255.toByte()
          }
        }
      }

      // Erase ONLY central court portrait frame while keeping top-left & bottom-right corner indices intact
      val badCourt = cleanGen!!.copy(Bitmap.Config.ARGB_8888, true)
      val cw = cardR - cardL
      val ch = cardB - cardT
      for (y in (cardT + (ch * 0.16f).roundToInt()) until (cardB - (ch * 0.16f).roundToInt())) {
        for (x in (cardL + (cw * 0.17f).roundToInt()) until (cardR - (cw * 0.17f).roundToInt())) {
          val rx = x - roi.left
          val ry = y - roi.top
          val inHand = rx in 0 until roi.width() && ry in 0 until roi.height() && (handMaskRoi[ry * roi.width() + rx].toInt() and 0xFF) > 0
          if (!inHand) {
            badCourt.setPixel(x, y, Color.rgb(228, 224, 218))
          }
        }
      }
      val repCourt =
        RealismEvaluator.evaluateFullRes(
          context = context,
          original = origBmp,
          generated = badCourt,
          quad = quad,
          chosenCard = queen,
          mode = CardRenderMode.BLANK,
          roiRect = roi,
          handMaskRoi = handMaskRoi,
        )
      assertFalse("Court card with missing central artwork must fail Check D", repCourt.checks.first { it.id == RealismCheckId.FACE_COMPLETE }.passed)
      assertTrue("Court card with missing central artwork must score RED < 85 (was ${repCourt.score})", repCourt.score < 85 && repCourt.verdict == RealismVerdict.RED)
      badCourt.recycle()

      // Boundary-only finger halo defect: eroded finger core has 0 diff, while 2px outer collar has bright halo
      val badHalo = cleanGen.copy(Bitmap.Config.ARGB_8888, true)
      for (ry in 2 until roi.height() - 2) {
        val y = roi.top + ry
        if (y >= cardB - 2) continue
        for (rx in 2 until roi.width() - 2) {
          val x = roi.left + rx
          if ((handMaskRoi[ry * roi.width() + rx].toInt() and 0xFF) == 0) {
            var distSq = 99
            for (dy in -2..2) for (dx in -2..2) {
              if ((handMaskRoi[(ry + dy) * roi.width() + (rx + dx)].toInt() and 0xFF) >= 200) {
                val d = dx * dx + dy * dy
                if (d < distSq) distSq = d
              }
            }
            if (distSq in 1..4) {
              badHalo.setPixel(x, y, Color.rgb(255, 255, 255))
            }
          }
        }
      }
      val repHalo =
        RealismEvaluator.evaluateFullRes(
          context = context,
          original = origBmp,
          generated = badHalo,
          quad = quad,
          chosenCard = queen,
          mode = CardRenderMode.BLANK,
          roiRect = roi,
          handMaskRoi = handMaskRoi,
        )
      val checkIHalo = repHalo.checks.first { it.id == RealismCheckId.FINGERS }
      assertFalse("Bright finger boundary halo must fail Check I (reason=${checkIHalo.reason})", checkIHalo.passed)
      assertTrue("Bright finger boundary halo must score RED < 85 (was ${repHalo.score})", repHalo.score < 85 && repHalo.verdict == RealismVerdict.RED)
      badHalo.recycle()

      if (!cleanGen.isRecycled) cleanGen.recycle()
    } finally {
      origBmp.recycle()
    }
  }

  @Test
  fun `default settings, minimum score gate, and RED block behave strictly as specified`(): Unit =
    runBlocking {
      val context = ApplicationProvider.getApplicationContext<Context>()
      val repo = MagicRepository(context)

      // Defaults: Realism cue OFF, Minimum score = 95
      assertFalse("Realism cue must default to OFF", repo.realismCueEnabled.first())
      assertEquals("Minimum score must default to 95", 95, repo.realismMinScore.first())

      // Toggle & slider round-trip inside valid 85..100 range
      repo.setRealismCueEnabled(true)
      repo.setRealismMinScore(88)
      assertTrue(repo.realismCueEnabled.first())
      assertEquals(88, repo.realismMinScore.first())
      repo.setRealismCueEnabled(false)
      repo.setRealismMinScore(95)

      // Clean card passes gate and saves permanently to gallery + originals
      val galleryDir = File(context.filesDir, "gallery").apply { mkdirs() }
      val originalsDir = File(context.filesDir, "originals").apply { mkdirs() }
      galleryDir.listFiles()?.forEach { it.delete() }
      originalsDir.listFiles()?.forEach { it.delete() }

      val (goodBmp, goodQuad) = createSyntheticHandCardPhoto()
      try {
        repo.savePendingCapture(goodBmp)
        val goodTarget =
          BlankCardProcessor.VerifiedBlankCardTarget(
            quad = goodQuad,
            refinedFromContour = true,
            detectMs = 10L,
            realRefQuad = goodQuad,
          )
        val commitMin95 =
          repo.commitPerformanceReveal(
            target = VerifiedCardTarget.WhiteCard(goodTarget),
            card = PlayingCard(Suit.HEARTS, Rank.FOUR),
            origWidth = goodBmp.width,
            origHeight = goodBmp.height,
            decodeMs = 5L,
            onStageChanged = {},
            minimumScore = 95,
          )
        assertTrue("Clean card must pass review", commitMin95.passedReview)
        val commitReport = requireNotNull(commitMin95.realismReport) { "Expected realismReport" }
        assertTrue(commitReport.score >= 95)
        assertTrue("GREEN >= minScore must save permanently", commitMin95.savedToGallery)
        assertNotNull(commitMin95.photo)
        assertTrue(File(commitMin95.photo!!.filePath).parentFile?.name == "gallery")

        // When minimumScore = 100 and score < 100 (or below gate), cache-only preview works if not saved,
        // so test strict minScore=100 boundary if score in 95..99
        if (commitReport.score < 100) {
          galleryDir.listFiles()?.forEach { it.delete() }
          originalsDir.listFiles()?.forEach { it.delete() }
          repo.savePendingCapture(goodBmp)
          val commitBlockedByGate =
            repo.commitPerformanceReveal(
              target = VerifiedCardTarget.WhiteCard(goodTarget),
              card = PlayingCard(Suit.HEARTS, Rank.FOUR),
              origWidth = goodBmp.width,
              origHeight = goodBmp.height,
              decodeMs = 5L,
              onStageChanged = {},
              minimumScore = 100,
            )
          assertTrue("Non-RED below minimumScore still renders temporary Result", commitBlockedByGate.passedReview)
          assertFalse("Score < minimumScore must NOT save to gallery", commitBlockedByGate.savedToGallery)
          assertNotNull(commitBlockedByGate.photo)
          assertFalse(
            "Temporary preview must live in cache, never gallery/",
            File(commitBlockedByGate.photo!!.filePath).parentFile?.name == "gallery",
          )
          assertEquals(0, galleryDir.listFiles()?.size ?: 0)
          assertEquals(0, originalsDir.listFiles()?.size ?: 0)
        }
      } finally {
        goodBmp.recycle()
      }
    }

  @Test
  fun `result screen renders Realism badge, details sheet A-J, and 6-zone 3x Inspect viewer`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val genFile = File(context.cacheDir, "ui_realism_gen.jpg")
    val origFile = File(context.cacheDir, "ui_realism_orig.jpg")
    val stubBmp = Bitmap.createBitmap(120, 120, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.LTGRAY) }
    val cropBmp = Bitmap.createBitmap(90, 90, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.DKGRAY) }
    FileOutputStream(genFile).use { stubBmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }
    FileOutputStream(origFile).use { stubBmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }

    val checks = RealismCheckId.entries.map { id ->
      RealismCheckItem(
        id = id,
        passed = true,
        score = 98,
        metricText = "0.00%",
        reason = "Verified clean",
      )
    }
    val crops = InspectZoneType.entries.map { zone ->
      RealismZoneCrop(zone = zone, generatedCrop = cropBmp, originalCrop = stubBmp)
    }
    val report = RealismReport(
      score = 98,
      verdict = RealismVerdict.GREEN,
      checks = checks,
      heatmapBitmap = stubBmp,
      zoneCrops = crops,
      outsideChangedPct = 0.0,
      outlineIoU = 0.998,
      faceSsim = 0.94,
      residueRatio = 0.0,
      colorDeltaE = 2.1,
      sharpnessRatio = 1.0,
      grainRatio = 1.0,
      handCoreMaxDiff = 0,
      checkMs = 84L,
      attemptsUsed = 1,
    )
    val photo = GalleryPhoto(
      id = "test_ui_realism",
      filePath = genFile.absolutePath,
      originalFilePath = origFile.absolutePath,
      timestampMillis = System.currentTimeMillis(),
      isPerformancePhoto = true,
    )

    composeTestRule.setContent {
      ArcanaTheme {
        ResultScreen(
          photo = photo,
          timings = PipelineTimings(15, 25, 45, 20, 140, 20),
          realismReport = report,
          savedByGate = false,
          minimumScore = 99,
          statusMessage = null,
          onClearStatus = {},
          onSaveAndShare = {},
          onRetake = {},
          onOpenGallery = {},
          onBackToHome = {},
        )
      }
    }

    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("result_realism_badge").assertIsDisplayed()
    composeTestRule.onNodeWithTag("result_gate_notice").assertIsDisplayed()
    composeTestRule.onNodeWithTag("result_realism_details_button").assertIsDisplayed().performClick()

    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("result_realism_details_sheet").assertIsDisplayed()
    composeTestRule.onNodeWithText("A. Untouched Outside").performScrollTo().assertIsDisplayed()
    composeTestRule.onNodeWithText("I. Fingers").performScrollTo().assertIsDisplayed()
    composeTestRule.onNodeWithText("Close").performClick()

    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("result_inspect_button").performClick()
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("result_inspect_panel").assertIsDisplayed()
    for (zone in InspectZoneType.entries) {
      composeTestRule.onNodeWithTag("inspect_zone_chip_${zone.name}").performClick()
    }
    composeTestRule.onNodeWithTag("result_inspect_crop_image").assertIsDisplayed().performClick()
    composeTestRule.onNodeWithTag("result_inspect_flicker_button").assertIsDisplayed().performClick()
    composeTestRule.onNodeWithTag("result_inspect_heatmap_button").assertIsDisplayed().performClick()
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("result_heatmap_overlay").assertIsDisplayed()
  }
}
