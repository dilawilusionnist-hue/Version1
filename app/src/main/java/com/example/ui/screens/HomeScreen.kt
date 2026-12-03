package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.WifiOff
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.ui.theme.ChampagneGold
import com.example.ui.theme.CrimsonSuit
import com.example.ui.theme.MutedText
import com.example.ui.theme.ObsidianBg
import com.example.ui.theme.ObsidianBorder
import com.example.ui.theme.ObsidianCard
import com.example.ui.theme.ObsidianCardElevated
import com.example.ui.theme.SilverText

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun HomeScreen(
  onlineModeEnabled: Boolean = false,
  showGuideIcon: Boolean = true,
  onToggleOnlineMode: (Boolean) -> Unit = {},
  onPerformanceClick: () -> Unit,
  onOptionsClick: () -> Unit,
  onOpenAssetGallery: () -> Unit,
  onOpenGuide: () -> Unit = {},
) {
  Box(
    modifier =
      Modifier
        .fillMaxSize()
        .background(ObsidianBg)
        .drawBehind {
          // Ambient stage spotlight glow behind main grid
          drawCircle(
            brush =
              Brush.radialGradient(
                colors =
                  listOf(
                    ChampagneGold.copy(alpha = 0.14f),
                    Color(0xFF2B210B).copy(alpha = 0.22f),
                    Color.Transparent,
                  ),
                center = Offset(size.width * 0.35f, size.height * 0.25f),
                radius = size.maxDimension * 0.65f,
              ),
          )
        }
        .statusBarsPadding()
        .navigationBarsPadding(),
  ) {
    if (showGuideIcon) {
      val guideDesc = stringResource(R.string.home_guide_icon_desc)
      Surface(
        shape = CircleShape,
        color = ObsidianCardElevated.copy(alpha = 0.92f),
        border = BorderStroke(1.dp, ChampagneGold.copy(alpha = 0.45f)),
        modifier =
          Modifier
            .align(Alignment.TopEnd)
            .padding(top = 12.dp, end = 16.dp)
            .size(48.dp)
            .clip(CircleShape)
            .semantics { contentDescription = guideDesc }
            .clickable(onClick = onOpenGuide)
            .testTag("home_guide_button"),
      ) {
        Box(contentAlignment = Alignment.Center) {
          Text(
            text = "?",
            fontSize = 20.sp,
            fontWeight = FontWeight.Bold,
            color = ChampagneGold,
          )
        }
      }
    }

    BoxWithConstraints(
      modifier = Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 16.dp),
      contentAlignment = Alignment.Center,
    ) {
      val isCompactHeight = maxHeight < 580.dp
      val cardHeight = if (isCompactHeight) 184.dp else 242.dp

      Column(
        modifier =
          Modifier
            .widthIn(max = 640.dp)
            .fillMaxWidth()
            .verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
      ) {
        // Brand emblem + title
        Surface(
          shape = CircleShape,
          color = ObsidianCardElevated,
          border = BorderStroke(1.dp, ChampagneGold.copy(alpha = 0.45f)),
          modifier = Modifier.size(52.dp),
        ) {
          Box(contentAlignment = Alignment.Center) {
            Icon(
              imageVector = Icons.Rounded.AutoAwesome,
              contentDescription = "Mind-Print emblem",
              tint = ChampagneGold,
              modifier = Modifier.size(24.dp),
            )
          }
        }

        Spacer(modifier = Modifier.height(14.dp))

        Text(
          text = stringResource(R.string.app_name).uppercase(),
          style =
            MaterialTheme.typography.headlineLarge.copy(
              letterSpacing = 5.sp,
              fontWeight = FontWeight.Bold,
            ),
          color = SilverText,
          modifier =
            Modifier
              .combinedClickable(
                onClick = {},
                onLongClick = onOpenAssetGallery,
              )
              .testTag("home_title_text"),
        )

        Spacer(modifier = Modifier.height(4.dp))

        Text(
          text = stringResource(R.string.home_subtitle),
          style = MaterialTheme.typography.labelSmall,
          color = ChampagneGold.copy(alpha = 0.85f),
        )

        Spacer(modifier = Modifier.height(if (isCompactHeight) 20.dp else 30.dp))

        // Two big grid buttons: Performance and Options
        Row(
          modifier = Modifier.fillMaxWidth().height(cardHeight),
          horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
          HomeGridTile(
            title = stringResource(R.string.action_performance),
            description = stringResource(R.string.action_performance_desc),
            icon = Icons.Rounded.PhotoCamera,
            suitWatermarks = "♠  ♥",
            accentColor = ChampagneGold,
            containerBrush =
              Brush.verticalGradient(
                colors = listOf(Color(0xFF241D10), ObsidianCard),
              ),
            borderColor = ChampagneGold.copy(alpha = 0.45f),
            suitColor = ChampagneGold.copy(alpha = 0.45f),
            testTag = "home_performance_button",
            onClick = onPerformanceClick,
            modifier = Modifier.weight(1f).fillMaxHeight(),
          )

          HomeGridTile(
            title = stringResource(R.string.action_options),
            description = stringResource(R.string.action_options_desc),
            icon = Icons.Rounded.Tune,
            suitWatermarks = "♣  ♦",
            accentColor = SilverText,
            containerBrush =
              Brush.verticalGradient(
                colors = listOf(ObsidianCardElevated, ObsidianCard),
              ),
            borderColor = ObsidianBorder,
            suitColor = CrimsonSuit.copy(alpha = 0.45f),
            testTag = "home_options_button",
            onClick = onOptionsClick,
            modifier = Modifier.weight(1f).fillMaxHeight(),
          )
        }

        Spacer(modifier = Modifier.height(20.dp))

        // Interactive Offline / Online mode pill button (Online auto-posts directly to Instagram)
        val onlineAccent = Color(0xFF22C55E)
        val modeShape = RoundedCornerShape(50)
        Surface(
          shape = modeShape,
          color =
            if (onlineModeEnabled) onlineAccent.copy(alpha = 0.14f)
            else ObsidianCardElevated,
          border =
            BorderStroke(
              1.dp,
              if (onlineModeEnabled) onlineAccent.copy(alpha = 0.7f)
              else ObsidianBorder,
            ),
          modifier =
            Modifier
              .clip(modeShape)
              .clickable { onToggleOnlineMode(!onlineModeEnabled) }
              .testTag("home_mode_toggle_button"),
        ) {
          Row(
            modifier = Modifier.height(48.dp).padding(horizontal = 20.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
          ) {
            Icon(
              imageVector =
                if (onlineModeEnabled) Icons.Rounded.Public else Icons.Rounded.WifiOff,
              contentDescription =
                if (onlineModeEnabled) stringResource(R.string.mode_online_label)
                else stringResource(R.string.mode_offline_label),
              tint = if (onlineModeEnabled) onlineAccent else MutedText,
              modifier = Modifier.size(16.dp),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
              text =
                if (onlineModeEnabled) stringResource(R.string.mode_online_pill)
                else stringResource(R.string.mode_offline_pill),
              style =
                MaterialTheme.typography.labelMedium.copy(
                  letterSpacing = 0.8.sp,
                  fontWeight = FontWeight.SemiBold,
                ),
              color = if (onlineModeEnabled) onlineAccent else SilverText,
            )
          }
        }

        Spacer(modifier = Modifier.height(22.dp))

        // Creator attribution + emblem logo without bottom number
        Text(
          text = stringResource(R.string.created_by_the_dw),
          style =
            MaterialTheme.typography.labelMedium.copy(
              letterSpacing = 1.6.sp,
              fontWeight = FontWeight.SemiBold,
            ),
          color = ChampagneGold.copy(alpha = 0.92f),
          modifier = Modifier.testTag("home_creator_text"),
        )

        Spacer(modifier = Modifier.height(10.dp))

        Image(
          painter = painterResource(id = R.drawable.img_creator_logo),
          contentDescription = stringResource(R.string.creator_logo_desc),
          contentScale = ContentScale.Fit,
          modifier =
            Modifier
              .height(if (isCompactHeight) 86.dp else 108.dp)
              .widthIn(max = 160.dp)
              .testTag("home_creator_logo"),
        )
      }
    }
  }
}

@Composable
private fun HomeGridTile(
  title: String,
  description: String,
  icon: ImageVector,
  suitWatermarks: String,
  accentColor: Color,
  containerBrush: Brush,
  borderColor: Color,
  suitColor: Color,
  testTag: String,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val shape = RoundedCornerShape(26.dp)
  Surface(
    shape = shape,
    color = Color.Transparent,
    border = BorderStroke(1.2.dp, borderColor),
    shadowElevation = 12.dp,
    modifier = modifier.clip(shape).clickable(onClick = onClick).testTag(testTag),
  ) {
    Box(
      modifier = Modifier.fillMaxSize().background(containerBrush).padding(20.dp),
    ) {
      // Top icon badge
      Surface(
        shape = CircleShape,
        color = accentColor.copy(alpha = 0.14f),
        border = BorderStroke(1.dp, accentColor.copy(alpha = 0.35f)),
        modifier = Modifier.size(56.dp).align(Alignment.TopStart),
      ) {
        Box(contentAlignment = Alignment.Center) {
          Icon(
            imageVector = icon,
            contentDescription = title,
            tint = accentColor,
            modifier = Modifier.size(26.dp),
          )
        }
      }

      // Subtle suit watermark in top-right
      Text(
        text = suitWatermarks,
        style = MaterialTheme.typography.titleMedium,
        color = suitColor,
        modifier = Modifier.align(Alignment.TopEnd).padding(top = 4.dp),
      )

      // Bottom title & concise description
      Column(modifier = Modifier.align(Alignment.BottomStart)) {
        Text(
          text = title,
          style = MaterialTheme.typography.titleLarge.copy(fontSize = 21.sp),
          color = SilverText,
        )
        Spacer(modifier = Modifier.height(6.dp))
        Text(
          text = description,
          style = MaterialTheme.typography.bodyMedium,
          color = MutedText,
          maxLines = 3,
        )
      }
    }
  }
}
