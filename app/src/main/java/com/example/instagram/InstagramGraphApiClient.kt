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
 * Meta Instagram & Facebook Graph API (`v27.0` default, supports `v21.0`–`v27.0`) and Cloudinary unsigned upload client.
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
    val resolvedPageAccessToken: String? = null,
    val grantedPermissions: List<String> = emptyList(),
    val missingPermissions: List<String> = emptyList(),
    val pageTasks: List<String> = emptyList(),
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
   * - For `IG...` (Instagram Login) tokens:
   *   `GET https://graph.instagram.com/{version}/me?fields=user_id,username&access_token=<token>`
   * - For `EAA...` (Facebook Login / Graph API Explorer) tokens:
   *   `GET https://graph.facebook.com/{version}/{ig_user_id}?fields=id,username&access_token=<token>`
   *   (or `/me/accounts?fields=instagram_business_account{id,username}` if User ID is blank).
   */
  suspend fun testInstagramConnection(
    accessToken: String,
    instagramUserId: String = "",
    graphApiVersion: String = GRAPH_API_VERSION,
  ): InstagramApiResult<InstagramProfileInfo> =
    withContext(Dispatchers.IO) {
      val token = sanitizeInstagramToken(accessToken)
      if (token.isEmpty()) {
        return@withContext InstagramApiResult.Failure(
          code = InstagramErrorCode.MISSING_INSTAGRAM_CONFIG,
          message = "Access token field is empty",
        )
      }
      val tokenType = classifyInstagramToken(token)
      if (tokenType == InstagramTokenType.APP_SECRET_OR_HEX_KEY) {
        return@withContext InstagramApiResult.Failure(
          code = InstagramErrorCode.INVALID_TOKEN,
          message = APP_SECRET_PASTED_MESSAGE,
          rawDetail =
            "LOCAL_CHECK | length=${token.length} (32-char hex) | Expected a User Access Token starting with IG... or EAA...",
        )
      }

      val cleanVersion = sanitizeGraphApiVersion(graphApiVersion)
      val cleanUserId = sanitizeCredentialField(instagramUserId)

      if (tokenType == InstagramTokenType.FACEBOOK_LOGIN) {
        return@withContext testFacebookLoginInstagramConnection(
          token = token,
          instagramUserId = cleanUserId,
          version = cleanVersion,
        )
      }

      val url =
        "${graphInstagramBaseUrl.trimEnd('/')}/$cleanVersion/me".toHttpUrl().newBuilder()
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

  private fun testFacebookLoginInstagramConnection(
    token: String,
    instagramUserId: String,
    version: String,
  ): InstagramApiResult<InstagramProfileInfo> {
    if (instagramUserId.isNotBlank()) {
      val url =
        "${graphFacebookBaseUrl.trimEnd('/')}/$version/$instagramUserId".toHttpUrl().newBuilder()
          .addQueryParameter("fields", "id,username")
          .addQueryParameter("access_token", token)
          .build()
      val req = Request.Builder().url(url).get().build()
      return when (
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
          val uid = sanitizeCredentialField(json.optString("id", "").ifBlank { instagramUserId })
          val uname = json.optString("username", "").trim()
          val acctType = json.optString("account_type", "").ifBlank { "Business/Creator (Facebook Login)" }
          InstagramApiResult.Success(InstagramProfileInfo(userId = uid, username = uname, accountType = acctType))
        }
        is InstagramApiResult.Failure -> resp
      }
    }

    val accountsUrl =
      "${graphFacebookBaseUrl.trimEnd('/')}/$version/me/accounts".toHttpUrl().newBuilder()
        .addQueryParameter("fields", "instagram_business_account{id,username},name")
        .addQueryParameter("access_token", token)
        .build()
    val req = Request.Builder().url(accountsUrl).get().build()
    return when (
      val resp =
        executeJson(
          request = req,
          platform = ApiPlatform.INSTAGRAM,
          sensitiveToken = token,
          returnExactError = true,
        )
    ) {
      is InstagramApiResult.Success -> {
        val dataArr = resp.data.optJSONArray("data")
        if (dataArr != null) {
          for (i in 0 until dataArr.length()) {
            val pageObj = dataArr.optJSONObject(i) ?: continue
            val igObj = pageObj.optJSONObject("instagram_business_account") ?: continue
            val uid = sanitizeCredentialField(igObj.optString("id", ""))
            if (uid.isNotBlank()) {
              val uname = igObj.optString("username", "").trim()
              return InstagramApiResult.Success(
                InstagramProfileInfo(
                  userId = uid,
                  username = uname,
                  accountType = "Business/Creator (Facebook Login)",
                ),
              )
            }
          }
        }
        InstagramApiResult.Failure(
          code = InstagramErrorCode.MISSING_INSTAGRAM_CONFIG,
          message =
            "EAA token is valid, but no linked Instagram Business account was returned. Enter your Instagram User ID or grant pages_show_list + instagram_basic.",
        )
      }
      is InstagramApiResult.Failure -> resp
    }
  }

  /**
   * Test Facebook Page connection:
   * `GET https://graph.facebook.com/{version}/<PAGE_ID>?fields=id,name&access_token=<token>`
   *
   * For real Meta Facebook tokens (`EAA...`), also verifies required permissions
   * (`pages_show_list`, `pages_read_engagement`, `pages_manage_posts`), Page ownership/tasks,
   * and automatically exchanges a User Access Token for the Page's own Access Token when available.
   */
  suspend fun testFacebookPageConnection(
    pageId: String,
    pageAccessToken: String,
    graphApiVersion: String = GRAPH_API_VERSION,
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
      if (classifyInstagramToken(cleanToken) == InstagramTokenType.APP_SECRET_OR_HEX_KEY) {
        return@withContext InstagramApiResult.Failure(
          code = InstagramErrorCode.INVALID_TOKEN,
          message = APP_SECRET_PASTED_MESSAGE,
          rawDetail =
            "LOCAL_CHECK | length=${cleanToken.length} (32-char hex) | Expected a Facebook Page/User Access Token starting with EAA...",
        )
      }

      val cleanVersion = sanitizeGraphApiVersion(graphApiVersion)
      val baseUrl = graphFacebookBaseUrl.trimEnd('/')
      val pageUrl =
        "$baseUrl/$cleanVersion/$cleanPageId".toHttpUrl().newBuilder()
          .addQueryParameter("fields", "id,name")
          .addQueryParameter("access_token", cleanToken)
          .build()

      val pageResp =
        executeJson(
          request = Request.Builder().url(pageUrl).get().build(),
          platform = ApiPlatform.FACEBOOK,
          sensitiveToken = cleanToken,
          returnExactError = false,
        )
      if (pageResp is InstagramApiResult.Failure) {
        return@withContext pageResp
      }

      val pageJson = (pageResp as InstagramApiResult.Success).data
      val resolvedId = sanitizeCredentialField(pageJson.optString("id", "").ifBlank { cleanPageId })
      var pageName = pageJson.optString("name", "").trim().ifBlank { resolvedId }

      if (!cleanToken.startsWith("EAA", ignoreCase = true)) {
        val tasksArr = pageJson.optJSONArray("tasks")
        val tasks = extractStringList(tasksArr)
        if (tasks.isNotEmpty() && !hasPagePublishTask(tasks)) {
          return@withContext InstagramApiResult.Failure(
            code = InstagramErrorCode.MISSING_PERMISSIONS,
            message =
              "Missing Facebook Page permission: Page tasks lack CREATE_CONTENT/MANAGE for pages_manage_posts",
            rawDetail = "LOCAL_CHECK | tasks=${tasks.joinToString(",")}",
          )
        }
        return@withContext InstagramApiResult.Success(
          FacebookPageInfo(pageId = resolvedId, name = pageName, pageTasks = tasks),
        )
      }

      // Check User Access Token permissions first; Page Access Tokens return a node-type error on /me/permissions
      val permUrl =
        "$baseUrl/$cleanVersion/me/permissions".toHttpUrl().newBuilder()
          .addQueryParameter("access_token", cleanToken)
          .build()
      val permResp =
        executeJson(
          request = Request.Builder().url(permUrl).get().build(),
          platform = ApiPlatform.FACEBOOK,
          sensitiveToken = cleanToken,
          returnExactError = true,
        )

      var resolvedPageToken: String? = null
      var grantedPermissions: List<String> = emptyList()
      var pageTasks: List<String> = emptyList()

      when (permResp) {
        is InstagramApiResult.Success -> {
          val dataArr = permResp.data.optJSONArray("data")
          val grantedSet = linkedSetOf<String>()
          val declinedSet = linkedSetOf<String>()
          if (dataArr != null) {
            for (i in 0 until dataArr.length()) {
              val item = dataArr.optJSONObject(i) ?: continue
              val perm = item.optString("permission", "").trim()
              val status = item.optString("status", "").trim().lowercase()
              if (perm.isNotEmpty()) {
                if (status == "granted") grantedSet += perm else declinedSet += perm
              }
            }
          }
          grantedPermissions = grantedSet.toList()
          val missing = REQUIRED_FACEBOOK_PAGE_PERMISSIONS.filter { it !in grantedSet }
          if (missing.isNotEmpty()) {
            return@withContext InstagramApiResult.Failure(
              code = InstagramErrorCode.MISSING_PERMISSIONS,
              message =
                "Missing Facebook Page permission: ${missing.joinToString(", ")}. Grant pages_show_list, pages_read_engagement, and pages_manage_posts in Meta Graph API Explorer.",
              rawDetail =
                "PERMISSIONS_CHECK | granted=${grantedSet.joinToString(",")} | missing=${missing.joinToString(",")} | declined=${declinedSet.joinToString(",")}",
            )
          }

          // Exchange the User Access Token for the target Page's own Page Access Token
          val accountsUrl =
            "$baseUrl/$cleanVersion/me/accounts".toHttpUrl().newBuilder()
              .addQueryParameter("fields", "id,name,access_token,tasks")
              .addQueryParameter("access_token", cleanToken)
              .build()
          when (
            val acctResp =
              executeJson(
                request = Request.Builder().url(accountsUrl).get().build(),
                platform = ApiPlatform.FACEBOOK,
                sensitiveToken = cleanToken,
                returnExactError = false,
              )
          ) {
            is InstagramApiResult.Success -> {
              val accts = acctResp.data.optJSONArray("data")
              var matchedObj: JSONObject? = null
              if (accts != null) {
                for (i in 0 until accts.length()) {
                  val obj = accts.optJSONObject(i) ?: continue
                  val id = sanitizeCredentialField(obj.optString("id", ""))
                  if (id == resolvedId || id == cleanPageId) {
                    matchedObj = obj
                    break
                  }
                }
              }
              if (matchedObj == null) {
                return@withContext InstagramApiResult.Failure(
                  code = InstagramErrorCode.MISSING_PERMISSIONS,
                  message =
                    "Missing Facebook Page permission: Page $resolvedId was not returned in /me/accounts. Select this Page when generating your token with pages_show_list and pages_manage_posts.",
                  rawDetail = "ACCOUNTS_CHECK | pageId=$resolvedId not in /me/accounts",
                )
              }
              val matchedName = matchedObj.optString("name", "").trim()
              if (matchedName.isNotBlank()) pageName = matchedName
              pageTasks = extractStringList(matchedObj.optJSONArray("tasks"))
              if (pageTasks.isNotEmpty() && !hasPagePublishTask(pageTasks)) {
                return@withContext InstagramApiResult.Failure(
                  code = InstagramErrorCode.MISSING_PERMISSIONS,
                  message =
                    "Missing Facebook Page permission: Your role on \"$pageName\" lacks CREATE_CONTENT/MANAGE permission for pages_manage_posts.",
                  rawDetail = "TASKS_CHECK | tasks=${pageTasks.joinToString(",")}",
                )
              }
              val exchangedTok = sanitizeInstagramToken(matchedObj.optString("access_token", ""))
              if (exchangedTok.isNotBlank()) {
                resolvedPageToken = exchangedTok
              }
            }
            is InstagramApiResult.Failure -> return@withContext acctResp
          }
        }
        is InstagramApiResult.Failure -> {
          val rawLower = permResp.rawDetail.orEmpty().lowercase()
          val isPageTokenNodeErr =
            permResp.apiErrorCode == 100 ||
              permResp.apiErrorCode == 2500 ||
              rawLower.contains("node type (page)") ||
              rawLower.contains("user access token") ||
              rawLower.contains("nonexisting field (permissions)")
          if (!isPageTokenNodeErr) {
            return@withContext permResp
          }
          // Token is a Page Access Token: verify ownership (/me matches pageId) and tasks on the Page
          val meUrl =
            "$baseUrl/$cleanVersion/me".toHttpUrl().newBuilder()
              .addQueryParameter("fields", "id,name")
              .addQueryParameter("access_token", cleanToken)
              .build()
          when (
            val meResp =
              executeJson(
                request = Request.Builder().url(meUrl).get().build(),
                platform = ApiPlatform.FACEBOOK,
                sensitiveToken = cleanToken,
                returnExactError = false,
              )
          ) {
            is InstagramApiResult.Success -> {
              val meId = sanitizeCredentialField(meResp.data.optString("id", ""))
              if (meId.isNotBlank() && meId != resolvedId) {
                return@withContext InstagramApiResult.Failure(
                  code = InstagramErrorCode.MISSING_PERMISSIONS,
                  message =
                    "Missing Facebook Page permission: Token belongs to Page/User $meId, not configured Page $resolvedId.",
                  rawDetail = "OWNERSHIP_CHECK | tokenOwner=$meId | expectedPage=$resolvedId",
                )
              }
            }
            is InstagramApiResult.Failure -> {
              if (meResp.code == InstagramErrorCode.TOKEN_EXPIRED || meResp.code == InstagramErrorCode.INVALID_TOKEN) {
                return@withContext meResp
              }
            }
          }

          val tasksUrl =
            "$baseUrl/$cleanVersion/$resolvedId".toHttpUrl().newBuilder()
              .addQueryParameter("fields", "id,name,tasks")
              .addQueryParameter("access_token", cleanToken)
              .build()
          when (
            val tasksResp =
              executeJson(
                request = Request.Builder().url(tasksUrl).get().build(),
                platform = ApiPlatform.FACEBOOK,
                sensitiveToken = cleanToken,
                returnExactError = false,
              )
          ) {
            is InstagramApiResult.Success -> {
              pageTasks = extractStringList(tasksResp.data.optJSONArray("tasks"))
              if (pageTasks.isNotEmpty() && !hasPagePublishTask(pageTasks)) {
                return@withContext InstagramApiResult.Failure(
                  code = InstagramErrorCode.MISSING_PERMISSIONS,
                  message =
                    "Missing Facebook Page permission: Token tasks (${pageTasks.joinToString(", ")}) lack CREATE_CONTENT/MANAGE for pages_manage_posts.",
                  rawDetail = "PAGE_TASKS_CHECK | tasks=${pageTasks.joinToString(",")}",
                )
              }
            }
            is InstagramApiResult.Failure -> {
              if (tasksResp.code == InstagramErrorCode.MISSING_PERMISSIONS ||
                tasksResp.code == InstagramErrorCode.TOKEN_EXPIRED ||
                tasksResp.code == InstagramErrorCode.INVALID_TOKEN
              ) {
                return@withContext tasksResp
              }
            }
          }
        }
      }

      InstagramApiResult.Success(
        FacebookPageInfo(
          pageId = resolvedId,
          name = pageName,
          resolvedPageAccessToken = resolvedPageToken,
          grantedPermissions = grantedPermissions,
          pageTasks = pageTasks,
        ),
      )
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
   * Refreshes an active long-lived Instagram Login (`IG...`) token if it is older than 24 h and younger than 60 days.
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
      val tokenType = classifyInstagramToken(cleanToken)
      if (tokenType == InstagramTokenType.APP_SECRET_OR_HEX_KEY) {
        return@withContext InstagramApiResult.Failure(
          code = InstagramErrorCode.INVALID_TOKEN,
          message = APP_SECRET_PASTED_MESSAGE,
        )
      }
      if (tokenType == InstagramTokenType.FACEBOOK_LOGIN) {
        // EAA... tokens use graph.facebook.com and do not support ig_refresh_token
        return@withContext InstagramApiResult.Success(settings)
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

      when (val resp = executeInstagramTokenRefresh(cleanToken)) {
        is InstagramApiResult.Success -> {
          val (refreshedToken, expiresInSec) = resp.data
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
          if (resp.code == InstagramErrorCode.TOKEN_EXPIRED || resp.code == InstagramErrorCode.INVALID_TOKEN) {
            resp
          } else {
            InstagramApiResult.Success(settings)
          }
        }
      }
    }

  /**
   * Explicitly refreshes a long-lived `IG...` token on user request via `GET /refresh_access_token`.
   */
  suspend fun refreshTokenNow(
    settings: InstagramSettings,
  ): InstagramApiResult<InstagramSettings> =
    withContext(Dispatchers.IO) {
      val cleanToken = sanitizeInstagramToken(settings.instagramAccessToken)
      if (cleanToken.isBlank()) {
        return@withContext InstagramApiResult.Failure(
          code = InstagramErrorCode.MISSING_INSTAGRAM_CONFIG,
          message = "Access token field is empty",
        )
      }
      when (classifyInstagramToken(cleanToken)) {
        InstagramTokenType.APP_SECRET_OR_HEX_KEY ->
          return@withContext InstagramApiResult.Failure(
            code = InstagramErrorCode.INVALID_TOKEN,
            message = APP_SECRET_PASTED_MESSAGE,
          )
        InstagramTokenType.FACEBOOK_LOGIN ->
          return@withContext InstagramApiResult.Failure(
            code = InstagramErrorCode.API_ERROR,
            message =
              "Facebook Login (EAA...) tokens cannot use ig_refresh_token. Regenerate or extend them in Meta Graph API Explorer.",
          )
        else -> Unit
      }

      when (val resp = executeInstagramTokenRefresh(cleanToken)) {
        is InstagramApiResult.Success -> {
          val (refreshedToken, expiresInSec) = resp.data
          val refreshedAt = clockMs()
          InstagramApiResult.Success(
            settings.copy(
              instagramAccessToken = refreshedToken,
              tokenAddedAtEpochMs = refreshedAt,
              tokenExpiresAtEpochMs = refreshedAt + expiresInSec * 1000L,
            ),
          )
        }
        is InstagramApiResult.Failure -> resp
      }
    }

  private fun executeInstagramTokenRefresh(cleanToken: String): InstagramApiResult<Pair<String, Long>> {
    val refreshUrl =
      "${graphInstagramBaseUrl.trimEnd('/')}/refresh_access_token".toHttpUrl().newBuilder()
        .addQueryParameter("grant_type", "ig_refresh_token")
        .addQueryParameter("access_token", cleanToken)
        .build()

    return when (
      val resp =
        executeJson(
          request = Request.Builder().url(refreshUrl).get().build(),
          platform = ApiPlatform.INSTAGRAM,
          sensitiveToken = cleanToken,
          returnExactError = true,
        )
    ) {
      is InstagramApiResult.Success -> {
        val refreshedToken =
          sanitizeInstagramToken(resp.data.optString("access_token", "")).ifBlank { cleanToken }
        val expiresInSec = resp.data.optLong("expires_in", SIXTY_DAYS_SEC).coerceAtLeast(60L)
        InstagramApiResult.Success(refreshedToken to expiresInSec)
      }
      is InstagramApiResult.Failure -> resp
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

      // Auto-heal blank User ID before publishing via /me (IG...) or /me/accounts (EAA...)
      when (
        val meRes =
          testInstagramConnection(
            accessToken = active.instagramAccessToken,
            instagramUserId = existingUserId,
            graphApiVersion = active.graphApiVersion,
          )
      ) {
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
      val apiVersion = sanitizeGraphApiVersion(preparedSettings.graphApiVersion)
      val apiBaseUrl = baseUrlForInstagramToken(activeToken).trimEnd('/')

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

      val createUrl = "$apiBaseUrl/$apiVersion/$userId/media"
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
          baseUrl = apiBaseUrl,
          apiVersion = apiVersion,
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

      val publishUrl = "$apiBaseUrl/$apiVersion/$userId/media_publish"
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
   * `POST https://graph.facebook.com/{version}/<PAGE_ID>/photos`
   *
   * Automatically resolves a Page Access Token if a User Access Token (`EAA...`) was stored.
   */
  suspend fun publishPhotoToFacebookPageWithUrl(
    pageId: String,
    pageAccessToken: String,
    imageUrl: String,
    caption: String,
    graphApiVersion: String = GRAPH_API_VERSION,
    onResolvedPageToken: (pageName: String, resolvedToken: String) -> Unit = { _, _ -> },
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
      if (classifyInstagramToken(cleanToken) == InstagramTokenType.APP_SECRET_OR_HEX_KEY) {
        return@withContext InstagramApiResult.Failure(
          code = InstagramErrorCode.INVALID_TOKEN,
          message = APP_SECRET_PASTED_MESSAGE,
        )
      }
      if (!imageUrl.startsWith("https://", ignoreCase = true)) {
        return@withContext InstagramApiResult.Failure(
          code = InstagramErrorCode.IMAGE_URL_UNREACHABLE,
          message = "Valid HTTPS image URL required for Facebook Page publish",
        )
      }

      val cleanVersion = sanitizeGraphApiVersion(graphApiVersion)
      val firstAttempt =
        postFacebookPagePhoto(
          pageId = cleanPageId,
          token = cleanToken,
          imageUrl = imageUrl,
          caption = caption,
          version = cleanVersion,
        )

      if (firstAttempt is InstagramApiResult.Failure &&
        cleanToken.startsWith("EAA", ignoreCase = true) &&
        (firstAttempt.code == InstagramErrorCode.MISSING_PERMISSIONS ||
          firstAttempt.apiErrorCode == 200 ||
          firstAttempt.apiErrorCode == 10 ||
          firstAttempt.apiErrorCode == 210)
      ) {
        val resolved = resolvePageAccessTokenFromUserToken(cleanPageId, cleanToken, cleanVersion)
        if (resolved != null && resolved.second != cleanToken) {
          onResolvedPageToken(resolved.first, resolved.second)
          return@withContext postFacebookPagePhoto(
            pageId = cleanPageId,
            token = resolved.second,
            imageUrl = imageUrl,
            caption = caption,
            version = cleanVersion,
          )
        }
      }
      firstAttempt
    }

  private fun postFacebookPagePhoto(
    pageId: String,
    token: String,
    imageUrl: String,
    caption: String,
    version: String,
  ): InstagramApiResult<FacebookPublishOutcome> {
    val form =
      FormBody.Builder().apply {
        add("url", imageUrl)
        add("published", "true")
        add("access_token", token)
        val cleanCap = caption.trim()
        if (cleanCap.isNotBlank()) {
          add("caption", cleanCap)
        }
      }.build()

    val endpoint = "${graphFacebookBaseUrl.trimEnd('/')}/$version/$pageId/photos"
    val req = Request.Builder().url(endpoint).post(form).build()

    return when (
      val resp =
        executeJson(
          request = req,
          platform = ApiPlatform.FACEBOOK,
          sensitiveToken = token,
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

  private fun resolvePageAccessTokenFromUserToken(
    pageId: String,
    userToken: String,
    version: String,
  ): Pair<String, String>? {
    val baseUrl = graphFacebookBaseUrl.trimEnd('/')
    val acctUrl =
      "$baseUrl/$version/me/accounts".toHttpUrl().newBuilder()
        .addQueryParameter("fields", "id,name,access_token,tasks")
        .addQueryParameter("access_token", userToken)
        .build()
    val acctResp =
      executeJson(
        request = Request.Builder().url(acctUrl).get().build(),
        platform = ApiPlatform.FACEBOOK,
        sensitiveToken = userToken,
      )
    if (acctResp is InstagramApiResult.Success) {
      val accts = acctResp.data.optJSONArray("data")
      if (accts != null) {
        for (i in 0 until accts.length()) {
          val obj = accts.optJSONObject(i) ?: continue
          if (sanitizeCredentialField(obj.optString("id", "")) == pageId) {
            val tok = sanitizeInstagramToken(obj.optString("access_token", ""))
            val name = obj.optString("name", "").trim()
            if (tok.isNotBlank()) return name to tok
          }
        }
      }
    }

    val directUrl =
      "$baseUrl/$version/$pageId".toHttpUrl().newBuilder()
        .addQueryParameter("fields", "name,access_token")
        .addQueryParameter("access_token", userToken)
        .build()
    val directResp =
      executeJson(
        request = Request.Builder().url(directUrl).get().build(),
        platform = ApiPlatform.FACEBOOK,
        sensitiveToken = userToken,
      )
    if (directResp is InstagramApiResult.Success) {
      val tok = sanitizeInstagramToken(directResp.data.optString("access_token", ""))
      val name = directResp.data.optString("name", "").trim()
      if (tok.isNotBlank()) return name to tok
    }
    return null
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
                graphApiVersion = settings.graphApiVersion,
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

  private fun baseUrlForInstagramToken(token: String): String =
    if (classifyInstagramToken(token) == InstagramTokenType.FACEBOOK_LOGIN) {
      graphFacebookBaseUrl
    } else {
      graphInstagramBaseUrl
    }

  private suspend fun waitForContainerReady(
    baseUrl: String,
    apiVersion: String,
    creationId: String,
    accessToken: String,
    pollIntervalMs: Long,
    maxAttempts: Int,
  ): InstagramApiResult<Unit> {
    val cleanToken = sanitizeInstagramToken(accessToken)
    val statusUrl =
      "${baseUrl.trimEnd('/')}/$apiVersion/$creationId".toHttpUrl().newBuilder()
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
        val apiSubcode = errObj?.optInt("error_subcode", -1)?.takeIf { it >= 0 }
        val apiMsgRaw =
          errObj?.optString("error_user_msg", "")?.ifBlank { errObj.optString("message", "") }
            ?: parsed?.optString("error_message", "")?.ifBlank { parsed.optString("error_description", "") }
            ?: rawBody.ifBlank { "HTTP ${response.code}" }
        val apiMsg = redactToken(apiMsgRaw, sensitiveToken)

        val msgLower = apiMsg.lowercase()
        val isMalformed190 =
          apiCode == 190 &&
            apiSubcode != 463 &&
            apiSubcode != 467 &&
            !msgLower.contains("expired") &&
            (msgLower.contains("cannot parse") ||
              msgLower.contains("malformed") ||
              msgLower.contains("could not be parsed") ||
              msgLower.contains("syntax") ||
              msgLower.contains("token is invalid"))

        // Distinguish malformed/wrong tokens, expired tokens (code=190 + expired/463/467), and missing permissions
        val mappedCode =
          when {
            isMalformed190 -> InstagramErrorCode.INVALID_TOKEN
            apiCode == 190 -> InstagramErrorCode.TOKEN_EXPIRED
            apiCode == 4 ||
              apiCode == 17 ||
              apiCode == 32 ||
              apiCode == 613 ||
              apiCode == 80001 ||
              response.code == 429 -> InstagramErrorCode.RATE_LIMIT
            apiCode == 10 ||
              apiCode == 200 ||
              apiCode == 210 ||
              apiCode == 220 ||
              response.code == 403 ||
              msgLower.contains("permission") ->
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
            mappedCode == InstagramErrorCode.INVALID_TOKEN -> INVALID_TOKEN_USER_MESSAGE
            mappedCode == InstagramErrorCode.TOKEN_EXPIRED && platform == ApiPlatform.FACEBOOK ->
              FACEBOOK_TOKEN_EXPIRED_USER_MESSAGE
            mappedCode == InstagramErrorCode.TOKEN_EXPIRED ->
              TOKEN_EXPIRED_USER_MESSAGE
            mappedCode == InstagramErrorCode.MISSING_PERMISSIONS && platform == ApiPlatform.FACEBOOK ->
              "Missing Facebook Page permission (code ${apiCode ?: response.code}): grant pages_show_list, pages_read_engagement, and pages_manage_posts using a Page Access Token ($apiMsg)"
            mappedCode == InstagramErrorCode.MISSING_PERMISSIONS ->
              "Missing Instagram permissions (code ${apiCode ?: response.code}): grant instagram_business_basic & instagram_business_content_publish ($apiMsg)"
            returnExactError -> apiMsg
            platform == ApiPlatform.FACEBOOK ->
              when (mappedCode) {
                InstagramErrorCode.RATE_LIMIT ->
                  "Facebook Page rate limit reached (code ${apiCode ?: response.code}). Try again later."
                InstagramErrorCode.IMAGE_URL_UNREACHABLE ->
                  "Image URL not reachable by Facebook ($apiMsg)"
                else -> apiMsg.ifBlank { "Facebook API error (HTTP ${response.code})" }
              }
            else ->
              when (mappedCode) {
                InstagramErrorCode.RATE_LIMIT ->
                  "Instagram rate limit reached ($apiMsg). Try again later."
                InstagramErrorCode.IMAGE_URL_UNREACHABLE ->
                  "Image URL not reachable by Instagram ($apiMsg)"
                else -> apiMsg.ifBlank { "Instagram API error (HTTP ${response.code})" }
              }
          }

        val subcodePart = apiSubcode?.let { " | subcode=$it" }.orEmpty()
        val rawDetail =
          "HTTP ${response.code} | code=${apiCode?.toString() ?: "none"}$subcodePart | $apiMsg"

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
    const val GRAPH_API_VERSION = InstagramSettings.DEFAULT_GRAPH_API_VERSION
    val REQUIRED_FACEBOOK_PAGE_PERMISSIONS =
      listOf("pages_show_list", "pages_read_engagement", "pages_manage_posts")

    private fun extractStringList(arr: org.json.JSONArray?): List<String> {
      if (arr == null) return emptyList()
      return buildList(arr.length()) {
        for (i in 0 until arr.length()) {
          val v = arr.optString(i, "").trim()
          if (v.isNotEmpty()) add(v)
        }
      }
    }

    private fun hasPagePublishTask(tasks: List<String>): Boolean =
      tasks.any { it.equals("CREATE_CONTENT", ignoreCase = true) || it.equals("MANAGE", ignoreCase = true) }
    const val TOKEN_EXPIRED_USER_MESSAGE =
      "Token expired: generate a new one from the Meta dashboard"
    const val INVALID_TOKEN_USER_MESSAGE =
      "Invalid or malformed OAuth token (code 190) — Meta could not parse it. Paste a full IG... (Instagram Login) or EAA... (Facebook Login) User Access Token, not an App Secret."
    const val APP_SECRET_PASTED_MESSAGE =
      "This 32-char hex string looks like an App Secret, not an OAuth Access Token. Generate a User Access Token (starts with IG... or EAA...) in the Meta Developer Dashboard."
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
