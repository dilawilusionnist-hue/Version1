package com.example.ui.screens

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.AddPhotoAlternate
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.SaveAlt
import androidx.compose.material.icons.rounded.Wallpaper
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.example.R
import com.example.data.InstagramShareTarget
import com.example.instagram.InstagramAuthSession
import com.example.model.GalleryPhoto
import com.example.ui.theme.ChampagneGold
import com.example.ui.theme.CrimsonSuit
import com.example.ui.theme.MutedText
import com.example.ui.theme.ObsidianBg
import com.example.ui.theme.ObsidianBorder
import com.example.ui.theme.ObsidianCard
import com.example.ui.theme.ObsidianCardElevated
import com.example.ui.theme.SilverText
import java.io.File

@Composable
fun OptionsScreen(
  lockBackgroundPath: String?,
  afterUnlockBackgroundPath: String? = null,
  galleryPhotos: List<GalleryPhoto>,
  lastPerformancePhotoId: String?,
  autoCaptureEnabled: Boolean,
  autoSaveToGallery: Boolean,
  onlineModeEnabled: Boolean = false,
  instagramShareTarget: InstagramShareTarget = InstagramShareTarget.FEED,
  instagramProfileLink: String = "",
  instagramSession: InstagramAuthSession? = null,
  instagramAuthInProgress: Boolean = false,
  isInstagramOAuthConfigured: Boolean = false,
  isInstagramImageHostConfigured: Boolean = false,
  statusBanner: String?,
  onClearStatusBanner: () -> Unit,
  onPickLockBackground: (android.net.Uri) -> Unit,
  onResetLockBackground: () -> Unit,
  onPickAfterUnlockBackground: (android.net.Uri) -> Unit = {},
  onResetAfterUnlockBackground: () -> Unit = {},
  onAddGalleryPhotos: (List<android.net.Uri>) -> Unit,
  onOpenGallery: () -> Unit,
  onToggleAutoCapture: (Boolean) -> Unit,
  onToggleAutoSaveToGallery: (Boolean) -> Unit,
  onToggleOnlineMode: (Boolean) -> Unit = {},
  onSelectInstagramTarget: (InstagramShareTarget) -> Unit = {},
  onUpdateInstagramProfileLink: (String) -> Unit = {},
  onConnectInstagram: () -> Unit = {},
  onDisconnectInstagram: () -> Unit = {},
  onOpenInstagramProfile: (String) -> Unit = {},
  onResetLastPerformancePhoto: () -> Unit,
  onBack: () -> Unit,
) {
  BackHandler { onBack() }

  val snackbarHostState = remember { SnackbarHostState() }
  LaunchedEffect(statusBanner) {
    if (statusBanner != null) {
      snackbarHostState.showSnackbar(statusBanner)
      onClearStatusBanner()
    }
  }

  val lockBgPicker =
    rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
      if (uri != null) onPickLockBackground(uri)
    }

  val afterUnlockBgPicker =
    rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
      if (uri != null) onPickAfterUnlockBackground(uri)
    }

  val galleryMultiPicker =
    rememberLauncherForActivityResult(
      ActivityResultContracts.PickMultipleVisualMedia(maxItems = 25),
    ) { uris ->
      if (uris.isNotEmpty()) onAddGalleryPhotos(uris)
    }

  var igLinkDraft by remember(instagramProfileLink) { mutableStateOf(instagramProfileLink) }

  var showSecretGuide by remember { mutableStateOf(false) }

  Box(
    modifier =
      Modifier
        .fillMaxSize()
        .background(ObsidianBg)
        .statusBarsPadding()
        .navigationBarsPadding(),
  ) {
    Column(modifier = Modifier.fillMaxSize()) {
      // Top Header
      Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        IconButton(
          onClick = onBack,
          modifier = Modifier.size(48.dp).testTag("options_back_button"),
        ) {
          Icon(
            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
            contentDescription = "Back",
            tint = SilverText,
          )
        }
        Spacer(modifier = Modifier.width(6.dp))
        Text(
          text = stringResource(R.string.options_title),
          style = MaterialTheme.typography.headlineMedium,
          color = SilverText,
        )
      }

      Column(
        modifier =
          Modifier
            .weight(1f)
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
      ) {
        Column(
          modifier = Modifier.widthIn(max = 600.dp).fillMaxWidth(),
          verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
          // 1. Unlock screen background image & After unlock background image
          Surface(
            shape = RoundedCornerShape(22.dp),
            color = ObsidianCard,
            border = BorderStroke(1.dp, ObsidianBorder),
          ) {
            Column(
              modifier = Modifier.fillMaxWidth().padding(18.dp),
              horizontalAlignment = Alignment.CenterHorizontally,
            ) {
              Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                  imageVector = Icons.Rounded.Wallpaper,
                  contentDescription = null,
                  tint = ChampagneGold,
                  modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                  text = stringResource(R.string.option_lock_bg_title),
                  style = MaterialTheme.typography.titleMedium,
                  color = SilverText,
                )
              }
              Spacer(modifier = Modifier.height(6.dp))
              Text(
                text = stringResource(R.string.option_lock_bg_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MutedText,
              )
              Spacer(modifier = Modifier.height(12.dp))
              Box(
                modifier =
                  Modifier
                    .size(width = 128.dp, height = 90.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .border(1.dp, ObsidianBorder, RoundedCornerShape(12.dp)),
                contentAlignment = Alignment.TopCenter,
              ) {
                if (lockBackgroundPath != null && File(lockBackgroundPath).exists()) {
                  AsyncImage(
                    model = File(lockBackgroundPath),
                    contentDescription = "Unlock screen preview",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                  )
                } else {
                  Image(
                    painter = painterResource(id = R.drawable.img_default_wallpaper),
                    contentDescription = "Default unlock wallpaper preview",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                  )
                }
                Text(
                  text = "12:00",
                  fontSize = 11.sp,
                  fontWeight = FontWeight.Light,
                  color = Color.White,
                  modifier = Modifier.padding(top = 10.dp),
                )
              }
              Spacer(modifier = Modifier.height(8.dp))
              Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
              ) {
                TextButton(
                  onClick = {
                    lockBgPicker.launch(
                      PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                    )
                  },
                  modifier = Modifier.height(48.dp).testTag("options_change_wallpaper_button"),
                ) {
                  Text(
                    text = stringResource(R.string.action_change),
                    color = ChampagneGold,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.sp,
                  )
                }
                if (lockBackgroundPath != null) {
                  TextButton(
                    onClick = onResetLockBackground,
                    modifier = Modifier.height(48.dp),
                  ) {
                    Text("Default", color = MutedText)
                  }
                }
              }

              Spacer(modifier = Modifier.height(10.dp))
              HorizontalDivider(color = ObsidianBorder.copy(alpha = 0.65f))
              Spacer(modifier = Modifier.height(14.dp))

              Text(
                text = stringResource(R.string.option_after_unlock_bg_title),
                style = MaterialTheme.typography.titleMedium,
                color = SilverText,
              )
              Spacer(modifier = Modifier.height(4.dp))
              Text(
                text = stringResource(R.string.option_after_unlock_bg_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MutedText,
              )
              Spacer(modifier = Modifier.height(12.dp))
              val afterPreviewPath =
                when {
                  afterUnlockBackgroundPath != null && File(afterUnlockBackgroundPath).exists() ->
                    afterUnlockBackgroundPath
                  lockBackgroundPath != null && File(lockBackgroundPath).exists() ->
                    lockBackgroundPath
                  else -> null
                }
              Box(
                modifier =
                  Modifier
                    .size(width = 92.dp, height = 160.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .border(1.dp, ObsidianBorder, RoundedCornerShape(12.dp)),
                contentAlignment = Alignment.Center,
              ) {
                if (afterPreviewPath != null) {
                  AsyncImage(
                    model = File(afterPreviewPath),
                    contentDescription = "After unlock background preview",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                  )
                } else {
                  Image(
                    painter = painterResource(id = R.drawable.img_default_wallpaper),
                    contentDescription = "Default after unlock preview",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                  )
                }
              }
              Spacer(modifier = Modifier.height(8.dp))
              Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
              ) {
                TextButton(
                  onClick = {
                    afterUnlockBgPicker.launch(
                      PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                    )
                  },
                  modifier = Modifier.height(48.dp).testTag("options_change_after_unlock_button"),
                ) {
                  Text(
                    text = stringResource(R.string.action_change),
                    color = ChampagneGold,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.sp,
                  )
                }
                if (afterUnlockBackgroundPath != null) {
                  TextButton(
                    onClick = onResetAfterUnlockBackground,
                    modifier = Modifier.height(48.dp),
                  ) {
                    Text("Default", color = MutedText)
                  }
                }
              }
            }
          }

          // 2. Add Pictures to App Gallery
          Surface(
            shape = RoundedCornerShape(22.dp),
            color = ObsidianCard,
            border = BorderStroke(1.dp, ObsidianBorder),
          ) {
            Column(modifier = Modifier.fillMaxWidth().padding(18.dp)) {
              Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
              ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                  Icon(
                    imageVector = Icons.Rounded.PhotoLibrary,
                    contentDescription = null,
                    tint = ChampagneGold,
                    modifier = Modifier.size(20.dp),
                  )
                  Spacer(modifier = Modifier.width(8.dp))
                  Text(
                    text = stringResource(R.string.option_add_gallery_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = SilverText,
                  )
                }
                Surface(
                  shape = RoundedCornerShape(50),
                  color = ObsidianCardElevated,
                ) {
                  Text(
                    text = "${galleryPhotos.size} photos",
                    style = MaterialTheme.typography.labelSmall,
                    color = MutedText,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                  )
                }
              }

              Spacer(modifier = Modifier.height(6.dp))
              Text(
                text = stringResource(R.string.option_add_gallery_desc),
                style = MaterialTheme.typography.bodyMedium,
                color = MutedText,
              )

              if (galleryPhotos.isNotEmpty()) {
                Spacer(modifier = Modifier.height(12.dp))
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                  items(galleryPhotos.take(8), key = { it.id }) { photo ->
                    AsyncImage(
                      model = File(photo.filePath),
                      contentDescription = "Gallery thumbnail",
                      contentScale = ContentScale.Crop,
                      modifier =
                        Modifier
                          .size(58.dp)
                          .clip(RoundedCornerShape(10.dp))
                          .border(1.dp, ObsidianBorder, RoundedCornerShape(10.dp)),
                    )
                  }
                }
              }

              Spacer(modifier = Modifier.height(14.dp))
              Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
              ) {
                Button(
                  onClick = {
                    galleryMultiPicker.launch(
                      PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                    )
                  },
                  colors =
                    ButtonDefaults.buttonColors(
                      containerColor = ObsidianCardElevated,
                      contentColor = SilverText,
                    ),
                  border = BorderStroke(1.dp, ChampagneGold.copy(alpha = 0.45f)),
                  modifier = Modifier.weight(1f).height(48.dp).testTag("options_add_gallery_button"),
                ) {
                  Icon(
                    imageVector = Icons.Rounded.AddPhotoAlternate,
                    contentDescription = null,
                    tint = ChampagneGold,
                    modifier = Modifier.size(18.dp),
                  )
                  Spacer(modifier = Modifier.width(6.dp))
                  Text("Add Pictures")
                }

                OutlinedButton(
                  onClick = onOpenGallery,
                  border = BorderStroke(1.dp, ObsidianBorder),
                  modifier = Modifier.height(48.dp).testTag("options_view_gallery_button"),
                ) {
                  Text("View Gallery", color = SilverText)
                }
              }
            }
          }

          // 2b. Auto Capture, Auto-Save & Official Instagram Auto-Publish
          Surface(
            shape = RoundedCornerShape(22.dp),
            color = ObsidianCard,
            border = BorderStroke(1.dp, ObsidianBorder),
          ) {
            Column(modifier = Modifier.fillMaxWidth().padding(18.dp)) {
              Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
              ) {
                Row(
                  modifier = Modifier.weight(1f).padding(end = 12.dp),
                  verticalAlignment = Alignment.CenterVertically,
                ) {
                  Icon(
                    imageVector = Icons.Rounded.AutoAwesome,
                    contentDescription = null,
                    tint = ChampagneGold,
                    modifier = Modifier.size(20.dp),
                  )
                  Spacer(modifier = Modifier.width(10.dp))
                  Column {
                    Text(
                      text = stringResource(R.string.option_auto_capture_title),
                      style = MaterialTheme.typography.titleMedium,
                      color = SilverText,
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                      text = stringResource(R.string.option_auto_capture_desc),
                      style = MaterialTheme.typography.bodySmall,
                      color = MutedText,
                    )
                  }
                }
                Switch(
                  checked = autoCaptureEnabled,
                  onCheckedChange = onToggleAutoCapture,
                  colors =
                    SwitchDefaults.colors(
                      checkedThumbColor = ObsidianBg,
                      checkedTrackColor = ChampagneGold,
                      uncheckedThumbColor = SilverText,
                      uncheckedTrackColor = ObsidianCardElevated,
                      uncheckedBorderColor = ObsidianBorder,
                    ),
                  modifier = Modifier.testTag("options_auto_capture_switch"),
                )
              }

              Spacer(modifier = Modifier.height(14.dp))
              HorizontalDivider(color = ObsidianBorder.copy(alpha = 0.6f))
              Spacer(modifier = Modifier.height(14.dp))

              Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
              ) {
                Row(
                  modifier = Modifier.weight(1f).padding(end = 12.dp),
                  verticalAlignment = Alignment.CenterVertically,
                ) {
                  Icon(
                    imageVector = Icons.Rounded.SaveAlt,
                    contentDescription = null,
                    tint = ChampagneGold,
                    modifier = Modifier.size(20.dp),
                  )
                  Spacer(modifier = Modifier.width(10.dp))
                  Column {
                    Text(
                      text = stringResource(R.string.option_auto_save_title),
                      style = MaterialTheme.typography.titleMedium,
                      color = SilverText,
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                      text = stringResource(R.string.option_auto_save_desc),
                      style = MaterialTheme.typography.bodySmall,
                      color = MutedText,
                    )
                  }
                }
                Switch(
                  checked = autoSaveToGallery,
                  onCheckedChange = onToggleAutoSaveToGallery,
                  colors =
                    SwitchDefaults.colors(
                      checkedThumbColor = ObsidianBg,
                      checkedTrackColor = ChampagneGold,
                      uncheckedThumbColor = SilverText,
                      uncheckedTrackColor = ObsidianCardElevated,
                      uncheckedBorderColor = ObsidianBorder,
                    ),
                  modifier = Modifier.testTag("options_auto_save_switch"),
                )
              }

              Spacer(modifier = Modifier.height(14.dp))
              HorizontalDivider(color = ObsidianBorder.copy(alpha = 0.6f))
              Spacer(modifier = Modifier.height(14.dp))

              Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
              ) {
                Row(
                  modifier = Modifier.weight(1f).padding(end = 12.dp),
                  verticalAlignment = Alignment.CenterVertically,
                ) {
                  Icon(
                    imageVector = Icons.Rounded.Public,
                    contentDescription = null,
                    tint = if (onlineModeEnabled) Color(0xFF22C55E) else ChampagneGold,
                    modifier = Modifier.size(20.dp),
                  )
                  Spacer(modifier = Modifier.width(10.dp))
                  Column {
                    Text(
                      text = stringResource(R.string.option_online_mode_title),
                      style = MaterialTheme.typography.titleMedium,
                      color = SilverText,
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                      text = stringResource(R.string.option_online_mode_desc),
                      style = MaterialTheme.typography.bodySmall,
                      color = MutedText,
                    )
                  }
                }
                Switch(
                  checked = onlineModeEnabled,
                  onCheckedChange = onToggleOnlineMode,
                  colors =
                    SwitchDefaults.colors(
                      checkedThumbColor = ObsidianBg,
                      checkedTrackColor = Color(0xFF22C55E),
                      uncheckedThumbColor = SilverText,
                      uncheckedTrackColor = ObsidianCardElevated,
                      uncheckedBorderColor = ObsidianBorder,
                    ),
                  modifier = Modifier.testTag("options_online_mode_switch"),
                )
              }

              // Real Instagram OAuth Account Status & Controls
              val isConnected = instagramSession != null && !instagramSession.isExpired()
              val isExpired = instagramSession != null && instagramSession.isExpired()
              val statusColor =
                when {
                  isConnected -> Color(0xFF22C55E)
                  isExpired -> CrimsonSuit
                  else -> MutedText
                }

              Surface(
                shape = RoundedCornerShape(14.dp),
                color = ObsidianCardElevated,
                border =
                  BorderStroke(
                    1.dp,
                    if (isConnected) Color(0xFF22C55E).copy(alpha = 0.55f) else ObsidianBorder,
                  ),
                modifier = Modifier.fillMaxWidth().padding(top = 14.dp),
              ) {
                Column(modifier = Modifier.padding(14.dp)) {
                  Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                      imageVector = if (isConnected) Icons.Rounded.CheckCircle else Icons.Rounded.Public,
                      contentDescription = "Instagram account status",
                      tint = statusColor,
                      modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                      text =
                        when {
                          isConnected ->
                            stringResource(
                              R.string.instagram_status_connected,
                              instagramSession.username.ifBlank { instagramSession.userId },
                              instagramSession.accountType.ifBlank { "Professional" },
                            )
                          isExpired -> stringResource(R.string.instagram_status_expired)
                          else -> stringResource(R.string.instagram_status_disconnected)
                        },
                      style = MaterialTheme.typography.bodySmall,
                      color = if (isConnected || isExpired) SilverText else MutedText,
                      fontWeight = if (isConnected) FontWeight.SemiBold else FontWeight.Normal,
                      modifier = Modifier.testTag("options_instagram_status_text"),
                    )
                  }

                  if (!isInstagramOAuthConfigured || !isInstagramImageHostConfigured) {
                    Spacer(modifier = Modifier.height(6.dp))
                    val missingParts = buildList {
                      if (!isInstagramOAuthConfigured) add("INSTAGRAM_APP_ID / INSTAGRAM_APP_SECRET")
                      if (!isInstagramImageHostConfigured) add("Cloudinary or ImgBB image host")
                    }
                    Text(
                      text = "Setup needed in Secrets: ${missingParts.joinToString(" + ")}",
                      style = MaterialTheme.typography.labelSmall,
                      color = ChampagneGold.copy(alpha = 0.9f),
                    )
                  }

                  Spacer(modifier = Modifier.height(10.dp))

                  Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                  ) {
                    Button(
                      onClick = onConnectInstagram,
                      enabled = !instagramAuthInProgress,
                      colors =
                        ButtonDefaults.buttonColors(
                          containerColor = ChampagneGold,
                          contentColor = ObsidianBg,
                        ),
                      shape = RoundedCornerShape(12.dp),
                      modifier =
                        Modifier
                          .weight(1f)
                          .height(48.dp)
                          .testTag("options_instagram_oauth_button"),
                    ) {
                      if (instagramAuthInProgress) {
                        CircularProgressIndicator(
                          color = ObsidianBg,
                          strokeWidth = 2.dp,
                          modifier = Modifier.size(18.dp),
                        )
                      } else {
                        Text(
                          text =
                            if (isConnected || isExpired) stringResource(R.string.option_instagram_reconnect)
                            else stringResource(R.string.option_instagram_connect),
                          fontWeight = FontWeight.SemiBold,
                        )
                      }
                    }

                    if (instagramSession != null) {
                      OutlinedButton(
                        onClick = onDisconnectInstagram,
                        border = BorderStroke(1.dp, CrimsonSuit.copy(alpha = 0.65f)),
                        shape = RoundedCornerShape(12.dp),
                        modifier =
                          Modifier
                            .height(48.dp)
                            .testTag("options_instagram_disconnect_button"),
                      ) {
                        Icon(
                          imageVector = Icons.Rounded.LinkOff,
                          contentDescription = stringResource(R.string.option_instagram_disconnect),
                          tint = CrimsonSuit,
                          modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                          text = stringResource(R.string.option_instagram_disconnect),
                          color = CrimsonSuit,
                        )
                      }
                    }
                  }
                }
              }

              Column(modifier = Modifier.fillMaxWidth().padding(top = 14.dp)) {
                Text(
                  text = stringResource(R.string.option_instagram_link_label),
                  style = MaterialTheme.typography.labelMedium,
                  color = ChampagneGold,
                )
                Spacer(modifier = Modifier.height(6.dp))
                Row(
                  modifier = Modifier.fillMaxWidth(),
                  verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                  OutlinedTextField(
                    value = igLinkDraft,
                    onValueChange = { updated ->
                      igLinkDraft = updated
                      onUpdateInstagramProfileLink(updated)
                    },
                    placeholder = {
                      Text(
                        text = stringResource(R.string.option_instagram_link_hint),
                        fontSize = 12.sp,
                        color = MutedText.copy(alpha = 0.7f),
                      )
                    },
                    leadingIcon = {
                      Icon(
                        imageVector = Icons.Rounded.Link,
                        contentDescription = null,
                        tint = ChampagneGold,
                        modifier = Modifier.size(18.dp),
                      )
                    },
                    singleLine = true,
                    colors =
                      OutlinedTextFieldDefaults.colors(
                        focusedTextColor = SilverText,
                        unfocusedTextColor = SilverText,
                        focusedBorderColor = ChampagneGold,
                        unfocusedBorderColor = ObsidianBorder,
                        focusedContainerColor = ObsidianCardElevated,
                        unfocusedContainerColor = ObsidianCardElevated,
                        cursorColor = ChampagneGold,
                      ),
                    shape = RoundedCornerShape(12.dp),
                    modifier =
                      Modifier
                        .weight(1f)
                        .testTag("options_instagram_link_input"),
                  )
                  OutlinedButton(
                    onClick = {
                      onUpdateInstagramProfileLink(igLinkDraft)
                      onOpenInstagramProfile(igLinkDraft)
                    },
                    border = BorderStroke(1.dp, ChampagneGold.copy(alpha = 0.6f)),
                    shape = RoundedCornerShape(12.dp),
                    modifier =
                      Modifier
                        .height(52.dp)
                        .testTag("options_instagram_connect_button"),
                  ) {
                    Icon(
                      imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                      contentDescription = stringResource(R.string.option_instagram_open_profile),
                      tint = ChampagneGold,
                      modifier = Modifier.size(17.dp),
                    )
                    Spacer(modifier = Modifier.width(5.dp))
                    Text(
                      text = stringResource(R.string.option_instagram_open_profile),
                      color = ChampagneGold,
                      fontWeight = FontWeight.SemiBold,
                      fontSize = 12.sp,
                    )
                  }
                }

                Spacer(modifier = Modifier.height(12.dp))

                Row(
                  modifier = Modifier.fillMaxWidth(),
                  horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                  listOf(
                    InstagramShareTarget.FEED to stringResource(R.string.instagram_target_feed),
                    InstagramShareTarget.STORY to stringResource(R.string.instagram_target_story),
                  ).forEach { (target, label) ->
                    val selected = instagramShareTarget == target
                    val shape = RoundedCornerShape(12.dp)
                    Surface(
                      shape = shape,
                      color =
                        if (selected) Color(0xFF22C55E).copy(alpha = 0.16f)
                        else ObsidianCardElevated,
                      border =
                        BorderStroke(
                          1.dp,
                          if (selected) Color(0xFF22C55E) else ObsidianBorder,
                        ),
                      modifier =
                        Modifier
                          .weight(1f)
                          .height(48.dp)
                          .clip(shape)
                          .clickable { onSelectInstagramTarget(target) }
                          .testTag(
                            if (target == InstagramShareTarget.FEED) "options_ig_target_feed"
                            else "options_ig_target_story",
                          ),
                    ) {
                      Box(contentAlignment = Alignment.Center) {
                        Text(
                          text = label,
                          color = if (selected) Color(0xFF22C55E) else SilverText,
                          style = MaterialTheme.typography.labelLarge,
                        )
                      }
                    }
                  }
                }
              }
            }
          }

          // 3. Reset & Delete Last Performance Photo
          Surface(
            shape = RoundedCornerShape(22.dp),
            color = ObsidianCard,
            border = BorderStroke(1.dp, ObsidianBorder),
          ) {
            Column(modifier = Modifier.fillMaxWidth().padding(18.dp)) {
              Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                  imageVector = Icons.Rounded.DeleteSweep,
                  contentDescription = null,
                  tint = CrimsonSuit,
                  modifier = Modifier.size(20.dp),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                  text = stringResource(R.string.option_reset_title),
                  style = MaterialTheme.typography.titleMedium,
                  color = SilverText,
                )
              }
              Spacer(modifier = Modifier.height(6.dp))
              Text(
                text = stringResource(R.string.option_reset_desc),
                style = MaterialTheme.typography.bodyMedium,
                color = MutedText,
              )
              Spacer(modifier = Modifier.height(14.dp))
              val hasLastPerf =
                lastPerformancePhotoId != null || galleryPhotos.any { it.isPerformancePhoto }
              OutlinedButton(
                onClick = onResetLastPerformancePhoto,
                enabled = hasLastPerf,
                border =
                  BorderStroke(
                    1.dp,
                    if (hasLastPerf) CrimsonSuit.copy(alpha = 0.65f) else ObsidianBorder,
                  ),
                modifier = Modifier.fillMaxWidth().height(48.dp).testTag("options_reset_last_photo"),
              ) {
                Text(
                  text =
                    if (hasLastPerf) "Delete Last Performance Photo"
                    else "No Performance Photo Saved",
                  color = if (hasLastPerf) CrimsonSuit else MutedText,
                )
              }
            }
          }

          // 4. Collapsible Secret Passcode & Stage Reference (hidden unless expanded)
          Surface(
            shape = RoundedCornerShape(22.dp),
            color = ObsidianCard,
            border = BorderStroke(1.dp, ObsidianBorder),
            modifier =
              Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(22.dp))
                .clickable { showSecretGuide = !showSecretGuide },
          ) {
            Column(modifier = Modifier.fillMaxWidth().padding(18.dp)) {
              Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
              ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                  Icon(
                    imageVector = Icons.Rounded.Key,
                    contentDescription = null,
                    tint = ChampagneGold,
                    modifier = Modifier.size(18.dp),
                  )
                  Spacer(modifier = Modifier.width(8.dp))
                  Text(
                    text = "Passcode & Stage Reference",
                    style = MaterialTheme.typography.titleMedium,
                    color = SilverText,
                  )
                }
                Icon(
                  imageVector =
                    if (showSecretGuide) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                  contentDescription = "Toggle guide",
                  tint = MutedText,
                )
              }

              AnimatedVisibility(visible = showSecretGuide) {
                Column(modifier = Modifier.padding(top = 12.dp)) {
                  Text(
                    text = "4-Digit PIN Encoding",
                    style = MaterialTheme.typography.labelLarge,
                    color = ChampagneGold,
                  )
                  Spacer(modifier = Modifier.height(6.dp))
                  Text(
                    text =
                      "• Special Card: 0000 = Joker\n" +
                        "• Digit 1 (Suit): 1 = ♠ Spades, 2 = ♥ Hearts, 3 = ♣ Clubs, 4 = ♦ Diamonds\n" +
                        "• Digit 2: Any digit 0–9 (ignored)\n" +
                        "• Digits 3–4 (Rank): 01 = Ace, 02–10 = 2–10, 11 = Jack, 12 = Queen, 13 = King\n" +
                        "• Examples: 0000 = Joker, 4708 = 8♦, 1201 = A♠, 2513 = K♥",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MutedText,
                  )
                  Spacer(modifier = Modifier.height(10.dp))
                  Text(
                    text = "Stage Flow",
                    style = MaterialTheme.typography.labelLarge,
                    color = ChampagneGold,
                  )
                  Spacer(modifier = Modifier.height(4.dp))
                  Text(
                    text =
                      "Align the blank white card inside the green zone & capture → press Volume Down to black out screen → tap black screen for lock screen → enter 4-digit card PIN → tap the unlock background to reveal.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MutedText,
                  )
                }
              }
            }
          }

          Spacer(modifier = Modifier.height(24.dp))
        }
      }
    }

    SnackbarHost(
      hostState = snackbarHostState,
      modifier = Modifier.align(Alignment.BottomCenter).padding(16.dp),
    )
  }
}
