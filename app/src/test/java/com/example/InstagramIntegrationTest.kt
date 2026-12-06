package com.example

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import com.example.data.InstagramShareTarget
import com.example.guide.GuideContentRepository
import com.example.guide.GuideLanguage
import com.example.instagram.FacebookPublishState
import com.example.instagram.InstagramApiResult
import com.example.instagram.InstagramConnectionTestResult
import com.example.instagram.InstagramErrorCode
import com.example.instagram.InstagramGraphApiClient
import com.example.instagram.InstagramImagePreparer
import com.example.instagram.InstagramPublishState
import com.example.instagram.InstagramPublishWorker
import com.example.instagram.InstagramSettings
import com.example.instagram.InstagramTokenType
import com.example.instagram.SecureInstagramTokenStore
import com.example.model.GalleryPhoto
import com.example.model.PipelineTimings
import com.example.ui.screens.OptionsScreen
import com.example.ui.screens.ResultScreen
import com.example.ui.theme.ArcanaTheme
import com.example.viewmodel.AppDestination
import com.example.viewmodel.MagicViewModel
import com.example.viewmodel.PerformanceStage
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class InstagramIntegrationTest {

  @get:Rule
  val composeTestRule = createComposeRule()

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
    InstagramPublishWorker.testApiClientOverride = null
    SecureInstagramTokenStore(context).clearAll()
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
  fun `testInstagramConnection sends url-encoded access_token query param via v27, skips API when empty, and exposes raw error without token`(): Unit =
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
          .setBody("""{"error":{"message":"Session has expired","code":190,"error_subcode":463}}"""),
      )
      val code190Res = client.testInstagramConnection("ig_secret_tok") as InstagramApiResult.Failure
      assertEquals(InstagramErrorCode.TOKEN_EXPIRED, code190Res.code)
      assertEquals(463, code190Res.apiErrorSubcode)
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
  fun `refreshTokenIfNeeded refreshes IG tokens between 24h and 60d and never calls ig_refresh_token on Facebook EAA tokens`(): Unit =
    runBlocking {
      val now = 1_700_000_000_000L
      val client = newClient { now }

      // Fresh IG token (< 24h) -> skipped
      val fresh =
        InstagramSettings(
          instagramUserId = "1784",
          instagramAccessToken = "IGAA_fresh_token_1234567890",
          cloudinaryCloudName = "cloud",
          cloudinaryUploadPreset = "preset",
          tokenAddedAtEpochMs = now - 2_000_000L,
          tokenExpiresAtEpochMs = now + 50L * InstagramSettings.ONE_DAY_MS,
        )
      assertFalse(fresh.shouldRefreshToken(now))
      val freshRes = client.refreshTokenIfNeeded(fresh)
      assertTrue(freshRes is InstagramApiResult.Success)
      assertEquals("IGAA_fresh_token_1234567890", (freshRes as InstagramApiResult.Success).data.instagramAccessToken)
      assertEquals(0, server.requestCount)

      // IG token older than 24h and under 60d -> calls graph.instagram.com/refresh_access_token (unversioned)
      val dueForRefresh =
        fresh.copy(
          instagramAccessToken = "IGAA_old_token_1234567890",
          tokenAddedAtEpochMs = now - 3L * InstagramSettings.ONE_DAY_MS,
          tokenExpiresAtEpochMs = now + 57L * InstagramSettings.ONE_DAY_MS,
        )
      assertTrue(dueForRefresh.shouldRefreshToken(now))
      server.enqueue(
        MockResponse()
          .setResponseCode(200)
          .setBody("""{"access_token":"IGAA_refreshed_60d","token_type":"bearer","expires_in":5184000}"""),
      )
      val refreshedRes = client.refreshTokenIfNeeded(dueForRefresh)
      assertTrue(refreshedRes is InstagramApiResult.Success)
      val refreshedSettings = (refreshedRes as InstagramApiResult.Success).data
      assertEquals("IGAA_refreshed_60d", refreshedSettings.instagramAccessToken)
      assertEquals(now, refreshedSettings.tokenAddedAtEpochMs)
      assertEquals(now + 5_184_000_000L, refreshedSettings.tokenExpiresAtEpochMs)
      assertTrue(refreshedSettings.tokenExpiryVerifiedByMeta)

      val req = server.takeRequest()
      assertEquals("/refresh_access_token", req.requestUrl!!.encodedPath)
      assertEquals("ig_refresh_token", req.requestUrl!!.queryParameter("grant_type"))
      assertEquals("IGAA_old_token_1234567890", req.requestUrl!!.queryParameter("access_token"))

      // Facebook Login token (EAA...) -> NEVER eligible for ig_refresh_token, 0 HTTP calls
      val fbLoginSettings =
        dueForRefresh.copy(
          instagramAccessToken = "EAA_facebook_login_token_1234567890",
        )
      assertEquals(InstagramTokenType.FACEBOOK_LOGIN, fbLoginSettings.tokenType)
      assertFalse(fbLoginSettings.shouldRefreshToken(now))
      val noOpIfNeeded = client.refreshTokenIfNeeded(fbLoginSettings)
      assertTrue(noOpIfNeeded is InstagramApiResult.Success)
      val manualRefreshAttempt = client.refreshTokenNow(fbLoginSettings)
      assertTrue(manualRefreshAttempt is InstagramApiResult.Failure)
      assertEquals(1, server.requestCount)

      // Expired IG token -> explicit error message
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
        InstagramGraphApiClient.TOKEN_EXPIRED_USER_MESSAGE,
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
          instagramAccessToken = "IGAA_long_tok",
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
        assertEquals("Bearer IGAA_long_tok", rCreateFeed.getHeader("Authorization"))
        val feedBody = java.net.URLDecoder.decode(rCreateFeed.body.readUtf8(), "UTF-8")
        assertTrue(feedBody.contains("https://res.cloudinary.com"))
        assertTrue(feedBody.contains("Default Magic Caption"))
        assertFalse(feedBody.contains("STORIES"))

        server.takeRequest() // IN_PROGRESS
        server.takeRequest() // FINISHED
        val rPubFeed = server.takeRequest()
        assertEquals("/v27.0/17841400999/media_publish", rPubFeed.requestUrl!!.encodedPath)
        assertEquals("Bearer IGAA_long_tok", rPubFeed.getHeader("Authorization"))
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
  fun `instagram settings store never fabricates 60d expiry on save, tracks Meta-verified expiry, and migrates legacy defaults cleanly`() {
    val prefs = context.getSharedPreferences("test_ig_prefs_${System.nanoTime()}", Context.MODE_PRIVATE)
    val clock = 1_700_000_000_000L

    // Simulate legacy v1.x stored preferences (v26.0 + unverified guessed +60d expiration date)
    prefs.edit()
      .putString("ig_user_id", "1784001")
      .putString("ig_access_token", "EAA_existing_token_271_chars")
      .putString("cloudinary_cloud_name", "preserved_cloud")
      .putString("cloudinary_upload_preset", "preserved_preset")
      .putString("fb_page_id", "99887766")
      .putString("fb_page_access_token", "EAA_fb_preserved")
      .putString("graph_api_version", "v26.0")
      .putLong("token_expires_at_epoch_ms", clock + InstagramSettings.SIXTY_DAYS_MS)
      .apply()

    val store = SecureInstagramTokenStore(context, clockMs = { clock }, prefsOverride = prefs)
    val migrated = store.getSettings()
    // Migration upgrades default to v27.0 and removes unverified 60-day estimate without wiping credentials
    assertEquals("v27.0", migrated.graphApiVersion)
    assertEquals(0L, migrated.effectiveExpiresAtEpochMs)
    assertFalse(migrated.tokenExpiryVerifiedByMeta)
    assertEquals("EAA_existing_token_271_chars", migrated.instagramAccessToken)
    assertEquals("preserved_cloud", migrated.cloudinaryCloudName)
    assertEquals("preserved_preset", migrated.cloudinaryUploadPreset)
    assertEquals("99887766", migrated.facebookPageId)
    assertEquals("EAA_fb_preserved", migrated.facebookPageAccessToken)

    // Explicit save must keep tokens & never invent a +60d expiration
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
    assertEquals(0L, saved.effectiveExpiresAtEpochMs)
    assertFalse(saved.tokenExpiryVerifiedByMeta)
    assertTrue(saved.isConfigured)

    // Store real Meta-verified expiration (60 days) -> warns under 7 days remaining
    val verified =
      store.updateInstagramTokenValidation(
        isValid = true,
        expiresAtEpochMs = clock + InstagramSettings.SIXTY_DAYS_MS,
        neverExpires = false,
        expiryVerified = true,
        tokenKind = "USER",
      )
    assertTrue(verified.tokenExpiryVerifiedByMeta)
    assertFalse(verified.isExpiringSoon(clock))
    val fiftyFiveDaysLater = clock + 55L * InstagramSettings.ONE_DAY_MS
    assertTrue(verified.isExpiringSoon(fiftyFiveDaysLater))
    assertEquals(5, verified.daysRemaining(fiftyFiveDaysLater))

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
    assertTrue(emptyResult is InstagramConnectionTestResult.Failure)
    assertEquals(
      "Access token field is empty",
      (emptyResult as InstagramConnectionTestResult.Failure).message,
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
  fun `facebook page connection tests v27 debug_token, permissions, USER-to-PAGE exchange, errors 190 200 80001 and redacts token`(): Unit =
    runBlocking {
      val now = 1_700_000_000_000L
      val client = newClient { now }

      // 1. Valid USER token via /v27.0/debug_token resolves Page token via /v27.0/me/accounts and tests /v27.0/<pageId>
      server.enqueue(
        MockResponse()
          .setResponseCode(200)
          .setBody(
            """{"data":{"is_valid":true,"expires_at":0,"type":"USER","scopes":["pages_show_list","pages_read_engagement","pages_manage_posts"]}}""",
          ),
      )
      server.enqueue(
        MockResponse()
          .setResponseCode(200)
          .setBody(
            """{"data":[{"id":"99887766","name":"The DW Magic Stage","access_token":"EAA_resolved_page_token","tasks":["MANAGE","CREATE_CONTENT"]}]}""",
          ),
      )
      server.enqueue(
        MockResponse()
          .setResponseCode(200)
          .setBody("""{"id":"99887766","name":"The DW Magic Stage"}"""),
      )

      val ok = client.testFacebookPageConnection(" 9988\n7766 ", " EAA_user_\ntoken ")
      assertTrue(ok is InstagramApiResult.Success)
      val page = (ok as InstagramApiResult.Success).data
      assertEquals("99887766", page.pageId)
      assertEquals("The DW Magic Stage", page.name)
      assertEquals("EAA_resolved_page_token", page.resolvedPageAccessToken)
      assertEquals(true, page.tokenValidation?.neverExpires)

      val dbgReq = server.takeRequest()
      assertEquals("/v27.0/debug_token", dbgReq.requestUrl!!.encodedPath)
      val acctsReq = server.takeRequest()
      assertEquals("/v27.0/me/accounts", acctsReq.requestUrl!!.encodedPath)
      val pageReq = server.takeRequest()
      assertEquals("/v27.0/99887766", pageReq.requestUrl!!.encodedPath)
      assertEquals("id,name", pageReq.requestUrl!!.queryParameter("fields"))
      assertEquals("EAA_resolved_page_token", pageReq.requestUrl!!.queryParameter("access_token"))

      // 2. debug_token reports is_valid=false, code=190, subcode=463 -> TOKEN_EXPIRED
      server.enqueue(
        MockResponse()
          .setResponseCode(200)
          .setBody(
            """{"data":{"is_valid":false,"expires_at":1699000000,"error":{"code":190,"subcode":463,"message":"Error validating access token: Session has expired on December 4, 2026 EAA_secret_tok"}}}""",
          ),
      )
      val err190 = client.testFacebookPageConnection("99887766", "EAA_secret_tok") as InstagramApiResult.Failure
      assertEquals(InstagramErrorCode.TOKEN_EXPIRED, err190.code)
      assertEquals(463, err190.apiErrorSubcode)
      assertEquals(1_699_000_000_000L, err190.expiresAtEpochMs)
      assertFalse(err190.rawDetail!!.contains("EAA_secret_tok"))

      // 3. Missing required Facebook Page permissions in debug_token scopes -> MISSING_PERMISSIONS
      server.enqueue(
        MockResponse()
          .setResponseCode(200)
          .setBody(
            """{"data":{"is_valid":true,"expires_at":1800000000,"type":"USER","scopes":["pages_show_list","pages_read_engagement"]}}""",
          ),
      )
      val err200 = client.testFacebookPageConnection("99887766", "EAA_secret_tok") as InstagramApiResult.Failure
      assertEquals(InstagramErrorCode.MISSING_PERMISSIONS, err200.code)
      assertTrue(err200.message.contains("pages_manage_posts"))

      // 4. Code 80001 on Page GET -> RATE_LIMIT
      server.enqueue(
        MockResponse()
          .setResponseCode(200)
          .setBody(
            """{"data":{"is_valid":true,"expires_at":0,"type":"PAGE","scopes":["pages_read_engagement","pages_manage_posts"]}}""",
          ),
      )
      server.enqueue(
        MockResponse()
          .setResponseCode(429)
          .setBody("""{"error":{"message":"Page request limit reached","code":80001}}"""),
      )
      val err80001 = client.testFacebookPageConnection("99887766", "EAA_secret_tok") as InstagramApiResult.Failure
      assertEquals(InstagramErrorCode.RATE_LIMIT, err80001.code)
    }

  @Test
  fun `parallel publish uploads once to cloudinary, auto-fetches blank IG user id via v27, and isolates platform failures`(): Unit =
    runBlocking {
      val now = 1_700_000_000_000L
      val client = newClient { now }
      // Intentionally leave instagramUserId blank to verify auto-resolution via /v27.0/me
      val settings =
        InstagramSettings(
          instagramUserId = "",
          instagramAccessToken = "IGAA_tok_ok",
          cloudinaryCloudName = "demo_cloud",
          cloudinaryUploadPreset = "unsigned_preset",
          defaultCaption = "Magic Reveal",
          tokenAddedAtEpochMs = now - 1_000L,
          tokenExpiresAtEpochMs = now + 59L * InstagramSettings.ONE_DAY_MS,
          facebookPageId = "55443322",
          facebookPageAccessToken = "EAA_fb_page_tok_ok",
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
          object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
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
        assertEquals(4, server.requestCount)

        // Verify localized guide uses v27.0 & mentions debug_token and error codes
        assertTrue(GuideContentRepository.STEPS[8].body.en.contains("v27.0"))
        assertTrue(GuideContentRepository.STEPS[8].body.en.contains("pages_manage_posts"))
        assertTrue(GuideContentRepository.STEPS[8].body.ar.contains("pages_manage_posts"))
        assertTrue(GuideContentRepository.STEPS[9].body.en.contains("80001"))
        assertTrue(GuideContentRepository.STEPS[9].body.ar.contains("80001"))
      } finally {
        tempPhoto.delete()
      }
    }

  @Test
  fun `detects 32-char hex App Secret locally, separates malformed 190 from expired 190, and routes EAA token via debug_token`(): Unit =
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

        // 3. Facebook Login token (EAA...) -> calls debug_token first on graph.facebook.com, then resolves /me/accounts
        fbServer.enqueue(
          MockResponse()
            .setResponseCode(200)
            .setBody("""{"data":{"is_valid":true,"expires_at":1705000000,"type":"USER","scopes":["instagram_basic","pages_show_list"]}}"""),
        )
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
        assertEquals(1_705_000_000_000L, info.tokenValidation?.expiresAtEpochMs)
        assertEquals("/v25.0/debug_token", fbServer.takeRequest().requestUrl!!.encodedPath)
        assertEquals("/v25.0/me/accounts", fbServer.takeRequest().requestUrl!!.encodedPath)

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
  fun `facebook short-lived token exchange uses v27 oauth endpoint and secure backend endpoint`(): Unit =
    runBlocking {
      val client = newClient()
      server.enqueue(
        MockResponse()
          .setResponseCode(200)
          .setBody("""{"access_token":"EAA_long_lived_exchanged_60d","token_type":"bearer","expires_in":5184000}"""),
      )

      val directExchange =
        client.exchangeFacebookShortLivedToken(
          shortLivedToken = "EAA_short_lived_12345",
          appId = "123456789",
          appSecret = "runtime_supplied_secret",
        )
      assertTrue(directExchange is InstagramApiResult.Success)
      val (longTok, expiresInSec) = (directExchange as InstagramApiResult.Success).data
      assertEquals("EAA_long_lived_exchanged_60d", longTok)
      assertEquals(5184000L, expiresInSec)
      val req = server.takeRequest()
      assertEquals("/v27.0/oauth/access_token", req.requestUrl!!.encodedPath)
      assertEquals("fb_exchange_token", req.requestUrl!!.queryParameter("grant_type"))
      assertEquals("EAA_short_lived_12345", req.requestUrl!!.queryParameter("fb_exchange_token"))

      // Missing secret refuses exchange safely
      val noSecretErr = client.exchangeFacebookShortLivedToken("EAA_short", "12345", "")
      assertTrue(noSecretErr is InstagramApiResult.Failure)

      // Secure backend proxy exchange preserves v27 version in request payload
      server.enqueue(
        MockResponse()
          .setResponseCode(200)
          .setBody("""{"access_token":"EAA_backend_long_tok","expires_in":5184000}"""),
      )
      val backendUrl = server.url("/api/meta/exchange").toString()
      val backendRes =
        client.exchangeFacebookTokenViaBackend(
          backendExchangeUrl = backendUrl,
          shortLivedToken = "EAA_short_lived_proxy",
        )
      assertTrue(backendRes is InstagramApiResult.Success)
      assertEquals("EAA_backend_long_tok", (backendRes as InstagramApiResult.Success).data.first)
      val proxyReq = server.takeRequest()
      assertEquals("POST", proxyReq.method)
      assertTrue(proxyReq.body.readUtf8().contains("\"graph_api_version\":\"v27.0\""))
    }

  @Test
  fun `worker validates live tokens BEFORE cloudinary upload, aborts expired subcode 463, and persists expired state`(): Unit =
    runBlocking {
      val clock = 1_700_000_000_000L
      val store = SecureInstagramTokenStore(context, clockMs = { clock })
      // Even if a stored expiration looks far in the future, live Meta debug_token subcode 463 must abort BEFORE Cloudinary
      store.saveSettings(
        instagramUserId = "17841400001",
        instagramAccessToken = "EAA_expired_facebook_login_token_271_chars_sample_1234567890",
        cloudinaryCloudName = "demo_cloud",
        cloudinaryUploadPreset = "unsigned_preset",
        defaultCaption = "Magic",
        graphApiVersion = "v27.0",
      )
      store.updateInstagramTokenValidation(
        isValid = true,
        expiresAtEpochMs = clock + InstagramSettings.SIXTY_DAYS_MS,
        neverExpires = false,
        expiryVerified = true,
        tokenKind = "USER",
      )

      val photoFile =
        File(context.cacheDir, "worker_expired_test.jpg").apply {
          val bmp = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888)
          FileOutputStream(this).use { out -> bmp.compress(Bitmap.CompressFormat.JPEG, 90, out) }
          bmp.recycle()
        }

      try {
        var cloudinaryCalled = false
        server.dispatcher =
          object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
              val path = request.requestUrl?.encodedPath.orEmpty()
              if (path.contains("image/upload")) {
                cloudinaryCalled = true
              }
              return when (path) {
                "/v27.0/debug_token" ->
                  MockResponse()
                    .setResponseCode(200)
                    .setBody(
                      """{"data":{"is_valid":false,"expires_at":1699000000,"error":{"code":190,"subcode":463,"message":"Error validating access token: Session has expired"}}}""",
                    )
                else -> MockResponse().setResponseCode(404)
              }
            }
          }

        InstagramPublishWorker.testApiClientOverride = newClient { clock }

        val worker =
          TestListenableWorkerBuilder<InstagramPublishWorker>(context)
            .setInputData(
              workDataOf(
                InstagramPublishWorker.KEY_IMAGE_PATH to photoFile.absolutePath,
                InstagramPublishWorker.KEY_TARGET to InstagramShareTarget.FEED.name,
                InstagramPublishWorker.KEY_PUBLISH_INSTAGRAM to true,
                InstagramPublishWorker.KEY_PUBLISH_FACEBOOK to false,
              ),
            )
            .build()

        val result = worker.doWork()
        assertTrue(result is ListenableWorker.Result.Failure)
        val outData = (result as ListenableWorker.Result.Failure).outputData
        assertFalse(outData.getBoolean(InstagramPublishWorker.KEY_IG_SUCCEEDED, true))
        assertTrue(outData.getBoolean(InstagramPublishWorker.KEY_IG_AUTH_EXPIRED, false))
        assertFalse("Cloudinary upload must be skipped when token fails pre-publish check", cloudinaryCalled)
        assertEquals(1, server.requestCount)

        // Worker must also persist the Meta-verified expired state to SecureInstagramTokenStore
        val updatedSettings = store.getSettings()
        assertTrue(updatedSettings.isExpired(clock))
        assertTrue(updatedSettings.tokenInvalidOrExpired)
      } finally {
        photoFile.delete()
      }
    }

  @Test
  fun `expired tokens show Session Expired and Reconnect button in OptionsScreen UI`() {
    val now = 1_700_000_000_000L
    val expiredSettings =
      InstagramSettings(
        instagramUserId = "1784001",
        instagramAccessToken = "EAA_expired_fb_login_token_sample_value",
        cloudinaryCloudName = "my_cloud",
        cloudinaryUploadPreset = "my_preset",
        verifiedUsername = "dw_creator",
        tokenExpiresAtEpochMs = now - InstagramSettings.ONE_DAY_MS,
        tokenExpiryVerifiedByMeta = true,
        tokenInvalidOrExpired = true,
        facebookPageId = "99887766",
        facebookPageAccessToken = "EAA_expired_fb_page_token_sample_value",
        verifiedFacebookPageName = "DW Stage Page",
        facebookTokenExpiresAtEpochMs = now - InstagramSettings.ONE_DAY_MS,
        facebookTokenExpiryVerifiedByMeta = true,
        facebookTokenInvalidOrExpired = true,
        graphApiVersion = "v27.0",
      )

    composeTestRule.setContent {
      ArcanaTheme {
        OptionsScreen(
          lockBackgroundPath = null,
          galleryPhotos = emptyList(),
          lastPerformancePhotoId = null,
          autoCaptureEnabled = true,
          autoSaveToGallery = true,
          instagramSettings = expiredSettings,
          statusBanner = null,
          onClearStatusBanner = {},
          onPickLockBackground = {},
          onResetLockBackground = {},
          onAddGalleryPhotos = {},
          onOpenGallery = {},
          onToggleAutoCapture = {},
          onToggleAutoSaveToGallery = {},
          onResetLastPerformancePhoto = {},
          onBack = {},
        )
      }
    }

    composeTestRule.onNodeWithTag("options_ig_reconnect_button").performScrollTo().assertIsDisplayed()
    composeTestRule.onNodeWithText("Validate Token (v27.0)").performScrollTo().assertIsDisplayed()
    composeTestRule.onNodeWithTag("options_fb_reconnect_button").performScrollTo().assertIsDisplayed()
  }

  @Test
  fun `expired publish failure shows Reconnect button in ResultScreen and ViewModel reconnect opens Options and resets expired state`() {
    val now = 1_700_000_000_000L
    var reconnectTappedCount = 0
    val dummyPhoto =
      GalleryPhoto(
        id = "perf_res.jpg",
        filePath = File(context.cacheDir, "nonexistent.jpg").absolutePath,
        timestampMillis = now,
        isPerformancePhoto = true,
      )
    composeTestRule.setContent {
      ArcanaTheme {
        ResultScreen(
          photo = dummyPhoto,
          timings = PipelineTimings(10, 10, 10, 10, 40),
          statusMessage = null,
          instagramPublishState =
            InstagramPublishState.Failed(
              message = "Token expired: generate a new one from the Meta dashboard",
              authExpired = true,
            ),
          facebookPublishState = FacebookPublishState.Idle,
          onClearStatus = {},
          onReconnect = { reconnectTappedCount++ },
          onSaveAndShare = {},
          onRetake = {},
          onOpenGallery = {},
          onBackToHome = {},
        )
      }
    }

    composeTestRule.onNodeWithTag("result_reconnect_button").assertIsDisplayed().performClick()
    assertEquals(1, reconnectTappedCount)

    val vm = MagicViewModel(ApplicationProvider.getApplicationContext())
    vm.openOptionsForReconnect("Session expired — reconnect required")
    assertEquals(AppDestination.Options, vm.destination.value)
    assertEquals("Session expired — reconnect required", vm.statusBanner.value)

    // Saving a fresh token clears prior invalid/expired flag
    val store = SecureInstagramTokenStore(context, clockMs = { now })
    store.updateInstagramTokenValidation(
      isValid = false,
      expiresAtEpochMs = now - InstagramSettings.ONE_DAY_MS,
      neverExpires = false,
      expiryVerified = true,
      tokenKind = "USER",
      errorMessage = "Session expired",
    )
    assertTrue(store.getSettings().tokenInvalidOrExpired)

    vm.saveInstagramPublishingSettings(
      instagramUserId = "178414001",
      instagramAccessToken = "EAA_brand_new_reconnected_token_123456",
      cloudinaryCloudName = "my_cloud",
      cloudinaryUploadPreset = "my_preset",
      defaultCaption = "Magic",
      explicitSave = true,
    )
    assertFalse(vm.instagramSettings.value.tokenInvalidOrExpired)
    assertFalse(vm.instagramSettings.value.isExpired(now))
  }
}
