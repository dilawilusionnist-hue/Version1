package com.example.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.example.magic.CardAssetValidator
import com.example.model.DetectedCardQuad
import com.example.ui.theme.ChampagneGold
import com.example.ui.theme.MutedText
import com.example.ui.theme.ObsidianBg
import com.example.ui.theme.ObsidianBorder
import com.example.ui.theme.ObsidianCard
import com.example.ui.theme.SilverText

/**
 * Hidden 52-card Asset Gallery (triggered via long press on the Home title)
 * so the performer can visually confirm every Bicycle asset is clean, 5:7, and uncut.
 */
@Composable
fun CardAssetGalleryScreen(
  summary: CardAssetValidator.DeckValidationSummary?,
  onBack: () -> Unit,
) {
  var previewReport by remember { mutableStateOf<CardAssetValidator.CardAssetReport?>(null) }

  BackHandler {
    if (previewReport != null) {
      previewReport = null
    } else {
      onBack()
    }
  }

  Box(
    modifier =
      Modifier
        .fillMaxSize()
        .background(ObsidianBg)
        .statusBarsPadding()
        .navigationBarsPadding()
        .testTag("asset_gallery_screen"),
  ) {
    Column(modifier = Modifier.fillMaxSize()) {
      Row(
        modifier =
          Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        IconButton(
          onClick = onBack,
          modifier = Modifier.size(48.dp).testTag("asset_gallery_back_button"),
        ) {
          Icon(
            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
            contentDescription = "Back to home",
            tint = SilverText,
          )
        }
        Spacer(modifier = Modifier.width(6.dp))
        Column(modifier = Modifier.weight(1f)) {
          Text(
            text = "Bicycle Deck Assets (52)",
            style = MaterialTheme.typography.titleLarge,
            color = SilverText,
            fontWeight = FontWeight.SemiBold,
          )
          if (summary != null) {
            val statusColor = if (summary.allValid) Color(0xFF22C55E) else Color(0xFFF59E0B)
            Row(verticalAlignment = Alignment.CenterVertically) {
              Icon(
                imageVector = if (summary.allValid) Icons.Rounded.CheckCircle else Icons.Rounded.Warning,
                contentDescription = null,
                tint = statusColor,
                modifier = Modifier.size(14.dp),
              )
              Spacer(modifier = Modifier.width(5.dp))
              Text(
                text =
                  "${summary.validCount}/${summary.totalCount} verified · " +
                    "${summary.expectedWidth}×${summary.expectedHeight} (5:7)",
                fontSize = 12.sp,
                color = statusColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
              )
            }
          }
        }
      }

      if (summary == null) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
          CircularProgressIndicator(color = ChampagneGold)
        }
      } else {
        LazyVerticalGrid(
          columns = GridCells.Fixed(3),
          contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 24.dp, top = 4.dp),
          horizontalArrangement = Arrangement.spacedBy(10.dp),
          verticalArrangement = Arrangement.spacedBy(12.dp),
          modifier = Modifier.fillMaxSize().testTag("asset_gallery_grid"),
        ) {
          items(summary.reports, key = { it.card.assetFileName }) { report ->
            val borderColor =
              if (report.isValid) ObsidianBorder else Color(0xFFEF4444).copy(alpha = 0.85f)
            Surface(
              shape = RoundedCornerShape(12.dp),
              color = ObsidianCard,
              border = BorderStroke(1.dp, borderColor),
              modifier =
                Modifier
                  .fillMaxWidth()
                  .clip(RoundedCornerShape(12.dp))
                  .clickable { previewReport = report }
                  .testTag("asset_card_${report.card.assetFileName}"),
            ) {
              Column(
                modifier = Modifier.padding(6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
              ) {
                AsyncImage(
                  model = "file:///android_asset/cards/${report.card.assetFileName}",
                  contentDescription = report.card.label,
                  contentScale = ContentScale.Fit,
                  modifier =
                    Modifier
                      .fillMaxWidth()
                      .aspectRatio(DetectedCardQuad.CARD_ASPECT_RATIO)
                      .clip(RoundedCornerShape(6.dp))
                      .background(Color(0xFF15171F)),
                )
                Spacer(modifier = Modifier.height(5.dp))
                Row(
                  modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp),
                  horizontalArrangement = Arrangement.SpaceBetween,
                  verticalAlignment = Alignment.CenterVertically,
                ) {
                  Text(
                    text = "${report.card.rank.cornerLabel}${report.card.suit.symbol}",
                    color = if (report.card.suit.isRed) Color(0xFFF87171) else SilverText,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                  )
                  Text(
                    text = if (report.isValid) "${report.width}×${report.height}" else "CUT/ERR",
                    color = if (report.isValid) MutedText else Color(0xFFEF4444),
                    fontSize = 10.sp,
                  )
                }
              }
            }
          }
        }
      }
    }

    val activePreview = previewReport
    if (activePreview != null) {
      Box(
        modifier =
          Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.92f))
            .clickable { previewReport = null }
            .padding(24.dp),
        contentAlignment = Alignment.Center,
      ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Column {
              Text(
                text = "${activePreview.card.label} (${activePreview.card.assetFileName})",
                color = SilverText,
                fontWeight = FontWeight.SemiBold,
                fontSize = 16.sp,
              )
              Text(
                text =
                  activePreview.issueReason
                    ?: "Verified ${activePreview.width}×${activePreview.height} (5:7)",
                color = if (activePreview.isValid) Color(0xFF22C55E) else Color(0xFFEF4444),
                fontSize = 13.sp,
              )
            }
            IconButton(
              onClick = { previewReport = null },
              modifier = Modifier.size(48.dp),
            ) {
              Icon(
                imageVector = Icons.Rounded.Close,
                contentDescription = "Close preview",
                tint = SilverText,
              )
            }
          }
          Spacer(modifier = Modifier.height(16.dp))
          AsyncImage(
            model = "file:///android_asset/cards/${activePreview.card.assetFileName}",
            contentDescription = activePreview.card.label,
            contentScale = ContentScale.Fit,
            modifier =
              Modifier
                .fillMaxWidth(0.82f)
                .aspectRatio(DetectedCardQuad.CARD_ASPECT_RATIO)
                .clip(RoundedCornerShape(10.dp)),
          )
        }
      }
    }
  }
}
