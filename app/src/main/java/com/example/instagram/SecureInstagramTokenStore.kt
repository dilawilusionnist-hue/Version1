package com.example.instagram

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Stores Instagram User ID, Instagram Access Token, Facebook Page ID, Facebook Page Access Token,
 * Cloudinary credentials, default caption, and token dates in Android Keystore-backed
 * [EncryptedSharedPreferences]. Excluded from Android backups via `backup_rules.xml` and
 * `data_extraction_rules.xml`. Never logs tokens.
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
    facebookPageId: String = readSettingsSync().facebookPageId,
    facebookPageAccessToken: String = readSettingsSync().facebookPageAccessToken,
    graphApiVersion: String = readSettingsSync().graphApiVersion,
  ): InstagramSettings {
    val previous = readSettingsSync()
    val cleanUserId = sanitizeCredentialField(instagramUserId)
    val cleanToken = sanitizeInstagramToken(instagramAccessToken)
    val cleanCloud = sanitizeCredentialField(cloudinaryCloudName)
    val cleanPreset = sanitizeCredentialField(cloudinaryUploadPreset)
    val cleanCaption = defaultCaption.trim()
    val cleanFbPageId = sanitizeCredentialField(facebookPageId)
    val cleanFbToken = sanitizeInstagramToken(facebookPageAccessToken)
    val cleanApiVersion = sanitizeGraphApiVersion(graphApiVersion)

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
    val nextUsername =
      if (tokenChanged || cleanUserId != previous.instagramUserId) "" else previous.verifiedUsername
    val nextAccountType =
      if (tokenChanged || cleanUserId != previous.instagramUserId) "" else previous.verifiedAccountType

    val fbChanged =
      cleanFbPageId != previous.facebookPageId || cleanFbToken != previous.facebookPageAccessToken
    val nextFbPageName = if (fbChanged) "" else previous.verifiedFacebookPageName

    prefs.edit {
      putString(KEY_IG_USER_ID, cleanUserId)
      putString(KEY_IG_ACCESS_TOKEN, cleanToken)
      putString(KEY_CLOUDINARY_CLOUD, cleanCloud)
      putString(KEY_CLOUDINARY_PRESET, cleanPreset)
      putString(KEY_DEFAULT_CAPTION, cleanCaption)
      putLong(KEY_TOKEN_ADDED_AT, nextAddedAt)
      putLong(KEY_TOKEN_EXPIRES_AT, nextExpiresAt)
      putString(KEY_VERIFIED_USERNAME, nextUsername)
      putString(KEY_VERIFIED_ACCOUNT_TYPE, nextAccountType)
      putString(KEY_FB_PAGE_ID, cleanFbPageId)
      putString(KEY_FB_PAGE_ACCESS_TOKEN, cleanFbToken)
      putString(KEY_VERIFIED_FB_PAGE_NAME, nextFbPageName)
      putString(KEY_GRAPH_API_VERSION, cleanApiVersion)
    }

    return readSettingsSync().also { _settingsFlow.value = it }
  }

  fun updateVerifiedProfile(
    userId: String? = null,
    username: String,
    accountType: String,
  ): InstagramSettings {
    val current = readSettingsSync()
    val cleanUserId = userId?.let(::sanitizeCredentialField).orEmpty()
    prefs.edit {
      if (cleanUserId.isNotBlank() && current.instagramUserId.isBlank()) {
        putString(KEY_IG_USER_ID, cleanUserId)
      }
      putString(KEY_VERIFIED_USERNAME, username.trim())
      putString(KEY_VERIFIED_ACCOUNT_TYPE, accountType.trim())
    }
    return readSettingsSync().also { _settingsFlow.value = it }
  }

  fun updateVerifiedFacebookPage(
    pageId: String? = null,
    pageName: String,
    resolvedPageAccessToken: String? = null,
  ): InstagramSettings {
    val current = readSettingsSync()
    val cleanPageId = pageId?.let(::sanitizeCredentialField).orEmpty()
    val cleanResolvedToken = resolvedPageAccessToken?.let(::sanitizeInstagramToken).orEmpty()
    prefs.edit {
      if (cleanPageId.isNotBlank() && current.facebookPageId.isBlank()) {
        putString(KEY_FB_PAGE_ID, cleanPageId)
      }
      if (cleanResolvedToken.isNotBlank() && cleanResolvedToken != current.facebookPageAccessToken) {
        putString(KEY_FB_PAGE_ACCESS_TOKEN, cleanResolvedToken)
      }
      putString(KEY_VERIFIED_FB_PAGE_NAME, pageName.trim())
    }
    return readSettingsSync().also { _settingsFlow.value = it }
  }

  fun clearVerifiedFacebookPage(): InstagramSettings {
    prefs.edit {
      putString(KEY_VERIFIED_FB_PAGE_NAME, "")
    }
    return readSettingsSync().also { _settingsFlow.value = it }
  }

  fun updateRefreshedToken(
    newToken: String,
    addedAtEpochMs: Long,
    expiresAtEpochMs: Long,
  ): InstagramSettings {
    prefs.edit {
      putString(KEY_IG_ACCESS_TOKEN, sanitizeInstagramToken(newToken))
      putLong(KEY_TOKEN_ADDED_AT, addedAtEpochMs)
      putLong(KEY_TOKEN_EXPIRES_AT, expiresAtEpochMs)
    }
    return readSettingsSync().also { _settingsFlow.value = it }
  }

  fun clearAll(): InstagramSettings {
    prefs.edit { clear() }
    return readSettingsSync().also { _settingsFlow.value = it }
  }

  private fun readSettingsSync(): InstagramSettings =
    InstagramSettings(
      instagramUserId = sanitizeCredentialField(prefs.getString(KEY_IG_USER_ID, "").orEmpty()),
      instagramAccessToken = sanitizeInstagramToken(prefs.getString(KEY_IG_ACCESS_TOKEN, "").orEmpty()),
      cloudinaryCloudName = sanitizeCredentialField(prefs.getString(KEY_CLOUDINARY_CLOUD, "").orEmpty()),
      cloudinaryUploadPreset = sanitizeCredentialField(prefs.getString(KEY_CLOUDINARY_PRESET, "").orEmpty()),
      defaultCaption = prefs.getString(KEY_DEFAULT_CAPTION, "").orEmpty().trim(),
      tokenAddedAtEpochMs = prefs.getLong(KEY_TOKEN_ADDED_AT, 0L),
      tokenExpiresAtEpochMs = prefs.getLong(KEY_TOKEN_EXPIRES_AT, 0L),
      verifiedUsername = prefs.getString(KEY_VERIFIED_USERNAME, "").orEmpty().trim(),
      verifiedAccountType = prefs.getString(KEY_VERIFIED_ACCOUNT_TYPE, "").orEmpty().trim(),
      facebookPageId = sanitizeCredentialField(prefs.getString(KEY_FB_PAGE_ID, "").orEmpty()),
      facebookPageAccessToken =
        sanitizeInstagramToken(prefs.getString(KEY_FB_PAGE_ACCESS_TOKEN, "").orEmpty()),
      verifiedFacebookPageName = prefs.getString(KEY_VERIFIED_FB_PAGE_NAME, "").orEmpty().trim(),
      graphApiVersion =
        sanitizeGraphApiVersion(
          prefs.getString(KEY_GRAPH_API_VERSION, InstagramSettings.DEFAULT_GRAPH_API_VERSION)
            .orEmpty(),
        ),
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
    private const val KEY_FB_PAGE_ID = "fb_page_id"
    private const val KEY_FB_PAGE_ACCESS_TOKEN = "fb_page_access_token"
    private const val KEY_VERIFIED_FB_PAGE_NAME = "verified_fb_page_name"
    private const val KEY_GRAPH_API_VERSION = "graph_api_version"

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
