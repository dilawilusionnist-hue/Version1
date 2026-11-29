package com.example.magic

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.example.model.PlayingCard

/**
 * Loads the pre-extracted real Bicycle playing card PNGs from app/src/main/assets/cards/.
 * Preserves native pixel dimensions and quality with zero procedural card generation.
 */
object CardAssetLoader {

  fun loadCardBitmap(context: Context, card: PlayingCard): Bitmap {
    val path = "cards/${card.assetFileName}"
    val options = BitmapFactory.Options().apply {
      inScaled = false
      inPreferredConfig = Bitmap.Config.ARGB_8888
    }
    return context.assets.open(path).use { stream ->
      BitmapFactory.decodeStream(stream, null, options)
    } ?: error("Missing Bicycle card asset: $path")
  }
}
