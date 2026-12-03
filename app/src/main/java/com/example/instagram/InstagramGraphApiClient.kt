package com.example.instagram

import android.graphics.Bitmap
import androidx.core.graphics.createBitmap
import com.example.data.InstagramShareTarget
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.supervisorScope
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
 * Meta Instagram & Facebook Graph API (`v26.0`) and Cloudinary unsigned upload client.
 *
 * Security notes:
 * - Never attaches HTTP logging interceptors or prints tokens to Logcat.
 * - Redacts tokens from any error messages returned to UI.
 */
class InstagramGraphApiClient(
  private val httpClient: OkHttpClient = defaultOkHttpClient(),
  private val graphInstagramBaseUrl: String = DEFAULT_GRAPH_INSTAGRAM_BASE_URL,
  private val cloudinaryBaseUrl: String = DEFAULT_CLOUDINARY_BASE_URL,
  private val graphFacebookBaseUrl: String = DEFAULT_GRAPH_FACEBOOK_BASE_URL,
  private val clockMs: () -> Long = { System.currentTimeMillis() },
) {

  enum class ApiPlatform {
    INSTAGRAM,
    FACEBOOK,
    CLOUDINARY,
  }

  data class InstagramProfileInfo(
    val userId: String,
    val username: String,
    val accountType: String,
  )

  data class FacebookPageInfo(
    val pageId: String,
    val name: String,
  )

  data class PublishedMediaOutcome(
    val mediaId: String,
    val updatedSettings: InstagramSettings,
  )

  data class FacebookPublishOutcome(
    val postId: String,
    val postUrl: String,
  )

  data class SocialPublishBundleOutcome(
    val cloudinaryUrl: String? = null,
    val uploadFailure: InstagramApiResult.Failure? = null,
    val instagramResult: InstagramApiResult<PublishedMediaOutcome>? = null,
    val facebookResult: InstagramApiResult<FacebookPublishOutcome>? = null,
  )

  /**
   * Test Instagram connection:
   * `GET https://graph.instagram.com/v26.0/me?fields=user_id,username&access_token=<token>`
   */
  suspend fun testInstagramConnection(accessToken: String): InstagramApiResult<InstagramProfileInfo> =
    withContext(Dispatchers.IO) {
      val token = sanitizeInstagramToken(accessToken)
      if (token.isEmpty()) {
        return@withContext InstagramApiResult.Failure(
          code = InstagramErrorCode.MISSING_INSTAGRAM_CONFIG,
          message = "Access token field is empty",
        )
      }

      val url =
        "${graphInstagramBaseUrl.trimEnd('/')}/$GRAPH_API_VERSION/me".toHttpUrl().newBuilder()
          .addQueryParameter("fields", "user_id,username")
          .addQueryParameter("access_token", token)
          .build()

      val req =
        Request.Builder()
          .url(url)
          .get()
          .build()

      when (
        val resp =
          executeJson(
            request = req,
            platform = ApiPlatform.INSTAGRAM,
            sensitiveToken = token,
            returnExactError = true,
          )
      ) {
        is InstagramApiResult.Success -> {
          val json = resp.data
          val uid = sanitizeCredentialField(json.optString("user_id", "").ifBlank { json.optString("id", "") })
          val uname = json.optString("username", "").trim()
          val acctType = json.optString("account_type", "").trim()
          InstagramApiResult.Success(
            InstagramProfileInfo(
              userId = uid,
              username = uname,
              accountType = acctType,
            ),
          )
        }
        is InstagramApiResult.Failure -> resp
      }
    }

  /**
   * Test Facebook Page connection:
   * `GET https://graph.facebook.com/v26.0/<PAGE_ID>?fields=id,name&access_token=<token>`
   */
  suspend fun testFacebookPageConnection(
    pageId: String,
    pageAccessToken: String,
  ): InstagramApiResult<FacebookPageInfo> =
    withContext(Dispatchers.IO) {
      val cleanPageId = sanitizeCredentialField(pageId)
      val cleanToken = sanitizeInstagramToken(pageAccessToken)
      if (cleanPageId.isEmpty()) {
        return@withContext InstagramApiResult.Failure(
          code = InstagramErrorCode.MISSING_INSTAGRAM_CONFIG,
          message = "Facebook Page ID field is empty",
        )
      }
      if (cleanToken.isEmpty()) {
        return@withContext InstagramApiResult.Failure(
          code = InstagramErrorCode.MISSING_INSTAGRAM_CONFIG,
          message = "Facebook Page Access Token field is empty",
        )
      }

      val url =
        "${graphFacebookBaseUrl.trimEnd('/')}/$GRAPH_API_VERSION/$cleanPageId".toHttpUrl().newBuilder()
          .addQueryParameter("fields", "id,name")
          .addQueryParameter("access_token", cleanToken)
          .build()

      val req = Request.Builder().url(url).get().build()
      when (
        val resp =
          executeJson(
            request = req,
            platform = ApiPlatform.FACEBOOK,
            sensitiveToken = cleanToken,
            returnExactError = false,
          )
      ) {
        is InstagramApiResult.Success -> {
          val resolvedId = sanitizeCredentialField(resp.data.optString("id", "").ifBlank { cleanPageId })
          val pageName = resp.data.optString("name", "").trim().ifBlank { resolvedId }
          InstagramApiResult.Success(FacebookPageInfo(pageId = resolvedId, name = pageName))
        }
        is InstagramApiResult.Failure -> resp
      }
    }

  /**
   * Test Cloudinary unsigned upload by sending a tiny generated 16x16 JPEG to
   * `POST https://api.cloudinary.com/v1_1/<cloud_name>/image/upload`.
   */
  suspend fun testCloudinaryUpload(
    cloudName: String,
    uploadPreset: String,
    cacheDir: File,
  ): InstagramApiResult<String> =
    withContext(Dispatchers.IO) {
      val cleanCloud = sanitizeCredentialField(cloudName)
      val cleanPreset = sanitizeCredentialField(uploadPreset)
      if (cleanCloud.isBlank() || cleanPreset.isBlank()) {
        return@withContext InstagramApiResult.Failure(
          code = InstagramErrorCode.MISSING_CLOUDINARY_CONFIG,
          message = "Enter Cloudinary Cloud Name and Unsigned Upload Preset first",
        )
      }

      val tmpFile = File(cacheDir, "cloudinary_ping_${System.nanoTime()}.jpg")
      return@withContext try {
        val tinyBmp = createBitmap(16, 16).apply {
          eraseColor(android.graphics.Color.WHITE)
        }
        try {
          FileOutputStream(tmpFile).use { out ->
            tinyBmp.compress(Bitmap.CompressFormat.JPEG, 80, out)
          }
        } finally {
          tinyBmp.recycle()
        }

        uploadToCloudinary(
          cloudName = cleanCloud,
          uploadPreset = cleanPreset,
          imageFile = tmpFile,
          returnExactError = true,
        )
      } finally {
        runCatching { tmpFile.delete() }
      }
    }

  /**
   * Refreshes an active long-lived Instagram token if it is older than 24 h and younger than 60 days.
   */
  suspend fun refreshTokenIfNeeded(
    settings: InstagramSettings,
  ): InstagramApiResult<InstagramSettings> =
    withContext(Dispatchers.IO) {
      val now = clockMs()
      val cleanToken = sanitizeInstagramToken(settings.instagramAccessToken)
      if (cleanToken.isBlank()) {
        return@withContext InstagramApiResult.Failure(
          code = InstagramErrorCode.MISSING_INSTAGRAM_CONFIG,
          message = "Configure Instagram Access Token in Options",
        )
      }
      if (settings.isExpired(now)) {
        return@withContext InstagramApiResult.Failure(
          code = InstagramErrorCode.TOKEN_EXPIRED,
          message = TOKEN_EXPIRED_USER_MESSAGE,
        )
      }
      if (!settings.shouldRefreshToken(now)) {
        return@withContext InstagramApiResult.Success(settings)
      }

      val refreshUrl =
        "${graphInstagramBaseUrl.trimEnd('/')}/refresh_access_token".toHttpUrl().newBuilder()
          .addQueryParameter("grant_type", "ig_refresh_token")
          .addQueryParameter("access_token", cleanToken)
          .build()

      when (
        val resp =
          executeJson(
            request = Request.Builder().url(refreshUrl).get().build(),
            platform = ApiPlatform.INSTAGRAM,
            sensitiveToken = cleanToken,
          )
      ) {
        is InstagramApiResult.Success -> {
          val refreshedToken =
            sanitizeInstagramToken(resp.data.optString("access_token", "")).ifBlank { cleanToken }
          val expiresInSec = resp.data.optLong("expires_in", SIXTY_DAYS_SEC).coerceAtLeast(60L)
          val refreshedAt = clockMs()
          InstagramApiResult.Success(
            settings.copy(
              instagramAccessToken = refreshedToken,
              tokenAddedAtEpochMs = refreshedAt,
              tokenExpiresAtEpochMs = refreshedAt + expiresInSec * 1000L,
            ),
          )
        }
        is InstagramApiResult.Failure -> {
          if (resp.code == InstagramErrorCode.TOKEN_EXPIRED) resp
          else InstagramApiResult.Success(settings)
        }
      }
    }

  suspend fun uploadToCloudinary(
    cloudName: String,
    uploadPreset: String,
    imageFile: File,
    returnExactError: Boolean = false,
  ): InstagramApiResult<String> =
    withContext(Dispatchers.IO) {
      val cleanCloud = sanitizeCredentialField(cloudName)
      val cleanPreset = sanitizeCredentialField(uploadPreset)
      if (cleanCloud.isBlank() || cleanPreset.isBlank()) {
        return@withContext InstagramApiResult.Failure(
          code = InstagramErrorCode.MISSING_CLOUDINARY_CONFIG,
          message = "Configure Cloudinary Cloud Name & Unsigned Upload Preset in Options",
        )
      }
      if (!imageFile.exists() || !imageFile.isFile || imageFile.length() == 0L) {
        return@withContext InstagramApiResult.Failure(
          code = InstagramErrorCode.API_ERROR,
          message = "Prepared upload JPEG is missing",
        )
      }

      val url = "${cloudinaryBaseUrl.trimEnd('/')}/v1_1/$cleanCloud/image/upload"
      val body =
        MultipartBody.Builder()
          .setType(MultipartBody.FORM)
          .addFormDataPart("upload_preset", cleanPreset)
          .addFormDataPart(
            "file",
            imageFile.name,
            imageFile.asRequestBody("image/jpeg".toMediaType()),
          )
          .build()

      when (
        val res =
          executeJson(
            request = Request.Builder().url(url).post(body).build(),
            platform = ApiPlatform.CLOUDINARY,
            returnExactError = returnExactError,
          )
      ) {
        is InstagramApiResult.Success -> {
          val secureUrl = res.data.optString("secure_url", "").ifBlank { res.data.optString("url", "") }
          if (secureUrl.startsWith("https://", ignoreCase = true)) {
            InstagramApiResult.Success(secureUrl)
          } else {
            InstagramApiResult.Failure(
              code = InstagramErrorCode.IMAGE_URL_UNREACHABLE,
              message = "Cloudinary did not return a valid HTTPS image URL",
            )
          }
        }
        is InstagramApiResult.Failure -> res
      }
    }

  suspend fun publishImage(
    settings: InstagramSettings,
    preparedUploadFile: File,
    target: InstagramShareTarget,
    captionOverride: String? = null,
    pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
    maxPollAttempts: Int = DEFAULT_MAX_POLL_ATTEMPTS,
    onProgress: (String) -> Unit = {},
    onProfileResolved: (InstagramProfileInfo) -> Unit = {},
  ): InstagramApiResult<PublishedMediaOutcome> =
    withContext(Dispatchers.IO) {
      val cleanToken = sanitizeInstagramToken(settings.instagramAccessToken)
      if (cleanToken.isBlank()) {
        return@withContext InstagramApiResult.Failure(
          code = InstagramErrorCode.MISSING_INSTAGRAM_CONFIG,
          message = "Enter Instagram Access Token in Options",
        )
      }
      if (!settings.hasCloudinaryCredentials) {
        return@withContext InstagramApiResult.Failure(
          code = InstagramErrorCode.MISSING_CLOUDINARY_CONFIG,
          message = "Enter Cloudinary Cloud Name and Upload Preset in Options",
        )
      }

      val preparedSettings =
        when (
          val resolved =
            ensureInstagramUserIdAndValidToken(
              settings = settings,
              onProfileResolved = onProfileResolved,
            )
        ) {
          is InstagramApiResult.Success -> resolved.data
          is InstagramApiResult.Failure -> return@withContext resolved
        }

      onProgress("Uploading photo to Cloudinary")
      val secureUrl =
        when (
          val uploadRes =
            uploadToCloudinary(
              cloudName = preparedSettings.cloudinaryCloudName,
              uploadPreset = preparedSettings.cloudinaryUploadPreset,
              imageFile = preparedUploadFile,
            )
        ) {
          is InstagramApiResult.Success -> uploadRes.data
          is InstagramApiResult.Failure -> return@withContext uploadRes
        }

      publishInstagramWithUrl(
        settings = preparedSettings,
        secureUrl = secureUrl,
        target = target,
        captionOverride = captionOverride,
        pollIntervalMs = pollIntervalMs,
        maxPollAttempts = maxPollAttempts,
        onProgress = onProgress,
        onProfileResolved = onProfileResolved,
      )
    }

  suspend fun ensureInstagramUserIdAndValidToken(
    settings: InstagramSettings,
    onProfileResolved: (InstagramProfileInfo) -> Unit = {},
  ): InstagramApiResult<InstagramSettings> =
    withContext(Dispatchers.IO) {
      val refreshedRes = refreshTokenIfNeeded(settings)
      var active =
        when (refreshedRes) {
          is InstagramApiResult.Success -> refreshedRes.data
          is InstagramApiResult.Failure -> return@withContext refreshedRes
        }

      val existingUserId = sanitizeCredentialField(active.instagramUserId)
      if (existingUserId.isNotBlank()) {
        return@withContext InstagramApiResult.Success(active.copy(instagramUserId = existingUserId))
      }

      // Auto-heal blank User ID before publishing via GET /v26.0/me?fields=user_id,username
      when (val meRes = testInstagramConnection(active.instagramAccessToken)) {
        is InstagramApiResult.Success -> {
          val resolvedId = sanitizeCredentialField(meRes.data.userId)
          if (resolvedId.isBlank()) {
            return@withContext InstagramApiResult.Failure(
              code = InstagramErrorCode.MISSING_INSTAGRAM_CONFIG,
              message = "Could not resolve Instagram User ID from token",
            )
          }
          onProfileResolved(meRes.data)
          active =
            active.copy(
              instagramUserId = resolvedId,
              verifiedUsername = meRes.data.username.ifBlank { active.verifiedUsername },
              verifiedAccountType = meRes.data.accountType.ifBlank { active.verifiedAccountType },
            )
          InstagramApiResult.Success(active)
        }
        is InstagramApiResult.Failure -> meRes
      }
    }

  suspend fun publishInstagramWithUrl(
    settings: InstagramSettings,
    secureUrl: String,
    target: InstagramShareTarget,
    captionOverride: String? = null,
    pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
    maxPollAttempts: Int = DEFAULT_MAX_POLL_ATTEMPTS,
    onProgress: (String) -> Unit = {},
    onProfileResolved: (InstagramProfileInfo) -> Unit = {},
  ): InstagramApiResult<PublishedMediaOutcome> =
    withContext(Dispatchers.IO) {
      val preparedSettings =
        when (
          val resolved =
            ensureInstagramUserIdAndValidToken(
              settings = settings,
              onProfileResolved = onProfileResolved,
            )
        ) {
          is InstagramApiResult.Success -> resolved.data
          is InstagramApiResult.Failure -> return@withContext resolved
        }

      val effectiveCaption =
        captionOverride?.trim()?.takeIf { it.isNotEmpty() } ?: preparedSettings.defaultCaption.trim()
      val activeToken = sanitizeInstagramToken(preparedSettings.instagramAccessToken)
      val userId = sanitizeCredentialField(preparedSettings.instagramUserId)

      onProgress("Creating Instagram media container")
      val containerForm =
        FormBody.Builder().apply {
          add("image_url", secureUrl)
          add("access_token", activeToken)
          when (target) {
            InstagramShareTarget.STORY -> add("media_type", "STORIES")
            InstagramShareTarget.FEED -> {
              if (effectiveCaption.isNotBlank()) {
                add("caption", effectiveCaption)
              }
            }
          }
        }.build()

      val createUrl = "${graphInstagramBaseUrl.trimEnd('/')}/$GRAPH_API_VERSION/$userId/media"
      val createReq =
        Request.Builder()
          .url(createUrl)
          .header("Authorization", "Bearer $activeToken")
          .post(containerForm)
          .build()

      val createResp =
        executeJson(
          request = createReq,
          platform = ApiPlatform.INSTAGRAM,
          sensitiveToken = activeToken,
        )
      val creationId =
        when (createResp) {
          is InstagramApiResult.Success -> createResp.data.optString("id", "")
          is InstagramApiResult.Failure -> return@withContext createResp
        }

      if (creationId.isBlank()) {
        return@withContext InstagramApiResult.Failure(
          code = InstagramErrorCode.MEDIA_CONTAINER_FAILED,
          message = "Instagram did not return a container ID",
        )
      }

      onProgress("Processing on Instagram")
      val pollResult =
        waitForContainerReady(
          creationId = creationId,
          accessToken = activeToken,
          pollIntervalMs = pollIntervalMs,
          maxAttempts = maxPollAttempts,
        )
      if (pollResult is InstagramApiResult.Failure) {
        return@withContext pollResult
      }

      onProgress("Publishing to Instagram")
      val publishBody =
        FormBody.Builder()
          .add("creation_id", creationId)
          .add("access_token", activeToken)
          .build()

      val publishUrl =
        "${graphInstagramBaseUrl.trimEnd('/')}/$GRAPH_API_VERSION/$userId/media_publish"
      val publishReq =
        Request.Builder()
          .url(publishUrl)
          .header("Authorization", "Bearer $activeToken")
          .post(publishBody)
          .build()

      when (
        val publishResp =
          executeJson(
            request = publishReq,
            platform = ApiPlatform.INSTAGRAM,
            sensitiveToken = activeToken,
          )
      ) {
        is InstagramApiResult.Success -> {
          val mediaId = publishResp.data.optString("id", "")
          if (mediaId.isBlank()) {
            InstagramApiResult.Failure(
              code = InstagramErrorCode.API_ERROR,
              message = "Instagram did not return a published media ID",
            )
          } else {
            InstagramApiResult.Success(
              PublishedMediaOutcome(
                mediaId = mediaId,
                updatedSettings = preparedSettings,
              ),
            )
          }
        }
        is InstagramApiResult.Failure -> publishResp
      }
    }

  /**
   * Publishes an already-uploaded public HTTPS image URL directly to a Facebook Page:
   * `POST https://graph.facebook.com/v26.0/<PAGE_ID>/photos`
   */
  suspend fun publishPhotoToFacebookPageWithUrl(
    pageId: String,
    pageAccessToken: String,
    imageUrl: String,
    caption: String,
  ): InstagramApiResult<FacebookPublishOutcome> =
    withContext(Dispatchers.IO) {
      val cleanPageId = sanitizeCredentialField(pageId)
      val cleanToken = sanitizeInstagramToken(pageAccessToken)
      if (cleanPageId.isEmpty() || cleanToken.isEmpty()) {
        return@withContext InstagramApiResult.Failure(
          code = InstagramErrorCode.MISSING_INSTAGRAM_CONFIG,
          message = "Enter Facebook Page ID and Page Access Token in Options",
        )
      }
      if (!imageUrl.startsWith("https://", ignoreCase = true)) {
        return@withContext InstagramApiResult.Failure(
          code = InstagramErrorCode.IMAGE_URL_UNREACHABLE,
          message = "Valid HTTPS image URL required for Facebook Page publish",
        )
      }

      val form =
        FormBody.Builder().apply {
          add("url", imageUrl)
          add("published", "true")
          add("access_token", cleanToken)
          val cleanCap = caption.trim()
          if (cleanCap.isNotBlank()) {
            add("caption", cleanCap)
          }
        }.build()

      val endpoint = "${graphFacebookBaseUrl.trimEnd('/')}/$GRAPH_API_VERSION/$cleanPageId/photos"
      val req = Request.Builder().url(endpoint).post(form).build()

      when (
        val resp =
          executeJson(
            request = req,
            platform = ApiPlatform.FACEBOOK,
            sensitiveToken = cleanToken,
          )
      ) {
        is InstagramApiResult.Success -> {
          val postId =
            resp.data.optString("post_id", "").trim().ifBlank {
              resp.data.optString("id", "").trim()
            }
          if (postId.isBlank()) {
            InstagramApiResult.Failure(
              code = InstagramErrorCode.API_ERROR,
              message = "Facebook Page response did not return a post ID",
            )
          } else {
            InstagramApiResult.Success(
              FacebookPublishOutcome(
                postId = postId,
                postUrl = "https://www.facebook.com/$postId",
              ),
            )
          }
        }
        is InstagramApiResult.Failure -> resp
      }
    }

  /**
   * Uploads the image ONCE to Cloudinary and publishes in parallel to Instagram and/or Facebook Page.
   * Neither platform failure cancels or fails the other.
   */
  suspend fun publishToSocialPlatforms(
    settings: InstagramSettings,
    preparedUploadFile: File,
    target: InstagramShareTarget,
    publishInstagram: Boolean,
    publishFacebook: Boolean,
    captionOverride: String? = null,
    existingCloudinaryUrl: String? = null,
    pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
    maxPollAttempts: Int = DEFAULT_MAX_POLL_ATTEMPTS,
    onProgress: (String) -> Unit = {},
    onProfileResolved: (InstagramProfileInfo) -> Unit = {},
  ): SocialPublishBundleOutcome =
    withContext(Dispatchers.IO) {
      if (!publishInstagram && !publishFacebook) {
        return@withContext SocialPublishBundleOutcome()
      }

      val resolvedUrl =
        if (!existingCloudinaryUrl.isNullOrBlank()) {
          existingCloudinaryUrl
        } else {
          onProgress("Uploading photo to Cloudinary")
          when (
            val uploadRes =
              uploadToCloudinary(
                cloudName = settings.cloudinaryCloudName,
                uploadPreset = settings.cloudinaryUploadPreset,
                imageFile = preparedUploadFile,
              )
          ) {
            is InstagramApiResult.Success -> uploadRes.data
            is InstagramApiResult.Failure -> {
              return@withContext SocialPublishBundleOutcome(
                uploadFailure = uploadRes,
                instagramResult = if (publishInstagram) uploadRes else null,
                facebookResult = if (publishFacebook) uploadRes else null,
              )
            }
          }
        }

      val caption = captionOverride?.trim()?.takeIf { it.isNotEmpty() } ?: settings.defaultCaption.trim()

      supervisorScope {
        val igDeferred =
          if (publishInstagram) {
            async {
              publishInstagramWithUrl(
                settings = settings,
                secureUrl = resolvedUrl,
                target = target,
                captionOverride = caption,
                pollIntervalMs = pollIntervalMs,
                maxPollAttempts = maxPollAttempts,
                onProgress = onProgress,
                onProfileResolved = onProfileResolved,
              )
            }
          } else {
            null
          }

        val fbDeferred =
          if (publishFacebook) {
            async {
              onProgress("Publishing to Facebook Page")
              publishPhotoToFacebookPageWithUrl(
                pageId = settings.facebookPageId,
                pageAccessToken = settings.facebookPageAccessToken,
                imageUrl = resolvedUrl,
                caption = caption,
              )
            }
          } else {
            null
          }

        SocialPublishBundleOutcome(
          cloudinaryUrl = resolvedUrl,
          instagramResult = igDeferred?.await(),
          facebookResult = fbDeferred?.await(),
        )
      }
    }

  private suspend fun waitForContainerReady(
    creationId: String,
    accessToken: String,
    pollIntervalMs: Long,
    maxAttempts: Int,
  ): InstagramApiResult<Unit> {
    val cleanToken = sanitizeInstagramToken(accessToken)
    val statusUrl =
      "${graphInstagramBaseUrl.trimEnd('/')}/$GRAPH_API_VERSION/$creationId".toHttpUrl().newBuilder()
        .addQueryParameter("fields", "status_code,status")
        .addQueryParameter("access_token", cleanToken)
        .build()

    for (attempt in 0 until maxAttempts) {
      val req =
        Request.Builder()
          .url(statusUrl)
          .header("Authorization", "Bearer $cleanToken")
          .get()
          .build()
      when (
        val resp =
          executeJson(
            request = req,
            platform = ApiPlatform.INSTAGRAM,
            sensitiveToken = cleanToken,
          )
      ) {
        is InstagramApiResult.Success -> {
          val statusCode = resp.data.optString("status_code", "").uppercase()
          when (statusCode) {
            "FINISHED", "PUBLISHED" -> return InstagramApiResult.Success(Unit)
            "ERROR", "EXPIRED" -> {
              val detail = resp.data.optString("status", statusCode)
              val isUrlErr =
                detail.contains("url", ignoreCase = true) ||
                  detail.contains("fetch", ignoreCase = true) ||
                  detail.contains("download", ignoreCase = true) ||
                  detail.contains("uri", ignoreCase = true)
              return InstagramApiResult.Failure(
                code =
                  if (isUrlErr) InstagramErrorCode.IMAGE_URL_UNREACHABLE
                  else InstagramErrorCode.MEDIA_CONTAINER_FAILED,
                message =
                  if (isUrlErr) "Image URL not reachable by Instagram ($detail)"
                  else "Instagram media processing failed: $detail",
              )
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
      message = "Instagram container processing timed out (60s)",
    )
  }

  private fun executeJson(
    request: Request,
    platform: ApiPlatform,
    sensitiveToken: String? = null,
    returnExactError: Boolean = false,
  ): InstagramApiResult<JSONObject> {
    return try {
      httpClient.newCall(request).execute().use { response ->
        val rawBody = response.body?.string().orEmpty()
        val parsed = runCatching { if (rawBody.isBlank()) JSONObject() else JSONObject(rawBody) }.getOrNull()

        if (response.isSuccessful && parsed != null && !parsed.has("error")) {
          return InstagramApiResult.Success(parsed)
        }

        val errObj = parsed?.optJSONObject("error")
        val apiCode = errObj?.optInt("code", -1)?.takeIf { it >= 0 }
        val apiMsgRaw =
          errObj?.optString("error_user_msg", "")?.ifBlank { errObj.optString("message", "") }
            ?: parsed?.optString("error_message", "")?.ifBlank { parsed.optString("error_description", "") }
            ?: rawBody.ifBlank { "HTTP ${response.code}" }
        val apiMsg = redactToken(apiMsgRaw, sensitiveToken)

        val msgLower = apiMsg.lowercase()
        // CRITICAL (Part 3): Show "Token expired" ONLY when Meta API explicitly returns error code 190
        val mappedCode =
          when {
            apiCode == 190 -> InstagramErrorCode.TOKEN_EXPIRED
            apiCode == 4 ||
              apiCode == 17 ||
              apiCode == 32 ||
              apiCode == 613 ||
              apiCode == 80001 ||
              response.code == 429 -> InstagramErrorCode.RATE_LIMIT
            apiCode == 10 || apiCode == 200 || response.code == 403 ->
              InstagramErrorCode.MISSING_PERMISSIONS
            apiCode == 9004 ||
              msgLower.contains("image_url") ||
              msgLower.contains("media uri") ||
              msgLower.contains("could not be fetched") ||
              msgLower.contains("url is not reachable") ->
              InstagramErrorCode.IMAGE_URL_UNREACHABLE
            else -> InstagramErrorCode.API_ERROR
          }

        val message =
          when {
            mappedCode == InstagramErrorCode.TOKEN_EXPIRED && platform == ApiPlatform.FACEBOOK ->
              FACEBOOK_TOKEN_EXPIRED_USER_MESSAGE
            mappedCode == InstagramErrorCode.TOKEN_EXPIRED ->
              TOKEN_EXPIRED_USER_MESSAGE
            returnExactError -> apiMsg
            platform == ApiPlatform.FACEBOOK ->
              when (mappedCode) {
                InstagramErrorCode.MISSING_PERMISSIONS ->
                  "Missing Facebook Page permission (code ${apiCode ?: response.code}): grant pages_manage_posts ($apiMsg)"
                InstagramErrorCode.RATE_LIMIT ->
                  "Facebook Page rate limit reached (code ${apiCode ?: response.code}). Try again later."
                InstagramErrorCode.IMAGE_URL_UNREACHABLE ->
                  "Image URL not reachable by Facebook ($apiMsg)"
                else -> apiMsg.ifBlank { "Facebook API error (HTTP ${response.code})" }
              }
            else ->
              when (mappedCode) {
                InstagramErrorCode.MISSING_PERMISSIONS ->
                  "Missing permission: grant Instagram publishing permissions ($apiMsg)"
                InstagramErrorCode.RATE_LIMIT ->
                  "Instagram rate limit reached ($apiMsg). Try again later."
                InstagramErrorCode.IMAGE_URL_UNREACHABLE ->
                  "Image URL not reachable by Instagram ($apiMsg)"
                else -> apiMsg.ifBlank { "Instagram API error (HTTP ${response.code})" }
              }
          }

        val rawDetail =
          "HTTP ${response.code} | code=${apiCode?.toString() ?: "none"} | $apiMsg"

        InstagramApiResult.Failure(
          code = mappedCode,
          message = message,
          httpStatus = response.code,
          apiErrorCode = apiCode,
          rawDetail = rawDetail,
        )
      }
    } catch (e: IOException) {
      val safeMsg = redactToken(e.message ?: "connection failed", sensitiveToken)
      InstagramApiResult.Failure(
        code = InstagramErrorCode.NETWORK_ERROR,
        message = "Network error: $safeMsg",
        rawDetail = "HTTP none | code=NETWORK_ERROR | $safeMsg",
      )
    } catch (e: Exception) {
      val safeMsg = redactToken(e.message ?: "Unexpected API error", sensitiveToken)
      InstagramApiResult.Failure(
        code = InstagramErrorCode.API_ERROR,
        message = safeMsg,
        rawDetail = "HTTP none | code=CLIENT_ERROR | $safeMsg",
      )
    }
  }

  private fun redactToken(input: String, sensitiveToken: String?): String {
    var out = input.replace(Regex("access_token=[^&\\s]+"), "access_token=[REDACTED]")
    val tok = sensitiveToken?.trim().orEmpty()
    if (tok.isNotEmpty()) {
      out = out.replace(tok, "[REDACTED]")
    }
    return out
  }

  companion object {
    const val GRAPH_API_VERSION = "v26.0"
    const val TOKEN_EXPIRED_USER_MESSAGE =
      "Token expired: generate a new one from the Meta dashboard"
    const val FACEBOOK_TOKEN_EXPIRED_USER_MESSAGE =
      "Facebook Page token expired or invalid (code 190): generate a new one"
    const val DEFAULT_POLL_INTERVAL_MS = 2_000L
    const val DEFAULT_MAX_POLL_ATTEMPTS = 30 // 30 * 2s = 60s timeout
    private const val SIXTY_DAYS_SEC = 5_184_000L

    private const val DEFAULT_GRAPH_INSTAGRAM_BASE_URL = "https://graph.instagram.com"
    private const val DEFAULT_GRAPH_FACEBOOK_BASE_URL = "https://graph.facebook.com"
    private const val DEFAULT_CLOUDINARY_BASE_URL = "https://api.cloudinary.com"

    fun defaultOkHttpClient(): OkHttpClient =
      OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(45, TimeUnit.SECONDS)
        .build()
  }
}
