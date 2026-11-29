package com.example.magic

import org.opencv.android.OpenCVLoader

object OpenCvInitializer {
  @Volatile private var loaded = false

  fun ensureLoaded(): Boolean {
    if (loaded) return true
    synchronized(this) {
      if (!loaded) {
        loaded =
          runCatching { OpenCVLoader.initLocal() }
            .getOrDefault(false)
      }
      return loaded
    }
  }
}
