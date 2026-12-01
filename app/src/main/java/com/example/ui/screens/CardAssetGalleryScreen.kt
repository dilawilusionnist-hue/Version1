package com.example.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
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
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.example.magic.CardAssetValidator
import com.example.magic.MagicPipelineConstants
import com.example.magic.PipelineVerifier
import com.example.model.DetectedCardQuad
import com.example.model.PlayingCard
import com.example.ui.theme.ChampagneGold
import com.example.ui.theme.MutedText
import com.example.ui.theme.ObsidianBg
import com.example.ui.theme.ObsidianBorder
import com.example.ui.theme.ObsidianCard
import com.example.ui.theme.SilverText
import com.example.viewmodel.All52ProgressState

/**
 * Hidden "Test all 52" verification screen (long press on ARCANA title on Home):
 * Runs checks 7–12 across all 52 cards on `sample_blank_card_photo.jpg`, displays PASS/FAIL and
 * exact failure reasons per card, and exports `report.json` strictly into app-private `filesDir`.
 */
@Composable
fun CardAssetGalleryScreen(
  summary: CardAssetValidator.DeckValidationSummary?,
  all52State: All52ProgressState,
  statusMessage: String? = null,
  onClearStatus: () -> Unit = {},
  onExportReport: () -> Unit = {},
  onRerunAll52Test: () -> Unit,
  onBack: () -> Unit,
) {
  var previewItem by remember { mutableStateOf<PipelineVerifier.CardPipelineTestResult?>(null) }

  BackHandler {
    if (previewItem != null) {
      previewItem = null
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
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 12.dp),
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
          val deckSize = PlayingCard.ALL_DECK.size
          Text(
            text = "Test all $deckSize",
            style = MaterialTheme.typography.titleLarge,
            color = SilverText,
            fontWeight = FontWeight.SemiBold,
          )
          val report = all52State.report
          when {
            all52State.isRunning -> {
              Text(
                text = "Running checks ${all52State.completedCount}/$deckSize (${all52State.currentCard?.assetFileName ?: "…"})",
                fontSize = 12.sp,
                color = ChampagneGold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
              )
            }
            report != null -> {
              val statusColor = if (report.allPassed) Color(0xFF22C55E) else Color(0xFFEF4444)
              Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                  imageVector = if (report.allPassed) Icons.Rounded.CheckCircle else Icons.Rounded.Warning,
                  contentDescription = null,
                  tint = statusColor,
                  modifier = Modifier.size(14.dp),
                )
                Spacer(modifier = Modifier.width(5.dp))
                Text(
                  text =
                    "${report.passedCount}/${report.results.size} PASS · min SSIM ${"%.3f".format(report.minSsim)} · " +
                      "avg ${report.avgCardMs}ms",
                  fontSize = 12.sp,
                  color = statusColor,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis,
                )
              }
            }
            summary != null -> {
              Text(
                text = "Assets: ${summary.validCount}/${summary.totalCount} (${summary.expectedWidth}×${summary.expectedHeight})",
                fontSize = 12.sp,
                color = MutedText,
              )
            }
          }
        }
        IconButton(
          onClick = onExportReport,
          enabled = !all52State.isRunning && all52State.report != null,
          modifier = Modifier.size(48.dp).testTag("test_all_52_export_button"),
        ) {
          Icon(
            imageVector = Icons.Rounded.Download,
            contentDescription = "Export report.json to private storage",
            tint = if (!all52State.isRunning && all52State.report != null) ChampagneGold else MutedText,
          )
        }
        IconButton(
          onClick = onRerunAll52Test,
          enabled = !all52State.isRunning,
          modifier = Modifier.size(48.dp).testTag("test_all_52_rerun_button"),
        ) {
          Icon(
            imageVector = Icons.Rounded.Refresh,
            contentDescription = "Rerun Test all 52",
            tint = if (all52State.isRunning) MutedText else ChampagneGold,
          )
        }
      }

      if (statusMessage != null) {
        Surface(
          color = ObsidianCard,
          border = BorderStroke(1.dp, ChampagneGold.copy(alpha = 0.45f)),
          shape = RoundedCornerShape(10.dp),
          modifier =
            Modifier
              .fillMaxWidth()
              .padding(horizontal = 12.dp, vertical = 4.dp)
              .clickable { onClearStatus() }
              .testTag("test_all_52_status_banner"),
        ) {
          Text(
            text = statusMessage,
            color = ChampagneGold,
            fontSize = 11.sp,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
          )
        }
      }

      if (all52State.isRunning) {
        val deckSize = PlayingCard.ALL_DECK.size.toFloat()
        LinearProgressIndicator(
          progress = { (all52State.completedCount / deckSize).coerceIn(0f, 1f) },
          color = ChampagneGold,
          trackColor = ObsidianBorder,
          modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        )
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
          Column(horizontalAlignment = Alignment.CenterHorizontally) {
            CircularProgressIndicator(color = ChampagneGold)
            Spacer(modifier = Modifier.height(12.dp))
            Text(
              text = "Testing card ${all52State.completedCount}/${PlayingCard.ALL_DECK.size}…",
              color = SilverText,
              fontSize = 14.sp,
            )
          }
        }
      } else if (all52State.report != null) {
        val report = all52State.report
        LazyVerticalGrid(
          columns = GridCells.Fixed(3),
          contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 24.dp, top = 4.dp),
          horizontalArrangement = Arrangement.spacedBy(10.dp),
          verticalArrangement = Arrangement.spacedBy(12.dp),
          modifier = Modifier.fillMaxSize().testTag("asset_gallery_grid"),
        ) {
          items(report.results, key = { it.card.assetFileName }) { item ->
            val badgeColor = if (item.passed) Color(0xFF22C55E) else Color(0xFFEF4444)
            val borderColor = badgeColor.copy(alpha = if (item.passed) 0.55f else 0.92f)
            val thumbBitmap = remember(item.card.assetFileName) { item.outputFaceThumb.asImageBitmap() }

            Surface(
              shape = RoundedCornerShape(12.dp),
              color = ObsidianCard,
              border = BorderStroke(1.dp, borderColor),
              modifier =
                Modifier
                  .fillMaxWidth()
                  .clip(RoundedCornerShape(12.dp))
                  .clickable { previewItem = item }
                  .testTag("test52_card_${item.card.assetFileName}"),
            ) {
              Column(
                modifier = Modifier.padding(6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
              ) {
                Image(
                  bitmap = thumbBitmap,
                  contentDescription = item.card.label,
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
                    text = item.card.shortDisplay,
                    color = if (!item.card.isJoker && item.card.suit.isRed) Color(0xFFF87171) else SilverText,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                  )
                  Text(
                    text = if (item.passed) "PASS ${"%.2f".format(item.ssim)}" else "FAIL ${"%.2f".format(item.ssim)}",
                    color = badgeColor,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                  )
                }
                if (!item.failureReason.isNullOrBlank()) {
                  Text(
                    text = item.failureReason,
                    color = Color(0xFFFCA5A5),
                    fontSize = 9.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp),
                  )
                }
              }
            }
          }
        }
      }
    }

    val active = previewItem
    if (active != null) {
      val activeImg = remember(active.card.assetFileName) { active.outputFaceThumb.asImageBitmap() }
      Box(
        modifier =
          Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.92f))
            .clickable { previewItem = null }
            .padding(24.dp),
        contentAlignment = Alignment.Center,
      ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Column(modifier = Modifier.weight(1f)) {
              Text(
                text = "${active.card.label} (${active.card.assetFileName})",
                color = SilverText,
                fontWeight = FontWeight.SemiBold,
                fontSize = 16.sp,
              )
              Text(
                text =
                  "${if (active.passed) "PASS" else "FAIL"} · SSIM ${"%.4f".format(active.ssim)} · " +
                    "cov=${if (active.coverageOk) "OK" else "FAIL"} · " +
                    "edge=${if (active.edgeSmoothOk) "OK" else "FAIL"} · " +
                    "halo=${if (active.haloFreeOk) "OK" else "FAIL"}",
                color = if (active.passed) Color(0xFF22C55E) else Color(0xFFEF4444),
                fontSize = 11.sp,
              )
              if (!active.failureReason.isNullOrBlank()) {
                Text(
                  text = "Reason: ${active.failureReason}",
                  color = Color(0xFFFCA5A5),
                  fontSize = 11.sp,
                )
              }
              Text(
                text = active.timings.formatCompact(),
                color = MutedText,
                fontSize = 11.sp,
              )
            }
            IconButton(
              onClick = { previewItem = null },
              modifier = Modifier.size(48.dp),
            ) {
              Icon(
                imageVector = Icons.Rounded.Close,
                contentDescription = "Close preview",
                tint = SilverText,
              )
            }
          }
          Spacer(modifier = Modifier.height(14.dp))
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
          ) {
            Column(
              modifier = Modifier.weight(1f),
              horizontalAlignment = Alignment.CenterHorizontally,
            ) {
              Text("Composited Output", color = MutedText, fontSize = 11.sp)
              Spacer(modifier = Modifier.height(6.dp))
              Image(
                bitmap = activeImg,
                contentDescription = "Composited ${active.card.label}",
                contentScale = ContentScale.Fit,
                modifier =
                  Modifier
                    .fillMaxWidth()
                    .aspectRatio(DetectedCardQuad.CARD_ASPECT_RATIO)
                    .clip(RoundedCornerShape(8.dp)),
              )
            }
            Column(
              modifier = Modifier.weight(1f),
              horizontalAlignment = Alignment.CenterHorizontally,
            ) {
              Text("Source Asset", color = MutedText, fontSize = 11.sp)
              Spacer(modifier = Modifier.height(6.dp))
              AsyncImage(
                model = "file:///android_asset/cards/${active.card.assetFileName}",
                contentDescription = "Original ${active.card.label}",
                contentScale = ContentScale.Fit,
                modifier =
                  Modifier
                    .fillMaxWidth()
                    .aspectRatio(DetectedCardQuad.CARD_ASPECT_RATIO)
                    .clip(RoundedCornerShape(8.dp)),
              )
            }
          }
          Spacer(modifier = Modifier.height(14.dp))
          val indexCrop = remember(active.card.assetFileName) {
            android.graphics.Bitmap.createBitmap(
              active.outputFaceThumb,
              0,
              0,
              (active.outputFaceThumb.width * 0.28f).toInt().coerceAtLeast(16),
              (active.outputFaceThumb.height * 0.28f).toInt().coerceAtLeast(16),
            ).asImageBitmap()
          }
          val pipCrop = remember(active.card.assetFileName) {
            android.graphics.Bitmap.createBitmap(
              active.outputFaceThumb,
              (active.outputFaceThumb.width * 0.34f).toInt(),
              (active.outputFaceThumb.height * 0.34f).toInt(),
              (active.outputFaceThumb.width * 0.32f).toInt().coerceAtLeast(16),
              (active.outputFaceThumb.height * 0.32f).toInt().coerceAtLeast(16),
            ).asImageBitmap()
          }
          val edgeCrop = remember(active.card.assetFileName) {
            android.graphics.Bitmap.createBitmap(
              active.outputFaceThumb,
              0,
              (active.outputFaceThumb.height * 0.42f).toInt(),
              (active.outputFaceThumb.width * 0.26f).toInt().coerceAtLeast(16),
              (active.outputFaceThumb.height * 0.34f).toInt().coerceAtLeast(16),
            ).asImageBitmap()
          }
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
          ) {
            listOf(
              "Index Corner" to indexCrop,
              "Pip / Art" to pipCrop,
              "Card Edge" to edgeCrop,
            ).forEach { (cropTitle, cropImg) ->
              Column(
                modifier = Modifier.weight(1f),
                horizontalAlignment = Alignment.CenterHorizontally,
              ) {
                Text(cropTitle, color = MutedText, fontSize = 10.sp)
                Spacer(modifier = Modifier.height(4.dp))
                Image(
                  bitmap = cropImg,
                  contentDescription = cropTitle,
                  contentScale = ContentScale.Crop,
                  modifier =
                    Modifier
                      .fillMaxWidth()
                      .height(74.dp)
                      .clip(RoundedCornerShape(8.dp)),
                )
              }
            }
          }
        }
      }
    }
  }
}
