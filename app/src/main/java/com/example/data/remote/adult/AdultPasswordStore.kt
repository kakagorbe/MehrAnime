package com.example.data.remote.adult

import android.content.Context
import android.os.SystemClock
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Adults-section password check (1.0.21).
 *
 * ONE fixed password for everyone who has the app — the user creates
 * no password of their own any more. Only the salted SHA-256 hash of
 * that password lives in the code (salt + password, UTF-8, hex
 * lowercase); the password itself is never stored anywhere — not in
 * code, not on the device, not in any DataStore. There is no
 * create/forgot flow any more: whoever does not know the password is
 * sent to the maker on Telegram (see the dialog).
 *
 * Known limitation: the repo is public, so the hash below is visible
 * to anyone reading the code. This gate keeps casual users out; it is
 * not real security — anyone who can read the hash can brute-force a
 * short password offline.
 *
 * Verification is constant-time ([MessageDigest.isEqual]).
 *
 * 1.0.53: subscription keys. Besides the fixed password, the adults
 * section now also accepts TIME-LIMITED keys whose validity is
 * checked against Amin's Cloudflare Worker
 * ([SUBSCRIPTION_WORKER_URL] below). The fixed password is still
 * checked FIRST, locally — a subscription key is only sent to the
 * Worker when the fixed password does not match. The Worker URL is
 * a public endpoint address, not a secret (the admin password stays
 * in Cloudflare Variables and Secrets, never in code), so it may
 * live in this public repo. While the URL is blank, subscription
 * keys are off and only the fixed password works (today's behaviour).
 * The entered key is never logged anywhere.
 */
class AdultPasswordStore(
  // fix257: application context, used ONLY for the failed-attempt
  // counter/cooldown prefs below. Null (tests, previews) keeps
  // the counter in memory for this process instead.
  private val appContext: Context? = null,
) {

  /**
   * 1.0.23: true once the fixed password was verified in this process.
   * The adults unlock lasts the session only — this flag lives in
   * memory, is never persisted, and dies with the process (same rule
   * as the home Adults section, whose unlock flag lives in its
   * ViewModel state). Both the home section and the adults search
   * read the same flag, so unlocking once unlocks both for the
   * session; closing the app locks both again.
   */
  private var unlocked: Boolean = false

  /**
   * fix209 workA: when the subscription unlock ends (epoch ms);
   * null for the fixed password (no expiry) or a Worker answer
   * without an expiry. The entered key itself is never kept.
   */
  var unlockExpiresAtMs: Long? = null
    private set

  /**
   * fix257: the same expiry on the monotonic clock
   * (SystemClock.elapsedRealtime() + the Worker's remainingMs).
   * This deadline — not the wall clock — decides expiry, so
   * changing the device clock cannot extend a subscription.
   * [unlockExpiresAtMs] stays for display/scheduling only.
   */
  private var unlockDeadlineElapsedMs: Long? = null

  /** fix257: ms left on a subscription unlock, monotonic. */
  fun subscriptionRemainingMs(): Long? =
    unlockDeadlineElapsedMs?.let {
      (it - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
    }

  /**
   * fix220: assistant token issued by the subscription Worker at
   * check time (same adult subscription — the assistant has no
   * separate subscription). Memory-only, never persisted, cleared
   * on lock; the entered key itself is still never kept.
   *
   * fix242: a fixed-password (admin key) unlock now ALSO gets an
   * assistant token, so the admin key works everywhere including
   * the assistant, exactly like a panel subscription key. The
   * token is fetched in the background (see
   * [fetchAssistantTokenForFixedPassword]) so unlocking stays
   * instant and local; if the Worker cannot be reached the gate
   * still opens and only adult assistant search waits for the
   * next unlock entry.
   */
  var assistantToken: String? = null
    private set

  /** fix242: background token fetch for a fixed-password unlock. */
  private val tokenScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private var assistantTokenJob: Job? = null

  /** fix242: bumped on lock so a late token fetch never lands. */
  private var unlockGeneration: Int = 0

  val isUnlockedThisSession: Boolean
    get() = unlocked && !isSubscriptionExpired()

  /**
   * True when a subscription unlock has run out. fix257:
   * measured on the monotonic clock; the wall-clock expiry is
   * only a fallback for an unlock that somehow has no
   * monotonic deadline.
   */
  fun isSubscriptionExpired(): Boolean {
    if (!unlocked) return false
    val deadline = unlockDeadlineElapsedMs
    if (deadline != null) {
      return SystemClock.elapsedRealtime() >= deadline
    }
    val expiresAt = unlockExpiresAtMs ?: return false
    return System.currentTimeMillis() >= expiresAt
  }

  /** Lock again (subscription expiry); fixed unlocks unaffected
   *  unless this is called explicitly. */
  fun lock() {
    unlocked = false
    unlockExpiresAtMs = null
    unlockDeadlineElapsedMs = null
    assistantToken = null
    unlockGeneration += 1
    assistantTokenJob?.cancel()
    assistantTokenJob = null
  }

  /**
   * fix242: waits briefly for a background fixed-password token
   * fetch (assistant send path), so asking the assistant right
   * after unlocking does not race the token. No-op when a token
   * is already held or no fetch is running.
   */
  suspend fun awaitAssistantToken(timeoutMs: Long = 5_000L) {
    val job = assistantTokenJob ?: return
    if (assistantToken != null || !job.isActive) return
    withTimeoutOrNull(timeoutMs) { job.join() }
  }

  /**
   * fix242: best-effort assistant-token fetch after a fixed
   * password unlock. The entered text travels in the POST JSON
   * body to the same subscription Worker check that subscription
   * keys already use (HTTPS, never logged, never persisted, held
   * only for this in-flight call); the Worker verifies it against
   * the same salted hash and issues the same assistant token a
   * panel key gets. Runs in the background: unlocking never waits
   * on the network, and any failure (old Worker, unreachable)
   * leaves the gate open with adult assistant search off until
   * the key is entered again.
   */
  private fun fetchAssistantTokenForFixedPassword(password: String) {
    if (assistantToken != null || !isSubscriptionConfigured) return
    if (assistantTokenJob?.isActive == true) return
    val generation = unlockGeneration
    assistantTokenJob = tokenScope.launch {
      try {
        val result = subscriptionChecker.check(SUBSCRIPTION_URLS, password)
        if (result is SubscriptionCheckResult.Valid &&
          generation == unlockGeneration &&
          unlocked &&
          unlockExpiresAtMs == null &&
          unlockDeadlineElapsedMs == null
        ) {
          // Token only: a fixed unlock has no expiry, whatever
          // expiry the Worker answer carried is ignored.
          assistantToken = result.assistantToken ?: assistantToken
        }
      } catch (e: CancellationException) {
        throw e
      } catch (_: Exception) {
        // Best effort only; the gate is already open.
      }
    }
  }

  /**
   * 1.0.53: the subscription Worker. [SubscriptionKeyChecker] does
   * the network call; this store owns the orchestration (fixed
   * first, then Worker) and the session flag.
   */
  private val subscriptionChecker = SubscriptionKeyChecker()

  /** True when a subscription address is configured (keys on). */
  val isSubscriptionConfigured: Boolean
    get() = SUBSCRIPTION_URLS.any { it.isNotBlank() }

  // ---- fix257: failed-attempt throttle ----
  // After 3 consecutive wrong password / invalid subscription
  // attempts, further attempts wait out a growing cooldown
  // (5 s, then 15 s, then 30 s, staying at 30 s). The counter
  // and the cooldown end live in prefs so restarting the app
  // does not reset them; a success clears both. UNREACHABLE
  // (no answer from the Worker) never counts — being offline
  // is not a wrong credential. The entered text is never
  // stored, only the count and the cooldown end time.
  private var memoryFailedAttempts: Int = 0
  private var memoryCooldownUntilMs: Long = 0L

  private fun gatePrefs() =
    appContext?.getSharedPreferences(GATE_PREFS_NAME, Context.MODE_PRIVATE)

  private fun failedAttempts(): Int =
    gatePrefs()?.getInt(KEY_FAILED_ATTEMPTS, 0) ?: memoryFailedAttempts

  private fun cooldownUntilMs(): Long =
    gatePrefs()?.getLong(KEY_COOLDOWN_UNTIL_MS, 0L)
      ?: memoryCooldownUntilMs

  /** True while the post-failure cooldown is still running. */
  fun isInAttemptCooldown(): Boolean =
    System.currentTimeMillis() < cooldownUntilMs()

  private fun recordFailedAttempt() {
    val attempts = failedAttempts() + 1
    val cooldownMs =
      when {
        attempts < 3 -> 0L
        attempts == 3 -> 5_000L
        attempts == 4 -> 15_000L
        else -> 30_000L
      }
    val until =
      if (cooldownMs > 0L) System.currentTimeMillis() + cooldownMs
      else cooldownUntilMs()
    memoryFailedAttempts = attempts
    memoryCooldownUntilMs = until
    gatePrefs()?.edit()
      ?.putInt(KEY_FAILED_ATTEMPTS, attempts)
      ?.putLong(KEY_COOLDOWN_UNTIL_MS, until)
      ?.apply()
  }

  private fun clearFailedAttempts() {
    memoryFailedAttempts = 0
    memoryCooldownUntilMs = 0L
    gatePrefs()?.edit()
      ?.remove(KEY_FAILED_ATTEMPTS)
      ?.remove(KEY_COOLDOWN_UNTIL_MS)
      ?.apply()
  }

  /**
   * 1.0.53: fixed password first ([verify], local, instant); when
   * it does not match AND a Worker URL is configured, the entered
   * text is checked against the Worker as a subscription key.
   * A VALID subscription unlocks exactly like the fixed password
   * (same session flag, same everywhere). INVALID means the Worker
   * said the key does not exist or is expired; UNREACHABLE means
   * no answer at all (no internet / Worker down) — never an
   * invalid key, never an unlock.
   */
  suspend fun verifyPasswordOrSubscription(password: String): PasswordCheckOutcome {
    // fix257: cooldown first — during it nothing is checked,
    // not even the fixed password, and the dialog says so.
    if (isInAttemptCooldown()) {
      return PasswordCheckOutcome.TOO_MANY_ATTEMPTS
    }
    if (verify(password)) {
      clearFailedAttempts()
      // fix242: admin key works for the assistant too — fetch
      // its token in the background, unlock stays instant.
      fetchAssistantTokenForFixedPassword(password)
      return PasswordCheckOutcome.OK
    }
    if (!isSubscriptionConfigured) {
      recordFailedAttempt()
      return PasswordCheckOutcome.WRONG
    }
    return when (
      val result = subscriptionChecker.check(SUBSCRIPTION_URLS, password)
    ) {
      is SubscriptionCheckResult.Valid -> {
        val expiresAt = result.expiresAtMs
        // fix257: remaining time as a duration, measured from
        // now on the monotonic clock. The Worker's remainingMs
        // wins; expiresAt only derives it (and stays the
        // display value).
        val remainingMs = result.remainingMs
          ?: expiresAt?.let { it - System.currentTimeMillis() }
        if (remainingMs != null && remainingMs <= 0L) {
          // Worker said valid but already expired (clock skew /
          // just ran out): never unlock into an instant re-lock.
          recordFailedAttempt()
          PasswordCheckOutcome.SUBSCRIPTION_INVALID
        } else {
          unlocked = true
          unlockExpiresAtMs = expiresAt
            ?: remainingMs?.let { System.currentTimeMillis() + it }
          unlockDeadlineElapsedMs = remainingMs?.let {
            SystemClock.elapsedRealtime() + it
          }
          assistantToken = result.assistantToken
          clearFailedAttempts()
          PasswordCheckOutcome.OK
        }
      }
      SubscriptionCheckResult.Invalid -> {
        recordFailedAttempt()
        PasswordCheckOutcome.SUBSCRIPTION_INVALID
      }
      SubscriptionCheckResult.Unreachable ->
        PasswordCheckOutcome.UNREACHABLE
    }
  }

  /** True when [password] is the fixed adults password. */
  fun verify(password: String): Boolean {
    val actualHex = hashPasswordHex(password)
    val ok =
      MessageDigest.isEqual(
        actualHex.toByteArray(Charsets.UTF_8),
        EXPECTED_HASH_HEX.toByteArray(Charsets.UTF_8),
      )
    if (ok) {
      unlocked = true
      // Fixed password: no expiry, even over an old subscription.
      unlockExpiresAtMs = null
      unlockDeadlineElapsedMs = null
      // fix228: keep an existing assistant token — entering the
      // fixed password after a subscription unlock used to
      // silently kill adult assistant search until the key was
      // entered again. A fresh subscription check still
      // replaces the token; lock() still clears it.
    }
    return ok
  }

  private fun hashPasswordHex(password: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val bytes = digest.digest((SALT + password).toByteArray(Charsets.UTF_8))
    return bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
  }

  companion object {
    /** Salt prefix for the fixed-password hash (hex string, public). */
    private const val SALT = "60b0ad7ce64ee1fc17ca7cfba098032c"

    /** SHA-256 hex of (SALT + fixed password), UTF-8, lowercase. */
    private const val EXPECTED_HASH_HEX =
      "0a9459633d23e93e943d05af4c4b7324d2ea303dd0c2e308bc1f9aa655c338bb"

    /**
     * 1.0.53: the subscription Worker's base URL (public endpoint,
     * NOT a secret — the admin password lives in Cloudflare
     * Variables and Secrets and never goes in code). Live-verified
     * 2026-12-04: the panel login page answers 200 and POST
     * /api/check with a made-up key answers exactly
     * {"valid":false,"reason":"not_found","error":"مشکل در اشتراک
     * دارید، شاید تمام شده یا ساخته نشده، به ادمین مراجعه کنید"}.
     * Blank ("") means subscription keys are off — only the fixed
     * password works. When the address ever changes, this ONE line
     * is the only place to update (the app ships it to every user,
     * so it must never be a per-user Settings field).
     */
    const val SUBSCRIPTION_WORKER_URL =
      "https://mehrplusplusanimebigage.mehraban-core.workers.dev/"

    /**
     * The subscription panel's own domain (added beside the Worker
     * address above, NOT replacing it). The check tries this domain
     * FIRST with a short timeout; on a network error / timeout / 5xx
     * it falls back automatically to [SUBSCRIPTION_WORKER_URL], so
     * if the domain ever breaks the app still knows the original
     * Worker address and subscriptions keep working.
     */
    const val SUBSCRIPTION_PANEL_URL =
      "https://p.mehrplusanimehub.ccwu.cc/"

    /** fix257: failed-attempt counter/cooldown prefs file. */
    private const val GATE_PREFS_NAME = "adult_gate_prefs"
    private const val KEY_FAILED_ATTEMPTS = "failed_attempts"
    private const val KEY_COOLDOWN_UNTIL_MS = "cooldown_until_ms"

    /** Check order: panel domain first, original Worker fallback. */
    val SUBSCRIPTION_URLS: List<String> =
      listOf(SUBSCRIPTION_PANEL_URL, SUBSCRIPTION_WORKER_URL)
  }
}

/**
 * 1.0.53: outcome of [AdultPasswordStore.verifyPasswordOrSubscription].
 * OK unlocks (fixed password OR valid subscription key, same session
 * flag); WRONG / SUBSCRIPTION_INVALID / UNREACHABLE keep the dialog
 * open with their own error text.
 */
enum class PasswordCheckOutcome {
  OK,
  WRONG,
  SUBSCRIPTION_INVALID,
  UNREACHABLE,

  /** fix257: too many failed attempts; wait out the cooldown. */
  TOO_MANY_ATTEMPTS,
}
