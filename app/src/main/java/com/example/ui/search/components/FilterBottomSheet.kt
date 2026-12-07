package com.example.ui.search.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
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
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.ui.home.components.toPersianNumber

/**
 * 1.0.80: the shared filter popup — back to the exact pre-1.0.79
 * shell Amin asked for («می‌خوام مثل قبل باشه دقیقاً»): the anchored
 * [DropdownMenu] popup hanging from the funnel [FilterButton],
 * 320dp wide, 28dp corners, scrollable middle capped at 420dp,
 * fixed header and footer. One shell for anime, hentai, sex-video
 * and comic search plus Browse, so every filter looks and sits
 * exactly where it did before.
 *
 * Why the 1.0.79 bottom-sheet shell went half off-screen on
 * Amin's phone: a Compose [androidx.compose.ui.window.Dialog]
 * window is wrap-content height and platform-centered — nothing
 * anchors it to the screen bottom. The sheet column capped at
 * 680dp, taller than the visible viewport on his phone, so the
 * centered window overflowed past the bottom edge and the footer
 * buttons were barely visible. [Modifier.fillMaxSize] plus
 * Alignment.BottomCenter only aligned inside that oversized
 * window, not inside the screen.
 *
 * The 1.0.79 behaviour stays, only the shell returns:
 * - [DropdownMenu]'s onDismissRequest is deliberately ignored, so
 *   an outside tap, back press, or the back press that closes the
 *   keyboard can no longer dismiss the popup or discard the
 *   draft. The X at the top-left corner (restored in 1.0.81 at
 *   Amin's request) is the deliberate cancel: it closes the popup
 *   and discards the draft, leaving the applied filters as they
 *   were. «پاکسازی فیلتر» (Reset) clears the draft and the popup
 *   stays open; «اعمال فیلتر» (Apply) copies the draft to the
 *   applied filters and closes.
 * - 1.0.81 glass look (Amin's sample 2, «شیشه‌ای»): translucent
 *   body with a soft theme-primary-to-dark gradient, a light
 *   translucent border and the same 28dp corners; the X sits in a
 *   light translucent circle; selected chips and Apply carry a
 *   primary-to-secondary gradient capsule; unselected chips and
 *   Reset are faint translucent-white capsules. Colours come from
 *   the active theme, so the glass form stays while every theme
 *   keeps its own hues. Geometry is unchanged.
 * - While the keyboard is open the scrollable middle shrinks
 *   below its 420dp cap so the footer stays above the keyboard;
 *   with the keyboard closed the geometry is exactly the old one.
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
 * Max height of the popup's scrollable middle — the pre-1.0.79
 * 420dp cap. The groups are collapsed triggers (about 48dp each
 * with spacing), so 420dp keeps even the six comic triggers in
 * view at once and still leaves room for an opened group's search
 * field + chips; longer option lists scroll inside the cap.
 * [Modifier.heightIn] only caps: shorter filter sets keep the
 * popup small.
 */
private val FILTER_POPUP_CONTENT_MAX_HEIGHT = 420.dp

/**
 * While the keyboard is open, this much vertical room (anchor
 * offset from the top of the screen + header + result count +
 * footer) is reserved outside the scrollable middle, so the
 * middle shrinks and the Reset / Apply footer stays above the
 * keyboard instead of hiding behind it.
 */
private const val FILTER_POPUP_KEYBOARD_RESERVE_DP = 300

/** Corner radius of the popup surface — 28dp (Material3
 * extraLarge), the same roundness the popup always used. */
private val FILTER_POPUP_CORNER_RADIUS = 28.dp

/**
 * 1.0.81: the glass accent gradient (selected chip / open trigger /
 * Apply) — built from the active theme's primary and secondary so
 * it harmonises with every theme (violet-to-magenta on the violet
 * theme, emerald-to-crimson on Blend, and so on).
 */
@Composable
internal fun filterGlassAccentBrush(): Brush =
  Brush.horizontalGradient(
    listOf(
      MaterialTheme.colorScheme.primary,
      MaterialTheme.colorScheme.secondary,
    )
  )

/**
 * The popup shell. [content] is the scrollable middle (trigger
 * groups). The caller composes this only while the popup is
 * open, inside the Box that anchors it to the filter button —
 * [DropdownMenu] positions it against that anchor exactly as
 * before 1.0.79. Dismiss requests are ignored; the exits are
 * [onClose] (the X — deliberate cancel, draft discarded) and
 * [onApply] (draft committed), where the caller removes the
 * popup. Header (title), the
 * current-result count and footer (Reset / Apply) stay fixed
 * outside the scroll area.
 */
@Composable
fun FilterPopup(
  title: String,
  onReset: () -> Unit,
  onApply: () -> Unit,
  onClose: () -> Unit,
  testTag: String = "filter_popup",
  // 1.0.75: honest current-result count (already-loaded results,
  // with a trailing + while more pages exist) — never a predicted
  // draft count, which the sources cannot know before Apply.
  resultCountText: String? = null,
  content: @Composable ColumnScope.() -> Unit,
) {
  // Read the IME inset here, in the caller's (activity) composition,
  // so the middle can shrink while the keyboard is open and the
  // footer stays above it. Keyboard closed = the exact old 420dp cap.
  val density = LocalDensity.current
  val imeBottomPx = WindowInsets.ime.getBottom(density)
  val screenHeightDp = LocalConfiguration.current.screenHeightDp
  val contentMaxHeight =
    if (imeBottomPx == 0) {
      FILTER_POPUP_CONTENT_MAX_HEIGHT
    } else {
      val imeHeightDp = with(density) { imeBottomPx.toDp().value }.toInt()
      (screenHeightDp - imeHeightDp - FILTER_POPUP_KEYBOARD_RESERVE_DP)
        .coerceIn(120, 420)
        .dp
    }
  DropdownMenu(
    expanded = true,
    // 1.0.80: deliberately ignored — an outside tap, back press, or
    // closing the keyboard must NOT dismiss the popup or discard
    // the draft. Only the X (deliberate cancel) and Apply close it.
    onDismissRequest = {},
    modifier =
      Modifier.width(320.dp)
        .background(
          brush =
            Brush.verticalGradient(
              listOf(
                MaterialTheme.colorScheme.primary.copy(alpha = 0.28f),
                Color.Black.copy(alpha = 0.85f),
              )
            ),
          shape = RoundedCornerShape(FILTER_POPUP_CORNER_RADIUS),
        )
        .testTag(testTag),
    shape = RoundedCornerShape(FILTER_POPUP_CORNER_RADIUS),
    containerColor = Color.Transparent,
    tonalElevation = 0.dp,
    shadowElevation = 8.dp,
    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.18f)),
  ) {
    Box(
      modifier =
        Modifier
          .fillMaxWidth()
          .heightIn(min = 48.dp)
          .padding(horizontal = 12.dp),
    ) {
      Text(
        text = title,
        style = MaterialTheme.typography.titleLarge,
        color = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.align(Alignment.Center),
      )
      // 1.0.81: the X is back at the top-left corner (physical
      // left — Alignment.CenterStart is absolute, not RTL-aware),
      // inside a light translucent circle. It is the deliberate
      // cancel: the caller closes the popup WITHOUT applying the
      // draft, so the previously applied filters stay.
      Surface(
        onClick = onClose,
        shape = CircleShape,
        color = Color.White.copy(alpha = 0.14f),
        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.18f)),
        modifier =
          Modifier.align(Alignment.CenterStart)
            .size(36.dp)
            .testTag("filter_popup_close"),
      ) {
        Box(contentAlignment = Alignment.Center) {
          Icon(
            imageVector = Icons.Filled.Close,
            contentDescription = stringResource(R.string.action_cancel),
            tint = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.size(18.dp),
          )
        }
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
          .heightIn(max = contentMaxHeight)
          .verticalScroll(rememberScrollState())
          .padding(horizontal = 16.dp),
    ) {
      content()
      Spacer(modifier = Modifier.height(8.dp))
    }
    HorizontalDivider(color = Color.White.copy(alpha = 0.12f))
    Row(
      modifier =
        Modifier
          .fillMaxWidth()
          .padding(horizontal = 16.dp, vertical = 12.dp),
      horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Surface(
        onClick = onReset,
        shape = RoundedCornerShape(100.dp),
        color = Color.White.copy(alpha = 0.08f),
        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.14f)),
        modifier = Modifier.weight(1f).heightIn(min = 48.dp),
      ) {
        Box(contentAlignment = Alignment.Center) {
          Text(
            text = stringResource(R.string.search_filter_reset),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurface,
          )
        }
      }
      Surface(
        onClick = onApply,
        shape = RoundedCornerShape(100.dp),
        color = Color.Transparent,
        modifier =
          Modifier.weight(1f)
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(100.dp))
            .background(filterGlassAccentBrush()),
      ) {
        Box(contentAlignment = Alignment.Center) {
          Text(
            text = stringResource(R.string.filter_apply),
            style = MaterialTheme.typography.labelLarge,
            color = Color.White,
          )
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
      // 1.0.81 glass chip: selected = theme gradient capsule,
      // unselected = faint translucent-white capsule. The checkbox
      // semantics FilterChip carried are kept explicitly.
      Surface(
        onClick = item.onToggle,
        shape = RoundedCornerShape(100.dp),
        color =
          if (item.selected) Color.Transparent
          else Color.White.copy(alpha = 0.08f),
        border =
          if (item.selected) null
          else BorderStroke(1.dp, Color.White.copy(alpha = 0.14f)),
        modifier =
          Modifier.semantics {
              role = Role.Checkbox
              selected = item.selected
            }
            .then(
              if (item.selected) {
                Modifier.clip(RoundedCornerShape(100.dp))
                  .background(filterGlassAccentBrush())
              } else {
                Modifier
              }
            ),
      ) {
        Text(
          text =
            if (item.count != null) {
              "${item.label} (${toPersianNumber(item.count)})"
            } else {
              item.label
            },
          style = MaterialTheme.typography.labelLarge,
          color =
            if (item.selected) Color.White
            else MaterialTheme.colorScheme.onSurface,
          modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
        )
      }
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
