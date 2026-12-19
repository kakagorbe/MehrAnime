package com.example.data.remote.anilist

import android.content.Context
import coil.Coil
import coil.ImageLoader
import coil.disk.DiskCache
import coil.intercept.Interceptor
import coil.memory.MemoryCache
import coil.network.HttpException
import coil.request.ErrorResult
import coil.size.Dimension
import coil.size.Precision
import com.example.R
import com.example.data.remote.adult.CHROME_USER_AGENT
import com.example.data.remote.common.DiagLogger
import com.example.data.remote.common.NetworkModule
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 1.0.10: KEPT at this path on purpose — this is generic Coil image
 * configuration (placeholder / caches / Data Saver downscale), not
 * AniList code, and `MainActivity` imports it from here. The AniList
 * client, service and DTOs around it are deleted; only this file stays
 * in the `anilist` package. (Moving it to `data.remote.common` would
 * mean a one-line import fix in `MainActivity` — the coordinator may
 * still do that later; the file itself needs no change either way.)
 */
object CoilImageConfig {
  @Volatile var isDataSaverEnabled: Boolean = false

  private val installed = AtomicBoolean(false)

  fun install(context: Context) {
    if (!installed.compareAndSet(false, true)) return
    val appContext = context.applicationContext
    val imageLoader =
      ImageLoader.Builder(appContext)
        .crossfade(true)
        // 1.0.45: posters through the DEDICATED image client (own
        // Dispatcher + 120 s call timeout — see NetworkModule), not
        // the shared streaming client: on a slow phone leg the
        // shared Dispatcher's 5/host queue burned the 60 s call
        // timeout while posters waited, and they died black.
        .okHttpClient(NetworkModule.provideImageOkHttpClient())
        // m-D12: every image gets the same placeholder / error / fallback instead
        // of a blank hole while loading or on failure.
        .placeholder(R.drawable.ic_image_placeholder)
        .error(R.drawable.ic_image_placeholder)
        .fallback(R.drawable.ic_image_placeholder)
        // m-D12: explicit cache sizing (was: Coil defaults, unbounded by us).
        .memoryCache {
          MemoryCache.Builder(appContext)
            .maxSizePercent(0.25)
            .build()
        }
        .diskCache {
          DiskCache.Builder()
            .directory(appContext.cacheDir.resolve("coil_image_cache"))
            .maxSizePercent(0.02)
            .build()
        }
        .components {
          add(
            Interceptor { chain ->
              val request = chain.request
              // 1.0.46: time the whole image load (all attempts) for
              // the diagnostics log — a still-black poster gets one
              // FINAL-FAIL line with attempts + total time + route.
              val imgStartMs = System.currentTimeMillis()
              var attempts = 1
              // fix258: the Data Saver downscale used to key on
              // "/cover/" in the URL (the old AniList path), which
              // no current source poster contains — the toggle
              // promised image savings and did nothing. It now
              // keys on the RESOLVED request size instead: only
              // card-sized images (width <= 720 px: poster cards,
              // thumbs, details poster) are capped at 360x540 +
              // RGB565. Anything larger — comic reader pages
              // (1440 px), hero banners, the full-screen glass
              // background — and any unbounded request keeps full
              // resolution, so reading quality never drops. Note
              // this caps DECODE size/memory/CPU; the network
              // bytes are the source file either way (no source
              // offers a resize parameter we can rely on).
              val resolvedWidth =
                (chain.size.width as? Dimension.Pixels)?.px
              val resolvedHeight =
                (chain.size.height as? Dimension.Pixels)?.px
              val shouldDownscale =
                isDataSaverEnabled &&
                  resolvedWidth != null &&
                  resolvedWidth in 1..720
              // fix211: Pornhub thumb CDN (pix-cdn77) 403s
              // without a pornhub Referer — live-probed
              // 2026-12-11 (200 image/jpeg with it). Signed
              // pix-fl URLs do not need it; sending it to every
              // phncdn host is harmless.
              // fix218: the same pix-cdn77 gate covers the
              // sister Aylo CDNs — ypncdn (Thumbzilla), t8cdn
              // (Tube8) and rdtcdn (RedTube) all 403 without
              // their own site's Referer and serve 200/206
              // with it (live-probed 2026-12-12). Thumbzilla
              // and the RedTube channel row were black for
              // exactly this. Domain-contains like phncdn
              // above: the site Referer to its whole CDN
              // family is harmless.
              val imageUrl = request.data as? String
              val referer =
                when {
                  imageUrl?.contains("phncdn.com") == true ->
                    "https://www.pornhub.com/"
                  imageUrl?.contains("ypncdn.com") == true ->
                    "https://www.thumbzilla.com/"
                  imageUrl?.contains("t8cdn.com") == true ->
                    "https://www.tube8.com/"
                  imageUrl?.contains("rdtcdn.com") == true ->
                    "https://www.redtube.com/"
                  else -> null
                }
              // fix240: image CDNs behind Cloudflare (live:
              // m.porn3dx.com) 403 the default OkHttp
              // User-Agent while serving the same poster 200
              // to a browser UA — direct and through the
              // worker, which forwards the UA. Every http(s)
              // image therefore carries the same browser UA
              // the API clients already use; the per-CDN
              // Referer rules above ride along unchanged.
              val refererRequest =
                if (imageUrl?.startsWith("http") == true) {
                  request.newBuilder()
                    .setHeader("User-Agent", CHROME_USER_AGENT)
                    .apply {
                      if (referer != null) setHeader("Referer", referer)
                    }
                    .build()
                } else {
                  request
                }
              val resizedRequest =
                if (shouldDownscale) {
                  refererRequest
                    .newBuilder()
                    .allowRgb565(true)
                    // Never upscale a request that is already
                    // smaller than the cap (palette 128x192,
                    // small thumbs).
                    .size(
                      width = minOf(resolvedWidth ?: 360, 360),
                      height = minOf(resolvedHeight ?: 540, 540),
                    )
                    .precision(Precision.INEXACT)
                    .build()
                } else {
                  refererRequest
                }
              val result = chain.proceed(resizedRequest)
              // 1.0.47: retries ONLY for real network/HTTP failures.
              // The vc-47 diagnostics log proved the lag: undecodable
              // thumbs fail pre-network (IllegalStateException — no
              // fetcher / no decoder, zero network attempts) and
              // were retried twice, once after a 1 s Thread.sleep
              // that held a Coil dispatcher thread; 47 failing
              // images x 3 attempts saturated the dispatcher
              // (totalMs 1020 -> 7058 in bursts of 6-7). A
              // pre-network failure can never succeed on retry, so
              // it fails fast: no retry, no sleep. The 1.0.45
              // Thread.sleep is gone entirely — a synchronous Coil
              // interceptor cannot delay without holding a thread.
              // (HttpException is a RuntimeException in Coil 2.7.0,
              // NOT an IOException — verified against the resolved
              // coil-base AAR — so the gate checks both.)
              var finalResult = result
              var lastAttempt = resizedRequest
              if (finalResult is ErrorResult && isNetworkFailure(finalResult.throwable)) {
                // 1.0.38: XVideos/XNXX `_p.jpg` thumbs (1280x720)
                // 404 for ~1 in 8 XVideos and ~1 in 2 XNXX videos
                // — retry those once with the `_t.jpg` URL
                // (600x337, same frame) instead of showing the
                // error placeholder. Only `_p.jpg` URLs ever retry,
                // and the fallback ends in `_t.jpg`, so this cannot
                // loop.
                val fallbackUrl =
                  (request.data as? String)
                    ?.takeIf { it.endsWith("_p.jpg") }
                    ?.let { it.removeSuffix("_p.jpg") + "_t.jpg" }
                if (fallbackUrl != null) {
                  lastAttempt =
                    resizedRequest.newBuilder().data(fallbackUrl).build()
                  attempts++
                  finalResult = chain.proceed(lastAttempt)
                }
                // 1.0.43: one retry of the last URL on a network
                // failure — a slow worker drops image requests
                // transiently, and a second attempt often lands.
                // Bounded to one retry: the interceptor chain is
                // linear, so re-proceeding never re-enters this
                // interceptor.
                // fix258: the same-URL retry now runs only for
                // TRANSIENT failures (IO error, 408/429/5xx). A
                // 403/404/410 answer will be the same a moment
                // later, so re-asking only spent data + radio
                // time on every dead poster in a grid; the card
                // still falls to its next candidate / placeholder
                // exactly as before, and a later scroll re-asks.
                // The _p.jpg -> _t.jpg fallback above is NOT
                // gated this way: a 404 there is its whole point.
                if (finalResult is ErrorResult && isTransientFailure(finalResult.throwable)) {
                  attempts++
                  finalResult = chain.proceed(lastAttempt)
                }
              }
              // 1.0.46: one summary line per still-failing image —
              // the per-attempt lines come from the image client's
              // network interceptor (route + ms + result each).
              // 1.0.47: when the URL is unparseable (host=?), also
              // say WHAT the data was — runtime class + first 80
              // chars, query stripped — so the next log can name
              // the source instead of guessing.
              if (finalResult is ErrorResult) {
                val data = request.data
                val (host, path) = DiagLogger.hostPath(data as? String)
                val dataDetail =
                  if (host == "?") {
                    " data=${data?.let { it::class.simpleName } ?: "null"}" +
                      ":${data?.toString()?.substringBefore('?')?.take(80).orEmpty()}"
                  } else {
                    ""
                  }
                DiagLogger.log(
                  "IMG",
                  "FINAL-FAIL host=$host path=$path " +
                    "route=${DiagLogger.routeDescription(data as? String)} " +
                    "attempts=$attempts " +
                    "totalMs=${System.currentTimeMillis() - imgStartMs} " +
                    "err=${finalResult.throwable::class.simpleName}$dataDetail",
                )
              }
              finalResult
            }
          )
        }
        .build()
    Coil.setImageLoader(imageLoader)
  }

  /**
   * 1.0.47: retryable = the request actually reached the network.
   * [IOException] covers socket/timeout/DNS failures; Coil's
   * [HttpException] (a RuntimeException in Coil 2.7.0, verified
   * against the resolved coil-base AAR) covers HTTP error codes.
   * Anything else — IllegalStateException for undecodable data,
   * no fetcher — failed before the network and can never succeed
   * on retry.
   */
  private fun isNetworkFailure(throwable: Throwable): Boolean =
    throwable is IOException || throwable is HttpException

  /**
   * fix258: worth one immediate same-URL retry — the request
   * died in transit ([IOException]: socket/timeout/DNS) or the
   * server asked us to come back (408/429) or failed on its
   * side (5xx). Other HTTP answers (403/404/410/…) are final
   * for this URL right now.
   */
  private fun isTransientFailure(throwable: Throwable): Boolean =
    when (throwable) {
      is IOException -> true
      is HttpException ->
        throwable.response.code == 408 ||
          throwable.response.code == 429 ||
          throwable.response.code >= 500
      else -> false
    }
}
