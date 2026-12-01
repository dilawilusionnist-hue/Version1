package com.example.instagram

import android.net.Uri
import com.example.data.InstagramShareTarget
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import org.json.JSONObject

/**
 * Official Meta Instagram API with Instagram Login (`v22.0`) client.
 *
 * Implements:
 * - OAuth 2.0 authorization URL generation + CSRF `state` callback validation
 * - Short-lived token exchange (`api.instagram.com/oauth/access_token`)
 * - 60-day long-lived token exchange & refresh (`graph.instagram.com`)
 * - Authenticated user profile lookup (`me?fields=user_id,username,account_type`)
 * - Public HTTPS image staging via Cloudinary / ImgBB (required because Meta Graph API
 *   photo publishing accepts only a publicly reachable `https://` `image_url`)
 * - 2-step media container create -> status poll -> `media_publish` for both Feed and Story
 */
class InstagramGraphApiClient(
  private val config: InstagramOAuthConfig = InstagramOAuthConfig(),
  private val httpClient: OkHttpClient = defaultOkHttpClient(),
  private val oauthAuthorizeBaseUrl: String = DEFAULT_AUTHORIZE_URL,
  private val apiInstagramBaseUrl: String = DEFAULT_API_INSTAGRAM_BASE_URL,
  private val graphInstagramBaseUrl: String = DEFAULT_GRAPH_INSTAGRAM_BASE_URL,
  private val cloudinaryBaseUrl: String = DEFAULT_CLOUDINARY_BASE_URL,
  private val imgbbUploadUrl: String = DEFAULT_IMGBB_UPLOAD_URL,
  private val clockMs: () -> Long = { System.currentTimeMillis() },
) {

  data class ParsedOAuthCallback(
    val code: String?,
    val errorCode: InstagramErrorCode? = null,
    val errorMessage: String? = null,
  )

  fun buildAuthorizeUri(state: String): Uri? {
    if (!config.isOAuthConfigured) return null
    val url =
      oauthAuthorizeBaseUrl.toHttpUrl().newBuilder()
        .addQueryParameter("enable_fb_login", "0")
        .addQueryParameter("force_authentication", "1")
        .addQueryParameter("client_id", config.appId)
        .addQueryParameter("redirect_uri", config.redirectUri)
        .addQueryParameter("response_type", "code")
        .addQueryParameter("scope", OAUTH_SCOPES)
        .addQueryParameter("state", state)
        .build()
        .toString()
    return Uri.parse(url)
  }

  fun parseOAuthCallback(
    callbackUri: Uri,
    expectedState: String?,
  ): ParsedOAuthCallback {
    val err = callbackUri.getQueryParameter("error")
    if (!err.isNullOrBlank()) {
      val desc = callbackUri.getQueryParameter("error_description") ?: callbackUri.getQueryParameter("error_reason") ?: err
      val isCancelled = err.equals("access_denied", ignoreCase = true)
      return ParsedOAuthCallback(
        code = null,
        errorCode = if (isCancelled) InstagramErrorCode.AUTH_CANCELLED else InstagramErrorCode.API_ERROR,
        errorMessage = if (isCancelled) "Instagram sign-in cancelled" else desc,
      )
    }

    val returnedState = callbackUri.getQueryParameter("state").orEmpty()
    if (expectedState.isNullOrBlank() ||
      returnedState.isBlank() ||
      !MessageDigest.isEqual(expectedState.toByteArray(Charsets.UTF_8), returnedState.toByteArray(Charsets.UTF_8))
    ) {
      return ParsedOAuthCallback(
        code = null,
        errorCode = InstagramErrorCode.INVALID_STATE,
        errorMessage = "OAuth state mismatch — please try connecting again",
      )
    }

    // Meta web OAuth appends "#_" to the authorization code if not stripped automatically
    val rawCode = callbackUri.getQueryParameter("code").orEmpty().trim()
    val cleanCode = rawCode.removeSuffix("#_").trim()
    if (cleanCode.isBlank()) {
      return ParsedOAuthCallback(
        code = null,
        errorCode = InstagramErrorCode.API_ERROR,
        errorMessage = "Missing authorization code from Instagram",
      )
    }
    return ParsedOAuthCallback(code = cleanCode)
  }

  suspend fun exchangeCodeForSession(code: String): InstagramApiResult<InstagramAuthSession> =
    withContext(Dispatchers.IO) {
      if (!config.isOAuthConfigured) {
        return@withContext InstagramApiResult.Failure(
          code = InstagramErrorCode.MISSING_OAUTH_CREDENTIALS,
          message = "Configure INSTAGRAM_APP_ID & INSTAGRAM_APP_SECRET in Secrets to connect Instagram",
        )
      }

      // 1) Exchange authorization code for short-lived token
      val shortBody =
        FormBody.Builder()
          .add("client_id", config.appId)
          .add("client_secret", config.appSecret)
          .add("grant_type", "authorization_code")
          .add("redirect_uri", config.redirectUri)
          .add("code", code)
          .build()

      val shortReq =
        Request.Builder()
          .url("${apiInstagramBaseUrl.trimEnd('/')}/oauth/access_token")
          .post(shortBody)
          .build()

      val shortResp = executeJson(shortReq)
      val shortJson =
        when (shortResp) {
          is InstagramApiResult.Success -> shortResp.data
          is InstagramApiResult.Failure -> return@withContext shortResp
        }

      val shortToken = shortJson.optString("access_token", "")
      val shortUserId = shortJson.optString("user_id", "")
      if (shortToken.isBlank()) {
        return@withContext InstagramApiResult.Failure(
          code = InstagramErrorCode.API_ERROR,
          message = "Instagram token response missing access_token",
        )
      }

      // 2) Exchange short-lived token for 60-day long-lived token
      val exchangeUrl =
        "${graphInstagramBaseUrl.trimEnd('/')}/access_token".toHttpUrl().newBuilder()
          .addQueryParameter("grant_type", "ig_exchange_token")
          .addQueryParameter("client_secret", config.appSecret)
          .addQueryParameter("access_token", shortToken)
          .build()

      val longResp = executeJson(Request.Builder().url(exchangeUrl).get().build())
      val (finalToken, expiresInSec) =
        when (longResp) {
          is InstagramApiResult.Success -> {
            val lt = longResp.data.optString("access_token", "").ifBlank { shortToken }
            val exp = longResp.data.optLong("expires_in", SIXTY_DAYS_SEC)
            lt to exp
          }
          is InstagramApiResult.Failure -> return@withContext longResp
        }

      // 3) Fetch user profile & verify account type
      val meUrl =
        "${graphInstagramBaseUrl.trimEnd('/')}/$GRAPH_API_VERSION/me".toHttpUrl().newBuilder()
          .addQueryParameter("fields", "user_id,username,account_type")
          .addQueryParameter("access_token", finalToken)
          .build()

      val meResp = executeJson(Request.Builder().url(meUrl).get().build())
      val meJson =
        when (meResp) {
          is InstagramApiResult.Success -> meResp.data
          is InstagramApiResult.Failure -> return@withContext meResp
        }

      val userId = meJson.optString("user_id", "").ifBlank { meJson.optString("id", shortUserId) }
      val username = meJson.optString("username", "")
      val accountType = meJson.optString("account_type", "")
      val now = clockMs()
      val session =
        InstagramAuthSession(
          accessToken = finalToken,
          userId = userId,
          username = username,
          accountType = accountType,
          expiresAtEpochMs = now + expiresInSec * 1000L,
          connectedAtEpochMs = now,
        )

      if (accountType.equals("PERSONAL", ignoreCase = true)) {
        return@withContext InstagramApiResult.Failure(
          code = InstagramErrorCode.NOT_PROFESSIONAL_ACCOUNT,
          message =
            "Instagram publishing requires a Professional (Business or Creator) account. Switch free in Instagram Settings.",
        )
      }

      InstagramApiResult.Success(session)
    }

  suspend fun refreshSessionIfNeeded(session: InstagramAuthSession): InstagramApiResult<InstagramAuthSession> =
    withContext(Dispatchers.IO) {
      val now = clockMs()
      if (session.isExpired(now)) {
        return@withContext InstagramApiResult.Failure(
          code = InstagramErrorCode.TOKEN_EXPIRED,
          message = "Instagram session expired — reconnect your account in Options",
        )
      }
      if (!session.needsRefresh(now)) {
        return@withContext InstagramApiResult.Success(session)
      }

      val refreshUrl =
        "${graphInstagramBaseUrl.trimEnd('/')}/refresh_access_token".toHttpUrl().newBuilder()
          .addQueryParameter("grant_type", "ig_refresh_token")
          .addQueryParameter("access_token", session.accessToken)
          .build()

      when (val resp = executeJson(Request.Builder().url(refreshUrl).get().build())) {
        is InstagramApiResult.Success -> {
          val nextToken = resp.data.optString("access_token", session.accessToken)
          val expiresIn = resp.data.optLong("expires_in", SIXTY_DAYS_SEC)
          InstagramApiResult.Success(
            session.copy(
              accessToken = nextToken,
              expiresAtEpochMs = clockMs() + expiresIn * 1000L,
            ),
          )
        }
        is InstagramApiResult.Failure -> {
          if (resp.code == InstagramErrorCode.TOKEN_EXPIRED) resp
          else InstagramApiResult.Success(session)
        }
      }
    }

  suspend fun uploadImageToHttpsHost(imageFile: File): InstagramApiResult<String> =
    withContext(Dispatchers.IO) {
      if (!imageFile.exists() || !imageFile.isFile || imageFile.length() == 0L) {
        return@withContext InstagramApiResult.Failure(
          code = InstagramErrorCode.API_ERROR,
          message = "Processed photo file is missing",
        )
      }

      if (config.hasCloudinaryHost) {
        val url =
          "${cloudinaryBaseUrl.trimEnd('/')}/v1_1/${config.cloudinaryCloudName}/image/upload"
        val body =
          MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("upload_preset", config.cloudinaryUploadPreset)
            .addFormDataPart(
              "file",
              imageFile.name,
              imageFile.asRequestBody("image/jpeg".toMediaType()),
            )
            .build()
        val req = Request.Builder().url(url).post(body).build()
        return@withContext when (val res = executeJson(req)) {
          is InstagramApiResult.Success -> {
            val secureUrl = res.data.optString("secure_url", "").ifBlank { res.data.optString("url", "") }
            if (secureUrl.startsWith("https://", ignoreCase = true)) {
              InstagramApiResult.Success(secureUrl)
            } else {
              InstagramApiResult.Failure(
                code = InstagramErrorCode.API_ERROR,
                message = "Image host did not return a valid HTTPS URL",
              )
            }
          }
          is InstagramApiResult.Failure -> res
        }
      }

      if (config.hasImgbbHost) {
        val body =
          MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("key", config.imgbbApiKey)
            .addFormDataPart("expiration", "600")
            .addFormDataPart(
              "image",
              imageFile.name,
              imageFile.asRequestBody("image/jpeg".toMediaType()),
            )
            .build()
        val req = Request.Builder().url(imgbbUploadUrl).post(body).build()
        return@withContext when (val res = executeJson(req)) {
          is InstagramApiResult.Success -> {
            val dataObj = res.data.optJSONObject("data")
            val secureUrl =
              dataObj?.optString("url", "")?.ifBlank { dataObj.optString("display_url", "") }.orEmpty()
            if (secureUrl.startsWith("https://", ignoreCase = true)) {
              InstagramApiResult.Success(secureUrl)
            } else {
              InstagramApiResult.Failure(
                code = InstagramErrorCode.API_ERROR,
                message = "Image host did not return a valid HTTPS URL",
              )
            }
          }
          is InstagramApiResult.Failure -> res
        }
      }

      InstagramApiResult.Failure(
        code = InstagramErrorCode.MISSING_IMAGE_HOST,
        message =
          "Configure Cloudinary (CLOUDINARY_CLOUD_NAME & CLOUDINARY_UPLOAD_PRESET) or IMGBB_API_KEY in Secrets to publish photos via Meta Graph API",
      )
    }

  suspend fun publishImage(
    session: InstagramAuthSession,
    imageFile: File,
    target: InstagramShareTarget,
    caption: String? = null,
    pollIntervalMs: Long = 1_000L,
    maxPollAttempts: Int = 20,
    onProgress: (String) -> Unit = {},
  ): InstagramApiResult<PublishedMediaOutcome> =
    withContext(Dispatchers.IO) {
      val refreshedRes = refreshSessionIfNeeded(session)
      val activeSession =
        when (refreshedRes) {
          is InstagramApiResult.Success -> refreshedRes.data
          is InstagramApiResult.Failure -> return@withContext refreshedRes
        }

      if (!activeSession.isProfessionalAccount && activeSession.accountType.equals("PERSONAL", ignoreCase = true)) {
        return@withContext InstagramApiResult.Failure(
          code = InstagramErrorCode.NOT_PROFESSIONAL_ACCOUNT,
          message = "Instagram Graph API requires a Business or Creator account",
        )
      }

      onProgress("Uploading photo to HTTPS host")
      val imageUrl =
        when (val uploadRes = uploadImageToHttpsHost(imageFile)) {
          is InstagramApiResult.Success -> uploadRes.data
          is InstagramApiResult.Failure -> return@withContext uploadRes
        }

      onProgress("Creating Instagram media container")
      val containerForm =
        FormBody.Builder().apply {
          add("image_url", imageUrl)
          add("access_token", activeSession.accessToken)
          when (target) {
            InstagramShareTarget.STORY -> add("media_type", "STORIES")
            InstagramShareTarget.FEED -> {
              if (!caption.isNullOrBlank()) {
                add("caption", caption.trim())
              }
            }
          }
        }.build()

      val createUrl = "${graphInstagramBaseUrl.trimEnd('/')}/$GRAPH_API_VERSION/${activeSession.userId}/media"
      val createResp = executeJson(Request.Builder().url(createUrl).post(containerForm).build())
      val creationId =
        when (createResp) {
          is InstagramApiResult.Success -> createResp.data.optString("id", "")
          is InstagramApiResult.Failure -> return@withContext createResp
        }

      if (creationId.isBlank()) {
        return@withContext InstagramApiResult.Failure(
          code = InstagramErrorCode.MEDIA_CONTAINER_FAILED,
          message = "Instagram did not return a media container ID",
        )
      }

      onProgress("Waiting for Instagram processing")
      val readyResult =
        waitForContainerReady(
          creationId = creationId,
          accessToken = activeSession.accessToken,
          pollIntervalMs = pollIntervalMs,
          maxAttempts = maxPollAttempts,
        )
      if (readyResult is InstagramApiResult.Failure) {
        return@withContext readyResult
      }

      onProgress("Publishing to Instagram")
      val publishBody =
        FormBody.Builder()
          .add("creation_id", creationId)
          .add("access_token", activeSession.accessToken)
          .build()
      val publishUrl = "${graphInstagramBaseUrl.trimEnd('/')}/$GRAPH_API_VERSION/${activeSession.userId}/media_publish"
      val publishResp = executeJson(Request.Builder().url(publishUrl).post(publishBody).build())

      when (publishResp) {
        is InstagramApiResult.Success -> {
          val mediaId = publishResp.data.optString("id", "")
          if (mediaId.isBlank()) {
            InstagramApiResult.Failure(
              code = InstagramErrorCode.API_ERROR,
              message = "Instagram publish response missing media ID",
            )
          } else {
            InstagramApiResult.Success(
              PublishedMediaOutcome(
                mediaId = mediaId,
                updatedSession = activeSession,
              ),
            )
          }
        }
        is InstagramApiResult.Failure -> publishResp
      }
    }

  private suspend fun waitForContainerReady(
    creationId: String,
    accessToken: String,
    pollIntervalMs: Long,
    maxAttempts: Int,
  ): InstagramApiResult<Unit> {
    val statusUrl =
      "${graphInstagramBaseUrl.trimEnd('/')}/$GRAPH_API_VERSION/$creationId".toHttpUrl().newBuilder()
        .addQueryParameter("fields", "status_code,status")
        .addQueryParameter("access_token", accessToken)
        .build()

    for (attempt in 0 until maxAttempts) {
      val resp = executeJson(Request.Builder().url(statusUrl).get().build())
      when (resp) {
        is InstagramApiResult.Success -> {
          val statusCode = resp.data.optString("status_code", "").uppercase()
          when (statusCode) {
            "FINISHED", "PUBLISHED" -> return InstagramApiResult.Success(Unit)
            "ERROR", "EXPIRED" -> {
              val detail = resp.data.optString("status", statusCode)
              return InstagramApiResult.Failure(
                code = InstagramErrorCode.MEDIA_CONTAINER_FAILED,
                message = "Instagram media processing failed: $detail",
              )
            }
            "IN_PROGRESS", "" -> {
              if (attempt < maxAttempts - 1) {
                delay(pollIntervalMs)
              }
            }
            else -> {
              if (attempt < maxAttempts - 1) {
                delay(pollIntervalMs)
              }
            }
          }
        }
        is InstagramApiResult.Failure -> return resp
      }
    }

    return InstagramApiResult.Failure(
      code = InstagramErrorCode.MEDIA_CONTAINER_FAILED,
      message = "Instagram media container timed out while processing",
    )
  }

  private fun executeJson(request: Request): InstagramApiResult<JSONObject> {
    return try {
      httpClient.newCall(request).execute().use { response ->
        val rawBody = response.body?.string().orEmpty()
        val parsed = runCatching { if (rawBody.isBlank()) JSONObject() else JSONObject(rawBody) }.getOrNull()

        if (response.isSuccessful && parsed != null && !parsed.has("error")) {
          return InstagramApiResult.Success(parsed)
        }

        val errObj = parsed?.optJSONObject("error")
        val apiCode = errObj?.optInt("code", -1)?.takeIf { it >= 0 }
        val apiMsg =
          errObj?.optString("error_user_msg", "")?.ifBlank { errObj.optString("message", "") }
            ?: parsed?.optString("error_message", "")?.ifBlank { parsed.optString("error_description", "") }
            ?: rawBody.ifBlank { "HTTP ${response.code}" }

        val mappedCode =
          when {
            apiCode == 190 || response.code == 401 -> InstagramErrorCode.TOKEN_EXPIRED
            apiCode == 10 || apiCode == 200 || response.code == 403 -> InstagramErrorCode.MISSING_PERMISSIONS
            else -> InstagramErrorCode.API_ERROR
          }

        val friendlyMessage =
          when (mappedCode) {
            InstagramErrorCode.TOKEN_EXPIRED ->
              "Instagram session expired or revoked — reconnect in Options"
            InstagramErrorCode.MISSING_PERMISSIONS ->
              "Missing Instagram publish permission — reconnect and grant publishing access"
            else -> apiMsg.ifBlank { "Instagram API error (${response.code})" }
          }

        InstagramApiResult.Failure(
          code = mappedCode,
          message = friendlyMessage,
          httpStatus = response.code,
          apiErrorCode = apiCode,
        )
      }
    } catch (e: IOException) {
      InstagramApiResult.Failure(
        code = InstagramErrorCode.NETWORK_ERROR,
        message = "Network error communicating with Instagram: ${e.message ?: "offline"}",
      )
    } catch (e: Exception) {
      InstagramApiResult.Failure(
        code = InstagramErrorCode.API_ERROR,
        message = e.message ?: "Unexpected Instagram API error",
      )
    }
  }

  data class PublishedMediaOutcome(
    val mediaId: String,
    val updatedSession: InstagramAuthSession,
  )

  companion object {
    const val GRAPH_API_VERSION = "v22.0"
    const val OAUTH_SCOPES = "instagram_business_basic,instagram_business_content_publish"
    private const val SIXTY_DAYS_SEC = 5_184_000L

    private const val DEFAULT_AUTHORIZE_URL = "https://www.instagram.com/oauth/authorize"
    private const val DEFAULT_API_INSTAGRAM_BASE_URL = "https://api.instagram.com"
    private const val DEFAULT_GRAPH_INSTAGRAM_BASE_URL = "https://graph.instagram.com"
    private const val DEFAULT_CLOUDINARY_BASE_URL = "https://api.cloudinary.com"
    private const val DEFAULT_IMGBB_UPLOAD_URL = "https://api.imgbb.com/1/upload"

    fun defaultOkHttpClient(): OkHttpClient =
      OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(45, TimeUnit.SECONDS)
        .build()
  }
}
