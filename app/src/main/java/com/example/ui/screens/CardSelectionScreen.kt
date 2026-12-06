package com.example.ui.screens

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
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
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.Style
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.magic.CardAssetLoader
import com.example.magic.JokerReferenceManager
import com.example.model.PerformanceCardType
import com.example.model.PlayingCard
import com.example.ui.theme.MindPrintPurple
import com.example.ui.theme.MindPrintPurpleBorder
import com.example.ui.theme.MindPrintPurpleBright
import com.example.ui.theme.MindPrintPurpleCard
import com.example.ui.theme.MindPrintPurpleGlow
import com.example.ui.theme.MindPrintPurpleSurface
import com.example.ui.theme.MutedText
import com.example.ui.theme.ObsidianBg
import com.example.ui.theme.SilverText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun CardSelectionScreen(
  selectedType: PerformanceCardType,
  onSelectType: (PerformanceCardType) -> Unit,
  onContinueToCamera: (PerformanceCardType) -> Unit,
  onBack: () -> Unit,
) {
  BackHandler { onBack() }

  val context = LocalContext.current
  val jokerPreviewBitmap by produceState<Bitmap?>(initialValue = null, key1 = context) {
    value =
      withContext(Dispatchers.IO) {
        JokerReferenceManager.loadActiveReferenceBitmap(context)
          ?: runCatching { CardAssetLoader.getCachedCardBitmap(context, PlayingCard.JOKER) }.getOrNull()
      }
  }

  Box(
    modifier =
      Modifier
        .fillMaxSize()
        .background(ObsidianBg)
        .drawBehind {
          drawCircle(
            brush =
              Brush.radialGradient(
                colors =
                  listOf(
                    MindPrintPurple.copy(alpha = 0.24f),
                    MindPrintPurpleSurface.copy(alpha = 0.32f),
                    Color.Transparent,
                  ),
                center = Offset(size.width * 0.5f, size.height * 0.22f),
                radius = size.maxDimension * 0.72f,
              ),
          )
        }
        .statusBarsPadding()
        .navigationBarsPadding()
        .testTag("card_selection_screen"),
  ) {
    Column(
      modifier = Modifier.fillMaxSize(),
      horizontalAlignment = Alignment.CenterHorizontally,
    ) {
      // Top navigation header
      Row(
        modifier =
          Modifier
            .widthIn(max = 680.dp)
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Surface(
          shape = CircleShape,
          color = MindPrintPurpleCard.copy(alpha = 0.9f),
          border = BorderStroke(1.dp, MindPrintPurpleBorder.copy(alpha = 0.7f)),
        ) {
          IconButton(
            onClick = onBack,
            modifier =
              Modifier
                .minimumInteractiveComponentSize()
                .size(48.dp)
                .testTag("card_selection_back_button"),
          ) {
            Icon(
              imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
              contentDescription = "Back to home",
              tint = SilverText,
            )
          }
        }

        Spacer(modifier = Modifier.width(12.dp))

        Column(modifier = Modifier.weight(1f)) {
          Text(
            text = stringResource(R.string.select_card_type_title),
            style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
            color = SilverText,
          )
          Text(
            text = stringResource(R.string.select_card_type_subtitle),
            style = MaterialTheme.typography.bodySmall,
            color = MutedText,
          )
        }
      }

      BoxWithConstraints(
        modifier =
          Modifier
            .weight(1f)
            .widthIn(max = 680.dp)
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
      ) {
        val stackVertically = maxWidth < 260.dp
        val scrollState = rememberScrollState()

        Column(
          modifier = Modifier.fillMaxWidth().verticalScroll(scrollState),
          horizontalAlignment = Alignment.CenterHorizontally,
        ) {
          if (stackVertically) {
            Column(
              modifier = Modifier.fillMaxWidth(),
              verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
              CardTypeOptionCard(
                title = stringResource(R.string.card_type_white_title),
                description = stringResource(R.string.card_type_white_desc),
                isSelected = selectedType == PerformanceCardType.WHITE_CARD,
                onClick = { onSelectType(PerformanceCardType.WHITE_CARD) },
                testTag = "card_type_white_card",
                modifier = Modifier.fillMaxWidth(),
                previewContent = { WhiteCardPreview() },
              )
              CardTypeOptionCard(
                title = stringResource(R.string.card_type_joker_title),
                description = stringResource(R.string.card_type_joker_desc),
                isSelected = selectedType == PerformanceCardType.JOKER_CARD,
                onClick = { onSelectType(PerformanceCardType.JOKER_CARD) },
                testTag = "card_type_joker_card",
                modifier = Modifier.fillMaxWidth(),
                previewContent = { JokerCardPreview(jokerBitmap = jokerPreviewBitmap) },
              )
            }
          } else {
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.spacedBy(14.dp),
              verticalAlignment = Alignment.Top,
            ) {
              CardTypeOptionCard(
                title = stringResource(R.string.card_type_white_title),
                description = stringResource(R.string.card_type_white_desc),
                isSelected = selectedType == PerformanceCardType.WHITE_CARD,
                onClick = { onSelectType(PerformanceCardType.WHITE_CARD) },
                testTag = "card_type_white_card",
                modifier = Modifier.weight(1f),
                previewContent = { WhiteCardPreview() },
              )
              CardTypeOptionCard(
                title = stringResource(R.string.card_type_joker_title),
                description = stringResource(R.string.card_type_joker_desc),
                isSelected = selectedType == PerformanceCardType.JOKER_CARD,
                onClick = { onSelectType(PerformanceCardType.JOKER_CARD) },
                testTag = "card_type_joker_card",
                modifier = Modifier.weight(1f),
                previewContent = { JokerCardPreview(jokerBitmap = jokerPreviewBitmap) },
              )
            }
          }
          Spacer(modifier = Modifier.height(16.dp))
        }
      }

      // Bottom primary Open Camera button
      Column(
        modifier =
          Modifier
            .widthIn(max = 680.dp)
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 16.dp),
      ) {
        Button(
          onClick = { onContinueToCamera(selectedType) },
          shape = RoundedCornerShape(16.dp),
          colors =
            ButtonDefaults.buttonColors(
              containerColor = MindPrintPurple,
              contentColor = Color.White,
            ),
          modifier =
            Modifier
              .fillMaxWidth()
              .height(54.dp)
              .minimumInteractiveComponentSize()
              .testTag("card_selection_continue_button"),
        ) {
          Icon(
            imageVector = Icons.Rounded.PhotoCamera,
            contentDescription = null,
            modifier = Modifier.size(20.dp),
          )
          Spacer(modifier = Modifier.width(10.dp))
          val selectedName =
            if (selectedType == PerformanceCardType.WHITE_CARD) {
              stringResource(R.string.card_type_white_title)
            } else {
              stringResource(R.string.card_type_joker_title)
            }
          Text(
            text = "${stringResource(R.string.action_open_camera)} · $selectedName",
            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
            color = Color.White,
          )
        }
      }
    }
  }
}

@Composable
private fun CardTypeOptionCard(
  title: String,
  description: String,
  isSelected: Boolean,
  onClick: () -> Unit,
  testTag: String,
  modifier: Modifier = Modifier,
  previewContent: @Composable () -> Unit,
) {
  val shape = RoundedCornerShape(22.dp)
  val borderColor by animateColorAsState(
    targetValue = if (isSelected) MindPrintPurpleBright else MindPrintPurpleBorder.copy(alpha = 0.45f),
    animationSpec = tween(180),
    label = "card_type_border",
  )
  val containerColor by animateColorAsState(
    targetValue = if (isSelected) MindPrintPurpleSurface else MindPrintPurpleCard,
    animationSpec = tween(180),
    label = "card_type_surface",
  )

  Surface(
    shape = shape,
    color = containerColor,
    border = BorderStroke(if (isSelected) 2.dp else 1.dp, borderColor),
    shadowElevation = if (isSelected) 12.dp else 4.dp,
    modifier =
      modifier
        .clip(shape)
        .clickable(onClick = onClick)
        .testTag(testTag),
  ) {
    Column(
      modifier = Modifier.padding(14.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Surface(
          shape = RoundedCornerShape(50),
          color =
            if (isSelected) MindPrintPurple.copy(alpha = 0.28f)
            else ObsidianBg.copy(alpha = 0.55f),
          border =
            BorderStroke(
              1.dp,
              if (isSelected) MindPrintPurpleBright.copy(alpha = 0.7f)
              else MindPrintPurpleBorder.copy(alpha = 0.4f),
            ),
        ) {
          Text(
            text = if (isSelected) stringResource(R.string.card_type_selected_badge) else "5 : 7",
            color = if (isSelected) MindPrintPurpleBright else MutedText,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
          )
        }

        Box(
          modifier =
            Modifier
              .size(26.dp)
              .clip(CircleShape)
              .background(if (isSelected) MindPrintPurpleGlow else ObsidianBg.copy(alpha = 0.65f)),
          contentAlignment = Alignment.Center,
        ) {
          if (isSelected) {
            Icon(
              imageVector = Icons.Rounded.Check,
              contentDescription = "$title selected",
              tint = Color.White,
              modifier = Modifier.size(16.dp),
            )
          }
        }
      }

      Spacer(modifier = Modifier.height(12.dp))

      Box(
        modifier =
          Modifier
            .fillMaxWidth()
            .widthIn(max = 176.dp)
            .aspectRatio(5f / 7f),
        contentAlignment = Alignment.Center,
      ) {
        previewContent()
      }

      Spacer(modifier = Modifier.height(14.dp))

      Text(
        text = title,
        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
        color = SilverText,
        textAlign = TextAlign.Center,
      )
      Spacer(modifier = Modifier.height(4.dp))
      Text(
        text = description,
        style = MaterialTheme.typography.bodySmall,
        color = if (isSelected) MindPrintPurpleBright.copy(alpha = 0.9f) else MutedText,
        textAlign = TextAlign.Center,
        minLines = 2,
      )
    }
  }
}

@Composable
private fun WhiteCardPreview() {
  val shape = RoundedCornerShape(12.dp)
  Surface(
    shape = shape,
    color = Color(0xFFF6F5F0),
    border = BorderStroke(1.2.dp, Color(0xFFD6D3C9)),
    shadowElevation = 8.dp,
    modifier = Modifier.fillMaxSize(),
  ) {
    Box(
      modifier =
        Modifier
          .fillMaxSize()
          .background(
            Brush.linearGradient(
              colors =
                listOf(
                  Color(0xFFFCFBF8),
                  Color(0xFFF1EFE8),
                  Color(0xFFE7E4DB),
                ),
            ),
          )
          .padding(10.dp),
    ) {
      // Subtle linen cardstock inner rim matching an unprinted Bicycle card
      Box(
        modifier =
          Modifier
            .fillMaxSize()
            .clip(RoundedCornerShape(8.dp))
            .background(Color.White.copy(alpha = 0.25f)),
      )
    }
  }
}

@Composable
private fun JokerCardPreview(jokerBitmap: Bitmap?) {
  val shape = RoundedCornerShape(12.dp)
  Surface(
    shape = shape,
    color = Color(0xFFF6F5F0),
    border = BorderStroke(1.2.dp, MindPrintPurpleBorder.copy(alpha = 0.65f)),
    shadowElevation = 8.dp,
    modifier = Modifier.fillMaxSize(),
  ) {
    if (jokerBitmap != null && !jokerBitmap.isRecycled) {
      Image(
        bitmap = jokerBitmap.asImageBitmap(),
        contentDescription = stringResource(R.string.card_type_joker_title),
        contentScale = ContentScale.Crop,
        modifier = Modifier.fillMaxSize().clip(shape),
      )
    } else {
      Box(
        modifier = Modifier.fillMaxSize().background(MindPrintPurpleCard),
        contentAlignment = Alignment.Center,
      ) {
        Icon(
          imageVector = Icons.Rounded.Style,
          contentDescription = stringResource(R.string.card_type_joker_title),
          tint = MindPrintPurpleBright,
          modifier = Modifier.size(40.dp),
        )
      }
    }
  }
}
