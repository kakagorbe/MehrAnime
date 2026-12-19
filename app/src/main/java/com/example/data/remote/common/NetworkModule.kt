package com.example.data.remote.common

import java.util.concurrent.TimeUnit
import okhttp3.Dispatcher
import okhttp3.OkHttpClient

/**
 * 1.0.10: MOVED here from `data.remote.anilist.NetworkModule` — the file
 * is generic HTTP-client configuration, not AniList code, and AniList is
 * gone. The old path is deleted (see REPORT.md); callers import this
 * package now (`EpisodeDownloadWorker`, `PlayerActivity` — one-line
 * import fix each).
 *
 * What was removed with AniList: the AniList OkHttp client (with its
 * rate-limit interceptor), `provideAniListApiService` (Retrofit) and
 * `provideMoshi` (nothing needs Moshi any more — the only Moshi users
 * were the AniList DTOs and service). The streaming client below is the
 * only client left.
 */
object NetworkModule {

  private const val CONNECT_TIMEOUT_SECONDS = 15L
  private const val READ_TIMEOUT_SECONDS = 25L
  private const val WRITE_TIMEOUT_SECONDS = 25L

  /**
   * 1.0.3: streaming-only client. The old AniList client paced every
   * request through a rate-limit interceptor (667 ms minimum interval,
   * up to 120 s sleep on a 429) and rewrote the User-Agent — correct
   * for AniList, fatal for stream resolve: a single resolve runs a long
   * fallback chain, so the pacing alone stretched it to minutes and the
   * user only ever saw an infinite spinner. Streaming gets no
   * interceptor and a 60 s call timeout, so a resolve either returns or
   * fails within a bounded time (the ViewModel adds its own 45 s cap).
   */
  private val streamingOkHttpClientInstance: OkHttpClient by lazy {
    OkHttpClient.Builder()
      // fix262: back to OkHttp's default 5 requests per host
      // on the shared lane. fix257 raised it to 10, but every
      // adult call lands on the one current worker host, so
      // 10 simultaneous same-host calls could trip 429s and
      // kill list loading; 5 was the proven value. Total
      // stays 64; images keep their own 16/host lane below.
      .dispatcher(
        Dispatcher().apply {
          maxRequests = 64
          maxRequestsPerHost = 5
        }
      )
      .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
      .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
      .writeTimeout(WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
      .callTimeout(60, TimeUnit.SECONDS)
      // Adult traffic: most hosts go through a Cloudflare Worker
      // (this application interceptor rewrites worker-host URLs to
      // the current worker, fallback to the next on failure); the
      // four Cloudflare-blocked sources (XVideos/XNXX/Eporner/
      // xHamster + CDNs) go through the proxy backup chain via
      // this ProxySelector (private proxy first, ZEUS public
      // backups tested and connected automatically if it dies).
      // The routes are mutually exclusive per host. Normal anime
      // stays direct. newBuilder() copies keep both (download
      // worker, Coil, player media client).
      .proxySelector(AdultProxyBackupSelector())
      .proxyAuthenticator(AdultProxyBackupAuthenticator())
      .addInterceptor(AdultWorkerInterceptor())
      .addNetworkInterceptor(DiagAdultNetworkInterceptor())
      .build()
  }

  fun provideStreamingOkHttpClient(): OkHttpClient = streamingOkHttpClientInstance

  /**
   * 1.0.45: images get their OWN client, built from the shared one
   * (same worker interceptor + proxy selector, so routing and the VPN
   * bypass are unchanged). The shared client was starving them:
   * ONE Dispatcher served the feed fetches, the 4.5 MB
   * Hanime catalog AND every poster at once, and the 60 s call
   * timeout — which starts at enqueue, so queued requests burn
   * it while waiting — killed the queued posters on a slow phone
   * leg (worker or VPN), leaving black placeholders. Images are
   * bulk, feeds are latency-sensitive: separate lanes. 16/host
   * lets a row of same-host thumbs start together instead of
   * queueing; 120 s call timeout gives a slow leg room to finish
   * each image. Coil is the only user.
   *
   * 1.0.46: both clients carry a diagnostics network interceptor
   * (DiagLogger.kt) — image attempts on this client, adult-host
   * failures + first-ok on the shared one.
   */
  private val imageOkHttpClientInstance: OkHttpClient by lazy {
    streamingOkHttpClientInstance.newBuilder()
      .dispatcher(
        Dispatcher().apply {
          maxRequests = 64
          maxRequestsPerHost = 16
        }
      )
      .callTimeout(120, TimeUnit.SECONDS)
      // 1.0.46: diagnostics — every image attempt (route + ms +
      // result). The streaming client's adult interceptor is
      // inherited through newBuilder but skips image URLs, so one
      // poster is exactly one IMG line per attempt.
      .addNetworkInterceptor(DiagImageNetworkInterceptor())
      .build()
  }

  fun provideImageOkHttpClient(): OkHttpClient = imageOkHttpClientInstance

}
