package com.example.instagram

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Stores Instagram User ID, Access Token, Cloudinary credentials, default caption, and token dates
 * in Android Keystore-backed [EncryptedSharedPreferences]. Excluded from Android backups via
 * `backup_rules.xml` and `data_extraction_rules.xml`. Never logs tokens.
 */
class SecureInstagramTokenStore(
  context: Context,
  private val clockMs: () -> Long = { System.currentTimeMillis() },
  prefsOverride: SharedPreferences? = null,
) {

  private val prefs: SharedPreferences =
    prefsOverride ?: createEncryptedPrefs(context.applicationContext)

  private val _settingsFlow = MutableStateFlow(readSettingsSync())
  val settingsFlow: StateFlow<InstagramSettings> = _settingsFlow.asStateFlow()

  fun getSettings(): InstagramSettings = readSettingsSync()

  fun reload(): InstagramSettings = readSettingsSync().also { _settingsFlow.value = it }

  fun saveSettings(
    instagramUserId: String,
    instagramAccessToken: String,
    cloudinaryCloudName: String,
    cloudinaryUploadPreset: String,
    defaultCaption: String,
  ): InstagramSettings {
    val previous = readSettingsSync()
    val cleanUserId = instagramUserId.replace(Regex("[\\s\\u00A0\\r\\n]+"), "")
    val cleanToken = sanitizeInstagramToken(instagramAccessToken)
    val cleanCloud = cloudinaryCloudName.replace(Regex("[\\s\\u00A0\\r\\n]+"), "")
    val cleanPreset = cloudinaryUploadPreset.trim().replace("\r", "").replace("\n", "")
    val cleanCaption = defaultCaption.trim()

    val now = clockMs()
    val tokenChanged = cleanToken != previous.instagramAccessToken
    val nextAddedAt =
      when {
        cleanToken.isBlank() -> 0L
        tokenChanged || previous.tokenAddedAtEpochMs <= 0L -> now
        else -> previous.tokenAddedAtEpochMs
      }
    val nextExpiresAt =
      when {
        cleanToken.isBlank() -> 0L
        tokenChanged || previous.tokenExpiresAtEpochMs <= 0L -> nextAddedAt + InstagramSettings.SIXTY_DAYS_MS
        else -> previous.tokenExpiresAtEpochMs
      }
    val nextUsername = if (tokenChanged || cleanUserId != previous.instagramUserId) "" else previous.verifiedUsername
    val nextAccountType = if (tokenChanged || cleanUserId != previous.instagramUserId) "" else previous.verifiedAccountType

    prefs.edit().apply {
      putString(KEY_IG_USER_ID, cleanUserId)
      putString(KEY_IG_ACCESS_TOKEN, cleanToken)
      putString(KEY_CLOUDINARY_CLOUD, cleanCloud)
      putString(KEY_CLOUDINARY_PRESET, cleanPreset)
      putString(KEY_DEFAULT_CAPTION, cleanCaption)
      putLong(KEY_TOKEN_ADDED_AT, nextAddedAt)
      putLong(KEY_TOKEN_EXPIRES_AT, nextExpiresAt)
      putString(KEY_VERIFIED_USERNAME, nextUsername)
      putString(KEY_VERIFIED_ACCOUNT_TYPE, nextAccountType)
    }.apply()

    return readSettingsSync().also { _settingsFlow.value = it }
  }

  fun updateVerifiedProfile(
    userId: String? = null,
    username: String,
    accountType: String,
  ): InstagramSettings {
    val current = readSettingsSync()
    prefs.edit().apply {
      if (!userId.isNullOrBlank() && current.instagramUserId.isBlank()) {
        putString(KEY_IG_USER_ID, userId.trim())
      }
      putString(KEY_VERIFIED_USERNAME, username.trim())
      putString(KEY_VERIFIED_ACCOUNT_TYPE, accountType.trim())
    }.apply()
    return readSettingsSync().also { _settingsFlow.value = it }
  }

  fun updateRefreshedToken(
    newToken: String,
    addedAtEpochMs: Long,
    expiresAtEpochMs: Long,
  ): InstagramSettings {
    prefs.edit().apply {
      putString(KEY_IG_ACCESS_TOKEN, sanitizeInstagramToken(newToken))
      putLong(KEY_TOKEN_ADDED_AT, addedAtEpochMs)
      putLong(KEY_TOKEN_EXPIRES_AT, expiresAtEpochMs)
    }.apply()
    return readSettingsSync().also { _settingsFlow.value = it }
  }

  fun clearAll(): InstagramSettings {
    prefs.edit().clear().apply()
    return readSettingsSync().also { _settingsFlow.value = it }
  }

  private fun readSettingsSync(): InstagramSettings =
    InstagramSettings(
      instagramUserId = prefs.getString(KEY_IG_USER_ID, "").orEmpty().replace(Regex("[\\s\\u00A0\\r\\n]+"), ""),
      instagramAccessToken = sanitizeInstagramToken(prefs.getString(KEY_IG_ACCESS_TOKEN, "").orEmpty()),
      cloudinaryCloudName = prefs.getString(KEY_CLOUDINARY_CLOUD, "").orEmpty().trim(),
      cloudinaryUploadPreset = prefs.getString(KEY_CLOUDINARY_PRESET, "").orEmpty().trim(),
      defaultCaption = prefs.getString(KEY_DEFAULT_CAPTION, "").orEmpty().trim(),
      tokenAddedAtEpochMs = prefs.getLong(KEY_TOKEN_ADDED_AT, 0L),
      tokenExpiresAtEpochMs = prefs.getLong(KEY_TOKEN_EXPIRES_AT, 0L),
      verifiedUsername = prefs.getString(KEY_VERIFIED_USERNAME, "").orEmpty().trim(),
      verifiedAccountType = prefs.getString(KEY_VERIFIED_ACCOUNT_TYPE, "").orEmpty().trim(),
    )

  companion object {
    const val PREFS_FILE_NAME = "mindprint_instagram_secure_prefs"

    private const val KEY_IG_USER_ID = "ig_user_id"
    private const val KEY_IG_ACCESS_TOKEN = "ig_access_token"
    private const val KEY_CLOUDINARY_CLOUD = "cloudinary_cloud_name"
    private const val KEY_CLOUDINARY_PRESET = "cloudinary_upload_preset"
    private const val KEY_DEFAULT_CAPTION = "default_caption"
    private const val KEY_TOKEN_ADDED_AT = "token_added_at_epoch_ms"
    private const val KEY_TOKEN_EXPIRES_AT = "token_expires_at_epoch_ms"
    private const val KEY_VERIFIED_USERNAME = "verified_username"
    private const val KEY_VERIFIED_ACCOUNT_TYPE = "verified_account_type"

    fun createEncryptedPrefs(context: Context): SharedPreferences {
      return try {
        val masterKey =
          MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
          context,
          PREFS_FILE_NAME,
          masterKey,
          EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
          EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
      } catch (e: Exception) {
        // Robolectric JVM lacks the AndroidKeyStore provider; real devices always enforce EncryptedSharedPreferences
        if ("robolectric".equals(android.os.Build.FINGERPRINT, ignoreCase = true)) {
          context.getSharedPreferences("${PREFS_FILE_NAME}_robolectric_test", Context.MODE_PRIVATE)
        } else {
          throw e
        }
      }
    }
  }
}
