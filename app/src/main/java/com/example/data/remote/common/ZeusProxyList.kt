package com.example.data.remote.common

import android.content.Context
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * 1.0.41: the ZEUS backup-proxy lists.
 *
 * Source: `https://raw.githubusercontent.com/panel-zeus/Z-E-U-S/main/proxy_vip/<CC>.txt`
 * — one plain-text file per country (62 files, verified live
 * 2026-12-04), one proxy URL per line (`http://` / `socks5://`,
 * with or without `user:pass@`). The lists are SHORT (DE has 2
 * lines, US 5, TR 1 — checked live), so testing a whole country
 * takes seconds, not minutes.
 *
 * These are PUBLIC, shared proxies — the credentials are printed in
 * the open, anyone can use them, and any entry can be slow,
 * overloaded, or dead without notice. That is exactly why they are
 * backup-only: Amin's own proxy stays the primary, and the fallback
 * chain (see [AdultProxyBackup]) tries them only when the primary
 * fails. A dead entry just fails its turn; it never breaks anything.
 *
 * Fetching goes through the shared client DIRECTLY (raw.githubuser
 * content.com is not an adult host, so the proxy selector returns
 * NO_PROXY for it). The fetched text is cached in the app's private
 * files (`zeus_proxies/<CC>.txt`) so the list works offline; a
 * refresh re-fetches it. The cache files contain the same public
 * credentials as the public repo — they live in private app storage
 * and are never logged or displayed.
 */
object ZeusProxyList {
  private const val BASE_URL =
    "https://raw.githubusercontent.com/panel-zeus/Z-E-U-S/main/proxy_vip/"

  /** Every country the repo has (live directory listing, 2026-12-04). */
  val COUNTRIES =
    listOf(
      "AD", "AE", "AL", "AM", "AT", "AU", "AZ", "BE", "BG", "BR",
      "BZ", "CA", "CH", "CN", "CO", "CR", "CU", "DE", "DK", "EE",
      "EG", "ES", "FI", "FR", "GB", "GL", "GR", "HK", "HR", "HT",
      "ID", "IE", "IL", "IN", "IQ", "IT", "JM", "JP", "KR", "KW",
      "MC", "MD", "MM", "MN", "MX", "MY", "NL", "NO", "NZ", "PA",
      "PL", "PR", "QA", "RO", "RU", "SE", "SG", "TH", "TR", "UA",
      "US", "VE",
    )

  /** Default country: DE — Amin's own proxy is the first line of DE.txt. */
  const val DEFAULT_COUNTRY = "DE"

  /** Safety cap — a list file is never expected to be this long. */
  private const val MAX_ENTRIES = 200

  private const val FETCH_TIMEOUT_MS = 10_000L

  fun rawUrl(country: String): String = BASE_URL + country.trim().uppercase() + ".txt"

  /**
   * Parses one list file: blank lines skipped, unparseable lines
   * dropped (a bad line never kills the list), deduped by host:port
   * keeping the first occurrence, capped at [MAX_ENTRIES].
   */
  fun parseList(text: String): List<ProxyEndpoint> {
    val seen = mutableSetOf<String>()
    val out = ArrayList<ProxyEndpoint>()
    for (line in text.lines()) {
      if (out.size >= MAX_ENTRIES) break
      val endpoint = ProxyEndpoint.parse(line) ?: continue
      if (seen.add(endpoint.key())) out.add(endpoint)
    }
    return out
  }

  /**
   * Fetches a country's list (network), saves it to the private
   * cache, and returns the parsed endpoints. Throws on any failure —
   * callers keep the cached list and show an error instead.
   */
  suspend fun fetchCountry(
    context: Context,
    country: String,
    client: OkHttpClient,
  ): List<ProxyEndpoint> =
    withContext(Dispatchers.IO) {
      val code = country.trim().uppercase()
      val request =
        Request.Builder()
          .url(rawUrl(code))
          .header("User-Agent", "MehrAnime/1.0")
          .build()
      // A throwaway client with a short timeout: the shared client's
      // 60 s call timeout is far too long for a tiny text file.
      val timedClient =
        client.newBuilder()
          .connectTimeout(FETCH_TIMEOUT_MS, TimeUnit.MILLISECONDS)
          .readTimeout(FETCH_TIMEOUT_MS, TimeUnit.MILLISECONDS)
          .callTimeout(FETCH_TIMEOUT_MS, TimeUnit.MILLISECONDS)
          .build()
      val raw =
        timedClient.newCall(request).execute().use { response ->
          if (!response.isSuccessful) {
            throw IOException("ZEUS list HTTP ${response.code}")
          }
          response.body?.string().orEmpty()
        }
      saveCache(context, code, raw)
      parseList(raw)
    }

  /** The private cache file for one country's list. */
  fun cacheFile(context: Context, country: String): File {
    val dir = File(context.filesDir, "zeus_proxies")
    return File(dir, country.trim().uppercase() + ".txt")
  }

  /** Writes the raw list text to the private cache (best effort). */
  fun saveCache(context: Context, country: String, rawText: String) {
    runCatching {
      val file = cacheFile(context, country)
      file.parentFile?.mkdirs()
      file.writeText(rawText, Charsets.UTF_8)
    }
  }

  /**
   * Reads the cached list for a country, or null when there is no
   * cache (or it is empty / all unparseable). Never throws.
   */
  fun loadCached(context: Context, country: String): List<ProxyEndpoint>? {
    return try {
      val file = cacheFile(context, country)
      if (!file.exists()) return null
      val parsed = parseList(file.readText(Charsets.UTF_8))
      if (parsed.isEmpty()) null else parsed
    } catch (_: Exception) {
      null
    }
  }
}
