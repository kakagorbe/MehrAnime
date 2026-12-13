package com.example.data.remote.adult

import com.example.data.remote.common.AdultHosts
import com.example.data.remote.common.DiagLogger
import com.example.data.remote.common.NetworkFailure
import com.example.data.remote.common.NetworkResult
import com.example.data.remote.streaming.ResolvedStreamsResult
import com.example.data.remote.streaming.SourceIds
import com.example.data.remote.streaming.StreamAudioType
import com.example.data.remote.streaming.StreamLink
import com.example.data.remote.streaming.StreamingSource
import com.example.data.remote.streaming.TitleCleaner
import com.example.data.remote.streaming.TitleNormalizer
import com.example.data.remote.streaming.normalizeQualityLabel
import com.example.domain.model.Anime
import com.example.domain.model.Episode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

// fix230: sequential poster heal, split from AdultResolver
// for the push payload cap.

/**
 * fix230: sequential poster heal for one adult title —
 * the PosterImage failure path (details/list) calls this
 * when the shown poster did not load. Hentai: Hanime
 * catalog, then the three WordPress sources; animation:
 * the animation sources in order; film: the sequential
 * borrowPoster path. One source at a time, identity
 * proven, blacklist-checked, validThumbUrl-validated,
 * stored in the registry under [domainId]. Null when no
 * source proved the same title with a usable poster.
 * Never throws except cancellation.
 */
suspend fun AdultResolver.healPoster(domainId: Int, title: String): String? {
  return try {
    healPosterSequential(domainId, title)
  } catch (e: CancellationException) {
    throw e
  } catch (_: Exception) {
    null
  }
}

// fix230 bridges for AdultCrossFallback.
internal val AdultResolver.sexVideoResolver: SexVideoResolver? get() = sexVideo

internal fun AdultResolver.fallbackEntryFor(domainId: Int): HentaiFallbackEntry? =
  lookupFallback(domainId)

private val crossDetailsAttemptedStore = HashSet<Int>()

/** True only for the first cross-details attempt per id/session. */
internal fun AdultResolver.markCrossDetailsAttempted(domainId: Int): Boolean =
  synchronized(crossDetailsAttemptedStore) {
    crossDetailsAttemptedStore.add(domainId)
  }

/**
 * Store a healed poster under the ORIGINAL domain id: an
 * existing registry entry keeps everything and gains the
 * poster; a Hanime catalog id (no entry) gains a minimal
 * healed-poster entry whose synthetic pageUrl can never
 * collide with a real fallback row's identity.
 */
internal fun AdultResolver.storeHealedPoster(
  domainId: Int,
  title: String,
  poster: String,
): String {
  val existing = lookupFallback(domainId)
  val entry =
    if (existing != null) {
      existing.copy(posterUrl = poster)
    } else {
      HentaiFallbackEntry(
        domainId = domainId,
        source =
          if (SourceIds.isAnimationId(domainId)) {
            StreamingSource.RULE34VIDEO
          } else {
            StreamingSource.HANIME
          },
        displayTitle = title,
        episodeNumber = 1,
        pageUrl = "healed-poster:$domainId",
        posterUrl = poster,
        isAnimation = SourceIds.isAnimationId(domainId),
      )
    }
  registerFallback(entry)
  saveFallbackRegistryToDisk()
  return poster
}

/**
 * Hanime catalog poster for a proven same-title item
 * (identity + blacklist checked), or null. Catalog is
 * the cached dump — no extra request on the warm path.
 */
internal suspend fun AdultResolver.hanimeCatalogPoster(title: String): String? {
  val searchTitle = TitleNormalizer.stripTrailingNumber(title)
  if (searchTitle.isBlank()) return null
  val items = catalogItems() ?: return null
  val best =
    items
      .filter { item ->
        !AnimationBlacklist.isBlockedText(item.name) &&
          !AnimationBlacklist.isBlockedTags(item.tags) &&
          TitleNormalizer.isDuplicate(searchTitle, item.name)
      }
      .maxByOrNull { TitleNormalizer.score(searchTitle, it.name) }
      ?: return null
  return best.coverUrl.ifBlank { best.posterUrl }
    .takeIf { it.isNotBlank() }
}

