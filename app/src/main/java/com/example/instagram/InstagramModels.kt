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

  val effectiveExpiresAtEpochMs: Long
    get() =
      when {
        instagramAccessToken.isBlank() -> 0L
        tokenExpiresAtEpochMs > 0L -> tokenExpiresAtEpochMs
        tokenAddedAtEpochMs > 0L -> tokenAddedAtEpochMs + SIXTY_DAYS_MS
        else -> 0L
      }

  fun isExpired(nowEpochMs: Long = System.currentTimeMillis()): Boolean {
    if (instagramAccessToken.isBlank()) return true
    val exp = effectiveExpiresAtEpochMs
    return exp > 0L && nowEpochMs >= exp
  }

  fun daysRemaining(nowEpochMs: Long = System.currentTimeMillis()): Int {
    val exp = effectiveExpiresAtEpochMs
    if (exp <= 0L || nowEpochMs >= exp) return 0
    return ((exp - nowEpochMs) / ONE_DAY_MS).toInt()
  }

  fun isExpiringSoon(nowEpochMs: Long = System.currentTimeMillis()): Boolean {
    val exp = effectiveExpiresAtEpochMs
    if (exp <= 0L || isExpired(nowEpochMs)) return false
    return (exp - nowEpochMs) < SEVEN_DAYS_MS
  }

  fun shouldRefreshToken(nowEpochMs: Long = System.currentTimeMillis()): Boolean {
    if (instagramAccessToken.isBlank() || tokenAddedAtEpochMs <= 0L) return false
    val ageMs = nowEpochMs - tokenAddedAtEpochMs
    return ageMs > ONE_DAY_MS && ageMs < SIXTY_DAYS_MS && !isExpired(nowEpochMs)
  }

  companion object {
    const val ONE_DAY_MS: Long = 24L * 60L * 60L * 1000L
    const val SEVEN_DAYS_MS: Long = 7L * ONE_DAY_MS
    const val SIXTY_DAYS_MS: Long = 60L * ONE_DAY_MS
  }
}

fun sanitizeCredentialField(raw: String): String =
  raw.replace(Regex("[\\s\\u00A0\\r\\n]+"), "")

fun sanitizeInstagramToken(raw: String): String = sanitizeCredentialField(raw)

sealed interface InstagramConnectionTestResult {
  data object Idle : InstagramConnectionTestResult

  data object Testing : InstagramConnectionTestResult

  data class Success(val message: String) : InstagramConnectionTestResult

  data class Failure(
    val message: String,
    val rawDetail: String? = null,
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
    val rawDetail: String? = null,
  ) : InstagramApiResult<Nothing>
}

enum class InstagramErrorCode {
  MISSING_INSTAGRAM_CONFIG,
  MISSING_CLOUDINARY_CONFIG,
  TOKEN_EXPIRED,
  MISSING_PERMISSIONS,
  IMAGE_URL_UNREACHABLE,
  RATE_LIMIT,
  MEDIA_CONTAINER_FAILED,
  NETWORK_ERROR,
  API_ERROR,
}
