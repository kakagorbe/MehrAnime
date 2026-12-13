package com.example.ui.navigation

import androidx.annotation.StringRes
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Bookmarks
import androidx.compose.material.icons.outlined.DownloadForOffline
import androidx.compose.material.icons.outlined.Explore
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.rounded.Bookmarks
import androidx.compose.material.icons.rounded.DownloadForOffline
import androidx.compose.material.icons.rounded.Explore
import androidx.compose.material.icons.rounded.Home
import androidx.compose.ui.graphics.vector.ImageVector
import com.example.R

import android.net.Uri

enum class SearchPreset {
  TRENDING,
  LATEST,
  TOP_RATED,
  WEEKLY_RELEASE,
  AIRING,
  COMPLETED,
  GENRE,
}

// 1.0.26: the full-page section lists ("see all" from a home row, or a
// genre row). Same nine sections as the home rows + the adults rows —
// the section page pages them 20 at a time instead of the home row's
// fixed slice.
enum class SectionKind {
  TRENDING,
  LATEST,
  TOP_RATED,
  WEEKLY_RELEASE,
  AIRING,
  COMPLETED,
  GENRE,
  ADULTS_TRENDING,
  ADULTS_NEWEST,
  // 1.0.35: sex-video "see all" pages (same Adults gate).
  SEXVIDEO_TRENDING,
  SEXVIDEO_NEWEST,
  // fix235: top-rated sex-video see-all page (same Adults gate).
  SEXVIDEO_TOP_RATED,
  // 1.0.40: "full video 18+" see-all page (FreePornVideos only).
  SEXVIDEO_FULL_VIDEO,
  // 1.0.42: "Brazzers" studio see-all page (FreePornVideos only).
  SEXVIDEO_BRAZZERS,
  // 1.0.83: animation row see-all page (same Adults gate).
  ANIMATION,
}

enum class LibraryTab {
  WATCHLIST,
  HISTORY,
}

object MehrRoutes {
  const val HOME = "home"
  const val ANIME = "anime"
  const val DOWNLOADS = "downloads"
  const val LIBRARY_ARG_TAB = "tab"
  const val LIBRARY = "library?$LIBRARY_ARG_TAB={$LIBRARY_ARG_TAB}"
  const val LIBRARY_BASE = "library"
  const val SETTINGS = "settings"
  const val SEARCH_ARG_PRESET = "preset"
  const val SEARCH_ARG_GENRE = "genre"
  const val SEARCH_ARG_GENRE_LABEL = "genreLabel"
  const val SEARCH =
    "search?$SEARCH_ARG_PRESET={$SEARCH_ARG_PRESET}&$SEARCH_ARG_GENRE={$SEARCH_ARG_GENRE}&$SEARCH_ARG_GENRE_LABEL={$SEARCH_ARG_GENRE_LABEL}"
  const val SEARCH_BASE = "search"
  const val DETAILS_ARG_ANIME_ID = "animeId"
  const val DETAILS_ARG_SHARED_KEY = "sharedKey"
  const val DETAILS =
    "details/{$DETAILS_ARG_ANIME_ID}?$DETAILS_ARG_SHARED_KEY={$DETAILS_ARG_SHARED_KEY}"

  const val ADULT_SEARCH = "search/adult"

  // fix220: the in-app assistant chat page (floating button on
  // every page). Not a bottom tab.
  const val ASSISTANT = "assistant"

  const val SECTION_BASE = "section"
  const val SECTION_ARG_KIND = "kind"
  const val SECTION_ARG_GENRE = "genre"
  const val SECTION =
    "section/{$SECTION_ARG_KIND}?$SECTION_ARG_GENRE={$SECTION_ARG_GENRE}"

  fun detailsRoute(animeId: Int, sharedKey: String = "poster_$animeId"): String =
    "details/$animeId?$DETAILS_ARG_SHARED_KEY=${Uri.encode(sharedKey)}"

  fun searchRoute(
    preset: SearchPreset = SearchPreset.TRENDING,
    genre: String = "",
    genreLabel: String = "",
  ): String =
    "search?$SEARCH_ARG_PRESET=${preset.name}&$SEARCH_ARG_GENRE=${Uri.encode(genre)}&$SEARCH_ARG_GENRE_LABEL=${Uri.encode(genreLabel)}"

  fun libraryRoute(tab: LibraryTab = LibraryTab.WATCHLIST): String =
    "library?$LIBRARY_ARG_TAB=${tab.name}"

  fun sectionRoute(kind: SectionKind, genre: String = ""): String =
    "section/${kind.name}?$SECTION_ARG_GENRE=${Uri.encode(genre)}"

  // 1.0.71: comics — see-all list, classic details, reader. The
  // comic id is a String ("source:sourceKey"), URL-encoded into
  // the route; it never shares the Anime Int id space.
  const val COMIC_LIST = "comic/list"
  const val COMIC_ARG_ID = "comicId"
  const val COMIC_DETAILS = "comic/details/{$COMIC_ARG_ID}"
  const val COMIC_ARG_CHAPTER_ID = "chapterId"
  const val COMIC_ARG_PAGE = "page"
  const val COMIC_READER =
    "comic/read/{$COMIC_ARG_ID}/{$COMIC_ARG_CHAPTER_ID}?$COMIC_ARG_PAGE={$COMIC_ARG_PAGE}"

  fun comicDetailsRoute(comicId: String): String =
    "comic/details/${Uri.encode(comicId)}"

  fun comicReaderRoute(comicId: String, chapterId: String, page: Int = 0): String =
    "comic/read/${Uri.encode(comicId)}/${Uri.encode(chapterId)}" +
      "?$COMIC_ARG_PAGE=$page"
}

enum class MehrTopLevelDestination(
  val route: String,
  @StringRes val labelRes: Int,
  val selectedIcon: ImageVector,
  val unselectedIcon: ImageVector,
) {
  HOME(
    route = MehrRoutes.HOME,
    labelRes = R.string.nav_home,
    selectedIcon = Icons.Rounded.Home,
    unselectedIcon = Icons.Outlined.Home,
  ),
  ANIME(
    route = MehrRoutes.ANIME,
    labelRes = R.string.nav_anime,
    selectedIcon = Icons.Rounded.Explore,
    unselectedIcon = Icons.Outlined.Explore,
  ),
  DOWNLOADS(
    route = MehrRoutes.DOWNLOADS,
    labelRes = R.string.nav_downloads,
    selectedIcon = Icons.Rounded.DownloadForOffline,
    unselectedIcon = Icons.Outlined.DownloadForOffline,
  ),
  LIBRARY(
    route = MehrRoutes.LIBRARY,
    labelRes = R.string.nav_library,
    selectedIcon = Icons.Rounded.Bookmarks,
    unselectedIcon = Icons.Outlined.Bookmarks,
  );

  companion object {
    // One button per section: Settings is NOT a bottom tab any more — the
    // only way into Settings is the gear button at the top of Home
    // (AmbientHomeTopBar -> MainShell navigateToTab(MehrRoutes.SETTINGS)).
    // The "settings" route itself still exists (MainShell composable), only
    // its bottom-tab entry was removed, so deep links / navigation to it
    // keep working. R.string.nav_settings is now unused.
    // Explicit RTL visual order (rightmost -> leftmost): خانه، انیمه‌ها، دانلودها، کتابخانه
    val rtlOrderedTabs: List<MehrTopLevelDestination> =
      listOf(HOME, ANIME, DOWNLOADS, LIBRARY)
  }
}
