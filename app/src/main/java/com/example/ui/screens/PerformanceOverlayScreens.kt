package com.example.ui.screens

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.example.R
import com.example.instagram.FacebookPublishState
import com.example.instagram.InstagramPublishState
import com.example.model.GalleryPhoto
import com.example.model.PipelineTimings
import com.example.model.ProcessingProgressStage
import com.example.ui.theme.ChampagneGold
import com.example.ui.theme.MindPrintPurple
import com.example.ui.theme.MindPrintPurpleBorder
import com.example.ui.theme.MindPrintPurpleBright
import com.example.ui.theme.MutedText
import com.example.ui.theme.ObsidianBg
import com.example.ui.theme.ObsidianBorder
import com.example.ui.theme.ObsidianCard
import com.example.ui.theme.ObsidianSurface
import com.example.ui.theme.SilverText
import java.io.File
import kotlinx.coroutines.delay

@Composable
fun AfterUnlockBackgroundScreen(
  afterUnlockBackgroundPath: String?,
  fallbackLockBackgroundPath: String?,
  onTap: () -> Unit,
  onBackToHome: () -> Unit,
) {
  BackHandler { onBackToHome() }

  val resolvedPath =
    when {
      afterUnlockBackgroundPath != null && File(afterUnlockBackgroundPath).exists() ->
        afterUnlockBackgroundPath
      fallbackLockBackgroundPath != null && File(fallbackLockBackgroundPath).exists() ->
        fallbackLockBackgroundPath
      else -> null
    }

  Box(
    modifier =
      Modifier
        .fillMaxSize()
        .background(Color.Black)
        .pointerInput(resolvedPath) {
          detectTapGestures(onTap = { onTap() })
        }
        .testTag("after_unlock_background_screen"),
  ) {
    if (resolvedPath != null) {
      AsyncImage(
        model = File(resolvedPath),
        contentDescription = "After unlock background",
        contentScale = ContentScale.Crop,
        modifier = Modifier.fillMaxSize(),
      )
    } else {
      Image(
        painter = painterResource(id = R.drawable.img_default_wallpaper),
        contentDescription = "After unlock background",
        contentScale = ContentScale.Crop,
        modifier = Modifier.fillMaxSize(),
      )
    }
  }
}

@Composable
fun DetectingCardScreen(
  progressStage: ProcessingProgressStage,
  subtitle: String = "",
  onCancel: () -> Unit,
) {
  BackHandler { onCancel() }

  val title =
    when (progressStage) {
      ProcessingProgressStage.DETECTING -> stringResource(R.string.detecting_card_title)
      ProcessingProgressStage.REPLACING -> stringResource(R.string.stage_replacing_title)
      ProcessingProgressStage.FINISHING -> stringResource(R.string.stage_finishing_title)
    }

  Box(
    modifier = Modifier.fillMaxSize().background(ObsidianBg).testTag("detecting_card_screen"),
    contentAlignment = Alignment.Center,
  ) {
    Column(
      horizontalAlignment = Alignment.CenterHorizontally,
      modifier = Modifier.padding(32.dp),
    ) {
      CircularProgressIndicator(
        color = ChampagneGold,
        strokeWidth = 3.dp,
        modifier = Modifier.size(44.dp),
      )
      Spacer(modifier = Modifier.height(20.dp))
      Text(
        text = title,
        style = MaterialTheme.typography.titleMedium,
        color = SilverText,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.testTag("processing_stage_label"),
      )
      if (subtitle.isNotBlank()) {
        Spacer(modifier = Modifier.height(6.dp))
        Text(
          text = subtitle,
          style = MaterialTheme.typography.bodyMedium,
          color = MutedText,
          textAlign = TextAlign.Center,
        )
      }
      Spacer(modifier = Modifier.height(14.dp))
      Row(
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        for (step in ProcessingProgressStage.entries) {
          val active = step == progressStage
          val completed = step.ordinal < progressStage.ordinal
          Surface(
            shape = RoundedCornerShape(50),
            color =
              when {
                active -> ChampagneGold.copy(alpha = 0.22f)
                completed -> Color(0xFF22C55E).copy(alpha = 0.16f)
                else -> ObsidianCard
              },
            border =
              BorderStroke(
                width = 1.dp,
                color =
                  when {
                    active -> ChampagneGold
                    completed -> Color(0xFF22C55E).copy(alpha = 0.65f)
                    else -> ObsidianBorder
                  },
              ),
          ) {
            Text(
              text = step.label,
              fontSize = 11.sp,
              fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
              color =
                when {
                  active -> ChampagneGold
                  completed -> Color(0xFF22C55E)
                  else -> MutedText
                },
              modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            )
          }
        }
      }
    }
  }
}

@Composable
fun DetectionFailedScreen(
  message: String,
  statusMessage: String? = null,
  onClearStatus: () -> Unit = {},
  onLongPressDebug: () -> Unit = {},
  onShareDebugPack: () -> Unit = {},
  onRetake: () -> Unit,
  onBackToHome: () -> Unit,
) {
  BackHandler { onRetake() }

  var showHiddenDebugShare by remember { mutableStateOf(false) }

  LaunchedEffect(statusMessage) {
    if (statusMessage != null) {
      delay(3000)
      onClearStatus()
    }
  }

  Box(
    modifier =
      Modifier
        .fillMaxSize()
        .background(ObsidianBg)
        .pointerInput(Unit) {
          detectTapGestures(
            onLongPress = {
              showHiddenDebugShare = !showHiddenDebugShare
              onLongPressDebug()
            },
          )
        }
        .padding(24.dp)
        .testTag("detection_failed_screen"),
    contentAlignment = Alignment.Center,
  ) {
    Surface(
      shape = RoundedCornerShape(24.dp),
      color = ObsidianCard,
      border = BorderStroke(1.dp, ObsidianBorder),
      modifier = Modifier.widthIn(max = 420.dp).fillMaxWidth(),
    ) {
      Column(
        modifier = Modifier.padding(26.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
      ) {
        Icon(
          imageVector = Icons.Rounded.ErrorOutline,
          contentDescription = null,
          tint = Color(0xFFEF4444),
          modifier = Modifier.size(46.dp),
        )
        Spacer(modifier = Modifier.height(14.dp))
        Text(
          text = stringResource(R.string.detection_failed_title),
          style = MaterialTheme.typography.titleLarge,
          color = SilverText,
          textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
          text = message,
          style = MaterialTheme.typography.bodyMedium,
          color = MutedText,
          textAlign = TextAlign.Center,
          modifier = Modifier.testTag("detection_failed_message"),
        )
        Spacer(modifier = Modifier.height(24.dp))
        Button(
          onClick = onRetake,
          colors =
            ButtonDefaults.buttonColors(
              containerColor = ChampagneGold,
              contentColor = ObsidianBg,
            ),
          shape = RoundedCornerShape(14.dp),
          modifier = Modifier.fillMaxWidth().height(52.dp).testTag("detection_failed_retake_button"),
        ) {
          Icon(
            imageVector = Icons.Rounded.CameraAlt,
            contentDescription = null,
            modifier = Modifier.size(20.dp),
          )
          Spacer(modifier = Modifier.width(8.dp))
          Text(
            text = stringResource(R.string.action_retake),
            fontWeight = FontWeight.SemiBold,
          )
        }
        Spacer(modifier = Modifier.height(10.dp))
        OutlinedButton(
          onClick = onBackToHome,
          border = BorderStroke(1.dp, Color.Transparent),
          modifier = Modifier.fillMaxWidth().height(48.dp).testTag("detection_failed_home_button"),
        ) {
          Text(text = "Home", color = MutedText)
        }
        if (showHiddenDebugShare) {
          Spacer(modifier = Modifier.height(8.dp))
          OutlinedButton(
            onClick = onShareDebugPack,
            border = BorderStroke(1.dp, ChampagneGold.copy(alpha = 0.45f)),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth().height(48.dp).testTag("share_debug_pack_button"),
          ) {
            Icon(
              imageVector = Icons.Rounded.Share,
              contentDescription = stringResource(R.string.share_debug_pack),
              tint = ChampagneGold,
              modifier = Modifier.size(16.dp),
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
              text = stringResource(R.string.share_debug_pack),
              color = ChampagneGold,
              fontSize = 12.sp,
            )
          }
        }
      }
    }

    if (statusMessage != null) {
      Surface(
        shape = RoundedCornerShape(50),
        color = ObsidianCard.copy(alpha = 0.94f),
        border = BorderStroke(1.dp, ChampagneGold.copy(alpha = 0.5f)),
        modifier =
          Modifier
            .align(Alignment.BottomCenter)
            .navigationBarsPadding()
            .padding(bottom = 24.dp)
            .testTag("detection_failed_debug_status"),
      ) {
        Text(
          text = statusMessage,
          color = SilverText,
          fontSize = 12.sp,
          modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
      }
    }
  }
}

/**
 * Displays the clean silent captured photo with zero UI clutter while waiting for hardware
 * Volume Down to enter blackout mode.
 */
@Composable
fun ArmedPhotoScreen(
  captureBitmap: Bitmap,
  onBackToHome: () -> Unit,
) {
  BackHandler { onBackToHome() }

  val imageBitmap = remember(captureBitmap) { captureBitmap.asImageBitmap() }

  Box(
    modifier = Modifier.fillMaxSize().background(Color.Black).testTag("armed_photo_screen"),
    contentAlignment = Alignment.Center,
  ) {
    Image(
      bitmap = imageBitmap,
      contentDescription = "Captured photo",
      contentScale = ContentScale.Crop,
      modifier = Modifier.fillMaxSize(),
    )
  }
}

@Composable
fun ResultScreen(
  photo: GalleryPhoto,
  timings: PipelineTimings?,
  statusMessage: String?,
  onlineModeEnabled: Boolean = false,
  postToFacebookPage: Boolean = false,
  instagramConfigured: Boolean = false,
  facebookConfigured: Boolean = false,
  instagramPublishState: InstagramPublishState = InstagramPublishState.Idle,
  facebookPublishState: FacebookPublishState = FacebookPublishState.Idle,
  onClearStatus: () -> Unit,
  onPublishToInstagram: (GalleryPhoto) -> Unit = {},
  onReconnect: () -> Unit = {},
  onOpenFacebookPostUrl: (String) -> Unit = {},
  onShareToInstagramFeed: (GalleryPhoto) -> Unit = {},
  onShareToInstagramStory: (GalleryPhoto) -> Unit = {},
  onShareToFacebook: (GalleryPhoto) -> Unit = {},
  onSaveAndShare: (GalleryPhoto) -> Unit,
  onExportDebugImages: () -> Unit = {},
  onShareDebugPack: () -> Unit = {},
  onRetake: () -> Unit,
  onOpenGallery: () -> Unit,
  onBackToHome: () -> Unit,
) {
  BackHandler { onBackToHome() }

  LaunchedEffect(statusMessage) {
    if (statusMessage != null) {
      delay(2400)
      onClearStatus()
    }
  }

  var scale by remember(photo.id) { mutableFloatStateOf(1f) }
  var offset by remember(photo.id) { mutableStateOf(Offset.Zero) }
  var showControls by remember(photo.id) { mutableStateOf(true) }
  var showHiddenDebugShare by remember(photo.id) { mutableStateOf(false) }
  val hasOriginal =
    remember(photo.id, photo.originalFilePath) {
      val path = photo.originalFilePath
      path != null && File(path).let { it.exists() && it.length() > 0L }
    }
  var showOriginal by remember(photo.id) { mutableStateOf(false) }
  val displayedFile =
    if (showOriginal && hasOriginal) File(photo.originalFilePath!!) else File(photo.filePath)

  Box(
    modifier =
      Modifier
        .fillMaxSize()
        .background(Color.Black)
        .testTag("result_screen"),
  ) {
    // Full-screen zoomable generated/original photo (single-tap toggles controls)
    Box(
      modifier =
        Modifier
          .fillMaxSize()
          .pointerInput(photo.id) {
            detectTapGestures(
              onTap = { showControls = !showControls },
              onDoubleTap = {
                if (scale > 1.2f) {
                  scale = 1f
                  offset = Offset.Zero
                } else {
                  scale = 2.4f
                }
              },
              onLongPress = {
                showHiddenDebugShare = !showHiddenDebugShare
                onExportDebugImages()
              },
            )
          }
          .pointerInput(photo.id) {
            detectTransformGestures { _, pan, zoom, _ ->
              val next = (scale * zoom).coerceIn(1f, 4f)
              scale = next
              offset = if (next > 1.02f) offset + pan else Offset.Zero
            }
          },
      contentAlignment = Alignment.Center,
    ) {
      AsyncImage(
        model = displayedFile,
        contentDescription =
          if (showOriginal && hasOriginal) "Original captured photo"
          else "Generated trick photo",
        contentScale = ContentScale.Fit,
        modifier =
          Modifier
            .fillMaxSize()
            .graphicsLayer {
              scaleX = scale
              scaleY = scale
              translationX = offset.x
              translationY = offset.y
            },
      )
    }

    if (showControls) {
      // Minimal top bar for clean navigation back, Instagram status badge, or full Photos grid
      Row(
        modifier =
          Modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .padding(horizontal = 12.dp, vertical = 10.dp)
            .align(Alignment.TopCenter),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Surface(shape = CircleShape, color = Color.Black.copy(alpha = 0.56f)) {
          IconButton(
            onClick = onBackToHome,
            modifier = Modifier.size(48.dp).testTag("result_back_button"),
          ) {
            Icon(
              imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
              contentDescription = "Back to home",
              tint = Color.White,
            )
          }
        }

        // Independent Instagram + Facebook Page status pills
        Column(
          horizontalAlignment = Alignment.CenterHorizontally,
          verticalArrangement = Arrangement.spacedBy(4.dp),
          modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
        ) {
          when (instagramPublishState) {
            is InstagramPublishState.Publishing -> {
              Surface(
                shape = RoundedCornerShape(50),
                color = ObsidianCard.copy(alpha = 0.88f),
                border = BorderStroke(1.dp, ChampagneGold.copy(alpha = 0.6f)),
                modifier = Modifier.testTag("result_ig_status_pill"),
              ) {
                Row(
                  modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                  verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                  CircularProgressIndicator(
                    color = ChampagneGold,
                    strokeWidth = 2.dp,
                    modifier = Modifier.size(12.dp),
                  )
                  Text(
                    text = "IG · ${instagramPublishState.stepLabel}",
                    color = SilverText,
                    fontSize = 11.sp,
                    maxLines = 1,
                  )
                }
              }
            }
            is InstagramPublishState.Published -> {
              Surface(
                shape = RoundedCornerShape(50),
                color = ObsidianCard.copy(alpha = 0.88f),
                border = BorderStroke(1.dp, Color(0xFF22C55E)),
                modifier = Modifier.testTag("result_ig_status_pill"),
              ) {
                val igLabel =
                  if (instagramPublishState.username.isNotBlank()) "@${instagramPublishState.username}"
                  else "Published"
                Text(
                  text = "IG Published · $igLabel",
                  color = Color(0xFF22C55E),
                  fontSize = 11.sp,
                  fontWeight = FontWeight.SemiBold,
                  maxLines = 1,
                  modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                )
              }
            }
            is InstagramPublishState.Failed -> {
              Surface(
                shape = RoundedCornerShape(50),
                color = ObsidianCard.copy(alpha = 0.90f),
                border = BorderStroke(1.dp, Color(0xFFEF4444).copy(alpha = 0.8f)),
                modifier = Modifier.testTag("result_ig_status_pill"),
              ) {
                Text(
                  text = "IG: ${instagramPublishState.message}",
                  color = Color(0xFFFCA5A5),
                  fontSize = 11.sp,
                  maxLines = 1,
                  modifier = Modifier.widthIn(max = 220.dp).padding(horizontal = 10.dp, vertical = 5.dp),
                )
              }
            }
            is InstagramPublishState.Idle -> Unit
          }

          when (facebookPublishState) {
            is FacebookPublishState.Publishing -> {
              Surface(
                shape = RoundedCornerShape(50),
                color = ObsidianCard.copy(alpha = 0.88f),
                border = BorderStroke(1.dp, Color(0xFF3B82F6).copy(alpha = 0.7f)),
                modifier = Modifier.testTag("result_fb_status_pill"),
              ) {
                Row(
                  modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                  verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                  CircularProgressIndicator(
                    color = Color(0xFF3B82F6),
                    strokeWidth = 2.dp,
                    modifier = Modifier.size(12.dp),
                  )
                  Text(
                    text = "FB · ${facebookPublishState.stepLabel}",
                    color = SilverText,
                    fontSize = 11.sp,
                    maxLines = 1,
                  )
                }
              }
            }
            is FacebookPublishState.Published -> {
              Surface(
                shape = RoundedCornerShape(50),
                color = ObsidianCard.copy(alpha = 0.88f),
                border = BorderStroke(1.dp, Color(0xFF3B82F6)),
                modifier =
                  Modifier
                    .clickable(enabled = facebookPublishState.postUrl.isNotBlank()) {
                      onOpenFacebookPostUrl(facebookPublishState.postUrl)
                    }
                    .testTag("result_fb_status_pill"),
              ) {
                val pageLabel = facebookPublishState.pageName.ifBlank { "Page" }
                Text(
                  text = "FB Published · $pageLabel ↗",
                  color = Color(0xFF93C5FD),
                  fontSize = 11.sp,
                  fontWeight = FontWeight.SemiBold,
                  maxLines = 1,
                  modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                )
              }
            }
            is FacebookPublishState.Failed -> {
              Surface(
                shape = RoundedCornerShape(50),
                color = ObsidianCard.copy(alpha = 0.90f),
                border = BorderStroke(1.dp, Color(0xFFEF4444).copy(alpha = 0.8f)),
                modifier = Modifier.testTag("result_fb_status_pill"),
              ) {
                Text(
                  text = "FB: ${facebookPublishState.message}",
                  color = Color(0xFFFCA5A5),
                  fontSize = 11.sp,
                  maxLines = 1,
                  modifier = Modifier.widthIn(max = 220.dp).padding(horizontal = 10.dp, vertical = 5.dp),
                )
              }
            }
            is FacebookPublishState.Idle -> Unit
          }

          if (instagramPublishState is InstagramPublishState.Idle &&
            facebookPublishState is FacebookPublishState.Idle &&
            !(onlineModeEnabled || postToFacebookPage) &&
            (instagramConfigured || facebookConfigured)
          ) {
            OutlinedButton(
              onClick = { onPublishToInstagram(photo) },
              border = BorderStroke(1.dp, Color(0xFF22C55E).copy(alpha = 0.7f)),
              shape = RoundedCornerShape(50),
              modifier = Modifier.height(48.dp).testTag("result_publish_instagram_button"),
            ) {
              Text(
                text = stringResource(R.string.action_publish_now),
                color = Color(0xFF22C55E),
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
              )
            }
          }
        }

        Surface(shape = CircleShape, color = Color.Black.copy(alpha = 0.56f)) {
          IconButton(
            onClick = onOpenGallery,
            modifier = Modifier.size(48.dp).testTag("result_gallery_button"),
          ) {
            Icon(
              imageVector = Icons.Rounded.PhotoLibrary,
              contentDescription = "Open photos gallery",
              tint = Color.White,
            )
          }
        }
      }
    }

    if (statusMessage != null) {
      Surface(
        shape = RoundedCornerShape(50),
        color = ObsidianCard.copy(alpha = 0.92f),
        border = BorderStroke(1.dp, ChampagneGold.copy(alpha = 0.45f)),
        modifier =
          Modifier
            .align(Alignment.BottomCenter)
            .navigationBarsPadding()
            .padding(bottom = if (showControls) 168.dp else 24.dp),
      ) {
        Text(
          text = statusMessage,
          color = SilverText,
          fontSize = 13.sp,
          modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
      }
    }

    if (showControls) {
      // Bottom Result Bar: timings strip + manual fallback share strip (Feed / Story / Facebook) + primary row
      Surface(
        color = ObsidianSurface.copy(alpha = 0.92f),
        border = BorderStroke(1.dp, ObsidianBorder),
        modifier = Modifier.fillMaxWidth().align(Alignment.BottomCenter),
      ) {
        Column(
          modifier =
            Modifier
              .fillMaxWidth()
              .navigationBarsPadding()
              .padding(horizontal = 16.dp, vertical = 10.dp),
          horizontalAlignment = Alignment.CenterHorizontally,
        ) {
          if (timings != null) {
            Text(
              text = timings.formatCompact(),
              color = MutedText.copy(alpha = 0.78f),
              fontSize = 10.sp,
              textAlign = TextAlign.Center,
              modifier =
                Modifier
                  .pointerInput(photo.id) {
                    detectTapGestures(
                      onLongPress = {
                        showHiddenDebugShare = !showHiddenDebugShare
                        onExportDebugImages()
                      },
                    )
                  }
                  .padding(bottom = 6.dp)
                  .testTag("result_timings_text"),
            )
          }

          if (showHiddenDebugShare) {
            OutlinedButton(
              onClick = onShareDebugPack,
              border = BorderStroke(1.dp, ChampagneGold.copy(alpha = 0.45f)),
              shape = RoundedCornerShape(10.dp),
              modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp).height(48.dp).testTag("result_share_debug_pack_button"),
            ) {
              Icon(
                imageVector = Icons.Rounded.Share,
                contentDescription = stringResource(R.string.share_debug_pack),
                tint = ChampagneGold,
                modifier = Modifier.size(16.dp),
              )
              Spacer(modifier = Modifier.width(6.dp))
              Text(
                text = stringResource(R.string.share_debug_pack),
                color = ChampagneGold,
                fontSize = 12.sp,
              )
            }
          }

          if (hasOriginal) {
            Row(
              modifier =
                Modifier
                  .fillMaxWidth()
                  .padding(bottom = 8.dp)
                  .testTag("result_compare_toggle"),
              horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
              OutlinedButton(
                onClick = { showOriginal = false },
                border =
                  BorderStroke(
                    1.dp,
                    if (!showOriginal) MindPrintPurpleBright else ObsidianBorder,
                  ),
                colors =
                  ButtonDefaults.outlinedButtonColors(
                    containerColor =
                      if (!showOriginal) MindPrintPurple.copy(alpha = 0.24f) else ObsidianCard,
                  ),
                shape = RoundedCornerShape(12.dp),
                modifier =
                  Modifier
                    .weight(1f)
                    .height(48.dp)
                    .testTag("result_compare_generated_button"),
              ) {
                Text(
                  text = stringResource(R.string.action_view_generated),
                  color = if (!showOriginal) MindPrintPurpleBright else MutedText,
                  fontSize = 12.sp,
                  fontWeight = FontWeight.SemiBold,
                )
              }

              OutlinedButton(
                onClick = { showOriginal = true },
                border =
                  BorderStroke(
                    1.dp,
                    if (showOriginal) ChampagneGold else ObsidianBorder,
                  ),
                colors =
                  ButtonDefaults.outlinedButtonColors(
                    containerColor =
                      if (showOriginal) ChampagneGold.copy(alpha = 0.20f) else ObsidianCard,
                  ),
                shape = RoundedCornerShape(12.dp),
                modifier =
                  Modifier
                    .weight(1f)
                    .height(48.dp)
                    .testTag("result_compare_original_button"),
              ) {
                Text(
                  text = stringResource(R.string.action_view_original),
                  color = if (showOriginal) ChampagneGold else MutedText,
                  fontSize = 12.sp,
                  fontWeight = FontWeight.SemiBold,
                )
              }
            }
          }

          // Fallback manual intent share buttons (Feed, Story, Facebook) always available
          Row(
            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            OutlinedButton(
              onClick = { onShareToInstagramFeed(photo) },
              border = BorderStroke(1.dp, ChampagneGold.copy(alpha = 0.55f)),
              shape = RoundedCornerShape(12.dp),
              modifier = Modifier.weight(1f).height(48.dp).testTag("result_share_ig_feed_button"),
            ) {
              Text(
                text = stringResource(R.string.action_share_feed_short),
                color = ChampagneGold,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
              )
            }

            OutlinedButton(
              onClick = { onShareToInstagramStory(photo) },
              border = BorderStroke(1.dp, ChampagneGold.copy(alpha = 0.55f)),
              shape = RoundedCornerShape(12.dp),
              modifier = Modifier.weight(1f).height(48.dp).testTag("result_share_ig_story_button"),
            ) {
              Text(
                text = stringResource(R.string.action_share_story_short),
                color = ChampagneGold,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
              )
            }

            OutlinedButton(
              onClick = { onShareToFacebook(photo) },
              border = BorderStroke(1.dp, Color(0xFF3B82F6).copy(alpha = 0.65f)),
              shape = RoundedCornerShape(12.dp),
              modifier = Modifier.weight(1f).height(48.dp).testTag("result_share_facebook_button"),
            ) {
              Text(
                text = stringResource(R.string.action_share_facebook_short),
                color = Color(0xFF93C5FD),
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
              )
            }
          }

          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            OutlinedButton(
              onClick = onRetake,
              border = BorderStroke(1.dp, ObsidianBorder),
              shape = RoundedCornerShape(14.dp),
              modifier = Modifier.weight(0.95f).height(52.dp).testTag("result_retake_button"),
            ) {
              Icon(
                imageVector = Icons.Rounded.CameraAlt,
                contentDescription = null,
                tint = SilverText,
                modifier = Modifier.size(17.dp),
              )
              Spacer(modifier = Modifier.width(4.dp))
              Text(
                text = stringResource(R.string.action_retake),
                color = SilverText,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
              )
            }

            val showAutoPublishAction =
              onlineModeEnabled ||
                postToFacebookPage ||
                instagramPublishState is InstagramPublishState.Failed ||
                facebookPublishState is FacebookPublishState.Failed
            if (showAutoPublishAction) {
              val isBusy =
                instagramPublishState is InstagramPublishState.Publishing ||
                  facebookPublishState is FacebookPublishState.Publishing
              val hasAuthExpired =
                (instagramPublishState as? InstagramPublishState.Failed)?.authExpired == true ||
                  (facebookPublishState as? FacebookPublishState.Failed)?.authExpired == true
              val isRetry =
                instagramPublishState is InstagramPublishState.Failed ||
                  facebookPublishState is FacebookPublishState.Failed
              if (hasAuthExpired && !isBusy) {
                OutlinedButton(
                  onClick = onReconnect,
                  border = BorderStroke(1.dp, Color(0xFFEF4444).copy(alpha = 0.85f)),
                  shape = RoundedCornerShape(14.dp),
                  modifier = Modifier.weight(1.05f).height(52.dp).testTag("result_reconnect_button"),
                ) {
                  Text(
                    text = stringResource(R.string.action_reconnect),
                    color = Color(0xFFFCA5A5),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                  )
                }
              } else {
                OutlinedButton(
                  onClick = { onPublishToInstagram(photo) },
                  enabled = !isBusy,
                  border = BorderStroke(1.dp, Color(0xFF22C55E).copy(alpha = 0.7f)),
                  shape = RoundedCornerShape(14.dp),
                  modifier = Modifier.weight(1.05f).height(52.dp).testTag("result_publish_instagram_button"),
                ) {
                  Text(
                    text =
                      if (isRetry) stringResource(R.string.action_retry_instagram)
                      else stringResource(R.string.action_publish_now),
                    color = Color(0xFF22C55E),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                  )
                }
              }
            }

            Button(
              onClick = { onSaveAndShare(photo) },
              colors =
                ButtonDefaults.buttonColors(
                  containerColor = ChampagneGold,
                  contentColor = ObsidianBg,
                ),
              shape = RoundedCornerShape(14.dp),
              modifier = Modifier.weight(1.1f).height(52.dp).testTag("result_save_share_button"),
            ) {
              Icon(
                imageVector = Icons.Rounded.Share,
                contentDescription = null,
                modifier = Modifier.size(17.dp),
              )
              Spacer(modifier = Modifier.width(4.dp))
              Text(
                text = stringResource(R.string.action_save_share),
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
              )
            }
          }
        }
      }
    }
  }
}
