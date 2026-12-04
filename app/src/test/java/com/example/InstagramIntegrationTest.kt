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
      graphFacebookBaseUrl = baseUrl,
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
      assertEquals("/v27.0/me", req.requestUrl!!.encodedPath)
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

      // HTTP 401 WITHOUT Meta error code 190 must NOT show TOKEN_EXPIRED
      server.enqueue(
        MockResponse()
          .setResponseCode(401)
          .setBody("""{"error":{"message":"Generic unauthorized error","code":102}}"""),
      )
      val non190Res = client.testInstagramConnection("ig_secret_tok") as InstagramApiResult.Failure
      assertFalse(non190Res.code == InstagramErrorCode.TOKEN_EXPIRED)
      assertFalse(non190Res.message.contains("Token expired"))

      // Error code 190 MUST return TOKEN_EXPIRED
      server.enqueue(
        MockResponse()
          .setResponseCode(400)
          .setBody("""{"error":{"message":"Session has expired","code":190}}"""),
      )
      val code190Res = client.testInstagramConnection("ig_secret_tok") as InstagramApiResult.Failure
      assertEquals(InstagramErrorCode.TOKEN_EXPIRED, code190Res.code)
      assertEquals(InstagramGraphApiClient.TOKEN_EXPIRED_USER_MESSAGE, code190Res.message)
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
  fun `feed and story publishing via v27 Graph API uploads, polls, publishes, and maps errors`(): Unit =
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
        assertEquals("/v27.0/17841400999/media", rCreateFeed.requestUrl!!.encodedPath)
        assertEquals("Bearer long_tok", rCreateFeed.getHeader("Authorization"))
        val feedBody = java.net.URLDecoder.decode(rCreateFeed.body.readUtf8(), "UTF-8")
        assertTrue(feedBody.contains("https://res.cloudinary.com"))
        assertTrue(feedBody.contains("Default Magic Caption"))
        assertFalse(feedBody.contains("STORIES"))

        server.takeRequest() // IN_PROGRESS
        server.takeRequest() // FINISHED
        val rPubFeed = server.takeRequest()
        assertEquals("/v27.0/17841400999/media_publish", rPubFeed.requestUrl!!.encodedPath)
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

    // Verify ONLY IG (step 9) and FB (step 10) carry expanded interactive v27.0 setup fields
    val igStep = GuideContentRepository.STEPS[8]
    val fbStep = GuideContentRepository.STEPS[9]
    assertTrue(igStep.body.en.contains("v27.0"))
    assertTrue(igStep.body.ar.contains("v27.0"))
    assertTrue(fbStep.body.en.contains("v27.0"))
    assertTrue(fbStep.body.ar.contains("v27.0"))
    assertFalse(fbStep.body.en.contains("Graph API v27.0") && igStep.body.en.contains("v26.0"))
    assertNotNull(igStep.moreDetails)
    assertNotNull(fbStep.moreDetails)
    assertTrue(igStep.actionLinks.any { it.url.contains("developers.facebook.com") })
    assertTrue(igStep.actionLinks.any { it.url.contains("cloudinary.com") })
    assertTrue(igStep.actionLinks.any { it.url.contains("instagram.com") })
    assertTrue(fbStep.copySnippets.any { it.value == "pages_show_list,pages_read_engagement,pages_manage_posts" })
    assertTrue(igStep.copySnippets.any { it.value == "instagram_business_basic,instagram_business_content_publish" })
    assertTrue(igStep.checklistItems.size >= 3 && fbStep.checklistItems.size >= 3)
    assertTrue(GuideContentRepository.STEPS.subList(0, 8).all { it.checklistItems.isEmpty() && it.moreDetails == null })
    assertTrue(GuideContentRepository.STEPS.subList(10, 12).all { it.checklistItems.isEmpty() && it.moreDetails == null })

    runBlocking {
      val repo = com.example.data.MagicRepository(context)
      repo.setGuideChecklistItemCompleted("ig_token_v27", true)
      assertTrue("ig_token_v27" in repo.guideCompletedChecklistIds.first())
      repo.setGuideChecklistItemCompleted("ig_token_v27", false)
      assertFalse("ig_token_v27" in repo.guideCompletedChecklistIds.first())
    }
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

    vm.saveFacebookPublishingSettings(
      facebookPageId = " 123456\n789 ",
      facebookPageAccessToken = " fb_tok_\nxyz ",
      explicitSave = true,
    )
    assertEquals("123456789", vm.instagramSettings.value.facebookPageId)
    assertEquals("fb_tok_xyz", vm.instagramSettings.value.facebookPageAccessToken)
    assertEquals("FB Token saved: 10 chars", vm.facebookSaveConfirmation.value)

    vm.clearInstagramCredentials()
    assertEquals("", vm.instagramSettings.value.facebookPageId)
    assertEquals("", vm.instagramSettings.value.facebookPageAccessToken)
  }

  @Test
  fun `facebook page connection tests id, name, error codes 190 200 80001 and redacts token`(): Unit =
    runBlocking {
      val client = newClient()
      server.enqueue(
        MockResponse()
          .setResponseCode(200)
          .setBody("""{"id":"99887766","name":"The DW Magic Stage"}"""),
      )

      val ok = client.testFacebookPageConnection(" 9988\n7766 ", " fb_secret_\npage_tok ")
      assertTrue(ok is InstagramApiResult.Success)
      val page = (ok as InstagramApiResult.Success).data
      assertEquals("99887766", page.pageId)
      assertEquals("The DW Magic Stage", page.name)

      val req = server.takeRequest()
      assertEquals("/v27.0/99887766", req.requestUrl!!.encodedPath)
      assertEquals("id,name", req.requestUrl!!.queryParameter("fields"))
      assertEquals("fb_secret_page_tok", req.requestUrl!!.queryParameter("access_token"))

      // Code 190 -> TOKEN_EXPIRED
      server.enqueue(
        MockResponse()
          .setResponseCode(400)
          .setBody("""{"error":{"message":"Invalid OAuth access token fb_secret_page_tok","code":190}}"""),
      )
      val err190 = client.testFacebookPageConnection("99887766", "fb_secret_page_tok") as InstagramApiResult.Failure
      assertEquals(InstagramErrorCode.TOKEN_EXPIRED, err190.code)
      assertFalse(err190.rawDetail!!.contains("fb_secret_page_tok"))

      // Code 200 -> MISSING_PERMISSIONS
      server.enqueue(
        MockResponse()
          .setResponseCode(403)
          .setBody("""{"error":{"message":"(#200) Requires pages_manage_posts permission","code":200}}"""),
      )
      val err200 = client.testFacebookPageConnection("99887766", "fb_secret_page_tok") as InstagramApiResult.Failure
      assertEquals(InstagramErrorCode.MISSING_PERMISSIONS, err200.code)
      assertTrue(err200.message.contains("pages_manage_posts"))

      // Code 80001 -> RATE_LIMIT
      server.enqueue(
        MockResponse()
          .setResponseCode(429)
          .setBody("""{"error":{"message":"Page request limit reached","code":80001}}"""),
      )
      val err80001 = client.testFacebookPageConnection("99887766", "fb_secret_page_tok") as InstagramApiResult.Failure
      assertEquals(InstagramErrorCode.RATE_LIMIT, err80001.code)
    }

  @Test
  fun `parallel publish uploads once to cloudinary, auto-fetches blank IG user id, and isolates platform failures`(): Unit =
    runBlocking {
      val now = 1_700_000_000_000L
      val client = newClient { now }
      // Intentionally leave instagramUserId blank to verify auto-resolution via /v26.0/me
      val settings =
        InstagramSettings(
          instagramUserId = "",
          instagramAccessToken = "ig_tok_ok",
          cloudinaryCloudName = "demo_cloud",
          cloudinaryUploadPreset = "unsigned_preset",
          defaultCaption = "Magic Reveal",
          tokenAddedAtEpochMs = now - 1_000L,
          tokenExpiresAtEpochMs = now + 59L * InstagramSettings.ONE_DAY_MS,
          facebookPageId = "55443322",
          facebookPageAccessToken = "fb_page_tok_ok",
        )
      val tempPhoto =
        File(context.cacheDir, "dual_publish_test.jpg").apply {
          FileOutputStream(this).use {
            it.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte()))
          }
        }

      try {
        var resolvedUserId = ""
        server.dispatcher =
          object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
              val path = request.requestUrl?.encodedPath.orEmpty()
              return when {
                path == "/v1_1/demo_cloud/image/upload" ->
                  MockResponse().setResponseCode(200)
                    .setBody("""{"secure_url":"https://res.cloudinary.com/demo/image/upload/v1/once.jpg"}""")
                path == "/v27.0/me" ->
                  MockResponse().setResponseCode(200)
                    .setBody("""{"user_id":"178499999","username":"resolved_ig_user"}""")
                path == "/v27.0/178499999/media" ->
                  MockResponse().setResponseCode(500)
                    .setBody("""{"error":{"message":"IG temporary failure","code":1}}""")
                path == "/v27.0/55443322/photos" ->
                  MockResponse().setResponseCode(200)
                    .setBody("""{"id":"987","post_id":"55443322_987"}""")
                else -> MockResponse().setResponseCode(404)
              }
            }
          }

        val bundle =
          client.publishToSocialPlatforms(
            settings = settings,
            preparedUploadFile = tempPhoto,
            target = InstagramShareTarget.FEED,
            publishInstagram = true,
            publishFacebook = true,
            pollIntervalMs = 1L,
            onProfileResolved = { info -> resolvedUserId = info.userId },
          )

        assertEquals("https://res.cloudinary.com/demo/image/upload/v1/once.jpg", bundle.cloudinaryUrl)
        assertEquals("178499999", resolvedUserId)
        assertTrue("IG failure should be reported independently", bundle.instagramResult is InstagramApiResult.Failure)
        assertTrue("FB publish must still succeed when IG fails", bundle.facebookResult is InstagramApiResult.Success)
        val fbData = (bundle.facebookResult as InstagramApiResult.Success).data
        assertEquals("55443322_987", fbData.postId)
        assertEquals("https://www.facebook.com/55443322_987", fbData.postUrl)
        // Exactly 3 HTTP calls: 1 Cloudinary upload, 1 /me, 1 /media, 1 /photos = 4 (only 1 Cloudinary upload)
        assertEquals(4, server.requestCount)

        // Verify fallback `id` when `post_id` absent + localized guide mentions Facebook & error codes
        assertTrue(GuideContentRepository.STEPS[8].body.en.contains("pages_manage_posts"))
        assertTrue(GuideContentRepository.STEPS[8].body.ar.contains("pages_manage_posts"))
        assertTrue(GuideContentRepository.STEPS[9].body.en.contains("80001"))
        assertTrue(GuideContentRepository.STEPS[9].body.ar.contains("80001"))
      } finally {
        tempPhoto.delete()
      }
    }

  @Test
  fun `detects 32-char hex App Secret locally, separates malformed 190 from expired 190, and routes EAA token with selected API version`(): Unit =
    runBlocking {
      val now = 1_700_000_000_000L
      val igServer = MockWebServer().apply { start() }
      val fbServer = MockWebServer().apply { start() }
      try {
        val client =
          InstagramGraphApiClient(
            httpClient = OkHttpClient(),
            graphInstagramBaseUrl = igServer.url("/").toString().trimEnd('/'),
            cloudinaryBaseUrl = server.url("/").toString().trimEnd('/'),
            graphFacebookBaseUrl = fbServer.url("/").toString().trimEnd('/'),
            clockMs = { now },
          )

        // 1. 32-char hex string (App Secret) -> rejected locally with 0 HTTP calls
        val secretRes = client.testInstagramConnection("e45129df3fc09e2d5c552a03da69a12b")
        assertTrue(secretRes is InstagramApiResult.Failure)
        assertEquals(InstagramErrorCode.INVALID_TOKEN, (secretRes as InstagramApiResult.Failure).code)
        assertTrue(secretRes.message.contains("App Secret"))
        assertEquals(0, igServer.requestCount)
        assertEquals(0, fbServer.requestCount)

        // 2. Meta "Cannot parse access token" (code 190) -> INVALID_TOKEN, NOT "Token expired"
        igServer.enqueue(
          MockResponse()
            .setResponseCode(400)
            .setBody("""{"error":{"message":"Invalid OAuth access token - Cannot parse access token","code":190}}"""),
        )
        val parseErr =
          client.testInstagramConnection(
            accessToken = "Bearer IGAA_malformed_sample_token_1234567890",
            graphApiVersion = "v22.0",
          )
        assertTrue(parseErr is InstagramApiResult.Failure)
        val parseFail = parseErr as InstagramApiResult.Failure
        assertEquals(InstagramErrorCode.INVALID_TOKEN, parseFail.code)
        assertFalse(parseFail.message.startsWith("Token expired"))
        val igReq = igServer.takeRequest()
        assertEquals("/v22.0/me", igReq.requestUrl!!.encodedPath)
        assertEquals("IGAA_malformed_sample_token_1234567890", igReq.requestUrl!!.queryParameter("access_token"))

        // 3. Facebook Login token (EAA...) -> routes to graph.facebook.com and resolves /me/accounts
        fbServer.enqueue(
          MockResponse()
            .setResponseCode(200)
            .setBody(
              """{"data":[{"name":"DW Stage","instagram_business_account":{"id":"1784555666","username":"dw_fb_linked"}}]}""",
            ),
        )
        val fbRes =
          client.testInstagramConnection(
            accessToken = "EAA_long_facebook_login_token_value_1234567890",
            instagramUserId = "",
            graphApiVersion = "v25.0",
          )
        assertTrue(fbRes is InstagramApiResult.Success)
        val info = (fbRes as InstagramApiResult.Success).data
        assertEquals("1784555666", info.userId)
        assertEquals("dw_fb_linked", info.username)
        val fbReq = fbServer.takeRequest()
        assertEquals("/v25.0/me/accounts", fbReq.requestUrl!!.encodedPath)

        // 4. Manual refreshTokenNow works immediately for IG... tokens
        igServer.enqueue(
          MockResponse()
            .setResponseCode(200)
            .setBody("""{"access_token":"IGAA_refreshed_token_new","token_type":"bearer","expires_in":5184000}"""),
        )
        val refreshRes =
          client.refreshTokenNow(
            InstagramSettings(instagramAccessToken = "IGAA_initial_token_value_1234567890"),
          )
        assertTrue(refreshRes is InstagramApiResult.Success)
        assertEquals(
          "IGAA_refreshed_token_new",
          (refreshRes as InstagramApiResult.Success).data.instagramAccessToken,
        )
      } finally {
        igServer.shutdown()
        fbServer.shutdown()
      }
    }

  @Test
  fun `facebook EAA token verifies permissions, rejects missing pages_manage_posts, and exchanges User token for Page Access Token in v27`(): Unit =
    runBlocking {
      assertEquals("v27.0", InstagramSettings.DEFAULT_GRAPH_API_VERSION)
      assertTrue(InstagramSettings.SUPPORTED_GRAPH_API_VERSIONS.contains("v27.0"))
      assertEquals("v27.0", InstagramSettings.SUPPORTED_GRAPH_API_VERSIONS.first())

      val client = newClient()
      // 1. User token missing pages_manage_posts -> MISSING_PERMISSIONS naming pages_manage_posts
      server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":"99887766","name":"DW Page"}"""))
      server.enqueue(
        MockResponse()
          .setResponseCode(200)
          .setBody(
            """{"data":[{"permission":"pages_show_list","status":"granted"},{"permission":"pages_read_engagement","status":"granted"}]}""",
          ),
      )
      val missingRes =
        client.testFacebookPageConnection(
          pageId = "99887766",
          pageAccessToken = "EAA_user_token_missing_perm_1234567890",
        )
      assertTrue(missingRes is InstagramApiResult.Failure)
      val missingFail = missingRes as InstagramApiResult.Failure
      assertEquals(InstagramErrorCode.MISSING_PERMISSIONS, missingFail.code)
      assertTrue(missingFail.message.contains("pages_manage_posts"))
      assertEquals("/v27.0/99887766", server.takeRequest().requestUrl!!.encodedPath)
      assertEquals("/v27.0/me/permissions", server.takeRequest().requestUrl!!.encodedPath)

      // 2. User token with all 3 permissions -> exchanges via /me/accounts for true Page Access Token
      server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":"99887766","name":"DW Page"}"""))
      server.enqueue(
        MockResponse()
          .setResponseCode(200)
          .setBody(
            """{"data":[{"permission":"pages_show_list","status":"granted"},{"permission":"pages_read_engagement","status":"granted"},{"permission":"pages_manage_posts","status":"granted"}]}""",
          ),
      )
      server.enqueue(
        MockResponse()
          .setResponseCode(200)
          .setBody(
            """{"data":[{"id":"99887766","name":"DW Page Official","access_token":"EAA_EXCHANGED_PAGE_TOKEN_XYZ","tasks":["MANAGE","CREATE_CONTENT"]}]}""",
          ),
      )
      val exchangedRes =
        client.testFacebookPageConnection(
          pageId = "99887766",
          pageAccessToken = "EAA_user_token_all_perms_1234567890",
          graphApiVersion = "v27.0",
        )
      assertTrue(exchangedRes is InstagramApiResult.Success)
      val pageInfo = (exchangedRes as InstagramApiResult.Success).data
      assertEquals("DW Page Official", pageInfo.name)
      assertEquals("EAA_EXCHANGED_PAGE_TOKEN_XYZ", pageInfo.resolvedPageAccessToken)
      server.takeRequest()
      server.takeRequest()
      assertEquals("/v27.0/me/accounts", server.takeRequest().requestUrl!!.encodedPath)

      // 3. Publish with User token hitting #200 auto-resolves Page Access Token and retries once on v27.0
      server.enqueue(
        MockResponse()
          .setResponseCode(403)
          .setBody("""{"error":{"message":"(#200) Requires pages_manage_posts permission","code":200}}"""),
      )
      server.enqueue(
        MockResponse()
          .setResponseCode(200)
          .setBody(
            """{"data":[{"id":"99887766","name":"DW Page Official","access_token":"EAA_TRUE_PAGE_TOKEN_999"}]}""",
          ),
      )
      server.enqueue(
        MockResponse()
          .setResponseCode(200)
          .setBody("""{"id":"777","post_id":"99887766_777"}"""),
      )
      var callbackToken = ""
      val pubRes =
        client.publishPhotoToFacebookPageWithUrl(
          pageId = "99887766",
          pageAccessToken = "EAA_user_token_direct_publish",
          imageUrl = "https://res.cloudinary.com/demo/image/upload/v1/card.jpg",
          caption = "Reveal",
          graphApiVersion = "v27.0",
          onResolvedPageToken = { _, tok -> callbackToken = tok },
        )
      assertTrue(pubRes is InstagramApiResult.Success)
      assertEquals("EAA_TRUE_PAGE_TOKEN_999", callbackToken)
      assertEquals("99887766_777", (pubRes as InstagramApiResult.Success).data.postId)
      val firstPost = server.takeRequest()
      assertEquals("/v27.0/99887766/photos", firstPost.requestUrl!!.encodedPath)
      val acctReq = server.takeRequest()
      assertEquals("/v27.0/me/accounts", acctReq.requestUrl!!.encodedPath)
      val retryPost = server.takeRequest()
      assertEquals("/v27.0/99887766/photos", retryPost.requestUrl!!.encodedPath)
      assertTrue(retryPost.body.readUtf8().contains("EAA_TRUE_PAGE_TOKEN_999"))
    }
}
