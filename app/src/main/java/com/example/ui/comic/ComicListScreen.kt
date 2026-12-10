package com.example.ui.comic

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.domain.model.ComicSummary

/**
 * 1.0.71: the «مشاهده همه» page of the «کمیک هنتای» home row —
 * the full merged catalogue, newest first, infinite scroll.
 * Reached only from inside the unlocked Adults section.
 */
@Composable
fun ComicListScreen(
  viewModel: ComicBrowseViewModel,
  onBackClick: () -> Unit,
  onOpenComicDetails: (ComicSummary) -> Unit,
  modifier: Modifier = Modifier,
) {
  val uiState by viewModel.uiState.collectAsStateWithLifecycle()
  LaunchedEffect(Unit) { viewModel.start() }
  Column(
    modifier = modifier.fillMaxSize().statusBarsPadding(),
  ) {
    Row(
      modifier =
        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      IconButton(onClick = onBackClick) {
        Icon(
          imageVector = Icons.AutoMirrored.Filled.ArrowBack,
          contentDescription = stringResource(R.string.cd_back),
        )
      }
      Text(
        text = stringResource(R.string.comics_title),
        style = MaterialTheme.typography.titleLarge,
        modifier = Modifier.weight(1f).testTag("comic_list_title"),
      )
    }
    ComicResultsGrid(
      scrollStateKey = "comic_see_all_scroll",
      uiState = uiState,
      onLoadMore = viewModel::loadMore,
      onRetry = { viewModel.refresh(forceRefresh = true) },
      onClearFilters = viewModel::clearFilters,
      onOpenComicDetails = onOpenComicDetails,
      modifier = Modifier.weight(1f),
    )
  }
}
