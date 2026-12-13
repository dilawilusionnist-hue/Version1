package com.example

import android.content.Context
import android.graphics.Bitmap
import android.os.Looper
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeRight
import androidx.test.core.app.ApplicationProvider
import com.example.magic.BlankCardProcessor
import com.example.model.DetectedCardQuad
import com.example.model.PerformanceCardType
import com.example.model.PlayingCard
import com.example.model.PointF2D
import com.example.model.Rank
import com.example.model.Suit
import com.example.model.VerifiedCardTarget
import com.example.ui.screens.CapturedCameraPayload
import com.example.ui.screens.ManualCornerAdjustScreen
import com.example.ui.theme.ArcanaTheme
import com.example.viewmodel.AppDestination
import com.example.viewmodel.MagicViewModel
import com.example.viewmodel.PerformanceStage
import kotlin.math.abs
import kotlin.math.hypot
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ManualCornerAdjustTest {

  @get:Rule val composeTestRule = createComposeRule()

  private fun guideQuadDefault(): DetectedCardQuad =
    DetectedCardQuad(
      topLeft = PointF2D(0.15f, 0.21f),
      topRight = PointF2D(0.85f, 0.21f),
      bottomRight = PointF2D(0.85f, 0.79f),
      bottomLeft = PointF2D(0.15f, 0.79f),
    )

  private fun awaitStage(
    vm: MagicViewModel,
    timeoutMs: Long = 8_000L,
    predicate: (PerformanceStage) -> Boolean,
  ): PerformanceStage {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
      Shadows.shadowOf(Looper.getMainLooper()).idle()
      val stage = (vm.destination.value as? AppDestination.Performance)?.stage
      if (stage != null && predicate(stage)) return stage
      Thread.sleep(25L)
    }
    val lastStage = (vm.destination.value as? AppDestination.Performance)?.stage
    throw AssertionError("Timed out waiting for expected PerformanceStage; last=$lastStage")
  }

  private fun createNoisyBlankBackgroundBitmap(w: Int = 360, h: Int = 640): Bitmap {
    // Low-contrast cluttered texture with no white card so automatic detection falls back to manual 4-corner adjust.
    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    val px = IntArray(w * h)
    for (y in 0 until h) {
      for (x in 0 until w) {
        val v = 38 + ((x * 7 + y * 13) % 26)
        px[y * w + x] = (0xFF shl 24) or (v shl 16) or ((v + 4) shl 8) or (v + 8)
      }
    }
    bmp.setPixels(px, 0, w, 0, 0, w, h)
    return bmp
  }

  private fun createThumbOccludedBlankCardBitmap(w: Int = 480, h: Int = 640): Pair<Bitmap, DetectedCardQuad> {
    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    val px = IntArray(w * h)
    // Exact 5:7 portrait card: width = 240px (120..360), height = 336px (120..456)
    val x0 = 120; val x1 = 360
    val y0 = 120; val y1 = 456
    for (y in 0 until h) {
      for (x in 0 until w) {
        val inCard = x in x0..x1 && y in y0..y1
        // Thumb extends smoothly from bottom edge (y = h - 1) upward onto bottom of card (y >= 412)
        val dxThumb = (x - 245) / 42f
        val inThumb = (y >= 456 && abs(x - 245) <= 46) || (y in 412 until 456 && dxThumb * dxThumb + ((456 - y) / 44f) * ((456 - y) / 44f) <= 1f)
        px[y * w + x] =
          when {
            inThumb -> (0xFF shl 24) or (198 shl 16) or (138 shl 8) or 108
            inCard -> (0xFF shl 24) or (238 shl 16) or (236 shl 8) or 231
            else -> (0xFF shl 24) or (34 shl 16) or (36 shl 8) or 40
          }
      }
    }
    bmp.setPixels(px, 0, w, 0, 0, w, h)
    val quad =
      DetectedCardQuad(
        topLeft = PointF2D(x0.toFloat() / w, y0.toFloat() / h),
        topRight = PointF2D(x1.toFloat() / w, y0.toFloat() / h),
        bottomRight = PointF2D(x1.toFloat() / w, y1.toFloat() / h),
        bottomLeft = PointF2D(x0.toFloat() / w, y1.toFloat() / h),
      )
    return bmp to quad
  }

  @Test
  fun `failed blank and joker captures route to manual corner adjust and confirm preserves portrait orientation`() {
    val vm = MagicViewModel(ApplicationProvider.getApplicationContext())
    // 9:16 portrait bitmap where normalized width > normalized height for a portrait 5:7 card
    val tallNoisyBmp = createNoisyBlankBackgroundBitmap(w = 360, h = 640)
    // 5:7 portrait card inside 360x640: pixel width=200, pixel height=280 -> normW=0.556 > normH=0.4375!
    val portraitQuadIn9x16 =
      DetectedCardQuad(
        topLeft = PointF2D(0.22f, 0.28f),
        topRight = PointF2D(0.776f, 0.28f),
        bottomRight = PointF2D(0.776f, 0.7175f),
        bottomLeft = PointF2D(0.22f, 0.7175f),
      )

    try {
      // 1) White card capture without card routes to ManualCornerAdjust (never dead-end failure)
      vm.onPhotoCaptured(
        CapturedCameraPayload(
          workingBitmap = tallNoisyBmp,
          originalWidth = tallNoisyBmp.width,
          originalHeight = tallNoisyBmp.height,
          decodeMs = 5L,
          guideQuad = portraitQuadIn9x16,
          cardType = PerformanceCardType.WHITE_CARD,
        ),
      )
      val whiteAdjust = awaitStage(vm) { it !is PerformanceStage.Detecting } as? PerformanceStage.ManualCornerAdjust
      assertNotNull("Expected failed white detection to route to ManualCornerAdjust", whiteAdjust)
      assertEquals(PerformanceCardType.WHITE_CARD, whiteAdjust!!.cardType)
      assertTrue(whiteAdjust.initialQuad.isValidConvexQuad())

      // Confirming a portrait quad on a 9:16 photo must keep topLeft..bottomLeft portrait (not rotate 90 deg!)
      vm.confirmManualCorners(portraitQuadIn9x16)
      val armedWhite = awaitStage(vm) { it is PerformanceStage.Armed } as PerformanceStage.Armed
      val whiteTarget = (armedWhite.target as VerifiedCardTarget.WhiteCard).target
      assertTrue(whiteTarget.reconstructedFromPartialEdges)
      assertEquals("manual_4_corners", whiteTarget.maskProvenance)
      val confirmedQ = whiteTarget.quad
      val pxW = hypot((confirmedQ.topRight.x - confirmedQ.topLeft.x) * tallNoisyBmp.width, (confirmedQ.topRight.y - confirmedQ.topLeft.y) * tallNoisyBmp.height)
      val pxH = hypot((confirmedQ.bottomLeft.x - confirmedQ.topLeft.x) * tallNoisyBmp.width, (confirmedQ.bottomLeft.y - confirmedQ.topLeft.y) * tallNoisyBmp.height)
      assertTrue("Portrait quad on 9:16 photo must stay portrait (pxW=$pxW, pxH=$pxH)", pxW < pxH)
      assertTrue("topLeft must stay near topLeft", abs(confirmedQ.topLeft.x - portraitQuadIn9x16.topLeft.x) < 0.02f)

      // 2) Joker capture without Joker artwork routes to ManualCornerAdjust as well
      vm.onPhotoCaptured(
        CapturedCameraPayload(
          workingBitmap = tallNoisyBmp,
          originalWidth = tallNoisyBmp.width,
          originalHeight = tallNoisyBmp.height,
          decodeMs = 5L,
          guideQuad = guideQuadDefault(),
          cardType = PerformanceCardType.JOKER_CARD,
        ),
      )
      val jokerAdjust = awaitStage(vm) { it !is PerformanceStage.Detecting } as? PerformanceStage.ManualCornerAdjust
      assertNotNull("Expected failed joker detection to route to ManualCornerAdjust", jokerAdjust)
      assertEquals(PerformanceCardType.JOKER_CARD, jokerAdjust!!.cardType)

      vm.confirmManualCorners(guideQuadDefault())
      val armedJoker = awaitStage(vm) { it is PerformanceStage.Armed } as PerformanceStage.Armed
      assertTrue(armedJoker.target is VerifiedCardTarget.JokerCard)
    } finally {
      if (!tallNoisyBmp.isRecycled) tallNoisyBmp.recycle()
    }
  }

  @Test
  fun `manual corner adjust screen supports corner drag reset retake and confirm actions`() {
    val bmp = createNoisyBlankBackgroundBitmap(w = 320, h = 480)
    val initial = guideQuadDefault()
    var confirmedQuad: DetectedCardQuad? = null
    var retakeCalled = false

    try {
      composeTestRule.setContent {
        ArcanaTheme {
          ManualCornerAdjustScreen(
            captureBitmap = bmp,
            initialQuad = initial,
            reason = "Tap & drag corners to align",
            onConfirm = { confirmedQuad = it },
            onRetake = { retakeCalled = true },
            onBackToHome = {},
          )
        }
      }
      composeTestRule.waitForIdle()

      composeTestRule.onNodeWithTag("manual_corner_adjust_screen").assertIsDisplayed()
      composeTestRule.onNodeWithTag("manual_corner_handle_tl").assertIsDisplayed()
      composeTestRule.onNodeWithTag("manual_corner_handle_tr").assertIsDisplayed()
      composeTestRule.onNodeWithTag("manual_corner_handle_br").assertIsDisplayed()
      composeTestRule.onNodeWithTag("manual_corner_handle_bl").assertIsDisplayed()

      // Drag TL handle slightly right, then verify Reset restores initial quad cleanly
      composeTestRule.onNodeWithTag("manual_corner_handle_tl").performTouchInput { swipeRight() }
      composeTestRule.waitForIdle()

      composeTestRule.onNodeWithTag("manual_corners_confirm_button").performClick()
      composeTestRule.waitForIdle()
      val draggedConfirmed = confirmedQuad
      assertNotNull("Confirm button must emit adjusted quad", draggedConfirmed)
      assertTrue(
        "Dragged handle should move TL corner before reset",
        abs(draggedConfirmed!!.topLeft.x - initial.topLeft.x) > 0.01f,
      )

      // Reset button restores initialQuad
      confirmedQuad = null
      composeTestRule.onNodeWithTag("manual_corners_reset_button").performClick()
      composeTestRule.waitForIdle()
      composeTestRule.onNodeWithTag("manual_corners_confirm_button").performClick()
      composeTestRule.waitForIdle()
      assertEquals(initial.topLeft.x, confirmedQuad!!.topLeft.x, 0.002f)

      // Retake button invokes callback
      composeTestRule.onNodeWithTag("manual_corners_retake_button").performClick()
      composeTestRule.waitForIdle()
      assertTrue(retakeCalled)
    } finally {
      if (!bmp.isRecycled) bmp.recycle()
    }
  }

  @Test
  fun `reconstructed thumb occluded blank card widens ratio gate and preserves overlapping thumb pixels`(): Unit =
    runBlocking {
      val context = ApplicationProvider.getApplicationContext<Context>()
      val (bmp, trueQuad) = createThumbOccludedBlankCardBitmap()
      // Simulate raw un-reconstructed ref quad diverging on bottom edge (areaRatio ~0.79: outside [0.90..1.03], inside [0.55..1.10])
      val thumbClippedRefQuad =
        DetectedCardQuad(
          topLeft = trueQuad.topLeft,
          topRight = trueQuad.topRight,
          bottomRight = PointF2D(trueQuad.bottomRight.x, trueQuad.bottomRight.y + 0.14f),
          bottomLeft = PointF2D(trueQuad.bottomLeft.x, trueQuad.bottomLeft.y + 0.14f),
        )
      try {
        // Without reconstructedFromPartialEdges=true, ratio ~0.79 is rejected outside [0.90..1.03]
        val strictOut =
          BlankCardProcessor.renderPrintedCard(
            context = context,
            source = bmp,
            target = BlankCardProcessor.VerifiedBlankCardTarget(
              quad = trueQuad,
              refinedFromContour = true,
              realRefQuad = thumbClippedRefQuad,
              reconstructedFromPartialEdges = false,
            ),
            chosenCard = PlayingCard(Suit.HEARTS, Rank.EIGHT),
            recordDebugPack = false,
          )
        assertFalse("Strict [0.90..1.03] should reject wide ref discrepancy", strictOut.reviewPassed)
        if (!strictOut.resultBitmap.isRecycled) strictOut.resultBitmap.recycle()

        // With reconstructedFromPartialEdges=true (and manual 4 corners), [0.55..1.10] passes while keeping handCoreDiff == 0
        val wideOut =
          BlankCardProcessor.renderPrintedCard(
            context = context,
            source = bmp,
            target = BlankCardProcessor.VerifiedBlankCardTarget(
              quad = trueQuad,
              refinedFromContour = true,
              realRefQuad = thumbClippedRefQuad,
              reconstructedFromPartialEdges = true,
            ),
            chosenCard = PlayingCard(Suit.HEARTS, Rank.EIGHT),
            recordDebugPack = false,
          )
        assertTrue("Expected reconstructed blank card render to pass: ${wideOut.failureReason}", wideOut.reviewPassed)
        assertTrue("Expected widened ratio < 0.90, got ${wideOut.review!!.faceToRealQuadAreaRatio}", wideOut.review!!.faceToRealQuadAreaRatio < 0.90)
        assertEquals("Overlapping thumb core pixels must remain untouched", 0, wideOut.review!!.changedHandCorePixels)
        if (!wideOut.resultBitmap.isRecycled) wideOut.resultBitmap.recycle()
      } finally {
        if (!bmp.isRecycled) bmp.recycle()
      }
    }
}
