package com.example.ui.components

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue

/**
 * Scroll state with a stable saveable key.
 *
 * The plain rememberLazyListState() key is derived from the composition
 * slot. Several main lists live inside conditional branches (loading /
 * empty / results, adult tabs, library tabs), so that slot can change
 * when the destination is disposed for details and recreated on return.
 * An explicit key keeps the exact index + offset attached to the list
 * identity instead of to wherever it happened to be composed.
 */
@Composable
fun rememberStableLazyListState(key: String): LazyListState =
  rememberSaveable(key = key, saver = LazyListState.Saver) {
    LazyListState()
  }

private object ScrollCriteriaUninitialized

/**
 * Scroll to the top only when [criteria] actually changes while this
 * screen is composed.
 *
 * A plain LaunchedEffect(query, filters...) also runs on the first
 * composition after returning from details, which used to throw away
 * the restored scroll position even though the search had not changed.
 * The first criteria seen by a fresh composition is therefore recorded
 * without scrolling; a later query/filter/sort change still starts the
 * new result list at the top.
 */
@Composable
fun ScrollToTopOnCriteriaChange(
  listState: LazyListState,
  criteria: Any?,
) {
  var previousCriteria by remember {
    mutableStateOf<Any?>(ScrollCriteriaUninitialized)
  }
  LaunchedEffect(criteria) {
    val previous = previousCriteria
    previousCriteria = criteria
    if (previous !== ScrollCriteriaUninitialized && previous != criteria) {
      listState.scrollToItem(0)
    }
  }
}
