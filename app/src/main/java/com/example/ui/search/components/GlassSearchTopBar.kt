package com.example.ui.search.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ViewList
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.ui.home.components.neonEdgeGlow
import com.example.ui.home.components.rememberNeonPulseAlpha
import com.example.ui.search.SearchViewMode
import com.example.ui.theme.CutCornerShape
import com.example.ui.theme.LocalMehrColors
import com.example.ui.theme.glassBackdropBlur
import com.example.ui.theme.isNeonTheme

@Composable
fun GlassSearchTopBar(
  query: String,
  viewMode: SearchViewMode,
  onQueryChange: (String) -> Unit,
  onClearClick: () -> Unit,
  onBackClick: () -> Unit,
  onToggleViewMode: () -> Unit,
  modifier: Modifier = Modifier,
  activeFilterCount: Int = 0,
  // 1.0.35b: the 🎛️ فیلتر pill opens the filter popup (sample 3 as
  // a popup, picked by the user) instead of the 1.0.23 bottom
  // sheet. The popup is anchored to the pill's Box, the same
  // DropdownMenu pattern as the 1.0.19 download menu. The old
  // inline-panel toggle (isFiltersExpanded / onToggleFilters) is
  // gone with the panel, and the Tune icon button is gone with the
  // sheet. The caller (SearchScreen) passes the popup's groups as
  // [filterPopupContent]; null means no popup (button hidden with
  // [onOpenFilterPopup] == null).
  onOpenFilterPopup: (() -> Unit)? = null,
  isFilterPopupOpen: Boolean = false,
  onFilterPopupDismiss: () -> Unit = {},
  onFilterPopupReset: () -> Unit = {},
  onFilterPopupApply: () -> Unit = {},
  filterPopupTitle: String = "",
  filterPopupResultCountText: String? = null,
  filterPopupContent: (@Composable ColumnScope.() -> Unit)? = null,
) {
  val mehrColors = LocalMehrColors.current
  val keyboardController = LocalSoftwareKeyboardController.current
  var isFocused by remember { mutableStateOf(false) }
  val pulseAlpha = rememberNeonPulseAlpha(minAlpha = 0.45f, maxAlpha = 0.90f)
  // 1.0.20 (Neon): the search bar takes the 10px chamfer. The focus
  // glow below takes the same shape automatically. Other themes keep
  // the pill.
  val pillShape =
    if (isNeonTheme()) CutCornerShape(10.dp)
    else RoundedCornerShape(100.dp)

  Row(
    modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
    horizontalArrangement = Arrangement.spacedBy(10.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Surface(
      shape = CircleShape,
      color = mehrColors.glassSurface,
      border = BorderStroke(1.dp, mehrColors.glassBorder.copy(alpha = 0.45f)),
    ) {
      IconButton(
        onClick = onBackClick,
        modifier = Modifier.minimumInteractiveComponentSize().testTag("search_back_button"),
      ) {
        Icon(
          imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
          contentDescription = stringResource(R.string.cd_back),
          tint = MaterialTheme.colorScheme.onSurface,
        )
      }
    }

    // 100dp Pill Glassmorphic Search Field
    Surface(
      modifier =
        Modifier.weight(1f)
          .heightIn(min = 52.dp)
          // 1.0.20 (Glass): real 10dp backdrop blur, before the focus
          // glow so the glow stays on top. No-op in other themes.
          .glassBackdropBlur(shape = pillShape)
          .then(
            if (isFocused) {
              Modifier.neonEdgeGlow(
                shape = pillShape,
                enabled = true,
                accentColor = MaterialTheme.colorScheme.primary,
                pulseAlpha = pulseAlpha,
                borderWidth = 1.dp,
              )
            } else {
              Modifier
            }
          ),
      shape = pillShape,
      color = mehrColors.glassSurface,
      border =
        if (isFocused) null
        else BorderStroke(1.dp, mehrColors.glassBorder.copy(alpha = 0.45f)),
      tonalElevation = 4.dp,
    ) {
      Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Icon(
          imageVector = Icons.Rounded.Search,
          contentDescription = null,
          tint =
            if (isFocused) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.size(20.dp),
        )

        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
          if (query.isEmpty()) {
            Text(
              text = stringResource(R.string.search_placeholder),
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
          }
          BasicTextField(
            value = query,
            onValueChange = onQueryChange,
            singleLine = true,
            textStyle =
              MaterialTheme.typography.bodyLarge.copy(
                color = MaterialTheme.colorScheme.onSurface
              ),
            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { keyboardController?.hide() }),
            modifier =
              Modifier.fillMaxWidth()
                .onFocusChanged { isFocused = it.isFocused }
                .testTag("search_input_field"),
          )
        }

        AnimatedVisibility(
          visible = query.isNotEmpty(),
          enter = fadeIn(),
          exit = fadeOut(),
        ) {
          IconButton(
            onClick = onClearClick,
            modifier = Modifier.minimumInteractiveComponentSize().testTag("search_clear_button"),
          ) {
            Icon(
              imageVector = Icons.Rounded.Close,
              contentDescription = stringResource(R.string.cd_clear_search),
              tint = MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier.size(18.dp),
            )
          }
        }
      }
    }

    if (onOpenFilterPopup != null) {
      // 1.0.35b: the Box is the popup's anchor — the DropdownMenu
      // positions itself against it, exactly like the 1.0.19
      // download menu's anchor Box.
      Box {
        FilterButton(
          count = activeFilterCount,
          onClick = onOpenFilterPopup,
          modifier = Modifier.testTag("search_filters_toggle"),
        )
        if (isFilterPopupOpen && filterPopupContent != null) {
          FilterPopup(
            title = filterPopupTitle,
            onDismiss = onFilterPopupDismiss,
            onReset = onFilterPopupReset,
            onApply = onFilterPopupApply,
            testTag = "search_filter_popup",
            resultCountText = filterPopupResultCountText,
          ) {
            filterPopupContent()
          }
        }
      }
    }

    Surface(
      shape = CircleShape,
      color = mehrColors.glassSurface,
      border = BorderStroke(1.dp, mehrColors.glassBorder.copy(alpha = 0.45f)),
    ) {
      IconButton(
        onClick = onToggleViewMode,
        modifier = Modifier.minimumInteractiveComponentSize().testTag("search_view_mode_toggle"),
      ) {
        Icon(
          imageVector =
            if (viewMode == SearchViewMode.GRID) Icons.AutoMirrored.Rounded.ViewList
            else Icons.Rounded.GridView,
          contentDescription = stringResource(R.string.cd_toggle_view_mode),
          tint = MaterialTheme.colorScheme.primary,
        )
      }
    }
  }
}
