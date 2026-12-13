package com.example.data.remote.adult

import com.example.data.remote.streaming.StreamingSource
import kotlinx.coroutines.CancellationException

// fix230: sequential one-source searches, split from
// AnimationApiClient for the push payload cap.

/**
 * fix230: ONE animation source's title search, for the
 * sequential poster/details fallback (AdultCrossFallback).
 * Same page function, same per-source cap and same
 * verification (blacklist + animation proof for the tube
 * sources) as the merged search — only the fan-out is gone:
 * the caller tries sources one by one and stops at the
 * first proven same-title candidate, so a healthy first
 * source costs exactly one request. Unknown/removed
 * sources (rulevid) answer empty, never a guess.
 */
internal suspend fun AnimationApiClient.searchOneAnimationSource(
  source: StreamingSource,
  title: String,
): List<AnimationItem> {
  val query = title.trim()
  if (query.isBlank()) return emptyList()
  val page =
    capped {
      when (source) {
        StreamingSource.RULE34VIDEO ->
          rule34VideoPage(query, emptyList(), 1)
        StreamingSource.PORN3DX ->
          porn3dxPage(query, emptyList(), 1)
        StreamingSource.RULE34TUBE ->
          rule34TubePage(query, emptyList(), 1)
        StreamingSource.XVIDEOS ->
          xVideosPage(query, emptyList(), 1)
        StreamingSource.XHAMSTER ->
          xHamsterPage(query, emptyList(), 1)
        StreamingSource.EPORNER ->
          epornerPage(query, emptyList(), 1)
        StreamingSource.HENTAIGASM ->
          hentaigasmPage(query, emptyList(), 1)
        StreamingSource.WATCHHENTAI ->
          watchHentaiPage(query, emptyList(), 1)
        StreamingSource.HENTAIMAMA ->
          hentaiMamaPage(query, emptyList(), 1)
        StreamingSource.PORNHUB ->
          tubeAnimationPage(SexVideoSource.PORNHUB, query, emptyList(), 1)
        StreamingSource.REDTUBE ->
          tubeAnimationPage(SexVideoSource.REDTUBE, query, emptyList(), 1)
        StreamingSource.PORNTREX ->
          tubeAnimationPage(SexVideoSource.PORNTREX, query, emptyList(), 1)
        StreamingSource.XNXX ->
          tubeAnimationPage(SexVideoSource.XNXX, query, emptyList(), 1)
        StreamingSource.YOUJIZZ ->
          tubeAnimationPage(SexVideoSource.YOUJIZZ, query, emptyList(), 1)
        StreamingSource.TUBE8 ->
          tubeAnimationPage(SexVideoSource.TUBE8, query, emptyList(), 1)
        StreamingSource.FREEPORNVIDEOS ->
          tubeAnimationPage(
            SexVideoSource.FREEPORNVIDEOS, query, emptyList(), 1,
          )
        StreamingSource.THUMBZILLA ->
          tubeAnimationPage(SexVideoSource.THUMBZILLA, query, emptyList(), 1)
        else -> AnimationApiClient.SourcePage(emptyList(), 0, false, failed = true)
      }
    }
  if (page.failed) return emptyList()
  return try {
    verifyCandidates(
      items = page.items,
      required = emptyList(),
      requireAnimationProof = !page.animationProven,
    )
  } catch (e: CancellationException) {
    throw e
  } catch (_: Exception) {
    emptyList()
  }
}

/**
 * fix230: ONE WordPress hentai source's title search (no
 * 3D-genre restriction — this is the hentai section, not
 * animation), for the sequential poster/details fallback.
 * Same page functions and blacklist filter as
 * [hentaiWpItems]; one source at a time, caller-ordered.
 */
internal suspend fun AnimationApiClient.searchOneHentaiWpSource(
  source: StreamingSource,
  title: String,
): List<AnimationItem> {
  val query = title.trim()
  if (query.isBlank()) return emptyList()
  val page =
    capped {
      when (source) {
        StreamingSource.HENTAIGASM ->
          hentaigasmPage(query, emptyList(), 1, genreSlug = null)
        StreamingSource.WATCHHENTAI ->
          watchHentaiPage(query, emptyList(), 1, genreSlug = null)
        StreamingSource.HENTAIMAMA ->
          hentaiMamaPage(query, emptyList(), 1, genreSlug = null)
        else -> AnimationApiClient.SourcePage(emptyList(), 0, false, failed = true)
      }
    }
  if (page.failed) return emptyList()
  return page.items.filter {
    !AnimationBlacklist.isBlockedText(it.title) &&
      !AnimationBlacklist.isBlockedTags(it.tags)
  }
}

