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
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * Meta Instagram & Facebook Graph API (`v27.0`) and Cloudinary unsigned upload client.
 *
 * Graph API endpoint notes:
 * - Versioned Graph API (`v27.0` default): `/v27.0/me`, `/v27.0/me/accounts`, `/v27.0/{id}`,
 *   `/v27.0/{ig_user_id}/media`, `/v27.0/{ig_user_id}/media_publish`, `/v27.0/{page_id}/photos`,
 *   `/v27.0/debug_token`, `/v27.0/oauth/access_token`.
 * - Unversioned per Meta specification: `https://graph.instagram.com/refresh_access_token`
 *   (`grant_type=ig_refresh_token`), which Meta only exposes unversioned for Instagram Login (`IG...`) tokens.
 *
 * Security notes:
 * - Never attaches HTTP logging interceptors or prints tokens to Logcat.
 * - Redacts tokens from any error messages returned to UI.
 * - Never embeds Meta App Secrets in client APK code.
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

  data class TokenValidationInfo(
    val isValid: Boolean,
    val expiresAtEpochMs: Long? = null,
    val neverExpires: Boolean = false,
    val tokenKind: String = "",
    val scopes: Set<String> = emptySet(),
    val errorCode: Int? = null,
    val errorSubcode: Int? = null,
    val errorMessage: String = "",
    val debugUnavailableRequiresAppToken: Boolean = false,
  )

  data class InstagramProfileInfo(
    val userId: String,
    val username: String,
    val accountType: String,
    val tokenValidation: TokenValidationInfo? = null,
  )

  data class FacebookPageInfo(
    val pageId: String,
    val name: String,
    val resolvedPageAccessToken: String? = null,
    val tokenValidation: TokenValidationInfo? = null,
  )

  data class InstagramValidationOutcome(
    val updatedSettings: InstagramSettings,
    val validation: TokenValidationInfo? = null,
    val refreshed: Boolean = false,
  )

  data class PublishedMediaOutcome(
    val mediaId: String,
    val updatedSettings: InstagramSettings,
  )

  data class FacebookPublishOutcome(
    val postId: String,
    val postUrl: String,
    val resolvedPageAccessToken: String? = null,
  )

  data class SocialPublishBundleOutcome(
    val cloudinaryUrl: String? = null,
    val uploadFailure: InstagramApiResult.Failure? = null,
    val instagramResult: InstagramApiResult<PublishedMediaOutcome>? = null,
    val facebookResult: InstagramApiResult<FacebookPublishOutcome>? = null,
  )

  /**
   * Validates a Facebook Login (`EAA...`) token or Page token against Meta's official
   * `GET https://graph.facebook.com/{version}/debug_token` endpoint.
   *
   * Note: `IG...` tokens are rejected by `graph.facebook.com` as `access_token` unless inspected
   * with a separate Facebook App Token (`inspectorToken`).
   */
  suspend fun debugToken(
    inputToken: String,
    inspectorAccessToken: String = inputToken,
    graphApiVersion: String = GRAPH_API_VERSION,
  ): InstagramApiResult<TokenValidationInfo> =
    withContext(Dispatchers.IO) {
      val cleanInput = sanitizeInstagramToken(inputToken)
      val cleanInspector = sanitizeInstagramToken(inspectorAccessToken).ifBlank { cleanInput }
      if (cleanInput.isEmpty() || cleanInspector.isEmpty()) {
        return@withContext InstagramApiResult.Failure(
          code = InstagramErrorCode.MISSING_INSTAGRAM_CONFIG,
          message = "Access token field is empty",
        )
      }
      if (classifyInstagramToken(cleanInput) == InstagramTokenType.APP_SECRET_OR_HEX_KEY) {
        return@withContext InstagramApiResult.Failure(
          code = InstagramErrorCode.INVALID_TOKEN,
          message = APP_SECRET_PASTED_MESSAGE,
        )
      }
      if (classifyInstagramToken(cleanInspector) == InstagramTokenType.INSTAGRAM_LOGIN) {
        return@withContext InstagramApiResult.Failure(
          code = InstagramErrorCode.API_ERROR,
          message =
            "Instagram Login (IG...) tokens cannot act as inspector for /debug_token; provide a Facebook App or User token.",
        )
      }

      debugTokenSync(
        cleanInput = cleanInput,
        cleanInspector = cleanInspector,
        cleanVersion = sanitizeGraphApiVersion(graphApiVersion),
      )
    }

  private fun debugTokenSync(
    cleanInput: String,
    cleanInspector: String,
    cleanVersion: String,
  ): InstagramApiResult<TokenValidationInfo> {
    val url =
      "${graphFacebookBaseUrl.trimEnd('/')}/$cleanVersion/debug_token".toHttpUrl().newBuilder()
        .addQueryParameter("input_token", cleanInput)
        .addQueryParameter("access_token", cleanInspector)
        .build()

    val req = Request.Builder().url(url).get().build()
    return when (
      val resp =
        executeJson(
          request = req,
          platform = ApiPlatform.FACEBOOK,
          sensitiveToken = cleanInput,
          returnExactError = true,
        )
    ) {
      is InstagramApiResult.Success -> {
        val data = resp.data.optJSONObject("data") ?: resp.data
        val errObj = data.optJSONObject("error")
        val hasValidFlag = data.has("is_valid")
        val isValid = (if (hasValidFlag) data.optBoolean("is_valid", false) else true) && errObj == null
        val expiresAtSec = if (data.has("expires_at")) data.optLong("expires_at", -1L) else -1L
        val neverExpires = isValid && expiresAtSec == 0L
        val expiresAtEpochMs = if (expiresAtSec > 0L) expiresAtSec * 1000L else null
        val tokenKind = data.optString("type", "").trim().uppercase()
        val scopesArr = data.optJSONArray("scopes")
        val scopes =
          buildSet {
            if (scopesArr != null) {
              for (i in 0 until scopesArr.length()) {
                val s = scopesArr.optString(i, "").trim().lowercase()
                if (s.isNotEmpty()) add(s)
              }
            }
          }
        val errCode = errObj?.optInt("code", -1)?.takeIf { it >= 0 }
        val errSubcode =
          errObj?.optInt("subcode", -1)?.takeIf { it >= 0 }
            ?: errObj?.optInt("error_subcode", -1)?.takeIf { it >= 0 }
        val errMsgRaw =
          errObj?.optString("message", "").orEmpty().ifBlank {
            if (!isValid) "Meta reported access token is invalid or expired" else ""
          }
        val errMsg = redactToken(errMsgRaw, cleanInput)

        InstagramApiResult.Success(
          TokenValidationInfo(
            isValid = isValid,
            expiresAtEpochMs = expiresAtEpochMs,
            neverExpires = neverExpires,
            tokenKind = tokenKind,
            scopes = scopes,
            errorCode = errCode,
            errorSubcode = errSubcode,
            errorMessage = errMsg,
          ),
        )
      }
      is InstagramApiResult.Failure -> {
        val msgLower = (resp.rawDetail ?: resp.message).lowercase()
        val requiresAppToken =
          resp.apiErrorCode == 100 &&
            (msgLower.contains("app access token") ||
              msgLower.contains("app_id") ||
              msgLower.contains("unsupported get request"))
        if (requiresAppToken) {
          InstagramApiResult.Success(
            TokenValidationInfo(
              isValid = true,
              expiresAtEpochMs = null,
              neverExpires = false,
              debugUnavailableRequiresAppToken = true,
            ),
          )
        } else {
          resp
        }
      }
    }
  }

  /**
   * Exchanges a short-lived Facebook Login (`EAA...`) user token for a long-lived user token via
   * `GET https://graph.facebook.com/{version}/oauth/access_token?grant_type=fb_exchange_token`.
   *
   * Security: Requires caller/backend to supply `appSecret` securely at runtime; never hardcode an
   * App Secret in client Android builds.
   */
  suspend fun exchangeFacebookShortLivedToken(
    shortLivedToken: String,
    appId: String,
    appSecret: String,
    graphApiVersion: String = GRAPH_API_VERSION,
  ): InstagramApiResult<Pair<String, Long>> =
    withContext(Dispatchers.IO) {
      val cleanTok = sanitizeInstagramToken(shortLivedToken)
      val cleanAppId = sanitizeCredentialField(appId)
      val cleanSecret = sanitizeCredentialField(appSecret)
      if (cleanTok.isEmpty()) {
        return@withContext InstagramApiResult.Failure(
          code = InstagramErrorCode.MISSING_INSTAGRAM_CONFIG,
          message = "Facebook access token is empty",
        )
      }
      if (cleanAppId.isEmpty() || cleanSecret.isEmpty()) {
        return@withContext InstagramApiResult.Failure(
          code = InstagramErrorCode.MISSING_INSTAGRAM_CONFIG,
          message = "Facebook token exchange requires a secure backend endpoint or App ID + App Secret.",
        )
      }
      val cleanVersion = sanitizeGraphApiVersion(graphApiVersion)
      val exchangeUrl =
        "${graphFacebookBaseUrl.trimEnd('/')}/$cleanVersion/oauth/access_token".toHttpUrl().newBuilder()
          .addQueryParameter("grant_type", "fb_exchange_token")
          .addQueryParameter("client_id", cleanAppId)
          .addQueryParameter("client_secret", cleanSecret)
          .addQueryParameter("fb_exchange_token", cleanTok)
          .build()

      when (
        val resp =
          executeJson(
            request = Request.Builder().url(exchangeUrl).get().build(),
            platform = ApiPlatform.FACEBOOK,
            sensitiveToken = cleanTok,
            returnExactError = true,
          )
      ) {
        is InstagramApiResult.Success -> {
          val longTok =
            sanitizeInstagramToken(resp.data.optString("access_token", "")).ifBlank { cleanTok }
          val expiresInSec = resp.data.optLong("expires_in", 0L)
          InstagramApiResult.Success(longTok to expiresInSec)
        }
        is InstagramApiResult.Failure -> resp
      }
    }

  /**
   * Delegates Facebook short-lived-to-long-lived token exchange to a secure HTTPS backend endpoint
   * (so `client_secret` stays server-side).
   */
  suspend fun exchangeFacebookTokenViaBackend(
    backendExchangeUrl: String,
    shortLivedToken: String,
    graphApiVersion: String = GRAPH_API_VERSION,
  ): InstagramApiResult<Pair<String, Long>> =
    withContext(Dispatchers.IO) {
      val cleanUrl = backendExchangeUrl.trim()
      val cleanTok = sanitizeInstagramToken(shortLivedToken)
      if (!cleanUrl.startsWith("https://", ignoreCase = true) && !cleanUrl.startsWith("http://", ignoreCase = true)) {
        return@withContext InstagramApiResult.Failure(
          code = InstagramErrorCode.MISSING_INSTAGRAM_CONFIG,
          message = "Valid backend exchange URL is required",
        )
      }
      if (cleanTok.isEmpty()) {
        return@withContext InstagramApiResult.Failure(
          code = InstagramErrorCode.MISSING_INSTAGRAM_CONFIG,
          message = "Access token field is empty",
        )
      }
      val payload =
        JSONObject().apply {
          put("token", cleanTok)
          put("grant_type", "fb_exchange_token")
          put("graph_api_version", sanitizeGraphApiVersion(graphApiVersion))
        }
      val body = payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
      val req = Request.Builder().url(cleanUrl).post(body).build()
      when (
        val resp =
          executeJson(
            request = req,
            platform = ApiPlatform.FACEBOOK,
            sensitiveToken = cleanTok,
            returnExactError = true,
          )
      ) {
        is InstagramApiResult.Success -> {
          val exchanged =
            sanitizeInstagramToken(resp.data.optString("access_token", "")).ifBlank { cleanTok }
          val expiresInSec = resp.data.optLong("expires_in", 0L)
          InstagramApiResult.Success(exchanged to expiresInSec)
        }
        is InstagramApiResult.Failure -> resp
      }
    }

  /**
   * Test Instagram connection:
   * - For `IG...` (Instagram Login) tokens:
   *   `GET https://graph.instagram.com/{version}/me?fields=user_id,username&access_token=<token>`
   * - For `EAA...` (Facebook Login / Graph API Explorer) tokens:
   *   First validates via `GET https://graph.facebook.com/{version}/debug_token`, then queries
   *   `GET https://graph.facebook.com/{version}/{ig_user_id}` (or `/me/accounts?fields=instagram_business_account{id,username}`).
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
    val validation =
      when (val dbg = debugTokenSync(cleanInput = token, cleanInspector = token, cleanVersion = version)) {
        is InstagramApiResult.Success -> {
          val info = dbg.data
          if (!info.isValid) {
            return mapInvalidTokenValidationToFailure(
              info = info,
              platform = ApiPlatform.INSTAGRAM,
            )
          }
          if (info.expiresAtEpochMs != null && info.expiresAtEpochMs > 0L && clockMs() >= info.expiresAtEpochMs) {
            return InstagramApiResult.Failure(
              code = InstagramErrorCode.TOKEN_EXPIRED,
              message = TOKEN_EXPIRED_USER_MESSAGE,
              apiErrorCode = 190,
              apiErrorSubcode = 463,
              expiresAtEpochMs = info.expiresAtEpochMs,
              tokenKind = info.tokenKind,
              rawDetail = "debug_token | expires_at=${info.expiresAtEpochMs / 1000L}",
            )
          }
          info
        }
        is InstagramApiResult.Failure -> return dbg
      }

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
          InstagramApiResult.Success(
            InstagramProfileInfo(
              userId = uid,
              username = uname,
              accountType = acctType,
              tokenValidation = validation,
            ),
          )
        }
        is InstagramApiResult.Failure -> resp.copy(expiresAtEpochMs = validation.expiresAtEpochMs, tokenKind = validation.tokenKind)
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
                  tokenValidation = validation,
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
      is InstagramApiResult.Failure -> resp.copy(expiresAtEpochMs = validation.expiresAtEpochMs, tokenKind = validation.tokenKind)
    }
  }

  /**
   * Test Facebook Page connection:
   * 1. Validates token via `GET https://graph.facebook.com/{version}/debug_token` (v27.0 default).
   * 2. Verifies required Page permissions (`pages_show_list`, `pages_read_engagement`, `pages_manage_posts`).
   * 3. If token is a `USER` token, resolves the Page Access Token via `/{version}/me/accounts`.
   * 4. Verifies Page access via `GET https://graph.facebook.com/{version}/<PAGE_ID>?fields=id,name`.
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
      val tokenType = classifyInstagramToken(cleanToken)
      if (tokenType == InstagramTokenType.APP_SECRET_OR_HEX_KEY) {
        return@withContext InstagramApiResult.Failure(
          code = InstagramErrorCode.INVALID_TOKEN,
          message = APP_SECRET_PASTED_MESSAGE,
        )
      }
      if (tokenType == InstagramTokenType.INSTAGRAM_LOGIN) {
        return@withContext InstagramApiResult.Failure(
          code = InstagramErrorCode.INVALID_TOKEN,
          message = "Instagram Login (IG...) tokens cannot publish to a Facebook Page. Use a Facebook Login / Page Access Token (EAA...).",
        )
      }

      val cleanVersion = sanitizeGraphApiVersion(graphApiVersion)
      val validation =
        when (val dbg = debugTokenSync(cleanInput = cleanToken, cleanInspector = cleanToken, cleanVersion = cleanVersion)) {
          is InstagramApiResult.Success -> {
            val info = dbg.data
            if (!info.isValid) {
              return@withContext mapInvalidTokenValidationToFailure(
                info = info,
                platform = ApiPlatform.FACEBOOK,
              )
            }
            if (info.expiresAtEpochMs != null && info.expiresAtEpochMs > 0L && clockMs() >= info.expiresAtEpochMs) {
              return@withContext InstagramApiResult.Failure(
                code = InstagramErrorCode.TOKEN_EXPIRED,
                message = FACEBOOK_TOKEN_EXPIRED_USER_MESSAGE,
                apiErrorCode = 190,
                apiErrorSubcode = 463,
                expiresAtEpochMs = info.expiresAtEpochMs,
                tokenKind = info.tokenKind,
                rawDetail = "debug_token | expires_at=${info.expiresAtEpochMs / 1000L}",
              )
            }
            checkFacebookRequiredScopes(info)?.let { missingPermErr ->
              return@withContext missingPermErr
            }
            info
          }
          is InstagramApiResult.Failure -> return@withContext dbg
        }

      var effectiveToken = cleanToken
      var resolvedPageToken: String? = null
      var resolvedPageNameFromAccounts: String? = null

      if (validation.tokenKind == "USER") {
        when (val pageExchange = resolvePageTokenFromAccounts(cleanPageId, cleanToken, cleanVersion)) {
          is InstagramApiResult.Success -> {
            val (exchangedTok, acctPageName) = pageExchange.data
            if (!exchangedTok.isNullOrBlank()) {
              effectiveToken = exchangedTok
              resolvedPageToken = exchangedTok
            }
            resolvedPageNameFromAccounts = acctPageName
          }
          is InstagramApiResult.Failure -> return@withContext pageExchange
        }
      }

      val url =
        "${graphFacebookBaseUrl.trimEnd('/')}/$cleanVersion/$cleanPageId".toHttpUrl().newBuilder()
          .addQueryParameter("fields", "id,name")
          .addQueryParameter("access_token", effectiveToken)
          .build()

      val req = Request.Builder().url(url).get().build()
      when (
        val resp =
          executeJson(
            request = req,
            platform = ApiPlatform.FACEBOOK,
            sensitiveToken = effectiveToken,
            returnExactError = false,
          )
      ) {
        is InstagramApiResult.Success -> {
          val resolvedId = sanitizeCredentialField(resp.data.optString("id", "").ifBlank { cleanPageId })
          val pageName =
            resp.data.optString("name", "").trim()
              .ifBlank { resolvedPageNameFromAccounts.orEmpty() }
              .ifBlank { resolvedId }
          InstagramApiResult.Success(
            FacebookPageInfo(
              pageId = resolvedId,
              name = pageName,
              resolvedPageAccessToken = resolvedPageToken,
              tokenValidation = validation,
            ),
          )
        }
        is InstagramApiResult.Failure -> resp
      }
    }

  private fun checkFacebookRequiredScopes(info: TokenValidationInfo): InstagramApiResult.Failure? {
    if (info.scopes.isEmpty()) return null
    val required =
      if (info.tokenKind == "USER") {
        listOf("pages_show_list", "pages_read_engagement", "pages_manage_posts")
      } else {
        listOf("pages_read_engagement", "pages_manage_posts")
      }
    val missing = required.filter { it !in info.scopes }
    if (missing.isEmpty()) return null
    return InstagramApiResult.Failure(
      code = InstagramErrorCode.MISSING_PERMISSIONS,
      message = "Missing Facebook Page permission(s): ${missing.joinToString(", ")}",
      apiErrorCode = 200,
      expiresAtEpochMs = info.expiresAtEpochMs,
      tokenKind = info.tokenKind,
      rawDetail = "debug_token | type=${info.tokenKind.ifBlank { "UNKNOWN" }} | granted=${info.scopes.joinToString(",")}",
    )
  }

  private fun resolvePageTokenFromAccounts(
    pageId: String,
    userToken: String,
    version: String,
  ): InstagramApiResult<Pair<String?, String?>> {
    val accountsUrl =
      "${graphFacebookBaseUrl.trimEnd('/')}/$version/me/accounts".toHttpUrl().newBuilder()
        .addQueryParameter("fields", "id,name,access_token,tasks")
        .addQueryParameter("access_token", userToken)
        .build()
    val req = Request.Builder().url(accountsUrl).get().build()
    return when (
      val resp =
        executeJson(
          request = req,
          platform = ApiPlatform.FACEBOOK,
          sensitiveToken = userToken,
          returnExactError = false,
        )
    ) {
      is InstagramApiResult.Success -> {
        val dataArr = resp.data.optJSONArray("data")
        if (dataArr != null) {
          for (i in 0 until dataArr.length()) {
            val pageObj = dataArr.optJSONObject(i) ?: continue
            val pid = sanitizeCredentialField(pageObj.optString("id", ""))
            if (pid == pageId) {
              val tasksArr = pageObj.optJSONArray("tasks")
              if (tasksArr != null && tasksArr.length() > 0) {
                val tasks = buildSet {
                  for (t in 0 until tasksArr.length()) {
                    add(tasksArr.optString(t, "").trim().uppercase())
                  }
                }
                if ("CREATE_CONTENT" !in tasks && "MANAGE" !in tasks && "MODERATE" !in tasks) {
                  return InstagramApiResult.Failure(
                    code = InstagramErrorCode.MISSING_PERMISSIONS,
                    message = "Missing Facebook Page permission: CREATE_CONTENT / pages_manage_posts on Page $pageId",
                    apiErrorCode = 200,
                    rawDetail = "me/accounts | page=$pageId | tasks=${tasks.joinToString(",")}",
                  )
                }
              }
              val pageTok = sanitizeInstagramToken(pageObj.optString("access_token", ""))
              val pageName = pageObj.optString("name", "").trim().ifBlank { null }
              return InstagramApiResult.Success(pageTok.ifBlank { null } to pageName)
            }
          }
        }
        InstagramApiResult.Failure(
          code = InstagramErrorCode.MISSING_PERMISSIONS,
          message = "Facebook Page $pageId was not returned by /me/accounts. Grant pages_show_list and select this Page.",
          apiErrorCode = 200,
          rawDetail = "me/accounts | page=$pageId not found in accessible Pages",
        )
      }
      is InstagramApiResult.Failure -> resp
    }
  }

  private fun mapInvalidTokenValidationToFailure(
    info: TokenValidationInfo,
    platform: ApiPlatform,
  ): InstagramApiResult.Failure {
    val errCode = info.errorCode ?: 190
    val subcode = info.errorSubcode
    val msgLower = info.errorMessage.lowercase()
    val isMalformed =
      errCode == 190 &&
        subcode != 463 &&
        subcode != 467 &&
        !msgLower.contains("expired") &&
        (msgLower.contains("cannot parse") ||
          msgLower.contains("malformed") ||
          msgLower.contains("token is invalid"))
    val mapped = if (isMalformed) InstagramErrorCode.INVALID_TOKEN else InstagramErrorCode.TOKEN_EXPIRED
    val message =
      when {
        mapped == InstagramErrorCode.INVALID_TOKEN -> INVALID_TOKEN_USER_MESSAGE
        platform == ApiPlatform.FACEBOOK -> FACEBOOK_TOKEN_EXPIRED_USER_MESSAGE
        else -> TOKEN_EXPIRED_USER_MESSAGE
      }
    val subPart = subcode?.let { " | subcode=$it" }.orEmpty()
    val detail = "debug_token | is_valid=false | code=$errCode$subPart | ${info.errorMessage}".trim()
    return InstagramApiResult.Failure(
      code = mapped,
      message = message,
      httpStatus = 200,
      apiErrorCode = errCode,
      apiErrorSubcode = subcode,
      rawDetail = detail,
      expiresAtEpochMs = info.expiresAtEpochMs,
      tokenKind = info.tokenKind,
    )
  }

  /**
   * Pre-publish live token validation & preparation for Instagram (independent of Facebook).
   * - For `IG...`: validates live on `graph.instagram.com/{version}/me` and refreshes via
   *   `refresh_access_token?grant_type=ig_refresh_token` ONLY if eligible (`>24h` old, `<60d`).
   * - For `EAA...`: validates via `graph.facebook.com/{version}/debug_token` and NEVER calls
   *   `ig_refresh_token`.
   */
  suspend fun validateAndPrepareInstagramToken(
    settings: InstagramSettings,
  ): InstagramApiResult<InstagramValidationOutcome> =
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
      val cleanVersion = sanitizeGraphApiVersion(settings.graphApiVersion)

      if (tokenType == InstagramTokenType.FACEBOOK_LOGIN) {
        return@withContext when (
          val dbg = debugTokenSync(cleanInput = cleanToken, cleanInspector = cleanToken, cleanVersion = cleanVersion)
        ) {
          is InstagramApiResult.Success -> {
            val info = dbg.data
            if (!info.isValid) {
              return@withContext mapInvalidTokenValidationToFailure(info, ApiPlatform.INSTAGRAM)
            }
            if (info.expiresAtEpochMs != null && info.expiresAtEpochMs > 0L && now >= info.expiresAtEpochMs) {
              return@withContext InstagramApiResult.Failure(
                code = InstagramErrorCode.TOKEN_EXPIRED,
                message = TOKEN_EXPIRED_USER_MESSAGE,
                apiErrorCode = 190,
                apiErrorSubcode = 463,
                expiresAtEpochMs = info.expiresAtEpochMs,
                tokenKind = info.tokenKind,
              )
            }
            val updated =
              settings.copy(
                tokenExpiresAtEpochMs = info.expiresAtEpochMs ?: if (info.neverExpires) 0L else settings.tokenExpiresAtEpochMs,
                tokenExpiryVerifiedByMeta = if (info.debugUnavailableRequiresAppToken) settings.tokenExpiryVerifiedByMeta else true,
                tokenNeverExpires = info.neverExpires,
                tokenInvalidOrExpired = false,
                verifiedTokenKind = info.tokenKind.ifBlank { settings.verifiedTokenKind },
                lastTokenValidationEpochMs = now,
                lastTokenErrorMessage = "",
              )
            InstagramApiResult.Success(InstagramValidationOutcome(updatedSettings = updated, validation = info))
          }
          is InstagramApiResult.Failure -> dbg
        }
      }

      // Instagram Login (`IG...`) or other non-FB token: never call graph.facebook.com/debug_token with IG...
      if (settings.isExpired(now)) {
        return@withContext InstagramApiResult.Failure(
          code = InstagramErrorCode.TOKEN_EXPIRED,
          message = TOKEN_EXPIRED_USER_MESSAGE,
          expiresAtEpochMs = settings.effectiveExpiresAtEpochMs.takeIf { it > 0L },
          tokenKind = "INSTAGRAM_LOGIN",
        )
      }

      if (settings.shouldRefreshToken(now)) {
        when (val refreshRes = executeInstagramTokenRefresh(cleanToken)) {
          is InstagramApiResult.Success -> {
            val (refreshedToken, expiresInSec) = refreshRes.data
            val refreshedAt = clockMs()
            val expMs = refreshedAt + expiresInSec * 1000L
            val updated =
              settings.copy(
                instagramAccessToken = refreshedToken,
                tokenAddedAtEpochMs = refreshedAt,
                tokenExpiresAtEpochMs = expMs,
                tokenExpiryVerifiedByMeta = true,
                tokenNeverExpires = false,
                tokenInvalidOrExpired = false,
                verifiedTokenKind = "INSTAGRAM_LOGIN",
                lastTokenValidationEpochMs = refreshedAt,
                lastTokenErrorMessage = "",
              )
            return@withContext InstagramApiResult.Success(
              InstagramValidationOutcome(
                updatedSettings = updated,
                validation =
                  TokenValidationInfo(
                    isValid = true,
                    expiresAtEpochMs = expMs,
                    neverExpires = false,
                    tokenKind = "INSTAGRAM_LOGIN",
                  ),
                refreshed = true,
              ),
            )
          }
          is InstagramApiResult.Failure -> {
            if (refreshRes.code == InstagramErrorCode.TOKEN_EXPIRED ||
              refreshRes.code == InstagramErrorCode.INVALID_TOKEN
            ) {
              return@withContext refreshRes.copy(tokenKind = "INSTAGRAM_LOGIN")
            }
          }
        }
      }

      // Live check on graph.instagram.com/{version}/me before any image upload
      val meUrl =
        "${graphInstagramBaseUrl.trimEnd('/')}/$cleanVersion/me".toHttpUrl().newBuilder()
          .addQueryParameter("fields", "user_id,username")
          .addQueryParameter("access_token", cleanToken)
          .build()
      when (
        val meResp =
          executeJson(
            request = Request.Builder().url(meUrl).get().build(),
            platform = ApiPlatform.INSTAGRAM,
            sensitiveToken = cleanToken,
          )
      ) {
        is InstagramApiResult.Success -> {
          val resolvedUid =
            sanitizeCredentialField(meResp.data.optString("user_id", "").ifBlank { meResp.data.optString("id", "") })
          val uname = meResp.data.optString("username", "").trim()
          val acctType = meResp.data.optString("account_type", "").trim()
          val updated =
            settings.copy(
              instagramUserId = settings.instagramUserId.ifBlank { resolvedUid },
              verifiedUsername = uname.ifBlank { settings.verifiedUsername },
              verifiedAccountType = acctType.ifBlank { settings.verifiedAccountType },
              tokenInvalidOrExpired = false,
              verifiedTokenKind = "INSTAGRAM_LOGIN",
              lastTokenValidationEpochMs = now,
              lastTokenErrorMessage = "",
            )
          InstagramApiResult.Success(
            InstagramValidationOutcome(
              updatedSettings = updated,
              validation =
                TokenValidationInfo(
                  isValid = true,
                  expiresAtEpochMs = settings.effectiveExpiresAtEpochMs.takeIf { it > 0L },
                  neverExpires = settings.tokenNeverExpires,
                  tokenKind = "INSTAGRAM_LOGIN",
                ),
            ),
          )
        }
        is InstagramApiResult.Failure -> meResp.copy(tokenKind = "INSTAGRAM_LOGIN")
      }
    }

  /**
   * Validates Facebook Page token before publishing (independent of Instagram):
   * - Calls `debug_token` on `graph.facebook.com/{version}/debug_token`.
   * - Checks required permissions (`pages_manage_posts`, `pages_read_engagement`, `pages_show_list`).
   * - Resolves User token -> Page token via `/{version}/me/accounts` when `type == USER`.
   */
  suspend fun validateFacebookTokenBeforePublish(
    settings: InstagramSettings,
  ): InstagramApiResult<FacebookPageInfo> =
    withContext(Dispatchers.IO) {
      val cleanPageId = sanitizeCredentialField(settings.facebookPageId)
      val cleanToken = sanitizeInstagramToken(settings.facebookPageAccessToken)
      if (cleanPageId.isEmpty() || cleanToken.isEmpty()) {
        return@withContext InstagramApiResult.Failure(
          code = InstagramErrorCode.MISSING_INSTAGRAM_CONFIG,
          message = "Enter Facebook Page ID and Page Access Token in Options",
        )
      }
      val tokenType = classifyInstagramToken(cleanToken)
      if (tokenType == InstagramTokenType.APP_SECRET_OR_HEX_KEY) {
        return@withContext InstagramApiResult.Failure(
          code = InstagramErrorCode.INVALID_TOKEN,
          message = APP_SECRET_PASTED_MESSAGE,
        )
      }
      if (tokenType == InstagramTokenType.INSTAGRAM_LOGIN) {
        return@withContext InstagramApiResult.Failure(
          code = InstagramErrorCode.INVALID_TOKEN,
          message = "Instagram Login (IG...) tokens cannot publish to a Facebook Page.",
        )
      }

      val cleanVersion = sanitizeGraphApiVersion(settings.graphApiVersion)
      val validation =
        when (val dbg = debugTokenSync(cleanInput = cleanToken, cleanInspector = cleanToken, cleanVersion = cleanVersion)) {
          is InstagramApiResult.Success -> {
            val info = dbg.data
            if (!info.isValid) {
              return@withContext mapInvalidTokenValidationToFailure(info, ApiPlatform.FACEBOOK)
            }
            if (info.expiresAtEpochMs != null && info.expiresAtEpochMs > 0L && clockMs() >= info.expiresAtEpochMs) {
              return@withContext InstagramApiResult.Failure(
                code = InstagramErrorCode.TOKEN_EXPIRED,
                message = FACEBOOK_TOKEN_EXPIRED_USER_MESSAGE,
                apiErrorCode = 190,
                apiErrorSubcode = 463,
                expiresAtEpochMs = info.expiresAtEpochMs,
                tokenKind = info.tokenKind,
              )
            }
            checkFacebookRequiredScopes(info)?.let { return@withContext it }
            info
          }
          is InstagramApiResult.Failure -> return@withContext dbg
        }

      var resolvedPageToken: String? = null
      var resolvedPageName = settings.verifiedFacebookPageName.ifBlank { cleanPageId }
      if (validation.tokenKind == "USER") {
        when (val pageExchange = resolvePageTokenFromAccounts(cleanPageId, cleanToken, cleanVersion)) {
          is InstagramApiResult.Success -> {
            val (exchangedTok, acctPageName) = pageExchange.data
            if (!exchangedTok.isNullOrBlank()) resolvedPageToken = exchangedTok
            if (!acctPageName.isNullOrBlank()) resolvedPageName = acctPageName
          }
          is InstagramApiResult.Failure -> return@withContext pageExchange
        }
      }

      InstagramApiResult.Success(
        FacebookPageInfo(
          pageId = cleanPageId,
          name = resolvedPageName,
          resolvedPageAccessToken = resolvedPageToken,
          tokenValidation = validation,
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
   * Never calls `ig_refresh_token` on Facebook Login (`EAA...`) tokens.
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
        // EAA... tokens use graph.facebook.com and NEVER support ig_refresh_token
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
              tokenExpiryVerifiedByMeta = true,
              tokenNeverExpires = false,
              tokenInvalidOrExpired = false,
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
   * Explicitly refreshes a long-lived `IG...` token on user request via
   * `GET https://graph.instagram.com/refresh_access_token?grant_type=ig_refresh_token`.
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
              "Facebook Login (EAA...) tokens cannot use Instagram's ig_refresh_token endpoint. Use Test Instagram to check Meta debug_token status, or exchange via backend / Reconnect.",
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
              tokenExpiryVerifiedByMeta = true,
              tokenNeverExpires = false,
              tokenInvalidOrExpired = false,
              verifiedTokenKind = "INSTAGRAM_LOGIN",
              lastTokenValidationEpochMs = refreshedAt,
              lastTokenErrorMessage = "",
            ),
          )
        }
        is InstagramApiResult.Failure -> resp
      }
    }

  private fun executeInstagramTokenRefresh(cleanToken: String): InstagramApiResult<Pair<String, Long>> {
    // Note: Meta exposes `/refresh_access_token` only at root of graph.instagram.com (unversioned).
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

      // Auto-heal blank User ID before publishing via /{version}/me (IG...) or /{version}/me/accounts (EAA...)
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
          val validation = meRes.data.tokenValidation
          active =
            active.copy(
              instagramUserId = resolvedId,
              verifiedUsername = meRes.data.username.ifBlank { active.verifiedUsername },
              verifiedAccountType = meRes.data.accountType.ifBlank { active.verifiedAccountType },
              tokenExpiresAtEpochMs = validation?.expiresAtEpochMs ?: active.tokenExpiresAtEpochMs,
              tokenNeverExpires = validation?.neverExpires ?: active.tokenNeverExpires,
              tokenExpiryVerifiedByMeta =
                if (validation != null && !validation.debugUnavailableRequiresAppToken) true else active.tokenExpiryVerifiedByMeta,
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
   * `POST https://graph.facebook.com/{version}/<PAGE_ID>/photos` (defaults to `v27.0`).
   * If a direct post fails with #200 (missing permission) because a User Token was provided,
   * automatically attempts `/me/accounts` User->Page token resolution before failing.
   */
  suspend fun publishPhotoToFacebookPageWithUrl(
    pageId: String,
    pageAccessToken: String,
    imageUrl: String,
    caption: String,
    graphApiVersion: String = GRAPH_API_VERSION,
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
      if (classifyInstagramToken(cleanToken) == InstagramTokenType.INSTAGRAM_LOGIN) {
        return@withContext InstagramApiResult.Failure(
          code = InstagramErrorCode.INVALID_TOKEN,
          message = "Instagram Login (IG...) tokens cannot publish to a Facebook Page.",
        )
      }
      if (!imageUrl.startsWith("https://", ignoreCase = true)) {
        return@withContext InstagramApiResult.Failure(
          code = InstagramErrorCode.IMAGE_URL_UNREACHABLE,
          message = "Valid HTTPS image URL required for Facebook Page publish",
        )
      }

      val cleanVersion = sanitizeGraphApiVersion(graphApiVersion)
      val primaryResp =
        executeFacebookPhotoPost(
          cleanPageId = cleanPageId,
          token = cleanToken,
          imageUrl = imageUrl,
          caption = caption,
          cleanVersion = cleanVersion,
        )
      if (primaryResp is InstagramApiResult.Failure &&
        primaryResp.code == InstagramErrorCode.MISSING_PERMISSIONS
      ) {
        val acctExchange = resolvePageTokenFromAccounts(cleanPageId, cleanToken, cleanVersion)
        if (acctExchange is InstagramApiResult.Success) {
          val resolvedTok = acctExchange.data.first
          if (!resolvedTok.isNullOrBlank() && resolvedTok != cleanToken) {
            return@withContext when (
              val retryResp =
                executeFacebookPhotoPost(
                  cleanPageId = cleanPageId,
                  token = resolvedTok,
                  imageUrl = imageUrl,
                  caption = caption,
                  cleanVersion = cleanVersion,
                )
            ) {
              is InstagramApiResult.Success ->
                InstagramApiResult.Success(retryResp.data.copy(resolvedPageAccessToken = resolvedTok))
              is InstagramApiResult.Failure -> retryResp
            }
          }
        }
      }
      primaryResp
    }

  private fun executeFacebookPhotoPost(
    cleanPageId: String,
    token: String,
    imageUrl: String,
    caption: String,
    cleanVersion: String,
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

    val endpoint = "${graphFacebookBaseUrl.trimEnd('/')}/$cleanVersion/$cleanPageId/photos"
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
              "Missing Facebook Page permission (code ${apiCode ?: response.code}): grant pages_show_list, pages_read_engagement & pages_manage_posts ($apiMsg)"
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
          apiErrorSubcode = apiSubcode,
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
    out = out.replace(Regex("input_token=[^&\\s]+"), "input_token=[REDACTED]")
    out = out.replace(Regex("client_secret=[^&\\s]+"), "client_secret=[REDACTED]")
    out = out.replace(Regex("fb_exchange_token=[^&\\s]+"), "fb_exchange_token=[REDACTED]")
    val tok = sensitiveToken?.trim().orEmpty()
    if (tok.isNotEmpty()) {
      out = out.replace(tok, "[REDACTED]")
    }
    return out
  }

  companion object {
    const val GRAPH_API_VERSION = InstagramSettings.DEFAULT_GRAPH_API_VERSION
    const val TOKEN_EXPIRED_USER_MESSAGE =
      "Session expired or revoked (OAuth 190): reconnect your Meta account"
    const val INVALID_TOKEN_USER_MESSAGE =
      "Invalid or malformed OAuth token (code 190) — Meta could not parse it. Paste a full IG... (Instagram Login) or EAA... (Facebook Login) User Access Token, not an App Secret."
    const val APP_SECRET_PASTED_MESSAGE =
      "This 32-char hex string looks like an App Secret, not an OAuth Access Token. Generate a User Access Token (starts with IG... or EAA...) in the Meta Developer Dashboard."
    const val FACEBOOK_TOKEN_EXPIRED_USER_MESSAGE =
      "Facebook Page session expired or revoked (OAuth 190): reconnect your Page token"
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
