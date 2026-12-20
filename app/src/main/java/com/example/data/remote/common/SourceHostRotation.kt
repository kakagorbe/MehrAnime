package com.example.data.remote.common

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 1.0.14: host rotation + automatic failover for the streaming
 * sources (Filmjoo, Bolbol Jan, animex — AniVault joined in 1.0.25).
 *
 * Why: until now every source had exactly ONE hardcoded host, so one dead
 * or blocked host killed the whole source (and the user only saw "no
 * link found"). Mugiwara-san survives the same situation with domain
 * rotation + health checks + a cached healthy host — this is the same
 * idea, rebuilt for our architecture (technique only; no code or secret
 * was copied).
 *
 * How it works:
 * - Each source has an ordered candidate list ([HostRotator.candidates]).
 *   A request tries the last-good host first (when it is still fresh),
 *   then the primary, then the rest — and the first host that answers
 *   becomes the new last-good host.
 * - Only RETRYABLE failures rotate: network errors ([IOException],
 *   incl. DNS/timeout) and HTTP 5xx. A 4xx means the host answered and
 *   the path is wrong, so it is thrown at once; a rate limit (429) is
 *   backend-wide and rotating would only spread the load, so it is
 *   thrown too. Cancellation always propagates immediately.
 * - When every candidate fails, the PRIMARY host's original error is
 *   thrown — a bad alternate must never mask the real error.
 * - The last-good host and the last failover are persisted in a small
 *   DataStore file ("source_hosts", 12 h TTL). Before
 *   [SourceHostRegistry.init] runs (MainShell, once per launch) the
 *   rotators work memory-only, so a direct resolver construction
 *   (e.g. PlayerActivity) still rotates within the process.
 * - No new dependency, no direct-IP/custom-SNI tricks, no trust-all
 *   TLS, no fake/random SNI.
 *
 * Candidate lists — VERIFIED LIVE 2026-12-03 (plain curl, Android UA):
 * - Filmjoo: only `https://filmjo.my`. `www.filmjo.my` resolves but
 *   never connects; `filmjoo.my` / `.com` / `.net` / `.ir` are all dead
 *   (connection failed) and `filmjo.ir` answers 404 with unrelated
 *   Persian HTML. There is NO alternate host — the single-host rotator
 *   still retries transient failures and records host health, and the
 *   framework is ready the day a mirror appears.
 * - animex: `https://animex.ing` first, `https://animex.click`
 *   second, `https://animex.pro` third, `https://aiofilm.com`
 *   fourth (fix265). Verified live 2026-12-20: the site moved to
 *   animex.ing and the same app API answers there (home, search,
 *   items, details with episodes); click/pro/aiofilm are dead or
 *   challenged from this VM and stay only as fallbacks.
 *   Verified 2026-12-13: animex.pro now resolves to a server that
 *   presents another domain's certificate (`*.lumenlink.vip`) and a
 *   placeholder page — every correct client rejects it, so it must
 *   not be tried first while that lasts; it stays in the list so
 *   the site coming back is picked up automatically. animex.click
 *   has a valid certificate (Cloudflare 403 from this VM; whether
 *   it serves JSON from an Iranian IP is a phone test). aiofilm.com
 *   only 301-redirects to click, which OkHttp follows. Every host
 *   is kept only when it answers real JSON ([HostRotator.jsonOnly]
 *   gate) — a challenge page or a hijacked domain can never become
 *   the active host. TLS verification is never bypassed.
 * - Bolbol Jan: only `https://uuploadi.ir`. `www.uuploadi.ir` and
 *   `euploadi.ir` are both dead from here. File hosts are NOT rotated:
 *   each .mp4 lives on one specific `dlN.tcenteri.ir` host (dl1 404s a
 *   dl2 file and vice versa) and the one cross-host hit found
 *   (`dl20.acenteri.ir` served one dl2 file) 404'd a dl1 file — there
 *   is no consistent mapping, so file URLs are never rewritten; the
 *   post page's own links are used as-is.
 * - AniVault (1.0.25): only
 *   `https://anivault-scraper-production-f3b0.up.railway.app` (the
 *   public scraper API, verified live 2026-12-03). Single-host like
 *   Filmjoo/Bolbol — the rotator still retries transient failures and
 *   records host health. Every endpoint is JSON, so `jsonOnly = true`
 *   (a challenge page can never become the active host).
 *
 * What rotation does NOT cover: Filmjoo stream tokens are server-issued
 * (~6 h) and travel with the episode response, so a resolve always
 * plays the URLs its own host issued; the 5-minute episode cache may
 * still hold URLs of a host that died since — the player's buffering
 * watchdog + source-level re-resolve already covers that. animex file
 * hosts (`sr.hollowofthealley.space` / `sr2…`) are unreachable from
 * this VM and are not rewritten either. If ALL candidates of a source
 * fail, the source fails exactly as before (typed error, no crash) and
 * the resolver falls through to the remaining sources.
 */

 /** One recorded failover: a request failed on [fromHost] and succeeded on [toHost]. */
data class FailoverRecord(
  val fromHost: String,
  val toHost: String,
  val atMs: Long,
)

/** A host's rotation state, for the connection-test screen. */
data class HostStatus(
  val sourceKey: String,
  val primaryHost: String,
  val activeHost: String,
  val failover: FailoverRecord?,
)

/** Persistence for the last-good host + last failover, per source. */
interface HostStore {
  suspend fun lastGood(sourceKey: String): Pair<String, Long>?
  suspend fun saveLastGood(sourceKey: String, host: String, atMs: Long)
  suspend fun lastFailover(sourceKey: String): FailoverRecord?
  suspend fun saveFailover(sourceKey: String, record: FailoverRecord)
}

private val Context.sourceHostDataStore: DataStore<Preferences> by
  preferencesDataStore(name = "source_hosts")

private class DataStoreHostStore(context: Context) : HostStore {
  private val dataStore = context.applicationContext.sourceHostDataStore

  override suspend fun lastGood(sourceKey: String): Pair<String, Long>? {
    val prefs = dataStore.data.first()
    val host = prefs[stringPreferencesKey("last_good_$sourceKey")] ?: return null
    val at = prefs[longPreferencesKey("last_good_at_$sourceKey")] ?: return null
    return host to at
  }

  override suspend fun saveLastGood(sourceKey: String, host: String, atMs: Long) {
    dataStore.edit { prefs ->
      prefs[stringPreferencesKey("last_good_$sourceKey")] = host
      prefs[longPreferencesKey("last_good_at_$sourceKey")] = atMs
    }
  }

  override suspend fun lastFailover(sourceKey: String): FailoverRecord? {
    val raw = dataStore.data.first()[stringPreferencesKey("failover_$sourceKey")] ?: return null
    val parts = raw.split("|")
    if (parts.size != 3) return null
    return FailoverRecord(parts[0], parts[1], parts[2].toLongOrNull() ?: return null)
  }

  override suspend fun saveFailover(sourceKey: String, record: FailoverRecord) {
    dataStore.edit { prefs ->
      prefs[stringPreferencesKey("failover_$sourceKey")] =
        "${record.fromHost}|${record.toHost}|${record.atMs}"
    }
  }
}

private class MemoryHostStore : HostStore {
  private val lastGoodMap = HashMap<String, Pair<String, Long>>()
  private val failoverMap = HashMap<String, FailoverRecord>()

  override suspend fun lastGood(sourceKey: String): Pair<String, Long>? =
    synchronized(lastGoodMap) { lastGoodMap[sourceKey] }

  override suspend fun saveLastGood(sourceKey: String, host: String, atMs: Long) {
    synchronized(lastGoodMap) { lastGoodMap[sourceKey] = host to atMs }
  }

  override suspend fun lastFailover(sourceKey: String): FailoverRecord? =
    synchronized(failoverMap) { failoverMap[sourceKey] }

  override suspend fun saveFailover(sourceKey: String, record: FailoverRecord) {
    synchronized(failoverMap) { failoverMap[sourceKey] = record }
  }
}

/** A host that answered something that is not the JSON the client asked for. */
class InvalidHostResponseException(host: String) :
  IOException("Host $host answered, but not with the expected JSON")

/**
 * One source's host rotation. [candidates] is ordered, `[0]` is the
 * primary. [jsonOnly] (animex only — every animex endpoint is JSON)
 * requires a non-primary host's body to start with `{`, so a Cloudflare
 * challenge page or a hijacked domain can never be kept as the active
 * host.
 */
class HostRotator(
  val sourceKey: String,
  val candidates: List<String>,
  private val jsonOnly: Boolean = false,
  private val store: HostStore,
) {
  val primary: String
    get() = candidates.first()

  @Volatile private var memoryLastGood: String? = null
  @Volatile private var memoryLastGoodAtMs: Long = 0L
  @Volatile private var memoryFailover: FailoverRecord? = null
  private var storeLoaded = false
  private val storeMutex = Mutex()

  /** The host the app would use right now (last-good when fresh, else primary). */
  fun activeHost(): String =
    memoryLastGood
      ?.takeIf { System.currentTimeMillis() - memoryLastGoodAtMs < LAST_GOOD_TTL_MS }
      ?: primary

  /** Like [activeHost], but loads the persisted last-good host first. */
  suspend fun currentBase(): String {
    ensureStoreLoaded()
    return activeHost()
  }

  fun lastFailover(): FailoverRecord? = memoryFailover

  fun snapshot(): HostStatus =
    HostStatus(
      sourceKey = sourceKey,
      primaryHost = primary,
      activeHost = activeHost(),
      failover = memoryFailover,
    )

  /**
   * Runs [block] against hosts in rotation order until one answers.
   * The block receives the base URL to use (e.g. `"https://filmjo.my"`)
   * and returns the response body as a String. For a non-primary host
   * with [jsonOnly], a body that is not JSON fails the attempt instead
   * of being kept. Throws the primary host's original error when every
   * candidate fails. Cancellation propagates at once.
   */
  suspend fun fetchText(block: suspend (base: String) -> String): String =
    attemptBases { base ->
      val body = block(base)
      // fix228: the gate applies to EVERY host, not just mirrors —
      // with click as the temporary primary, a Cloudflare challenge
      // page from it must rotate on instead of being parsed as
      // data. Arrays count as JSON too: the WP country/taxonomy
      // endpoints answer `[...]`, which the old '{'-only gate
      // wrongly rejected on every non-primary host.
      val first = body.firstOrNull { !it.isWhitespace() }
      if (jsonOnly && first != '{' && first != '[') {
        throw InvalidHostResponseException(base)
      }
      body
    }

  /**
   * Generic rotation: tries [block] against each host in order until one
   * succeeds. Only retryable failures rotate (see the file KDoc); the
   * first (primary) failure is what is thrown when all candidates fail.
   */
  suspend fun <T> attemptBases(block: suspend (base: String) -> T): T {
    val order = attemptOrder()
    var firstError: Throwable? = null
    var lastFailed: String? = null
    for (base in order) {
      try {
        val result = block(base)
        onSuccess(base, lastFailed)
        return result
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        if (!isRetryable(e)) throw e
        if (firstError == null) firstError = e
        lastFailed = base
      }
    }
    throw firstError ?: IllegalStateException("No host candidates for $sourceKey")
  }

  private suspend fun attemptOrder(): List<String> {
    ensureStoreLoaded()
    val good = memoryLastGood?.takeIf {
      System.currentTimeMillis() - memoryLastGoodAtMs < LAST_GOOD_TTL_MS
    }
    return buildList {
      good?.let { add(it) }
      candidates.forEach { if (it !in this) add(it) }
    }
  }

  private suspend fun ensureStoreLoaded() {
    if (storeLoaded) return
    storeMutex.withLock {
      if (storeLoaded) return
      store.lastGood(sourceKey)?.let { (host, at) ->
        if (host in candidates) {
          memoryLastGood = host
          memoryLastGoodAtMs = at
        }
      }
      store.lastFailover(sourceKey)?.let { memoryFailover = it }
      storeLoaded = true
    }
  }

  /**
   * Records a success. The DataStore is only written when the good host
   * actually CHANGES — steady-state requests do no disk writes at all.
   * A failover is recorded when an earlier candidate failed in this
   * same call and a later one answered.
   */
  private suspend fun onSuccess(base: String, failedBefore: String?) {
    if (base != memoryLastGood) {
      memoryLastGood = base
      memoryLastGoodAtMs = System.currentTimeMillis()
      store.saveLastGood(sourceKey, base, memoryLastGoodAtMs)
    }
    if (failedBefore != null && failedBefore != base) {
      val record = FailoverRecord(failedBefore, base, System.currentTimeMillis())
      memoryFailover = record
      store.saveFailover(sourceKey, record)
    }
  }

  // fix227: 403/404 also rotate — a host that blocks this IP (403)
  // or no longer serves the path (404) must not stop the mirror
  // host from being tried.
  private fun isRetryable(e: Throwable): Boolean =
    when (e) {
      is IOException -> true
      is HttpStatusException -> e.code >= 500 || e.code == 403 || e.code == 404
      else -> false
    }

  companion object {
    /** A last-good host older than this is not tried first any more. */
    const val LAST_GOOD_TTL_MS = 12 * 60 * 60 * 1000L
  }
}

/**
 * The four source rotators, app-wide singletons. [init] wires the
 * persistent store; it must run once per launch (MainShell) before any
 * network call — until then the rotators work memory-only, which is
 * still correct, just not persisted across restarts. The store is
 * shared by all four rotators: one DataStore file, one instance.
 */
object SourceHostRegistry {
  const val SOURCE_FILMJOO = "filmjoo"
  const val SOURCE_BOLBOL = "bolbol"
  const val SOURCE_ANIMEX = "animex"
  const val SOURCE_ANIVAULT = "anivault"

  private val filmjooCandidates = listOf("https://filmjo.my")

  private val bolbolCandidates = listOf("https://uuploadi.ir")

  private val animexCandidates =
    listOf(
      // fix265: the site moved to animex.ing (same app API,
      // verified live 2026-12-20) — ing first; click/pro/aiofilm
      // kept after it as fallbacks for its return. See file KDoc.
      "https://animex.ing",
      "https://animex.click",
      "https://animex.pro",
      "https://aiofilm.com",
    )

  private val anivaultCandidates =
    listOf("https://anivault-scraper-production-f3b0.up.railway.app")

  @Volatile private var appContext: Context? = null

  fun init(context: Context) {
    appContext = context.applicationContext
  }

  private val sharedStore: HostStore by lazy {
    appContext?.let { DataStoreHostStore(it) } ?: MemoryHostStore()
  }

  val filmjoo: HostRotator by lazy {
    HostRotator(SOURCE_FILMJOO, filmjooCandidates, store = sharedStore)
  }

  val bolbol: HostRotator by lazy {
    HostRotator(SOURCE_BOLBOL, bolbolCandidates, store = sharedStore)
  }

  val animex: HostRotator by lazy {
    HostRotator(SOURCE_ANIMEX, animexCandidates, jsonOnly = true, store = sharedStore)
  }

  val anivault: HostRotator by lazy {
    HostRotator(SOURCE_ANIVAULT, anivaultCandidates, jsonOnly = true, store = sharedStore)
  }

  /** All four rotators' current state, for the connection-test screen. */
  fun snapshotAll(): Map<String, HostStatus> =
    mapOf(
      SOURCE_FILMJOO to filmjoo.snapshot(),
      SOURCE_BOLBOL to bolbol.snapshot(),
      SOURCE_ANIMEX to animex.snapshot(),
      SOURCE_ANIVAULT to anivault.snapshot(),
    )
}

/**
 * 1.0.14 fix: the three clients call this helper, but it was never
 * defined — that broke the build with 6 UNRESOLVED_REFERENCE errors.
 * Rewrites a full URL built on [oldBase] to the same path on [newBase];
 * a URL that does not start with [oldBase] is returned unchanged.
 */
fun String.replacePrefix(oldBase: String, newBase: String): String =
  if (startsWith(oldBase)) newBase + removePrefix(oldBase) else this
