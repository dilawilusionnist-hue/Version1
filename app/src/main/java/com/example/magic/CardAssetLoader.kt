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

  data class PreparedInkAsset(
    val width: Int,
    val height: Int,
    val cleanWhiteInkBgr: ByteArray,
    val inkRatio: Double,
  )

  private val preparedInkCache = LruCache<String, PreparedInkAsset>(16)

  /**
   * Returns a cached cropped, pure-white-paper (255), stray-speck-cleaned BGR ink layer at
   * exact target dimensions ([targetW] x [targetH]) so per-shot warp needs zero asset scanning.
   */
  fun getOrPrepareInkLayer(
    context: Context,
    card: PlayingCard,
    targetW: Int,
    targetH: Int,
  ): PreparedInkAsset {
    val cacheKey = "${card.assetFileName}:${targetW}x$targetH"
    preparedInkCache.get(cacheKey)?.let { return it }

    val rawBmp = getCachedCardBitmap(context, card)
    val prepared = buildCleanInkAsset(rawBmp, targetW, targetH)
    preparedInkCache.put(cacheKey, prepared)
    return prepared
  }

  private fun buildCleanInkAsset(
    rawCard: Bitmap,
    targetW: Int,
    targetH: Int,
  ): PreparedInkAsset {
    val bytes = ByteArray(targetW * targetH * 3)
    if (OpenCvInitializer.ensureLoaded()) {
      val rgba = org.opencv.core.Mat()
      val bgr = org.opencv.core.Mat()
      org.opencv.android.Utils.bitmapToMat(rawCard, rgba)
      org.opencv.imgproc.Imgproc.cvtColor(rgba, bgr, org.opencv.imgproc.Imgproc.COLOR_RGBA2BGR)
      rgba.release()

      val scaledMat = org.opencv.core.Mat()
      if (bgr.cols() == targetW && bgr.rows() == targetH) {
        bgr.copyTo(scaledMat)
      } else {
        org.opencv.imgproc.Imgproc.resize(
          bgr,
          scaledMat,
          org.opencv.core.Size(targetW.toDouble(), targetH.toDouble()),
          0.0,
          0.0,
          org.opencv.imgproc.Imgproc.INTER_AREA,
        )
      }
      bgr.release()
      scaledMat.get(0, 0, bytes)
      scaledMat.release()
    } else {
      val scaledBmp =
        if (rawCard.width == targetW && rawCard.height == targetH) {
          rawCard
        } else if (PureJvmCvHelper.isRobolectric()) {
          PureJvmCvHelper.resizeBitmapBilinear(rawCard, targetW, targetH)
        } else {
          Bitmap.createScaledBitmap(rawCard, targetW, targetH, true)
        }
      val argb = IntArray(targetW * targetH)
      scaledBmp.getPixels(argb, 0, targetW, 0, 0, targetW, targetH)
      if (scaledBmp !== rawCard) scaledBmp.recycle()
      for (i in argb.indices) {
        val c = argb[i]
        val p = i * 3
        bytes[p] = (c and 0xFF).toByte()
        bytes[p + 1] = ((c ushr 8) and 0xFF).toByte()
        bytes[p + 2] = ((c ushr 16) and 0xFF).toByte()
      }
    }

    // Estimate bright neutral stock color cleanly
    val bs = ArrayList<Int>(1024); val gs = ArrayList<Int>(1024); val rs = ArrayList<Int>(1024)
    for (i in 0 until targetW * targetH step 4) {
      val p = i * 3
      val b = bytes[p].toInt() and 0xFF
      val g = bytes[p + 1].toInt() and 0xFF
      val r = bytes[p + 2].toInt() and 0xFF
      val luma = 0.299f * r + 0.587f * g + 0.114f * b
      if (luma > 180f && kotlin.math.abs(r - g) < 18 && kotlin.math.abs(g - b) < 18) {
        bs.add(b); gs.add(g); rs.add(r)
      }
    }
    val stockB: Float; val stockG: Float; val stockR: Float
    if (rs.size >= 16) {
      bs.sort(); gs.sort(); rs.sort()
      val k = (rs.size * 0.78f).toInt().coerceIn(0, rs.lastIndex)
      stockB = bs[k].toFloat().coerceIn(175f, 255f)
      stockG = gs[k].toFloat().coerceIn(175f, 255f)
      stockR = rs[k].toFloat().coerceIn(175f, 255f)
    } else {
      stockB = 220f; stockG = 220f; stockR = 220f
    }
    val sB = 255f / stockB; val sG = 255f / stockG; val sR = 255f / stockR

    val cropX = (targetW * MagicPipelineConstants.ASSET_BORDER_CROP_FRAC).toInt().coerceIn(3, targetW / 8)
    val cropY = (targetH * MagicPipelineConstants.ASSET_BORDER_CROP_FRAC).toInt().coerceIn(3, targetH / 8)

    var inkCount = 0
    for (y in 0 until targetH) {
      val inOuterY = y < cropY || y >= targetH - cropY
      val row = y * targetW
      for (x in 0 until targetW) {
        val p = (row + x) * 3
        if (inOuterY || x < cropX || x >= targetW - cropX) {
          bytes[p] = 255.toByte(); bytes[p + 1] = 255.toByte(); bytes[p + 2] = 255.toByte()
          continue
        }
        val b = bytes[p].toInt() and 0xFF
        val g = bytes[p + 1].toInt() and 0xFF
        val r = bytes[p + 2].toInt() and 0xFF
        val minC = kotlin.math.min(b, kotlin.math.min(g, r))
        val spread = kotlin.math.max(b, kotlin.math.max(g, r)) - minC
        if (minC >= 244 && spread <= 14) {
          bytes[p] = 255.toByte(); bytes[p + 1] = 255.toByte(); bytes[p + 2] = 255.toByte()
          continue
        }
        val nb = (b * sB).coerceIn(0f, 255f)
        val ng = (g * sG).coerceIn(0f, 255f)
        val nr = (r * sR).coerceIn(0f, 255f)
        val nMin = kotlin.math.min(nb, kotlin.math.min(ng, nr))
        val nSpread = kotlin.math.max(nb, kotlin.math.max(ng, nr)) - nMin
        if (nMin >= 245f && nSpread <= 14f) {
          bytes[p] = 255.toByte(); bytes[p + 1] = 255.toByte(); bytes[p + 2] = 255.toByte()
        } else {
          val weaveFade =
            if (nMin in 230f..245f && nSpread <= 12f) {
              val t = ((nMin - 230f) / 15f).coerceIn(0f, 1f)
              t * t * 0.90f
            } else {
              0f
            }
          bytes[p] = (nb + (255f - nb) * weaveFade).toInt().coerceIn(0, 255).toByte()
          bytes[p + 1] = (ng + (255f - ng) * weaveFade).toInt().coerceIn(0, 255).toByte()
          bytes[p + 2] = (nr + (255f - nr) * weaveFade).toInt().coerceIn(0, 255).toByte()
          inkCount++
        }
      }
    }

    // Remove isolated small stray specks/dots (including colored/red scanner specks in margins, up to 3x3 cluster)
    if (targetW >= 12 && targetH >= 12) {
      val nonWhite = BooleanArray(targetW * targetH)
      for (i in nonWhite.indices) {
        val p = i * 3
        val b = bytes[p].toInt() and 0xFF
        val g = bytes[p + 1].toInt() and 0xFF
        val r = bytes[p + 2].toInt() and 0xFF
        if (kotlin.math.min(b, kotlin.math.min(g, r)) < 245) nonWhite[i] = true
      }
      val visited = BooleanArray(targetW * targetH)
      val queue = IntArray(64)
      for (y in cropY until targetH - cropY) {
        val row = y * targetW
        for (x in cropX until targetW - cropX) {
          val start = row + x
          if (!nonWhite[start] || visited[start]) continue
          var qh = 0; var qt = 0
          queue[qt++] = start; visited[start] = true
          var large = false
          while (qh < qt) {
            val cur = queue[qh++]
            val cx = cur % targetW; val cy = cur / targetW
            for (dy in -1..1) {
              val ny = cy + dy
              if (ny !in 0 until targetH) continue
              for (dx in -1..1) {
                val nx = cx + dx
                if (nx !in 0 until targetW) continue
                val nIdx = ny * targetW + nx
                if (nonWhite[nIdx] && !visited[nIdx]) {
                  if (qt >= queue.size) { large = true; break }
                  visited[nIdx] = true; queue[qt++] = nIdx
                }
              }
              if (large) break
            }
            if (large) break
          }
          // Isolated <= 12 px dust/red speck surrounded by pure paper -> clean to pure white
          if (!large && qt <= 12) {
            for (k in 0 until qt) {
              val cp = queue[k] * 3
              bytes[cp] = 255.toByte(); bytes[cp + 1] = 255.toByte(); bytes[cp + 2] = 255.toByte()
              if (inkCount > 0) inkCount--
            }
          }
        }
      }
    }

    val totalPx = (targetW * targetH).coerceAtLeast(1)
    return PreparedInkAsset(
      width = targetW,
      height = targetH,
      cleanWhiteInkBgr = bytes,
      inkRatio = inkCount.toDouble() / totalPx.toDouble(),
    )
  }
}
