package com.example.instagram

import com.example.data.InstagramShareTarget

data class InstagramSettings(
  val instagramUserId: String = "",
  val instagramAccessToken: String = "",
  val cloudinaryCloudName: String = "",
  val cloudinaryUploadPreset: String = "",
  val defaultCaption: String = "",
  val tokenAddedAtEpochMs: Long = 0L,
  val tokenExpiresAtEpochMs: Long = 0L,
  val verifiedUsername: String = "",
  val verifiedAccountType: String = "",
  val facebookPageId: String = "",
  val facebookPageAccessToken: String = "",
  val verifiedFacebookPageName: String = "",
  val graphApiVersion: String = DEFAULT_GRAPH_API_VERSION,
  val tokenExpiryVerifiedByMeta: Boolean = false,
  val tokenNeverExpires: Boolean = false,
  val tokenInvalidOrExpired: Boolean = false,
  val verifiedTokenKind: String = "",
  val lastTokenValidationEpochMs: Long = 0L,
  val lastTokenErrorMessage: String = "",
  val facebookTokenAddedAtEpochMs: Long = 0L,
  val facebookTokenExpiresAtEpochMs: Long = 0L,
  val facebookTokenExpiryVerifiedByMeta: Boolean = false,
  val facebookTokenNeverExpires: Boolean = false,
  val facebookTokenInvalidOrExpired: Boolean = false,
  val verifiedFacebookTokenKind: String = "",
  val lastFacebookValidationEpochMs: Long = 0L,
  val lastFacebookTokenErrorMessage: String = "",
) {
  val hasInstagramCredentials: Boolean
    get() = instagramAccessToken.isNotBlank()

  val hasCloudinaryCredentials: Boolean
    get() = cloudinaryCloudName.isNotBlank() && cloudinaryUploadPreset.isNotBlank()

  val hasFacebookCredentials: Boolean
    get() = facebookPageId.isNotBlank() && facebookPageAccessToken.isNotBlank()

  val isInstagramConfigured: Boolean
    get() = hasInstagramCredentials && hasCloudinaryCredentials

  val isFacebookConfigured: Boolean
    get() = hasFacebookCredentials && hasCloudinaryCredentials

  val isConfigured: Boolean
    get() = isInstagramConfigured

  val tokenType: InstagramTokenType
    get() = classifyInstagramToken(instagramAccessToken)

  val facebookTokenType: InstagramTokenType
    get() = classifyInstagramToken(facebookPageAccessToken)

  /**
   * Returns only the expiration timestamp actually reported by Meta (never an estimated +60 day date).
   */
  val effectiveExpiresAtEpochMs: Long
    get() =
      when {
        instagramAccessToken.isBlank() -> 0L
        tokenNeverExpires -> 0L
        tokenExpiresAtEpochMs > 0L -> tokenExpiresAtEpochMs
        else -> 0L
      }

  val effectiveFacebookExpiresAtEpochMs: Long
    get() =
      when {
        facebookPageAccessToken.isBlank() -> 0L
        facebookTokenNeverExpires -> 0L
        facebookTokenExpiresAtEpochMs > 0L -> facebookTokenExpiresAtEpochMs
        else -> 0L
      }

  fun isExpired(nowEpochMs: Long = System.currentTimeMillis()): Boolean {
    if (instagramAccessToken.isBlank()) return true
    if (tokenInvalidOrExpired) return true
    if (tokenNeverExpires) return false
    val exp = effectiveExpiresAtEpochMs
    return exp > 0L && nowEpochMs >= exp
  }

  fun isFacebookExpired(nowEpochMs: Long = System.currentTimeMillis()): Boolean {
    if (facebookPageAccessToken.isBlank()) return true
    if (facebookTokenInvalidOrExpired) return true
    if (facebookTokenNeverExpires) return false
    val exp = effectiveFacebookExpiresAtEpochMs
    return exp > 0L && nowEpochMs >= exp
  }

  fun daysRemaining(nowEpochMs: Long = System.currentTimeMillis()): Int {
    val exp = effectiveExpiresAtEpochMs
    if (exp <= 0L || nowEpochMs >= exp) return 0
    return ((exp - nowEpochMs) / ONE_DAY_MS).toInt()
  }

  fun facebookDaysRemaining(nowEpochMs: Long = System.currentTimeMillis()): Int {
    val exp = effectiveFacebookExpiresAtEpochMs
    if (exp <= 0L || nowEpochMs >= exp) return 0
    return ((exp - nowEpochMs) / ONE_DAY_MS).toInt()
  }

  fun isExpiringSoon(nowEpochMs: Long = System.currentTimeMillis()): Boolean {
    val exp = effectiveExpiresAtEpochMs
    if (exp <= 0L || isExpired(nowEpochMs)) return false
    return (exp - nowEpochMs) < SEVEN_DAYS_MS
  }

  fun isFacebookExpiringSoon(nowEpochMs: Long = System.currentTimeMillis()): Boolean {
    val exp = effectiveFacebookExpiresAtEpochMs
    if (exp <= 0L || isFacebookExpired(nowEpochMs)) return false
    return (exp - nowEpochMs) < SEVEN_DAYS_MS
  }

  /**
   * Genuine auto-refresh via `ig_refresh_token` is supported ONLY for Instagram Login (`IG...`)
   * tokens (not Facebook Login `EAA...` tokens and not 32-char App Secrets).
   */
  fun shouldRefreshToken(nowEpochMs: Long = System.currentTimeMillis()): Boolean {
    if (instagramAccessToken.isBlank() || tokenAddedAtEpochMs <= 0L) return false
    if (tokenType == InstagramTokenType.APP_SECRET_OR_HEX_KEY) return false
    if (tokenType == InstagramTokenType.FACEBOOK_LOGIN) return false
    if (tokenNeverExpires || isExpired(nowEpochMs)) return false
    val ageMs = nowEpochMs - tokenAddedAtEpochMs
    return ageMs > ONE_DAY_MS && ageMs < SIXTY_DAYS_MS
  }

  companion object {
    const val ONE_DAY_MS: Long = 24L * 60L * 60L * 1000L
    const val SEVEN_DAYS_MS: Long = 7L * ONE_DAY_MS
    const val SIXTY_DAYS_MS: Long = 60L * ONE_DAY_MS
    const val DEFAULT_GRAPH_API_VERSION = "v27.0"
    val SUPPORTED_GRAPH_API_VERSIONS = listOf("v27.0", "v26.0", "v25.0", "v22.0", "v21.0")
  }
}

enum class InstagramTokenType {
  EMPTY,
  APP_SECRET_OR_HEX_KEY,
  INSTAGRAM_LOGIN,
  FACEBOOK_LOGIN,
  UNKNOWN_TOO_SHORT,
  UNKNOWN_FORMAT,
}

private val HEX_32_REGEX = Regex("^[0-9a-fA-F]{32}$")
private val GRAPH_VERSION_REGEX = Regex("^v?(\\d+\\.\\d+)$", RegexOption.IGNORE_CASE)

fun sanitizeCredentialField(raw: String): String =
  raw.replace(Regex("[\\s\\u00A0\\r\\n]+"), "")

fun sanitizeInstagramToken(raw: String): String {
  var cleaned = raw.trim()
  if (cleaned.startsWith("Bearer ", ignoreCase = true)) {
    cleaned = cleaned.substring(7).trim()
  }
  cleaned = cleaned.trim('"', '\'', '`')
  return sanitizeCredentialField(cleaned).trim('"', '\'', '`')
}

fun sanitizeGraphApiVersion(raw: String): String {
  val trimmed = sanitizeCredentialField(raw)
  val match = GRAPH_VERSION_REGEX.matchEntire(trimmed)
  return if (match != null) "v${match.groupValues[1]}" else InstagramSettings.DEFAULT_GRAPH_API_VERSION
}

fun classifyInstagramToken(raw: String): InstagramTokenType {
  val token = sanitizeInstagramToken(raw)
  return when {
    token.isEmpty() -> InstagramTokenType.EMPTY
    HEX_32_REGEX.matches(token) -> InstagramTokenType.APP_SECRET_OR_HEX_KEY
    token.startsWith("IG", ignoreCase = true) -> InstagramTokenType.INSTAGRAM_LOGIN
    token.startsWith("EAA", ignoreCase = true) -> InstagramTokenType.FACEBOOK_LOGIN
    token.length < 40 -> InstagramTokenType.UNKNOWN_TOO_SHORT
    else -> InstagramTokenType.UNKNOWN_FORMAT
  }
}

sealed interface InstagramConnectionTestResult {
  data object Idle : InstagramConnectionTestResult

  data object Testing : InstagramConnectionTestResult

  data class Success(val message: String) : InstagramConnectionTestResult

  data class Failure(
    val message: String,
    val rawDetail: String? = null,
    val authExpired: Boolean = false,
  ) : InstagramConnectionTestResult
}

sealed interface InstagramPublishState {
  data object Idle : InstagramPublishState

  data class Publishing(val stepLabel: String) : InstagramPublishState

  data class Published(
    val mediaId: String,
    val target: InstagramShareTarget,
    val username: String,
    val publishedAtEpochMs: Long = System.currentTimeMillis(),
  ) : InstagramPublishState

  data class Failed(
    val message: String,
    val rawDetail: String? = null,
    val authExpired: Boolean = false,
    val missingConfig: Boolean = false,
  ) : InstagramPublishState
}

sealed interface FacebookPublishState {
  data object Idle : FacebookPublishState

  data class Publishing(val stepLabel: String) : FacebookPublishState

  data class Published(
    val postId: String,
    val postUrl: String,
    val pageName: String,
    val publishedAtEpochMs: Long = System.currentTimeMillis(),
  ) : FacebookPublishState

  data class Failed(
    val message: String,
    val rawDetail: String? = null,
    val authExpired: Boolean = false,
    val missingConfig: Boolean = false,
  ) : FacebookPublishState
}

sealed interface InstagramApiResult<out T> {
  data class Success<T>(val data: T) : InstagramApiResult<T>

  data class Failure(
    val code: InstagramErrorCode,
    val message: String,
    val httpStatus: Int? = null,
    val apiErrorCode: Int? = null,
    val apiErrorSubcode: Int? = null,
    val rawDetail: String? = null,
    val expiresAtEpochMs: Long? = null,
    val tokenKind: String? = null,
  ) : InstagramApiResult<Nothing>
}

enum class InstagramErrorCode {
  MISSING_INSTAGRAM_CONFIG,
  MISSING_CLOUDINARY_CONFIG,
  INVALID_TOKEN,
  TOKEN_EXPIRED,
  MISSING_PERMISSIONS,
  IMAGE_URL_UNREACHABLE,
  RATE_LIMIT,
  MEDIA_CONTAINER_FAILED,
  NETWORK_ERROR,
  API_ERROR,
}
