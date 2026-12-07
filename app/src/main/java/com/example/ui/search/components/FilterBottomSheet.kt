package com.example.ui.search.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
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
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.R
import com.example.ui.home.components.toPersianNumber

/**
 * 1.0.79: the shared filter sheet — one filter UI for anime,
 * hentai, sex-video, comic search and Browse, closing ONLY via
 * the «اعمال فیلتر» (Apply) button, exactly as Amin asked after
 * the old popup kept eating his selections:
 *
 * - The 1.0.35b shell was an anchored DropdownMenu. Tapping
 *   outside, pressing back to close the keyboard, or the IME
 *   resizing the popup window all dismissed it, and dismissal
 *   discarded the draft — so multi-select looked broken: pick a
 *   genre, search for the next one, close the keyboard, and the
 *   sheet (and every pick in it) was gone.
 * - Now it is a bottom-anchored sheet in a [Dialog] with
 *   back-press and outside-tap dismissal disabled. There is no
 *   X/cancel and no swipe-to-close: «پاکسازی فیلتر» (Reset)
 *   clears the draft and the sheet stays open; Apply copies the
 *   draft to the applied filters and is the only way out, so a
 *   selection can never be silently discarded.
 * - [Modifier.imePadding] keeps the footer above the keyboard
 *   and the trigger-group middle scrolls inside its cap, so the
 *   options stay visible and reachable while typing in a
 *   group's search field.
 *
 * The group/chip helpers below ([FilterSheetGroup],
 * [FilterChipFlow], [ActiveFilterChips]) are unchanged and
 * shared by every screen.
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
 * 1.0.79: max height of the sheet. The groups are collapsed
 * triggers (about 48dp each with spacing), so 680dp shows every
 * trigger of even the six-group comic sheet plus an opened
 * group's search field and chips; longer option lists scroll
 * inside the cap and the sheet shrinks above the keyboard
 * instead of being dismissed by it. [Modifier.heightIn] only
 * caps: shorter filter sets keep the sheet small.
 */
private val FILTER_SHEET_MAX_HEIGHT = 680.dp

/** Corner radius of the sheet's top corners — 28dp (Material3
 * extraLarge), the same roundness the old popup used. */
private val FILTER_SHEET_CORNER_RADIUS = 28.dp

/**
 * The sheet shell. [content] is the scrollable middle (trigger
 * groups). The caller composes this only while the sheet is
 * open; the sheet itself never asks to close — [onApply] is the
 * single exit and the caller removes the sheet there. Header
 * (title), the current-result count and footer (Reset / Apply)
 * stay fixed outside the scroll area.
 */
@Composable
fun FilterPopup(
  title: String,
  onReset: () -> Unit,
  onApply: () -> Unit,
  testTag: String = "filter_popup",
  // 1.0.75: honest current-result count (already-loaded results,
  // with a trailing + while more pages exist) — never a predicted
  // draft count, which the sources cannot know before Apply.
  resultCountText: String? = null,
  content: @Composable ColumnScope.() -> Unit,
) {
  Dialog(
    // 1.0.79: back press (including the one that closes the
    // keyboard) and outside taps must NOT close the sheet or
    // discard the draft — Apply is the only exit.
    onDismissRequest = {},
    properties =
      DialogProperties(
        dismissOnBackPress = false,
        dismissOnClickOutside = false,
        usePlatformDefaultWidth = false,
        decorFitsSystemWindows = false,
      ),
  ) {
    Box(
      modifier = Modifier.fillMaxSize(),
      contentAlignment = Alignment.BottomCenter,
    ) {
      Surface(
        shape =
          RoundedCornerShape(
            topStart = FILTER_SHEET_CORNER_RADIUS,
            topEnd = FILTER_SHEET_CORNER_RADIUS,
          ),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth().widthIn(max = 640.dp).testTag(testTag),
      ) {
        Column(
          modifier =
            Modifier
              .fillMaxWidth()
              .heightIn(max = FILTER_SHEET_MAX_HEIGHT)
              .imePadding()
              .navigationBarsPadding(),
        ) {
          Text(
            text = title,
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 16.dp),
          )
          if (resultCountText != null) {
            Text(
              text = resultCountText,
              style = MaterialTheme.typography.labelMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 4.dp),
            )
          }
          Column(
            modifier =
              Modifier
                .fillMaxWidth()
                .weight(1f, fill = false)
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
