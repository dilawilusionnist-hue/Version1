package com.example

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.example.data.MagicRepository
import com.example.magic.BlankCardProcessor
import com.example.magic.DetectionMode
import com.example.magic.HandPreservationValidator
import com.example.magic.JokerCardProcessor
import com.example.magic.JokerReferenceDetector
import com.example.magic.JokerReferenceManager
import com.example.magic.MagicPipelineConstants
import com.example.magic.MediaPipeHandSegmenter
import com.example.magic.OpenCvInitializer
import com.example.model.DetectedCardQuad
import com.example.model.GalleryPhoto
import com.example.model.PerformanceCardType
import com.example.model.PipelineTimings
import com.example.model.PlayingCard
import com.example.model.PointF2D
import com.example.model.Rank
import com.example.model.Suit
import com.example.model.VerifiedCardTarget
import com.example.ui.screens.CardSelectionScreen
import com.example.ui.screens.CapturedCameraPayload
import com.example.ui.screens.ResultScreen
import com.example.ui.theme.ArcanaTheme
import com.example.viewmodel.AppDestination
import com.example.viewmodel.MagicViewModel
import com.example.viewmodel.PerformanceStage
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs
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
class DualWorkflowPipelineTest {

  @get:Rule val composeTestRule = createComposeRule()

  private fun resolveAssetAttachment(relativeName: String): File? {
    val candidates =
      listOf(
        File("public/assets/aistudio/$relativeName"),
        File("../public/assets/aistudio/$relativeName"),
      )
    return candidates.firstOrNull { it.exists() && it.length() > 0L }
  }

  private fun createSampleCardBitmap(w: Int = 600, h: Int = 800, color: Int): Bitmap {
    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    bmp.eraseColor(color)
    return bmp
  }

  private fun guideQuadDefault(): DetectedCardQuad =
    DetectedCardQuad(
      topLeft = PointF2D(0.15f, 0.21f),
      topRight = PointF2D(0.85f, 0.21f),
      bottomRight = PointF2D(0.85f, 0.79f),
      bottomLeft = PointF2D(0.15f, 0.79f),
    )

  @Test
  fun `magic viewmodel locks selected card type across navigation and retake without cross-mode switching`() {
    val vm = MagicViewModel(ApplicationProvider.getApplicationContext())

    // 1. Opening performance presents card type selection before camera
    vm.openPerformance()
    assertEquals(
      AppDestination.Performance(PerformanceStage.SelectCardType(PerformanceCardType.WHITE_CARD)),
      vm.destination.value,
    )

    // 2. Selecting JOKER_CARD and opening camera locks PerformanceStage.Camera(JOKER_CARD)
    vm.selectPerformanceCardType(PerformanceCardType.JOKER_CARD)
    assertEquals(
      AppDestination.Performance(PerformanceStage.SelectCardType(PerformanceCardType.JOKER_CARD)),
      vm.destination.value,
    )
    vm.startCameraWithCardType(PerformanceCardType.JOKER_CARD)
    assertEquals(
      AppDestination.Performance(PerformanceStage.Camera(PerformanceCardType.JOKER_CARD)),
      vm.destination.value,
    )

    // Retake from Joker camera stays locked to JOKER_CARD
    vm.retakePhoto()
    assertEquals(
      AppDestination.Performance(PerformanceStage.Camera(PerformanceCardType.JOKER_CARD)),
      vm.destination.value,
    )

    // Return to card selection keeps active selection JOKER_CARD
    vm.returnToCardSelection()
    assertEquals(
      AppDestination.Performance(PerformanceStage.SelectCardType(PerformanceCardType.JOKER_CARD)),
      vm.destination.value,
    )

    // 3. Switching back to WHITE_CARD locks PerformanceStage.Camera(WHITE_CARD)
    vm.startCameraWithCardType(PerformanceCardType.WHITE_CARD)
    assertEquals(
      AppDestination.Performance(PerformanceStage.Camera(PerformanceCardType.WHITE_CARD)),
      vm.destination.value,
    )
    vm.retakePhoto()
    assertEquals(
      AppDestination.Performance(PerformanceStage.Camera(PerformanceCardType.WHITE_CARD)),
      vm.destination.value,
    )

    // 4. Verify CapturedCameraPayload strictly preserves its cardType
    val bmp = createSampleCardBitmap(300, 400, 0xFFF2F1EC.toInt())
    try {
      val payloadWhite =
        CapturedCameraPayload(
          workingBitmap = bmp,
          originalWidth = 300,
          originalHeight = 400,
          decodeMs = 5L,
          guideQuad = guideQuadDefault(),
          cardType = PerformanceCardType.WHITE_CARD,
        )
      val payloadJoker = payloadWhite.copy(cardType = PerformanceCardType.JOKER_CARD)
      assertEquals(PerformanceCardType.WHITE_CARD, payloadWhite.cardType)
      assertEquals(PerformanceCardType.JOKER_CARD, payloadJoker.cardType)
    } finally {
      bmp.recycle()
    }
  }

  @Test
  fun `original captured photo is archived separately outside stealth gallery and cleaned up on reset`(): Unit =
    runBlocking {
      val context = ApplicationProvider.getApplicationContext<Context>()
      val repo = MagicRepository(context)
      val whitePhotoFile = resolveAssetAttachment("IMG_5152_81650ce5.jpeg")

      val capturedBmp =
        if (whitePhotoFile != null) {
          val decoded = repo.decodeFileToScaledBitmap(whitePhotoFile, MagicPipelineConstants.WORKING_PHOTO_MAX_DIM)
          decoded.bitmap ?: createSampleCardBitmap(600, 800, 0xFFEEECE6.toInt())
        } else {
          createSampleCardBitmap(600, 800, 0xFFEEECE6.toInt())
        }

      try {
        repo.savePendingCapture(capturedBmp)
        val blankTarget =
          BlankCardProcessor.locateAndVerifyDetailed(
            source = capturedBmp,
            guideQuad = guideQuadDefault(),
            mode = DetectionMode.CLASSIC,
          ).target
            ?: BlankCardProcessor.VerifiedBlankCardTarget(
              quad = guideQuadDefault(),
              refinedFromContour = true,
              detectMs = 12L,
            )
        val commit =
          repo.commitPerformanceReveal(
            target = VerifiedCardTarget.WhiteCard(blankTarget),
            card = PlayingCard(Suit.HEARTS, Rank.ACE),
            origWidth = capturedBmp.width,
            origHeight = capturedBmp.height,
            decodeMs = 10L,
            onStageChanged = {},
          )

        val photo = commit.photo
        assertNotNull("Expected committed performance photo", photo)
        assertTrue("Generated photo must be flagged as performance photo", photo!!.isPerformancePhoto)
        assertTrue("Generated file must exist", File(photo.filePath).exists())

        val origPath = photo.originalFilePath
        assertNotNull("Original photo path must be archived alongside generated result", origPath)
        val origFile = File(origPath!!)
        assertTrue("Original photo archive must exist on disk", origFile.exists())
        assertTrue("Original archive must be stored in private originals/ dir", origFile.parentFile?.name == "originals")
        assertFalse(
          "Original archive must not pollute stealth gallery/ directory",
          origFile.parentFile?.name == "gallery",
        )
        assertFalse("Original and generated paths must be distinct", origPath == photo.filePath)

        // Reset/delete performance photo removes BOTH generated file and archived original
        val deleted = repo.resetAndDeleteLastPerformancePhoto()
        assertTrue("Expected resetAndDeleteLastPerformancePhoto to succeed", deleted)
        assertFalse("Generated performance file must be deleted", File(photo.filePath).exists())
        assertFalse("Archived original file must also be deleted on reset", origFile.exists())
      } finally {
        if (!capturedBmp.isRecycled) capturedBmp.recycle()
      }
    }

  @Test
  fun `boundary collar suppresses pale card halo on finger edges and contact shadow preserves interior hand pixels`() {
    val w = 96
    val h = 96
    val argb = IntArray(w * h)
    val noisyMask = ByteArray(w * h)
    val fingerEndX = 48

    for (y in 0 until h) {
      for (x in 0 until w) {
        val idx = y * w + x
        val isFinger = x <= fingerEndX
        // Warm skin tone vs slightly cool pale cardstock
        argb[idx] =
          if (isFinger) (0xFF shl 24) or (198 shl 16) or (138 shl 8) or 108
          else (0xFF shl 24) or (234 shl 16) or (235 shl 8) or 236
        // Bleed 3px past true finger contour
        if (x <= fingerEndX + 3) noisyMask[idx] = 255.toByte()
      }
    }

    val refined =
      MediaPipeHandSegmenter.refineMaskBoundaryCollarPure(
        roiArgbPixels = argb,
        binaryMask = noisyMask,
        w = w,
        h = h,
        collarRadiusPx = MagicPipelineConstants.HAND_BOUNDARY_COLLAR_RADIUS_PX,
      )

    // Eroded skin interior stays solid 255
    assertEquals(255, refined[48 * w + 28].toInt() and 0xFF)
    // True finger boundary kept
    assertEquals(255, refined[48 * w + fingerEndX].toInt() and 0xFF)
    // Pale neutral white cardstock bleed rejected cleanly (<= 64 after pale halo suppression)
    val bleedVal = refined[48 * w + (fingerEndX + 2)].toInt() and 0xFF
    assertTrue("Expected pale neutral bleed to be suppressed, got $bleedVal", bleedVal <= 64)

    // Verify compositing preserves finger pixels while rendering subtle contact shadow just outside finger
    val origBgr = ByteArray(w * h * 3)
    val printedBgr = ByteArray(w * h * 3)
    val outBgr = ByteArray(w * h * 3)
    val cardMask = ByteArray(w * h)
    for (i in 0 until w * h) {
      val c = argb[i]
      origBgr[i * 3] = (c and 0xFF).toByte()
      origBgr[i * 3 + 1] = ((c ushr 8) and 0xFF).toByte()
      origBgr[i * 3 + 2] = ((c ushr 16) and 0xFF).toByte()
      printedBgr[i * 3] = 225.toByte()
      printedBgr[i * 3 + 1] = 225.toByte()
      printedBgr[i * 3 + 2] = 225.toByte()
      if ((i % w) in 10..86 && (i / w) in 10..86) cardMask[i] = 255.toByte()
    }
    System.arraycopy(origBgr, 0, outBgr, 0, origBgr.size)

    val fingerShadow = ByteArray(w * h)
    val contactShadow = ByteArray(w * h)
    // Contact shadow right beside finger at fingerEndX + 2
    for (y in 20..76) {
      fingerShadow[y * w + (fingerEndX + 3)] = 160.toByte()
      contactShadow[y * w + (fingerEndX + 1)] = 190.toByte()
    }

    BlankCardProcessor.compositeRoiWithMasksPure(
      origBgr = origBgr,
      warpedPrintedBgr = printedBgr,
      cardMask = cardMask,
      outerMask = cardMask,
      contactShadow = null,
      fingerShadow = fingerShadow,
      occluderMask = refined,
      outBgr = outBgr,
      strideW = w,
      x0 = 10,
      y0 = 10,
      x1 = 86,
      y1 = 86,
      fingerContactShadow = contactShadow,
    )

    // Interior skin at x=28, y=48 has zero pixel modification
    val pInterior = (48 * w + 28) * 3
    val diffInterior =
      abs((outBgr[pInterior].toInt() and 0xFF) - (origBgr[pInterior].toInt() and 0xFF)) +
        abs((outBgr[pInterior + 1].toInt() and 0xFF) - (origBgr[pInterior + 1].toInt() and 0xFF)) +
        abs((outBgr[pInterior + 2].toInt() and 0xFF) - (origBgr[pInterior + 2].toInt() and 0xFF))
    assertEquals("Expected zero diff inside preserved finger core", 0, diffInterior)

    // Contact shadow pixel right beside finger (fingerEndX + 1) is subtly darker than unshadowed printed paper (x=70)
    val contactLuma = outBgr[(48 * w + (fingerEndX + 1)) * 3].toInt() and 0xFF
    val plainCardLuma = outBgr[(48 * w + 70) * 3].toInt() and 0xFF
    assertTrue("Expected subtle contact shadow ($contactLuma) darker than plain card ($plainCardLuma)", contactLuma < plainCardLuma)
  }

  @Test
  fun `real user white card and joker card photos decode and pass dual pipelines when native OpenCV is available`(): Unit =
    runBlocking {
      val context = ApplicationProvider.getApplicationContext<Context>()
      val repo = MagicRepository(context)
      val whiteFile = resolveAssetAttachment("IMG_5152_81650ce5.jpeg")
      val jokerFile = resolveAssetAttachment("IMG_5153_2d814fb5.jpeg")
      assertNotNull("Expected user attachment IMG_5152_81650ce5.jpeg", whiteFile)
      assertNotNull("Expected user attachment IMG_5153_2d814fb5.jpeg", jokerFile)

      val whiteDecoded = repo.decodeFileToScaledBitmap(whiteFile!!, MagicPipelineConstants.WORKING_PHOTO_MAX_DIM)
      val jokerDecoded = repo.decodeFileToScaledBitmap(jokerFile!!, MagicPipelineConstants.WORKING_PHOTO_MAX_DIM)
      assertNotNull("Failed decoding white card photo: ${whiteDecoded.stage}", whiteDecoded.bitmap)
      assertNotNull("Failed decoding joker card photo: ${jokerDecoded.stage}", jokerDecoded.bitmap)

      val whiteBmp = whiteDecoded.bitmap!!
      val jokerBmp = jokerDecoded.bitmap!!
      try {
        assertTrue("White card photo must be upright or valid dimensions", whiteBmp.width >= 400 && whiteBmp.height >= 400)
        assertTrue("Joker card photo must be upright or valid dimensions", jokerBmp.width >= 400 && jokerBmp.height >= 400)

        if (OpenCvInitializer.ensureLoaded()) {
          // 1. White Card locate + render
          val whiteLocate =
            BlankCardProcessor.locateAndVerifyDetailed(
              source = whiteBmp,
              guideQuad = guideQuadDefault(),
              mode = DetectionMode.CLASSIC,
            )
          assertNotNull("White card photo locate failed: ${whiteLocate.failingStage}", whiteLocate.target)
          val whiteRendered =
            BlankCardProcessor.renderPrintedCard(
              context = context,
              source = whiteBmp,
              target = whiteLocate.target!!,
              chosenCard = PlayingCard(Suit.SPADES, Rank.ACE),
              decodeMs = 10L,
            )
        try {
          assertEquals(whiteBmp.width, whiteRendered.resultBitmap.width)
          assertEquals(whiteBmp.height, whiteRendered.resultBitmap.height)
          assertTrue("White card render must preserve hand pixels", whiteRendered.handPreserved)
          assertTrue(
            "White card render time ${whiteRendered.timings.totalMs}ms exceeded 3000ms",
            whiteRendered.timings.totalMs <= MagicPipelineConstants.MAX_PIPELINE_MS,
          )
        } finally {
          whiteRendered.resultBitmap.recycle()
        }

        // 2. Joker Card locate + render (with cover verification)
        val model = JokerReferenceManager.ensureReady(context)
        assertNotNull("Joker reference model must initialize", model)

        val jokerDetector = JokerReferenceDetector()
        val liveState =
          jokerDetector.analyzePreviewFrame(
            context = context,
            frameBitmap = jokerBmp,
            guideBox = com.example.model.GuideBoxNormalized(),
          )
        assertTrue("Expected Joker preview detector to recognize IMG_5153: ${liveState.tipText}", liveState.cardDetected)

        val jokerLocate =
          JokerCardProcessor.locateAndVerify(
            context = context,
            source = jokerBmp,
            previewQuad = liveState.smoothedQuad,
          )
        assertNotNull("Joker locate failed: ${jokerLocate.failureReason}", jokerLocate.target)
          val jokerRendered =
            JokerCardProcessor.renderPrintedCard(
              context = context,
              source = jokerBmp,
              target = jokerLocate.target!!,
              chosenCard = PlayingCard(Suit.HEARTS, Rank.KING),
              decodeMs = 10L,
            )
          try {
            assertEquals(jokerBmp.width, jokerRendered.resultBitmap.width)
            assertEquals(jokerBmp.height, jokerRendered.resultBitmap.height)
            assertTrue("Joker card render must preserve hand pixels", jokerRendered.handPreserved)
            assertTrue(
              "Joker artwork leak ratio too high: ${jokerRendered.leakRatioAfterCover}",
              jokerRendered.leakRatioAfterCover <= 0.05,
            )
          } finally {
            jokerRendered.resultBitmap.recycle()
          }
        }
      } finally {
        whiteBmp.recycle()
        jokerBmp.recycle()
      }
    }

  @Test
  fun `card selection screen renders purple dual choices and result screen toggles generated vs original`() {
    var selectedType = PerformanceCardType.WHITE_CARD
    var continuedType: PerformanceCardType? = null
    var backedOut = false

    composeTestRule.setContent {
      ArcanaTheme {
        CardSelectionScreen(
          selectedType = selectedType,
          onSelectType = { selectedType = it },
          onContinueToCamera = { continuedType = it },
          onBack = { backedOut = true },
        )
      }
    }

    composeTestRule.onNodeWithTag("card_selection_screen").assertIsDisplayed()
    composeTestRule.onNodeWithTag("card_type_white_card").assertIsDisplayed()
    composeTestRule.onNodeWithTag("card_type_joker_card").assertIsDisplayed()
    composeTestRule.onNodeWithTag("card_selection_continue_button").assertIsDisplayed()

    composeTestRule.onNodeWithTag("card_type_joker_card").performClick()
    assertEquals(PerformanceCardType.JOKER_CARD, selectedType)

    composeTestRule.onNodeWithTag("card_selection_continue_button").performClick()
    assertNotNull(continuedType)

    composeTestRule.onNodeWithTag("card_selection_back_button").performClick()
    assertTrue(backedOut)
  }

  @Test
  fun `result screen shows generated vs original comparison toggle and preserves social share actions`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val genFile = File(context.cacheDir, "test_result_generated.jpg")
    val origFile = File(context.cacheDir, "test_result_original.jpg")
    val bmp = createSampleCardBitmap(120, 160, 0xFFEEECE6.toInt())
    try {
      FileOutputStream(genFile).use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }
      FileOutputStream(origFile).use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }
    } finally {
      bmp.recycle()
    }

    val photo =
      GalleryPhoto(
        id = "perf_test_1.jpg",
        filePath = genFile.absolutePath,
        timestampMillis = System.currentTimeMillis(),
        isPerformancePhoto = true,
        originalFilePath = origFile.absolutePath,
      )

    try {
      composeTestRule.setContent {
        ArcanaTheme {
          ResultScreen(
            photo = photo,
            timings = PipelineTimings(10, 20, 80, 30, 140),
            statusMessage = null,
            onClearStatus = {},
            onSaveAndShare = {},
            onRetake = {},
            onOpenGallery = {},
            onBackToHome = {},
          )
        }
      }

      composeTestRule.onNodeWithTag("result_screen").assertIsDisplayed()
      composeTestRule.onNodeWithTag("result_compare_toggle").assertIsDisplayed()
      composeTestRule.onNodeWithTag("result_compare_generated_button").assertIsDisplayed()
      composeTestRule.onNodeWithTag("result_compare_original_button").assertIsDisplayed()
      composeTestRule.onNodeWithTag("result_share_ig_feed_button").assertIsDisplayed()
      composeTestRule.onNodeWithTag("result_share_ig_story_button").assertIsDisplayed()
      composeTestRule.onNodeWithTag("result_share_facebook_button").assertIsDisplayed()

      // Default displays generated trick photo
      composeTestRule.onNodeWithContentDescription("Generated trick photo").assertIsDisplayed()

      // Tapping Original displays original photo
      composeTestRule.onNodeWithTag("result_compare_original_button").performClick()
      composeTestRule.onNodeWithContentDescription("Original captured photo").assertIsDisplayed()

      // Tapping Generated switches back
      composeTestRule.onNodeWithTag("result_compare_generated_button").performClick()
      composeTestRule.onNodeWithContentDescription("Generated trick photo").assertIsDisplayed()
    } finally {
      genFile.delete()
      origFile.delete()
    }
  }

  @Test
  fun `editable card mask excludes hand and validator rejects modified core or unmasked thumb then recovers on retry`() {
    val w = 96
    val h = 96
    val n = w * h
    val cardMask = ByteArray(n)
    val outerMask = ByteArray(n)
    val partialHandMask = ByteArray(n)
    val origBgr = ByteArray(n * 3)
    val printedBgr = ByteArray(n * 3)
    val outBgr = ByteArray(n * 3)

    // Card occupies y in 12..68, x in 14..82.
    // Thumb enters from bottom (y in 52..95, x in 36..60), overlapping card edge (52..68).
    // Interior red heart pip at y in 24..34, x in 24..34 (isolated inside card, NOT touching exterior).
    // Partial initial hand mask covers y >= 62 only (missing overlapping thumb tip 52..61!).
    for (y in 0 until h) {
      for (x in 0 until w) {
        val i = y * w + x
        val inCard = x in 14..82 && y in 12..68
        val inThumb = x in 36..60 && y >= 52
        val inRedPip = x in 24..34 && y in 24..34
        if (inCard) {
          cardMask[i] = 255.toByte()
          outerMask[i] = 255.toByte()
        }
        if (x in 36..60 && y >= 62) {
          partialHandMask[i] = 255.toByte()
        }
        val b: Int
        val g: Int
        val r: Int
        if (inThumb) {
          b = 112; g = 144; r = 204 // warm skin BGR
        } else if (inRedPip) {
          b = 38; g = 34; r = 205 // isolated red heart pip inside card
        } else if (inCard) {
          b = 232; g = 233; r = 234 // blank cardstock
        } else {
          b = 65; g = 75; r = 88 // dark table background
        }
        origBgr[i * 3] = b.toByte()
        origBgr[i * 3 + 1] = g.toByte()
        origBgr[i * 3 + 2] = r.toByte()

        // Generated printed card differs on card pixels
        printedBgr[i * 3] = if (inRedPip) 38.toByte() else 226.toByte()
        printedBgr[i * 3 + 1] = if (inRedPip) 34.toByte() else 227.toByte()
        printedBgr[i * 3 + 2] = if (inRedPip) 205.toByte() else 228.toByte()
      }
    }

    // 1. Explicit editable mask must strictly zero out solid masked hand pixels while keeping non-hand card pixels
    val editable = HandPreservationValidator.buildEditableCardMaskExcludingHandPure(cardMask, partialHandMask)
    assertEquals(0, editable[75 * w + 48].toInt() and 0xFF) // outside card
    assertEquals(0, editable[65 * w + 48].toInt() and 0xFF) // inside masked thumb on card edge
    assertEquals(255, editable[30 * w + 70].toInt() and 0xFF) // unoccluded card surface

    // 2. Compositing with partial mask leaves overlapping thumb tip (55, 48) overwritten -> validator MUST reject!
    System.arraycopy(origBgr, 0, outBgr, 0, origBgr.size)
    BlankCardProcessor.compositeRoiWithMasksPure(
      origBgr = origBgr,
      warpedPrintedBgr = printedBgr,
      cardMask = cardMask,
      outerMask = outerMask,
      contactShadow = null,
      fingerShadow = null,
      occluderMask = partialHandMask,
      outBgr = outBgr,
      strideW = w,
      x0 = 0,
      y0 = 0,
      x1 = w - 1,
      y1 = h - 1,
    )

    val rejectedMissingTip =
      HandPreservationValidator.validateHandPreservationPure(
        origRoiBgr = origBgr,
        outRoiBgr = outBgr,
        handMask = partialHandMask,
        cardMask = cardMask,
        outerMask = outerMask,
        roiW = w,
        roiH = h,
      )
    assertFalse("Validator must reject overwritten unmasked exterior-connected thumb tip", rejectedMissingTip.passed)
    assertTrue("Expected unprotectedSkinChangedPixels > 16, got ${rejectedMissingTip.unprotectedSkinChangedPixels}", rejectedMissingTip.unprotectedSkinChangedPixels > 16)

    // 3. Retry reinforcement + recomposite + core lock recovers overlapping thumb tip with 0 diff
    val reinforced =
      HandPreservationValidator.reinforceHandMaskWithExteriorSkinPure(
        origRoiBgr = origBgr,
        existingHandMask = partialHandMask,
        cardMask = cardMask,
        outerMask = outerMask,
        roiW = w,
        roiH = h,
      )
    assertNotNull("Reinforced hand mask should be produced", reinforced)
    assertTrue(
      "Reinforced hand mask must protect previously missed thumb tip at (48, 55)",
      (reinforced!![55 * w + 48].toInt() and 0xFF) >= 240,
    )

    System.arraycopy(origBgr, 0, outBgr, 0, origBgr.size)
    BlankCardProcessor.compositeRoiWithMasksPure(
      origBgr = origBgr,
      warpedPrintedBgr = printedBgr,
      cardMask = cardMask,
      outerMask = outerMask,
      contactShadow = null,
      fingerShadow = null,
      occluderMask = reinforced,
      outBgr = outBgr,
      strideW = w,
      x0 = 0,
      y0 = 0,
      x1 = w - 1,
      y1 = h - 1,
    )
    HandPreservationValidator.enforceExactHandCoreLockPure(origBgr, outBgr, reinforced)

    val passedAfterRetry =
      HandPreservationValidator.validateHandPreservationPure(
        origRoiBgr = origBgr,
        outRoiBgr = outBgr,
        handMask = reinforced,
        cardMask = cardMask,
        outerMask = outerMask,
        roiW = w,
        roiH = h,
      )
    assertTrue("Retried composite should pass hand validation: ${passedAfterRetry.failureReason}", passedAfterRetry.passed)
    assertEquals(0, passedAfterRetry.changedCorePixels)

    // 4. Directly perturbing a single core finger pixel must fail validation; core lock restores 0 diff
    val tipIdx = (56 * w + 48) * 3
    outBgr[tipIdx] = ((outBgr[tipIdx].toInt() and 0xFF) xor 0x10).toByte()
    val rejectedCorruptCore =
      HandPreservationValidator.validateHandPreservationPure(
        origRoiBgr = origBgr,
        outRoiBgr = outBgr,
        handMask = reinforced,
        cardMask = cardMask,
        outerMask = outerMask,
        roiW = w,
        roiH = h,
      )
    assertFalse("Any altered foreground core pixel must fail validation", rejectedCorruptCore.passed)
    assertEquals(1, rejectedCorruptCore.changedCorePixels)

    // 5. Verify isolated red pip inside card with NO exterior connection does NOT trigger exterior-skin false positive
    val fullThumbMask = ByteArray(n)
    for (y in 52 until h) {
      for (x in 36..60) {
        fullThumbMask[y * w + x] = 255.toByte()
      }
    }
    System.arraycopy(origBgr, 0, outBgr, 0, origBgr.size)
    // Paint white over the interior red pip (24..34, 24..34) while thumb is fully preserved
    for (y in 24..34) {
      for (x in 24..34) {
        val p = (y * w + x) * 3
        outBgr[p] = 232.toByte()
        outBgr[p + 1] = 233.toByte()
        outBgr[p + 2] = 234.toByte()
      }
    }
    val pipNotFlaggedAsFinger =
      HandPreservationValidator.validateHandPreservationPure(
        origRoiBgr = origBgr,
        outRoiBgr = outBgr,
        handMask = fullThumbMask,
        cardMask = cardMask,
        outerMask = outerMask,
        roiW = w,
        roiH = h,
      )
    assertTrue("Interior red pip unconnected to card exterior must not trigger finger rejection", pipNotFlaggedAsFinger.passed)
  }

  @Test
  fun `exterior overlapping finger component is kept when landmarks miss digit and glossy pale nail collar stays foreground`() {
    val w = 64
    val h = 64
    val n = w * h
    val binaryMask = ByteArray(n)
    val insideQuad = BooleanArray(n)
    val landmarkMask = BooleanArray(n)

    for (y in 12..50) {
      for (x in 12..52) insideQuad[y * w + x] = true
    }
    // Landmark hits left finger component (x in 14..18, y in 42..60), while thumb on right (x in 34..42, y in 40..62)
    // has NO landmark but crosses exterior -> quad boundary.
    for (y in 42..60) {
      for (x in 14..18) binaryMask[y * w + x] = 255.toByte()
    }
    landmarkMask[50 * w + 16] = true
    for (y in 40..62) {
      for (x in 34..42) binaryMask[y * w + x] = 255.toByte()
    }
    // Pure interior card artwork blob (completely inside quad, no landmarks, no exterior connection)
    for (y in 20..26) {
      for (x in 24..30) binaryMask[y * w + x] = 255.toByte()
    }

    val kept =
      MediaPipeHandSegmenter.keepQuadAndLandmarkComponentsPure(
        binaryMask = binaryMask,
        w = w,
        h = h,
        insideQuad = insideQuad,
        landmarkMask = landmarkMask,
      )
    assertEquals(255, kept[50 * w + 16].toInt() and 0xFF) // landmark-hit finger kept
    assertEquals(255, kept[45 * w + 38].toInt() and 0xFF) // exterior-connected overlapping thumb kept even without landmark
    assertEquals(0, kept[23 * w + 27].toInt() and 0xFF) // isolated interior blob dropped

    // Verify collar refinement preserves a pale warm-pink fingernail near boundary while rejecting neutral card paper
    val colW = 64
    val colH = 64
    val argb = IntArray(colW * colH)
    val nailMask = ByteArray(colW * colH)
    for (y in 0 until colH) {
      for (x in 0 until colW) {
        val idx = y * colW + x
        val isNailCollar = x in 29..32
        val isSkin = x <= 28
        argb[idx] =
          when {
            isSkin -> (0xFF shl 24) or (196 shl 16) or (142 shl 8) or 116
            isNailCollar -> (0xFF shl 24) or (216 shl 16) or (194 shl 8) or 184 // pale glossy nail highlight (closer to skin than pure cool white paper)
            else -> (0xFF shl 24) or (242 shl 16) or (244 shl 8) or 246 // cool bright white cardstock
          }
        if (x <= 32) nailMask[idx] = 255.toByte()
      }
    }
    val refinedNail =
      MediaPipeHandSegmenter.refineMaskBoundaryCollarPure(
        roiArgbPixels = argb,
        binaryMask = nailMask,
        w = colW,
        h = colH,
        collarRadiusPx = 3,
      )
    assertEquals(
      "Pale warm fingernail collar pixel must not be eroded by neutral white-card guard",
      255,
      refinedNail[32 * colW + 30].toInt() and 0xFF,
    )
  }
}
