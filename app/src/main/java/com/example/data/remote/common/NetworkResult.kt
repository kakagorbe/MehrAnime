package com.example.data.remote.common

import android.content.Context
import androidx.annotation.StringRes
import com.example.R
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.Buffer

sealed interface NetworkResult<out T> {
  data class Success<T>(val data: T, val fromCache: Boolean = false) : NetworkResult<T>

  data class Error(val failure: NetworkFailure) : NetworkResult<Nothing>
}

sealed class NetworkFailure(
  val persianMessage: String,
  @StringRes val messageRes: Int,
  val cause: Throwable? = null,
) {
  open fun localizedMessage(context: Context): String = context.getString(messageRes)

  class NoInternet(cause: Throwable? = null) :
    NetworkFailure(
      "اتصال اینترنت برقرار نیست. لطفاً شبکه خود را بررسی کنید.",
      R.string.err_no_internet,
      cause,
    )

  /**
   * 1.0.9: the info server (AniList) is unreachable, but the device is
   * online — the fallback sources answered, or the connectivity check
   * says so. Shown instead of [NoInternet] so the user is never told
   * they have no internet when they do: the problem is the server on
   * this network, not their connection.
   */
  class InfoServerUnreachable(cause: Throwable? = null) :
    NetworkFailure(
      "سرور اطلاعات از این اینترنت در دسترس نیست. با فیلترشکن دوباره تلاش کنید.",
      R.string.err_info_server_unavailable,
      cause,
    )

  class Timeout(cause: Throwable? = null) :
    NetworkFailure(
      "زمان پاسخ‌گویی سرور به پایان رسید. دوباره تلاش کنید.",
      R.string.err_timeout,
      cause,
    )

  class RateLimited(val retryAfterSeconds: Int? = null, cause: Throwable? = null) :
    NetworkFailure(
      if (retryAfterSeconds != null) {
        "تعداد درخواست‌ها بیش از حد مجاز است. لطفاً $retryAfterSeconds ثانیه صبر کنید."
      } else {
        "تعداد درخواست‌ها بیش از حد مجاز است. کمی بعد دوباره تلاش کنید."
      },
      if (retryAfterSeconds != null) R.string.err_rate_limited_seconds
      else R.string.err_rate_limited,
      cause,
    ) {
    override fun localizedMessage(context: Context): String =
      if (retryAfterSeconds != null) context.getString(messageRes, retryAfterSeconds)
      else context.getString(messageRes)
  }

  class NotFound(cause: Throwable? = null) :
    NetworkFailure("محتوای مورد نظر یافت نشد.", R.string.err_not_found, cause)

  class HttpError(val code: Int, val serverMessage: String? = null, cause: Throwable? = null) :
    NetworkFailure("خطا در ارتباط با سرور (کد $code).", R.string.err_http, cause) {
    override fun localizedMessage(context: Context): String = context.getString(messageRes, code)
  }

  class ParsingError(cause: Throwable? = null) :
    NetworkFailure("خطا در پردازش اطلاعات دریافتی از سرور.", R.string.err_parsing, cause)

  class GraphQLError(val details: String) :
    NetworkFailure("خطای سرویس اطلاعات انیمه: $details", R.string.err_graphql) {
    override fun localizedMessage(context: Context): String = context.getString(messageRes, details)
  }

  class SourceUnavailable(val details: String? = null) :
    NetworkFailure(details ?: "منبع پخش در دسترس نیست.", R.string.err_source_unavailable) {
    override fun localizedMessage(context: Context): String =
      details?.takeIf { it.isNotBlank() } ?: context.getString(messageRes)
  }

  /**
   * 1.0.28 (Fix 4): every source was tried and none had this title —
   * the honest "not found anywhere" message, instead of the generic
   * [Unknown] the user used to see ("خطای غیرمنتظره رخ داد").
   */
  class NotAvailableInAnySource(cause: Throwable? = null) :
    NetworkFailure(
      "در هیچ منبعی پیدا نشد. این عنوان فعلاً قابل پخش نیست.",
      R.string.err_not_available_in_any_source,
      cause,
    )

  class Unknown(cause: Throwable? = null) :
    NetworkFailure("خطای غیرمنتظره رخ داد. لطفاً دوباره تلاش کنید.", R.string.err_unknown, cause)
}

/**
 * 1.0.6: typed HTTP error. [fetchTextCancellable] used to throw a plain
 * [IllegalStateException] for a non-2xx status, which [safeNetworkCall]
 * folded into [NetworkFailure.Unknown] — so the `HttpError` branch of
 * `failureReason` in StreamingSourceProvider (the "خطای سرور (کد …)"
 * message) was unreachable and every server error showed as "unknown
 * error". A non-2xx response now throws [HttpStatusException] and
 * [safeNetworkCall] maps it to [NetworkFailure.HttpError] with the real
 * status code. Deliberately NOT an [IOException]: that would be caught
 * by the NoInternet branch below.
 */
class HttpStatusException(val code: Int) : Exception("HTTP $code")

inline fun <T, R> NetworkResult<T>.map(transform: (T) -> R): NetworkResult<R> =
  when (this) {
    is NetworkResult.Success -> NetworkResult.Success(transform(data), fromCache)
    is NetworkResult.Error -> this
  }

suspend fun <T> safeNetworkCall(block: suspend () -> T): NetworkResult<T> {
  return try {
    NetworkResult.Success(block())
  } catch (e: CancellationException) {
    throw e
  } catch (e: UnknownHostException) {
    NetworkResult.Error(NetworkFailure.NoInternet(e))
  } catch (e: SocketTimeoutException) {
    NetworkResult.Error(NetworkFailure.Timeout(e))
  } catch (e: HttpStatusException) {
    // 1.0.6: non-2xx from fetchTextCancellable (OkHttp path, no Retrofit
    // HttpException) — same HttpError mapping, so the server code survives.
    NetworkResult.Error(NetworkFailure.HttpError(e.code, e.message, e))
  } catch (e: IOException) {
    NetworkResult.Error(NetworkFailure.NoInternet(e))
  } catch (e: Exception) {
    NetworkResult.Error(NetworkFailure.Unknown(e))
  }
}

/**
 * 1.0.4: cancellable OkHttp execution.
 *
 * The streaming clients used to call `Call.execute()`, which blocks its
 * thread with no suspension point — so `withTimeoutOrNull` in the caller
 * could never interrupt a stuck request and a resolve chain could spin for
 * minutes. These helpers run the call with `enqueue` and cancel it when the
 * awaiting coroutine is cancelled, so the 45 s resolve cap actually works.
 *
 * [fetchTextCancellable] reads the whole body on the OkHttp callback thread
 * and throws [HttpStatusException] for a non-2xx status (mapped to
 * [NetworkFailure.HttpError] by [safeNetworkCall]) or an
 * [IllegalStateException] for an empty body, matching what the clients' old
 * `fetchText` helpers did. [executeCancellable]
 * returns the raw [Response] instead — for large streamed downloads (the
 * 28 MB Bolbol index) that must never be buffered into a String; the caller
 * owns closing it.
 */
suspend fun OkHttpClient.fetchTextCancellable(request: Request): String =
  enqueueCancellable(request) { response ->
    response.use {
      if (!it.isSuccessful) throw HttpStatusException(it.code)
      val responseBody = it.body
        ?: throw IllegalStateException("Empty response body (HTTP ${it.code})")
      // fix257: hard cap on the buffered text (~16 MB). This
      // helper reads the whole body into a String, so a
      // runaway/hostile body (or a media file fetched by
      // mistake) must not OOM the app; genuinely large
      // payloads already ride executeCancellable streaming.
      // A declared length over the cap fails before a byte
      // is read; a chunked body is counted as it arrives and
      // aborted the moment it crosses the cap. Charset
      // handling matches ResponseBody.string().
      val declared = responseBody.contentLength()
      if (declared > MAX_FETCH_TEXT_BYTES) {
        throw IllegalStateException(
          "Response too large: $declared bytes (HTTP ${it.code})"
        )
      }
      val charset = responseBody.contentType()?.charset(Charsets.UTF_8)
        ?: Charsets.UTF_8
      val out = ByteArrayOutputStream()
      val buffer = Buffer()
      val source = responseBody.source()
      while (true) {
        val read = source.read(buffer, 65_536L)
        if (read == -1L) break
        if (out.size() + read > MAX_FETCH_TEXT_BYTES) {
          throw IllegalStateException(
            "Response too large: over $MAX_FETCH_TEXT_BYTES bytes (HTTP ${it.code})"
          )
        }
        out.write(buffer.readByteArray())
      }
      val body = out.toString(charset.name())
      if (body.isBlank()) throw IllegalStateException("Empty response body (HTTP ${it.code})")
      body
    }
  }

/** fix257: cap for [fetchTextCancellable]'s in-memory body. */
private const val MAX_FETCH_TEXT_BYTES = 16L * 1024 * 1024

/**
 * fix207: like [fetchTextCancellable], but a connection that
 * dies mid-body returns the bytes already read instead of
 * throwing them away. Large profile pages (Pornhub model
 * pages are ~730 KB) are truncated often enough on real
 * paths (worker relay, VPN exit) that OkHttp's body.string()
 * ProtocolException discarded attempt after attempt even
 * though the partial page already carried the canonical,
 * the h1 and every video link (live-probed 2026-12-10:
 * partial 620 KB of the NTR Anime model page held all 63
 * viewkeys). Only a blank partial rethrows. The cap keeps
 * a runaway body from buffering without bound.
 */
suspend fun OkHttpClient.fetchTextPartialCancellable(
  request: Request,
): String =
  enqueueCancellable(request) { response ->
    response.use {
      if (!it.isSuccessful) throw HttpStatusException(it.code)
      val source = it.body?.source()
        ?: throw IllegalStateException(
          "Empty response body (HTTP ${it.code})",
        )
      val out = ByteArrayOutputStream()
      val buffer = Buffer()
      try {
        while (out.size() < 4_000_000) {
          // read() returns -1 at end; readByteArray(n) would
          // throw EOF on the final short chunk and lose it.
          val read = source.read(buffer, 65_536L)
          if (read == -1L) break
          out.write(buffer.readByteArray())
        }
      } catch (e: IOException) {
        if (out.size() == 0) throw e
      }
      val body = out.toString("UTF-8")
      if (body.isBlank()) {
        throw IllegalStateException(
          "Empty response body (HTTP ${it.code})",
        )
      }
      body
    }
  }

/** Cancellable raw execution; the caller must close the returned [Response]. */
suspend fun OkHttpClient.executeCancellable(request: Request): Response =
  enqueueCancellable(request) { it }

private suspend fun <T> OkHttpClient.enqueueCancellable(
  request: Request,
  onResponse: (Response) -> T,
): T = suspendCancellableCoroutine { cont ->
  val call = newCall(request)
  cont.invokeOnCancellation { call.cancel() }
  call.enqueue(object : Callback {
    override fun onFailure(call: Call, e: IOException) {
      if (cont.isActive) cont.resumeWithException(e)
    }

    override fun onResponse(call: Call, response: Response) {
      if (!cont.isActive) {
        response.close()
        return
      }
      try {
        cont.resume(onResponse(response))
      } catch (e: Throwable) {
        response.close()
        if (cont.isActive) cont.resumeWithException(e)
      }
    }
  })
}
