package com.example.data.remote.adult

import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import com.example.data.remote.common.AdultHosts
import com.example.data.remote.common.AdultWorkerManager
import com.example.data.remote.common.NetworkModule
import java.io.ByteArrayInputStream
import okhttp3.Request

/**
 * WebView half of the adult Worker routing. WebViews ignore OkHttp,
 * so adult-host GETs inside a WebView (Hanime signer's vendor script,
 * adult embed pages) are intercepted here and fetched through the
 * shared OkHttp client instead — which wraps worker hosts via the
 * Worker, routes the four Cloudflare-blocked sources through the
 * private-proxy backup, or goes direct while the VPN bypass is
 * on. The page keeps its
 * real URLs, so relative script/WASM loads resolve normally.
 *
 * Non-GET adult requests cannot be intercepted with a body through
 * this API; while the Worker should be on they are answered with an
 * honest empty 502 instead of leaking direct, and while the bypass
 * is on they load normally as before. Adult GETs always go through
 * the shared client (fix266): it already tries direct first while
 * the bypass is on and falls back on failure, so the WebView keeps
 * that fallback instead of loading direct with none. Returns null
 * for everything that may load normally (non-adult, or non-GET
 * while the bypass is on).
 */
object AdultWebViewWorker {

  fun intercept(request: WebResourceRequest?): WebResourceResponse? {
    val uri = request?.url ?: return null
    val host = uri.host?.lowercase().orEmpty()
    if (!AdultHosts.isAdultHost(host)) return null
    if (!request.method.equals("GET", ignoreCase = true)) {
      // Non-GET keeps its old behaviour exactly: direct while the
      // bypass is on, honest 502 while the Worker should be on.
      if (!AdultWorkerManager.workerActive()) return null
      return WebResourceResponse(
        "text/plain", "utf-8", 502, "Bad Gateway",
        emptyMap(), ByteArrayInputStream(ByteArray(0)),
      )
    }
    return try {
      val builder = Request.Builder().url(uri.toString())
      for ((name, value) in request.requestHeaders.orEmpty()) {
        if (!name.equals("Host", ignoreCase = true)) {
          runCatching { builder.header(name, value) }
        }
      }
      val response = NetworkModule.provideStreamingOkHttpClient()
        .newCall(builder.build()).execute()
      val body = response.body
      val contentType = body?.contentType()?.toString() ?: "application/octet-stream"
      val mime = contentType.substringBefore(";").trim()
        .ifBlank { "application/octet-stream" }
      val charset = body?.contentType()?.charset()?.name() ?: "utf-8"
      val headers = LinkedHashMap<String, String>()
      for (name in response.headers.names()) {
        if (name.equals("Content-Encoding", true) ||
          name.equals("Content-Length", true) ||
          name.equals("Transfer-Encoding", true)
        ) continue
        response.header(name)?.let { headers[name] = it }
      }
      WebResourceResponse(
        mime, charset, response.code,
        response.message.ifBlank { "OK" },
        headers,
        body?.byteStream() ?: ByteArrayInputStream(ByteArray(0)),
      )
    } catch (_: Exception) {
      WebResourceResponse(
        "text/plain", "utf-8", 502, "Bad Gateway",
        emptyMap(), ByteArrayInputStream(ByteArray(0)),
      )
    }
  }
}
