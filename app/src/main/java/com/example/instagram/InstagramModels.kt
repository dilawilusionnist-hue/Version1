package com.example.instagram

import com.example.BuildConfig
import com.example.data.InstagramShareTarget

data class InstagramOAuthConfig(
  val appId: String = cleanSecret(BuildConfig.INSTAGRAM_APP_ID),
  val appSecret: String = cleanSecret(BuildConfig.INSTAGRAM_APP_SECRET),
  val redirectUri: String = cleanSecret(BuildConfig.INSTAGRAM_REDIRECT_URI).ifBlank { DEFAULT_REDIRECT_URI },
  val cloudinaryCloudName: String = cleanSecret(BuildConfig.CLOUDINARY_CLOUD_NAME),
  val cloudinaryUploadPreset: String = cleanSecret(BuildConfig.CLOUDINARY_UPLOAD_PRESET),
  val imgbbApiKey: String = cleanSecret(BuildConfig.IMGBB_API_KEY),
) {
  val isOAuthConfigured: Boolean
    get() = appId.isNotBlank() && appSecret.isNotBlank() && redirectUri.isNotBlank()

  val hasCloudinaryHost: Boolean
    get() = cloudinaryCloudName.isNotBlank() && cloudinaryUploadPreset.isNotBlank()

  val hasImgbbHost: Boolean
    get() = imgbbApiKey.isNotBlank()

  val isImageHostConfigured: Boolean
    get() = hasCloudinaryHost || hasImgbbHost

  companion object {
    const val DEFAULT_REDIRECT_URI = "mindprint://instagram-oauth"

    fun cleanSecret(raw: String): String {
      val trimmed = raw.trim()
      return if (
        trimmed.isEmpty() ||
          trimmed.startsWith("YOUR_", ignoreCase = true) ||
          trimmed.startsWith("MY_", ignoreCase = true)
      ) {
        ""
      } else {
        trimmed
      }
    }
  }
}

data class InstagramAuthSession(
  val accessToken: String,
  val userId: String,
  val username: String,
  val accountType: String,
  val expiresAtEpochMs: Long,
  val connectedAtEpochMs: Long,
) {
  fun isExpired(nowEpochMs: Long = System.currentTimeMillis()): Boolean =
    accessToken.isBlank() || userId.isBlank() || (expiresAtEpochMs > 0L && nowEpochMs >= expiresAtEpochMs - 60_000L)

  fun needsRefresh(nowEpochMs: Long = System.currentTimeMillis()): Boolean =
    !isExpired(nowEpochMs) && expiresAtEpochMs > 0L && (expiresAtEpochMs - nowEpochMs) <= SEVEN_DAYS_MS

  val isProfessionalAccount: Boolean
    get() =
      accountType.equals("BUSINESS", ignoreCase = true) ||
        accountType.equals("MEDIA_CREATOR", ignoreCase = true) ||
        accountType.equals("CREATOR", ignoreCase = true)

  companion object {
    private const val SEVEN_DAYS_MS = 7L * 24L * 60L * 60L * 1000L
  }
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
    val authExpired: Boolean = false,
    val missingConfig: Boolean = false,
  ) : InstagramPublishState
}

sealed interface InstagramApiResult<out T> {
  data class Success<T>(val data: T) : InstagramApiResult<T>

  data class Failure(
    val code: InstagramErrorCode,
    val message: String,
    val httpStatus: Int? = null,
    val apiErrorCode: Int? = null,
  ) : InstagramApiResult<Nothing>
}

enum class InstagramErrorCode {
  MISSING_OAUTH_CREDENTIALS,
  MISSING_IMAGE_HOST,
  INVALID_STATE,
  AUTH_CANCELLED,
  TOKEN_EXPIRED,
  MISSING_PERMISSIONS,
  NOT_PROFESSIONAL_ACCOUNT,
  MEDIA_CONTAINER_FAILED,
  NETWORK_ERROR,
  API_ERROR,
}
