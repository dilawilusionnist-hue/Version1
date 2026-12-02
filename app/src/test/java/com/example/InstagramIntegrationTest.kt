package com.example

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import com.example.data.InstagramShareTarget
import com.example.guide.GuideContentRepository
import com.example.guide.GuideLanguage
import com.example.instagram.InstagramApiResult
import com.example.instagram.InstagramErrorCode
import com.example.instagram.InstagramGraphApiClient
import com.example.instagram.InstagramImagePreparer
import com.example.instagram.InstagramSettings
import com.example.instagram.SecureInstagramTokenStore
import com.example.model.GalleryPhoto
import com.example.model.PipelineTimings
import com.example.viewmodel.AppDestination
import com.example.viewmodel.MagicViewModel
import com.example.viewmodel.PerformanceStage
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class InstagramIntegrationTest {

  private lateinit var server: MockWebServer
  private lateinit var context: Context

  @Before
  fun setUp() {
    context = ApplicationProvider.getApplicationContext()
    server = MockWebServer()
    server.start()
  }

  @After
  fun tearDown() {
    server.shutdown()
  }

  private fun newClient(clockMs: () -> Long = { 1_700_000_000_000L }): InstagramGraphApiClient {
    val baseUrl = server.url("/").toString().trimEnd('/')
    return InstagramGraphApiClient(
      httpClient = OkHttpClient(),
      graphInstagramBaseUrl = baseUrl,
      cloudinaryBaseUrl = baseUrl,
      clockMs = clockMs,
    )
  }

  @Test
  fun `testInstagramConnection sends url-encoded access_token query param, skips API when empty, and exposes raw error without token`(): Unit =
    runBlocking {
      val client = newClient()

      // Empty or whitespace-only token must fail locally with 0 API calls
      val emptyRes = client.testInstagramConnection("  \n \r  ")
      assertTrue(emptyRes is InstagramApiResult.Failure)
      assertEquals("Access token field is empty", (emptyRes as InstagramApiResult.Failure).message)
      assertEquals(0, server.requestCount)

      server.enqueue(
        MockResponse()
          .setResponseCode(200)
          .setBody("""{"user_id":"17841400001","username":"the_dw_magic","account_type":"MEDIA_CREATOR"}"""),
      )

      // Token with accidental spaces & line breaks must be trimmed/stripped cleanly and passed via query param
      val ok = client.testInstagramConnection("  ig_long_lived_\ntoken+123 \r\n ")
      assertTrue(ok is InstagramApiResult.Success)
      val profile = (ok as InstagramApiResult.Success).data
      assertEquals("17841400001", profile.userId)
      assertEquals("the_dw_magic", profile.username)
      assertEquals("MEDIA_CREATOR", profile.accountType)

      val req = server.takeRequest()
      assertEquals("/v26.0/me", req.requestUrl!!.encodedPath)
      assertEquals("user_id,username", req.requestUrl!!.queryParameter("fields"))
      assertEquals("ig_long_lived_token+123", req.requestUrl!!.queryParameter("access_token"))
      assertTrue(
        "Token '+' must be URL-encoded inside raw query",
        req.requestUrl!!.encodedQuery!!.contains("access_token=ig_long_lived_token%2B123"),
      )

      // API error exposes raw HTTP status, code, and message below friendly error, redacting token
      server.enqueue(
        MockResponse()
          .setResponseCode(400)
          .setBody("""{"error":{"message":"Unsupported get request. Object does not exist. ig_secret_tok","code":100}}"""),
      )
      val errRes = client.testInstagramConnection("ig_secret_tok")
      assertTrue(errRes is InstagramApiResult.Failure)
      val failure = errRes as InstagramApiResult.Failure
      assertFalse(failure.message.contains("ig_secret_tok"))
      val rawDetail = failure.rawDetail
      assertNotNull(rawDetail)
      assertTrue(rawDetail!!.contains("HTTP 400"))
      assertTrue(rawDetail.contains("100"))
      assertTrue(rawDetail.contains("Unsupported get request. Object does not exist."))
      assertFalse(rawDetail.contains("ig_secret_tok"))
    }

  @Test
  fun `testCloudinaryUpload sends multipart jpeg with unsigned preset and parses secure_url`(): Unit =
    runBlocking {
      val client = newClient()
      server.enqueue(
        MockResponse()
          .setResponseCode(200)
          .setBody("""{"secure_url":"https://res.cloudinary.com/demo/image/upload/v1/ping.jpg"}"""),
      )

      val ok = client.testCloudinaryUpload("demo_cloud", "unsigned_preset", context.cacheDir)
      assertTrue(ok is InstagramApiResult.Success)
      assertEquals(
        "https://res.cloudinary.com/demo/image/upload/v1/ping.jpg",
        (ok as InstagramApiResult.Success).data,
      )
      val req = server.takeRequest()
      assertEquals("/v1_1/demo_cloud/image/upload", req.requestUrl!!.encodedPath)
      val multipartBody = req.body.readUtf8()
      assertTrue(multipartBody.contains("unsigned_preset"))
      assertTrue(multipartBody.contains("image/jpeg"))

      server.enqueue(
        MockResponse()
          .setResponseCode(400)
          .setBody("""{"error":{"message":"Upload preset not found"}}"""),
      )
      val fail = client.testCloudinaryUpload("demo_cloud", "bad_preset", context.cacheDir)
      assertTrue(fail is InstagramApiResult.Failure)
      assertEquals("Upload preset not found", (fail as InstagramApiResult.Failure).message)
    }

  @Test
  fun `refreshTokenIfNeeded refreshes between 24h and 60d and flags expired tokens`(): Unit =
    runBlocking {
      val now = 1_700_000_000_000L
      val client = newClient { now }

      // Fresh token (< 24h) -> skipped
      val fresh =
        InstagramSettings(
          instagramUserId = "1784",
          instagramAccessToken = "tok_fresh",
          cloudinaryCloudName = "cloud",
          cloudinaryUploadPreset = "preset",
          tokenAddedAtEpochMs = now - 2_000_000L,
          tokenExpiresAtEpochMs = now + 50L * InstagramSettings.ONE_DAY_MS,
        )
      assertFalse(fresh.shouldRefreshToken(now))
      val freshRes = client.refreshTokenIfNeeded(fresh)
      assertTrue(freshRes is InstagramApiResult.Success)
      assertEquals("tok_fresh", (freshRes as InstagramApiResult.Success).data.instagramAccessToken)
      assertEquals(0, server.requestCount)

      // Token older than 24h and under 60d -> calls ig_refresh_token
      val dueForRefresh =
        fresh.copy(
          instagramAccessToken = "tok_old",
          tokenAddedAtEpochMs = now - 3L * InstagramSettings.ONE_DAY_MS,
          tokenExpiresAtEpochMs = now + 57L * InstagramSettings.ONE_DAY_MS,
        )
      assertTrue(dueForRefresh.shouldRefreshToken(now))
      server.enqueue(
        MockResponse()
          .setResponseCode(200)
          .setBody("""{"access_token":"tok_refreshed_60d","token_type":"bearer","expires_in":5184000}"""),
      )
      val refreshedRes = client.refreshTokenIfNeeded(dueForRefresh)
      assertTrue(refreshedRes is InstagramApiResult.Success)
      val refreshedSettings = (refreshedRes as InstagramApiResult.Success).data
      assertEquals("tok_refreshed_60d", refreshedSettings.instagramAccessToken)
      assertEquals(now, refreshedSettings.tokenAddedAtEpochMs)
      assertEquals(now + 5_184_000_000L, refreshedSettings.tokenExpiresAtEpochMs)

      val req = server.takeRequest()
      assertEquals("/refresh_access_token", req.requestUrl!!.encodedPath)
      assertEquals("ig_refresh_token", req.requestUrl!!.queryParameter("grant_type"))
      assertEquals("tok_old", req.requestUrl!!.queryParameter("access_token"))

      // Expired token -> explicit error message
      val expired =
        fresh.copy(
          tokenAddedAtEpochMs = now - 62L * InstagramSettings.ONE_DAY_MS,
          tokenExpiresAtEpochMs = now - 2L * InstagramSettings.ONE_DAY_MS,
        )
      assertTrue(expired.isExpired(now))
      val expiredRes = client.refreshTokenIfNeeded(expired)
      assertTrue(expiredRes is InstagramApiResult.Failure)
      assertEquals(InstagramErrorCode.TOKEN_EXPIRED, (expiredRes as InstagramApiResult.Failure).code)
      assertEquals(
        "Token expired: generate a new one from the Meta dashboard",
        expiredRes.message,
      )
    }

  @Test
  fun `feed and story publishing via v26 Graph API uploads, polls, publishes, and maps errors`(): Unit =
    runBlocking {
      val now = 1_700_000_000_000L
      val client = newClient { now }
      val settings =
        InstagramSettings(
          instagramUserId = "17841400999",
          instagramAccessToken = "long_tok",
          cloudinaryCloudName = "demo_cloud",
          cloudinaryUploadPreset = "unsigned_preset",
          defaultCaption = "Default Magic Caption",
          tokenAddedAtEpochMs = now - 1_000L,
          tokenExpiresAtEpochMs = now + 59L * InstagramSettings.ONE_DAY_MS,
          verifiedUsername = "dw_creator",
        )
      val tempPhoto =
        File(context.cacheDir, "ig_publish_test.jpg").apply {
          FileOutputStream(this).use {
            it.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte()))
          }
        }

      try {
        server.enqueue(
          MockResponse()
            .setResponseCode(200)
            .setBody("""{"secure_url":"https://res.cloudinary.com/demo/image/upload/v1/card.jpg"}"""),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":"creation_feed_1"}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"status_code":"IN_PROGRESS"}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"status_code":"FINISHED"}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":"published_media_1"}"""))

        val feedRes =
          client.publishImage(
            settings = settings,
            preparedUploadFile = tempPhoto,
            target = InstagramShareTarget.FEED,
            pollIntervalMs = 5L,
          )
        assertTrue(feedRes is InstagramApiResult.Success)
        assertEquals("published_media_1", (feedRes as InstagramApiResult.Success).data.mediaId)

        val rUpload = server.takeRequest()
        assertEquals("/v1_1/demo_cloud/image/upload", rUpload.requestUrl!!.encodedPath)

        val rCreateFeed = server.takeRequest()
        assertEquals("/v26.0/17841400999/media", rCreateFeed.requestUrl!!.encodedPath)
        assertEquals("Bearer long_tok", rCreateFeed.getHeader("Authorization"))
        val feedBody = java.net.URLDecoder.decode(rCreateFeed.body.readUtf8(), "UTF-8")
        assertTrue(feedBody.contains("https://res.cloudinary.com"))
        assertTrue(feedBody.contains("Default Magic Caption"))
        assertFalse(feedBody.contains("STORIES"))

        server.takeRequest() // IN_PROGRESS
        server.takeRequest() // FINISHED
        val rPubFeed = server.takeRequest()
        assertEquals("/v26.0/17841400999/media_publish", rPubFeed.requestUrl!!.encodedPath)
        assertEquals("Bearer long_tok", rPubFeed.getHeader("Authorization"))
        assertTrue(rPubFeed.body.readUtf8().contains("creation_feed_1"))

        // Rate limit / unreachable URL error mapping
        server.enqueue(
          MockResponse()
            .setResponseCode(200)
            .setBody("""{"secure_url":"https://res.cloudinary.com/demo/image/upload/v1/err.jpg"}"""),
        )
        server.enqueue(
          MockResponse()
            .setResponseCode(400)
            .setBody("""{"error":{"message":"Only photo or video accepted; image_url could not be fetched","code":9004}}"""),
        )
        val urlErr =
          client.publishImage(
            settings = settings,
            preparedUploadFile = tempPhoto,
            target = InstagramShareTarget.STORY,
            pollIntervalMs = 1L,
          )
        assertTrue(urlErr is InstagramApiResult.Failure)
        assertEquals(InstagramErrorCode.IMAGE_URL_UNREACHABLE, (urlErr as InstagramApiResult.Failure).code)
      } finally {
        tempPhoto.delete()
      }
    }

  @Test
  fun `feed image preparer pads 5 to 7 and 3 to 4 to 4 to 5 upload copy without touching gallery original`() {
    val galleryDir = File(context.cacheDir, "gallery_untouched_test").apply { mkdirs() }
    val sourceFile = File(galleryDir, "photo_5x7.jpg")
    val srcBmp = Bitmap.createBitmap(500, 700, Bitmap.Config.ARGB_8888).apply {
      eraseColor(Color.rgb(30, 80, 140))
    }
    FileOutputStream(sourceFile).use { out ->
      srcBmp.compress(Bitmap.CompressFormat.JPEG, 95, out)
    }
    srcBmp.recycle()

    val originalBytes = sourceFile.readBytes()
    val prepared =
      InstagramImagePreparer.prepareUploadCopy(
        sourceFile = sourceFile,
        cacheDir = context.cacheDir,
        target = InstagramShareTarget.FEED,
      )
    try {
      assertNotNull(prepared)
      assertTrue(prepared!!.length() in 1L until InstagramImagePreparer.MAX_UPLOAD_BYTES)

      val preparedBmp = BitmapFactory.decodeFile(prepared.absolutePath)
      assertNotNull(preparedBmp)
      val ratio = preparedBmp!!.width.toFloat() / preparedBmp.height.toFloat()
      assertTrue("Expected 4:5 ratio ~0.80, got $ratio", abs(ratio - 0.80f) < 0.02f)
      preparedBmp.recycle()

      // Original gallery file must stay byte-for-byte untouched
      assertArrayEquals(originalBytes, sourceFile.readBytes())
    } finally {
      prepared?.delete()
      sourceFile.delete()
      galleryDir.delete()
    }
  }

  @Test
  fun `instagram settings store persists fields, warns under 7 days, and clears cleanly`() {
    val prefs = context.getSharedPreferences("test_ig_prefs_${System.nanoTime()}", Context.MODE_PRIVATE)
    var clock = 1_700_000_000_000L
    val store = SecureInstagramTokenStore(context, clockMs = { clock }, prefsOverride = prefs)

    val saved =
      store.saveSettings(
        instagramUserId = " 1784001 ",
        instagramAccessToken = " secret_tok_abc ",
        cloudinaryCloudName = " my_cloud ",
        cloudinaryUploadPreset = " my_preset ",
        defaultCaption = " Mind-Print #magic ",
      )
    assertEquals("1784001", saved.instagramUserId)
    assertEquals("secret_tok_abc", saved.instagramAccessToken)
    assertEquals("my_cloud", saved.cloudinaryCloudName)
    assertEquals("my_preset", saved.cloudinaryUploadPreset)
    assertEquals("Mind-Print #magic", saved.defaultCaption)
    assertTrue(saved.isConfigured)
    assertFalse(saved.isExpiringSoon(clock))

    // 55 days later -> 5 days remaining -> warning triggers
    val fiftyFiveDaysLater = clock + 55L * InstagramSettings.ONE_DAY_MS
    assertTrue(saved.isExpiringSoon(fiftyFiveDaysLater))
    assertEquals(5, saved.daysRemaining(fiftyFiveDaysLater))

    store.updateVerifiedProfile(username = "dw_stage", accountType = "BUSINESS")
    assertEquals("dw_stage", store.getSettings().verifiedUsername)

    store.clearAll()
    val cleared = store.getSettings()
    assertFalse(cleared.isConfigured)
    assertEquals("", cleared.instagramAccessToken)
  }

  @Test
  fun `guide content covers 12 localized steps and parses steps json overrides`() {
    assertEquals(12, GuideContentRepository.STEPS.size)
    GuideContentRepository.STEPS.forEachIndexed { idx, step ->
      assertEquals(idx + 1, step.number)
      assertTrue(step.title.en.isNotBlank())
      assertTrue(step.title.ar.isNotBlank())
      assertTrue(step.body.en.isNotBlank())
      assertTrue(step.body.ar.isNotBlank())
      assertTrue(step.defaultCalloutsEn.isNotEmpty())
      assertTrue(step.defaultCalloutsAr.isNotEmpty())
    }
    assertEquals(GuideLanguage.AR, GuideLanguage.fromCode("ar"))
    assertEquals(GuideLanguage.EN, GuideLanguage.fromCode("en"))

    val json =
      """
      [
        {
          "image": "tutorial_04.png",
          "callouts": [
            {"x": 50, "y": 25, "label": "Hint Bar"},
            {"x": 50, "y": 55, "label": "Green Zone"}
          ]
        }
      ]
      """.trimIndent()
    val parsed = GuideContentRepository.parseStepsJson(json)
    assertEquals(2, parsed["tutorial_04.png"]?.size)
    assertEquals("Hint Bar", parsed["tutorial_04.png"]?.first()?.label)
  }

  @Test
  fun `after unlock background reveal stage gates Result and guide passcode lock prompts when enabled`() {
    val vm = MagicViewModel(ApplicationProvider.getApplicationContext())
    val dummyPhoto =
      GalleryPhoto(
        id = "perf_test.jpg",
        filePath = File(context.cacheDir, "dummy.jpg").absolutePath,
        timestampMillis = 1_700_000_000_000L,
        isPerformancePhoto = true,
      )
    val timings = PipelineTimings(10, 20, 30, 15, 75)

    val field = MagicViewModel::class.java.getDeclaredField("_destination").apply { isAccessible = true }
    @Suppress("UNCHECKED_CAST")
    val destFlow = field.get(vm) as MutableStateFlow<AppDestination>
    destFlow.value =
      AppDestination.Performance(PerformanceStage.AfterUnlockBackground(dummyPhoto, timings))

    assertTrue(
      (vm.destination.value as AppDestination.Performance).stage is PerformanceStage.AfterUnlockBackground,
    )
    vm.onAfterUnlockBackgroundTapped()
    assertEquals(
      AppDestination.Performance(PerformanceStage.Result(dummyPhoto, timings)),
      vm.destination.value,
    )

    // Guide opens directly by default (protectGuideWithPasscode = false)
    assertNull(vm.statusBanner.value)
    vm.openGuide(fromOptions = false)
    assertTrue(vm.destination.value is AppDestination.Guide)
    vm.closeGuide()
    assertEquals(AppDestination.Home, vm.destination.value)

    // When protectGuideWithPasscode is ON, openGuide triggers passcode dialog first
    vm.setProtectGuideWithPasscode(true)
    val deadline = System.currentTimeMillis() + 3_000L
    while (!vm.protectGuideWithPasscode.value && System.currentTimeMillis() < deadline) {
      org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
      Thread.sleep(20)
    }
    assertTrue("Expected protectGuideWithPasscode to emit true", vm.protectGuideWithPasscode.value)

    vm.openGuide(fromOptions = true)
    assertTrue(vm.showGuidePasscodePrompt.value)
    vm.onGuidePasscodeUnlocked()
    assertFalse(vm.showGuidePasscodePrompt.value)
    assertTrue(vm.destination.value is AppDestination.Guide)
    vm.closeGuide()
    assertEquals(AppDestination.Options, vm.destination.value)
  }

  @Test
  fun `viewmodel save confirmation shows only token length and test rejects empty saved token`() {
    val vm = MagicViewModel(ApplicationProvider.getApplicationContext())
    vm.clearInstagramCredentials()
    vm.testInstagramConnection()

    val emptyResult = vm.instagramTestResult.value
    assertTrue(emptyResult is com.example.instagram.InstagramConnectionTestResult.Failure)
    assertEquals(
      "Access token field is empty",
      (emptyResult as com.example.instagram.InstagramConnectionTestResult.Failure).message,
    )

    vm.saveInstagramPublishingSettings(
      instagramUserId = " 178414001 ",
      instagramAccessToken = " tok_abc\n123 \r\n ",
      cloudinaryCloudName = " my_cloud ",
      cloudinaryUploadPreset = " my_preset ",
      defaultCaption = " Cap ",
      explicitSave = true,
    )
    assertEquals("tok_abc123", vm.instagramSettings.value.instagramAccessToken)
    assertEquals("Token saved: 10 chars", vm.instagramSaveConfirmation.value)
    assertEquals("Saved (Token saved: 10 chars)", vm.statusBanner.value)
    vm.clearInstagramCredentials()
  }
}
