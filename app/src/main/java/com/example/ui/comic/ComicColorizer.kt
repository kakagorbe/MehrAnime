package com.example.ui.comic

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.BitmapDrawable
import coil.Coil
import coil.request.ImageRequest
import coil.request.SuccessResult
import java.io.File
import java.io.FileOutputStream
import java.nio.FloatBuffer
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * fix220: on-device manga colorization for the comic reader.
 *
 * Why on-device: the comic section is adult content, so pages must
 * never be uploaded to a third-party AI service (most of them also
 * refuse adult input, and diffusion img2img redraws faces and text).
 * This runs a real manga colorization network locally instead:
 * qweasdd/manga-colorization-v2 generator, INT8 ONNX export
 * (lookx2/manga-colorization, 32.5 MB). No API key, no server, no
 * per-page cost; after the one-time model download it works fully
 * offline. The model only guesses colors: consistency between
 * pages and canonical character colors are not guaranteed.
 *
 * Contract (from the model card + reference_colorize.py):
 * input "sketch_and_hints" float32 [1,5,H,W] with H,W multiples of
 * 32, channel 0 = grayscale in [0,1], channels 1..4 = zero hints;
 * output "rgb" float32 [1,3,H,W] in [-1,1]. Color is predicted at
 * reduced resolution, then the original ink is restored at full
 * resolution (ratio against the downscaled luminance, near-black
 * pixels forced back to gray) so line art and text stay sharp.
 *
 * Tall webtoon strips are processed in overlapping horizontal
 * tiles at a fixed inference width and feather-blended, instead of
 * squashing the whole strip into one tiny square.
 *
 * ONNX Runtime Android needs API 27+; the manifest overrides the
 * library minSdk so the rest of the app still installs on API
 * 24-26, and the reader checks the SDK level before touching this
 * class, so no ORT class is ever loaded there.
 */
object ComicColorizer {

  enum class Stage { MODEL_DOWNLOAD, PAGE_LOAD, COLORIZING, SAVING }

  data class Progress(
    val stage: Stage,
    /** 0..1 when known (model download, tile i of n), else null. */
    val fraction: Float?,
    val tile: Int = 0,
    val tiles: Int = 0,
  )

  enum class ErrorKind {
    MODEL_DOWNLOAD,
    MODEL_VERIFY,
    PAGE_LOAD,
    ALREADY_COLORED,
    INFERENCE,
    SAVE,
  }

  class ColorizeException(val kind: ErrorKind, cause: Throwable? = null) :
    Exception(kind.name, cause)

  private const val MODEL_URL =
    "https://huggingface.co/lookx2/manga-colorization/resolve/main/manga-colorizer-int8.onnx"
  private const val MODEL_BYTES = 32_536_990L
  private const val MODEL_SHA256 =
    "cbf5f19c289107f37de2add52b03c6ed713800a33ac2baf80ad3188c22c152f3"
  private const val MODEL_DIR = "colorizer"
  private const val MODEL_FILE = "manga-colorizer-int8.onnx"
  private const val CACHE_DIR = "colorized_pages"
  private const val CACHE_MAX_BYTES = 300L * 1024 * 1024

  /** Inference width; tiles are at most this wide (model card: 384/576 long side). */
  private const val INFER_WIDTH = 512
  private const val INFER_TILE_HEIGHT = 640
  private const val INFER_OVERLAP = 80

  /** Working bitmap caps so a huge strip cannot OOM the reader. */
  private const val MAX_PAGE_WIDTH = 1080
  private const val MAX_PAGE_PIXELS = 9_000_000L

  private val mutex = Mutex()

  private val downloadClient: OkHttpClient by lazy {
    OkHttpClient.Builder()
      .connectTimeout(20, TimeUnit.SECONDS)
      .readTimeout(60, TimeUnit.SECONDS)
      .build()
  }

  fun isModelReady(context: Context): Boolean {
    val file = modelFile(context)
    return file.isFile && file.length() == MODEL_BYTES
  }

  /** The cached colorized page for [imageUrl], or null. Never downloads. */
  fun cachedFile(context: Context, imageUrl: String): File? {
    val file = cacheFile(context, imageUrl)
    return if (file.isFile && file.length() > 0) file else null
  }

  /**
   * Colorizes one page and returns the cached JPEG file. A cache
   * hit returns immediately. Throws [ColorizeException] with an
   * honest [ErrorKind]; cancellation leaves no partial cache file.
   * [force] skips the already-colored check.
   */
  suspend fun colorize(
    context: Context,
    imageUrl: String,
    force: Boolean = false,
    onProgress: (Progress) -> Unit,
  ): File =
    mutex.withLock {
      withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        cachedFile(appContext, imageUrl)?.let { return@withContext it }

        val model = ensureModel(appContext, onProgress)

        onProgress(Progress(Stage.PAGE_LOAD, null))
        val page = loadPageBitmap(appContext, imageUrl)
        try {
          if (!force && looksAlreadyColored(page)) {
            throw ColorizeException(ErrorKind.ALREADY_COLORED)
          }
          val colored = runColorization(model, page, onProgress)
          try {
            onProgress(Progress(Stage.SAVING, null))
            saveToCache(appContext, imageUrl, colored)
          } finally {
            colored.recycle()
          }
        } finally {
          page.recycle()
        }
      }
    }

  // ------------------------------------------------------------------
  // Model download (one time, size + SHA-256 verified)
  // ------------------------------------------------------------------

  private fun modelFile(context: Context): File =
    File(File(context.filesDir, MODEL_DIR), MODEL_FILE)

  private suspend fun ensureModel(
    context: Context,
    onProgress: (Progress) -> Unit,
  ): File {
    val target = modelFile(context)
    if (target.isFile && target.length() == MODEL_BYTES) return target
    target.parentFile?.mkdirs()
    val tmp = File(target.parentFile, "$MODEL_FILE.part")
    tmp.delete()
    onProgress(Progress(Stage.MODEL_DOWNLOAD, 0f))
    try {
      val request =
        Request.Builder().url(MODEL_URL)
          .header("User-Agent", "MehrAnime")
          .build()
      downloadClient.newCall(request).execute().use { response ->
        if (!response.isSuccessful) {
          throw ColorizeException(ErrorKind.MODEL_DOWNLOAD)
        }
        val body = response.body ?: throw ColorizeException(ErrorKind.MODEL_DOWNLOAD)
        body.byteStream().use { input ->
          FileOutputStream(tmp).use { output ->
            val buffer = ByteArray(64 * 1024)
            var done = 0L
            while (true) {
              currentCoroutineContext().ensureActive()
              val read = input.read(buffer)
              if (read < 0) break
              output.write(buffer, 0, read)
              done += read
              onProgress(
                Progress(
                  Stage.MODEL_DOWNLOAD,
                  (done.toFloat() / MODEL_BYTES.toFloat()).coerceIn(0f, 1f),
                )
              )
            }
          }
        }
      }
    } catch (e: ColorizeException) {
      tmp.delete()
      throw e
    } catch (e: Exception) {
      tmp.delete()
      if (e is kotlinx.coroutines.CancellationException) throw e
      throw ColorizeException(ErrorKind.MODEL_DOWNLOAD, e)
    }
    if (tmp.length() != MODEL_BYTES || sha256Hex(tmp) != MODEL_SHA256) {
      tmp.delete()
      throw ColorizeException(ErrorKind.MODEL_VERIFY)
    }
    target.delete()
    if (!tmp.renameTo(target)) {
      tmp.delete()
      throw ColorizeException(ErrorKind.MODEL_DOWNLOAD)
    }
    return target
  }

  // ------------------------------------------------------------------
  // Page loading through Coil (same proxy / Referer / cache route
  // the reader itself uses, so hotlink-protected hosts still work)
  // ------------------------------------------------------------------

  private suspend fun loadPageBitmap(context: Context, imageUrl: String): Bitmap {
    val request =
      ImageRequest.Builder(context)
        .data(imageUrl)
        .allowHardware(false)
        .size(1440, 8192)
        .build()
    val result =
      try {
        Coil.imageLoader(context).execute(request)
      } catch (e: Exception) {
        if (e is kotlinx.coroutines.CancellationException) throw e
        throw ColorizeException(ErrorKind.PAGE_LOAD, e)
      }
    val drawable =
      (result as? SuccessResult)?.drawable
        ?: throw ColorizeException(ErrorKind.PAGE_LOAD)
    val source =
      (drawable as? BitmapDrawable)?.bitmap
        ?: throw ColorizeException(ErrorKind.PAGE_LOAD)
    // Composite transparency onto white and cap the working size.
    var bitmap = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
    Canvas(bitmap).apply {
      drawColor(Color.WHITE)
      drawBitmap(source, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG))
    }
    val scale =
      min(
        1f,
        min(
          MAX_PAGE_WIDTH.toFloat() / bitmap.width.toFloat(),
          kotlin.math.sqrt(
            MAX_PAGE_PIXELS.toFloat() /
              (bitmap.width.toFloat() * bitmap.height.toFloat())
          ),
        ),
      )
    if (scale < 1f) {
      val scaled =
        Bitmap.createScaledBitmap(
          bitmap,
          max(1, (bitmap.width * scale).roundToInt()),
          max(1, (bitmap.height * scale).roundToInt()),
          true,
        )
      bitmap.recycle()
      bitmap = scaled
    }
    return bitmap
  }

  /** Sampled saturation check: a real color page is not recolored silently. */
  private fun looksAlreadyColored(bitmap: Bitmap): Boolean {
    val stepX = max(1, bitmap.width / 64)
    val stepY = max(1, bitmap.height / 64)
    var sampled = 0
    var saturated = 0
    var y = 0
    while (y < bitmap.height) {
      var x = 0
      while (x < bitmap.width) {
        val pixel = bitmap.getPixel(x, y)
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        if (max(r, max(g, b)) - min(r, min(g, b)) > 40) saturated++
        sampled++
        x += stepX
      }
      y += stepY
    }
    return sampled > 0 && saturated.toFloat() / sampled.toFloat() > 0.08f
  }

  // ------------------------------------------------------------------
  // Inference: overlapping tiles + ink restoration + feather blend
  // ------------------------------------------------------------------

  private suspend fun runColorization(
    model: File,
    page: Bitmap,
    onProgress: (Progress) -> Unit,
  ): Bitmap {
    val scale = min(1f, INFER_WIDTH.toFloat() / page.width.toFloat())
    val inferW = max(32, (page.width * scale).roundToInt())
    val tileH = max(64, (INFER_TILE_HEIGHT / scale).roundToInt())
    val overlap = max(16, (INFER_OVERLAP / scale).roundToInt())
    val step = max(32, tileH - overlap)
    val tileTops = mutableListOf<Int>()
    var top = 0
    while (true) {
      tileTops += top
      if (top + tileH >= page.height) break
      top += step
    }

    val output = Bitmap.createBitmap(page.width, page.height, Bitmap.Config.ARGB_8888)
    val env = OrtEnvironment.getEnvironment()
    val options =
      OrtSession.SessionOptions().apply {
        setIntraOpNumThreads(4)
        setInterOpNumThreads(1)
        setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
        setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        addConfigEntry("session.intra_op.allow_spinning", "0")
        addConfigEntry("session.inter_op.allow_spinning", "0")
      }
    try {
      env.createSession(model.absolutePath, options).use { session ->
        tileTops.forEachIndexed { index, tileTop ->
          currentCoroutineContext().ensureActive()
          onProgress(
            Progress(
              Stage.COLORIZING,
              index.toFloat() / tileTops.size.toFloat(),
              tile = index + 1,
              tiles = tileTops.size,
            )
          )
          val tileBottom = min(page.height, tileTop + tileH)
          val tile =
            Bitmap.createBitmap(page, 0, tileTop, page.width, tileBottom - tileTop)
          try {
            val coloredTile = colorizeTile(env, session, tile, inferW)
            try {
              blendTile(output, coloredTile, tileTop, if (index == 0) 0 else overlap)
            } finally {
              coloredTile.recycle()
            }
          } finally {
            tile.recycle()
          }
        }
      }
    } catch (e: kotlinx.coroutines.CancellationException) {
      output.recycle()
      throw e
    } catch (e: OutOfMemoryError) {
      output.recycle()
      throw ColorizeException(ErrorKind.INFERENCE, e)
    } catch (e: ColorizeException) {
      output.recycle()
      throw e
    } catch (e: Exception) {
      output.recycle()
      throw ColorizeException(ErrorKind.INFERENCE, e)
    } finally {
      options.close()
    }
    onProgress(Progress(Stage.COLORIZING, 1f, tileTops.size, tileTops.size))
    return output
  }

  /** One tile: predict color at inference size, restore ink at tile size. */
  private fun colorizeTile(
    env: OrtEnvironment,
    session: OrtSession,
    tile: Bitmap,
    inferW: Int,
  ): Bitmap {
    val inferH = max(32, (tile.height.toFloat() * inferW / tile.width).roundToInt())
    val paddedW = ceil(inferW / 32f).toInt() * 32
    val paddedH = ceil(inferH / 32f).toInt() * 32

    val small = Bitmap.createScaledBitmap(tile, inferW, inferH, true)
    val smallPixels = IntArray(inferW * inferH)
    small.getPixels(smallPixels, 0, inferW, 0, 0, inferW, inferH)
    small.recycle()

    // Channel 0 = grayscale [0,1], white padding, hint channels zero.
    val input = FloatBuffer.allocate(5 * paddedW * paddedH)
    for (y in 0 until paddedH) {
      for (x in 0 until paddedW) {
        val gray =
          if (x < inferW && y < inferH) {
            luminance(smallPixels[y * inferW + x]) / 255f
          } else {
            1f
          }
        input.put(y * paddedW + x, gray)
      }
    }
    input.rewind()

    val predictedSmall: Bitmap
    OnnxTensor.createTensor(
      env,
      input,
      longArrayOf(1, 5, paddedH.toLong(), paddedW.toLong()),
    ).use { tensor ->
      session.run(mapOf("sketch_and_hints" to tensor)).use { result ->
        val outTensor =
          result.get(0) as? OnnxTensor
            ?: throw ColorizeException(ErrorKind.INFERENCE)
        val out = outTensor.floatBuffer
        val plane = paddedW * paddedH
        if (out.remaining() < 3 * plane) {
          throw ColorizeException(ErrorKind.INFERENCE)
        }
        val pixels = IntArray(inferW * inferH)
        for (y in 0 until inferH) {
          for (x in 0 until inferW) {
            val i = y * paddedW + x
            val r = channelTo255(out.get(i))
            val g = channelTo255(out.get(plane + i))
            val b = channelTo255(out.get(2 * plane + i))
            pixels[y * inferW + x] = Color.rgb(r, g, b)
          }
        }
        predictedSmall =
          Bitmap.createBitmap(pixels, inferW, inferH, Bitmap.Config.ARGB_8888)
      }
    }

    // Ink restoration (reference retain_ink): scale the predicted
    // color by original luminance over its downscaled luminance,
    // and force near-black pixels back to pure gray.
    val predicted = Bitmap.createScaledBitmap(predictedSmall, tile.width, tile.height, true)
    predictedSmall.recycle()
    val lowGraySmall =
      Bitmap.createBitmap(
        IntArray(inferW * inferH) { i ->
          val gray = luminance(smallPixels[i])
          Color.rgb(gray, gray, gray)
        },
        inferW,
        inferH,
        Bitmap.Config.ARGB_8888,
      )
    val lowGray = Bitmap.createScaledBitmap(lowGraySmall, tile.width, tile.height, true)
    lowGraySmall.recycle()

    val tilePixels = IntArray(tile.width * tile.height)
    tile.getPixels(tilePixels, 0, tile.width, 0, 0, tile.width, tile.height)
    val predictedPixels = IntArray(tile.width * tile.height)
    predicted.getPixels(predictedPixels, 0, tile.width, 0, 0, tile.width, tile.height)
    predicted.recycle()
    val lowPixels = IntArray(tile.width * tile.height)
    lowGray.getPixels(lowPixels, 0, tile.width, 0, 0, tile.width, tile.height)
    lowGray.recycle()

    for (i in tilePixels.indices) {
      val gray = luminance(tilePixels[i]) / 255f
      if (gray < 0.07f) {
        val v = (gray * 255f).roundToInt().coerceIn(0, 255)
        tilePixels[i] = Color.rgb(v, v, v)
      } else {
        val low = luminance(lowPixels[i]) / 255f
        val ratio = ((gray + 0.02f) / (low + 0.02f)).coerceIn(0f, 2f)
        val p = predictedPixels[i]
        tilePixels[i] =
          Color.rgb(
            (Color.red(p) * ratio).roundToInt().coerceIn(0, 255),
            (Color.green(p) * ratio).roundToInt().coerceIn(0, 255),
            (Color.blue(p) * ratio).roundToInt().coerceIn(0, 255),
          )
      }
    }
    return Bitmap.createBitmap(tilePixels, tile.width, tile.height, Bitmap.Config.ARGB_8888)
  }

  /** Feather-blends [tile] into [output] over the top [overlap] rows. */
  private fun blendTile(output: Bitmap, tile: Bitmap, top: Int, overlap: Int) {
    val width = tile.width
    val pixels = IntArray(width * tile.height)
    tile.getPixels(pixels, 0, width, 0, 0, width, tile.height)
    val blendRows = min(overlap, tile.height)
    if (blendRows > 0 && top > 0) {
      val existing = IntArray(width * blendRows)
      output.getPixels(existing, 0, width, 0, top, width, blendRows)
      for (y in 0 until blendRows) {
        val alpha = (y + 1).toFloat() / (blendRows + 1).toFloat()
        for (x in 0 until width) {
          val i = y * width + x
          val from = existing[i]
          val to = pixels[i]
          pixels[i] =
            Color.rgb(
              mix(Color.red(from), Color.red(to), alpha),
              mix(Color.green(from), Color.green(to), alpha),
              mix(Color.blue(from), Color.blue(to), alpha),
            )
        }
      }
    }
    output.setPixels(pixels, 0, width, 0, top, width, tile.height)
  }

  private fun mix(from: Int, to: Int, alpha: Float): Int =
    (from + (to - from) * alpha).roundToInt().coerceIn(0, 255)

  private fun luminance(pixel: Int): Int =
    (Color.red(pixel) * 299 + Color.green(pixel) * 587 + Color.blue(pixel) * 114) / 1000

  private fun channelTo255(value: Float): Int {
    if (!value.isFinite()) throw ColorizeException(ErrorKind.INFERENCE)
    return ((value * 0.5f + 0.5f) * 255f).roundToInt().coerceIn(0, 255)
  }

  // ------------------------------------------------------------------
  // Result cache (keyed by page URL + model identity, size-pruned)
  // ------------------------------------------------------------------

  private fun cacheFile(context: Context, imageUrl: String): File {
    val digest = MessageDigest.getInstance("SHA-256")
    val key =
      digest.digest("$imageUrl|$MODEL_SHA256".toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
    return File(File(context.cacheDir, CACHE_DIR), "$key.jpg")
  }

  private fun saveToCache(context: Context, imageUrl: String, bitmap: Bitmap): File {
    val target = cacheFile(context, imageUrl)
    target.parentFile?.mkdirs()
    val tmp = File(target.parentFile, target.name + ".part")
    try {
      FileOutputStream(tmp).use { output ->
        if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 90, output)) {
          throw ColorizeException(ErrorKind.SAVE)
        }
      }
      target.delete()
      if (!tmp.renameTo(target)) throw ColorizeException(ErrorKind.SAVE)
    } catch (e: ColorizeException) {
      tmp.delete()
      throw e
    } catch (e: Exception) {
      tmp.delete()
      throw ColorizeException(ErrorKind.SAVE, e)
    }
    pruneCache(target.parentFile)
    return target
  }

  private fun pruneCache(dir: File?) {
    val files = dir?.listFiles()?.filter { it.isFile } ?: return
    var total = files.sumOf { it.length() }
    if (total <= CACHE_MAX_BYTES) return
    for (file in files.sortedBy { it.lastModified() }) {
      if (total <= CACHE_MAX_BYTES) break
      total -= file.length()
      file.delete()
    }
  }

  private fun sha256Hex(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
      val buffer = ByteArray(64 * 1024)
      while (true) {
        val read = input.read(buffer)
        if (read < 0) break
        digest.update(buffer, 0, read)
      }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
  }
}
