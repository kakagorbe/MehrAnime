package com.example.data.remote.common

import java.net.InetSocketAddress
import java.net.Proxy

/**
 * 1.0.41: one proxy endpoint — Amin's own primary, or a ZEUS backup.
 *
 * A proxy URL has one of these shapes (both verified live in the ZEUS
 * lists 2026-12-04, e.g. DE.txt / US.txt / TR.txt):
 * - `http://host:port` or `http://user:pass@host:port`
 * - `socks5://user:pass@host:port` (also plain `socks://`)
 * - bare `host:port` (the primary address field) — means HTTP, no auth.
 *
 * The password lives ONLY in this object. It is never logged and
 * never shown (there is no proxy UI any more). The full URL of the
 * last healthy backup is kept in the app's private preferences so
 * the fallback chain can try it right after the primary.
 *
 * IPv6 literals are not supported (all known proxies are IPv4 /
 * hostnames).
 */
enum class ProxyScheme {
  HTTP,
  SOCKS5,
}

data class ProxyEndpoint(
  val scheme: ProxyScheme,
  val host: String,
  val port: Int,
  val username: String? = null,
  val password: String? = null,
) {
  val hasAuth: Boolean get() = !username.isNullOrBlank() && password != null

  fun toJavaProxy(): Proxy =
    Proxy(
      if (scheme == ProxyScheme.SOCKS5) Proxy.Type.SOCKS else Proxy.Type.HTTP,
      InetSocketAddress(host, port),
    )

  /**
   * The full URL, for persisting a pinned selection. Contains the
   * password when the endpoint has one — store it only in private
   * preferences, never show it, never log it.
   */
  fun toUrl(): String {
    val schemeText = if (scheme == ProxyScheme.SOCKS5) "socks5://" else "http://"
    val auth = if (!username.isNullOrBlank() && password != null) "$username:$password@" else ""
    return "$schemeText$auth$host:$port"
  }

  /** Identity for dedupe — host:port only (credentials never identify an endpoint). */
  fun key(): String = "${scheme.name.lowercase()}://$host:$port"

  companion object {
    /** Amin's own proxy (also the first line of the ZEUS DE list). */
    const val DEFAULT_PRIMARY_ADDRESS = "103.237.102.191:11111"

    /**
     * Parses a proxy URL (see the class doc). Null when the text is
     * not a usable proxy — callers treat null as "no proxy" (fail
     * safe: never proxy to garbage, never crash).
     */
    fun parse(raw: String?): ProxyEndpoint? {
      val text = raw.orEmpty().trim()
      if (text.isBlank()) return null
      val (scheme, noScheme) =
        when {
          text.startsWith("http://") -> ProxyScheme.HTTP to text.removePrefix("http://")
          text.startsWith("https://") -> ProxyScheme.HTTP to text.removePrefix("https://")
          text.startsWith("socks5://") -> ProxyScheme.SOCKS5 to text.removePrefix("socks5://")
          text.startsWith("socks://") -> ProxyScheme.SOCKS5 to text.removePrefix("socks://")
          else -> ProxyScheme.HTTP to text
        }
      val clean = noScheme.trimEnd('/')
      if (clean.isBlank()) return null
      // userinfo is everything before the LAST '@' (a password could
      // itself contain '@'; the host never does).
      val (userinfo, hostPort) =
        if ('@' in clean) {
          val at = clean.lastIndexOf('@')
          clean.substring(0, at) to clean.substring(at + 1)
        } else {
          null to clean
        }
      var username: String? = null
      var password: String? = null
      if (userinfo != null) {
        // Split at the FIRST ':' — a password may contain ':'.
        val colon = userinfo.indexOf(':')
        if (colon < 0) return null
        username = userinfo.substring(0, colon)
        password = userinfo.substring(colon + 1)
        if (username.isBlank()) return null
      }
      // Host is everything before the LAST ':' (hostnames have no ':').
      val colon = hostPort.lastIndexOf(':')
      if (colon < 0) return null
      val host = hostPort.substring(0, colon).trim()
      val port = hostPort.substring(colon + 1).trim().toIntOrNull() ?: return null
      if (host.isBlank() || host.contains(' ') || host.contains('[')) return null
      if (port !in 1..65535) return null
      return ProxyEndpoint(scheme, host, port, username, password)
    }
  }
}
