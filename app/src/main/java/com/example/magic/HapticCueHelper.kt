package com.example.magic

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/**
 * Discreet non-visual haptic cue signalling Realism Check verdict:
 *  - GREEN  -> 1 short pulse
 *  - ORANGE -> 2 short pulses
 *  - RED    -> 3 short pulses
 */
object HapticCueHelper {

  @Suppress("DEPRECATION")
  fun playRealismCue(context: Context, verdict: RealismVerdict) {
    runCatching {
      val vibrator: Vibrator? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
          val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
          vm?.defaultVibrator
        } else {
          context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
      if (vibrator == null || !vibrator.hasVibrator()) return

      val timings: LongArray
      val amplitudes: IntArray
      when (verdict) {
        RealismVerdict.GREEN -> {
          timings = longArrayOf(0L, 55L)
          amplitudes = intArrayOf(0, 180)
        }
        RealismVerdict.ORANGE -> {
          timings = longArrayOf(0L, 55L, 75L, 55L)
          amplitudes = intArrayOf(0, 195, 0, 195)
        }
        RealismVerdict.RED -> {
          timings = longArrayOf(0L, 55L, 70L, 55L, 70L, 55L)
          amplitudes = intArrayOf(0, 220, 0, 220, 0, 220)
        }
      }

      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        if (vibrator.hasAmplitudeControl()) {
          vibrator.vibrate(VibrationEffect.createWaveform(timings, amplitudes, -1))
        } else {
          vibrator.vibrate(VibrationEffect.createWaveform(timings, -1))
        }
      } else {
        vibrator.vibrate(timings, -1)
      }
    }
  }
}
