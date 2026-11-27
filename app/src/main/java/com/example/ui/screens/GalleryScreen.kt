package com.example.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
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
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.example.R
import com.example.model.GalleryPhoto
import com.example.ui.theme.MutedText
import com.example.ui.theme.SilverText
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

@Composable
fun GalleryScreen(
  photos: List<GalleryPhoto>,
  selectedPhotoId: String?,
  isImmersivePerformance: Boolean,
  onSelectPhoto: (String?) -> Unit,
  onBackToHome: () -> Unit,
) {
  BackHandler {
    if (selectedPhotoId != null) {
      onSelectPhoto(null)
    } else {
      onBackToHome()
    }
  }

  val galleryBg = Color(0xFF0E0F12)

  Box(
    modifier =
      Modifier
        .fillMaxSize()
        .background(galleryBg)
        .then(if (!isImmersivePerformance) Modifier.statusBarsPadding().navigationBarsPadding() else Modifier)
        .testTag("gallery_screen"),
  ) {
    Column(modifier = Modifier.fillMaxSize()) {
      // Clean authentic Android Photos header
      Row(
        modifier =
          Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = if (isImmersivePerformance) 18.dp else 10.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        IconButton(
          onClick = onBackToHome,
          modifier = Modifier.size(48.dp).testTag("gallery_back_button"),
        ) {
          Icon(
            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
            contentDescription = "Back",
            tint = Color.White,
          )
        }
        Spacer(modifier = Modifier.size(4.dp))
        Text(
          text = stringResource(R.string.gallery_title),
          fontFamily = FontFamily.SansSerif,
          fontWeight = FontWeight.Medium,
          fontSize = 21.sp,
          color = Color.White,
        )
      }

      if (photos.isEmpty()) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
          Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(32.dp)) {
            Icon(
              imageVector = Icons.Outlined.PhotoLibrary,
              contentDescription = null,
              tint = MutedText,
              modifier = Modifier.size(48.dp),
            )
            Spacer(modifier = Modifier.height(14.dp))
            Text(
              text = "No photos yet",
              style = MaterialTheme.typography.titleMedium,
              color = SilverText,
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
              text = "Add older photos in Options or run a performance capture.",
              style = MaterialTheme.typography.bodyMedium,
              color = MutedText,
            )
          }
        }
      } else {
        val grouped = remember(photos) { groupPhotosByDateHeader(photos) }

        LazyVerticalGrid(
          columns = GridCells.Adaptive(minSize = 112.dp),
          contentPadding = PaddingValues(bottom = 24.dp),
          horizontalArrangement = Arrangement.spacedBy(2.dp),
          verticalArrangement = Arrangement.spacedBy(2.dp),
          modifier = Modifier.fillMaxSize().testTag("gallery_grid"),
        ) {
          grouped.forEach { (dateLabel, groupPhotos) ->
            item(span = { GridItemSpan(maxLineSpan) }) {
              Text(
                text = dateLabel,
                fontFamily = FontFamily.SansSerif,
                fontWeight = FontWeight.Medium,
                fontSize = 13.sp,
                color = Color(0xFFB8BDC7),
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
              )
            }
            items(groupPhotos, key = { it.id }) { photo ->
              AsyncImage(
                model = File(photo.filePath),
                contentDescription = "Gallery photo",
                contentScale = ContentScale.Crop,
                modifier =
                  Modifier
                    .fillMaxWidth()
                    .aspectRatio(1f)
                    .background(Color(0xFF1A1C22))
                    .clickable { onSelectPhoto(photo.id) }
                    .testTag("gallery_item_${photo.id}"),
              )
            }
          }
        }
      }
    }

    // Full-screen zoomable photo viewer when a photo is tapped
    val selectedIndex = photos.indexOfFirst { it.id == selectedPhotoId }
    if (selectedPhotoId != null && selectedIndex >= 0) {
      FullScreenPhotoViewer(
        photos = photos,
        initialPage = selectedIndex,
        onClose = { onSelectPhoto(null) },
      )
    }
  }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FullScreenPhotoViewer(
  photos: List<GalleryPhoto>,
  initialPage: Int,
  onClose: () -> Unit,
) {
  val pagerState = rememberPagerState(initialPage = initialPage, pageCount = { photos.size })
  var showChrome by remember { mutableStateOf(true) }

  Box(modifier = Modifier.fillMaxSize().background(Color.Black).testTag("gallery_fullscreen_viewer")) {
    HorizontalPager(
      state = pagerState,
      modifier = Modifier.fillMaxSize(),
    ) { page ->
      val photo = photos[page]
      var scale by remember(photo.id) { mutableFloatStateOf(1f) }
      var offset by remember(photo.id) { mutableStateOf(Offset.Zero) }

      Box(
        modifier =
          Modifier
            .fillMaxSize()
            .pointerInput(photo.id) {
              detectTapGestures(
                onTap = { showChrome = !showChrome },
                onDoubleTap = {
                  if (scale > 1.2f) {
                    scale = 1f
                    offset = Offset.Zero
                  } else {
                    scale = 2.4f
                  }
                },
              )
            }
            .pointerInput(photo.id) {
              detectTransformGestures { _, pan, zoom, _ ->
                val newScale = (scale * zoom).coerceIn(1f, 4f)
                scale = newScale
                offset =
                  if (newScale > 1.02f) {
                    offset + pan
                  } else {
                    Offset.Zero
                  }
              }
            },
        contentAlignment = Alignment.Center,
      ) {
        AsyncImage(
          model = File(photo.filePath),
          contentDescription = "Full screen photo",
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
    }

    AnimatedVisibility(
      visible = showChrome,
      enter = fadeIn(),
      exit = fadeOut(),
      modifier = Modifier.align(Alignment.TopCenter),
    ) {
      val currentPhoto = photos.getOrNull(pagerState.currentPage)
      val dateLabel =
        remember(currentPhoto?.timestampMillis) {
          currentPhoto?.let {
            SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()).format(Date(it.timestampMillis))
          } ?: ""
        }
      Row(
        modifier =
          Modifier
            .fillMaxWidth()
            .background(Color.Black.copy(alpha = 0.5f))
            .padding(horizontal = 8.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        IconButton(onClick = onClose, modifier = Modifier.size(48.dp)) {
          Icon(
            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
            contentDescription = "Close viewer",
            tint = Color.White,
          )
        }
        Spacer(modifier = Modifier.size(6.dp))
        Text(
          text = dateLabel,
          fontFamily = FontFamily.SansSerif,
          fontSize = 15.sp,
          color = Color.White.copy(alpha = 0.9f),
        )
      }
    }
  }
}

private fun groupPhotosByDateHeader(photos: List<GalleryPhoto>): Map<String, List<GalleryPhoto>> {
  val todayCal = Calendar.getInstance()
  val yesterdayCal = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
  val fmt = SimpleDateFormat("EEE, MMM d", Locale.getDefault())

  return photos.groupBy { photo ->
    val cal = Calendar.getInstance().apply { timeInMillis = photo.timestampMillis }
    when {
      isSameDay(cal, todayCal) -> "Today"
      isSameDay(cal, yesterdayCal) -> "Yesterday"
      else -> fmt.format(Date(photo.timestampMillis))
    }
  }
}

private fun isSameDay(a: Calendar, b: Calendar): Boolean =
  a.get(Calendar.YEAR) == b.get(Calendar.YEAR) &&
    a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR)
