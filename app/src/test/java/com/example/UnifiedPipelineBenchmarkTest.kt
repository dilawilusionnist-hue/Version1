package com.example

import android.content.Context
import android.graphics.Bitmap
import androidx.test.core.app.ApplicationProvider
import com.example.data.MagicRepository
import com.example.magic.BlankCardProcessor
import com.example.magic.CardAssetLoader
import com.example.magic.DebugPackManager
import com.example.magic.DetectionMode
import com.example.magic.JokerCardProcessor
import com.example.magic.JokerReferenceDetector
import com.example.magic.JokerReferenceManager
import com.example.magic.MagicPipelineConstants
import com.example.magic.OpenCvInitializer
import com.example.model.DetectedCardQuad
import com.example.model.GuideBoxNormalized
import com.example.model.PipelineTimings
import com.example.model.PlayingCard
import com.example.model.PointF2D
import com.example.model.Rank
import com.example.model.Suit
import com.example.model.VerifiedCardTarget
import java.io.File
import java.util.zip.ZipInputStream
import kotlin.math.abs
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class UnifiedPipelineBenchmarkTest {

  private val benchmarkCards =
    listOf(
      PlayingCard(Suit.SPADES, Rank.ACE),
      PlayingCard(Suit.HEARTS, Rank.TWO),
      PlayingCard(Suit.HEARTS, Rank.FOUR),
      PlayingCard(Suit.HEARTS, Rank.SIX),
      PlayingCard(Suit.DIAMONDS, Rank.EIGHT),
      PlayingCard(Suit.CLUBS, Rank.NINE),
      PlayingCard(Suit.SPADES, Rank.TEN),
      PlayingCard(Suit.HEARTS, Rank.JACK),
      PlayingCard(Suit.DIAMONDS, Rank.QUEEN),
      PlayingCard(Suit.SPADES, Rank.KING),
      PlayingCard(Suit.HEARTS, Rank.ACE),
      PlayingCard(Suit.DIAMONDS, Rank.ACE),
    )

  private fun resolveDir(rel: String): File? =
    listOf(File(rel), File("../$rel")).firstOrNull { it.exists() && it.isDirectory }

  private fun guideQuadDefault(): DetectedCardQuad =
    DetectedCardQuad(
      topLeft = PointF2D(0.15f, 0.21f),
      topRight = PointF2D(0.85f, 0.21f),
      bottomRight = PointF2D(0.85f, 0.79f),
      bottomLeft = PointF2D(0.15f, 0.79f),
    )

  @Test
  fun `unified pipeline passes blank and joker benchmarks across 7 scenarios and 12 cards with review invariants and timings`(): Unit =
    runBlocking {
      val nativeOpenCv = OpenCvInitializer.ensureLoaded()
      println("[BENCH-ENV] nativeOpenCv=$nativeOpenCv")
      val context = ApplicationProvider.getApplicationContext<Context>()
      val repo = MagicRepository(context)

      val blankDir = resolveDir("test_samples/blank")
      val jokerDir = resolveDir("test_samples/joker")
      assertNotNull("Missing test_samples/blank directory", blankDir)
      assertNotNull("Missing test_samples/joker directory", jokerDir)

      val blankFiles =
        blankDir!!.listFiles { f -> f.isFile && f.extension.lowercase() in setOf("jpg", "jpeg", "png") }
          ?.sortedBy { it.name }
          ?: emptyList()
      val jokerFiles =
        jokerDir!!.listFiles { f -> f.isFile && f.extension.lowercase() in setOf("jpg", "jpeg", "png") }
          ?.sortedBy { it.name }
          ?: emptyList()

      assertTrue("Expected >= 7 Blank scenario photos, got ${blankFiles.size}", blankFiles.size >= 7)
      assertTrue("Expected >= 7 Joker scenario photos, got ${jokerFiles.size}", jokerFiles.size >= 7)

      // 1) BLANK MODE BENCHMARK
      var blankDetected = 0
      val blankDetectedList = ArrayList<Pair<File, BlankCardProcessor.VerifiedBlankCardTarget>>()
      val blankDecodeMsMap = HashMap<String, Long>()

      for (file in blankFiles) {
        val tDec0 = System.nanoTime()
        val decoded = repo.decodeFileToScaledBitmap(file, MagicPipelineConstants.WORKING_PHOTO_MAX_DIM)
        val decodeMs = ((System.nanoTime() - tDec0) / 1_000_000L).coerceAtLeast(1L)
        val bmp = decoded.bitmap
        assertNotNull("Failed decoding Blank sample ${file.name}", bmp)
        val locate =
          BlankCardProcessor.locateAndVerifyDetailed(
            source = bmp!!,
            guideQuad = guideQuadDefault(),
            mode = DetectionMode.CLASSIC,
          )
        val detectedTarget = locate.target
        if (detectedTarget != null) {
          blankDetected++
          blankDecodeMsMap[file.name] = decodeMs
          blankDetectedList.add(file to detectedTarget)
        } else {
          println("[BENCH-BLANK] DETECT MISS ${file.name}: ${locate.failingStage} (${locate.failureReason})")
        }
        bmp.recycle()
      }
      val blankDetectRate = blankDetected * 100.0 / blankFiles.size
      println("[BENCH-BLANK-DETECT] $blankDetected/${blankFiles.size} (${"%.1f".format(blankDetectRate)}%)")
      assertTrue("Blank detection rate $blankDetectRate% too low", blankDetectRate >= 85.0)

      val blankTotalRuns = maxOf(blankDetectedList.size, benchmarkCards.size)
      var blankPassed = 0
      val blankTimings = ArrayList<PipelineTimings>()
      for (i in 0 until blankTotalRuns) {
        val (file, target) = blankDetectedList[i % blankDetectedList.size]
        val card = benchmarkCards[i % benchmarkCards.size]
        val decMs = blankDecodeMsMap[file.name] ?: 10L
        val bmp = repo.decodeFileToScaledBitmap(file, MagicPipelineConstants.WORKING_PHOTO_MAX_DIM).bitmap!!
        val rendered =
          BlankCardProcessor.renderPrintedCard(
            context = context,
            source = bmp,
            target = target,
            chosenCard = card,
            decodeMs = decMs,
            recordDebugPack = (i < 4),
          )
        val rev = rendered.review!!
        blankTimings.add(rendered.timings)
        if (rendered.reviewPassed) blankPassed++
        val q = target.quad
        val qStr = if (!rendered.reviewPassed) " quad=(${"%.3f".format(q.topLeft.x)},${"%.3f".format(q.topLeft.y)})-(${"%.3f".format(q.bottomRight.x)},${"%.3f".format(q.bottomRight.y)})" else ""
        println(
          "[BENCH-BLANK] #${i + 1} ${file.name} -> ${card.assetFileName} pass=${rendered.reviewPassed} " +
            "iou=${"%.4f".format(rev.outlineIoU)} areaRatio=${"%.3f".format(rev.faceToRealQuadAreaRatio)} " +
            "ghostPx=${rev.outsideQuadGhostPixels} handCoreDiff=${rev.changedHandCorePixels} " +
            "skinDiff=${rev.unprotectedSkinChangedPixels} notch=${rev.edgeNotchOrBgFragmentPx} " +
            "delta=${"%.1f".format(rev.marginInteriorColorDelta)} ${rendered.timings.formatCompact()} " +
            "revFail=${rev.primaryFailure ?: "OK"} real=${rendered.realismReport?.score}/${rendered.realismReport?.verdict}:${rendered.realismReport?.failureSummary}$qStr",
        )
        if (!rendered.resultBitmap.isRecycled) rendered.resultBitmap.recycle()
        bmp.recycle()
      }
      val blankPassRate = blankPassed * 100.0 / blankTotalRuns
      val blankAvgTotal = blankTimings.map { it.totalMs }.average()
      val blankMaxTotal = blankTimings.maxOf { it.totalMs }
      println(
        "[BENCH-BLANK-SUMMARY] pass=$blankPassed/$blankTotalRuns (${"%.1f".format(blankPassRate)}%) " +
          "avgDecode=${"%.0f".format(blankTimings.map { it.decodeMs }.average())}ms " +
          "avgDetect=${"%.0f".format(blankTimings.map { it.detectMs }.average())}ms " +
          "avgWarp=${"%.0f".format(blankTimings.map { it.warpMs }.average())}ms " +
          "avgComp=${"%.0f".format(blankTimings.map { it.compositeMs }.average())}ms " +
          "avgReview=${"%.0f".format(blankTimings.map { it.reviewMs }.average())}ms " +
          "avgTotal=${"%.0f".format(blankAvgTotal)}ms maxTotal=${blankMaxTotal}ms",
      )

      // 2) JOKER MODE BENCHMARK
      val model = JokerReferenceManager.ensureReady(context)
      assertNotNull("Joker model must initialize", model)
      val jokerDetector = JokerReferenceDetector()

      var jokerDetected = 0
      val jokerDetectedList = ArrayList<Pair<File, JokerCardProcessor.VerifiedJokerTarget>>()
      val jokerDecodeMsMap = HashMap<String, Long>()

      for (file in jokerFiles) {
        val tDec0 = System.nanoTime()
        val decoded = repo.decodeFileToScaledBitmap(file, MagicPipelineConstants.WORKING_PHOTO_MAX_DIM)
        val decodeMs = ((System.nanoTime() - tDec0) / 1_000_000L).coerceAtLeast(1L)
        val bmp = decoded.bitmap
        assertNotNull("Failed decoding Joker sample ${file.name}", bmp)
        val live =
          jokerDetector.analyzePreviewFrame(
            context = context,
            frameBitmap = bmp!!,
            guideBox = GuideBoxNormalized(),
          )
        val locate =
          JokerCardProcessor.locateAndVerify(
            context = context,
            source = bmp,
            previewQuad = live.smoothedQuad,
          )
        val detectedJoker = locate.target
        if (detectedJoker != null) {
          jokerDetected++
          jokerDecodeMsMap[file.name] = decodeMs
          jokerDetectedList.add(file to detectedJoker)
        } else {
          println("[BENCH-JOKER] DETECT MISS ${file.name}: ${locate.failureReason}")
        }
        bmp.recycle()
      }
      val jokerDetectRate = jokerDetected * 100.0 / jokerFiles.size
      println("[BENCH-JOKER-DETECT] $jokerDetected/${jokerFiles.size} (${"%.1f".format(jokerDetectRate)}%)")
      assertTrue("Joker detection rate $jokerDetectRate% too low", jokerDetectRate >= 85.0)

      val jokerTotalRuns = maxOf(jokerDetectedList.size, benchmarkCards.size)
      var jokerPassed = 0
      val jokerTimings = ArrayList<PipelineTimings>()
      for (i in 0 until jokerTotalRuns) {
        val (file, target) = jokerDetectedList[i % jokerDetectedList.size]
        val card = benchmarkCards[i % benchmarkCards.size]
        val decMs = jokerDecodeMsMap[file.name] ?: 10L
        val bmp = repo.decodeFileToScaledBitmap(file, MagicPipelineConstants.WORKING_PHOTO_MAX_DIM).bitmap!!
        val rendered =
          JokerCardProcessor.renderPrintedCard(
            context = context,
            source = bmp,
            target = target,
            chosenCard = card,
            decodeMs = decMs,
            recordDebugPack = (i < 4),
          )
        val rev = rendered.review!!
        jokerTimings.add(rendered.timings)
        if (rendered.reviewPassed) jokerPassed++
        println(
          "[BENCH-JOKER] #${i + 1} ${file.name} -> ${card.assetFileName} pass=${rendered.reviewPassed} " +
            "iou=${"%.4f".format(rev.outlineIoU)} areaRatio=${"%.3f".format(rev.faceToRealQuadAreaRatio)} " +
            "ghostPx=${rev.outsideQuadGhostPixels} handCoreDiff=${rev.changedHandCorePixels} " +
            "skinDiff=${rev.unprotectedSkinChangedPixels} notch=${rev.edgeNotchOrBgFragmentPx} " +
            "residue=${"%.4f".format(rev.residueRatio)} delta=${"%.1f".format(rev.marginInteriorColorDelta)} " +
            "${rendered.timings.formatCompact()} revFail=${rev.primaryFailure ?: "OK"} real=${rendered.realismReport?.score}/${rendered.realismReport?.verdict}:${rendered.realismReport?.failureSummary}",
        )
        if (!rendered.resultBitmap.isRecycled) rendered.resultBitmap.recycle()
        bmp.recycle()
      }
      val jokerPassRate = jokerPassed * 100.0 / jokerTotalRuns
      val jokerAvgTotal = jokerTimings.map { it.totalMs }.average()
      val jokerMaxTotal = jokerTimings.maxOf { it.totalMs }
      println(
        "[BENCH-JOKER-SUMMARY] pass=$jokerPassed/$jokerTotalRuns (${"%.1f".format(jokerPassRate)}%) " +
          "avgDecode=${"%.0f".format(jokerTimings.map { it.decodeMs }.average())}ms " +
          "avgDetect=${"%.0f".format(jokerTimings.map { it.detectMs }.average())}ms " +
          "avgWarp=${"%.0f".format(jokerTimings.map { it.warpMs }.average())}ms " +
          "avgComp=${"%.0f".format(jokerTimings.map { it.compositeMs }.average())}ms " +
          "avgReview=${"%.0f".format(jokerTimings.map { it.reviewMs }.average())}ms " +
          "avgTotal=${"%.0f".format(jokerAvgTotal)}ms maxTotal=${jokerMaxTotal}ms",
      )
      assertTrue("Blank review pass rate $blankPassRate% < 98%", blankPassRate >= 98.0)
      assertTrue("Joker review pass rate $jokerPassRate% < 98%", jokerPassRate >= 98.0)
      if (nativeOpenCv) {
        assertTrue(
          "Average total pipeline latency exceeded ${MagicPipelineConstants.HARD_PIPELINE_BUDGET_MS}ms (blank=$blankAvgTotal, joker=$jokerAvgTotal)",
          blankAvgTotal <= MagicPipelineConstants.HARD_PIPELINE_BUDGET_MS &&
            jokerAvgTotal <= MagicPipelineConstants.HARD_PIPELINE_BUDGET_MS,
        )
      }
    }

  @Test
  fun `four of hearts asset and prepared ink layer have zero stray red speck in left margin`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val prepared = CardAssetLoader.getOrPrepareInkLayer(context, PlayingCard(Suit.HEARTS, Rank.FOUR), 420, 588)
    var redSpeckPx = 0
    for (y in 300..360) {
      for (x in 15..65) {
        val p = (y * prepared.width + x) * 3
        val b = prepared.cleanWhiteInkBgr[p].toInt() and 0xFF
        val g = prepared.cleanWhiteInkBgr[p + 1].toInt() and 0xFF
        val r = prepared.cleanWhiteInkBgr[p + 2].toInt() and 0xFF
        if (r - g > 25 && r - b > 25) redSpeckPx++
      }
    }
    assertEquals("Expected zero stray red speck pixels in 4H left margin, found $redSpeckPx", 0, redSpeckPx)
  }

  @Test
  fun `failed review blocks commitPerformanceReveal from saving to gallery or archiving original`(): Unit =
    runBlocking {
      val context = ApplicationProvider.getApplicationContext<Context>()
      val repo = MagicRepository(context)
      val galleryDir = File(context.filesDir, "gallery").apply { mkdirs() }
      val originalsDir = File(context.filesDir, "originals").apply { mkdirs() }
      galleryDir.listFiles()?.forEach { it.delete() }
      originalsDir.listFiles()?.forEach { it.delete() }

      // Create an all-dark frame with a bright left half & dark right half inside guideQuadDefault()
      // so CardRenderReview triggers margin/notch failure and blocks saving after retries.
      val badBmp = Bitmap.createBitmap(480, 640, Bitmap.Config.ARGB_8888)
      val px = IntArray(480 * 640)
      for (y in 0 until 640) {
        for (x in 0 until 480) {
          px[y * 480 + x] =
            if (x < 240) 0xFFEEECE8.toInt()
            else 0xFF1E1A22.toInt()
        }
      }
      badBmp.setPixels(px, 0, 480, 0, 0, 480, 640)
      try {
        repo.savePendingCapture(badBmp)
        val badTarget =
          BlankCardProcessor.VerifiedBlankCardTarget(
            quad = guideQuadDefault(),
            refinedFromContour = true,
            detectMs = 8L,
          )
        val commit =
          repo.commitPerformanceReveal(
            target = VerifiedCardTarget.WhiteCard(badTarget),
            card = PlayingCard(Suit.SPADES, Rank.ACE),
            origWidth = badBmp.width,
            origHeight = badBmp.height,
            decodeMs = 5L,
            onStageChanged = {},
          )
        assertFalse("Commit must fail quality review", commit.passedReview)
        assertNull("Failed generation must never return GalleryPhoto", commit.photo)
        assertNotNull("Failed generation must provide failure reason", commit.failureReason)
        assertEquals(0, galleryDir.listFiles()?.size ?: 0)
        assertEquals(0, originalsDir.listFiles()?.size ?: 0)
        assertTrue(repo.galleryPhotos.value.isEmpty())
      } finally {
        badBmp.recycle()
      }
    }

  @Test
  fun `debug pack keeps at most 20 rolling shots and exports required diagnostic artifacts in zip`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val packRoot = File(context.filesDir, "debug_pack")
    packRoot.deleteRecursively()

    val src = Bitmap.createBitmap(300, 420, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFF282828.toInt()) }
    val blankFile = resolveDir("test_samples/blank")?.let { File(it, "blank_dark_mat.jpg") }
    assertNotNull(blankFile)
    val dummyCard = PlayingCard(Suit.SPADES, Rank.ACE)
    val quad = guideQuadDefault()
    val roi = BlankCardProcessor.computeRoiBounds(src.width, src.height, quad)
    val roiN = roi.width() * roi.height()
    val fakeReview =
      com.example.magic.CardRenderReview.ReviewMetrics(
        passed = true,
        outsideQuadGhostPixels = 0,
        outsideQuadMaxDiff = 0,
        outlineIoU = 0.996,
        faceAreaPx = 10000.0,
        realQuadAreaPx = 10000.0,
        faceToRealQuadAreaRatio = 1.0,
        edgeNotchOrBgFragmentPx = 0,
        faceComplete = true,
        residueRatio = 0.0,
        marginInteriorColorDelta = 2.0,
        changedHandCorePixels = 0,
        unprotectedSkinChangedPixels = 0,
        failureReasons = emptyList(),
        outsideQuadDiff8Bit = ByteArray(roiN),
        diffW = roi.width(),
        diffH = roi.height(),
        reviewMs = 4L,
      )
    try {
      for (i in 1..22) {
        DebugPackManager.recordShot(
          context = context,
          payload = DebugPackManager.DebugShotPayload(
            modeName = if (i % 2 == 0) "joker" else "blank",
            chosenCard = dummyCard,
            maskProvenance = "analytical_quad_only",
            quad = quad,
            previewSeedQuad = quad,
            sourceBitmap = src,
            resultBitmap = src,
            roiRect = roi,
            cardMaskBytes = ByteArray(roiN) { 255.toByte() },
            handMaskBytes = ByteArray(roiN),
            review = fakeReview,
            timings = PipelineTimings(10, 20, 40, 15, 89, 4),
            retryCount = 0,
          ),
        )
      }

      val shots = DebugPackManager.listShotDirs(context)
      assertEquals(MagicPipelineConstants.DEBUG_PACK_MAX_ENTRIES, shots.size)

      val zipUri = DebugPackManager.exportZipUri(context)
      assertNotNull("Expected exportable debug pack ZIP URI", zipUri)

      val zipFile = File(File(context.cacheDir, "debug_pack_share"), "mindprint_debug_pack.zip")
      assertTrue("ZIP archive must exist", zipFile.exists() && zipFile.length() > 0L)

      val entries = HashSet<String>()
      ZipInputStream(zipFile.inputStream()).use { zis ->
        while (true) {
          val e = zis.nextEntry ?: break
          entries.add(e.name)
          zis.closeEntry()
        }
      }
      assertTrue(entries.any { it.endsWith("/original.jpg") })
      assertTrue(entries.any { it.endsWith("/quad_overlay.png") })
      assertTrue(entries.any { it.endsWith("/masks.png") })
      assertTrue(entries.any { it.endsWith("/outside_quad_diff.png") })
      assertTrue(entries.any { it.endsWith("/metrics.json") })
      assertTrue(entries.any { it.endsWith("/result_preview.jpg") })
    } finally {
      src.recycle()
      packRoot.deleteRecursively()
    }
  }
}
