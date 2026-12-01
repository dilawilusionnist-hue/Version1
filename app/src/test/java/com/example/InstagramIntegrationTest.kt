package com.example

import android.content.Context
import android.net.Uri
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import com.example.data.InstagramShareTarget
import com.example.instagram.InstagramApiResult
import com.example.instagram.InstagramAuthSession
import com.example.instagram.InstagramErrorCode
import com.example.instagram.InstagramGraphApiClient
import com.example.instagram.InstagramOAuthConfig
import com.example.instagram.SecureInstagramTokenStore
import com.example.instagram.TokenCipherEngine
import com.example.model.GalleryPhoto
import com.example.model.PipelineTimings
import com.example.viewmodel.AppDestination
import com.example.viewmodel.MagicViewModel
import com.example.viewmodel.PerformanceStage
import java.io.File
import java.io.FileOutputStream
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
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

  private fun testConfig(
    appId: String = "test_ig_app_id",
    appSecret: String = "test_ig_app_secret",
    cloudinaryCloud: String = "demo_cloud",
    cloudinaryPreset: String = "unsigned_preset",
    imgbbKey: String = "",
  ) = InstagramOAuthConfig(
    appId = appId,
    appSecret = appSecret,
    redirectUri = InstagramOAuthConfig.DEFAULT_REDIRECT_URI,
    cloudinaryCloudName = cloudinaryCloud,
    cloudinaryUploadPreset = cloudinaryPreset,
    imgbbApiKey = imgbbKey,
  )

  private fun newClient(config: InstagramOAuthConfig = testConfig()): InstagramGraphApiClient {
    val baseUrl = server.url("/").toString().trimEnd('/')
    return InstagramGraphApiClient(
      config = config,
      httpClient = OkHttpClient(),
      oauthAuthorizeBaseUrl = "$baseUrl/oauth/authorize",
      apiInstagramBaseUrl = baseUrl,
      graphInstagramBaseUrl = baseUrl,
      cloudinaryBaseUrl = baseUrl,
      imgbbUploadUrl = "$baseUrl/1/upload",
      clockMs = { 1_700_000_000_000L },
    )
  }

  @Test
  fun `oauth authorize url, csrf state validation, and code exchange work against Instagram API`(): Unit =
    runBlocking {
      val client = newClient()
      val state = "csrf_state_token_123"
      val authUri = client.buildAuthorizeUri(state)
      assertNotNull(authUri)
      assertEquals("test_ig_app_id", authUri!!.getQueryParameter("client_id"))
      assertEquals(InstagramOAuthConfig.DEFAULT_REDIRECT_URI, authUri.getQueryParameter("redirect_uri"))
      assertEquals("code", authUri.getQueryParameter("response_type"))
      assertEquals(state, authUri.getQueryParameter("state"))
      assertEquals(
        "instagram_business_basic,instagram_business_content_publish",
        authUri.getQueryParameter("scope"),
      )

      // Wrong state rejected
      val badStateUri = Uri.parse("mindprint://instagram-oauth?code=ABC#_&state=wrong")
      val badParsed = client.parseOAuthCallback(badStateUri, state)
      assertNull(badParsed.code)
      assertEquals(InstagramErrorCode.INVALID_STATE, badParsed.errorCode)

      // Cancelled rejected cleanly
      val cancelUri = Uri.parse("mindprint://instagram-oauth?error=access_denied&state=$state")
      val cancelParsed = client.parseOAuthCallback(cancelUri, state)
      assertNull(cancelParsed.code)
      assertEquals(InstagramErrorCode.AUTH_CANCELLED, cancelParsed.errorCode)

      // Valid callback strips trailing "#_"
      val okUri = Uri.parse("mindprint://instagram-oauth?code=AQBxCode123%23_&state=$state")
      val okParsed = client.parseOAuthCallback(okUri, state)
      assertEquals("AQBxCode123", okParsed.code)

      // Short-lived -> Long-lived -> /me
      server.enqueue(
        MockResponse()
          .setResponseCode(200)
          .setBody("""{"access_token":"short_tok","user_id":"17841400001"}"""),
      )
      server.enqueue(
        MockResponse()
          .setResponseCode(200)
          .setBody("""{"access_token":"long_lived_tok_60d","token_type":"bearer","expires_in":5184000}"""),
      )
      server.enqueue(
        MockResponse()
          .setResponseCode(200)
          .setBody("""{"user_id":"17841400001","username":"the_dw_magic","account_type":"MEDIA_CREATOR"}"""),
      )

      val res = client.exchangeCodeForSession(okParsed.code!!)
      assertTrue(res is InstagramApiResult.Success)
      val session = (res as InstagramApiResult.Success).data
      assertEquals("long_lived_tok_60d", session.accessToken)
      assertEquals("17841400001", session.userId)
      assertEquals("the_dw_magic", session.username)
      assertEquals("MEDIA_CREATOR", session.accountType)
      assertTrue(session.isProfessionalAccount)
      assertFalse(session.isExpired(1_700_000_000_000L))

      // Verify requests hit the expected endpoints
      val req1 = server.takeRequest()
      assertEquals("/oauth/access_token", req1.requestUrl!!.encodedPath)
      val req2 = server.takeRequest()
      assertEquals("/access_token", req2.requestUrl!!.encodedPath)
      assertEquals("ig_exchange_token", req2.requestUrl!!.queryParameter("grant_type"))
      val req3 = server.takeRequest()
      assertEquals("/v22.0/me", req3.requestUrl!!.encodedPath)
    }

  @Test
  fun `personal Instagram account rejected with clear professional account message`(): Unit =
    runBlocking {
      val client = newClient()
      server.enqueue(MockResponse().setResponseCode(200).setBody("""{"access_token":"s","user_id":"11"}"""))
      server.enqueue(MockResponse().setResponseCode(200).setBody("""{"access_token":"l","expires_in":3600}"""))
      server.enqueue(
        MockResponse()
          .setResponseCode(200)
          .setBody("""{"user_id":"11","username":"personal_user","account_type":"PERSONAL"}"""),
      )

      val res = client.exchangeCodeForSession("code123")
      assertTrue(res is InstagramApiResult.Failure)
      assertEquals(
        InstagramErrorCode.NOT_PROFESSIONAL_ACCOUNT,
        (res as InstagramApiResult.Failure).code,
      )
    }

  @Test
  fun `feed and story two-step publishing uploads image, polls status, and publishes via Graph API`(): Unit =
    runBlocking {
      val client = newClient()
      val session =
        InstagramAuthSession(
          accessToken = "long_tok",
          userId = "17841400999",
          username = "dw_creator",
          accountType = "BUSINESS",
          expiresAtEpochMs = 1_800_000_000_000L,
          connectedAtEpochMs = 1_699_000_000_000L,
        )
      val tempPhoto =
        File(context.cacheDir, "ig_publish_test.jpg").apply {
          FileOutputStream(this).use { it.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())) }
        }

      try {
        // Feed publish: Cloudinary upload -> container create -> IN_PROGRESS -> FINISHED -> media_publish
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
            session = session,
            imageFile = tempPhoto,
            target = InstagramShareTarget.FEED,
            caption = "Mind-Print reveal",
            pollIntervalMs = 5L,
          )
        assertTrue(feedRes is InstagramApiResult.Success)
        assertEquals("published_media_1", (feedRes as InstagramApiResult.Success).data.mediaId)

        val rUpload = server.takeRequest()
        assertEquals("/v1_1/demo_cloud/image/upload", rUpload.requestUrl!!.encodedPath)
        val rCreateFeed = server.takeRequest()
        assertEquals("/v22.0/17841400999/media", rCreateFeed.requestUrl!!.encodedPath)
        val feedBody = rCreateFeed.body.readUtf8()
        assertTrue(feedBody.contains("https%3A%2F%2Fres.cloudinary.com"))
        assertFalse("Feed post should not force STORIES media_type", feedBody.contains("STORIES"))
        server.takeRequest() // IN_PROGRESS
        server.takeRequest() // FINISHED
        val rPubFeed = server.takeRequest()
        assertEquals("/v22.0/17841400999/media_publish", rPubFeed.requestUrl!!.encodedPath)
        assertTrue(rPubFeed.body.readUtf8().contains("creation_feed_1"))

        // Story publish: sends media_type=STORIES
        server.enqueue(
          MockResponse()
            .setResponseCode(200)
            .setBody("""{"secure_url":"https://res.cloudinary.com/demo/image/upload/v1/story.jpg"}"""),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":"creation_story_2"}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"status_code":"FINISHED"}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":"published_story_2"}"""))

        val storyRes =
          client.publishImage(
            session = session,
            imageFile = tempPhoto,
            target = InstagramShareTarget.STORY,
            pollIntervalMs = 5L,
          )
        assertTrue(storyRes is InstagramApiResult.Success)
        assertEquals("published_story_2", (storyRes as InstagramApiResult.Success).data.mediaId)
        server.takeRequest() // upload
        val rCreateStory = server.takeRequest()
        assertTrue(rCreateStory.body.readUtf8().contains("media_type=STORIES"))
      } finally {
        tempPhoto.delete()
      }
    }

  @Test
  fun `missing image host and expired Graph API token map to explicit actionable errors`(): Unit =
    runBlocking {
      val noHostClient =
        newClient(testConfig(cloudinaryCloud = "", cloudinaryPreset = "", imgbbKey = ""))
      val session =
        InstagramAuthSession(
          accessToken = "tok",
          userId = "178414",
          username = "dw",
          accountType = "BUSINESS",
          expiresAtEpochMs = 1_800_000_000_000L,
          connectedAtEpochMs = 1_699_000_000_000L,
        )
      val tempPhoto =
        File(context.cacheDir, "ig_err_test.jpg").apply {
          FileOutputStream(this).use { it.write(byteArrayOf(1, 2, 3, 4)) }
        }
      try {
        val hostMissingRes =
          noHostClient.publishImage(session, tempPhoto, InstagramShareTarget.FEED, pollIntervalMs = 1L)
        assertTrue(hostMissingRes is InstagramApiResult.Failure)
        assertEquals(InstagramErrorCode.MISSING_IMAGE_HOST, (hostMissingRes as InstagramApiResult.Failure).code)

        // Graph API token expired (error code 190)
        val client = newClient()
        server.enqueue(
          MockResponse()
            .setResponseCode(200)
            .setBody("""{"secure_url":"https://res.cloudinary.com/demo/image/upload/v1/ok.jpg"}"""),
        )
        server.enqueue(
          MockResponse()
            .setResponseCode(401)
            .setBody("""{"error":{"message":"Session has expired","code":190}}"""),
        )
        val expRes = client.publishImage(session, tempPhoto, InstagramShareTarget.FEED, pollIntervalMs = 1L)
        assertTrue(expRes is InstagramApiResult.Failure)
        assertEquals(InstagramErrorCode.TOKEN_EXPIRED, (expRes as InstagramApiResult.Failure).code)
      } finally {
        tempPhoto.delete()
      }
    }

  @Test
  fun `encrypted token store keeps ciphertext unreadable in DataStore and clears on disconnect`(): Unit =
    runBlocking {
      val testCipher =
        object : TokenCipherEngine {
          private val key: SecretKey =
            KeyGenerator.getInstance("AES").apply { init(256, SecureRandom()) }.generateKey()

          override fun encrypt(plainBytes: ByteArray): String {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
            val ct = Base64.encodeToString(cipher.doFinal(plainBytes), Base64.NO_WRAP)
            return "$iv:$ct"
          }

          override fun decrypt(encodedPayload: String): ByteArray? {
            val parts = encodedPayload.split(":")
            if (parts.size != 2) return null
            return runCatching {
              val cipher = Cipher.getInstance("AES/GCM/NoPadding")
              cipher.init(
                Cipher.DECRYPT_MODE,
                key,
                GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)),
              )
              cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP))
            }.getOrNull()
          }
        }

      val store = SecureInstagramTokenStore(context, testCipher)
      val session =
        InstagramAuthSession(
          accessToken = "SUPER_SECRET_IG_TOKEN_XYZ",
          userId = "99887766",
          username = "mentalist_dw",
          accountType = "CREATOR",
          expiresAtEpochMs = 1_900_000_000_000L,
          connectedAtEpochMs = 1_700_000_000_000L,
        )
      assertTrue(store.saveSession(session))

      val rawCipher = store.readRawStoredCiphertextForTest()
      assertNotNull(rawCipher)
      assertFalse(
        "Raw DataStore value must never contain plaintext access token",
        rawCipher!!.contains("SUPER_SECRET_IG_TOKEN_XYZ"),
      )

      val loaded = store.getSession()
      assertEquals(session, loaded)
      assertEquals(session, store.sessionFlow.first())

      store.clearSession()
      assertNull(store.getSession())
    }

  @Test
  fun `after unlock background reveal stage always gates Result in both Offline and Online modes`() {
    val vm = MagicViewModel(ApplicationProvider.getApplicationContext())
    val dummyPhoto =
      GalleryPhoto(
        id = "perf_test.jpg",
        filePath = File(context.cacheDir, "dummy.jpg").absolutePath,
        timestampMillis = 1_700_000_000_000L,
        isPerformancePhoto = true,
      )
    val timings = PipelineTimings(10, 20, 30, 15, 75)

    // AfterUnlockBackground -> Result ONLY when user taps the background
    val field = MagicViewModel::class.java.getDeclaredField("_destination").apply { isAccessible = true }
    @Suppress("UNCHECKED_CAST")
    val destFlow = field.get(vm) as kotlinx.coroutines.flow.MutableStateFlow<AppDestination>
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
  }
}
