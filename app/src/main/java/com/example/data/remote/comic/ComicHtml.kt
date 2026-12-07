package com.example.data.remote.comic

import com.example.data.remote.adult.CHROME_USER_AGENT
import com.example.data.remote.common.HttpStatusException
import com.example.data.remote.common.NetworkFailure
import com.example.data.remote.common.fetchTextCancellable
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.net.UnknownHostException
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * 1.0.72: shared plumbing for the HTML-scraping comic clients
 * (e-hentai, 3hentai, hentaifox, mangadistrict). The 1.0.71
 * clients keep their own copies; new clients share these so the
 * four parsers stay about their own markup only.
 *
 * Every fetch rides the shared streaming OkHttp client, so the
 * adult-proxy selector routes it like all adult traffic. Parsing
 * is regex/string work on purpose: the app has no HTML parser
 * dependency and each source's markup anchors are stable ids and
 * classes (live-verified in the source research and re-probed
 * this round).
 */

/** GETs [url] as HTML text with the browser user agent. */
internal suspend fun OkHttpClient.fetchComicHtml(url: String): String {
  val request =
    Request.Builder()
      .url(url)
      .header("Accept", "text/html,application/xhtml+xml")
      .header("User-Agent", CHROME_USER_AGENT)
      .build()
  return fetchTextCancellable(request)
}

/** The one failure mapping every comic client reports. */
internal fun comicMapFailure(e: Exception): NetworkFailure =
  when (e) {
    is HttpStatusException ->
      when (e.code) {
        404 -> NetworkFailure.NotFound(e)
        429 -> NetworkFailure.RateLimited(cause = e)
        else -> NetworkFailure.HttpError(e.code, e.message, e)
      }
    is UnknownHostException -> NetworkFailure.NoInternet(e)
    is SocketTimeoutException -> NetworkFailure.Timeout(e)
    is IOException -> NetworkFailure.NoInternet(e)
    else -> NetworkFailure.Unknown(e)
  }

/** URL-encodes a query value (spaces as %20, never +). */
internal fun comicEncode(value: String): String =
  URLEncoder.encode(value, Charsets.UTF_8.name()).replace("+", "%20")

/**
 * Decodes the HTML entities the comic sources actually emit:
 * named basics plus decimal/hex numeric references. Unknown
 * entities are left as-is rather than guessed.
 */
internal fun comicDecodeEntities(value: String): String {
  if ('&' !in value) return value
  val out = StringBuilder(value.length)
  var i = 0
  while (i < value.length) {
    val ch = value[i]
    if (ch != '&') {
      out.append(ch)
      i++
      continue
    }
    val semi = value.indexOf(';', i)
    if (semi < 0 || semi - i > 10) {
      out.append(ch)
      i++
      continue
    }
    val entity = value.substring(i + 1, semi)
    val decoded =
      when {
        entity == "amp" -> "&"
        entity == "lt" -> "<"
        entity == "gt" -> ">"
        entity == "quot" -> "\""
        entity == "apos" || entity == "#039" || entity == "#39" -> "'"
        entity == "nbsp" -> " "
        entity.startsWith("#x") || entity.startsWith("#X") ->
          entity.drop(2).toIntOrNull(16)?.let { codePointString(it) }
        entity.startsWith("#") ->
          entity.drop(1).toIntOrNull()?.let { codePointString(it) }
        else -> null
      }
    if (decoded == null) {
      out.append(ch)
      i++
    } else {
      out.append(decoded)
      i = semi + 1
    }
  }
  return out.toString()
}

private fun codePointString(codePoint: Int): String? =
  if (codePoint in 1..0x10FFFF) String(Character.toChars(codePoint)) else null

/** Strips tags and decodes entities — synopsis/plain-text fields. */
internal fun comicStripHtml(html: String?): String {
  val raw = html?.trim().orEmpty()
  if (raw.isBlank()) return ""
  val out = StringBuilder()
  var inTag = false
  for (ch in raw) {
    when {
      ch == '<' -> inTag = true
      ch == '>' -> {
        inTag = false
        out.append(' ')
      }
      !inTag -> out.append(ch)
    }
  }
  return comicDecodeEntities(out.toString())
    .replace(Regex("\\s+"), " ")
    .trim()
}

/** First capture group of [regex] in [html], entity-decoded. */
internal fun comicFirstGroup(html: String, regex: Regex): String? =
  regex.find(html)?.groupValues?.getOrNull(1)
    ?.let { comicDecodeEntities(it).trim() }
    ?.takeIf { it.isNotBlank() }
