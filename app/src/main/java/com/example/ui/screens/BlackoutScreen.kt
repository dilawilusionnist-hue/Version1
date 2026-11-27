package com.example.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag

@Composable
fun BlackoutScreen(onTap: () -> Unit) {
  BackHandler {
    // Keep screen black on accidental back press during performance
  }

  Box(
    modifier =
      Modifier
        .fillMaxSize()
        .background(Color.Black)
        .pointerInput(Unit) { detectTapGestures(onTap = { onTap() }) }
        .testTag("blackout_screen"),
  )
}
