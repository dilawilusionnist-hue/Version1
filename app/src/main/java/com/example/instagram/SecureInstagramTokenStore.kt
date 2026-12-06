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
    (prefsOverride ?: createEncryptedPrefs(context.applicationContext)).also {
      migrateLegacyDefaultsIfNeeded(it)
    }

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
    // Never invent an estimated +60d expiry; only keep a Meta-verified timestamp for unchanged tokens.
    val nextExpiresAt =
      when {
        cleanToken.isBlank() || tokenChanged -> 0L
        else -> previous.tokenExpiresAtEpochMs
      }
    val nextIgExpiryVerified = if (cleanToken.isBlank() || tokenChanged) false else previous.tokenExpiryVerifiedByMeta
    val nextIgNeverExpires = if (cleanToken.isBlank() || tokenChanged) false else previous.tokenNeverExpires
    val nextIgInvalid = if (cleanToken.isBlank() || tokenChanged) false else previous.tokenInvalidOrExpired
    val nextIgTokenKind = if (cleanToken.isBlank() || tokenChanged) "" else previous.verifiedTokenKind
    val nextIgValidatedAt = if (cleanToken.isBlank() || tokenChanged) 0L else previous.lastTokenValidationEpochMs
    val nextIgError = if (cleanToken.isBlank() || tokenChanged) "" else previous.lastTokenErrorMessage

    val nextUsername =
      if (tokenChanged || cleanUserId != previous.instagramUserId) "" else previous.verifiedUsername
    val nextAccountType =
      if (tokenChanged || cleanUserId != previous.instagramUserId) "" else previous.verifiedAccountType

    val fbTokenChanged = cleanFbToken != previous.facebookPageAccessToken
    val fbPageChanged = cleanFbPageId != previous.facebookPageId
    val fbChanged = fbTokenChanged || fbPageChanged
    val nextFbPageName = if (fbChanged) "" else previous.verifiedFacebookPageName
    val nextFbAddedAt =
      when {
        cleanFbToken.isBlank() -> 0L
        fbTokenChanged || previous.facebookTokenAddedAtEpochMs <= 0L -> now
        else -> previous.facebookTokenAddedAtEpochMs
      }
    val nextFbExpiresAt =
      when {
        cleanFbToken.isBlank() || fbTokenChanged -> 0L
        else -> previous.facebookTokenExpiresAtEpochMs
      }
    val nextFbExpiryVerified =
      if (cleanFbToken.isBlank() || fbTokenChanged) false else previous.facebookTokenExpiryVerifiedByMeta
    val nextFbNeverExpires =
      if (cleanFbToken.isBlank() || fbTokenChanged) false else previous.facebookTokenNeverExpires
    val nextFbInvalid =
      if (cleanFbToken.isBlank() || fbTokenChanged) false else previous.facebookTokenInvalidOrExpired
    val nextFbTokenKind =
      if (cleanFbToken.isBlank() || fbTokenChanged) "" else previous.verifiedFacebookTokenKind
    val nextFbValidatedAt =
      if (cleanFbToken.isBlank() || fbTokenChanged) 0L else previous.lastFacebookValidationEpochMs
    val nextFbError =
      if (cleanFbToken.isBlank() || fbTokenChanged) "" else previous.lastFacebookTokenErrorMessage

    prefs.edit {
      putString(KEY_IG_USER_ID, cleanUserId)
      putString(KEY_IG_ACCESS_TOKEN, cleanToken)
      putString(KEY_CLOUDINARY_CLOUD, cleanCloud)
      putString(KEY_CLOUDINARY_PRESET, cleanPreset)
      putString(KEY_DEFAULT_CAPTION, cleanCaption)
      putLong(KEY_TOKEN_ADDED_AT, nextAddedAt)
      putLong(KEY_TOKEN_EXPIRES_AT, nextExpiresAt)
      putBoolean(KEY_IG_EXPIRY_VERIFIED, nextIgExpiryVerified)
      putBoolean(KEY_IG_NEVER_EXPIRES, nextIgNeverExpires)
      putBoolean(KEY_IG_INVALID_OR_EXPIRED, nextIgInvalid)
      putString(KEY_IG_TOKEN_KIND, nextIgTokenKind)
      putLong(KEY_IG_LAST_VALIDATION_AT, nextIgValidatedAt)
      putString(KEY_IG_LAST_ERROR, nextIgError)
      putString(KEY_VERIFIED_USERNAME, nextUsername)
      putString(KEY_VERIFIED_ACCOUNT_TYPE, nextAccountType)
      putString(KEY_FB_PAGE_ID, cleanFbPageId)
      putString(KEY_FB_PAGE_ACCESS_TOKEN, cleanFbToken)
      putString(KEY_VERIFIED_FB_PAGE_NAME, nextFbPageName)
      putLong(KEY_FB_TOKEN_ADDED_AT, nextFbAddedAt)
      putLong(KEY_FB_TOKEN_EXPIRES_AT, nextFbExpiresAt)
      putBoolean(KEY_FB_EXPIRY_VERIFIED, nextFbExpiryVerified)
      putBoolean(KEY_FB_NEVER_EXPIRES, nextFbNeverExpires)
      putBoolean(KEY_FB_INVALID_OR_EXPIRED, nextFbInvalid)
      putString(KEY_FB_TOKEN_KIND, nextFbTokenKind)
      putLong(KEY_FB_LAST_VALIDATION_AT, nextFbValidatedAt)
      putString(KEY_FB_LAST_ERROR, nextFbError)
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

  fun updateInstagramTokenValidation(
    isValid: Boolean,
    expiresAtEpochMs: Long? = null,
    neverExpires: Boolean = false,
    expiryVerified: Boolean = expiresAtEpochMs != null || neverExpires,
    tokenKind: String = "",
    errorMessage: String = "",
  ): InstagramSettings {
    val now = clockMs()
    val current = readSettingsSync()
    prefs.edit {
      putBoolean(KEY_IG_INVALID_OR_EXPIRED, !isValid)
      putLong(KEY_IG_LAST_VALIDATION_AT, now)
      putString(KEY_IG_LAST_ERROR, if (isValid) "" else errorMessage.trim())
      if (tokenKind.isNotBlank()) {
        putString(KEY_IG_TOKEN_KIND, tokenKind.trim())
      }
      if (neverExpires && isValid) {
        putLong(KEY_TOKEN_EXPIRES_AT, 0L)
        putBoolean(KEY_IG_NEVER_EXPIRES, true)
        putBoolean(KEY_IG_EXPIRY_VERIFIED, true)
      } else if (expiresAtEpochMs != null && expiresAtEpochMs > 0L) {
        putLong(KEY_TOKEN_EXPIRES_AT, expiresAtEpochMs)
        putBoolean(KEY_IG_NEVER_EXPIRES, false)
        putBoolean(KEY_IG_EXPIRY_VERIFIED, true)
      } else if (expiryVerified) {
        putBoolean(KEY_IG_EXPIRY_VERIFIED, true)
        if (!current.tokenNeverExpires && current.tokenExpiresAtEpochMs <= 0L) {
          putLong(KEY_TOKEN_EXPIRES_AT, 0L)
        }
      } else if (isValid && current.tokenExpiryVerifiedByMeta) {
        // Keep existing Meta-verified timestamp intact
      }
    }
    return readSettingsSync().also { _settingsFlow.value = it }
  }

  fun updateFacebookTokenValidation(
    isValid: Boolean,
    expiresAtEpochMs: Long? = null,
    neverExpires: Boolean = false,
    expiryVerified: Boolean = expiresAtEpochMs != null || neverExpires,
    tokenKind: String = "",
    errorMessage: String = "",
  ): InstagramSettings {
    val now = clockMs()
    val current = readSettingsSync()
    prefs.edit {
      putBoolean(KEY_FB_INVALID_OR_EXPIRED, !isValid)
      putLong(KEY_FB_LAST_VALIDATION_AT, now)
      putString(KEY_FB_LAST_ERROR, if (isValid) "" else errorMessage.trim())
      if (tokenKind.isNotBlank()) {
        putString(KEY_FB_TOKEN_KIND, tokenKind.trim())
      }
      if (neverExpires && isValid) {
        putLong(KEY_FB_TOKEN_EXPIRES_AT, 0L)
        putBoolean(KEY_FB_NEVER_EXPIRES, true)
        putBoolean(KEY_FB_EXPIRY_VERIFIED, true)
      } else if (expiresAtEpochMs != null && expiresAtEpochMs > 0L) {
        putLong(KEY_FB_TOKEN_EXPIRES_AT, expiresAtEpochMs)
        putBoolean(KEY_FB_NEVER_EXPIRES, false)
        putBoolean(KEY_FB_EXPIRY_VERIFIED, true)
      } else if (expiryVerified) {
        putBoolean(KEY_FB_EXPIRY_VERIFIED, true)
      } else if (isValid && current.facebookTokenExpiryVerifiedByMeta) {
        // Keep existing Meta-verified timestamp intact
      }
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
    val now = clockMs()
    prefs.edit {
      if (cleanPageId.isNotBlank() && current.facebookPageId.isBlank()) {
        putString(KEY_FB_PAGE_ID, cleanPageId)
      }
      putString(KEY_VERIFIED_FB_PAGE_NAME, pageName.trim())
      if (cleanResolvedToken.isNotBlank() && cleanResolvedToken != current.facebookPageAccessToken) {
        putString(KEY_FB_PAGE_ACCESS_TOKEN, cleanResolvedToken)
        putLong(KEY_FB_TOKEN_ADDED_AT, now)
        putLong(KEY_FB_TOKEN_EXPIRES_AT, 0L)
        putBoolean(KEY_FB_EXPIRY_VERIFIED, false)
        putBoolean(KEY_FB_NEVER_EXPIRES, false)
        putBoolean(KEY_FB_INVALID_OR_EXPIRED, false)
        putString(KEY_FB_TOKEN_KIND, "PAGE")
        putString(KEY_FB_LAST_ERROR, "")
      }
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
      putBoolean(KEY_IG_EXPIRY_VERIFIED, expiresAtEpochMs > 0L)
      putBoolean(KEY_IG_NEVER_EXPIRES, false)
      putBoolean(KEY_IG_INVALID_OR_EXPIRED, false)
      putString(KEY_IG_TOKEN_KIND, "INSTAGRAM_LOGIN")
      putLong(KEY_IG_LAST_VALIDATION_AT, addedAtEpochMs)
      putString(KEY_IG_LAST_ERROR, "")
    }
    return readSettingsSync().also { _settingsFlow.value = it }
  }

  fun clearAll(): InstagramSettings {
    prefs.edit {
      clear()
      putBoolean(KEY_MIGRATED_TO_V27, true)
    }
    return readSettingsSync().also { _settingsFlow.value = it }
  }

  private fun migrateLegacyDefaultsIfNeeded(targetPrefs: SharedPreferences) {
    if (targetPrefs.getBoolean(KEY_MIGRATED_TO_V27, false)) return
    val existingVersion = sanitizeCredentialField(targetPrefs.getString(KEY_GRAPH_API_VERSION, "").orEmpty())
    val hasVerifiedIgExpiry = targetPrefs.getBoolean(KEY_IG_EXPIRY_VERIFIED, false)
    targetPrefs.edit {
      if (existingVersion.isBlank() || existingVersion.equals("v26.0", ignoreCase = true)) {
        putString(KEY_GRAPH_API_VERSION, InstagramSettings.DEFAULT_GRAPH_API_VERSION)
      }
      // Clear any fabricated pre-fix 60-day estimate (e.g. Feb 2, 2027) while preserving all tokens/settings
      if (!hasVerifiedIgExpiry && targetPrefs.getLong(KEY_TOKEN_EXPIRES_AT, 0L) > 0L) {
        putLong(KEY_TOKEN_EXPIRES_AT, 0L)
      }
      putBoolean(KEY_MIGRATED_TO_V27, true)
    }
  }

  private fun readSettingsSync(): InstagramSettings {
    val igExpiryVerified = prefs.getBoolean(KEY_IG_EXPIRY_VERIFIED, false)
    val igInvalidOrExpired = prefs.getBoolean(KEY_IG_INVALID_OR_EXPIRED, false)
    val storedIgExpiresAt = prefs.getLong(KEY_TOKEN_EXPIRES_AT, 0L)
    val effectiveStoredIgExpiresAt =
      if (igExpiryVerified || igInvalidOrExpired) storedIgExpiresAt else 0L

    return InstagramSettings(
      instagramUserId = sanitizeCredentialField(prefs.getString(KEY_IG_USER_ID, "").orEmpty()),
      instagramAccessToken = sanitizeInstagramToken(prefs.getString(KEY_IG_ACCESS_TOKEN, "").orEmpty()),
      cloudinaryCloudName = sanitizeCredentialField(prefs.getString(KEY_CLOUDINARY_CLOUD, "").orEmpty()),
      cloudinaryUploadPreset = sanitizeCredentialField(prefs.getString(KEY_CLOUDINARY_PRESET, "").orEmpty()),
      defaultCaption = prefs.getString(KEY_DEFAULT_CAPTION, "").orEmpty().trim(),
      tokenAddedAtEpochMs = prefs.getLong(KEY_TOKEN_ADDED_AT, 0L),
      tokenExpiresAtEpochMs = effectiveStoredIgExpiresAt,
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
      tokenExpiryVerifiedByMeta = igExpiryVerified,
      tokenNeverExpires = prefs.getBoolean(KEY_IG_NEVER_EXPIRES, false),
      tokenInvalidOrExpired = igInvalidOrExpired,
      verifiedTokenKind = prefs.getString(KEY_IG_TOKEN_KIND, "").orEmpty().trim(),
      lastTokenValidationEpochMs = prefs.getLong(KEY_IG_LAST_VALIDATION_AT, 0L),
      lastTokenErrorMessage = prefs.getString(KEY_IG_LAST_ERROR, "").orEmpty().trim(),
      facebookTokenAddedAtEpochMs = prefs.getLong(KEY_FB_TOKEN_ADDED_AT, 0L),
      facebookTokenExpiresAtEpochMs = prefs.getLong(KEY_FB_TOKEN_EXPIRES_AT, 0L),
      facebookTokenExpiryVerifiedByMeta = prefs.getBoolean(KEY_FB_EXPIRY_VERIFIED, false),
      facebookTokenNeverExpires = prefs.getBoolean(KEY_FB_NEVER_EXPIRES, false),
      facebookTokenInvalidOrExpired = prefs.getBoolean(KEY_FB_INVALID_OR_EXPIRED, false),
      verifiedFacebookTokenKind = prefs.getString(KEY_FB_TOKEN_KIND, "").orEmpty().trim(),
      lastFacebookValidationEpochMs = prefs.getLong(KEY_FB_LAST_VALIDATION_AT, 0L),
      lastFacebookTokenErrorMessage = prefs.getString(KEY_FB_LAST_ERROR, "").orEmpty().trim(),
    )
  }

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

    private const val KEY_MIGRATED_TO_V27 = "migrated_to_v27_lifecycle"
    private const val KEY_IG_EXPIRY_VERIFIED = "ig_expiry_verified_by_meta"
    private const val KEY_IG_NEVER_EXPIRES = "ig_token_never_expires"
    private const val KEY_IG_INVALID_OR_EXPIRED = "ig_token_invalid_or_expired"
    private const val KEY_IG_TOKEN_KIND = "ig_token_kind"
    private const val KEY_IG_LAST_VALIDATION_AT = "ig_last_validation_epoch_ms"
    private const val KEY_IG_LAST_ERROR = "ig_last_token_error"

    private const val KEY_FB_TOKEN_ADDED_AT = "fb_token_added_at_epoch_ms"
    private const val KEY_FB_TOKEN_EXPIRES_AT = "fb_token_expires_at_epoch_ms"
    private const val KEY_FB_EXPIRY_VERIFIED = "fb_expiry_verified_by_meta"
    private const val KEY_FB_NEVER_EXPIRES = "fb_token_never_expires"
    private const val KEY_FB_INVALID_OR_EXPIRED = "fb_token_invalid_or_expired"
    private const val KEY_FB_TOKEN_KIND = "fb_token_kind"
    private const val KEY_FB_LAST_VALIDATION_AT = "fb_last_validation_epoch_ms"
    private const val KEY_FB_LAST_ERROR = "fb_last_token_error"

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
