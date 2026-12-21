package com.example.data.remote.streaming

import androidx.annotation.StringRes
import com.example.R

enum class StreamingSource(
  val persianName: String,
  val baseUrl: String,
  val priority: Int,
) {
  BOLBOL_JAN(
    persianName = "بلبل جان",
    baseUrl = "https://uuploadi.ir",
    priority = 2,
  ),
  FILMJOO(
    persianName = "فیلم‌جو",
    baseUrl = "https://filmjo.my",
    priority = 1,
  ),
  ANIMEX(
    persianName = "انیمکس",
    // Open app API (https://animex.pro/wp-json/app/v1/), no auth: search,
    // item download groups and direct .mkv episode links. Verified live
    // 2026-12-01; Amin confirmed on his phone that a sample .mkv URL
    // downloads over mobile data without a VPN.
    baseUrl = "https://animex.pro",
    priority = 3,
  ),
  HANIME(
    persianName = "بزرگسالان",
    baseUrl = "https://hanime.tv",
    priority = 4,
  ),
  WATCHHENTAI(
    persianName = "بزرگسالان",
    baseUrl = "https://watchhentai.net",
    priority = 5,
  ),
  // 1.0.25: AniVault — English-sub only, LAST-resort normal fallback
  // (two-phase resolver: probed only after Filmjoo/Bolbol/animex all
  // fail). Neutral label, never a brand name; the links' subtitles are
  // English (StreamLink.subtitleUrl), never Persian — see
  // AniVaultApiClient. Priority 6 is its failure-text number too
  // ("منبع پخش ۶"); the settings toggle calls it source 4 (see
  // StreamingSourceProvider — toggle numbering skips the adult
  // priorities 4/5, which have no toggles).
  ANIVAULT(
    persianName = "زیرنویس انگلیسی",
    baseUrl = "https://anivault-scraper-production-f3b0.up.railway.app",
    priority = 6,
  ),
  // 1.0.25: adult fallbacks after WatchHentai (AdultResolver order).
  // Resolve-only like WatchHentai — no own catalog ids, no new
  // SourceIds range. Both share the neutral "بزرگسالان" label.
  HENTAIMAMA(
    persianName = "بزرگسالان",
    baseUrl = "https://hentaimama.io",
    priority = 7,
  ),
  HSTREAM(
    persianName = "بزرگسالان",
    baseUrl = "https://hstream.moe",
    priority = 8,
  ),
  // 1.0.56: Oppai.stream — fifth hentai fallback, LAST in the chain
  // (AdultResolver order). Resolve-only like HentaiMama/HStream — no
  // own catalog ids, no new SourceIds range. Same neutral "بزرگسالان"
  // label. One direct WebM per episode (no quality ladder) + a real
  // separate English .vtt subtitle when one exists. Priority 17:
  // priorities are append-only, never renumbered (see HQPorner).
  OPPAISTREAM(
    persianName = "بزرگسالان",
    baseUrl = "https://oppai.stream",
    priority = 17,
  ),
  // 1.0.57: Hentaigasm — sixth hentai fallback, before Oppai in the
  // chain (AdultResolver order). Resolve-only like HentaiMama/HStream —
  // no own catalog ids, no new SourceIds range. Same neutral
  // "بزرگسالان" label. One direct MP4 per episode (no quality ladder,
  // ~118 MB — far lighter than Oppai's ~1.1 GB WebM) + subtitles
  // burned in (no separate subtitle file). Priority 18:
  // priorities are append-only, never renumbered (see HQPorner).
  HENTAIGASM(
    persianName = "بزرگسالان",
    baseUrl = "https://hentaigasm.com",
    priority = 18,
  ),
  // 1.0.35: sex-video (18+ real movies, NOT hentai) sources, best
  // first (live-verified 2026-12-03: Pornhub Webmasters API,
  // RedTube API, Eporner API, XVideos/XNXX scraping, xHamster).
  // Resolve-only like WatchHentai — the videos carry hash-based
  // SourceIds, not per-source ranges. All share the neutral
  // "بزرگسالان" label: source names never appear in the UI.
  PORNHUB(
    persianName = "بزرگسالان",
    baseUrl = "https://www.pornhub.com",
    priority = 9,
  ),
  REDTUBE(
    persianName = "بزرگسالان",
    baseUrl = "https://www.redtube.com",
    priority = 10,
  ),
  EPORNER(
    persianName = "بزرگسالان",
    baseUrl = "https://www.eporner.com",
    priority = 11,
  ),
  XVIDEOS(
    persianName = "بزرگسالان",
    baseUrl = "https://www.xvideos.com",
    priority = 12,
  ),
  XNXX(
    persianName = "بزرگسالان",
    baseUrl = "https://www.xnxx.com",
    priority = 13,
  ),
  XHAMSTER(
    persianName = "بزرگسالان",
    baseUrl = "https://xhamster.com",
    priority = 14,
  ),
  // 1.0.39: HQPorner — 4th in the sex-video order (after Eporner,
  // before XVideos), but priority 15: priorities are only the
  // failure-text order and must never be renumbered (the sex-video
  // order comes from SexVideoSource.entries, not from here).
  HQPORNER(
    persianName = "بزرگسالان",
    baseUrl = "https://hqporner.com",
    priority = 15,
  ),
  // 1.0.40: FreePornVideos — 8th sex-video source (KVS tube,
  // ~148k videos, scrape + session-bound MP4s). Slots after
  // HQPorner, before XVideos. Resolve-only like the other
  // sex-video sources — hash-based SourceIds, neutral
  // "بزرگسالان" label.
  FREEPORNVIDEOS(
    persianName = "بزرگسالان",
    baseUrl = "https://www.freepornvideos.xxx",
    priority = 16,
  ),
  // 1.0.58: HentaiPlay — seventh hentai fallback, after
  // Hentaigasm and before Oppai in the chain (AdultResolver
  // order). Resolve-only like HentaiMama/HStream — no own
  // catalog ids, no new SourceIds range. Same neutral
  // "بزرگسالان" label. One direct MP4 per episode (no quality
  // ladder, ~75 MB — lighter than Oppai's ~1.1 GB WebM, so it
  // sits before it; ~480p-looking, so it sits after Hentaigasm)
  // + subtitles burned in (no separate subtitle file).
  // Priority 19: priorities are append-only, never renumbered
  // (see HQPorner).
  HENTAIPLAY(
    persianName = "بزرگسالان",
    baseUrl = "https://hentaiplay.net",
    priority = 19,
  ),
  // 1.0.58: five more sex-video sources, appended AFTER xHamster
  // in the SexVideoSource order (they are tried last in the
  // cross-source fallback). All resolve-only, hash-based
  // SourceIds, neutral "بزرگسالان" label. Priorities 20-24:
  // append-only, never renumbered.
  // PornTrex — KVS tube, session-bound direct MP4s (SD + 720p),
  // same cookie pattern as FreePornVideos.
  PORNTREX(
    persianName = "بزرگسالان",
    baseUrl = "https://www.porntrex.com",
    priority = 20,
  ),
  // YouJizz — HLS masters + direct MP4s from `dataEncodings`
  // (least overlap with the current sources).
  YOUJIZZ(
    persianName = "بزرگسالان",
    baseUrl = "https://www.youjizz.com",
    priority = 21,
  ),
  // Tube8 — Aylo engine (`mediaDefinitions` token -> direct
  // MP4s up to 1080p, capped at 720p). High overlap with
  // Pornhub/RedTube.
  TUBE8(
    persianName = "بزرگسالان",
    baseUrl = "https://www.tube8.com",
    priority = 22,
  ),
  // Thumbzilla — Aylo engine (`mediaDefinitions` token -> HLS
  // masters; its direct MP4s 410 in all qualities).
  THUMBZILLA(
    persianName = "بزرگسالان",
    baseUrl = "https://www.thumbzilla.com",
    priority = 23,
  ),
  // TNAFlix — Aylo-adjacent tube, direct MP4s in the page HTML,
  // 480p cap. Search takes `?what=`, not `?query=`.
  TNAFLIX(
    persianName = "بزرگسالان",
    baseUrl = "https://www.tnaflix.com",
    priority = 24,
  ),
  // 1.0.83: dedicated animation sources. Resolve-only like the
  // other adult sources; neutral label, never a brand name in UI.
  RULE34VIDEO(
    persianName = "بزرگسالان",
    baseUrl = "https://rule34video.com",
    priority = 25,
  ),
  PORN3DX(
    persianName = "بزرگسالان",
    baseUrl = "https://porn3dx.com",
    priority = 26,
  ),
  RULEVID(
    persianName = "بزرگسالان",
    baseUrl = "https://rulevid.com",
    priority = 27,
  ),
  // 1.0.84: rule34.tube — dedicated animation source (KVS tube,
  // license_code hash decode proven live through the proxy).
  // Priority 28: append-only, never renumbered. Eporner animation
  // reuses EPORNER above, like XVideos/xHamster animation.
  RULE34TUBE(
    persianName = "بزرگسالان",
    baseUrl = "https://rule34.tube",
    priority = 28,
  );

  companion object {
    val orderedByPriority: List<StreamingSource>
      get() = entries.sortedBy { it.priority }
  }
}

/**
 * 1.0.16: canonicalises a source-reported quality string to the one
 * true label the UI shows ("1080P" / "1080" become "1080p", "2160" /
 * "4k" become "4K", …). A source that says nothing usable yields ""
 * (unknown) — NEVER a guessed label: the old "standard" fallback
 * pretended a quality the file might not have. Callers display "" as
 * R.string.player_quality_unknown, and the download worker replaces it
 * with the probed real quality once the file is on disk.
 */
fun normalizeQualityLabel(raw: String?): String {
  val text = raw?.trim().orEmpty()
  return when {
    text.contains("2160", ignoreCase = true) || text.contains("4k", ignoreCase = true) -> "4K"
    text.contains("1080") -> "1080p"
    text.contains("720") -> "720p"
    text.contains("480") -> "480p"
    text.contains("360") -> "360p"
    else -> ""
  }
}

/** Height in a quality label ("720p" -> 720), null when unknown. */
fun qualityHeightOf(label: String?): Int? =
  Regex("(\\d{3,4})").find(label.orEmpty())
    ?.groupValues?.getOrNull(1)?.toIntOrNull()

/**
 * fix267: the ONE quality-fallback rule everywhere (initial
 * pick, playback fallback, download pick): exact height first,
 * then the nearest LOWER height, then the nearest higher.
 * Unknown-height labels are last resorts in list order.
 * Returns an index into [labels], or -1 when empty.
 */
fun pickNearestQualityIndex(
  labels: List<String>,
  preferredLabel: String,
): Int {
  if (labels.isEmpty()) return -1
  val preferred = qualityHeightOf(preferredLabel)
  val exact =
    labels.indexOfFirst { it.contains(preferredLabel, ignoreCase = true) }
  if (exact >= 0) return exact
  if (preferred == null) return 0
  val heights = labels.map { qualityHeightOf(it) }
  val lower =
    heights.indices
      .filter { (heights[it] ?: Int.MAX_VALUE) < preferred }
      .maxByOrNull { heights[it] ?: 0 }
  if (lower != null) return lower
  val higher =
    heights.indices
      .filter { (heights[it] ?: 0) > preferred }
      .minByOrNull { heights[it] ?: Int.MAX_VALUE }
  if (higher != null) return higher
  return heights.indexOfFirst { it == null }.takeIf { it >= 0 } ?: 0
}

/**
 * Audio type of a stream link.
 *
 * 1.0.2: Persian dub was removed from the app entirely — the data layer only
 * ever returns [PERSIAN_SUB] links now. [PERSIAN_DUB] is kept (deprecated)
 * only so existing UI / download code that still references the enum value
 * keeps compiling until the UI round removes the dub dialog, the mid-playback
 * audio switch and the dub badge; it must never be produced by any provider,
 * client or resolver. [RAW] is kept as the stored-value fallback for old
 * download rows (see DownloadRepositoryImpl); the resolver normalises it to
 * [PERSIAN_SUB] as well, so no dub link can leak through the RAW path either.
 */
enum class StreamAudioType(@StringRes val labelRes: Int) {
  @Deprecated(
    message = "Dub removed in 1.0.2: the data layer only returns PERSIAN_SUB. Do not use.",
    level = DeprecationLevel.WARNING,
  )
  PERSIAN_DUB(R.string.badge_persian_dub),
  PERSIAN_SUB(R.string.badge_persian_sub),
  RAW(R.string.audio_raw),
}

data class StreamLink(
  val url: String,
  val qualityLabel: String,
  val isDirectHlsOrVideo: Boolean,
  val audioType: StreamAudioType,
  val source: StreamingSource,
  val headers: Map<String, String> = emptyMap(),
  val matchedTitle: String? = null,
  /** Preferred URL for downloads when it differs from the playback URL. */
  val downloadUrl: String? = null,
  /** Episode display name from the source API, when it provides one. */
  val displayName: String? = null,
  /** Season number the source reports for this link, when it provides one. */
  val seasonNumber: Int? = null,
  /**
   * 1.0.10: direct URL of a separate subtitle file for this episode, when
   * the source provides one (Filmjoo populates it from `subtitle_url`;
   * animex and Bolbol Jan leave it null — their subtitles are embedded).
   * The player passes it to the external-player intent; null means the
   * subtitle branch stays skipped.
   */
  val subtitleUrl: String? = null,
  /**
   * 1.0.11: BCP 47 language of this stream's audio when the source states
   * it ("ja", "en", …); null when the source says nothing about the
   * language. Today all three sources leave it null — Filmjoo only says
   * "original" vs dubbed, animex only says sub vs dub, Bolbol Jan says
   * nothing — so the resolver treats null as "unknown, keep in place"
   * and the real language choice happens in the player (ExoPlayer's
   * audio-track selection on the file's own tracks). Never Persian dub:
   * dub links are dropped at parse time and must never be relabelled.
   */
  val audioLanguage: String? = null,
)

/**
 * Result of resolving one episode.
 *
 * Quality contract (1.0.2, agreed with the player): [links] carries EVERY
 * quality the active source has for this episode — one [StreamLink] per
 * quality ([StreamLink.qualityLabel] like "1080p" / "720p" / "480p"), all
 * [StreamAudioType.PERSIAN_SUB]. The list is never collapsed to a single
 * (e.g. 720p) link: the player shows a quality picker from this list and
 * picks its default itself (720p, or 480p in Data Saver, or the user's
 * saved default quality — see PlayerActivity.selectPreferredQualityIndex).
 * When the same quality exists twice (e.g. two mirrors), both links are
 * kept; the player picks the first match for its preferred label.
 */
data class ResolvedStreamsResult(
  val links: List<StreamLink>,
  val activeSource: StreamingSource,
  val attemptedSources: List<StreamingSource>,
)
