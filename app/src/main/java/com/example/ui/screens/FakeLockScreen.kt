package com.example.ui.screens

import android.content.Context
import android.os.BatteryManager
import android.text.format.DateFormat
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Backspace
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.rounded.BatteryFull
import androidx.compose.material.icons.rounded.SignalCellularAlt
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.example.R
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

@Composable
fun FakeLockScreen(
  lockBackgroundPath: String?,
  pinDigits: String,
  wrongPinShakeTrigger: Int,
  showWrongPinText: Boolean,
  isUnlocking: Boolean,
  onDigitPress: (Char) -> Unit,
  onBackspace: () -> Unit,
) {
  BackHandler {
    // Real lock screens ignore system back
  }

  val context = LocalContext.current
  val haptic = LocalHapticFeedback.current

  var currentTimeMillis by remember { mutableLongStateOf(System.currentTimeMillis()) }
  LaunchedEffect(Unit) {
    while (true) {
      currentTimeMillis = System.currentTimeMillis()
      delay(1_000L)
    }
  }

  val batteryLevel = remember {
    val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
    bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)?.takeIf { it in 1..100 } ?: 84
  }

  val is24Hour = DateFormat.is24HourFormat(context)
  val timePattern = if (is24Hour) "HH:mm" else "h:mm"
  val timeText = remember(currentTimeMillis, timePattern) {
    SimpleDateFormat(timePattern, Locale.getDefault()).format(Date(currentTimeMillis))
  }
  val dateText = remember(currentTimeMillis) {
    SimpleDateFormat("EEE, MMM d", Locale.getDefault()).format(Date(currentTimeMillis))
  }

  // Horizontal shake animation on wrong PIN
  val shakeOffset = remember { Animatable(0f) }
  LaunchedEffect(wrongPinShakeTrigger) {
    if (wrongPinShakeTrigger > 0) {
      haptic.performHapticFeedback(HapticFeedbackType.LongPress)
      val offsets = listOf(-24f, 24f, -18f, 18f, -10f, 10f, 0f)
      for (target in offsets) {
        shakeOffset.animateTo(target, animationSpec = tween(durationMillis = 42))
      }
    }
  }

  // Realistic unlock slide-up & fade transition
  val unlockProgress by
    animateFloatAsState(
      targetValue = if (isUnlocking) 1f else 0f,
      animationSpec = tween(durationMillis = 270, easing = FastOutSlowInEasing),
      label = "unlock_anim",
    )

  Box(
    modifier =
      Modifier
        .fillMaxSize()
        .background(Color.Black)
        .graphicsLayer {
          translationY = -unlockProgress * 180f
          alpha = 1f - unlockProgress
          scaleX = 1f + unlockProgress * 0.03f
          scaleY = 1f + unlockProgress * 0.03f
        }
        .testTag("fake_lock_screen"),
  ) {
    // Fullscreen lock wallpaper
    if (lockBackgroundPath != null && File(lockBackgroundPath).exists()) {
      AsyncImage(
        model = File(lockBackgroundPath),
        contentDescription = "Lock screen wallpaper",
        contentScale = ContentScale.Crop,
        modifier = Modifier.fillMaxSize(),
      )
    } else {
      Image(
        painter = painterResource(id = R.drawable.img_default_wallpaper),
        contentDescription = "Default lock screen wallpaper",
        contentScale = ContentScale.Crop,
        modifier = Modifier.fillMaxSize(),
      )
    }

    // Subtle dark scrim so clock & keypad stay crisp against bright wallpapers
    Box(
      modifier =
        Modifier
          .fillMaxSize()
          .background(
            Brush.verticalGradient(
              colors =
                listOf(
                  Color.Black.copy(alpha = 0.34f),
                  Color.Black.copy(alpha = 0.40f),
                  Color.Black.copy(alpha = 0.62f),
                ),
            ),
          ),
    )

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
      val isCompact = maxHeight < 680.dp
      val keySize = if (isCompact) 66.dp else 78.dp
      val rowGap = if (isCompact) 12.dp else 16.dp

      Column(
        modifier =
          Modifier
            .fillMaxSize()
            .padding(horizontal = 24.dp, vertical = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
      ) {
        // Subtle authentic top status indicator row (since immersive hides system status bar)
        Row(
          modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Text(
            text = timeText,
            fontFamily = FontFamily.SansSerif,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            color = Color.White.copy(alpha = 0.9f),
          )
          Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
          ) {
            Icon(
              imageVector = Icons.Rounded.Wifi,
              contentDescription = null,
              tint = Color.White.copy(alpha = 0.9f),
              modifier = Modifier.size(14.dp),
            )
            Icon(
              imageVector = Icons.Rounded.SignalCellularAlt,
              contentDescription = null,
              tint = Color.White.copy(alpha = 0.9f),
              modifier = Modifier.size(14.dp),
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
              Text(
                text = "$batteryLevel%",
                fontFamily = FontFamily.SansSerif,
                fontSize = 12.sp,
                color = Color.White.copy(alpha = 0.9f),
              )
              Spacer(modifier = Modifier.width(2.dp))
              Icon(
                imageVector = Icons.Rounded.BatteryFull,
                contentDescription = null,
                tint = Color.White.copy(alpha = 0.9f),
                modifier = Modifier.size(14.dp),
              )
            }
          }
        }

        Spacer(modifier = Modifier.height(if (isCompact) 10.dp else 20.dp))

        // Lock icon
        Icon(
          imageVector = Icons.Outlined.Lock,
          contentDescription = "Locked",
          tint = Color.White.copy(alpha = 0.92f),
          modifier = Modifier.size(20.dp),
        )

        Spacer(modifier = Modifier.height(if (isCompact) 10.dp else 18.dp))

        // Clock & Date
        Text(
          text = timeText,
          fontFamily = FontFamily.SansSerif,
          fontWeight = FontWeight.Light,
          fontSize = if (isCompact) 54.sp else 68.sp,
          letterSpacing = (-1).sp,
          color = Color.White,
        )
        Text(
          text = dateText,
          fontFamily = FontFamily.SansSerif,
          fontWeight = FontWeight.Normal,
          fontSize = 16.sp,
          color = Color.White.copy(alpha = 0.88f),
        )

        Spacer(modifier = Modifier.weight(1f))

        // PIN prompt
        Text(
          text =
            if (showWrongPinText) stringResource(R.string.wrong_pin)
            else stringResource(R.string.enter_pin),
          fontFamily = FontFamily.SansSerif,
          fontWeight = FontWeight.Medium,
          fontSize = 14.sp,
          color =
            if (showWrongPinText) Color(0xFFFF8A80) else Color.White.copy(alpha = 0.86f),
        )

        Spacer(modifier = Modifier.height(14.dp))

        // 4 PIN dots with horizontal shake
        Row(
          modifier =
            Modifier
              .offset { IntOffset(shakeOffset.value.roundToInt(), 0) }
              .testTag("pin_dots_row"),
          horizontalArrangement = Arrangement.spacedBy(18.dp),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          repeat(4) { index ->
            val filled = index < pinDigits.length
            Box(
              modifier =
                Modifier
                  .size(14.dp)
                  .clip(CircleShape)
                  .then(
                    if (filled) {
                      Modifier.background(Color.White)
                    } else {
                      Modifier.border(1.5.dp, Color.White.copy(alpha = 0.55f), CircleShape)
                    },
                  ),
            )
          }
        }

        Spacer(modifier = Modifier.height(if (isCompact) 20.dp else 28.dp))

        // 3x4 PIN Keypad
        Column(
          modifier = Modifier.widthIn(max = 310.dp).fillMaxWidth(),
          verticalArrangement = Arrangement.spacedBy(rowGap),
          horizontalAlignment = Alignment.CenterHorizontally,
        ) {
          KeypadRow(
            items = listOf('1' to "", '2' to "ABC", '3' to "DEF"),
            keySize = keySize,
            onDigitPress = onDigitPress,
          )
          KeypadRow(
            items = listOf('4' to "GHI", '5' to "JKL", '6' to "MNO"),
            keySize = keySize,
            onDigitPress = onDigitPress,
          )
          KeypadRow(
            items = listOf('7' to "PQRS", '8' to "TUV", '9' to "WXYZ"),
            keySize = keySize,
            onDigitPress = onDigitPress,
          )
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Spacer(modifier = Modifier.size(keySize))

            PinKeyButton(
              digit = '0',
              subLabel = "+",
              size = keySize,
              onClick = { onDigitPress('0') },
            )

            Box(
              modifier =
                Modifier
                  .size(keySize)
                  .clip(CircleShape)
                  .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = ripple(bounded = true, color = Color.White),
                    onClick = onBackspace,
                  )
                  .testTag("pin_key_backspace"),
              contentAlignment = Alignment.Center,
            ) {
              Icon(
                imageVector = Icons.AutoMirrored.Outlined.Backspace,
                contentDescription = "Backspace",
                tint = Color.White.copy(alpha = 0.9f),
                modifier = Modifier.size(24.dp),
              )
            }
          }
        }

        Spacer(modifier = Modifier.height(if (isCompact) 18.dp else 30.dp))

        // Bottom gesture indicator pill (matches modern Android gesture bar)
        Box(
          modifier =
            Modifier
              .width(108.dp)
              .height(4.dp)
              .clip(CircleShape)
              .background(Color.White.copy(alpha = 0.45f)),
        )
      }
    }
  }
}

@Composable
private fun KeypadRow(
  items: List<Pair<Char, String>>,
  keySize: Dp,
  onDigitPress: (Char) -> Unit,
) {
  Row(
    modifier = Modifier.fillMaxWidth(),
    horizontalArrangement = Arrangement.SpaceEvenly,
    verticalAlignment = Alignment.CenterVertically,
  ) {
    items.forEach { (digit, letters) ->
      PinKeyButton(
        digit = digit,
        subLabel = letters,
        size = keySize,
        onClick = { onDigitPress(digit) },
      )
    }
  }
}

@Composable
private fun PinKeyButton(
  digit: Char,
  subLabel: String,
  size: Dp,
  onClick: () -> Unit,
) {
  val haptic = LocalHapticFeedback.current
  Box(
    modifier =
      Modifier
        .size(size)
        .clip(CircleShape)
        .background(Color.White.copy(alpha = 0.15f))
        .clickable(
          interactionSource = remember { MutableInteractionSource() },
          indication = ripple(bounded = true, color = Color.White),
        ) {
          haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
          onClick()
        }
        .testTag("pin_key_$digit"),
    contentAlignment = Alignment.Center,
  ) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
      Text(
        text = digit.toString(),
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 29.sp,
        lineHeight = 30.sp,
        color = Color.White,
      )
      if (subLabel.isNotEmpty()) {
        Text(
          text = subLabel,
          fontFamily = FontFamily.SansSerif,
          fontWeight = FontWeight.Medium,
          fontSize = 9.sp,
          letterSpacing = 1.2.sp,
          color = Color.White.copy(alpha = 0.72f),
        )
      }
    }
  }
}
