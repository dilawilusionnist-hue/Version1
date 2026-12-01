package com.example.instagram

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.json.JSONObject

private val Context.igSecureDataStore: DataStore<Preferences> by
  preferencesDataStore(name = "arcana_ig_secure_prefs")

interface TokenCipherEngine {
  fun encrypt(plainBytes: ByteArray): String

  fun decrypt(encodedPayload: String): ByteArray?
}

/**
 * Hardware-backed Android Keystore AES-256-GCM encryption for storing Meta Instagram OAuth tokens.
 */
class AndroidKeystoreTokenCipher(
  private val keyAlias: String = DEFAULT_KEY_ALIAS,
) : TokenCipherEngine {

  private fun getOrCreateKey(): SecretKey {
    val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
    val existing = keyStore.getKey(keyAlias, null) as? SecretKey
    if (existing != null) return existing

    val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
    val spec =
      KeyGenParameterSpec.Builder(
        keyAlias,
        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
      )
        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
        .setKeySize(256)
        .setRandomizedEncryptionRequired(true)
        .build()
    generator.init(spec)
    return generator.generateKey()
  }

  override fun encrypt(plainBytes: ByteArray): String {
    val cipher = Cipher.getInstance(TRANSFORMATION)
    cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
    val iv = cipher.iv
    val encrypted = cipher.doFinal(plainBytes)
    val ivB64 = Base64.encodeToString(iv, Base64.NO_WRAP)
    val ctB64 = Base64.encodeToString(encrypted, Base64.NO_WRAP)
    return "$ivB64:$ctB64"
  }

  override fun decrypt(encodedPayload: String): ByteArray? {
    val parts = encodedPayload.split(":")
    if (parts.size != 2) return null
    return runCatching {
      val iv = Base64.decode(parts[0], Base64.NO_WRAP)
      val ciphertext = Base64.decode(parts[1], Base64.NO_WRAP)
      val cipher = Cipher.getInstance(TRANSFORMATION)
      cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
      cipher.doFinal(ciphertext)
    }.getOrNull()
  }

  companion object {
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val DEFAULT_KEY_ALIAS = "mindprint_instagram_token_aes_key"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_TAG_BITS = 128
  }
}

class SecureInstagramTokenStore(
  private val context: Context,
  private val cipherEngine: TokenCipherEngine = AndroidKeystoreTokenCipher(),
) {
  private val secureRandom = SecureRandom()

  val sessionFlow: Flow<InstagramAuthSession?> =
    context.igSecureDataStore.data.map { prefs ->
      val encrypted = prefs[KEY_ENCRYPTED_SESSION] ?: return@map null
      decodeEncryptedSession(encrypted)
    }

  suspend fun getSession(): InstagramAuthSession? {
    val encrypted = context.igSecureDataStore.data.first()[KEY_ENCRYPTED_SESSION] ?: return null
    return decodeEncryptedSession(encrypted)
  }

  suspend fun saveSession(session: InstagramAuthSession): Boolean {
    val json = serializeSession(session)
    val encrypted = runCatching { cipherEngine.encrypt(json.toByteArray(Charsets.UTF_8)) }.getOrNull()
      ?: return false
    context.igSecureDataStore.edit { prefs ->
      prefs[KEY_ENCRYPTED_SESSION] = encrypted
    }
    return true
  }

  suspend fun clearSession() {
    context.igSecureDataStore.edit { prefs ->
      prefs.remove(KEY_ENCRYPTED_SESSION)
      prefs.remove(KEY_PENDING_OAUTH_STATE)
    }
  }

  suspend fun createAndStoreOAuthState(): String {
    val bytes = ByteArray(24)
    secureRandom.nextBytes(bytes)
    val state = Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    context.igSecureDataStore.edit { prefs ->
      prefs[KEY_PENDING_OAUTH_STATE] = state
    }
    return state
  }

  suspend fun consumePendingOAuthState(): String? {
    val current = context.igSecureDataStore.data.first()[KEY_PENDING_OAUTH_STATE]
    if (current != null) {
      context.igSecureDataStore.edit { prefs ->
        prefs.remove(KEY_PENDING_OAUTH_STATE)
      }
    }
    return current
  }

  internal suspend fun readRawStoredCiphertextForTest(): String? =
    context.igSecureDataStore.data.first()[KEY_ENCRYPTED_SESSION]

  private fun decodeEncryptedSession(encoded: String): InstagramAuthSession? {
    val decrypted = cipherEngine.decrypt(encoded) ?: return null
    return deserializeSession(String(decrypted, Charsets.UTF_8))
  }

  companion object {
    private val KEY_ENCRYPTED_SESSION = stringPreferencesKey("ig_encrypted_session_v1")
    private val KEY_PENDING_OAUTH_STATE = stringPreferencesKey("ig_pending_oauth_state")

    internal fun serializeSession(session: InstagramAuthSession): String =
      JSONObject()
        .put("accessToken", session.accessToken)
        .put("userId", session.userId)
        .put("username", session.username)
        .put("accountType", session.accountType)
        .put("expiresAtEpochMs", session.expiresAtEpochMs)
        .put("connectedAtEpochMs", session.connectedAtEpochMs)
        .toString()

    internal fun deserializeSession(rawJson: String): InstagramAuthSession? =
      runCatching {
        val obj = JSONObject(rawJson)
        val token = obj.optString("accessToken", "")
        val uid = obj.optString("userId", "")
        if (token.isBlank() || uid.isBlank()) return@runCatching null
        InstagramAuthSession(
          accessToken = token,
          userId = uid,
          username = obj.optString("username", ""),
          accountType = obj.optString("accountType", ""),
          expiresAtEpochMs = obj.optLong("expiresAtEpochMs", 0L),
          connectedAtEpochMs = obj.optLong("connectedAtEpochMs", 0L),
        )
      }.getOrNull()
  }
}
