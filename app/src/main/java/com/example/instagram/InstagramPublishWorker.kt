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

class InstagramPublishWorker(
  appContext: Context,
  workerParams: WorkerParameters,
) : CoroutineWorker(appContext, workerParams) {

  override suspend fun doWork(): Result {
    val imagePath = inputData.getString(KEY_IMAGE_PATH).orEmpty()
    val targetName = inputData.getString(KEY_TARGET) ?: InstagramShareTarget.FEED.name
    val target = runCatching { InstagramShareTarget.valueOf(targetName) }.getOrDefault(InstagramShareTarget.FEED)
    val captionOverride = inputData.getString(KEY_CAPTION_OVERRIDE)

    val sourceFile = File(imagePath)
    if (!sourceFile.exists() || !sourceFile.isFile || sourceFile.length() == 0L) {
      val msg = "Photo file missing for Instagram upload"
      postNotification(title = "Instagram publish failed", body = msg)
      return Result.failure(workDataOf(KEY_ERROR_MESSAGE to msg))
    }

    val tokenStore = SecureInstagramTokenStore(applicationContext)
    val settings = tokenStore.getSettings()
    if (!settings.hasInstagramCredentials) {
      val msg = "Enter Instagram User ID and Access Token in Options"
      postNotification(title = "Instagram not configured", body = msg)
      return Result.failure(
        workDataOf(KEY_ERROR_MESSAGE to msg, KEY_MISSING_CONFIG to true),
      )
    }
    if (!settings.hasCloudinaryCredentials) {
      val msg = "Enter Cloudinary Cloud Name and Unsigned Preset in Options"
      postNotification(title = "Cloudinary not configured", body = msg)
      return Result.failure(
        workDataOf(KEY_ERROR_MESSAGE to msg, KEY_MISSING_CONFIG to true),
      )
    }

    val preparedCopy =
      InstagramImagePreparer.prepareUploadCopy(
        sourceFile = sourceFile,
        cacheDir = applicationContext.cacheDir,
        target = target,
      )
    if (preparedCopy == null) {
      val msg = "Could not prepare JPEG upload copy under 8 MB"
      postNotification(title = "Instagram publish failed", body = msg)
      return Result.failure(workDataOf(KEY_ERROR_MESSAGE to msg))
    }

    val apiClient = InstagramGraphApiClient()
    return try {
      setProgress(workDataOf(KEY_PROGRESS_STEP to "Preparing upload"))
      val res =
        apiClient.publishImage(
          settings = settings,
          preparedUploadFile = preparedCopy,
          target = target,
          captionOverride = captionOverride,
          onProgress = { step ->
            setProgressAsync(workDataOf(KEY_PROGRESS_STEP to step))
          },
        )

      when (res) {
        is InstagramApiResult.Success -> {
          val updated = res.data.updatedSettings
          if (updated.instagramAccessToken != settings.instagramAccessToken ||
            updated.tokenExpiresAtEpochMs != settings.tokenExpiresAtEpochMs
          ) {
            tokenStore.updateRefreshedToken(
              newToken = updated.instagramAccessToken,
              addedAtEpochMs = updated.tokenAddedAtEpochMs,
              expiresAtEpochMs = updated.tokenExpiresAtEpochMs,
            )
          }
          val uname = updated.verifiedUsername.ifBlank { updated.instagramUserId }
          val targetLabel = if (target == InstagramShareTarget.STORY) "Story" else "Feed"
          postNotification(
            title = "Published to Instagram ($targetLabel)",
            body = "Posted successfully to @$uname",
          )
          Result.success(
            workDataOf(
              KEY_MEDIA_ID to res.data.mediaId,
              KEY_USERNAME to uname,
              KEY_TARGET to target.name,
            ),
          )
        }

        is InstagramApiResult.Failure -> {
          val retryable =
            (res.code == InstagramErrorCode.NETWORK_ERROR || res.code == InstagramErrorCode.RATE_LIMIT) &&
              runAttemptCount < MAX_AUTO_RETRIES
          if (retryable) {
            Result.retry()
          } else {
            postNotification(
              title = "Instagram publish failed",
              body = res.message,
            )
            Result.failure(
              workDataOf(
                KEY_ERROR_MESSAGE to res.message,
                KEY_AUTH_EXPIRED to (
                  res.code == InstagramErrorCode.TOKEN_EXPIRED ||
                    res.code == InstagramErrorCode.MISSING_PERMISSIONS
                  ),
                KEY_MISSING_CONFIG to (
                  res.code == InstagramErrorCode.MISSING_INSTAGRAM_CONFIG ||
                    res.code == InstagramErrorCode.MISSING_CLOUDINARY_CONFIG
                  ),
              ),
            )
          }
        }
      }
    } finally {
      runCatching { preparedCopy.delete() }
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

  companion object {
    const val CHANNEL_ID = "mindprint_instagram_publish"
    private const val NOTIFICATION_ID = 4102
    private const val MAX_AUTO_RETRIES = 2

    const val KEY_IMAGE_PATH = "image_path"
    const val KEY_TARGET = "target"
    const val KEY_CAPTION_OVERRIDE = "caption_override"
    const val KEY_PROGRESS_STEP = "progress_step"
    const val KEY_MEDIA_ID = "media_id"
    const val KEY_USERNAME = "username"
    const val KEY_ERROR_MESSAGE = "error_message"
    const val KEY_AUTH_EXPIRED = "auth_expired"
    const val KEY_MISSING_CONFIG = "missing_config"

    fun buildWorkRequest(
      imagePath: String,
      target: InstagramShareTarget,
      captionOverride: String? = null,
    ): OneTimeWorkRequest {
      val data: Data =
        workDataOf(
          KEY_IMAGE_PATH to imagePath,
          KEY_TARGET to target.name,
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
              "Instagram Publishing",
              NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
              description = "Status notifications for background Instagram uploads"
            }
          manager.createNotificationChannel(channel)
        }
      }
    }
  }
}
