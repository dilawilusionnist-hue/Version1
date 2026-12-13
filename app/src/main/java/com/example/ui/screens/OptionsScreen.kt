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
import androidx.compose.material.icons.automirrored.rounded.HelpOutline
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.AddPhotoAlternate
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.SaveAlt
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Vibration
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.Wallpaper
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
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
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import kotlin.math.roundToInt
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.example.R
import com.example.data.InstagramShareTarget
import com.example.instagram.InstagramConnectionTestResult
import com.example.instagram.InstagramGraphApiClient
import com.example.instagram.InstagramSettings
import com.example.instagram.InstagramTokenType
import com.example.instagram.sanitizeCredentialField
import com.example.instagram.sanitizeInstagramToken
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun OptionsScreen(
  lockBackgroundPath: String?,
  afterUnlockBackgroundPath: String? = null,
  galleryPhotos: List<GalleryPhoto>,
  lastPerformancePhotoId: String?,
  autoCaptureEnabled: Boolean,
  autoSaveToGallery: Boolean,
  onlineModeEnabled: Boolean = false,
  postToFacebookPage: Boolean = false,
  showHomeGuideIcon: Boolean = true,
  protectGuideWithPasscode: Boolean = false,
  instagramShareTarget: InstagramShareTarget = InstagramShareTarget.FEED,
  instagramProfileLink: String = "",
  instagramSettings: InstagramSettings = InstagramSettings(),
  instagramTestResult: InstagramConnectionTestResult = InstagramConnectionTestResult.Idle,
  cloudinaryTestResult: InstagramConnectionTestResult = InstagramConnectionTestResult.Idle,
  instagramSaveConfirmation: String? = null,
  facebookTestResult: InstagramConnectionTestResult = InstagramConnectionTestResult.Idle,
  facebookSaveConfirmation: String? = null,
  statusBanner: String?,
  onClearStatusBanner: () -> Unit,
  onOpenGuide: () -> Unit = {},
  onToggleShowHomeGuideIcon: (Boolean) -> Unit = {},
  onToggleProtectGuideWithPasscode: (Boolean) -> Unit = {},
  onPickLockBackground: (android.net.Uri) -> Unit,
  onResetLockBackground: () -> Unit,
  onPickAfterUnlockBackground: (android.net.Uri) -> Unit = {},
  onResetAfterUnlockBackground: () -> Unit = {},
  onAddGalleryPhotos: (List<android.net.Uri>) -> Unit,
  onOpenGallery: () -> Unit,
  onToggleAutoCapture: (Boolean) -> Unit,
  onToggleAutoSaveToGallery: (Boolean) -> Unit,
  onToggleOnlineMode: (Boolean) -> Unit = {},
  onTogglePostToFacebookPage: (Boolean) -> Unit = {},
  realismCueEnabled: Boolean = false,
  realismMinScore: Int = 95,
  onToggleRealismCue: (Boolean) -> Unit = {},
  onChangeRealismMinScore: (Int) -> Unit = {},
  onSaveInstagramSettings: (
    instagramUserId: String,
    instagramAccessToken: String,
    cloudinaryCloudName: String,
    cloudinaryUploadPreset: String,
    defaultCaption: String,
    explicitSave: Boolean,
  ) -> Unit = { _, _, _, _, _, _ -> },
  onSaveFacebookSettings: (
    facebookPageId: String,
    facebookPageAccessToken: String,
    explicitSave: Boolean,
  ) -> Unit = { _, _, _ -> },
  onTestInstagram: () -> Unit = {},
  onRefreshInstagramToken: () -> Unit = {},
  onValidateInstagramToken: () -> Unit = {},
  onSelectGraphApiVersion: (String) -> Unit = {},
  onTestFacebook: () -> Unit = {},
  onTestCloudinary: () -> Unit = {},
  onClearInstagramCredentials: () -> Unit = {},
  onSelectInstagramTarget: (InstagramShareTarget) -> Unit = {},
  onUpdateInstagramProfileLink: (String) -> Unit = {},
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

  val clipboard = LocalClipboardManager.current
  val uriHandler = LocalUriHandler.current

  var igUserIdDraft by remember { mutableStateOf(instagramSettings.instagramUserId) }
  var igTokenDraft by remember { mutableStateOf(instagramSettings.instagramAccessToken) }
  var cloudNameDraft by remember { mutableStateOf(instagramSettings.cloudinaryCloudName) }
  var cloudPresetDraft by remember { mutableStateOf(instagramSettings.cloudinaryUploadPreset) }
  var captionDraft by remember { mutableStateOf(instagramSettings.defaultCaption) }
  var tokenVisible by rememberSaveable { mutableStateOf(false) }

  var fbPageIdDraft by remember { mutableStateOf(instagramSettings.facebookPageId) }
  var fbTokenDraft by remember { mutableStateOf(instagramSettings.facebookPageAccessToken) }
  var fbTokenVisible by rememberSaveable { mutableStateOf(false) }
  var showClearConfirmDialog by rememberSaveable { mutableStateOf(false) }

  // Sync only when saved credentials change externally (clear, token refresh, or initial load)
  LaunchedEffect(instagramSettings) {
    if (sanitizeCredentialField(igUserIdDraft) != instagramSettings.instagramUserId) {
      igUserIdDraft = instagramSettings.instagramUserId
    }
    if (sanitizeInstagramToken(igTokenDraft) != instagramSettings.instagramAccessToken) {
      igTokenDraft = instagramSettings.instagramAccessToken
    }
    if (sanitizeCredentialField(cloudNameDraft) != instagramSettings.cloudinaryCloudName) {
      cloudNameDraft = instagramSettings.cloudinaryCloudName
    }
    if (sanitizeCredentialField(cloudPresetDraft) != instagramSettings.cloudinaryUploadPreset) {
      cloudPresetDraft = instagramSettings.cloudinaryUploadPreset
    }
    if (captionDraft.trim() != instagramSettings.defaultCaption) {
      captionDraft = instagramSettings.defaultCaption
    }
    if (sanitizeCredentialField(fbPageIdDraft) != instagramSettings.facebookPageId) {
      fbPageIdDraft = instagramSettings.facebookPageId
    }
    if (sanitizeInstagramToken(fbTokenDraft) != instagramSettings.facebookPageAccessToken) {
      fbTokenDraft = instagramSettings.facebookPageAccessToken
    }
  }

  var igLinkDraft by remember(instagramProfileLink) { mutableStateOf(instagramProfileLink) }
  var showSecretGuide by rememberSaveable { mutableStateOf(false) }

  val fieldColors =
    OutlinedTextFieldDefaults.colors(
      focusedTextColor = SilverText,
      unfocusedTextColor = SilverText,
      focusedBorderColor = ChampagneGold,
      unfocusedBorderColor = ObsidianBorder,
      focusedContainerColor = ObsidianCardElevated,
      unfocusedContainerColor = ObsidianCardElevated,
      cursorColor = ChampagneGold,
      focusedLabelColor = ChampagneGold,
      unfocusedLabelColor = MutedText,
    )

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
          // 0. Introduction / How to use guide (AT TOP of Settings)
          Surface(
            shape = RoundedCornerShape(22.dp),
            color = ObsidianCard,
            border = BorderStroke(1.dp, ChampagneGold.copy(alpha = 0.45f)),
          ) {
            Column(modifier = Modifier.fillMaxWidth().padding(18.dp)) {
              Button(
                onClick = onOpenGuide,
                colors =
                  ButtonDefaults.buttonColors(
                    containerColor = ChampagneGold,
                    contentColor = ObsidianBg,
                  ),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth().height(52.dp).testTag("options_guide_button"),
              ) {
                Icon(
                  imageVector = Icons.AutoMirrored.Rounded.HelpOutline,
                  contentDescription = null,
                  modifier = Modifier.size(20.dp),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                  text = stringResource(R.string.option_guide_button_title),
                  fontWeight = FontWeight.Bold,
                  fontSize = 15.sp,
                )
              }

              Spacer(modifier = Modifier.height(6.dp))
              Text(
                text = stringResource(R.string.option_guide_button_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MutedText,
              )

              Spacer(modifier = Modifier.height(14.dp))
              HorizontalDivider(color = ObsidianBorder.copy(alpha = 0.6f))
              Spacer(modifier = Modifier.height(12.dp))

              Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
              ) {
                Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                  Text(
                    text = stringResource(R.string.option_show_home_guide_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = SilverText,
                  )
                  Spacer(modifier = Modifier.height(2.dp))
                  Text(
                    text = stringResource(R.string.option_show_home_guide_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MutedText,
                  )
                }
                Switch(
                  checked = showHomeGuideIcon,
                  onCheckedChange = onToggleShowHomeGuideIcon,
                  colors =
                    SwitchDefaults.colors(
                      checkedThumbColor = ObsidianBg,
                      checkedTrackColor = ChampagneGold,
                      uncheckedThumbColor = SilverText,
                      uncheckedTrackColor = ObsidianCardElevated,
                      uncheckedBorderColor = ObsidianBorder,
                    ),
                  modifier = Modifier.testTag("options_show_home_guide_switch"),
                )
              }

              Spacer(modifier = Modifier.height(12.dp))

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
                    imageVector = Icons.Rounded.Lock,
                    contentDescription = null,
                    tint = ChampagneGold,
                    modifier = Modifier.size(18.dp),
                  )
                  Spacer(modifier = Modifier.width(8.dp))
                  Column {
                    Text(
                      text = stringResource(R.string.option_protect_guide_title),
                      style = MaterialTheme.typography.titleSmall,
                      color = SilverText,
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                      text = stringResource(R.string.option_protect_guide_desc),
                      style = MaterialTheme.typography.bodySmall,
                      color = MutedText,
                    )
                  }
                }
                Switch(
                  checked = protectGuideWithPasscode,
                  onCheckedChange = onToggleProtectGuideWithPasscode,
                  colors =
                    SwitchDefaults.colors(
                      checkedThumbColor = ObsidianBg,
                      checkedTrackColor = ChampagneGold,
                      uncheckedThumbColor = SilverText,
                      uncheckedTrackColor = ObsidianCardElevated,
                      uncheckedBorderColor = ObsidianBorder,
                    ),
                  modifier = Modifier.testTag("options_protect_guide_switch"),
                )
              }
            }
          }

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

          // 3. Camera Capture & Gallery Auto-Save toggles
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
                    imageVector = Icons.Rounded.Vibration,
                    contentDescription = null,
                    tint = ChampagneGold,
                    modifier = Modifier.size(20.dp),
                  )
                  Spacer(modifier = Modifier.width(10.dp))
                  Column {
                    Text(
                      text = stringResource(R.string.option_realism_cue_title),
                      style = MaterialTheme.typography.titleMedium,
                      color = SilverText,
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                      text = stringResource(R.string.option_realism_cue_desc),
                      style = MaterialTheme.typography.bodySmall,
                      color = MutedText,
                    )
                  }
                }
                Switch(
                  checked = realismCueEnabled,
                  onCheckedChange = onToggleRealismCue,
                  colors =
                    SwitchDefaults.colors(
                      checkedThumbColor = ObsidianBg,
                      checkedTrackColor = ChampagneGold,
                      uncheckedThumbColor = SilverText,
                      uncheckedTrackColor = ObsidianCardElevated,
                      uncheckedBorderColor = ObsidianBorder,
                    ),
                  modifier = Modifier.testTag("options_realism_cue_switch"),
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
                    imageVector = Icons.Rounded.Tune,
                    contentDescription = null,
                    tint = ChampagneGold,
                    modifier = Modifier.size(20.dp),
                  )
                  Spacer(modifier = Modifier.width(10.dp))
                  Column {
                    Text(
                      text = stringResource(R.string.option_realism_min_score_title),
                      style = MaterialTheme.typography.titleMedium,
                      color = SilverText,
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                      text = stringResource(R.string.option_realism_min_score_desc),
                      style = MaterialTheme.typography.bodySmall,
                      color = MutedText,
                    )
                  }
                }
                Surface(
                  shape = RoundedCornerShape(50),
                  color = ObsidianCardElevated,
                  border = BorderStroke(1.dp, ChampagneGold.copy(alpha = 0.45f)),
                ) {
                  Text(
                    text = "$realismMinScore",
                    color = ChampagneGold,
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.sp,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                  )
                }
              }

              Slider(
                value = realismMinScore.coerceIn(85, 100).toFloat(),
                onValueChange = { value -> onChangeRealismMinScore(value.roundToInt().coerceIn(85, 100)) },
                valueRange = 85f..100f,
                steps = 14,
                colors =
                  SliderDefaults.colors(
                    thumbColor = ChampagneGold,
                    activeTrackColor = ChampagneGold,
                    inactiveTrackColor = ObsidianCardElevated,
                  ),
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp).testTag("options_realism_min_score_slider"),
              )
            }
          }

          // 4. Instagram publishing (in-app EncryptedSharedPreferences settings + Test buttons)
          Surface(
            shape = RoundedCornerShape(22.dp),
            color = ObsidianCard,
            border = BorderStroke(1.dp, ObsidianBorder),
          ) {
            Column(modifier = Modifier.fillMaxWidth().padding(18.dp)) {
              val igExpired =
                instagramSettings.hasInstagramCredentials &&
                  (instagramSettings.isExpired() ||
                    (instagramTestResult as? InstagramConnectionTestResult.Failure)?.authExpired == true)
              val isConfigured = instagramSettings.isInstagramConfigured && !igExpired
              val isVerified = instagramSettings.verifiedUsername.isNotBlank() && isConfigured
              val green = Color(0xFF22C55E)

              Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
              ) {
                Text(
                  text = stringResource(R.string.option_instagram_section_title),
                  style = MaterialTheme.typography.titleMedium,
                  color = SilverText,
                )

                Surface(
                  shape = RoundedCornerShape(50),
                  color =
                    when {
                      igExpired -> CrimsonSuit.copy(alpha = 0.16f)
                      isVerified || isConfigured -> green.copy(alpha = 0.16f)
                      else -> ObsidianCardElevated
                    },
                  border =
                    BorderStroke(
                      1.dp,
                      when {
                        igExpired -> CrimsonSuit.copy(alpha = 0.7f)
                        isVerified || isConfigured -> green.copy(alpha = 0.7f)
                        else -> ObsidianBorder
                      },
                    ),
                  modifier = Modifier.testTag("options_instagram_status_chip"),
                ) {
                  Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                  ) {
                    Icon(
                      imageVector =
                        when {
                          igExpired -> Icons.Rounded.WarningAmber
                          isVerified || isConfigured -> Icons.Rounded.CheckCircle
                          else -> Icons.Rounded.Public
                        },
                      contentDescription = "Instagram configuration status",
                      tint =
                        when {
                          igExpired -> CrimsonSuit
                          isVerified || isConfigured -> green
                          else -> MutedText
                        },
                      modifier = Modifier.size(14.dp),
                    )
                    Spacer(modifier = Modifier.width(5.dp))
                    Text(
                      text =
                        when {
                          igExpired -> stringResource(R.string.chip_session_expired)
                          isVerified ->
                            stringResource(
                              R.string.instagram_chip_connected,
                              instagramSettings.verifiedUsername,
                            )
                          isConfigured && instagramSettings.instagramUserId.isNotBlank() ->
                            stringResource(
                              R.string.instagram_chip_connected,
                              instagramSettings.instagramUserId,
                            )
                          isConfigured ->
                            stringResource(
                              R.string.instagram_chip_connected,
                              "auto-id",
                            )
                          else -> stringResource(R.string.instagram_chip_not_configured)
                        },
                      fontSize = 11.sp,
                      fontWeight = FontWeight.SemiBold,
                      color =
                        when {
                          igExpired -> CrimsonSuit
                          isConfigured -> green
                          else -> MutedText
                        },
                    )
                  }
                }
              }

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
                    tint = if (onlineModeEnabled) green else ChampagneGold,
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
                      checkedTrackColor = green,
                      uncheckedThumbColor = SilverText,
                      uncheckedTrackColor = ObsidianCardElevated,
                      uncheckedBorderColor = ObsidianBorder,
                    ),
                  modifier = Modifier.testTag("options_online_mode_switch"),
                )
              }

              Spacer(modifier = Modifier.height(14.dp))

              fun persistDrafts(
                userId: String = igUserIdDraft,
                token: String = igTokenDraft,
                cloud: String = cloudNameDraft,
                preset: String = cloudPresetDraft,
                caption: String = captionDraft,
                explicitSave: Boolean = false,
              ) {
                onSaveInstagramSettings(userId, token, cloud, preset, caption, explicitSave)
              }

              OutlinedTextField(
                value = igUserIdDraft,
                onValueChange = { v ->
                  val cleanId = v.replace(Regex("[\\s\\u00A0\\r\\n]+"), "")
                  igUserIdDraft = cleanId
                  persistDrafts(userId = cleanId)
                },
                label = { Text(stringResource(R.string.option_ig_user_id_label), fontSize = 12.sp) },
                singleLine = true,
                colors = fieldColors,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().testTag("options_ig_user_id_input"),
              )

              Spacer(modifier = Modifier.height(10.dp))

              OutlinedTextField(
                value = igTokenDraft,
                onValueChange = { v ->
                  val cleaned = sanitizeInstagramToken(v)
                  igTokenDraft = cleaned
                  persistDrafts(token = cleaned)
                },
                label = { Text(stringResource(R.string.option_ig_access_token_label), fontSize = 12.sp) },
                singleLine = true,
                visualTransformation =
                  if (tokenVisible) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                  Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                      onClick = { tokenVisible = !tokenVisible },
                      modifier = Modifier.size(44.dp).testTag("options_ig_token_visibility_button"),
                    ) {
                      Icon(
                        imageVector =
                          if (tokenVisible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                        contentDescription = if (tokenVisible) "Hide token" else "Show token",
                        tint = MutedText,
                      )
                    }
                    IconButton(
                      onClick = {
                        val rawClipboard = clipboard.getText()?.text.orEmpty()
                        val cleaned = sanitizeInstagramToken(rawClipboard)
                        igTokenDraft = cleaned
                        persistDrafts(token = cleaned, explicitSave = true)
                      },
                      modifier = Modifier.size(44.dp).testTag("options_ig_token_paste_button"),
                    ) {
                      Icon(
                        imageVector = Icons.Rounded.ContentPaste,
                        contentDescription = "Paste token",
                        tint = ChampagneGold,
                      )
                    }
                  }
                },
                colors = fieldColors,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().testTag("options_ig_token_input"),
              )

              // Saved token length & format diagnostics (never displays token value)
              val savedTokenLen = instagramSettings.instagramAccessToken.length
              val tokenType = instagramSettings.tokenType
              val isInvalidSecret = tokenType == InstagramTokenType.APP_SECRET_OR_HEX_KEY
              val isShortWarning = tokenType == InstagramTokenType.UNKNOWN_TOO_SHORT
              val tokenIndicatorColor =
                when {
                  savedTokenLen == 0 -> MutedText
                  isInvalidSecret -> CrimsonSuit
                  isShortWarning -> ChampagneGold
                  else -> green
                }
              val tokenIndicatorText =
                when {
                  savedTokenLen == 0 -> "Access token field is empty"
                  isInvalidSecret ->
                    "Token saved: 32 chars — looks like an App Secret (needs IG... or EAA...)"
                  tokenType == InstagramTokenType.INSTAGRAM_LOGIN ->
                    "Token saved: $savedTokenLen chars · Instagram Login (graph.instagram.com)"
                  tokenType == InstagramTokenType.FACEBOOK_LOGIN ->
                    "Token saved: $savedTokenLen chars · Facebook Login (graph.facebook.com)"
                  isShortWarning ->
                    "Token saved: $savedTokenLen chars — too short for Meta OAuth (needs 100+ chars)"
                  else -> "Token saved: $savedTokenLen chars"
                }
              Spacer(modifier = Modifier.height(6.dp))
              Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().testTag("options_ig_token_length_text"),
              ) {
                Icon(
                  imageVector =
                    when {
                      isInvalidSecret || isShortWarning -> Icons.Rounded.WarningAmber
                      savedTokenLen > 0 -> Icons.Rounded.CheckCircle
                      else -> Icons.Rounded.Key
                    },
                  contentDescription = null,
                  tint = tokenIndicatorColor,
                  modifier = Modifier.size(14.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                  text = tokenIndicatorText,
                  style = MaterialTheme.typography.labelSmall,
                  color = tokenIndicatorColor,
                )
              }

              // Token expiry & Meta validation readout (never fabricates unverified 60-day dates)
              val expiryMs = instagramSettings.effectiveExpiresAtEpochMs
              if (instagramSettings.instagramAccessToken.isNotBlank()) {
                val now = System.currentTimeMillis()
                val expired = igExpired
                val warnSoon = instagramSettings.tokenExpiryVerifiedByMeta && instagramSettings.isExpiringSoon(now)
                val daysLeft = instagramSettings.daysRemaining(now)
                val formattedDate =
                  remember(expiryMs) {
                    if (expiryMs > 0L) {
                      SimpleDateFormat("MMM d, yyyy", Locale.getDefault()).format(Date(expiryMs))
                    } else {
                      ""
                    }
                  }
                Spacer(modifier = Modifier.height(4.dp))
                Row(
                  verticalAlignment = Alignment.CenterVertically,
                  modifier = Modifier.fillMaxWidth().testTag("options_ig_token_expiry_text"),
                ) {
                  when {
                    expired || warnSoon -> {
                      Icon(
                        imageVector = Icons.Rounded.WarningAmber,
                        contentDescription = null,
                        tint = if (expired) CrimsonSuit else ChampagneGold,
                        modifier = Modifier.size(15.dp),
                      )
                      Spacer(modifier = Modifier.width(6.dp))
                    }
                    instagramSettings.tokenNeverExpires -> {
                      Icon(
                        imageVector = Icons.Rounded.CheckCircle,
                        contentDescription = null,
                        tint = green,
                        modifier = Modifier.size(15.dp),
                      )
                      Spacer(modifier = Modifier.width(6.dp))
                    }
                  }
                  Text(
                    text =
                      when {
                        expired && formattedDate.isNotEmpty() ->
                          "Session expired on $formattedDate — Reconnect required"
                        expired && instagramSettings.lastTokenErrorMessage.isNotBlank() ->
                          "${instagramSettings.lastTokenErrorMessage} — Reconnect required"
                        expired -> InstagramGraphApiClient.TOKEN_EXPIRED_USER_MESSAGE
                        instagramSettings.tokenNeverExpires ->
                          "Token valid · Never expires (Meta verified)"
                        instagramSettings.tokenExpiryVerifiedByMeta && expiryMs > 0L && warnSoon ->
                          "Token expires on $formattedDate ($daysLeft day(s) left — renew soon)"
                        instagramSettings.tokenExpiryVerifiedByMeta && expiryMs > 0L ->
                          "Token expires on $formattedDate ($daysLeft days remaining · Meta verified)"
                        else ->
                          "Expiration not verified by Meta yet — tap Test Instagram (${instagramSettings.graphApiVersion})"
                      },
                    style = MaterialTheme.typography.labelSmall,
                    color =
                      when {
                        expired -> CrimsonSuit
                        warnSoon -> ChampagneGold
                        instagramSettings.tokenNeverExpires -> green
                        else -> MutedText
                      },
                  )
                }

                if (expired) {
                  Spacer(modifier = Modifier.height(8.dp))
                  OutlinedButton(
                    onClick = {
                      tokenVisible = true
                      runCatching { uriHandler.openUri("https://developers.facebook.com/tools/explorer/") }
                    },
                    border = BorderStroke(1.dp, CrimsonSuit),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth().height(48.dp).testTag("options_ig_reconnect_button"),
                  ) {
                    Icon(
                      imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                      contentDescription = null,
                      tint = CrimsonSuit,
                      modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                      text = stringResource(R.string.action_reconnect_instagram),
                      color = CrimsonSuit,
                      fontSize = 12.sp,
                      fontWeight = FontWeight.Bold,
                    )
                  }
                }
              }

              Spacer(modifier = Modifier.height(10.dp))

              OutlinedTextField(
                value = cloudNameDraft,
                onValueChange = { v ->
                  val cleanCloud = v.replace(Regex("[\\s\\u00A0\\r\\n]+"), "")
                  cloudNameDraft = cleanCloud
                  persistDrafts(cloud = cleanCloud)
                },
                label = { Text(stringResource(R.string.option_cloudinary_cloud_label), fontSize = 12.sp) },
                singleLine = true,
                colors = fieldColors,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().testTag("options_cloudinary_cloud_input"),
              )

              Spacer(modifier = Modifier.height(10.dp))

              OutlinedTextField(
                value = cloudPresetDraft,
                onValueChange = { v ->
                  val cleanPreset = sanitizeCredentialField(v)
                  cloudPresetDraft = cleanPreset
                  persistDrafts(preset = cleanPreset)
                },
                label = { Text(stringResource(R.string.option_cloudinary_preset_label), fontSize = 12.sp) },
                singleLine = true,
                colors = fieldColors,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().testTag("options_cloudinary_preset_input"),
              )

              Spacer(modifier = Modifier.height(10.dp))

              OutlinedTextField(
                value = captionDraft,
                onValueChange = { v ->
                  captionDraft = v
                  persistDrafts(caption = v)
                },
                label = { Text(stringResource(R.string.option_ig_caption_label), fontSize = 12.sp) },
                maxLines = 2,
                colors = fieldColors,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().testTag("options_ig_caption_input"),
              )

              Spacer(modifier = Modifier.height(12.dp))

              // Explicit Save button with inline confirmation
              OutlinedButton(
                onClick = {
                  persistDrafts(
                    userId = igUserIdDraft,
                    token = sanitizeInstagramToken(igTokenDraft),
                    cloud = cloudNameDraft,
                    preset = cloudPresetDraft,
                    caption = captionDraft,
                    explicitSave = true,
                  )
                },
                border = BorderStroke(1.dp, ChampagneGold),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().height(48.dp).testTag("options_save_instagram_button"),
              ) {
                Icon(
                  imageVector = Icons.Rounded.SaveAlt,
                  contentDescription = null,
                  tint = ChampagneGold,
                  modifier = Modifier.size(16.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                  text = stringResource(R.string.action_save_credentials),
                  color = ChampagneGold,
                  fontSize = 13.sp,
                  fontWeight = FontWeight.Bold,
                )
              }

              if (!instagramSaveConfirmation.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                  text = "Saved · $instagramSaveConfirmation",
                  style = MaterialTheme.typography.bodySmall,
                  color = green,
                  modifier = Modifier.testTag("options_save_instagram_confirmation"),
                )
              }

              Spacer(modifier = Modifier.height(10.dp))

              // Graph API Version selector (defaults to v27.0, supports v21.0–v27.0)
              Text(
                text = "Graph API Version",
                style = MaterialTheme.typography.labelMedium,
                color = MutedText,
              )
              Spacer(modifier = Modifier.height(6.dp))
              Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
              ) {
                InstagramSettings.SUPPORTED_GRAPH_API_VERSIONS.forEach { version ->
                  val selected = instagramSettings.graphApiVersion == version
                  val chipShape = RoundedCornerShape(10.dp)
                  Surface(
                    shape = chipShape,
                    color =
                      if (selected) ChampagneGold.copy(alpha = 0.18f)
                      else ObsidianCardElevated,
                    border =
                      BorderStroke(
                        1.dp,
                        if (selected) ChampagneGold else ObsidianBorder,
                      ),
                    modifier =
                      Modifier
                        .weight(1f)
                        .height(48.dp)
                        .clip(chipShape)
                        .clickable { onSelectGraphApiVersion(version) }
                        .testTag("options_ig_api_version_${version.replace(".", "_")}"),
                  ) {
                    Box(contentAlignment = Alignment.Center) {
                      Text(
                        text = version,
                        fontSize = 12.sp,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                        color = if (selected) ChampagneGold else SilverText,
                      )
                    }
                  }
                }
              }

              Spacer(modifier = Modifier.height(10.dp))

              // Test Instagram & Test Cloudinary buttons (read directly from saved credentials)
              Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
              ) {
                Button(
                  onClick = {
                    persistDrafts(
                      userId = igUserIdDraft,
                      token = sanitizeInstagramToken(igTokenDraft),
                      cloud = cloudNameDraft,
                      preset = cloudPresetDraft,
                      caption = captionDraft,
                      explicitSave = false,
                    )
                    onTestInstagram()
                  },
                  enabled = instagramTestResult !is InstagramConnectionTestResult.Testing,
                  colors =
                    ButtonDefaults.buttonColors(
                      containerColor = ChampagneGold,
                      contentColor = ObsidianBg,
                    ),
                  shape = RoundedCornerShape(12.dp),
                  modifier = Modifier.weight(1f).height(48.dp).testTag("options_test_instagram_button"),
                ) {
                  if (instagramTestResult is InstagramConnectionTestResult.Testing) {
                    CircularProgressIndicator(
                      color = ObsidianBg,
                      strokeWidth = 2.dp,
                      modifier = Modifier.size(16.dp),
                    )
                  } else {
                    Text(
                      text = stringResource(R.string.action_test_instagram),
                      fontSize = 12.sp,
                      fontWeight = FontWeight.Bold,
                      maxLines = 1,
                    )
                  }
                }

                OutlinedButton(
                  onClick = {
                    persistDrafts(
                      userId = igUserIdDraft,
                      token = sanitizeInstagramToken(igTokenDraft),
                      cloud = cloudNameDraft,
                      preset = cloudPresetDraft,
                      caption = captionDraft,
                      explicitSave = false,
                    )
                    onTestCloudinary()
                  },
                  enabled = cloudinaryTestResult !is InstagramConnectionTestResult.Testing,
                  border = BorderStroke(1.dp, ChampagneGold.copy(alpha = 0.7f)),
                  shape = RoundedCornerShape(12.dp),
                  modifier = Modifier.weight(1f).height(48.dp).testTag("options_test_cloudinary_button"),
                ) {
                  if (cloudinaryTestResult is InstagramConnectionTestResult.Testing) {
                    CircularProgressIndicator(
                      color = ChampagneGold,
                      strokeWidth = 2.dp,
                      modifier = Modifier.size(16.dp),
                    )
                  } else {
                    Text(
                      text = stringResource(R.string.action_test_cloudinary),
                      color = ChampagneGold,
                      fontSize = 12.sp,
                      fontWeight = FontWeight.SemiBold,
                      maxLines = 1,
                    )
                  }
                }
              }

              Spacer(modifier = Modifier.height(8.dp))

              // Manual 60-day token refresh helper + expandable setup guide
              var showTokenGuide by rememberSaveable { mutableStateOf(false) }
              Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
              ) {
                val isFacebookLoginToken = tokenType == InstagramTokenType.FACEBOOK_LOGIN
                OutlinedButton(
                  onClick = {
                    persistDrafts(
                      userId = igUserIdDraft,
                      token = sanitizeInstagramToken(igTokenDraft),
                      cloud = cloudNameDraft,
                      preset = cloudPresetDraft,
                      caption = captionDraft,
                      explicitSave = false,
                    )
                    if (isFacebookLoginToken) {
                      onValidateInstagramToken()
                    } else {
                      onRefreshInstagramToken()
                    }
                  },
                  enabled =
                    savedTokenLen > 0 &&
                      instagramTestResult !is InstagramConnectionTestResult.Testing,
                  border = BorderStroke(1.dp, ObsidianBorder),
                  shape = RoundedCornerShape(12.dp),
                  modifier =
                    Modifier
                      .weight(1f)
                      .height(48.dp)
                      .testTag("options_refresh_instagram_token_button"),
                ) {
                  Text(
                    text =
                      if (isFacebookLoginToken) "Validate Token (${instagramSettings.graphApiVersion})"
                      else "Refresh Token (60d)",
                    color = SilverText,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                  )
                }

                OutlinedButton(
                  onClick = { showTokenGuide = !showTokenGuide },
                  border = BorderStroke(1.dp, ObsidianBorder),
                  shape = RoundedCornerShape(12.dp),
                  modifier =
                    Modifier
                      .weight(1f)
                      .height(48.dp)
                      .testTag("options_instagram_token_guide_toggle"),
                ) {
                  Text(
                    text = if (showTokenGuide) "Hide Token Guide" else "Token Format Guide",
                    color = ChampagneGold,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                  )
                }
              }

              AnimatedVisibility(visible = showTokenGuide) {
                Surface(
                  shape = RoundedCornerShape(14.dp),
                  color = ObsidianCardElevated,
                  border = BorderStroke(1.dp, ObsidianBorder),
                  modifier =
                    Modifier
                      .fillMaxWidth()
                      .padding(top = 8.dp)
                      .testTag("options_instagram_token_guide_card"),
                ) {
                  Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                  ) {
                    Text(
                      text = "Valid Instagram Token Formats",
                      style = MaterialTheme.typography.labelLarge,
                      color = ChampagneGold,
                    )
                    Text(
                      text =
                        "• Do NOT paste a 32-char App Secret (hex string).\n" +
                          "• Option A — Instagram Login (starts with IGAA... / IG...):\n" +
                          "  Meta Dashboard → App → Instagram → API setup with Instagram login → Generate access tokens (instagram_business_basic, instagram_business_content_publish). Uses graph.instagram.com.\n" +
                          "• Option B — Facebook Login / Graph Explorer (starts with EAA...):\n" +
                          "  Graph API Explorer → select Page/User token with instagram_basic, instagram_content_publish, pages_show_list, pages_read_engagement. Uses graph.facebook.com.",
                      style = MaterialTheme.typography.bodySmall,
                      color = SilverText,
                    )
                  }
                }
              }

              // Inline test result feedback (+ raw HTTP status, code, message below friendly error)
              when (val igRes = instagramTestResult) {
                is InstagramConnectionTestResult.Success -> {
                  Spacer(modifier = Modifier.height(6.dp))
                  Text(
                    text = "Instagram: ${igRes.message}",
                    style = MaterialTheme.typography.bodySmall,
                    color = green,
                    modifier = Modifier.testTag("options_test_instagram_result"),
                  )
                }
                is InstagramConnectionTestResult.Failure -> {
                  Spacer(modifier = Modifier.height(6.dp))
                  Text(
                    text = "Instagram: ${igRes.message}",
                    style = MaterialTheme.typography.bodySmall,
                    color = CrimsonSuit,
                    modifier = Modifier.testTag("options_test_instagram_result"),
                  )
                  if (!igRes.rawDetail.isNullOrBlank()) {
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                      text = igRes.rawDetail,
                      style =
                        MaterialTheme.typography.labelSmall.copy(
                          fontFamily = FontFamily.Monospace,
                        ),
                      color = MutedText,
                      modifier = Modifier.testTag("options_test_instagram_raw_error"),
                    )
                  }
                }
                InstagramConnectionTestResult.Idle,
                InstagramConnectionTestResult.Testing -> Unit
              }

              when (val cldRes = cloudinaryTestResult) {
                is InstagramConnectionTestResult.Success -> {
                  Spacer(modifier = Modifier.height(4.dp))
                  Text(
                    text = "Cloudinary: ${cldRes.message}",
                    style = MaterialTheme.typography.bodySmall,
                    color = green,
                    modifier = Modifier.testTag("options_test_cloudinary_result"),
                  )
                }
                is InstagramConnectionTestResult.Failure -> {
                  Spacer(modifier = Modifier.height(4.dp))
                  Text(
                    text = "Cloudinary: ${cldRes.message}",
                    style = MaterialTheme.typography.bodySmall,
                    color = CrimsonSuit,
                    modifier = Modifier.testTag("options_test_cloudinary_result"),
                  )
                  if (!cldRes.rawDetail.isNullOrBlank()) {
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                      text = cldRes.rawDetail,
                      style =
                        MaterialTheme.typography.labelSmall.copy(
                          fontFamily = FontFamily.Monospace,
                        ),
                      color = MutedText,
                      modifier = Modifier.testTag("options_test_cloudinary_raw_error"),
                    )
                  }
                }
                InstagramConnectionTestResult.Idle,
                InstagramConnectionTestResult.Testing -> Unit
              }

              if (igUserIdDraft.isNotBlank() ||
                igTokenDraft.isNotBlank() ||
                cloudNameDraft.isNotBlank() ||
                cloudPresetDraft.isNotBlank() ||
                fbPageIdDraft.isNotBlank() ||
                fbTokenDraft.isNotBlank()
              ) {
                Spacer(modifier = Modifier.height(8.dp))
                TextButton(
                  onClick = { showClearConfirmDialog = true },
                  modifier = Modifier.height(48.dp).testTag("options_clear_instagram_button"),
                ) {
                  Text(
                    text = stringResource(R.string.option_instagram_clear),
                    color = CrimsonSuit,
                    fontSize = 12.sp,
                  )
                }
              }

              Spacer(modifier = Modifier.height(10.dp))
              HorizontalDivider(color = ObsidianBorder.copy(alpha = 0.6f))
              Spacer(modifier = Modifier.height(12.dp))

              // Feed / Story destination selector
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
                      if (selected) green.copy(alpha = 0.16f)
                      else ObsidianCardElevated,
                    border =
                      BorderStroke(
                        1.dp,
                        if (selected) green else ObsidianBorder,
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
                        color = if (selected) green else SilverText,
                        style = MaterialTheme.typography.labelLarge,
                      )
                    }
                  }
                }
              }

              Spacer(modifier = Modifier.height(14.dp))

              // Profile link quick open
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
                  colors = fieldColors,
                  shape = RoundedCornerShape(12.dp),
                  modifier = Modifier.weight(1f).testTag("options_instagram_link_input"),
                )
                OutlinedButton(
                  onClick = {
                    onUpdateInstagramProfileLink(igLinkDraft)
                    onOpenInstagramProfile(igLinkDraft)
                  },
                  border = BorderStroke(1.dp, ChampagneGold.copy(alpha = 0.6f)),
                  shape = RoundedCornerShape(12.dp),
                  modifier = Modifier.height(52.dp).testTag("options_instagram_connect_button"),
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
            }
          }

          // 4b. Facebook Page publishing (uses shared Cloudinary photo upload, posts directly to Page)
          Surface(
            shape = RoundedCornerShape(22.dp),
            color = ObsidianCard,
            border = BorderStroke(1.dp, ObsidianBorder),
          ) {
            Column(modifier = Modifier.fillMaxWidth().padding(18.dp)) {
              val fbExpired =
                instagramSettings.facebookPageAccessToken.isNotBlank() &&
                  (instagramSettings.isFacebookExpired() ||
                    (facebookTestResult as? InstagramConnectionTestResult.Failure)?.authExpired == true)
              val isFbConfigured = instagramSettings.isFacebookConfigured && !fbExpired
              val isFbVerified =
                instagramSettings.verifiedFacebookPageName.isNotBlank() && isFbConfigured
              val green = Color(0xFF22C55E)
              val fbBlue = Color(0xFF3B82F6)

              Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
              ) {
                Text(
                  text = stringResource(R.string.option_facebook_section_title),
                  style = MaterialTheme.typography.titleMedium,
                  color = SilverText,
                )

                Surface(
                  shape = RoundedCornerShape(50),
                  color =
                    when {
                      fbExpired -> CrimsonSuit.copy(alpha = 0.16f)
                      isFbVerified || isFbConfigured -> green.copy(alpha = 0.16f)
                      else -> ObsidianCardElevated
                    },
                  border =
                    BorderStroke(
                      1.dp,
                      when {
                        fbExpired -> CrimsonSuit.copy(alpha = 0.7f)
                        isFbVerified || isFbConfigured -> green.copy(alpha = 0.7f)
                        else -> ObsidianBorder
                      },
                    ),
                  modifier = Modifier.testTag("options_facebook_status_chip"),
                ) {
                  Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                  ) {
                    Icon(
                      imageVector =
                        when {
                          fbExpired -> Icons.Rounded.WarningAmber
                          isFbVerified || isFbConfigured -> Icons.Rounded.CheckCircle
                          else -> Icons.Rounded.Public
                        },
                      contentDescription = "Facebook Page configuration status",
                      tint =
                        when {
                          fbExpired -> CrimsonSuit
                          isFbVerified || isFbConfigured -> green
                          else -> MutedText
                        },
                      modifier = Modifier.size(14.dp),
                    )
                    Spacer(modifier = Modifier.width(5.dp))
                    Text(
                      text =
                        when {
                          fbExpired -> stringResource(R.string.chip_session_expired)
                          isFbVerified ->
                            stringResource(
                              R.string.facebook_chip_connected,
                              instagramSettings.verifiedFacebookPageName,
                            )
                          isFbConfigured ->
                            stringResource(
                              R.string.facebook_chip_connected,
                              instagramSettings.facebookPageId,
                            )
                          else -> stringResource(R.string.facebook_chip_not_configured)
                        },
                      fontSize = 11.sp,
                      fontWeight = FontWeight.SemiBold,
                      color =
                        when {
                          fbExpired -> CrimsonSuit
                          isFbVerified || isFbConfigured -> green
                          else -> MutedText
                        },
                    )
                  }
                }
              }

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
                    tint = if (postToFacebookPage) fbBlue else ChampagneGold,
                    modifier = Modifier.size(20.dp),
                  )
                  Spacer(modifier = Modifier.width(10.dp))
                  Column {
                    Text(
                      text = stringResource(R.string.option_post_facebook_title),
                      style = MaterialTheme.typography.titleMedium,
                      color = SilverText,
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                      text = stringResource(R.string.option_post_facebook_desc),
                      style = MaterialTheme.typography.bodySmall,
                      color = MutedText,
                    )
                  }
                }
                Switch(
                  checked = postToFacebookPage,
                  onCheckedChange = onTogglePostToFacebookPage,
                  colors =
                    SwitchDefaults.colors(
                      checkedThumbColor = ObsidianBg,
                      checkedTrackColor = fbBlue,
                      uncheckedThumbColor = SilverText,
                      uncheckedTrackColor = ObsidianCardElevated,
                      uncheckedBorderColor = ObsidianBorder,
                    ),
                  modifier = Modifier.testTag("options_post_facebook_switch"),
                )
              }

              Spacer(modifier = Modifier.height(14.dp))

              OutlinedTextField(
                value = fbPageIdDraft,
                onValueChange = { v ->
                  val cleanPageId = sanitizeCredentialField(v)
                  fbPageIdDraft = cleanPageId
                  onSaveFacebookSettings(cleanPageId, fbTokenDraft, false)
                },
                label = { Text(stringResource(R.string.option_fb_page_id_label), fontSize = 12.sp) },
                singleLine = true,
                colors = fieldColors,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().testTag("options_fb_page_id_input"),
              )

              Spacer(modifier = Modifier.height(10.dp))

              OutlinedTextField(
                value = fbTokenDraft,
                onValueChange = { v ->
                  val cleaned = sanitizeInstagramToken(v)
                  fbTokenDraft = cleaned
                  onSaveFacebookSettings(fbPageIdDraft, cleaned, false)
                },
                label = { Text(stringResource(R.string.option_fb_page_token_label), fontSize = 12.sp) },
                singleLine = true,
                visualTransformation =
                  if (fbTokenVisible) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                  Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                      onClick = { fbTokenVisible = !fbTokenVisible },
                      modifier = Modifier.size(48.dp).testTag("options_fb_token_visibility_button"),
                    ) {
                      Icon(
                        imageVector =
                          if (fbTokenVisible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                        contentDescription = if (fbTokenVisible) "Hide Facebook token" else "Show Facebook token",
                        tint = MutedText,
                      )
                    }
                    IconButton(
                      onClick = {
                        val rawClipboard = clipboard.getText()?.text.orEmpty()
                        val cleaned = sanitizeInstagramToken(rawClipboard)
                        fbTokenDraft = cleaned
                        onSaveFacebookSettings(fbPageIdDraft, cleaned, true)
                      },
                      modifier = Modifier.size(48.dp).testTag("options_fb_token_paste_button"),
                    ) {
                      Icon(
                        imageVector = Icons.Rounded.ContentPaste,
                        contentDescription = "Paste Facebook token",
                        tint = ChampagneGold,
                      )
                    }
                  }
                },
                colors = fieldColors,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().testTag("options_fb_token_input"),
              )

              val savedFbTokenLen = instagramSettings.facebookPageAccessToken.length
              Spacer(modifier = Modifier.height(6.dp))
              Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().testTag("options_fb_token_length_text"),
              ) {
                Icon(
                  imageVector =
                    if (savedFbTokenLen > 0) Icons.Rounded.CheckCircle else Icons.Rounded.Key,
                  contentDescription = null,
                  tint = if (savedFbTokenLen > 0) green else MutedText,
                  modifier = Modifier.size(14.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                  text =
                    if (savedFbTokenLen > 0) "FB Token saved: $savedFbTokenLen chars"
                    else "Facebook Page Access Token field is empty",
                  style = MaterialTheme.typography.labelSmall,
                  color = if (savedFbTokenLen > 0) green else MutedText,
                )
              }

              // Facebook token Meta verification & expiry readout
              if (instagramSettings.facebookPageAccessToken.isNotBlank()) {
                val now = System.currentTimeMillis()
                val fbExpiryMs = instagramSettings.effectiveFacebookExpiresAtEpochMs
                val fbWarnSoon =
                  instagramSettings.facebookTokenExpiryVerifiedByMeta && instagramSettings.isFacebookExpiringSoon(now)
                val fbDaysLeft = instagramSettings.facebookDaysRemaining(now)
                val formattedFbDate =
                  remember(fbExpiryMs) {
                    if (fbExpiryMs > 0L) {
                      SimpleDateFormat("MMM d, yyyy", Locale.getDefault()).format(Date(fbExpiryMs))
                    } else {
                      ""
                    }
                  }
                Spacer(modifier = Modifier.height(4.dp))
                Row(
                  verticalAlignment = Alignment.CenterVertically,
                  modifier = Modifier.fillMaxWidth().testTag("options_fb_token_expiry_text"),
                ) {
                  when {
                    fbExpired || fbWarnSoon -> {
                      Icon(
                        imageVector = Icons.Rounded.WarningAmber,
                        contentDescription = null,
                        tint = if (fbExpired) CrimsonSuit else ChampagneGold,
                        modifier = Modifier.size(15.dp),
                      )
                      Spacer(modifier = Modifier.width(6.dp))
                    }
                    instagramSettings.facebookTokenNeverExpires -> {
                      Icon(
                        imageVector = Icons.Rounded.CheckCircle,
                        contentDescription = null,
                        tint = green,
                        modifier = Modifier.size(15.dp),
                      )
                      Spacer(modifier = Modifier.width(6.dp))
                    }
                  }
                  Text(
                    text =
                      when {
                        fbExpired && formattedFbDate.isNotEmpty() ->
                          "Session expired on $formattedFbDate — Reconnect required"
                        fbExpired && instagramSettings.lastFacebookTokenErrorMessage.isNotBlank() ->
                          "${instagramSettings.lastFacebookTokenErrorMessage} — Reconnect required"
                        fbExpired -> InstagramGraphApiClient.TOKEN_EXPIRED_USER_MESSAGE
                        instagramSettings.facebookTokenNeverExpires ->
                          "Page token valid · Never expires (Meta verified)"
                        instagramSettings.facebookTokenExpiryVerifiedByMeta && fbExpiryMs > 0L && fbWarnSoon ->
                          "Page token expires on $formattedFbDate ($fbDaysLeft day(s) left — renew soon)"
                        instagramSettings.facebookTokenExpiryVerifiedByMeta && fbExpiryMs > 0L ->
                          "Page token expires on $formattedFbDate ($fbDaysLeft days remaining · Meta verified)"
                        else ->
                          "Expiration not verified by Meta yet — tap Test Facebook (${instagramSettings.graphApiVersion})"
                      },
                    style = MaterialTheme.typography.labelSmall,
                    color =
                      when {
                        fbExpired -> CrimsonSuit
                        fbWarnSoon -> ChampagneGold
                        instagramSettings.facebookTokenNeverExpires -> green
                        else -> MutedText
                      },
                  )
                }

                if (fbExpired) {
                  Spacer(modifier = Modifier.height(8.dp))
                  OutlinedButton(
                    onClick = {
                      fbTokenVisible = true
                      runCatching { uriHandler.openUri("https://developers.facebook.com/tools/explorer/") }
                    },
                    border = BorderStroke(1.dp, CrimsonSuit),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth().height(48.dp).testTag("options_fb_reconnect_button"),
                  ) {
                    Icon(
                      imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                      contentDescription = null,
                      tint = CrimsonSuit,
                      modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                      text = stringResource(R.string.action_reconnect_facebook),
                      color = CrimsonSuit,
                      fontSize = 12.sp,
                      fontWeight = FontWeight.Bold,
                    )
                  }
                }
              }

              if (!facebookSaveConfirmation.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                  text = "Saved · $facebookSaveConfirmation",
                  style = MaterialTheme.typography.bodySmall,
                  color = green,
                  modifier = Modifier.testTag("options_save_facebook_confirmation"),
                )
              }

              Spacer(modifier = Modifier.height(10.dp))

              Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
              ) {
                OutlinedButton(
                  onClick = {
                    onSaveFacebookSettings(
                      sanitizeCredentialField(fbPageIdDraft),
                      sanitizeInstagramToken(fbTokenDraft),
                      true,
                    )
                  },
                  border = BorderStroke(1.dp, ChampagneGold),
                  shape = RoundedCornerShape(12.dp),
                  modifier = Modifier.weight(0.9f).height(48.dp).testTag("options_save_facebook_button"),
                ) {
                  Text(
                    text = stringResource(R.string.action_save_credentials),
                    color = ChampagneGold,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                  )
                }

                Button(
                  onClick = {
                    onSaveFacebookSettings(
                      sanitizeCredentialField(fbPageIdDraft),
                      sanitizeInstagramToken(fbTokenDraft),
                      false,
                    )
                    onTestFacebook()
                  },
                  enabled = facebookTestResult !is InstagramConnectionTestResult.Testing,
                  colors =
                    ButtonDefaults.buttonColors(
                      containerColor = fbBlue,
                      contentColor = Color.White,
                    ),
                  shape = RoundedCornerShape(12.dp),
                  modifier = Modifier.weight(1.1f).height(48.dp).testTag("options_test_facebook_button"),
                ) {
                  if (facebookTestResult is InstagramConnectionTestResult.Testing) {
                    CircularProgressIndicator(
                      color = Color.White,
                      strokeWidth = 2.dp,
                      modifier = Modifier.size(16.dp),
                    )
                  } else {
                    Text(
                      text = stringResource(R.string.action_test_facebook),
                      fontSize = 12.sp,
                      fontWeight = FontWeight.Bold,
                      maxLines = 1,
                    )
                  }
                }
              }

              when (val fbRes = facebookTestResult) {
                is InstagramConnectionTestResult.Success -> {
                  Spacer(modifier = Modifier.height(6.dp))
                  Text(
                    text = "Facebook: ${fbRes.message}",
                    style = MaterialTheme.typography.bodySmall,
                    color = green,
                    modifier = Modifier.testTag("options_test_facebook_result"),
                  )
                }
                is InstagramConnectionTestResult.Failure -> {
                  Spacer(modifier = Modifier.height(6.dp))
                  Text(
                    text = "Facebook: ${fbRes.message}",
                    style = MaterialTheme.typography.bodySmall,
                    color = CrimsonSuit,
                    modifier = Modifier.testTag("options_test_facebook_result"),
                  )
                  if (!fbRes.rawDetail.isNullOrBlank()) {
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                      text = fbRes.rawDetail,
                      style =
                        MaterialTheme.typography.labelSmall.copy(
                          fontFamily = FontFamily.Monospace,
                        ),
                      color = MutedText,
                      modifier = Modifier.testTag("options_test_facebook_raw_error"),
                    )
                  }
                }
                InstagramConnectionTestResult.Idle,
                InstagramConnectionTestResult.Testing -> Unit
              }
            }
          }

          // 5. Reset & Delete Last Performance Photo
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

          // 6. Collapsible Secret Passcode & Stage Reference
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

    if (showClearConfirmDialog) {
      AlertDialog(
        onDismissRequest = { showClearConfirmDialog = false },
        containerColor = ObsidianCard,
        titleContentColor = SilverText,
        textContentColor = MutedText,
        title = { Text(stringResource(R.string.confirm_clear_credentials_title)) },
        text = { Text(stringResource(R.string.confirm_clear_credentials_body)) },
        confirmButton = {
          TextButton(
            onClick = {
              showClearConfirmDialog = false
              onClearInstagramCredentials()
            },
            modifier = Modifier.testTag("confirm_clear_credentials_confirm"),
          ) {
            Text(
              text = stringResource(R.string.action_confirm_clear),
              color = CrimsonSuit,
              fontWeight = FontWeight.Bold,
            )
          }
        },
        dismissButton = {
          TextButton(
            onClick = { showClearConfirmDialog = false },
            modifier = Modifier.testTag("confirm_clear_credentials_cancel"),
          ) {
            Text(
              text = stringResource(R.string.action_cancel),
              color = SilverText,
            )
          }
        },
        modifier = Modifier.testTag("confirm_clear_credentials_dialog"),
      )
    }
  }
}
