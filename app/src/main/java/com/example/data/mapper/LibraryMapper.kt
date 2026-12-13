package com.example.data.mapper

import com.example.data.local.db.entity.ContinueWatchingItemEntity
import com.example.data.local.db.entity.EpisodeProgressEntity
import com.example.data.local.db.entity.TitleMappingEntity
import com.example.data.local.db.entity.WatchlistItemEntity
import com.example.data.remote.streaming.StreamAudioType
import com.example.domain.model.Anime
import com.example.domain.model.AnimeFormat
import com.example.domain.model.AnimeStatus
import com.example.domain.model.ContinueWatchingProgress
import com.example.domain.model.TitleMapping
import com.example.domain.model.WatchlistAnime
import com.example.domain.model.WatchlistStatus
import com.example.domain.repository.EpisodeProgress
import com.example.domain.model.repairStoredPosterUrl

object LibraryMapper {

  fun WatchlistItemEntity.toDomain(): WatchlistAnime =
    WatchlistAnime(
      animeId = animeId,
      title = title,
      romajiTitle = romajiTitle,
      englishTitle = englishTitle,
      // fix230: heal stored Bolbol poster hosts on read.
      coverImageUrl = repairStoredPosterUrl(coverImageUrl),
      bannerImageUrl = repairStoredPosterUrl(bannerImageUrl),
      averageScore = averageScore,
      episodesCount = episodesCount,
      format = AnimeFormat.fromRaw(format),
      status = AnimeStatus.fromRaw(status),
      genres = genresCsv.split(',').map { it.trim() }.filter { it.isNotEmpty() },
      notifyNewEpisodes = notifyNewEpisodes,
      lastKnownAiredEpisode = lastKnownAiredEpisode,
      // 1.0.5: unknown stored values fall back to PLANNING (see
      // WatchlistStatus.fromRaw) — an old row can never break the list.
      libraryStatus = WatchlistStatus.fromRaw(libraryStatus),
      addedAtEpochMs = addedAtEpochMs,
    )

  fun Anime.toWatchlistEntity(
    notifyNewEpisodes: Boolean = true,
    libraryStatus: WatchlistStatus = WatchlistStatus.PLANNING,
  ): WatchlistItemEntity {
    val knownAired =
      nextAiringEpisode?.let { (it.episode - 1).coerceAtLeast(0) }
        ?: episodes.count { it.isAired }
    return WatchlistItemEntity(
      animeId = id,
      title = displayTitle,
      romajiTitle = romajiTitle,
      englishTitle = englishTitle,
      coverImageUrl = repairStoredPosterUrl(coverImageUrl),
      bannerImageUrl = repairStoredPosterUrl(bannerImageUrl),
      averageScore = averageScore,
      episodesCount = episodesCount,
      format = format.raw,
      status = status.raw,
      genresCsv = genres.joinToString(","),
      notifyNewEpisodes = notifyNewEpisodes,
      lastKnownAiredEpisode = knownAired,
      libraryStatus = libraryStatus.raw,
    )
  }

  fun ContinueWatchingItemEntity.toDomain(): ContinueWatchingProgress =
    ContinueWatchingProgress(
      animeId = animeId,
      animeTitle = animeTitle,
      coverImageUrl = repairStoredPosterUrl(coverImageUrl),
      episodeNumber = episodeNumber,
      episodeTitle = episodeTitle,
      positionMs = positionMs,
      durationMs = durationMs,
      lastAudioType =
        StreamAudioType.entries.firstOrNull { it.name == lastAudioType }
          ?: StreamAudioType.PERSIAN_SUB,
      lastSourceName = lastSourceName,
      updatedAtEpochMs = updatedAtEpochMs,
    )

  fun ContinueWatchingProgress.toEntity(): ContinueWatchingItemEntity =
    ContinueWatchingItemEntity(
      animeId = animeId,
      animeTitle = animeTitle,
      coverImageUrl = repairStoredPosterUrl(coverImageUrl),
      episodeNumber = episodeNumber,
      episodeTitle = episodeTitle,
      positionMs = positionMs,
      durationMs = durationMs,
      lastAudioType = lastAudioType.name,
      lastSourceName = lastSourceName,
      updatedAtEpochMs = updatedAtEpochMs,
    )

  // 1.0.2: per-episode progress (table `episode_progress`). Note the
  // ContinueWatching mapping above still resolves old stored values:
  // rows saved before 1.0.2 may carry lastAudioType = "PERSIAN_DUB" — the
  // enum entry is kept (deprecated) so valueOf keeps working and old rows
  // keep loading instead of crashing the mapper.
  fun EpisodeProgressEntity.toDomain(): EpisodeProgress =
    EpisodeProgress(
      animeId = animeId,
      seasonNumber = seasonNumber,
      episodeNumber = episodeNumber,
      positionMs = positionMs,
      durationMs = durationMs,
      updatedAtEpochMs = updatedAtEpochMs,
    )

  fun EpisodeProgress.toEntity(): EpisodeProgressEntity =
    EpisodeProgressEntity(
      animeId = animeId,
      seasonNumber = seasonNumber,
      episodeNumber = episodeNumber,
      positionMs = positionMs,
      durationMs = durationMs,
      updatedAtEpochMs = updatedAtEpochMs,
    )

  fun TitleMappingEntity.toDomain(): TitleMapping =
    TitleMapping(
      id = id,
      animeId = animeId,
      persianTitle = persianTitle,
      englishTitle = englishTitle,
      romajiTitle = romajiTitle,
      preferredSourceQuery = preferredSourceQuery,
      filmjooSlug = filmjooSlug,
      updatedAtEpochMs = updatedAtEpochMs,
    )

  fun TitleMapping.toEntity(): TitleMappingEntity =
    TitleMappingEntity(
      id = id,
      animeId = animeId,
      persianTitle = persianTitle,
      englishTitle = englishTitle,
      romajiTitle = romajiTitle,
      preferredSourceQuery = preferredSourceQuery,
      filmjooSlug = filmjooSlug,
      updatedAtEpochMs = updatedAtEpochMs,
    )
}
