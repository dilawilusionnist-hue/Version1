package com.example.magic

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import android.util.LruCache
import com.example.model.PlayingCard
import com.example.model.Rank
import com.example.model.Suit
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Preloads all 52 compressed Bicycle PNG assets into RAM at startup (~54 MB total) so there is
 * zero disk/PDF decoding after the shutter button is pressed, and keeps a bounded LruCache of
 * decoded high-res bitmaps plus instant pre-decode when a card is chosen.
 */
object CardAssetLoader {

  private const val TAG = "CardAssetLoader"

  private val rawPngCache = ConcurrentHashMap<String, ByteArray>(53)
  private val preloadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

  @Volatile private var preloadStarted = false

  // Bound decoded Bitmap cache to ~6 slots (~75 MB max on device) to avoid OOM on mid-tier phones
  private val decodedBitmapCache =
    object : LruCache<String, Bitmap>(6) {
      override fun entryRemoved(
        evicted: Boolean,
        key: String,
        oldValue: Bitmap,
        newValue: Bitmap?,
      ) {
        // Leave GC to collect evicted shared bitmaps safely; never recycle while OpenCV reads it.
      }
    }

  private val decodeLocks = ConcurrentHashMap<String, Any>()

  /**
   * Preloads all 53 Bicycle card PNG byte arrays (52 + Joker) into memory on a background thread at app startup.
   */
  fun preloadAllInBackground(context: Context) {
    if (preloadStarted) return
    synchronized(this) {
      if (preloadStarted) return
      preloadStarted = true
    }
    val appCtx = context.applicationContext
    preloadScope.launch {
      val t0 = System.currentTimeMillis()
      for (card in PlayingCard.ALL_DECK) {
        loadRawBytes(appCtx, card)
      }
      Log.d(TAG, "Preloaded ${rawPngCache.size}/${PlayingCard.ALL_DECK.size} Bicycle assets into RAM in ${System.currentTimeMillis() - t0}ms")
    }
  }

  /**
   * Immediately pre-decodes the chosen card in background as soon as it is selected by PIN.
   */
  fun preDecodeCardAsync(context: Context, card: PlayingCard) {
    val appCtx = context.applicationContext
    preloadScope.launch {
      runCatching { getCachedCardBitmap(appCtx, card) }
    }
  }

  /**
   * Returns a cached immutable/shared high-res Bitmap (1500x2100) for read-only compositing.
   * Callers must NOT call recycle() on the returned Bitmap.
   */
  fun getCachedCardBitmap(context: Context, card: PlayingCard): Bitmap {
    val key = card.assetFileName
    decodedBitmapCache.get(key)?.let { cached ->
      if (!cached.isRecycled) return cached
    }

    val lock = decodeLocks.computeIfAbsent(key) { Any() }
    synchronized(lock) {
      decodedBitmapCache.get(key)?.let { cached ->
        if (!cached.isRecycled) return cached
      }
      val bytes = loadRawBytes(context, card)
      val options =
        BitmapFactory.Options().apply {
          inScaled = false
          inPreferredConfig = Bitmap.Config.ARGB_8888
        }
      val decoded =
        try {
          BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        } catch (_: OutOfMemoryError) {
          decodedBitmapCache.evictAll()
          BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        } ?: error("Missing or corrupt Bicycle card asset: cards/$key")
      decodedBitmapCache.put(key, decoded)
      return decoded
    }
  }

  /**
   * Returns a dedicated mutable/owned copy for callers or tests that explicitly recycle().
   */
  fun loadCardBitmap(context: Context, card: PlayingCard): Bitmap {
    val shared = getCachedCardBitmap(context, card)
    return shared.copy(Bitmap.Config.ARGB_8888, false)
  }

  private fun loadRawBytes(context: Context, card: PlayingCard): ByteArray {
    val key = card.assetFileName
    rawPngCache[key]?.let { return it }
    val path = "cards/$key"
    val bytes = context.assets.open(path).use { it.readBytes() }
    rawPngCache.putIfAbsent(key, bytes)
    return rawPngCache[key] ?: bytes
  }
}
