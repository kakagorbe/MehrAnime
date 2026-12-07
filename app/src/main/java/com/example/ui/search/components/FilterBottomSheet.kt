package com.example.ui.search.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FilterAlt
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.ui.home.components.toPersianNumber

/**
 * 1.0.35b: the shared filter popup (sample 3 as a popup, picked by
 * the user on 2026-12-03). It REPLACES the 1.0.23 sheet in both
 * search screens — one filter UI, not two. Both the
 * normal-search filter and the adults-search filter use this exact
 * shell, so the two screens feel like one design:
 *
 * - Anchored [DropdownMenu], the same pattern as the 1.0.19
 *   download menu: a small box anchored to the funnel [FilterButton],
 *   flipping above the button when there is no room below, and
 *   dismissing on an outside tap or back press. 320dp wide (a bit
 *   wider than the download menu's 280dp — filter chips need the
 *   room); 28dp corners (much rounder than the menu default 4dp).
 *   The middle (the trigger groups, 1.0.75) is capped at 420dp
 *   and scrolls internally, so every collapsed trigger stays in
 *   view and an opened group's options scroll inside the popup
 *   instead of stretching it to the bottom of the screen. Header
 *   and footer stay fixed while the middle scrolls.
 * - Header: title + X (close = Cancel — the draft is discarded).
 * - Middle: the caller's groups (multi-select chips, single-select
 *   chips, an in-popup search field).
 * - Footer: Reset (clears the draft) + Apply (copies the draft to
 *   the applied filters and closes the popup).
 * - Dismiss (tap outside / back / X) discards unapplied changes —
 *   the applied filters never change until Apply.
 *
 * The 1.0.23 sheet shell is gone; the group/chip helpers below
 * ([FilterSheetGroup], [FilterChipFlow], [ActiveFilterChips]) are
 * unchanged and shared by both screens.
 */

/**
 * One chip inside a [FilterChipFlow]: label, optional count, state,
 * toggle. [searchText] is what the trigger group's option search
 * matches against — callers include the Persian label plus the
 * English key/name wherever the data carries both (1.0.75).
 */
data class FilterSheetItem(
  val key: String,
  val label: String,
  val count: Int? = null,
  val selected: Boolean,
  val onToggle: () -> Unit,
  val searchText: String = label,
)

/**
 * 1.0.75: max height of the popup's scrollable middle. The groups
 * are collapsed triggers now (about 48dp each with spacing), so
 * 420dp keeps even the six comic triggers in view at once and
 * still leaves room for an opened group's search field + chips;
 * longer option lists scroll inside the cap. [Modifier.heightIn]
 * only caps: shorter filter sets keep the popup small.
 */
private val FILTER_POPUP_CONTENT_MAX_HEIGHT = 420.dp

/** Corner radius of the popup surface — 28dp (Material3 extraLarge),
 * clearly rounder than the DropdownMenu default (4dp). */
private val FILTER_POPUP_CORNER_RADIUS = 28.dp

/**
 * The popup shell. [content] is the scrollable middle (groups built
 * with [FilterSheetGroup] + [FilterChipFlow]). The caller composes
 * this only while the popup is open; [DropdownMenu] handles the
 * anchoring (below the button, flipping above when there is no
 * room), outside-tap and back-press dismissal.
 *
 * The middle is capped at [FILTER_POPUP_CONTENT_MAX_HEIGHT] and
 * scrolls inside it, so the popup stays compact no matter how
 * long the genre/country lists are. Header (title + X), the
 * current-result count and footer (Reset / Apply) stay fixed
 * outside the scroll area. Corners are 28dp, much rounder than
 * the menu default (4dp).
 */
@Composable
fun FilterPopup(
  title: String,
  onDismiss: () -> Unit,
  onReset: () -> Unit,
  onApply: () -> Unit,
  testTag: String = "filter_popup",
  // 1.0.75: honest current-result count (already-loaded results,
  // with a trailing + while more pages exist) — never a predicted
  // draft count, which the sources cannot know before Apply.
  resultCountText: String? = null,
  content: @Composable ColumnScope.() -> Unit,
) {
  DropdownMenu(
    expanded = true,
    onDismissRequest = onDismiss,
    modifier = Modifier.width(320.dp).testTag(testTag),
    shape = RoundedCornerShape(FILTER_POPUP_CORNER_RADIUS),
  ) {
    Row(
      modifier =
        Modifier
          .fillMaxWidth()
          .padding(start = 20.dp, end = 8.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Text(
        text = title,
        style = MaterialTheme.typography.titleLarge,
        modifier = Modifier.weight(1f),
      )
      IconButton(onClick = onDismiss) {
        Icon(
          imageVector = Icons.Default.Close,
          contentDescription = stringResource(R.string.action_cancel),
        )
      }
    }
    if (resultCountText != null) {
      Text(
        text = resultCountText,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 20.dp, end = 20.dp, bottom = 4.dp),
      )
    }
    Column(
      modifier =
        Modifier
          .fillMaxWidth()
          .heightIn(max = FILTER_POPUP_CONTENT_MAX_HEIGHT)
          .verticalScroll(rememberScrollState())
          .padding(horizontal = 16.dp),
    ) {
      content()
      Spacer(modifier = Modifier.height(8.dp))
    }
    HorizontalDivider()
    Row(
      modifier =
        Modifier
          .fillMaxWidth()
          .padding(horizontal = 16.dp, vertical = 12.dp),
      horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      OutlinedButton(
        onClick = onReset,
        modifier = Modifier.weight(1f),
      ) {
        Text(text = stringResource(R.string.search_filter_reset))
      }
      Button(
        onClick = onApply,
        modifier = Modifier.weight(1f),
      ) {
        Text(text = stringResource(R.string.filter_apply))
      }
    }
  }
}

/**
 * 1.0.63: the filter button is a filled circle with the classic
 * funnel icon ([Icons.Filled.FilterAlt] — sample 5, picked by Amin
 * on 2026-12-05), the same circle as the Browse top bar's buttons,
 * so the three search screens (anime, hentai, sex-video) match
 * Browse. The badge counts the active filters (0 = no badge). The
 * caller still wraps it in a Box with the [FilterPopup] so the
 * popup anchors to this button, exactly like the 1.0.19 download
 * menu anchors to its download button. Behaviour (open popup,
 * badge, draft until Apply) is unchanged — only the look changed.
 * [Icons.Filled.FilterAlt] is verified in the resolved
 * material-icons-extended-android 1.7.2 AAR (FilterAltKt.class,
 * getFilterAlt) — no new dependency, no hand-drawn path.
 */
@Composable
fun FilterButton(
  count: Int,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
  enabled: Boolean = true,
) {
  BadgedBox(
    badge = {
      if (count > 0) {
        Badge { Text(text = toPersianNumber(count)) }
      }
    },
    modifier = modifier,
  ) {
    Surface(
      shape = CircleShape,
      color = MaterialTheme.colorScheme.primary,
    ) {
      IconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.minimumInteractiveComponentSize(),
      ) {
        Icon(
          imageVector = Icons.Filled.FilterAlt,
          contentDescription = stringResource(R.string.search_filter_button),
          tint = MaterialTheme.colorScheme.onPrimary,
          modifier = Modifier.size(24.dp),
        )
      }
    }
  }
}

/**
 * One group inside the popup: a title, an optional in-popup search
 * field (for long lists — the adults genre list), then the caller's
 * chips. [searchQuery] == null hides the search field.
 */
@Composable
fun FilterSheetGroup(
  title: String,
  searchQuery: String? = null,
  onSearchQueryChange: (String) -> Unit = {},
  searchHint: String = "",
  content: @Composable ColumnScope.() -> Unit,
) {
  Column(modifier = Modifier.fillMaxWidth()) {
    Text(
      text = title,
      style = MaterialTheme.typography.titleMedium,
      modifier = Modifier.padding(top = 12.dp, bottom = 8.dp),
    )
    if (searchQuery != null) {
      OutlinedTextField(
        value = searchQuery,
        onValueChange = onSearchQueryChange,
        modifier = Modifier.fillMaxWidth(),
        placeholder = { Text(text = searchHint) },
        leadingIcon = {
          Icon(
            imageVector = Icons.Default.Search,
            contentDescription = null,
          )
        },
        singleLine = true,
      )
      Spacer(modifier = Modifier.height(8.dp))
    }
    content()
  }
}

/** A wrapping row of multi-select (or single-select) filter chips. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FilterChipFlow(items: List<FilterSheetItem>) {
  FlowRow(
    modifier = Modifier.fillMaxWidth(),
    horizontalArrangement = Arrangement.spacedBy(8.dp),
    verticalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    items.forEach { item ->
      FilterChip(
        selected = item.selected,
        onClick = item.onToggle,
        label = {
          Text(
            text =
              if (item.count != null) {
                "${item.label} (${toPersianNumber(item.count)})"
              } else {
                item.label
              },
          )
        },
      )
    }
  }
}

/** One removable active-filter chip (shown under the search bar). */
data class ActiveFilterChip(
  val key: String,
  val label: String,
  val onRemove: () -> Unit,
)

/** The row of removable chips for the currently applied filters. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ActiveFilterChips(
  chips: List<ActiveFilterChip>,
  modifier: Modifier = Modifier,
) {
  if (chips.isEmpty()) return
  FlowRow(
    modifier = modifier.fillMaxWidth(),
    horizontalArrangement = Arrangement.spacedBy(8.dp),
    verticalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    chips.forEach { chip ->
      InputChip(
        selected = false,
        onClick = chip.onRemove,
        label = { Text(text = chip.label) },
        trailingIcon = {
          Icon(
            imageVector = Icons.Default.Close,
            contentDescription = stringResource(R.string.action_cancel),
            modifier = Modifier.size(16.dp),
          )
        },
      )
    }
  }
}

/**
 * An icon button with a count badge (0 = no badge). 1.0.35b: unused
 * since the filter entry became the labeled [FilterButton] pill —
 * 1.0.63: the pill became a circular funnel button, still unused —
 * kept as a shared helper (the codebase keeps unused helpers, see
 * SearchAdvancedFiltersPanel). The caller's [icon] carries its own
 * contentDescription, e.g. `Icon(Icons.Default.Tune, ...)` — the
 * icon is the button's content, not a parameter.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BadgeIconButton(
  count: Int,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
  enabled: Boolean = true,
  icon: @Composable () -> Unit,
) {
  BadgedBox(
    badge = {
      if (count > 0) {
        Badge { Text(text = toPersianNumber(count)) }
      }
    },
    modifier = modifier,
  ) {
    IconButton(onClick = onClick, enabled = enabled) {
      Box(contentAlignment = Alignment.Center) { icon() }
    }
  }
}
