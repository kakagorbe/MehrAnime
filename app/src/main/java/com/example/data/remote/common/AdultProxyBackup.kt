package com.example.data.remote.common

import java.io.IOException
import java.net.Authenticator as JvmAuthenticator
import java.net.InetSocketAddress
import java.net.PasswordAuthentication
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.Authenticator as OkHttpAuthenticator
import okhttp3.Credentials
import okhttp3.Request
import okhttp3.Response
import okhttp3.Route

/**
 * Private-proxy backup for ONLY the four adult sources that block
 * Cloudflare egress IPs: XVideos, XNXX, Eporner and xHamster
 * (see [AdultHosts.PROXY_HOST_SUFFIXES] and their CDNs). Every other
 * adult host goes through a Cloudflare Worker
 * ([AdultWorkerInterceptor]); the two routes are mutually exclusive
 * per host, so they never interfere:
 *
 * - [AdultWorkerInterceptor] never wraps a proxy host.
 * - [AdultProxyBackupSelector] returns [Proxy.NO_PROXY] for every
 *   host that is not a proxy host (worker hosts included).
 *
 * There is no ZEUS/public backup list and no proxy UI any more. The
 * endpoint is Amin's private proxy: the address saved by older app
 * versions in Settings is still honoured (pushed here by MainShell /
 * the download worker), otherwise [DEFAULT_ADDRESS] is used. While
 * the VPN bypass is on (non-Iranian IP), this route is off too and
 * the four sources go direct through the VPN, exactly like the
 * worker route. Credentials, when the saved address carries them,
 * are never logged or shown.
 */
object AdultProxyBackup {

  /** Amin's private proxy (the pre-Worker default address). */
  const val DEFAULT_ADDRESS = "103.237.102.191:11111"

  data class Endpoint(
    val socks: Boolean,
    val host: String,
    val port: Int,
    val username: String? = null,
    val password: String? = null,
  ) {
    val hasAuth: Boolean get() = !username.isNullOrBlank() && password != null

    fun toJavaProxy(): Proxy =
      Proxy(
        if (socks) Proxy.Type.SOCKS else Proxy.Type.HTTP,
        InetSocketAddress(host, port),
      )
  }

  @Volatile private var endpoint: Endpoint = parse(DEFAULT_ADDRESS)!!

  /**
   * Pushes the saved proxy address (older Settings value). An
   * unparsable/blank value falls back to [DEFAULT_ADDRESS] — the
   * four sources must never silently go direct while the VPN
   * bypass is off, because direct is filtered/blocked for them.
   */
  fun updateAddress(address: String?) {
    endpoint = parse(address.orEmpty()) ?: parse(DEFAULT_ADDRESS)!!
  }

  fun current(): Endpoint = endpoint

  /** Parses `host:port`, `http://[user:pass@]host:port`, `socks5://...`. */
  fun parse(raw: String?): Endpoint? {
    val text = raw.orEmpty().trim()
    if (text.isBlank()) return null
    val socks: Boolean
    val noScheme: String
    when {
      text.startsWith("socks5://") -> {
        socks = true
        noScheme = text.removePrefix("socks5://")
      }
      text.startsWith("socks://") -> {
        socks = true
        noScheme = text.removePrefix("socks://")
      }
      text.startsWith("http://") -> {
        socks = false
        noScheme = text.removePrefix("http://")
      }
      text.startsWith("https://") -> {
        socks = false
        noScheme = text.removePrefix("https://")
      }
      else -> {
        socks = false
        noScheme = text
      }
    }
    val clean = noScheme.trimEnd('/')
    if (clean.isBlank()) return null
    val at = clean.lastIndexOf('@')
    val userinfo = if (at >= 0) clean.substring(0, at) else null
    val hostPort = if (at >= 0) clean.substring(at + 1) else clean
    var username: String? = null
    var password: String? = null
    if (userinfo != null) {
      val colon = userinfo.indexOf(':')
      if (colon < 0) return null
      username = userinfo.substring(0, colon)
      password = userinfo.substring(colon + 1)
      if (username.isBlank()) return null
    }
    val colon = hostPort.lastIndexOf(':')
    if (colon < 0) return null
    val host = hostPort.substring(0, colon).trim()
    val port = hostPort.substring(colon + 1).trim().toIntOrNull() ?: return null
    if (host.isBlank() || host.contains(' ') || host.contains('[')) return null
    if (port !in 1..65535) return null
    return Endpoint(socks, host, port, username, password)
  }
}

/**
 * The shared client's ProxySelector: the private proxy for proxy
 * hosts only, [Proxy.NO_PROXY] for everything else (worker hosts,
 * normal anime, subscription check). While the VPN bypass is on,
 * proxy hosts also go direct. Never throws.
 */
class AdultProxyBackupSelector : ProxySelector() {
  override fun select(uri: URI?): List<Proxy> {
    return try {
      val host = uri?.host?.lowercase().orEmpty()
      if (host.isBlank() || AdultWorkerManager.bypassActive) {
        return listOf(Proxy.NO_PROXY)
      }
      if (!AdultHosts.isProxyHost(host)) return listOf(Proxy.NO_PROXY)
      listOf(AdultProxyBackup.current().toJavaProxy())
    } catch (_: Exception) {
      listOf(Proxy.NO_PROXY)
    }
  }

  override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {
    runCatching {
      val proxy =
        (sa as? InetSocketAddress)?.let { "${it.hostString}:${it.port}" } ?: "?"
      DiagLogger.log(
        "PROXY",
        "connect-failed host=${uri?.host ?: "?"} proxy=$proxy " +
          "err=${ioe?.let { it::class.simpleName } ?: "?"}",
      )
    }
  }
}

/** OkHttp proxy authenticator for the private HTTP proxy (407s). */
class AdultProxyBackupAuthenticator : OkHttpAuthenticator {
  override fun authenticate(route: Route?, response: Response): Request? {
    if (response.request.header("Proxy-Authorization") != null) return null
    val address = route?.proxy?.address() as? InetSocketAddress ?: return null
    val endpoint = AdultProxyBackup.current()
    if (!endpoint.hasAuth) return null
    if (!endpoint.host.equals(address.hostString, ignoreCase = true) ||
      endpoint.port != address.port
    ) {
      return null
    }
    return response.request.newBuilder()
      .header(
        "Proxy-Authorization",
        Credentials.basic(endpoint.username!!, endpoint.password!!),
      )
      .build()
  }
}

/**
 * JVM-wide authenticator for SOCKS5 proxy logins (OkHttp never asks
 * its own authenticator for SOCKS). Answers only for the private
 * proxy endpoint. Installed once from MehrAnimeApp.onCreate.
 */
object AdultProxyBackupJvmAuthenticator : JvmAuthenticator() {
  private val installed = AtomicBoolean(false)

  fun install() {
    if (!installed.compareAndSet(false, true)) return
    runCatching { JvmAuthenticator.setDefault(this) }
  }

  override fun getPasswordAuthentication(): PasswordAuthentication? {
    return try {
      val endpoint = AdultProxyBackup.current()
      if (!endpoint.hasAuth) return null
      val host = requestingHost ?: return null
      if (!endpoint.host.equals(host, ignoreCase = true) ||
        endpoint.port != requestingPort
      ) {
        return null
      }
      PasswordAuthentication(endpoint.username, endpoint.password!!.toCharArray())
    } catch (_: Exception) {
      null
    }
  }
}
