package com.example

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.os.Build
import androidx.exifinterface.media.ExifInterface
import androidx.test.core.app.ApplicationProvider
import com.example.data.MagicRepository
import com.example.magic.BlankCardProcessor
import com.example.magic.MagicPipelineConstants
import com.example.magic.PipelineVerifier
import com.example.model.PlayingCard
import com.example.model.Rank
import com.example.model.Suit
import com.example.viewmodel.AppDestination
import com.example.viewmodel.MagicViewModel
import com.example.viewmodel.PerformanceStage
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GalleryFlowTest {

  private fun createCardSceneBitmap(
    width: Int,
    height: Int,
    cardCenterXFrac: Float,
    cardCenterYFrac: Float,
    cardWidthPx: Float,
    cardHeightPx: Float,
    tiltDeg: Float = 0f,
    bgColor: Int = Color.rgb(36, 40, 48),
    cardColor: Int = Color.rgb(232, 232, 228),
    drawThumbOnBottomEdge: Boolean = false,
    drawScreenshotChrome: Boolean = false,
  ): Bitmap {
    val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bmp)
    canvas.drawColor(bgColor)

    val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    if (drawScreenshotChrome) {
      // Top status bar + app toolbar
      bgPaint.color = Color.rgb(18, 18, 22)
      canvas.drawRect(0f, 0f, width.toFloat(), height * 0.08f, bgPaint)
      bgPaint.color = Color.rgb(220, 220, 225)
      bgPaint.textSize = width * 0.032f
      canvas.drawText("14:34", width * 0.06f, height * 0.03f, bgPaint)
      canvas.drawText("Gallery Screenshot", width * 0.25f, height * 0.065f, bgPaint)
      // Bottom Android nav bar + app strip
      bgPaint.color = Color.rgb(16, 16, 20)
      canvas.drawRect(0f, height * 0.90f, width.toFloat(), height.toFloat(), bgPaint)
      bgPaint.color = Color.rgb(65, 65, 74)
      canvas.drawRect(width * 0.12f, height * 0.92f, width * 0.88f, height * 0.955f, bgPaint)
    } else {
      // Subtle textured desk patches so background isn't flat zero-Laplacian
      bgPaint.color = Color.rgb(52, 44, 38)
      canvas.drawRect(0f, height * 0.65f, width.toFloat(), height.toFloat(), bgPaint)
      bgPaint.color = Color.rgb(44, 48, 56)
      canvas.drawCircle(width * 0.15f, height * 0.22f, width * 0.12f, bgPaint)
    }

    canvas.save()
    canvas.translate(width * cardCenterXFrac, height * cardCenterYFrac)
    canvas.rotate(tiltDeg)
    val cardPaint =
      Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = cardColor
        style = Paint.Style.FILL
      }
    val cornerR = cardWidthPx * 0.03f
    canvas.drawRoundRect(
      -cardWidthPx * 0.5f,
      -cardHeightPx * 0.5f,
      cardWidthPx * 0.5f,
      cardHeightPx * 0.5f,
      cornerR,
      cornerR,
      cardPaint,
    )

    if (drawThumbOnBottomEdge) {
      val thumbPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
          color = Color.rgb(198, 138, 108)
          style = Paint.Style.FILL
        }
      canvas.drawRoundRect(
        -cardWidthPx * 0.16f,
        cardHeightPx * 0.36f,
        cardWidthPx * 0.16f,
        cardHeightPx * 0.62f,
        cardWidthPx * 0.12f,
        cardWidthPx * 0.12f,
        thumbPaint,
      )
    }
    canvas.restore()
    return bmp
  }

  private fun saveTempImage(dir: File, name: String, bmp: Bitmap, format: Bitmap.CompressFormat): File {
    val f = File(dir, name)
    FileOutputStream(f).use { out ->
      bmp.compress(format, 92, out)
    }
    return f
  }

  private suspend fun waitUntilNotDetecting(vm: MagicViewModel, timeoutMs: Long = 10_000L) {
    val start = System.currentTimeMillis()
    while (System.currentTimeMillis() - start < timeoutMs) {
      val dest = vm.destination.value
      if (dest is AppDestination.Performance && dest.stage !is PerformanceStage.Detecting) {
        return
      }
      delay(40)
    }
  }

  private suspend fun waitUntilResult(vm: MagicViewModel, timeoutMs: Long = 12_000L) {
    val start = System.currentTimeMillis()
    while (System.currentTimeMillis() - start < timeoutMs) {
      val dest = vm.destination.value
      if (dest is AppDestination.Performance &&
        (dest.stage is PerformanceStage.AfterUnlockBackground || dest.stage is PerformanceStage.Result)
      ) {
        return
      }
      delay(40)
    }
  }

  @Test
  fun `exif orientation matrix handles all 8 EXIF orientations and decode downscales high-res phone camera image to ~2000px with cache fallback`(): Unit =
    runBlocking {
      val context = ApplicationProvider.getApplicationContext<Context>()
      val repo = MagicRepository(context)

      // Verify EXIF matrix builder produces valid non-null matrices for rotated/flipped tags
      listOf(
        ExifInterface.ORIENTATION_ROTATE_90,
        ExifInterface.ORIENTATION_ROTATE_180,
        ExifInterface.ORIENTATION_ROTATE_270,
        ExifInterface.ORIENTATION_FLIP_HORIZONTAL,
        ExifInterface.ORIENTATION_FLIP_VERTICAL,
        ExifInterface.ORIENTATION_TRANSPOSE,
        ExifInterface.ORIENTATION_TRANSVERSE,
      ).forEach { orientation ->
        assertNotNull("Missing EXIF matrix for $orientation", MagicRepository.buildExifOrientationMatrix(orientation))
      }

      // High-res landscape raw image (2800x2100) tagged EXIF ROTATE_90 -> must orient to portrait 1500x2000
      val rawBmp =
        createCardSceneBitmap(
          width = 2800,
          height = 2100,
          cardCenterXFrac = 0.50f,
          cardCenterYFrac = 0.50f,
          cardWidthPx = 800f,
          cardHeightPx = 560f,
        )
      val jpegFile = saveTempImage(context.cacheDir, "test_exif_90.jpg", rawBmp, Bitmap.CompressFormat.JPEG)
      rawBmp.recycle()

      val exif = ExifInterface(jpegFile.absolutePath)
      exif.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
      exif.saveAttributes()

      // Test content URI path (cache copy fallback when stream isn't reopenable / file path unavailable)
      val jpegBytes = jpegFile.readBytes()
      val contentUri = Uri.parse("content://com.example.test/one_shot_camera_photo.jpg")
      shadowOf(context.contentResolver).registerInputStream(
        contentUri,
        ByteArrayInputStream(jpegBytes),
      )

      // First decode via local file URI (verifies BitmapFactory + EXIF + ~2000 px downscale)
      val fileDecoded = repo.decodePickedPhotoForPerformance(Uri.fromFile(jpegFile))
      assertTrue(
        "Expected Success from EXIF-rotated file, got $fileDecoded",
        fileDecoded is MagicRepository.GalleryDecodeResult.Success,
      )
      val okFile = fileDecoded as MagicRepository.GalleryDecodeResult.Success
      assertEquals(MagicPipelineConstants.GALLERY_WORKING_PHOTO_MAX_DIM, max(okFile.bitmap.width, okFile.bitmap.height))
      assertTrue(
        "Expected EXIF 90 to orient 2800x2100 -> portrait height > width, got ${okFile.bitmap.width}x${okFile.bitmap.height}",
        okFile.bitmap.height > okFile.bitmap.width,
      )
      okFile.bitmap.recycle()

      // Decode via content URI (cache copy + decode path)
      val uriDecoded = repo.decodePickedPhotoForPerformance(contentUri)
      assertTrue("Expected content URI decode to succeed", uriDecoded is MagicRepository.GalleryDecodeResult.Success)
      (uriDecoded as MagicRepository.GalleryDecodeResult.Success).bitmap.recycle()

      jpegFile.delete()
    }

  @Test
  fun `corrupt or unreadable URI returns exact bad-format error reason and never rejects silently`(): Unit =
    runBlocking {
      val context = ApplicationProvider.getApplicationContext<Context>()
      val repo = MagicRepository(context)
      val vm = MagicViewModel(ApplicationProvider.getApplicationContext())

      val missingUri = Uri.parse("content://com.example.missing/does_not_exist.heic")
      val decodeRes = repo.decodePickedPhotoForPerformance(missingUri)
      assertTrue(decodeRes is MagicRepository.GalleryDecodeResult.Failure)
      val fail = decodeRes as MagicRepository.GalleryDecodeResult.Failure
      assertTrue(fail.userMessage.contains("Image could not be read (format)"))

      // Also verify corrupt non-image bytes fail cleanly with bad-format message
      val corruptFile = File(context.cacheDir, "corrupt_bytes.jpg").apply {
        writeText("NOT_A_VALID_JPEG_OR_HEIC_PAYLOAD")
      }
      try {
        val corruptRes = repo.decodePickedPhotoForPerformance(Uri.fromFile(corruptFile))
        assertTrue("Corrupt file must fail with bad format, got $corruptRes", corruptRes is MagicRepository.GalleryDecodeResult.Failure)
      } finally {
        corruptFile.delete()
      }

      vm.openPerformance()
      vm.onGalleryPhotoPicked(missingUri)
      waitUntilNotDetecting(vm)
      val dest = vm.destination.value as AppDestination.Performance
      assertTrue(dest.stage is PerformanceStage.DetectionFailed)
      val msg = (dest.stage as PerformanceStage.DetectionFailed).message
      assertTrue("Expected bad format error with tip, got: $msg", msg.contains("Image could not be read (format)"))
    }

  @Test
  fun `gallery detection supports all 4 source scenarios - app camera, tilted phone photo with thumb, screenshot, and small WebP download`(): Unit =
    runBlocking {
      val context = ApplicationProvider.getApplicationContext<Context>()

      // Scenario 1: App camera sample photo picked via gallery
      val (sampleBmp, _) = PipelineVerifier.loadSampleBlankCardPhoto(context)
      try {
        val res1 = BlankCardProcessor.locateForGallery(sampleBmp)
        assertNotNull("Scenario 1 (app camera photo) must detect blank card (${res1.failingStage})", res1.target)
        val out1 =
          BlankCardProcessor.renderPrintedCard(
            context = context,
            source = sampleBmp,
            target = res1.target!!,
            chosenCard = PlayingCard(Suit.SPADES, Rank.ACE),
          )
        assertTrue(out1.coverageOk)
        out1.resultBitmap.recycle()
      } finally {
        sampleBmp.recycle()
      }

      // Scenario 2: Phone camera photo - off-center, tilted 18 degrees (> 10 deg camera limit), thumb overlapping border
      val phoneBmp =
        createCardSceneBitmap(
          width = 1800,
          height = 1350,
          cardCenterXFrac = 0.36f,
          cardCenterYFrac = 0.56f,
          cardWidthPx = 420f,
          cardHeightPx = 588f,
          tiltDeg = 18f,
          drawThumbOnBottomEdge = true,
        )
      try {
        val res2 = BlankCardProcessor.locateForGallery(phoneBmp)
        assertNotNull(
          "Scenario 2 (phone camera photo tilted 18 deg + thumb + off-center) must detect (${res2.failingStage})",
          res2.target,
        )
        val out2 =
          BlankCardProcessor.renderPrintedCard(
            context = context,
            source = phoneBmp,
            target = res2.target!!,
            chosenCard = PlayingCard(Suit.HEARTS, Rank.QUEEN),
          )
        assertTrue(out2.coverageOk)
        out2.resultBitmap.recycle()
      } finally {
        phoneBmp.recycle()
      }

      // Scenario 3: Screenshot PNG (1080x2200) with status bar + UI chrome around card (~8% of area)
      val screenBmp =
        createCardSceneBitmap(
          width = 1080,
          height = 2200,
          cardCenterXFrac = 0.58f,
          cardCenterYFrac = 0.44f,
          cardWidthPx = 375f,
          cardHeightPx = 525f,
          tiltDeg = -11f,
          drawScreenshotChrome = true,
        )
      val pngFile = saveTempImage(context.cacheDir, "test_screenshot.png", screenBmp, Bitmap.CompressFormat.PNG)
      screenBmp.recycle()
      try {
        val repo = MagicRepository(context)
        val decoded3 = repo.decodePickedPhotoForPerformance(Uri.fromFile(pngFile))
        assertTrue(decoded3 is MagicRepository.GalleryDecodeResult.Success)
        val ok3 = decoded3 as MagicRepository.GalleryDecodeResult.Success
        val res3 = BlankCardProcessor.locateForGallery(ok3.bitmap)
        assertNotNull("Scenario 3 (PNG screenshot with UI chrome) must detect card (${res3.failingStage})", res3.target)
        ok3.bitmap.recycle()
      } finally {
        pngFile.delete()
      }

      // Scenario 4: Downloaded WebP image where blank card is only ~4.2% of image area & tilted 20 deg
      val webpSrc =
        createCardSceneBitmap(
          width = 1600,
          height = 1200,
          cardCenterXFrac = 0.72f,
          cardCenterYFrac = 0.34f,
          cardWidthPx = 240f,
          cardHeightPx = 336f, // 240*336 / (1600*1200) = 4.2% (>= 3%)
          tiltDeg = 20f,
        )
      val webpFmt =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Bitmap.CompressFormat.WEBP_LOSSY
        else @Suppress("DEPRECATION") Bitmap.CompressFormat.WEBP
      val webpFile = saveTempImage(context.cacheDir, "test_download.webp", webpSrc, webpFmt)
      webpSrc.recycle()
      try {
        val repo = MagicRepository(context)
        val decoded4 = repo.decodePickedPhotoForPerformance(Uri.fromFile(webpFile))
        assertTrue("WebP download must decode", decoded4 is MagicRepository.GalleryDecodeResult.Success)
        val ok4 = decoded4 as MagicRepository.GalleryDecodeResult.Success
        val res4 = BlankCardProcessor.locateForGallery(ok4.bitmap)
        assertNotNull(
          "Scenario 4 (WebP download ~4.2% area, 20 deg tilt) must detect (${res4.failingStage})",
          res4.target,
        )
        ok4.bitmap.recycle()
      } finally {
        webpFile.delete()
      }
    }

  @Test
  fun `locateForGallery classifies too-small below 3 percent, too-dark-or-blurry, and not-found with exact failure reasons`() {
    // 1. Card too small (~1.4% of image area)
    val tinyBmp =
      createCardSceneBitmap(
        width = 1200,
        height = 900,
        cardCenterXFrac = 0.5f,
        cardCenterYFrac = 0.5f,
        cardWidthPx = 104f,
        cardHeightPx = 146f, // ~1.4%
      )
    val tinyRes = BlankCardProcessor.locateForGallery(tinyBmp)
    tinyBmp.recycle()
    assertEquals(BlankCardProcessor.GalleryLocateFailure.TOO_SMALL, tinyRes.failure)

    // 2. Photo too dark
    val darkBmp = Bitmap.createBitmap(800, 600, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(8, 8, 10)) }
    val darkRes = BlankCardProcessor.locateForGallery(darkBmp)
    darkBmp.recycle()
    assertEquals(BlankCardProcessor.GalleryLocateFailure.TOO_DARK_OR_BLURRY, darkRes.failure)

    // 3. No blank card (mid-tone colorful gradient/pattern, no 5:7 white card)
    val noCardBmp = Bitmap.createBitmap(800, 600, Bitmap.Config.ARGB_8888)
    val c = Canvas(noCardBmp)
    c.drawColor(Color.rgb(48, 72, 92))
    val p = Paint().apply { color = Color.rgb(180, 90, 60) }
    c.drawCircle(400f, 300f, 140f, p)
    val notFoundRes = BlankCardProcessor.locateForGallery(noCardBmp)
    noCardBmp.recycle()
    assertEquals(BlankCardProcessor.GalleryLocateFailure.NOT_FOUND, notFoundRes.failure)
  }

  @Test
  fun `end-to-end gallery flow runs loading, armed, blackout, lock PIN, reveal result, and hidden long-press debug export`(): Unit =
    runBlocking {
      val context = ApplicationProvider.getApplicationContext<Context>()
      val vm = MagicViewModel(ApplicationProvider.getApplicationContext())

      // A. Negative gallery flow + hidden long-press debug export on DetectionFailedScreen
      val darkBmp = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(6, 6, 8)) }
      val darkFile = saveTempImage(context.cacheDir, "vm_dark_test.jpg", darkBmp, Bitmap.CompressFormat.JPEG)
      darkBmp.recycle()

      vm.openPerformance()
      vm.onGalleryPhotoPicked(Uri.fromFile(darkFile))
      waitUntilNotDetecting(vm)
      darkFile.delete()

      val failedStage = (vm.destination.value as AppDestination.Performance).stage as PerformanceStage.DetectionFailed
      assertTrue(failedStage.message.contains("Photo too dark or blurry"))

      vm.exportDebugPipelineImages()
      delay(300)
      val debugDir = File(context.filesDir, "debug_pipeline")
      assertTrue(File(debugDir, MagicPipelineConstants.GALLERY_DEBUG_DECODED_NAME).exists())
      assertTrue(File(debugDir, MagicPipelineConstants.GALLERY_DEBUG_QUAD_NAME).exists())
      val stageFile = File(debugDir, MagicPipelineConstants.GALLERY_DEBUG_STAGE_NAME)
      assertTrue(stageFile.exists())
      assertTrue(stageFile.readText().contains("GALLERY_SCENE_TOO_DARK"))

      // B. Happy gallery flow -> Armed -> Volume Down -> Blackout -> PIN 0000 -> AfterUnlock -> Result
      val okScene =
        createCardSceneBitmap(
          width = 1600,
          height = 1200,
          cardCenterXFrac = 0.44f,
          cardCenterYFrac = 0.52f,
          cardWidthPx = 420f,
          cardHeightPx = 588f,
          tiltDeg = 16f,
        )
      val okFile = saveTempImage(context.cacheDir, "vm_ok_gallery.jpg", okScene, Bitmap.CompressFormat.JPEG)
      okScene.recycle()

      vm.retakePhoto()
      assertEquals(AppDestination.Performance(PerformanceStage.SourceChoice), vm.destination.value)
      vm.onGalleryPhotoPicked(Uri.fromFile(okFile))
      waitUntilNotDetecting(vm)
      okFile.delete()

      val armedDest = vm.destination.value as AppDestination.Performance
      assertTrue("Expected Armed stage after gallery detection, got ${armedDest.stage}", armedDest.stage is PerformanceStage.Armed)

      assertTrue(vm.onVolumeDownPressed())
      assertTrue((vm.destination.value as AppDestination.Performance).stage is PerformanceStage.Blackout)

      vm.onBlackScreenTapped()
      assertTrue((vm.destination.value as AppDestination.Performance).stage is PerformanceStage.FakeLockScreen)

      // Enter PIN 0000 (Joker)
      "0000".forEach { vm.onPinDigitPressed(it) }
      waitUntilResult(vm)

      val afterUnlock = vm.destination.value as AppDestination.Performance
      assertTrue(
        "Expected AfterUnlockBackground, got ${afterUnlock.stage}",
        afterUnlock.stage is PerformanceStage.AfterUnlockBackground,
      )
      vm.onAfterUnlockBackgroundTapped()
      val resultDest = vm.destination.value as AppDestination.Performance
      assertTrue("Expected Result stage, got ${resultDest.stage}", resultDest.stage is PerformanceStage.Result)
      val resultPhoto = (resultDest.stage as PerformanceStage.Result).photo
      assertTrue(File(resultPhoto.filePath).exists())
    }
}
