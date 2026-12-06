package com.example.ui.screens

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Lightbulb
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material.icons.rounded.ZoomIn
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.guide.GuideActionLink
import com.example.guide.GuideChecklistItem
import com.example.guide.GuideContentRepository
import com.example.guide.GuideCopySnippet
import com.example.guide.GuideLanguage
import com.example.guide.GuideStepSpec
import com.example.guide.LocalizedText
import com.example.guide.TutorialCallout
import com.example.model.PasscodeParser
import com.example.ui.theme.ChampagneGold
import com.example.ui.theme.CrimsonSuit
import com.example.ui.theme.MutedText
import com.example.ui.theme.ObsidianBg
import com.example.ui.theme.ObsidianBorder
import com.example.ui.theme.ObsidianCard
import com.example.ui.theme.ObsidianCardElevated
import com.example.ui.theme.ObsidianSurface
import com.example.ui.theme.SilverText
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
fun GuideScreen(
  language: GuideLanguage,
  showDontShowAgainOption: Boolean,
  dontShowAgainChecked: Boolean,
  onToggleDontShowAgain: (Boolean) -> Unit,
  onSelectLanguage: (GuideLanguage) -> Unit,
  completedChecklistIds: Set<String> = emptySet(),
  onToggleChecklistItem: (String) -> Unit = {},
  onClose: () -> Unit,
) {
  BackHandler { onClose() }

  val context = LocalContext.current
  val clipboardManager = LocalClipboardManager.current
  val uriHandler = LocalUriHandler.current
  val steps = GuideContentRepository.STEPS
  val pagerState = rememberPagerState(initialPage = 0, pageCount = { steps.size })
  val scope = rememberCoroutineScope()

  val jsonCallouts = remember { GuideContentRepository.loadStepsJsonOverrides(context) }
  var zoomedStepIndex by rememberSaveable { mutableStateOf<Int?>(null) }
  var copiedSnippetKey by remember { mutableStateOf<String?>(null) }

  val layoutDir = if (language == GuideLanguage.AR) LayoutDirection.Rtl else LayoutDirection.Ltr

  CompositionLocalProvider(LocalLayoutDirection provides layoutDir) {
    Box(
      modifier =
        Modifier
          .fillMaxSize()
          .background(ObsidianBg)
          .statusBarsPadding()
          .navigationBarsPadding()
          .testTag("guide_screen"),
    ) {
      Column(modifier = Modifier.fillMaxSize()) {
        // Top Header: Close X, Step indicator (e.g. 3/12), Language EN / AR switch
        Row(
          modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.SpaceBetween,
        ) {
          IconButton(
            onClick = onClose,
            modifier = Modifier.size(48.dp).testTag("guide_close_button"),
          ) {
            Icon(
              imageVector = Icons.Rounded.Close,
              contentDescription = if (language == GuideLanguage.AR) "إغلاق" else "Close guide",
              tint = SilverText,
            )
          }

          Surface(
            shape = RoundedCornerShape(50),
            color = ObsidianCardElevated,
            border = BorderStroke(1.dp, ChampagneGold.copy(alpha = 0.45f)),
            modifier = Modifier.testTag("guide_step_counter"),
          ) {
            Text(
              text = "${pagerState.currentPage + 1}/${steps.size}",
              style = MaterialTheme.typography.labelLarge,
              color = ChampagneGold,
              fontWeight = FontWeight.Bold,
              modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
            )
          }

          // EN / AR Switcher
          Surface(
            shape = RoundedCornerShape(50),
            color = ObsidianCardElevated,
            border = BorderStroke(1.dp, ObsidianBorder),
          ) {
            Row(modifier = Modifier.padding(3.dp)) {
              listOf(
                GuideLanguage.EN to "EN",
                GuideLanguage.AR to "AR",
              ).forEach { (langOption, label) ->
                val active = language == langOption
                Box(
                  modifier =
                    Modifier
                      .clip(RoundedCornerShape(50))
                      .background(if (active) ChampagneGold else Color.Transparent)
                      .clickable { onSelectLanguage(langOption) }
                      .padding(horizontal = 11.dp, vertical = 6.dp)
                      .testTag(if (langOption == GuideLanguage.EN) "guide_lang_en" else "guide_lang_ar"),
                  contentAlignment = Alignment.Center,
                ) {
                  Text(
                    text = label,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (active) ObsidianBg else SilverText,
                  )
                }
              }
            }
          }
        }

        // Main Horizontal Pager
        HorizontalPager(
          state = pagerState,
          modifier = Modifier.weight(1f).fillMaxWidth(),
        ) { pageIdx ->
          val step = steps[pageIdx]
          val callouts = remember(step, language, jsonCallouts) {
            step.calloutsFor(language, jsonCallouts)
          }
          val assetBmp = remember(step.imageAssetName) {
            GuideContentRepository.loadStepAssetBitmap(context, step.imageAssetName)
          }

          Column(
            modifier =
              Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
          ) {
            Column(
              modifier = Modifier.widthIn(max = 580.dp).fillMaxWidth(),
              horizontalAlignment = Alignment.CenterHorizontally,
            ) {
              Text(
                text = step.title.get(language),
                style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                color = ChampagneGold,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().testTag("guide_step_title"),
              )

              Spacer(modifier = Modifier.height(14.dp))

              // Phone bezel illustration with numbered callouts + arrows; tap to zoom fullscreen
              Box(
                modifier =
                  Modifier
                    .widthIn(max = 228.dp)
                    .fillMaxWidth(0.64f)
                    .aspectRatio(9f / 16f)
                    .clip(RoundedCornerShape(24.dp))
                    .clickable { zoomedStepIndex = pageIdx }
                    .testTag("guide_illustration_${step.number}"),
              ) {
                PhoneTutorialIllustration(
                  step = step,
                  language = language,
                  assetBitmap = assetBmp,
                  callouts = callouts,
                  modifier = Modifier.fillMaxSize(),
                )
                Surface(
                  shape = CircleShape,
                  color = Color.Black.copy(alpha = 0.65f),
                  border = BorderStroke(1.dp, ChampagneGold.copy(alpha = 0.6f)),
                  modifier = Modifier.align(Alignment.BottomEnd).padding(8.dp).size(30.dp),
                ) {
                  Box(contentAlignment = Alignment.Center) {
                    Icon(
                      imageVector = Icons.Rounded.ZoomIn,
                      contentDescription = if (language == GuideLanguage.AR) "تكبير" else "Zoom image",
                      tint = ChampagneGold,
                      modifier = Modifier.size(16.dp),
                    )
                  }
                }
              }

              // Numbered callout legend strip
              if (callouts.isNotEmpty()) {
                Spacer(modifier = Modifier.height(10.dp))
                FlowRow(
                  horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                  verticalArrangement = Arrangement.spacedBy(6.dp),
                  modifier = Modifier.fillMaxWidth(),
                ) {
                  callouts.forEachIndexed { idx, c ->
                    Surface(
                      shape = RoundedCornerShape(50),
                      color = ObsidianCardElevated,
                      border = BorderStroke(1.dp, ChampagneGold.copy(alpha = 0.35f)),
                    ) {
                      Row(
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                      ) {
                        Box(
                          modifier = Modifier.size(16.dp).clip(CircleShape).background(ChampagneGold),
                          contentAlignment = Alignment.Center,
                        ) {
                          Text(
                            text = "${idx + 1}",
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            color = ObsidianBg,
                          )
                        }
                        Spacer(modifier = Modifier.width(5.dp))
                        Text(
                          text = c.label,
                          fontSize = 11.sp,
                          color = SilverText,
                        )
                      }
                    }
                  }
                }
              }

              Spacer(modifier = Modifier.height(14.dp))

              Surface(
                shape = RoundedCornerShape(18.dp),
                color = ObsidianCard,
                border = BorderStroke(1.dp, ObsidianBorder),
                modifier = Modifier.fillMaxWidth(),
              ) {
                Text(
                  text = step.body.get(language),
                  style = MaterialTheme.typography.bodyMedium.copy(lineHeight = 22.sp),
                  color = SilverText,
                  modifier = Modifier.padding(16.dp),
                )
              }

              val tipObj = step.tip
              if (tipObj != null) {
                Spacer(modifier = Modifier.height(10.dp))
                Surface(
                  shape = RoundedCornerShape(16.dp),
                  color = Color(0xFF261F10),
                  border = BorderStroke(1.dp, ChampagneGold.copy(alpha = 0.5f)),
                  modifier = Modifier.fillMaxWidth(),
                ) {
                  Row(
                    modifier = Modifier.padding(14.dp),
                    verticalAlignment = Alignment.Top,
                  ) {
                    Icon(
                      imageVector = Icons.Rounded.Lightbulb,
                      contentDescription = null,
                      tint = ChampagneGold,
                      modifier = Modifier.size(18.dp).padding(top = 2.dp),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Column {
                      Text(
                        text = if (language == GuideLanguage.AR) "نصيحة" else "Tip",
                        style = MaterialTheme.typography.labelLarge,
                        color = ChampagneGold,
                        fontWeight = FontWeight.Bold,
                      )
                      Spacer(modifier = Modifier.height(2.dp))
                      Text(
                        text = tipObj.get(language),
                        style = MaterialTheme.typography.bodySmall.copy(lineHeight = 19.sp),
                        color = SilverText.copy(alpha = 0.92f),
                      )
                    }
                  }
                }
              }

              // Rich interactive walkthrough sections (ONLY attached on IG & FB setup steps 9 & 10)
              if (
                step.moreDetails != null ||
                  step.actionLinks.isNotEmpty() ||
                  step.copySnippets.isNotEmpty() ||
                  step.checklistItems.isNotEmpty()
              ) {
                var expandedMore by rememberSaveable(step.number) { mutableStateOf(false) }

                val detailsObj: LocalizedText? = step.moreDetails
                if (detailsObj != null) {
                  Spacer(modifier = Modifier.height(10.dp))
                  Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = ObsidianCardElevated,
                    border = BorderStroke(1.dp, ObsidianBorder),
                    modifier = Modifier.fillMaxWidth(),
                  ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                      Row(
                        modifier =
                          Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .clickable { expandedMore = !expandedMore }
                            .padding(horizontal = 14.dp)
                            .testTag("guide_more_details_toggle_${step.number}"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                      ) {
                        Text(
                          text = if (language == GuideLanguage.AR) "تفاصيل إضافية" else "More details",
                          style = MaterialTheme.typography.labelLarge,
                          color = ChampagneGold,
                          fontWeight = FontWeight.Bold,
                        )
                        Icon(
                          imageVector = if (expandedMore) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                          contentDescription = if (language == GuideLanguage.AR) "عرض المزيد" else "Toggle details",
                          tint = ChampagneGold,
                        )
                      }
                      AnimatedVisibility(visible = expandedMore) {
                        Text(
                          text = detailsObj.get(language),
                          style = MaterialTheme.typography.bodySmall.copy(lineHeight = 20.sp),
                          color = SilverText.copy(alpha = 0.92f),
                          modifier = Modifier.padding(start = 14.dp, end = 14.dp, bottom = 14.dp),
                        )
                      }
                    }
                  }
                }

                if (step.actionLinks.isNotEmpty()) {
                  Spacer(modifier = Modifier.height(10.dp))
                  FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                  ) {
                    step.actionLinks.forEachIndexed { idx: Int, link: GuideActionLink ->
                      OutlinedButton(
                        onClick = { runCatching { uriHandler.openUri(link.url) } },
                        border = BorderStroke(1.dp, ChampagneGold.copy(alpha = 0.65f)),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.height(48.dp).testTag("guide_link_${step.number}_$idx"),
                      ) {
                        Icon(
                          imageVector = Icons.Rounded.OpenInNew,
                          contentDescription = null,
                          tint = ChampagneGold,
                          modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                          text = link.label.get(language),
                          color = SilverText,
                          fontSize = 12.sp,
                          maxLines = 1,
                          overflow = TextOverflow.Ellipsis,
                        )
                      }
                    }
                  }
                }

                if (step.copySnippets.isNotEmpty()) {
                  Spacer(modifier = Modifier.height(10.dp))
                  Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    step.copySnippets.forEachIndexed { idx: Int, snippet: GuideCopySnippet ->
                      val snipKey = "${step.number}_$idx"
                      val isCopied = copiedSnippetKey == snipKey
                      Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = ObsidianCard,
                        border = BorderStroke(1.dp, if (isCopied) Color(0xFF22C55E) else ObsidianBorder),
                        modifier = Modifier.fillMaxWidth(),
                      ) {
                        Row(
                          modifier =
                            Modifier
                              .fillMaxWidth()
                              .height(48.dp)
                              .clickable {
                                clipboardManager.setText(AnnotatedString(snippet.value))
                                copiedSnippetKey = snipKey
                              }
                              .padding(horizontal = 12.dp)
                              .testTag("guide_copy_${step.number}_$idx"),
                          verticalAlignment = Alignment.CenterVertically,
                          horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                          Column(modifier = Modifier.weight(1f)) {
                            Text(
                              text = snippet.label.get(language),
                              style = MaterialTheme.typography.labelMedium,
                              color = ChampagneGold,
                              fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                              text = snippet.value,
                              fontSize = 11.sp,
                              color = MutedText,
                              maxLines = 1,
                              overflow = TextOverflow.Ellipsis,
                            )
                          }
                          Spacer(modifier = Modifier.width(8.dp))
                          Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                              imageVector = if (isCopied) Icons.Rounded.CheckCircle else Icons.Rounded.ContentCopy,
                              contentDescription = if (language == GuideLanguage.AR) "نسخ" else "Copy",
                              tint = if (isCopied) Color(0xFF22C55E) else ChampagneGold,
                              modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                              text =
                                when {
                                  isCopied && language == GuideLanguage.AR -> "تم النسخ"
                                  isCopied -> "Copied"
                                  language == GuideLanguage.AR -> "نسخ"
                                  else -> "Copy"
                                },
                              fontSize = 11.sp,
                              color = if (isCopied) Color(0xFF22C55E) else ChampagneGold,
                              fontWeight = FontWeight.Bold,
                            )
                          }
                        }
                      }
                    }
                  }
                }

                if (step.checklistItems.isNotEmpty()) {
                  Spacer(modifier = Modifier.height(10.dp))
                  Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = ObsidianCard,
                    border = BorderStroke(1.dp, ChampagneGold.copy(alpha = 0.4f)),
                    modifier = Modifier.fillMaxWidth(),
                  ) {
                    Column(modifier = Modifier.fillMaxWidth().padding(12.dp)) {
                      Text(
                        text = if (language == GuideLanguage.AR) "قائمة التحقق التفاعلية" else "Setup Checklist",
                        style = MaterialTheme.typography.labelLarge,
                        color = ChampagneGold,
                        fontWeight = FontWeight.Bold,
                      )
                      Spacer(modifier = Modifier.height(4.dp))
                      step.checklistItems.forEach { item: GuideChecklistItem ->
                        val checked = item.id in completedChecklistIds
                        Row(
                          verticalAlignment = Alignment.CenterVertically,
                          modifier =
                            Modifier
                              .fillMaxWidth()
                              .height(48.dp)
                              .clip(RoundedCornerShape(10.dp))
                              .clickable { onToggleChecklistItem(item.id) }
                              .testTag("guide_checklist_${item.id}"),
                        ) {
                          Checkbox(
                            checked = checked,
                            onCheckedChange = { onToggleChecklistItem(item.id) },
                            colors =
                              CheckboxDefaults.colors(
                                checkedColor = ChampagneGold,
                                uncheckedColor = MutedText,
                                checkmarkColor = ObsidianBg,
                              ),
                          )
                          val itemLabelText: String = item.label.get(language)
                          Text(
                            text = itemLabelText,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (checked) ChampagneGold else SilverText,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                          )
                        }
                      }
                    }
                  }
                }
              }

              Spacer(modifier = Modifier.height(16.dp))
            }
          }
        }

        // Footer: Dots, optional "Don't show again", Skip / Back / Next / Done
        Surface(
          color = ObsidianSurface,
          border = BorderStroke(1.dp, ObsidianBorder),
          modifier = Modifier.fillMaxWidth(),
        ) {
          Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
          ) {
            // Page Dots
            Row(
              horizontalArrangement = Arrangement.spacedBy(6.dp),
              verticalAlignment = Alignment.CenterVertically,
            ) {
              repeat(steps.size) { idx ->
                val isCurrent = idx == pagerState.currentPage
                Box(
                  modifier =
                    Modifier
                      .size(width = if (isCurrent) 18.dp else 7.dp, height = 7.dp)
                      .clip(CircleShape)
                      .background(if (isCurrent) ChampagneGold else ObsidianBorder)
                      .clickable {
                        scope.launch { pagerState.animateScrollToPage(idx) }
                      },
                )
              }
            }

            if (showDontShowAgainOption) {
              Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier =
                  Modifier
                    .padding(top = 4.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .clickable { onToggleDontShowAgain(!dontShowAgainChecked) }
                    .padding(horizontal = 6.dp),
              ) {
                Checkbox(
                  checked = dontShowAgainChecked,
                  onCheckedChange = onToggleDontShowAgain,
                  colors =
                    CheckboxDefaults.colors(
                      checkedColor = ChampagneGold,
                      uncheckedColor = MutedText,
                      checkmarkColor = ObsidianBg,
                    ),
                  modifier = Modifier.testTag("guide_dont_show_again_checkbox"),
                )
                Text(
                  text = if (language == GuideLanguage.AR) "عدم الإظهار مجدداً" else "Don't show again",
                  style = MaterialTheme.typography.bodySmall,
                  color = SilverText,
                )
              }
            }

            Spacer(modifier = Modifier.height(6.dp))

            val isFirst = pagerState.currentPage == 0
            val isLast = pagerState.currentPage == steps.lastIndex
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.SpaceBetween,
              verticalAlignment = Alignment.CenterVertically,
            ) {
              TextButton(
                onClick = onClose,
                modifier = Modifier.height(48.dp).testTag("guide_skip_button"),
              ) {
                Text(
                  text = if (language == GuideLanguage.AR) "تخطي" else "Skip",
                  color = MutedText,
                )
              }

              Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                  onClick = {
                    if (!isFirst) {
                      scope.launch { pagerState.animateScrollToPage(pagerState.currentPage - 1) }
                    }
                  },
                  enabled = !isFirst,
                  border = BorderStroke(1.dp, if (isFirst) ObsidianBorder.copy(alpha = 0.4f) else ObsidianBorder),
                  shape = RoundedCornerShape(12.dp),
                  modifier = Modifier.height(48.dp).testTag("guide_back_button"),
                ) {
                  Text(
                    text = if (language == GuideLanguage.AR) "السابق" else "Back",
                    color = if (isFirst) MutedText.copy(alpha = 0.4f) else SilverText,
                  )
                }

                Button(
                  onClick = {
                    if (isLast) {
                      onClose()
                    } else {
                      scope.launch { pagerState.animateScrollToPage(pagerState.currentPage + 1) }
                    }
                  },
                  colors =
                    ButtonDefaults.buttonColors(
                      containerColor = ChampagneGold,
                      contentColor = ObsidianBg,
                    ),
                  shape = RoundedCornerShape(12.dp),
                  modifier = Modifier.height(48.dp).testTag("guide_next_button"),
                ) {
                  Text(
                    text =
                      when {
                        isLast && language == GuideLanguage.AR -> "تم"
                        isLast -> "Done"
                        language == GuideLanguage.AR -> "التالي"
                        else -> "Next"
                      },
                    fontWeight = FontWeight.Bold,
                  )
                }
              }
            }
          }
        }
      }

      // Full-screen zoom modal when user taps any illustration
      val zoomIdx = zoomedStepIndex
      if (zoomIdx != null && zoomIdx in steps.indices) {
        val zStep = steps[zoomIdx]
        val zCallouts = remember(zStep, language, jsonCallouts) {
          zStep.calloutsFor(language, jsonCallouts)
        }
        val zBmp = remember(zStep.imageAssetName) {
          GuideContentRepository.loadStepAssetBitmap(context, zStep.imageAssetName)
        }
        ZoomableIllustrationDialog(
          step = zStep,
          language = language,
          assetBitmap = zBmp,
          callouts = zCallouts,
          onDismiss = { zoomedStepIndex = null },
        )
      }
    }
  }
}

@Composable
private fun ZoomableIllustrationDialog(
  step: GuideStepSpec,
  language: GuideLanguage,
  assetBitmap: Bitmap?,
  callouts: List<TutorialCallout>,
  onDismiss: () -> Unit,
) {
  var scale by remember { mutableFloatStateOf(1f) }
  var offset by remember { mutableStateOf(Offset.Zero) }

  Dialog(
    onDismissRequest = onDismiss,
    properties = DialogProperties(usePlatformDefaultWidth = false),
  ) {
    Box(
      modifier =
        Modifier
          .fillMaxSize()
          .background(Color.Black.copy(alpha = 0.96f))
          .testTag("guide_zoom_dialog"),
    ) {
      Box(
        modifier =
          Modifier
            .fillMaxSize()
            .pointerInput(step.number) {
              detectTapGestures(
                onDoubleTap = {
                  if (scale > 1.2f) {
                    scale = 1f
                    offset = Offset.Zero
                  } else {
                    scale = 2.2f
                  }
                },
              )
            }
            .pointerInput(step.number) {
              detectTransformGestures { _, pan, zoom, _ ->
                val next = (scale * zoom).coerceIn(1f, 3.5f)
                scale = next
                offset = if (next > 1.02f) offset + pan else Offset.Zero
              }
            },
        contentAlignment = Alignment.Center,
      ) {
        Box(
          modifier =
            Modifier
              .fillMaxWidth(0.84f)
              .aspectRatio(9f / 16f)
              .graphicsLayer {
                scaleX = scale
                scaleY = scale
                translationX = offset.x
                translationY = offset.y
              },
        ) {
          PhoneTutorialIllustration(
            step = step,
            language = language,
            assetBitmap = assetBitmap,
            callouts = callouts,
            modifier = Modifier.fillMaxSize(),
          )
        }
      }

      IconButton(
        onClick = onDismiss,
        modifier =
          Modifier
            .align(Alignment.TopEnd)
            .statusBarsPadding()
            .padding(16.dp)
            .size(48.dp)
            .background(Color.Black.copy(alpha = 0.6f), CircleShape)
            .testTag("guide_zoom_close_button"),
      ) {
        Icon(
          imageVector = Icons.Rounded.Close,
          contentDescription = "Close zoom",
          tint = Color.White,
        )
      }
    }
  }
}

@Composable
private fun PhoneTutorialIllustration(
  step: GuideStepSpec,
  language: GuideLanguage,
  assetBitmap: Bitmap?,
  callouts: List<TutorialCallout>,
  modifier: Modifier = Modifier,
) {
  Surface(
    shape = RoundedCornerShape(24.dp),
    color = ObsidianCard,
    border = BorderStroke(2.dp, ChampagneGold.copy(alpha = 0.55f)),
    shadowElevation = 8.dp,
    modifier = modifier,
  ) {
    // Always keep internal screenshot & coordinate callouts LTR so x/y% match exact positions
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
      Box(modifier = Modifier.fillMaxSize().clip(RoundedCornerShape(22.dp)).background(ObsidianBg)) {
        if (assetBitmap != null) {
          Image(
            bitmap = assetBitmap.asImageBitmap(),
            contentDescription = step.title.get(language),
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
          )
        } else {
          MockScreenIllustration(stepNumber = step.number, modifier = Modifier.fillMaxSize())
        }

        // Gold numbered callout badges + pointer arrows rendered on top
        Canvas(modifier = Modifier.fillMaxSize()) {
          callouts.forEach { callout ->
            val targetX = (callout.xPercent / 100f) * size.width
            val targetY = (callout.yPercent / 100f) * size.height
            val badgeCenterX =
              (targetX + if (targetX < size.width * 0.5f) -14.dp.toPx() else 14.dp.toPx())
                .coerceIn(14.dp.toPx(), size.width - 14.dp.toPx())
            val badgeCenterY =
              (targetY - 16.dp.toPx()).coerceIn(14.dp.toPx(), size.height - 14.dp.toPx())

            val start = Offset(badgeCenterX, badgeCenterY)
            val end = Offset(targetX, targetY)
            drawLine(
              color = ChampagneGold,
              start = start,
              end = end,
              strokeWidth = 1.8.dp.toPx(),
            )
            // Arrow head
            val angle = atan2((end.y - start.y).toDouble(), (end.x - start.x).toDouble())
            val headLen = 6.dp.toPx()
            val a1 = angle - Math.PI / 6.0
            val a2 = angle + Math.PI / 6.0
            drawLine(
              color = ChampagneGold,
              start = end,
              end = Offset((end.x - headLen * cos(a1)).toFloat(), (end.y - headLen * sin(a1)).toFloat()),
              strokeWidth = 1.8.dp.toPx(),
            )
            drawLine(
              color = ChampagneGold,
              start = end,
              end = Offset((end.x - headLen * cos(a2)).toFloat(), (end.y - headLen * sin(a2)).toFloat()),
              strokeWidth = 1.8.dp.toPx(),
            )
            drawCircle(
              color = ChampagneGold,
              radius = 3.dp.toPx(),
              center = end,
            )
          }
        }

        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
          callouts.forEachIndexed { idx, callout ->
            val targetXPx = with(androidx.compose.ui.platform.LocalDensity.current) {
              ((callout.xPercent / 100f) * maxWidth.toPx())
            }
            val targetYPx = with(androidx.compose.ui.platform.LocalDensity.current) {
              ((callout.yPercent / 100f) * maxHeight.toPx())
            }
            val shiftX = with(androidx.compose.ui.platform.LocalDensity.current) {
              if (callout.xPercent < 50f) (-14).dp.toPx() else 14.dp.toPx()
            }
            val shiftY = with(androidx.compose.ui.platform.LocalDensity.current) { (-16).dp.toPx() }
            val badgeRadius = with(androidx.compose.ui.platform.LocalDensity.current) { 10.dp.toPx() }
            val maxWPx = with(androidx.compose.ui.platform.LocalDensity.current) { maxWidth.toPx() }
            val maxHPx = with(androidx.compose.ui.platform.LocalDensity.current) { maxHeight.toPx() }
            val cx = (targetXPx + shiftX).coerceIn(badgeRadius + 4f, maxWPx - badgeRadius - 4f)
            val cy = (targetYPx + shiftY).coerceIn(badgeRadius + 4f, maxHPx - badgeRadius - 4f)

            Box(
              modifier =
                Modifier
                  .offset { IntOffset((cx - badgeRadius).roundToInt(), (cy - badgeRadius).roundToInt()) }
                  .size(20.dp)
                  .clip(CircleShape)
                  .background(ChampagneGold)
                  .border(1.5.dp, ObsidianBg, CircleShape),
              contentAlignment = Alignment.Center,
            ) {
              Text(
                text = "${idx + 1}",
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                color = ObsidianBg,
              )
            }
          }
        }

        // Top speaker notch inside phone bezel
        Box(
          modifier =
            Modifier
              .align(Alignment.TopCenter)
              .padding(top = 6.dp)
              .width(36.dp)
              .height(4.dp)
              .clip(CircleShape)
              .background(Color.White.copy(alpha = 0.2f)),
        )
      }
    }
  }
}

@Composable
private fun MockScreenIllustration(
  stepNumber: Int,
  modifier: Modifier = Modifier,
) {
  when (stepNumber) {
    1 -> {
      // Home screen mock
      Column(
        modifier = modifier.background(ObsidianBg).padding(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
      ) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
          Box(
            modifier =
              Modifier
                .size(20.dp)
                .clip(CircleShape)
                .background(ObsidianCardElevated)
                .border(1.dp, ChampagneGold, CircleShape),
            contentAlignment = Alignment.Center,
          ) {
            Text("?", fontSize = 11.sp, color = ChampagneGold, fontWeight = FontWeight.Bold)
          }
        }
        Spacer(modifier = Modifier.height(6.dp))
        Icon(Icons.Rounded.AutoAwesome, contentDescription = null, tint = ChampagneGold, modifier = Modifier.size(18.dp))
        Text("MIND-PRINT", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = SilverText, letterSpacing = 1.5.sp)
        Spacer(modifier = Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth().height(72.dp)) {
          Box(
            modifier =
              Modifier
                .weight(1f)
                .fillMaxHeight()
                .clip(RoundedCornerShape(10.dp))
                .background(Brush.verticalGradient(listOf(Color(0xFF2B210B), ObsidianCard)))
                .border(1.dp, ChampagneGold.copy(alpha = 0.6f), RoundedCornerShape(10.dp)),
            contentAlignment = Alignment.Center,
          ) {
            Icon(Icons.Rounded.CameraAlt, contentDescription = null, tint = ChampagneGold, modifier = Modifier.size(20.dp))
          }
          Box(
            modifier =
              Modifier
                .weight(1f)
                .fillMaxHeight()
                .clip(RoundedCornerShape(10.dp))
                .background(ObsidianCardElevated)
                .border(1.dp, ObsidianBorder, RoundedCornerShape(10.dp)),
            contentAlignment = Alignment.Center,
          ) {
            Icon(Icons.Rounded.Tune, contentDescription = null, tint = SilverText, modifier = Modifier.size(20.dp))
          }
        }
        Spacer(modifier = Modifier.height(10.dp))
        Box(
          modifier =
            Modifier
              .clip(RoundedCornerShape(50))
              .background(Color(0xFF22C55E).copy(alpha = 0.16f))
              .border(1.dp, Color(0xFF22C55E), RoundedCornerShape(50))
              .padding(horizontal = 10.dp, vertical = 4.dp),
        ) {
          Text("Online / Offline", fontSize = 8.sp, color = Color(0xFF22C55E))
        }
      }
    }

    2 -> {
      // Blank white card on dark matte background
      Box(
        modifier = modifier.background(Color(0xFF131417)),
        contentAlignment = Alignment.Center,
      ) {
        Box(
          modifier =
            Modifier
              .fillMaxWidth(0.56f)
              .aspectRatio(5f / 7f)
              .clip(RoundedCornerShape(10.dp))
              .background(Color(0xFFF6F6F4))
              .border(1.dp, Color.White, RoundedCornerShape(10.dp)),
        )
        Box(
          modifier =
            Modifier
              .align(Alignment.BottomCenter)
              .padding(bottom = 26.dp)
              .size(width = 48.dp, height = 22.dp)
              .clip(RoundedCornerShape(12.dp))
              .background(Color(0xFFD5A98E)),
        )
      }
    }

    3 -> {
      // Lock screen keypad mock
      Column(
        modifier =
          modifier
            .background(Brush.verticalGradient(listOf(Color(0xFF1A1722), Color.Black)))
            .padding(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
      ) {
        Icon(Icons.Rounded.Lock, contentDescription = null, tint = Color.White, modifier = Modifier.size(14.dp))
        Text("12:00", fontSize = 20.sp, color = Color.White, fontWeight = FontWeight.Light)
        Spacer(modifier = Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
          repeat(4) { i ->
            Box(
              modifier =
                Modifier
                  .size(7.dp)
                  .clip(CircleShape)
                  .background(if (i < 2) Color.White else Color.White.copy(alpha = 0.3f)),
            )
          }
        }
        Spacer(modifier = Modifier.height(10.dp))
        val rows = listOf(listOf("1", "2", "3"), listOf("4", "5", "6"), listOf("7", "8", "9"), listOf("", "0", "⌫"))
        rows.forEach { row ->
          Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 3.dp)) {
            row.forEach { d ->
              if (d.isEmpty()) {
                Spacer(modifier = Modifier.size(22.dp))
              } else {
                Box(
                  modifier =
                    Modifier
                      .size(22.dp)
                      .clip(CircleShape)
                      .background(Color.White.copy(alpha = 0.16f)),
                  contentAlignment = Alignment.Center,
                ) {
                  Text(d, fontSize = 9.sp, color = Color.White)
                }
              }
            }
          }
        }
      }
    }

    4 -> {
      // Camera Red -> Green animated frame mock!
      val infinite = rememberInfiniteTransition(label = "camera_red_green")
      val phase by
        infinite.animateFloat(
          initialValue = 0f,
          targetValue = 1f,
          animationSpec =
            infiniteRepeatable(
              animation = tween(durationMillis = 1600),
              repeatMode = RepeatMode.Reverse,
            ),
          label = "frame_phase",
        )
      val isGreen = phase >= 0.5f
      val zoneColor by animateColorAsState(
        targetValue = if (isGreen) Color(0xFF22C55E) else Color(0xFFEF4444),
        animationSpec = tween(250),
        label = "mock_zone_color",
      )

      Box(modifier = modifier.background(Color(0xFF15161A))) {
        Canvas(modifier = Modifier.fillMaxSize()) {
          val fw = size.width * 0.68f
          val fh = fw / (5f / 7f)
          val left = (size.width - fw) / 2f
          val top = (size.height - fh) / 2f
          drawRoundRect(
            color = zoneColor.copy(alpha = 0.18f),
            topLeft = Offset(left, top),
            size = Size(fw, fh),
            cornerRadius = CornerRadius(12f, 12f),
          )
          drawRoundRect(
            color = zoneColor,
            topLeft = Offset(left, top),
            size = Size(fw, fh),
            cornerRadius = CornerRadius(12f, 12f),
            style = Stroke(width = 2.5.dp.toPx()),
          )
          drawCircle(
            color = zoneColor,
            radius = 12.dp.toPx(),
            center = Offset(size.width / 2f, size.height / 2f),
            style = Stroke(width = 1.6.dp.toPx()),
          )
        }
        Surface(
          shape = RoundedCornerShape(50),
          color = Color.Black.copy(alpha = 0.75f),
          border = BorderStroke(1.dp, zoneColor),
          modifier = Modifier.align(Alignment.TopCenter).padding(top = 34.dp),
        ) {
          Text(
            text = if (isGreen) "Ready" else "Center the card",
            color = if (isGreen) Color(0xFF22C55E) else Color.White,
            fontSize = 8.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
          )
        }
        Box(
          modifier =
            Modifier
              .align(Alignment.BottomCenter)
              .padding(bottom = 14.dp)
              .size(26.dp)
              .clip(CircleShape)
              .border(2.dp, zoneColor, CircleShape)
              .padding(3.dp)
              .clip(CircleShape)
              .background(Color.White),
        )
      }
    }

    5 -> {
      // Camera shutter capture mock
      Box(modifier = modifier.background(Color(0xFF16181E))) {
        Box(
          modifier =
            Modifier
              .align(Alignment.Center)
              .fillMaxWidth(0.62f)
              .aspectRatio(5f / 7f)
              .clip(RoundedCornerShape(10.dp))
              .border(2.dp, Color(0xFF22C55E), RoundedCornerShape(10.dp))
              .background(Color(0xFF22C55E).copy(alpha = 0.12f)),
          contentAlignment = Alignment.Center,
        ) {
          Icon(Icons.Rounded.CameraAlt, contentDescription = null, tint = Color(0xFF22C55E), modifier = Modifier.size(22.dp))
        }
        Box(
          modifier =
            Modifier
              .align(Alignment.BottomCenter)
              .padding(bottom = 14.dp)
              .size(30.dp)
              .clip(CircleShape)
              .border(2.dp, Color(0xFF22C55E), CircleShape)
              .padding(4.dp)
              .clip(CircleShape)
              .background(ChampagneGold),
        )
      }
    }

    6 -> {
      // Result screen mock
      Box(modifier = modifier.background(Color.Black)) {
        Box(
          modifier =
            Modifier
              .align(Alignment.Center)
              .fillMaxWidth(0.54f)
              .aspectRatio(5f / 7f)
              .clip(RoundedCornerShape(8.dp))
              .background(Color(0xFFF6F6F4))
              .border(1.dp, ChampagneGold, RoundedCornerShape(8.dp)),
          contentAlignment = Alignment.Center,
        ) {
          Text("8♦", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = CrimsonSuit)
        }
        Row(
          modifier =
            Modifier
              .align(Alignment.BottomCenter)
              .fillMaxWidth()
              .background(ObsidianSurface)
              .padding(8.dp),
          horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
          Box(
            modifier = Modifier.weight(1f).height(22.dp).clip(RoundedCornerShape(6.dp)).border(1.dp, ObsidianBorder, RoundedCornerShape(6.dp)),
            contentAlignment = Alignment.Center,
          ) {
            Text("Retake", fontSize = 7.sp, color = SilverText)
          }
          Box(
            modifier = Modifier.weight(1f).height(22.dp).clip(RoundedCornerShape(6.dp)).background(Color(0xFF22C55E).copy(alpha = 0.25f)),
            contentAlignment = Alignment.Center,
          ) {
            Text("Publish", fontSize = 7.sp, color = Color(0xFF22C55E))
          }
          Box(
            modifier = Modifier.weight(1f).height(22.dp).clip(RoundedCornerShape(6.dp)).background(ChampagneGold),
            contentAlignment = Alignment.Center,
          ) {
            Text("Share", fontSize = 7.sp, color = ObsidianBg, fontWeight = FontWeight.Bold)
          }
        }
      }
    }

    7 -> {
      // Gallery grid mock
      Column(modifier = modifier.background(Color(0xFF0E0F12)).padding(12.dp)) {
        Text("Photos", fontSize = 11.sp, color = Color.White, fontWeight = FontWeight.Bold)
        Spacer(modifier = Modifier.height(6.dp))
        Text("Today", fontSize = 8.sp, color = MutedText)
        Spacer(modifier = Modifier.height(4.dp))
        repeat(2) {
          Row(horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.padding(bottom = 4.dp)) {
            repeat(3) { col ->
              Box(
                modifier =
                  Modifier
                    .weight(1f)
                    .aspectRatio(1f)
                    .clip(RoundedCornerShape(4.dp))
                    .background(if (col == 0) ChampagneGold.copy(alpha = 0.28f) else ObsidianCardElevated),
                contentAlignment = Alignment.Center,
              ) {
                Icon(Icons.Rounded.PhotoLibrary, contentDescription = null, tint = SilverText, modifier = Modifier.size(12.dp))
              }
            }
          }
        }
        Spacer(modifier = Modifier.weight(1f))
        Box(
          modifier =
            Modifier
              .fillMaxWidth()
              .height(22.dp)
              .clip(RoundedCornerShape(6.dp))
              .border(1.dp, CrimsonSuit, RoundedCornerShape(6.dp)),
          contentAlignment = Alignment.Center,
        ) {
          Text("Reset Last Photo", fontSize = 8.sp, color = CrimsonSuit)
        }
      }
    }

    8 -> {
      // Sharing platforms mock
      Column(
        modifier = modifier.background(ObsidianBg).padding(14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
      ) {
        Icon(Icons.Rounded.Share, contentDescription = null, tint = ChampagneGold, modifier = Modifier.size(28.dp))
        Spacer(modifier = Modifier.height(10.dp))
        listOf("Instagram Feed", "Instagram Story", "Facebook / Share Sheet").forEach { item ->
          Box(
            modifier =
              Modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp)
                .height(26.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(ObsidianCardElevated)
                .border(1.dp, ChampagneGold.copy(alpha = 0.4f), RoundedCornerShape(8.dp)),
            contentAlignment = Alignment.Center,
          ) {
            Text(item, fontSize = 8.sp, color = SilverText)
          }
        }
      }
    }

    9 -> {
      // Instagram & Cloudinary v27.0 setup UI mock
      Column(
        modifier = modifier.background(ObsidianBg).padding(12.dp),
        verticalArrangement = Arrangement.Center,
      ) {
        Row(
          modifier = Modifier.fillMaxWidth(),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.SpaceBetween,
        ) {
          Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Icon(Icons.Rounded.Public, contentDescription = null, tint = Color(0xFF22C55E), modifier = Modifier.size(13.dp))
            Text("Instagram v27.0", fontSize = 8.sp, color = SilverText, fontWeight = FontWeight.Bold)
          }
          Box(
            modifier =
              Modifier
                .clip(RoundedCornerShape(50))
                .background(Color(0xFF22C55E).copy(alpha = 0.2f))
                .border(1.dp, Color(0xFF22C55E), RoundedCornerShape(50))
                .padding(horizontal = 6.dp, vertical = 2.dp),
          ) {
            Text("Connected", fontSize = 6.sp, color = Color(0xFF22C55E), fontWeight = FontWeight.Bold)
          }
        }
        Spacer(modifier = Modifier.height(6.dp))
        listOf("API Version: v27.0", "IGAA / EAA Token ••••••", "Cloudinary Unsigned Preset").forEach { f ->
          Box(
            modifier =
              Modifier
                .fillMaxWidth()
                .padding(vertical = 3.dp)
                .height(20.dp)
                .clip(RoundedCornerShape(5.dp))
                .background(ObsidianCardElevated)
                .border(1.dp, ChampagneGold.copy(alpha = 0.35f), RoundedCornerShape(5.dp))
                .padding(horizontal = 6.dp),
            contentAlignment = Alignment.CenterStart,
          ) {
            Text(f, fontSize = 7.sp, color = SilverText)
          }
        }
        Spacer(modifier = Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
          Box(
            modifier = Modifier.weight(1f).height(20.dp).clip(RoundedCornerShape(5.dp)).background(ChampagneGold),
            contentAlignment = Alignment.Center,
          ) {
            Text("Test IG", fontSize = 7.sp, color = ObsidianBg, fontWeight = FontWeight.Bold)
          }
          Box(
            modifier = Modifier.weight(1f).height(20.dp).clip(RoundedCornerShape(5.dp)).background(ObsidianCardElevated).border(1.dp, ChampagneGold, RoundedCornerShape(5.dp)),
            contentAlignment = Alignment.Center,
          ) {
            Text("Test Cloud", fontSize = 7.sp, color = ChampagneGold)
          }
        }
      }
    }

    10 -> {
      // Facebook Page v27.0 permissions + error status mock
      Column(
        modifier = modifier.background(ObsidianBg).padding(12.dp),
        verticalArrangement = Arrangement.Center,
      ) {
        Row(
          modifier = Modifier.fillMaxWidth(),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.SpaceBetween,
        ) {
          Text("Facebook v27.0", fontSize = 8.sp, color = ChampagneGold, fontWeight = FontWeight.Bold)
          Box(
            modifier =
              Modifier
                .clip(RoundedCornerShape(50))
                .background(Color(0xFF22C55E).copy(alpha = 0.2f))
                .border(1.dp, Color(0xFF22C55E), RoundedCornerShape(50))
                .padding(horizontal = 6.dp, vertical = 2.dp),
          ) {
            Text("Connected", fontSize = 6.sp, color = Color(0xFF22C55E), fontWeight = FontWeight.Bold)
          }
        }
        Spacer(modifier = Modifier.height(6.dp))
        listOf(
          "Page ID & v27.0 Token" to ChampagneGold,
          "pages_show_list + read + manage_posts" to Color(0xFF22C55E),
          "190/200/80001 Safe Retry" to CrimsonSuit,
        ).forEach { (msg, col) ->
          Row(
            modifier =
              Modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(ObsidianCardElevated)
                .border(1.dp, col.copy(alpha = 0.6f), RoundedCornerShape(8.dp))
                .padding(7.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Icon(Icons.Rounded.WarningAmber, contentDescription = null, tint = col, modifier = Modifier.size(12.dp))
            Spacer(modifier = Modifier.width(5.dp))
            Text(msg, fontSize = 7.sp, color = SilverText, maxLines = 1, overflow = TextOverflow.Ellipsis)
          }
        }
      }
    }

    11 -> {
      // Settings toggles overview mock
      Column(
        modifier = modifier.background(ObsidianBg).padding(12.dp),
        verticalArrangement = Arrangement.Center,
      ) {
        listOf("Show ? on Home", "Protect Guide", "Auto capture", "Auto-save", "Online Mode").forEachIndexed { idx, label ->
          Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Text(label, fontSize = 8.sp, color = SilverText)
            Box(
              modifier =
                Modifier
                  .size(width = 24.dp, height = 12.dp)
                  .clip(RoundedCornerShape(50))
                  .background(if (idx % 2 == 0) ChampagneGold else ObsidianCardElevated),
            )
          }
        }
      }
    }

    else -> {
      // Step 12 Performance flow mock
      Column(
        modifier = modifier.background(ObsidianBg).padding(14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
      ) {
        listOf(
          Icons.Rounded.CameraAlt to "1. Capture blank card",
          Icons.Rounded.Lock to "2. Volume Down -> PIN",
          Icons.Rounded.CloudUpload to "3. Tap background reveal",
          Icons.Rounded.CheckCircle to "4. Auto-saved & published",
        ).forEach { (icon, txt) ->
          Row(
            modifier =
              Modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(ObsidianCardElevated)
                .padding(8.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Icon(icon, contentDescription = null, tint = ChampagneGold, modifier = Modifier.size(14.dp))
            Spacer(modifier = Modifier.width(6.dp))
            Text(txt, fontSize = 8.sp, color = SilverText)
          }
        }
      }
    }
  }
}

/**
 * Passcode gate dialog shown when "Protect guide with the app passcode" is enabled.
 * Accepts any valid 4-digit card PIN (e.g. 0000 for Joker or any 1xx01..4xx13 card code).
 */
@Composable
fun GuidePasscodeDialog(
  onUnlocked: () -> Unit,
  onDismiss: () -> Unit,
) {
  var digits by remember { mutableStateOf("") }
  var wrongCount by remember { mutableIntStateOf(0) }
  var isError by remember { mutableStateOf(false) }
  val shakeOffset = remember { Animatable(0f) }

  LaunchedEffect(wrongCount) {
    if (wrongCount > 0) {
      val steps = listOf(-18f, 18f, -12f, 12f, -6f, 6f, 0f)
      for (x in steps) {
        shakeOffset.animateTo(x, animationSpec = tween(36))
      }
      delay(300)
      digits = ""
    }
  }

  Dialog(onDismissRequest = onDismiss) {
    Surface(
      shape = RoundedCornerShape(24.dp),
      color = ObsidianCard,
      border = BorderStroke(1.dp, ChampagneGold.copy(alpha = 0.5f)),
      modifier = Modifier.widthIn(max = 360.dp).fillMaxWidth().testTag("guide_passcode_dialog"),
    ) {
      Column(
        modifier = Modifier.padding(22.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
      ) {
        Icon(
          imageVector = Icons.Rounded.Lock,
          contentDescription = null,
          tint = ChampagneGold,
          modifier = Modifier.size(28.dp),
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
          text = "Enter App Passcode",
          style = MaterialTheme.typography.titleMedium,
          color = SilverText,
          fontWeight = FontWeight.Bold,
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
          text = if (isError) "Wrong passcode" else "Enter any valid 4-digit card code (e.g. 0000)",
          style = MaterialTheme.typography.bodySmall,
          color = if (isError) CrimsonSuit else MutedText,
          textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(14.dp))

        Row(
          modifier = Modifier.offset { IntOffset(shakeOffset.value.roundToInt(), 0) },
          horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
          repeat(4) { i ->
            val filled = i < digits.length
            Box(
              modifier =
                Modifier
                  .size(12.dp)
                  .clip(CircleShape)
                  .background(if (filled) ChampagneGold else Color.Transparent)
                  .border(1.5.dp, if (filled) ChampagneGold else ObsidianBorder, CircleShape),
            )
          }
        }

        Spacer(modifier = Modifier.height(16.dp))

        val rows = listOf(listOf('1', '2', '3'), listOf('4', '5', '6'), listOf('7', '8', '9'))
        rows.forEach { row ->
          Row(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.padding(vertical = 4.dp),
          ) {
            row.forEach { ch ->
              GuidePinButton(label = ch.toString(), testTag = "guide_pin_$ch") {
                if (digits.length < 4) {
                  isError = false
                  val next = digits + ch
                  digits = next
                  if (next.length == 4) {
                    if (PasscodeParser.parse(next) != null) {
                      onUnlocked()
                    } else {
                      isError = true
                      wrongCount++
                    }
                  }
                }
              }
            }
          }
        }
        Row(
          horizontalArrangement = Arrangement.spacedBy(12.dp),
          modifier = Modifier.padding(vertical = 4.dp),
        ) {
          Spacer(modifier = Modifier.size(54.dp))
          GuidePinButton(label = "0", testTag = "guide_pin_0") {
            if (digits.length < 4) {
              isError = false
              val next = digits + '0'
              digits = next
              if (next.length == 4) {
                if (PasscodeParser.parse(next) != null) {
                  onUnlocked()
                } else {
                  isError = true
                  wrongCount++
                }
              }
            }
          }
          GuidePinButton(label = "⌫", testTag = "guide_pin_back") {
            if (digits.isNotEmpty()) {
              digits = digits.dropLast(1)
              isError = false
            }
          }
        }

        Spacer(modifier = Modifier.height(8.dp))
        TextButton(onClick = onDismiss, modifier = Modifier.height(48.dp)) {
          Text("Cancel", color = MutedText)
        }
      }
    }
  }
}

@Composable
private fun GuidePinButton(
  label: String,
  testTag: String,
  onClick: () -> Unit,
) {
  Surface(
    shape = CircleShape,
    color = ObsidianCardElevated,
    border = BorderStroke(1.dp, ObsidianBorder),
    modifier = Modifier.size(54.dp).clip(CircleShape).clickable(onClick = onClick).testTag(testTag),
  ) {
    Box(contentAlignment = Alignment.Center) {
      Text(label, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = SilverText)
    }
  }
}
