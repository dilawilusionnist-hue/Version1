package com.example.magic

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import org.opencv.android.Utils
import org.opencv.core.CvType
import org.opencv.core.KeyPoint
import org.opencv.core.Mat
import org.opencv.core.MatOfKeyPoint
import org.opencv.core.Size
import org.opencv.features2d.AKAZE
import org.opencv.imgproc.Imgproc

/**
 * Manages the active upright 5:7 Joker reference image (`assets/reference/joker_reference.png` or
 * user's custom registered reference in `filesDir/reference/custom_joker_reference.png`),
 * precomputes & caches its AKAZE keypoints/descriptors once on disk, and builds binary artwork /
 * white-margin masks used by Cover-Not-Multiply replacement & leak verification.
 */
object JokerReferenceManager {

  private const val TAG = "JokerReferenceManager"
  private const val BUNDLED_ASSET_PATH = "reference/joker_reference.png"
  private const val REF_DIR = "reference"
  private const val CUSTOM_REF_FILE = "custom_joker_reference.png"
  private const val FEATURE_CACHE_FILE = "joker_features_v1.bin"
  private const val CACHE_MAGIC = 0x4A4B5232 // "JKR2"

  // Canonical reference feature-matching space (exact 5:7 portrait)
  const val FEATURE_W = 560
  const val FEATURE_H = 784
  const val CANONICAL_W = MagicPipelineConstants.FLAT_CARD_W
  const val CANONICAL_H = MagicPipelineConstants.FLAT_CARD_H

  data class ReferenceModel(
    val signature: String,
    val isCustom: Boolean,
    val featureW: Int,
    val featureH: Int,
    val keyPoints: List<KeyPoint>,
    val descriptors: Mat?, // CV_8UC1, rows = keyPoints.size (null on pure-JVM fallback)
    val artworkMaskFeat: BooleanArray, // true on Joker artwork / ink at FEATURE_W x FEATURE_H
    val whiteMarginMaskFeat: BooleanArray, // true cleanly outside artwork (pure margin paper)
    val artworkDilated4Full: ByteArray, // 255 on dilated-4px artwork mask at VERIFY_FLAT_W x VERIFY_FLAT_H
    val verifyW: Int,
    val verifyH: Int,
  )

  private val lock = Any()

  @Volatile
  private var cachedModel: ReferenceModel? = null

  fun isCustomReferenceActive(context: Context): Boolean = customRefFile(context).exists()

  fun customRefFile(context: Context): File =
    File(File(context.filesDir, REF_DIR), CUSTOM_REF_FILE)

  private fun cacheFile(context: Context): File =
    File(File(context.filesDir, REF_DIR), FEATURE_CACHE_FILE)

  fun invalidateCache(context: Context) {
    synchronized(lock) {
      cachedModel?.descriptors?.release()
      cachedModel = null
      runCatching { cacheFile(context).delete() }
    }
  }

  /**
   * Loads & precomputes (or restores from disk cache) the active Joker reference model.
   * Safe to call multiple times; subsequent calls return the in-memory model instantaneously.
   */
  fun ensureReady(context: Context): ReferenceModel? {
    val expectedSig = computeActiveSourceSignature(context)
    cachedModel?.let { existing ->
      val hasDesc = existing.descriptors?.let { !it.empty() } ?: (!OpenCvInitializer.ensureLoaded() && PureJvmCvHelper.isRobolectric())
      if (existing.signature == expectedSig && hasDesc) {
        return existing
      }
    }
    if (!OpenCvInitializer.ensureLoaded()) {
      if (!PureJvmCvHelper.isRobolectric()) return null
      synchronized(lock) {
        val sigNow = computeActiveSourceSignature(context)
        cachedModel?.let { existing ->
          if (existing.signature == sigNow) return existing
        }
        val refBmp = loadActiveReferenceBitmap(context) ?: return null
        return try {
          val pureModel = buildModelFromBitmapPure(refBmp, sigNow, isCustomReferenceActive(context))
          cachedModel = pureModel
          pureModel
        } finally {
          refBmp.recycle()
        }
      }
    }

    synchronized(lock) {
      val sigNow = computeActiveSourceSignature(context)
      cachedModel?.let { existing ->
        if (existing.signature == sigNow && existing.descriptors != null && !existing.descriptors.empty()) {
          return existing
        }
      }

      // 1) Try disk cache first
      readCachedModelFromDisk(cacheFile(context), sigNow)?.let { loaded ->
        cachedModel?.descriptors?.release()
        cachedModel = loaded
        Log.d(TAG, "Loaded cached Joker features (${loaded.keyPoints.size} keypoints, sig=$sigNow)")
        return loaded
      }

      // 2) Decode active reference image & compute AKAZE + artwork/margin masks once
      val refBmp = loadActiveReferenceBitmap(context) ?: return null
      return try {
        val computed = buildModelFromBitmap(refBmp, sigNow, isCustomReferenceActive(context))
        if (computed != null) {
          writeCachedModelToDisk(cacheFile(context), computed)
          cachedModel?.descriptors?.release()
          cachedModel = computed
          Log.d(TAG, "Computed & cached Joker features (${computed.keyPoints.size} keypoints, sig=$sigNow)")
        }
        computed
      } finally {
        refBmp.recycle()
      }
    }
  }

  /**
   * Saves a newly captured rectified 5:7 Joker reference photo, clears old cache, and
   * immediately computes & persists the new descriptor cache.
   */
  fun registerCustomReference(context: Context, rectifiedCardBitmap: Bitmap): ReferenceModel? {
    if (!OpenCvInitializer.ensureLoaded()) return null
    val dir = File(context.filesDir, REF_DIR).apply { mkdirs() }
    val outFile = File(dir, CUSTOM_REF_FILE)
    val tmpFile = File(dir, "$CUSTOM_REF_FILE.tmp")

    val scaled =
      if (rectifiedCardBitmap.width == CANONICAL_W && rectifiedCardBitmap.height == CANONICAL_H) {
        rectifiedCardBitmap
      } else {
        Bitmap.createScaledBitmap(rectifiedCardBitmap, CANONICAL_W, CANONICAL_H, true)
      }
    try {
      FileOutputStream(tmpFile).use { fos ->
        scaled.compress(Bitmap.CompressFormat.PNG, 100, fos)
      }
      if (outFile.exists()) outFile.delete()
      check(tmpFile.renameTo(outFile)) { "Failed to commit custom Joker reference" }
    } finally {
      if (scaled !== rectifiedCardBitmap) scaled.recycle()
      if (tmpFile.exists()) tmpFile.delete()
    }
    invalidateCache(context)
    return ensureReady(context)
  }

  /**
   * Removes any user-registered custom Joker reference and reverts cleanly to the bundled
   * `assets/reference/joker_reference.png`.
   */
  fun restoreBundledReference(context: Context): ReferenceModel? {
    val custom = customRefFile(context)
    if (custom.exists()) custom.delete()
    invalidateCache(context)
    return ensureReady(context)
  }

  fun loadActiveReferenceBitmap(context: Context): Bitmap? {
    val custom = customRefFile(context)
    val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
    if (custom.exists() && custom.length() > 1024L) {
      val bmp = BitmapFactory.decodeFile(custom.absolutePath, opts)
      if (bmp != null) return bmp
    }
    return runCatching {
      context.assets.open(BUNDLED_ASSET_PATH).use { stream ->
        BitmapFactory.decodeStream(stream, null, opts)
      }
    }.onFailure {
      Log.e(TAG, "Failed to open $BUNDLED_ASSET_PATH", it)
    }.getOrNull()
  }

  private fun computeActiveSourceSignature(context: Context): String {
    val custom = customRefFile(context)
    return if (custom.exists() && custom.length() > 1024L) {
      "custom:${custom.length()}:${custom.lastModified()}:v2"
    } else {
      val assetSize = runCatching {
        context.assets.open(BUNDLED_ASSET_PATH).use { it.available().toLong() }
      }.getOrDefault(0L)
      "bundled:$assetSize:v2"
    }
  }

  private fun buildModelFromBitmap(
    refBmp: Bitmap,
    signature: String,
    isCustom: Boolean,
  ): ReferenceModel? {
    val rgba = Mat()
    val bgrFull = Mat()
    Utils.bitmapToMat(refBmp, rgba)
    Imgproc.cvtColor(rgba, bgrFull, Imgproc.COLOR_RGBA2BGR)
    rgba.release()

    val featBgr = Mat()
    Imgproc.resize(
      bgrFull,
      featBgr,
      Size(FEATURE_W.toDouble(), FEATURE_H.toDouble()),
      0.0,
      0.0,
      Imgproc.INTER_AREA,
    )

    val featGray = Mat()
    Imgproc.cvtColor(featBgr, featGray, Imgproc.COLOR_BGR2GRAY)
    val clahe = Imgproc.createCLAHE(2.0, Size(8.0, 8.0))
    val enhancedGray = Mat()
    clahe.apply(featGray, enhancedGray)

    val akaze = AKAZE.create()
    val kpMat = MatOfKeyPoint()
    val desc = Mat()
    akaze.detectAndCompute(enhancedGray, Mat(), kpMat, desc)
    val keyPoints = kpMat.toList()
    kpMat.release()
    enhancedGray.release()
    featGray.release()

    if (keyPoints.size < 20 || desc.empty()) {
      featBgr.release()
      bgrFull.release()
      desc.release()
      return null
    }

    // Build clean binary artwork mask & clean white margin mask on canonical Joker reference
    val (artFeat, marginFeat) = buildArtworkAndMarginMasks(featBgr, FEATURE_W, FEATURE_H)
    featBgr.release()

    // Also build 4px-dilated artwork mask at VERIFY_FLAT_W x VERIFY_FLAT_H for leak verification & suppression
    val vw = MagicPipelineConstants.VERIFY_FLAT_W
    val vh = MagicPipelineConstants.VERIFY_FLAT_H
    val verifyBgr = Mat()
    Imgproc.resize(bgrFull, verifyBgr, Size(vw.toDouble(), vh.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
    bgrFull.release()
    val (artVerify, _) = buildArtworkAndMarginMasks(verifyBgr, vw, vh)
    verifyBgr.release()

    val artBytes = ByteArray(vw * vh) { idx -> if (artVerify[idx]) 255.toByte() else 0 }
    val artMat = Mat(vh, vw, CvType.CV_8UC1).apply { put(0, 0, artBytes) }
    val kSize = MagicPipelineConstants.JOKER_LEAK_DILATE_PX * 2 + 1
    val dilK = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(kSize.toDouble(), kSize.toDouble()))
    val dilMat = Mat()
    Imgproc.dilate(artMat, dilMat, dilK)
    val dilatedArtVerify = ByteArray(vw * vh)
    dilMat.get(0, 0, dilatedArtVerify)
    artMat.release()
    dilMat.release()
    dilK.release()

    return ReferenceModel(
      signature = signature,
      isCustom = isCustom,
      featureW = FEATURE_W,
      featureH = FEATURE_H,
      keyPoints = keyPoints,
      descriptors = desc,
      artworkMaskFeat = artFeat,
      whiteMarginMaskFeat = marginFeat,
      artworkDilated4Full = dilatedArtVerify,
      verifyW = vw,
      verifyH = vh,
    )
  }

  private fun buildModelFromBitmapPure(
    refBmp: Bitmap,
    signature: String,
    isCustom: Boolean,
  ): ReferenceModel {
    val featBmp =
      if (PureJvmCvHelper.isRobolectric()) PureJvmCvHelper.resizeBitmapBilinear(refBmp, FEATURE_W, FEATURE_H)
      else Bitmap.createScaledBitmap(refBmp, FEATURE_W, FEATURE_H, true)
    val featBgr = PureJvmCvHelper.bitmapToBgrBytes(featBmp)
    if (featBmp !== refBmp) featBmp.recycle()
    val (artFeat, marginFeat) = buildArtworkAndMarginMasksPure(featBgr, FEATURE_W, FEATURE_H)

    val vw = MagicPipelineConstants.VERIFY_FLAT_W
    val vh = MagicPipelineConstants.VERIFY_FLAT_H
    val verifyBmp =
      if (PureJvmCvHelper.isRobolectric()) PureJvmCvHelper.resizeBitmapBilinear(refBmp, vw, vh)
      else Bitmap.createScaledBitmap(refBmp, vw, vh, true)
    val verifyBgr = PureJvmCvHelper.bitmapToBgrBytes(verifyBmp)
    if (verifyBmp !== refBmp) verifyBmp.recycle()
    val (artVerify, _) = buildArtworkAndMarginMasksPure(verifyBgr, vw, vh)

    val rawArt = ByteArray(vw * vh) { idx -> if (artVerify[idx]) 255.toByte() else 0 }
    val dilatedArtVerify =
      MediaPipeHandSegmenter.dilateMaskPure(rawArt, vw, vh, MagicPipelineConstants.JOKER_LEAK_DILATE_PX)

    return ReferenceModel(
      signature = signature,
      isCustom = isCustom,
      featureW = FEATURE_W,
      featureH = FEATURE_H,
      keyPoints = emptyList(),
      descriptors = null,
      artworkMaskFeat = artFeat,
      whiteMarginMaskFeat = marginFeat,
      artworkDilated4Full = dilatedArtVerify,
      verifyW = vw,
      verifyH = vh,
    )
  }

  private fun buildArtworkAndMarginMasksPure(
    bgr: ByteArray,
    w: Int,
    h: Int,
  ): Pair<BooleanArray, BooleanArray> {
    val n = w * h
    val rawArt = extractRawArtMask(bgr, w, h)
    val closed = MediaPipeHandSegmenter.morphologicalClosePure(rawArt, w, h, 2)
    val dilatedArt = MediaPipeHandSegmenter.dilateMaskPure(closed, w, h, 3)
    val marginExcl = MediaPipeHandSegmenter.dilateMaskPure(closed, w, h, 6)
    val rimX = max(2, (w * 0.015f).toInt())
    val rimY = max(2, (h * 0.012f).toInt())
    val artworkMask = BooleanArray(n) { idx -> (dilatedArt[idx].toInt() and 0xFF) >= 128 }
    val marginMask = BooleanArray(n) { idx ->
      val x = idx % w
      val y = idx / w
      val insideSafeBorder = x in rimX until (w - rimX) && y in rimY until (h - rimY)
      insideSafeBorder && (marginExcl[idx].toInt() and 0xFF) < 128
    }
    return artworkMask to marginMask
  }

  private fun extractRawArtMask(
    bgr: ByteArray,
    w: Int,
    h: Int,
  ): ByteArray {
    val n = w * h
    val brightLumas = ArrayList<Int>(n / 4)
    val brightBs = ArrayList<Int>(n / 4)
    val brightGs = ArrayList<Int>(n / 4)
    val brightRs = ArrayList<Int>(n / 4)
    for (i in 0 until n step 2) {
      val p = i * 3
      val b = bgr[p].toInt() and 0xFF
      val g = bgr[p + 1].toInt() and 0xFF
      val r = bgr[p + 2].toInt() and 0xFF
      val spread = max(r, max(g, b)) - min(r, min(g, b))
      val luma = (0.299 * r + 0.587 * g + 0.114 * b).toInt()
      if (luma >= 140 && spread <= 30) {
        brightLumas.add(luma); brightBs.add(b); brightGs.add(g); brightRs.add(r)
      }
    }
    brightLumas.sort(); brightBs.sort(); brightGs.sort(); brightRs.sort()
    val pIdx = if (brightLumas.isNotEmpty()) (brightLumas.size * 0.60).toInt().coerceIn(0, brightLumas.lastIndex) else 0
    val refB = if (brightBs.isNotEmpty()) brightBs[pIdx] else 210
    val refG = if (brightGs.isNotEmpty()) brightGs[pIdx] else 210
    val refR = if (brightRs.isNotEmpty()) brightRs[pIdx] else 210
    val refLuma = 0.299 * refR + 0.587 * refG + 0.114 * refB

    val rawArt = ByteArray(n)
    val rimX = max(2, (w * 0.015f).toInt())
    val rimY = max(2, (h * 0.012f).toInt())
    for (y in 0 until h) {
      for (x in 0 until w) {
        val idx = y * w + x
        if (x < rimX || x >= w - rimX || y < rimY || y >= h - rimY) continue
        val p = idx * 3
        val b = bgr[p].toInt() and 0xFF
        val g = bgr[p + 1].toInt() and 0xFF
        val r = bgr[p + 2].toInt() and 0xFF
        val luma = 0.299 * r + 0.587 * g + 0.114 * b
        val spread = max(r, max(g, b)) - min(r, min(g, b))
        val chDiff = max(abs(b - refB), max(abs(g - refG), abs(r - refR)))
        val isInk = (refLuma - luma >= 24.0) || spread >= 22 || chDiff >= 26
        if (isInk) rawArt[idx] = 255.toByte()
      }
    }
    return rawArt
  }

  /**
   * Separates printed Joker ink/artwork from clean blank white paper margins on a flat rectified
   * reference card image. Dilates ink 2 px for safety and guarantees outer margins stay marked clean.
   */
  internal fun buildArtworkAndMarginMasks(
    flatBgr: Mat,
    w: Int,
    h: Int,
  ): Pair<BooleanArray, BooleanArray> {
    val n = w * h
    val bgr = ByteArray(n * 3)
    flatBgr.get(0, 0, bgr)

    // Estimate bright neutral paper baseline from upper/middle brightness percentiles
    val brightLumas = ArrayList<Int>(n / 4)
    val brightBs = ArrayList<Int>(n / 4)
    val brightGs = ArrayList<Int>(n / 4)
    val brightRs = ArrayList<Int>(n / 4)
    for (i in 0 until n step 2) {
      val p = i * 3
      val b = bgr[p].toInt() and 0xFF
      val g = bgr[p + 1].toInt() and 0xFF
      val r = bgr[p + 2].toInt() and 0xFF
      val spread = max(r, max(g, b)) - min(r, min(g, b))
      val luma = (0.299 * r + 0.587 * g + 0.114 * b).toInt()
      if (luma >= 140 && spread <= 30) {
        brightLumas.add(luma); brightBs.add(b); brightGs.add(g); brightRs.add(r)
      }
    }
    brightLumas.sort(); brightBs.sort(); brightGs.sort(); brightRs.sort()
    val pIdx = if (brightLumas.isNotEmpty()) (brightLumas.size * 0.60).toInt().coerceIn(0, brightLumas.lastIndex) else 0
    val refB = if (brightBs.isNotEmpty()) brightBs[pIdx] else 210
    val refG = if (brightGs.isNotEmpty()) brightGs[pIdx] else 210
    val refR = if (brightRs.isNotEmpty()) brightRs[pIdx] else 210
    val refLuma = 0.299 * refR + 0.587 * refG + 0.114 * refB

    val rawArt = ByteArray(n)
    val rimX = max(2, (w * 0.015f).toInt())
    val rimY = max(2, (h * 0.012f).toInt())
    for (y in 0 until h) {
      for (x in 0 until w) {
        val idx = y * w + x
        if (x < rimX || x >= w - rimX || y < rimY || y >= h - rimY) continue
        val p = idx * 3
        val b = bgr[p].toInt() and 0xFF
        val g = bgr[p + 1].toInt() and 0xFF
        val r = bgr[p + 2].toInt() and 0xFF
        val luma = 0.299 * r + 0.587 * g + 0.114 * b
        val spread = max(r, max(g, b)) - min(r, min(g, b))
        val chDiff = max(abs(b - refB), max(abs(g - refG), abs(r - refR)))
        // Ink/color artwork: darker than paper OR noticeable chromatic saturation (red/yellow/blue suit)
        val isInk = (refLuma - luma >= 24.0) || spread >= 22 || chDiff >= 26
        if (isInk) rawArt[idx] = 255.toByte()
      }
    }

    val rawMat = Mat(h, w, CvType.CV_8UC1).apply { put(0, 0, rawArt) }
    val kClose = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(5.0, 5.0))
    val closed = Mat()
    Imgproc.morphologyEx(rawMat, closed, Imgproc.MORPH_CLOSE, kClose)
    kClose.release()

    val kDil = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(7.0, 7.0))
    val dilatedArt = Mat()
    Imgproc.dilate(closed, dilatedArt, kDil)
    val dilatedMarginExcl = Mat()
    val kWide = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(13.0, 13.0))
    Imgproc.dilate(closed, dilatedMarginExcl, kWide)

    val artBytes = ByteArray(n)
    val marginExclBytes = ByteArray(n)
    dilatedArt.get(0, 0, artBytes)
    dilatedMarginExcl.get(0, 0, marginExclBytes)

    rawMat.release(); closed.release(); dilatedArt.release(); dilatedMarginExcl.release()
    kDil.release(); kWide.release()

    val artworkMask = BooleanArray(n) { idx -> (artBytes[idx].toInt() and 0xFF) >= 128 }
    val marginMask = BooleanArray(n) { idx ->
      val x = idx % w
      val y = idx / w
      val insideSafeBorder = x in rimX until (w - rimX) && y in rimY until (h - rimY)
      insideSafeBorder && (marginExclBytes[idx].toInt() and 0xFF) < 128
    }
    return artworkMask to marginMask
  }

  private fun writeCachedModelToDisk(file: File, model: ReferenceModel) {
    runCatching {
      file.parentFile?.mkdirs()
      val tmp = File(file.parentFile, "${file.name}.tmp")
      DataOutputStream(BufferedOutputStream(FileOutputStream(tmp))).use { out ->
        out.writeInt(CACHE_MAGIC)
        out.writeUTF(model.signature)
        out.writeBoolean(model.isCustom)
        out.writeInt(model.featureW)
        out.writeInt(model.featureH)

        out.writeInt(model.keyPoints.size)
        for (kp in model.keyPoints) {
          out.writeFloat(kp.pt.x.toFloat())
          out.writeFloat(kp.pt.y.toFloat())
          out.writeFloat(kp.size)
          out.writeFloat(kp.angle)
          out.writeFloat(kp.response)
          out.writeInt(kp.octave)
          out.writeInt(kp.class_id)
        }

        val desc = model.descriptors
        val rows = desc?.rows() ?: 0
        val cols = desc?.cols() ?: 0
        val type = desc?.type() ?: 0
        val elemSize = desc?.elemSize()?.toInt() ?: 0
        val descBytes = ByteArray(rows * cols * elemSize)
        if (desc != null && descBytes.isNotEmpty()) {
          desc.get(0, 0, descBytes)
        }
        out.writeInt(rows)
        out.writeInt(cols)
        out.writeInt(type)
        out.writeInt(descBytes.size)
        out.write(descBytes)

        writeBoolArray(out, model.artworkMaskFeat)
        writeBoolArray(out, model.whiteMarginMaskFeat)
        out.writeInt(model.verifyW)
        out.writeInt(model.verifyH)
        out.writeInt(model.artworkDilated4Full.size)
        out.write(model.artworkDilated4Full)
      }
      if (file.exists()) file.delete()
      tmp.renameTo(file)
    }.onFailure {
      Log.w(TAG, "Failed writing Joker descriptor cache: ${it.message}")
    }
  }

  private fun readCachedModelFromDisk(file: File, expectedSig: String): ReferenceModel? {
    if (!file.exists() || file.length() < 64L) return null
    return runCatching {
      DataInputStream(BufferedInputStream(FileInputStream(file))).use { inp ->
        if (inp.readInt() != CACHE_MAGIC) return null
        val sig = inp.readUTF()
        if (sig != expectedSig) return null
        val isCustom = inp.readBoolean()
        val fw = inp.readInt()
        val fh = inp.readInt()

        val kpCount = inp.readInt()
        if (kpCount !in 20..20000) return null
        val kps = ArrayList<KeyPoint>(kpCount)
        for (i in 0 until kpCount) {
          val x = inp.readFloat()
          val y = inp.readFloat()
          val sz = inp.readFloat()
          val ang = inp.readFloat()
          val resp = inp.readFloat()
          val oct = inp.readInt()
          val cls = inp.readInt()
          kps.add(KeyPoint(x, y, sz, ang, resp, oct, cls))
        }

        val rows = inp.readInt()
        val cols = inp.readInt()
        val type = inp.readInt()
        val dLen = inp.readInt()
        if (rows != kpCount || cols <= 0 || dLen <= 0 || dLen > 8_000_000) return null
        val dBytes = ByteArray(dLen)
        inp.readFully(dBytes)
        val descMat = Mat(rows, cols, type)
        descMat.put(0, 0, dBytes)

        val artFeat = readBoolArray(inp, fw * fh) ?: run { descMat.release(); return null }
        val marginFeat = readBoolArray(inp, fw * fh) ?: run { descMat.release(); return null }
        val vw = inp.readInt()
        val vh = inp.readInt()
        val vLen = inp.readInt()
        if (vLen != vw * vh) {
          descMat.release()
          return null
        }
        val dilVerify = ByteArray(vLen)
        inp.readFully(dilVerify)

        ReferenceModel(
          signature = sig,
          isCustom = isCustom,
          featureW = fw,
          featureH = fh,
          keyPoints = kps,
          descriptors = descMat,
          artworkMaskFeat = artFeat,
          whiteMarginMaskFeat = marginFeat,
          artworkDilated4Full = dilVerify,
          verifyW = vw,
          verifyH = vh,
        )
      }
    }.getOrNull()
  }

  private fun writeBoolArray(out: DataOutputStream, arr: BooleanArray) {
    out.writeInt(arr.size)
    val bytes = ByteArray(arr.size) { i -> if (arr[i]) 1 else 0 }
    out.write(bytes)
  }

  private fun readBoolArray(inp: DataInputStream, expectedSize: Int): BooleanArray? {
    val size = inp.readInt()
    if (size != expectedSize) return null
    val bytes = ByteArray(size)
    inp.readFully(bytes)
    return BooleanArray(size) { i -> bytes[i] != 0.toByte() }
  }
}
