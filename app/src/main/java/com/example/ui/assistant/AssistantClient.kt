package com.example.ui.assistant

import com.example.data.remote.adult.AdultPasswordStore
import com.example.data.remote.common.NetworkModule
import com.example.data.remote.common.executeCancellable
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * fix220: talks to the assistant route on Amin's OWN subscription
 * Worker (`POST /api/assistant/chat` — see the staged worker
 * addition). The model key lives only in that Worker's secrets;
 * the app sends the conversation and receives one
 * [AssistantPlan] JSON. Same address order as the subscription
 * check (panel domain first, original Worker as fallback), same
 * shared streaming client, direct routing (the subscription hosts
 * are never adult hosts, so the worker interceptor leaves them
 * alone).
 *
 * Adult proof: when the adults section is unlocked with a
 * subscription key, [AdultPasswordStore.assistantToken] carries
 * the short-lived token the Worker issued at check time. The
 * entered key itself is never kept or re-sent. A fixed-password
 * unlock has no token, so the Worker treats the turn as
 * not-adult-authorized and the assistant says so honestly.
 */
class AssistantClient(
  private val client: OkHttpClient = NetworkModule.provideStreamingOkHttpClient(),
) {

  private val firstClient: OkHttpClient by lazy {
    client.newBuilder()
      .connectTimeout(6, TimeUnit.SECONDS)
      .readTimeout(45, TimeUnit.SECONDS)
      .callTimeout(50, TimeUnit.SECONDS)
      .build()
  }

  private val fallbackClient: OkHttpClient by lazy {
    client.newBuilder()
      .connectTimeout(10, TimeUnit.SECONDS)
      .readTimeout(45, TimeUnit.SECONDS)
      .callTimeout(55, TimeUnit.SECONDS)
      .build()
  }

  sealed interface Outcome {
    data class Plan(val plan: AssistantPlan) : Outcome

    /** Worker answered but the assistant is not activated there. */
    data object NotActivated : Outcome

    /** No answer at all (offline / worker down / timeout). */
    data object Unreachable : Outcome
  }

  suspend fun chat(
    history: List<AssistantMessage>,
    tasteNote: String,
    lastPlan: AssistantPlan?,
    adultUnlocked: Boolean,
    assistantToken: String?,
  ): Outcome {
    val body = buildBody(history, tasteNote, lastPlan, adultUnlocked, assistantToken)
    val bases =
      AdultPasswordStore.SUBSCRIPTION_URLS
        .map { it.trim().trimEnd('/') }
        .filter { it.startsWith("https://") || it.startsWith("http://") }
        .distinct()
    if (bases.isEmpty()) return Outcome.NotActivated
    var sawNotActivated = false
    bases.forEachIndexed { index, base ->
      val attemptClient =
        if (index == 0 && bases.size > 1) firstClient else fallbackClient
      val outcome = chatOnce(base, body, attemptClient)
      // fix225: a 404/501 on the panel domain must not kill the
      // fallback — the original Worker may already serve the
      // assistant route. NotActivated only when every base says so.
      if (outcome == Outcome.NotActivated) {
        sawNotActivated = true
      } else if (outcome != Outcome.Unreachable) {
        return outcome
      }
    }
    return if (sawNotActivated) {
      Outcome.NotActivated
    } else {
      Outcome.Unreachable
    }
  }

  private suspend fun chatOnce(
    base: String,
    bodyJson: String,
    attemptClient: OkHttpClient,
  ): Outcome {
    val request =
      Request.Builder()
        .url("$base/api/assistant/chat")
        .header("Content-Type", "application/json")
        .header("Accept", "application/json")
        .post(bodyJson.toRequestBody("application/json".toMediaType()))
        .build()
    return try {
      attemptClient.executeCancellable(request).use { response ->
        val text = response.body?.string().orEmpty()
        when {
          response.code == 404 || response.code == 501 ->
            Outcome.NotActivated
          !response.isSuccessful -> Outcome.Unreachable
          text.isBlank() -> Outcome.Unreachable
          else -> parsePlan(text)?.let { Outcome.Plan(it) }
            ?: Outcome.Unreachable
        }
      }
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      Outcome.Unreachable
    }
  }

  private fun buildBody(
    history: List<AssistantMessage>,
    tasteNote: String,
    lastPlan: AssistantPlan?,
    adultUnlocked: Boolean,
    assistantToken: String?,
  ): String {
    val messages = JSONArray()
    // Only the recent conversation travels: enough for «کوتاه‌ترش
    // کن» and taste, small enough to stay fast and cheap.
    history.takeLast(MAX_HISTORY_MESSAGES).forEach { message ->
      if (message.text.isBlank()) return@forEach
      messages.put(
        JSONObject()
          .put(
            "role",
            if (message.role == AssistantRole.USER) "user" else "assistant",
          )
          .put("content", message.text.take(MAX_MESSAGE_CHARS))
      )
    }
    val root =
      JSONObject()
        .put("messages", messages)
        .put("tasteNote", tasteNote.take(MAX_TASTE_CHARS))
        .put("adultUnlocked", adultUnlocked)
    if (!assistantToken.isNullOrBlank()) {
      root.put("assistantToken", assistantToken)
    }
    if (lastPlan != null) {
      root.put("lastPlan", planToJson(lastPlan))
    }
    return root.toString()
  }

  private fun planToJson(plan: AssistantPlan): JSONObject =
    JSONObject()
      .put("action", plan.action.name)
      .put("section", plan.section.name)
      .put("query", plan.query)
      .put("genres", JSONArray(plan.genres))
      .put("countries", JSONArray(plan.countries))
      .put("channels", JSONArray(plan.channels))
      .put("year", plan.year ?: JSONObject.NULL)
      .put("status", plan.status ?: JSONObject.NULL)
      .put("sort", plan.sort ?: JSONObject.NULL)
      .put("maxDurationMinutes", plan.maxDurationMinutes ?: JSONObject.NULL)
      .put("maxEpisodes", plan.maxEpisodes ?: JSONObject.NULL)
      .put("limit", plan.limit)
      .put("excludeTitles", JSONArray(plan.excludeTitles))

  private fun parsePlan(text: String): AssistantPlan? {
    val root = runCatching { JSONObject(text) }.getOrNull() ?: return null
    val planJson = root.optJSONObject("plan") ?: root
    return AssistantPlan(
      action = AssistantAction.fromRaw(planJson.optString("action")),
      section = AssistantSection.fromRaw(planJson.optString("section")),
      query = planJson.optString("query").trim(),
      genres = planJson.optJSONArray("genres").toStringList(),
      countries = planJson.optJSONArray("countries").toStringList(),
      channels = planJson.optJSONArray("channels").toStringList(),
      year = planJson.optInt("year", 0).takeIf { it in 1900..2100 },
      status = planJson.optString("status").trim().ifBlank { null },
      sort = planJson.optString("sort").trim().ifBlank { null },
      maxDurationMinutes =
        planJson.optInt("maxDurationMinutes", 0).takeIf { it > 0 },
      maxEpisodes = planJson.optInt("maxEpisodes", 0).takeIf { it > 0 },
      limit =
        planJson.optInt("limit", AssistantPlan.DEFAULT_LIMIT)
          .coerceIn(1, MAX_LIMIT),
      excludeTitles = planJson.optJSONArray("excludeTitles").toStringList(),
      reply = planJson.optString("reply").trim(),
      tasteNote = planJson.optString("tasteNote").trim(),
      navigateTo =
        AssistantDestination.fromRaw(planJson.optString("navigateTo")),
    )
  }

  private fun JSONArray?.toStringList(): List<String> {
    if (this == null) return emptyList()
    val out = mutableListOf<String>()
    for (i in 0 until length()) {
      val value = optString(i).trim()
      if (value.isNotEmpty()) out.add(value)
    }
    return out.distinct()
  }

  private companion object {
    const val MAX_HISTORY_MESSAGES = 16
    const val MAX_MESSAGE_CHARS = 2000
    const val MAX_TASTE_CHARS = 600
    const val MAX_LIMIT = 24
  }
}
