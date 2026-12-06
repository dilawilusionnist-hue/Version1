package com.example.instagram

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.example.R
import com.example.data.InstagramShareTarget
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.async
import kotlinx.coroutines.supervisorScope
import org.json.JSONObject

class InstagramPublishWorker(
  appContext: Context,
  workerParams: WorkerParameters,
) : CoroutineWorker(appContext, workerParams) {

  private data class PublishCheckpoint(
    val cloudinaryUrl: String = "",
    val igDone: Boolean = false,
    val igMediaId: String = "",
    val igUsername: String = "",
    val fbDone: Boolean = false,
    val fbPostId: String = "",
    val fbPostUrl: String = "",
    val fbPageName: String = "",
  )

  override suspend fun doWork(): Result {
    val imagePath = inputData.getString(KEY_IMAGE_PATH).orEmpty()
    val targetName = inputData.getString(KEY_TARGET) ?: InstagramShareTarget.FEED.name
    val target = runCatching { InstagramShareTarget.valueOf(targetName) }.getOrDefault(InstagramShareTarget.FEED)
    val captionOverride = inputData.getString(KEY_CAPTION_OVERRIDE)
    val publishIg = inputData.getBoolean(KEY_PUBLISH_INSTAGRAM, true)
    val publishFb = inputData.getBoolean(KEY_PUBLISH_FACEBOOK, false)

    if (!publishIg && !publishFb) {
      return Result.success()
    }

    val sourceFile = File(imagePath)
    if (!sourceFile.exists() || !sourceFile.isFile || sourceFile.length() == 0L) {
      val msg = "Photo file missing for social upload"
      postNotification(title = "Publish failed", body = msg)
      return Result.failure(
        workDataOf(
          KEY_IG_REQUESTED to publishIg,
          KEY_IG_SUCCEEDED to false,
          KEY_IG_ERROR to msg,
          KEY_FB_REQUESTED to publishFb,
          KEY_FB_SUCCEEDED to false,
          KEY_FB_ERROR to msg,
        ),
      )
    }

    val tokenStore = SecureInstagramTokenStore(applicationContext)
    var settings = tokenStore.getSettings()
    val checkpointFile = checkpointFileFor(applicationContext.cacheDir, imagePath, target)
    var checkpoint = loadCheckpoint(checkpointFile)

    val igMissingMsg =
      when {
        !publishIg -> null
        !settings.hasInstagramCredentials -> "Enter Instagram Access Token in Options"
        settings.tokenType == InstagramTokenType.APP_SECRET_OR_HEX_KEY ->
          InstagramGraphApiClient.APP_SECRET_PASTED_MESSAGE
        !settings.hasCloudinaryCredentials -> "Enter Cloudinary Cloud Name & Unsigned Preset in Options"
        else -> null
      }
    val fbMissingMsg =
      when {
        !publishFb -> null
        !settings.hasFacebookCredentials -> "Enter Facebook Page ID & Page Access Token in Options"
        !settings.hasCloudinaryCredentials -> "Enter Cloudinary Cloud Name & Unsigned Preset in Options"
        else -> null
      }

    var needIgCall = publishIg && !checkpoint.igDone && igMissingMsg == null
    var needFbCall = publishFb && !checkpoint.fbDone && fbMissingMsg == null

    if (!needIgCall && !needFbCall && !checkpoint.igDone && !checkpoint.fbDone) {
      val firstErr = igMissingMsg ?: fbMissingMsg ?: "Social publishing not configured"
      postNotification(title = "Publish not configured", body = firstErr)
      return Result.failure(
        workDataOf(
          KEY_IG_REQUESTED to publishIg,
          KEY_IG_SUCCEEDED to false,
          KEY_IG_ERROR to igMissingMsg,
          KEY_IG_MISSING_CONFIG to (igMissingMsg != null),
          KEY_FB_REQUESTED to publishFb,
          KEY_FB_SUCCEEDED to false,
          KEY_FB_ERROR to fbMissingMsg,
          KEY_FB_MISSING_CONFIG to (fbMissingMsg != null),
        ),
      )
    }

    val apiClient = testApiClientOverride ?: InstagramGraphApiClient()
    var igPrecheckFailure: InstagramApiResult.Failure? = null
    var fbPrecheckFailure: InstagramApiResult.Failure? = null

    if (needIgCall || needFbCall) {
      setProgress(workDataOf(KEY_PROGRESS_STEP to "Validating Meta tokens"))
      supervisorScope {
        val igCheckTask =
          if (needIgCall) {
            async { apiClient.validateAndPrepareInstagramToken(settings) }
          } else {
            null
          }
        val fbCheckTask =
          if (needFbCall) {
            async { apiClient.validateFacebookTokenBeforePublish(settings) }
          } else {
            null
          }

        when (val igValidation = igCheckTask?.await()) {
          is InstagramApiResult.Success -> {
            val outcome = igValidation.data
            if (outcome.refreshed) {
              settings =
                tokenStore.updateRefreshedToken(
                  newToken = outcome.updatedSettings.instagramAccessToken,
                  addedAtEpochMs = outcome.updatedSettings.tokenAddedAtEpochMs,
                  expiresAtEpochMs = outcome.updatedSettings.tokenExpiresAtEpochMs,
                )
            } else {
              val v = outcome.validation
              settings =
                tokenStore.updateInstagramTokenValidation(
                  isValid = true,
                  expiresAtEpochMs = v?.expiresAtEpochMs,
                  neverExpires = v?.neverExpires == true,
                  expiryVerified = v != null && !v.debugUnavailableRequiresAppToken,
                  tokenKind = v?.tokenKind.orEmpty(),
                )
            }
            if (outcome.updatedSettings.instagramUserId.isNotBlank() && settings.instagramUserId.isBlank()) {
              settings =
                tokenStore.updateVerifiedProfile(
                  userId = outcome.updatedSettings.instagramUserId,
                  username = outcome.updatedSettings.verifiedUsername,
                  accountType = outcome.updatedSettings.verifiedAccountType,
                )
            }
          }
          is InstagramApiResult.Failure -> {
            needIgCall = false
            igPrecheckFailure = igValidation
            if (igValidation.code == InstagramErrorCode.TOKEN_EXPIRED ||
              igValidation.code == InstagramErrorCode.INVALID_TOKEN
            ) {
              tokenStore.updateInstagramTokenValidation(
                isValid = false,
                expiresAtEpochMs = igValidation.expiresAtEpochMs,
                neverExpires = false,
                expiryVerified = igValidation.expiresAtEpochMs != null,
                tokenKind = igValidation.tokenKind.orEmpty(),
                errorMessage = igValidation.message,
              )
            }
          }
          null -> Unit
        }

        when (val fbValidation = fbCheckTask?.await()) {
          is InstagramApiResult.Success -> {
            val info = fbValidation.data
            val v = info.tokenValidation
            settings =
              tokenStore.updateVerifiedFacebookPage(
                pageId = info.pageId,
                pageName = info.name,
                resolvedPageAccessToken = info.resolvedPageAccessToken,
              )
            settings =
              tokenStore.updateFacebookTokenValidation(
                isValid = true,
                expiresAtEpochMs = v?.expiresAtEpochMs,
                neverExpires = v?.neverExpires == true,
                expiryVerified = v != null && !v.debugUnavailableRequiresAppToken,
                tokenKind =
                  if (!info.resolvedPageAccessToken.isNullOrBlank()) "PAGE"
                  else v?.tokenKind.orEmpty(),
              )
          }
          is InstagramApiResult.Failure -> {
            needFbCall = false
            fbPrecheckFailure = fbValidation
            if (fbValidation.code == InstagramErrorCode.TOKEN_EXPIRED ||
              fbValidation.code == InstagramErrorCode.INVALID_TOKEN
            ) {
              tokenStore.updateFacebookTokenValidation(
                isValid = false,
                expiresAtEpochMs = fbValidation.expiresAtEpochMs,
                neverExpires = false,
                expiryVerified = fbValidation.expiresAtEpochMs != null,
                tokenKind = fbValidation.tokenKind.orEmpty(),
                errorMessage = fbValidation.message,
              )
            }
          }
          null -> Unit
        }
      }
    }

    if (!needIgCall && !needFbCall && !checkpoint.igDone && !checkpoint.fbDone) {
      val igRetryablePre =
        igPrecheckFailure?.let {
          (it.code == InstagramErrorCode.NETWORK_ERROR || it.code == InstagramErrorCode.RATE_LIMIT) &&
            runAttemptCount < MAX_AUTO_RETRIES
        } ?: false
      val fbRetryablePre =
        fbPrecheckFailure?.let {
          (it.code == InstagramErrorCode.NETWORK_ERROR || it.code == InstagramErrorCode.RATE_LIMIT) &&
            runAttemptCount < MAX_AUTO_RETRIES
        } ?: false
      if (igRetryablePre || fbRetryablePre) {
        return Result.retry()
      }

      deleteCheckpoint(checkpointFile)
      val igErr = igPrecheckFailure?.message ?: igMissingMsg
      val fbErr = fbPrecheckFailure?.message ?: fbMissingMsg
      val summaryErr = igErr ?: fbErr ?: "Social authentication required"
      postNotification(title = "Publish paused — reconnect required", body = summaryErr)
      return Result.failure(
        workDataOf(
          KEY_IG_REQUESTED to publishIg,
          KEY_IG_SUCCEEDED to false,
          KEY_IG_ERROR to igErr,
          KEY_IG_RAW_ERROR to igPrecheckFailure?.rawDetail,
          KEY_IG_AUTH_EXPIRED to
            (igPrecheckFailure?.code == InstagramErrorCode.TOKEN_EXPIRED ||
              igPrecheckFailure?.code == InstagramErrorCode.INVALID_TOKEN),
          KEY_IG_MISSING_CONFIG to
            (igMissingMsg != null || igPrecheckFailure?.code == InstagramErrorCode.MISSING_INSTAGRAM_CONFIG),
          KEY_FB_REQUESTED to publishFb,
          KEY_FB_SUCCEEDED to false,
          KEY_FB_ERROR to fbErr,
          KEY_FB_RAW_ERROR to fbPrecheckFailure?.rawDetail,
          KEY_FB_AUTH_EXPIRED to
            (fbPrecheckFailure?.code == InstagramErrorCode.TOKEN_EXPIRED ||
              fbPrecheckFailure?.code == InstagramErrorCode.INVALID_TOKEN),
          KEY_FB_MISSING_CONFIG to
            (fbMissingMsg != null || fbPrecheckFailure?.code == InstagramErrorCode.MISSING_INSTAGRAM_CONFIG),
        ),
      )
    }

    val preparedCopy =
      if (checkpoint.cloudinaryUrl.isBlank() && (needIgCall || needFbCall)) {
        InstagramImagePreparer.prepareUploadCopy(
          sourceFile = sourceFile,
          cacheDir = applicationContext.cacheDir,
          target = target,
        )
      } else {
        null
      }

    if (checkpoint.cloudinaryUrl.isBlank() && (needIgCall || needFbCall) && preparedCopy == null) {
      val msg = "Could not prepare JPEG upload copy under 8 MB"
      postNotification(title = "Publish failed", body = msg)
      return Result.failure(
        workDataOf(
          KEY_IG_REQUESTED to publishIg,
          KEY_IG_SUCCEEDED to checkpoint.igDone,
          KEY_IG_ERROR to msg,
          KEY_FB_REQUESTED to publishFb,
          KEY_FB_SUCCEEDED to checkpoint.fbDone,
          KEY_FB_ERROR to msg,
        ),
      )
    }

    return try {
      var secureUrl = checkpoint.cloudinaryUrl
      var uploadFailure: InstagramApiResult.Failure? = null

      if (secureUrl.isBlank() && preparedCopy != null) {
        setProgress(workDataOf(KEY_PROGRESS_STEP to "Uploading photo to Cloudinary"))
        when (
          val uploadRes =
            apiClient.uploadToCloudinary(
              cloudName = settings.cloudinaryCloudName,
              uploadPreset = settings.cloudinaryUploadPreset,
              imageFile = preparedCopy,
            )
        ) {
          is InstagramApiResult.Success -> {
            secureUrl = uploadRes.data
            checkpoint = checkpoint.copy(cloudinaryUrl = secureUrl)
            saveCheckpoint(checkpointFile, checkpoint)
          }
          is InstagramApiResult.Failure -> {
            uploadFailure = uploadRes
          }
        }
      }

      if (uploadFailure != null) {
        val retryable =
          (uploadFailure.code == InstagramErrorCode.NETWORK_ERROR ||
            uploadFailure.code == InstagramErrorCode.RATE_LIMIT) &&
            runAttemptCount < MAX_AUTO_RETRIES
        if (retryable) {
          return Result.retry()
        }
        deleteCheckpoint(checkpointFile)
        postNotification(title = "Cloudinary upload failed", body = uploadFailure.message)
        return Result.failure(
          workDataOf(
            KEY_IG_REQUESTED to publishIg,
            KEY_IG_SUCCEEDED to checkpoint.igDone,
            KEY_IG_ERROR to (igPrecheckFailure?.message ?: uploadFailure.message),
            KEY_IG_RAW_ERROR to (igPrecheckFailure?.rawDetail ?: uploadFailure.rawDetail),
            KEY_IG_AUTH_EXPIRED to
              (igPrecheckFailure?.code == InstagramErrorCode.TOKEN_EXPIRED ||
                igPrecheckFailure?.code == InstagramErrorCode.INVALID_TOKEN),
            KEY_IG_MISSING_CONFIG to (uploadFailure.code == InstagramErrorCode.MISSING_CLOUDINARY_CONFIG),
            KEY_FB_REQUESTED to publishFb,
            KEY_FB_SUCCEEDED to checkpoint.fbDone,
            KEY_FB_ERROR to (fbPrecheckFailure?.message ?: uploadFailure.message),
            KEY_FB_RAW_ERROR to (fbPrecheckFailure?.rawDetail ?: uploadFailure.rawDetail),
            KEY_FB_AUTH_EXPIRED to
              (fbPrecheckFailure?.code == InstagramErrorCode.TOKEN_EXPIRED ||
                fbPrecheckFailure?.code == InstagramErrorCode.INVALID_TOKEN),
            KEY_FB_MISSING_CONFIG to (uploadFailure.code == InstagramErrorCode.MISSING_CLOUDINARY_CONFIG),
          ),
        )
      }

      val effectiveCaption =
        captionOverride?.trim()?.takeIf { it.isNotEmpty() } ?: settings.defaultCaption.trim()

      val (igRes, fbRes) =
        supervisorScope {
          val igTask =
            if (needIgCall) {
              async {
                apiClient.publishInstagramWithUrl(
                  settings = settings,
                  secureUrl = secureUrl,
                  target = target,
                  captionOverride = effectiveCaption,
                  onProgress = { step ->
                    setProgressAsync(workDataOf(KEY_PROGRESS_STEP to step))
                  },
                  onProfileResolved = { profile ->
                    tokenStore.updateVerifiedProfile(
                      userId = profile.userId,
                      username = profile.username,
                      accountType = profile.accountType,
                    )
                  },
                )
              }
            } else {
              null
            }

          val fbTask =
            if (needFbCall) {
              async {
                setProgressAsync(workDataOf(KEY_PROGRESS_STEP to "Publishing to Facebook Page"))
                apiClient.publishPhotoToFacebookPageWithUrl(
                  pageId = settings.facebookPageId,
                  pageAccessToken = settings.facebookPageAccessToken,
                  imageUrl = secureUrl,
                  caption = effectiveCaption,
                  graphApiVersion = settings.graphApiVersion,
                )
              }
            } else {
              null
            }

          igTask?.await() to fbTask?.await()
        }

      var igSucceeded = checkpoint.igDone
      var igMediaId = checkpoint.igMediaId
      var igUsername = checkpoint.igUsername.ifBlank { settings.verifiedUsername.ifBlank { settings.instagramUserId } }
      var igErrMsg: String? = igPrecheckFailure?.message ?: igMissingMsg
      var igRawErr: String? = igPrecheckFailure?.rawDetail
      var igAuthExpired =
        igPrecheckFailure?.code == InstagramErrorCode.TOKEN_EXPIRED ||
          igPrecheckFailure?.code == InstagramErrorCode.INVALID_TOKEN
      var igMissingCfg =
        igMissingMsg != null || igPrecheckFailure?.code == InstagramErrorCode.MISSING_INSTAGRAM_CONFIG
      var igRetryable = false

      when (igRes) {
        is InstagramApiResult.Success -> {
          val updated = igRes.data.updatedSettings
          if (updated.instagramAccessToken != settings.instagramAccessToken ||
            updated.tokenExpiresAtEpochMs != settings.tokenExpiresAtEpochMs
          ) {
            tokenStore.updateRefreshedToken(
              newToken = updated.instagramAccessToken,
              addedAtEpochMs = updated.tokenAddedAtEpochMs,
              expiresAtEpochMs = updated.tokenExpiresAtEpochMs,
            )
          }
          igSucceeded = true
          igMediaId = igRes.data.mediaId
          igUsername = updated.verifiedUsername.ifBlank { updated.instagramUserId }
          igErrMsg = null
          igRawErr = null
          igAuthExpired = false
          igMissingCfg = false
          checkpoint = checkpoint.copy(igDone = true, igMediaId = igMediaId, igUsername = igUsername)
        }
        is InstagramApiResult.Failure -> {
          igSucceeded = false
          igErrMsg = igRes.message
          igRawErr = igRes.rawDetail
          igAuthExpired =
            igRes.code == InstagramErrorCode.TOKEN_EXPIRED ||
              igRes.code == InstagramErrorCode.INVALID_TOKEN
          if (igAuthExpired) {
            tokenStore.updateInstagramTokenValidation(
              isValid = false,
              expiresAtEpochMs = igRes.expiresAtEpochMs,
              neverExpires = false,
              expiryVerified = igRes.expiresAtEpochMs != null,
              tokenKind = igRes.tokenKind.orEmpty(),
              errorMessage = igRes.message,
            )
          }
          igMissingCfg =
            igRes.code == InstagramErrorCode.MISSING_INSTAGRAM_CONFIG ||
              igRes.code == InstagramErrorCode.MISSING_CLOUDINARY_CONFIG
          igRetryable =
            (igRes.code == InstagramErrorCode.NETWORK_ERROR || igRes.code == InstagramErrorCode.RATE_LIMIT) &&
              runAttemptCount < MAX_AUTO_RETRIES
        }
        null -> Unit
      }

      var fbSucceeded = checkpoint.fbDone
      var fbPostId = checkpoint.fbPostId
      var fbPostUrl = checkpoint.fbPostUrl
      val fbPageName = settings.verifiedFacebookPageName.ifBlank { settings.facebookPageId }
      var fbErrMsg: String? = fbPrecheckFailure?.message ?: fbMissingMsg
      var fbRawErr: String? = fbPrecheckFailure?.rawDetail
      var fbAuthExpired =
        fbPrecheckFailure?.code == InstagramErrorCode.TOKEN_EXPIRED ||
          fbPrecheckFailure?.code == InstagramErrorCode.INVALID_TOKEN
      var fbMissingCfg =
        fbMissingMsg != null || fbPrecheckFailure?.code == InstagramErrorCode.MISSING_INSTAGRAM_CONFIG
      var fbRetryable = false

      when (fbRes) {
        is InstagramApiResult.Success -> {
          if (!fbRes.data.resolvedPageAccessToken.isNullOrBlank()) {
            tokenStore.updateVerifiedFacebookPage(
              pageId = settings.facebookPageId,
              pageName = fbPageName,
              resolvedPageAccessToken = fbRes.data.resolvedPageAccessToken,
            )
          }
          fbSucceeded = true
          fbPostId = fbRes.data.postId
          fbPostUrl = fbRes.data.postUrl
          fbErrMsg = null
          fbRawErr = null
          fbAuthExpired = false
          fbMissingCfg = false
          checkpoint =
            checkpoint.copy(
              fbDone = true,
              fbPostId = fbPostId,
              fbPostUrl = fbPostUrl,
              fbPageName = fbPageName,
            )
        }
        is InstagramApiResult.Failure -> {
          fbSucceeded = false
          fbErrMsg = fbRes.message
          fbRawErr = fbRes.rawDetail
          fbAuthExpired =
            fbRes.code == InstagramErrorCode.TOKEN_EXPIRED ||
              fbRes.code == InstagramErrorCode.INVALID_TOKEN
          if (fbAuthExpired) {
            tokenStore.updateFacebookTokenValidation(
              isValid = false,
              expiresAtEpochMs = fbRes.expiresAtEpochMs,
              neverExpires = false,
              expiryVerified = fbRes.expiresAtEpochMs != null,
              tokenKind = fbRes.tokenKind.orEmpty(),
              errorMessage = fbRes.message,
            )
          }
          fbMissingCfg =
            fbRes.code == InstagramErrorCode.MISSING_INSTAGRAM_CONFIG ||
              fbRes.code == InstagramErrorCode.MISSING_CLOUDINARY_CONFIG
          fbRetryable =
            (fbRes.code == InstagramErrorCode.NETWORK_ERROR || fbRes.code == InstagramErrorCode.RATE_LIMIT) &&
              runAttemptCount < MAX_AUTO_RETRIES
        }
        null -> Unit
      }

      if (igRetryable || fbRetryable) {
        saveCheckpoint(checkpointFile, checkpoint)
        return Result.retry()
      }

      deleteCheckpoint(checkpointFile)

      val notifLines = mutableListOf<String>()
      if (publishIg) {
        if (igSucceeded) notifLines += "Instagram: Published to @$igUsername"
        else notifLines += "Instagram failed: ${igErrMsg ?: "error"}"
      }
      if (publishFb) {
        if (fbSucceeded) notifLines += "Facebook: Published to $fbPageName"
        else notifLines += "Facebook failed: ${fbErrMsg ?: "error"}"
      }
      val anySuccess = (publishIg && igSucceeded) || (publishFb && fbSucceeded)
      val anyFailure = (publishIg && !igSucceeded) || (publishFb && !fbSucceeded)
      val notifTitle =
        when {
          anySuccess && !anyFailure -> "Published successfully"
          anySuccess && anyFailure -> "Partial social publish"
          else -> "Social publish failed"
        }
      postNotification(title = notifTitle, body = notifLines.joinToString("\n"))

      val outData =
        workDataOf(
          KEY_TARGET to target.name,
          KEY_IG_REQUESTED to publishIg,
          KEY_IG_SUCCEEDED to igSucceeded,
          KEY_MEDIA_ID to igMediaId,
          KEY_USERNAME to igUsername,
          KEY_IG_ERROR to igErrMsg,
          KEY_IG_RAW_ERROR to igRawErr,
          KEY_IG_AUTH_EXPIRED to igAuthExpired,
          KEY_IG_MISSING_CONFIG to igMissingCfg,
          KEY_FB_REQUESTED to publishFb,
          KEY_FB_SUCCEEDED to fbSucceeded,
          KEY_FB_POST_ID to fbPostId,
          KEY_FB_POST_URL to fbPostUrl,
          KEY_FB_PAGE_NAME to fbPageName,
          KEY_FB_ERROR to fbErrMsg,
          KEY_FB_RAW_ERROR to fbRawErr,
          KEY_FB_AUTH_EXPIRED to fbAuthExpired,
          KEY_FB_MISSING_CONFIG to fbMissingCfg,
        )

      if (anySuccess) Result.success(outData) else Result.failure(outData)
    } finally {
      if (preparedCopy != null) {
        runCatching { preparedCopy.delete() }
      }
    }
  }

  private fun postNotification(title: String, body: String) {
    ensureNotificationChannel(applicationContext)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      val granted =
        ContextCompat.checkSelfPermission(
          applicationContext,
          Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
      if (!granted) return
    }
    val notification =
      NotificationCompat.Builder(applicationContext, CHANNEL_ID)
        .setSmallIcon(R.mipmap.ic_launcher)
        .setContentTitle(title)
        .setContentText(body)
        .setStyle(NotificationCompat.BigTextStyle().bigText(body))
        .setPriority(NotificationCompat.PRIORITY_DEFAULT)
        .setAutoCancel(true)
        .build()
    runCatching {
      NotificationManagerCompat.from(applicationContext).notify(NOTIFICATION_ID, notification)
    }
  }

  private fun checkpointFileFor(cacheDir: File, imagePath: String, target: InstagramShareTarget): File =
    File(cacheDir, "publish_checkpoint_${imagePath.hashCode()}_${target.name}.json")

  private fun loadCheckpoint(file: File): PublishCheckpoint {
    if (!file.exists() || !file.isFile) return PublishCheckpoint()
    if (System.currentTimeMillis() - file.lastModified() > 2L * 60L * 60L * 1000L) {
      runCatching { file.delete() }
      return PublishCheckpoint()
    }
    return runCatching {
      val obj = JSONObject(file.readText())
      PublishCheckpoint(
        cloudinaryUrl = obj.optString("cloudinaryUrl", ""),
        igDone = obj.optBoolean("igDone", false),
        igMediaId = obj.optString("igMediaId", ""),
        igUsername = obj.optString("igUsername", ""),
        fbDone = obj.optBoolean("fbDone", false),
        fbPostId = obj.optString("fbPostId", ""),
        fbPostUrl = obj.optString("fbPostUrl", ""),
        fbPageName = obj.optString("fbPageName", ""),
      )
    }.getOrDefault(PublishCheckpoint())
  }

  private fun saveCheckpoint(file: File, cp: PublishCheckpoint) {
    runCatching {
      val obj =
        JSONObject().apply {
          put("cloudinaryUrl", cp.cloudinaryUrl)
          put("igDone", cp.igDone)
          put("igMediaId", cp.igMediaId)
          put("igUsername", cp.igUsername)
          put("fbDone", cp.fbDone)
          put("fbPostId", cp.fbPostId)
          put("fbPostUrl", cp.fbPostUrl)
          put("fbPageName", cp.fbPageName)
        }
      file.writeText(obj.toString())
    }
  }

  private fun deleteCheckpoint(file: File) {
    runCatching { file.delete() }
  }

  companion object {
    @Volatile internal var testApiClientOverride: InstagramGraphApiClient? = null

    const val CHANNEL_ID = "mindprint_instagram_publish"
    private const val NOTIFICATION_ID = 4102
    private const val MAX_AUTO_RETRIES = 2

    const val KEY_IMAGE_PATH = "image_path"
    const val KEY_TARGET = "target"
    const val KEY_CAPTION_OVERRIDE = "caption_override"
    const val KEY_PUBLISH_INSTAGRAM = "publish_instagram"
    const val KEY_PUBLISH_FACEBOOK = "publish_facebook"
    const val KEY_PROGRESS_STEP = "progress_step"

    const val KEY_IG_REQUESTED = "ig_requested"
    const val KEY_IG_SUCCEEDED = "ig_succeeded"
    const val KEY_MEDIA_ID = "media_id"
    const val KEY_USERNAME = "username"
    const val KEY_IG_ERROR = "error_message"
    const val KEY_IG_RAW_ERROR = "ig_raw_error"
    const val KEY_IG_AUTH_EXPIRED = "auth_expired"
    const val KEY_IG_MISSING_CONFIG = "missing_config"

    const val KEY_FB_REQUESTED = "fb_requested"
    const val KEY_FB_SUCCEEDED = "fb_succeeded"
    const val KEY_FB_POST_ID = "fb_post_id"
    const val KEY_FB_POST_URL = "fb_post_url"
    const val KEY_FB_PAGE_NAME = "fb_page_name"
    const val KEY_FB_ERROR = "fb_error_message"
    const val KEY_FB_RAW_ERROR = "fb_raw_error"
    const val KEY_FB_AUTH_EXPIRED = "fb_auth_expired"
    const val KEY_FB_MISSING_CONFIG = "fb_missing_config"

    fun buildWorkRequest(
      imagePath: String,
      target: InstagramShareTarget,
      publishInstagram: Boolean = true,
      publishFacebook: Boolean = false,
      captionOverride: String? = null,
    ): OneTimeWorkRequest {
      val data: Data =
        workDataOf(
          KEY_IMAGE_PATH to imagePath,
          KEY_TARGET to target.name,
          KEY_PUBLISH_INSTAGRAM to publishInstagram,
          KEY_PUBLISH_FACEBOOK to publishFacebook,
          KEY_CAPTION_OVERRIDE to captionOverride,
        )
      val constraints =
        Constraints.Builder()
          .setRequiredNetworkType(NetworkType.CONNECTED)
          .build()
      return OneTimeWorkRequestBuilder<InstagramPublishWorker>()
        .setInputData(data)
        .setConstraints(constraints)
        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15L, TimeUnit.SECONDS)
        .build()
    }

    fun ensureNotificationChannel(context: Context) {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val existing = manager.getNotificationChannel(CHANNEL_ID)
        if (existing == null) {
          val channel =
            NotificationChannel(
              CHANNEL_ID,
              "Social Publishing",
              NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
              description = "Status notifications for background Instagram and Facebook Page uploads"
            }
          manager.createNotificationChannel(channel)
        }
      }
    }
  }
}
