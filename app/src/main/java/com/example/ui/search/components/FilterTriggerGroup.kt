package com.example.ui.search.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Sort
import androidx.compose.material.icons.rounded.AutoStories
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Explore
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.LocalOffer
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.ui.home.components.toPersianNumber
import com.example.ui.theme.LocalMehrColors

/** Icons for the shared filter triggers; one visual language everywhere. */
enum class FilterTriggerIcon {
  GENRE,
  COUNTRY,
  STATUS,
  YEAR,
  TYPE,
  LANGUAGE,
  SORT,
  SOURCE,
  EXCLUDED,
}

private val FilterTriggerIcon.imageVector: ImageVector
  get() =
    when (this) {
      FilterTriggerIcon.GENRE -> Icons.Rounded.LocalOffer
      FilterTriggerIcon.COUNTRY -> Icons.Rounded.Explore
      FilterTriggerIcon.STATUS -> Icons.Rounded.CheckCircle
      FilterTriggerIcon.YEAR -> Icons.Rounded.History
      FilterTriggerIcon.TYPE -> Icons.Rounded.AutoStories
      FilterTriggerIcon.LANGUAGE -> Icons.Rounded.Language
      FilterTriggerIcon.SORT -> Icons.AutoMirrored.Rounded.Sort
      FilterTriggerIcon.SOURCE -> Icons.Rounded.PlayArrow
      FilterTriggerIcon.EXCLUDED -> Icons.Rounded.Close
    }

/**
 * 1.0.75: one filter group as Amin's approved trigger design. The
 * trigger itself is a small content-width capsule (icon + name +
 * selected-count badge + arrow, in the same family as the details
 * genre trigger and the downloads selection capsule). Opening it
 * reveals a full-width search field on its own row below the
 * trigger, with the option chips under it; closing it hides both
 * again. The search field never shares the trigger's row, so a
 * long group title cannot squeeze it and typed text stays
 * readable. Typing filters the options
 * live against [FilterSheetItem.searchText], which callers fill
 * with the Persian label plus the English key/name wherever the
 * data carries both.
 *
 * This component owns only presentation state (open/closed and the
 * option-search text). Draft/applied selections stay in each
 * section's existing ViewModel/state, so anime, hentai, sex-video
 * and comic selections remain separate exactly as before.
 */
@Composable
fun FilterTriggerGroup(
  title: String,
  icon: FilterTriggerIcon,
  selectedCount: Int,
  items: List<FilterSheetItem>,
  stateKey: String,
  modifier: Modifier = Modifier,
  searchHint: String? = null,
  emptyText: String? = null,
  description: String? = null,
  externalQuery: String? = null,
  onExternalQueryChange: ((String) -> Unit)? = null,
  maxVisibleItems: Int = Int.MAX_VALUE,
  isLoading: Boolean = false,
  loadingText: String? = null,
  // fix209: optional select-all / clear row inside the
  // expanded group (channel filter). Null = no row, every
  // existing caller renders exactly as before.
  selectAllLabel: String? = null,
  clearAllLabel: String? = null,
  onSelectAll: (() -> Unit)? = null,
  onClearAll: (() -> Unit)? = null,
  selectAllEnabled: Boolean = true,
  clearAllEnabled: Boolean = true,
) {
  var expanded by rememberSaveable(stateKey) { mutableStateOf(false) }
  var localQuery by remember(stateKey) { mutableStateOf("") }
  val query = externalQuery ?: localQuery
  val visibleItems =
    remember(items, query, externalQuery, maxVisibleItems) {
      val filtered =
        if (externalQuery != null) {
          // Caller already searched a much larger vocabulary;
          // local filtering would hide alias matches.
          items
        } else {
          val tokens =
            normalizeFilterSearchText(query).split(' ')
              .filter { it.isNotBlank() }
          if (tokens.isEmpty()) {
            items
          } else {
            items.filter { item ->
              // fix205: short tokens must start a word, so
              // "ntr" no longer matches country/entry/etc.
              val words =
                normalizeFilterSearchText(item.searchText)
                  .split(' ')
                  .filter { it.isNotBlank() }
              tokens.all { token ->
                words.any { it.startsWith(token) } ||
                  (token.length >= 4 &&
                    words.any { token in it })
              }
            }
          }
        }
      filtered.take(maxVisibleItems.coerceAtLeast(0))
    }
  // fix203: no artificial chip cap — the full filtered list is
  // the data, rendering reveals it incrementally so a 23k-name
  // vocabulary never composes at once. Typing resets the
  // reveal; searching always reaches every option.
  var revealCount by remember(stateKey, query) {
    mutableStateOf(CHIP_REVEAL_PAGE)
  }
  val renderedItems = visibleItems.take(revealCount)
  val gold = LocalMehrColors.current.goldAccent

  Column(
    modifier = modifier.fillMaxWidth().padding(top = 10.dp),
    verticalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    Row(
      modifier = Modifier.fillMaxWidth(),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      // 1.0.81 glass trigger (Amin's sample 2): open = theme
      // gradient capsule; closed = faint translucent-white
      // capsule (the count badge still shows picks while closed).
      Surface(
        onClick = { expanded = !expanded },
        shape = RoundedCornerShape(100.dp),
        color =
          if (expanded) Color.Transparent
          else Color.White.copy(alpha = 0.08f),
        border =
          if (expanded) null
          else BorderStroke(1.dp, Color.White.copy(alpha = 0.14f)),
        modifier =
          Modifier.weight(1f, fill = false).testTag("filter_trigger_$stateKey")
            .then(
              if (expanded) {
                Modifier.clip(RoundedCornerShape(100.dp))
                  .background(filterGlassAccentBrush())
              } else {
                Modifier
              }
            ),
      ) {
        Row(
          modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          Icon(
            imageVector = icon.imageVector,
            contentDescription = null,
            tint = if (expanded) Color.White else gold,
            modifier = Modifier.size(16.dp),
          )
          Text(
            text = title,
            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
            color =
              if (expanded) Color.White
              else MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
          if (selectedCount > 0) {
            Surface(
              shape = CircleShape,
              color =
                if (expanded) Color.White.copy(alpha = 0.25f)
                else MaterialTheme.colorScheme.primary,
            ) {
              Text(
                text = toPersianNumber(selectedCount),
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                color =
                  if (expanded) Color.White
                  else MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
              )
            }
          }
          Icon(
            imageVector =
              if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
            contentDescription = null,
            tint =
              if (expanded) Color.White
              else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp),
          )
        }
      }
    }

    // Search field on its own full-width row under the trigger:
    // sharing the trigger row squeezed it next to long titles
    // (typed text became unreadable). Open = visible,
    // closed = hidden, exactly as before.
    AnimatedVisibility(
      visible = expanded,
      enter = expandVertically() + fadeIn(),
      exit = shrinkVertically() + fadeOut(),
    ) {
      Surface(
        shape = RoundedCornerShape(100.dp),
        color = Color.White.copy(alpha = 0.08f),
        border =
          BorderStroke(
            width = 1.dp,
            color = Color.White.copy(alpha = 0.14f),
          ),
        modifier = Modifier.fillMaxWidth(),
      ) {
        Row(
          modifier =
            Modifier.fillMaxWidth().heightIn(min = 38.dp)
              .padding(start = 10.dp, end = 2.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          Icon(
            imageVector = Icons.Rounded.Search,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(16.dp),
          )
          Box(
            modifier = Modifier.weight(1f),
            contentAlignment = Alignment.CenterStart,
          ) {
            if (query.isEmpty()) {
              Text(
                text =
                  searchHint
                    ?: stringResource(R.string.filter_option_search_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
              )
            }
            BasicTextField(
              value = query,
              onValueChange = { value ->
                if (onExternalQueryChange != null) {
                  onExternalQueryChange(value)
                } else {
                  localQuery = value
                }
              },
              singleLine = true,
              textStyle =
                MaterialTheme.typography.bodyMedium.copy(
                  color = MaterialTheme.colorScheme.onSurface
                ),
              cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
              keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
              modifier =
                Modifier.fillMaxWidth().testTag("filter_trigger_search_$stateKey"),
            )
          }
          if (query.isNotEmpty()) {
            IconButton(
              onClick = {
                if (onExternalQueryChange != null) {
                  onExternalQueryChange("")
                } else {
                  localQuery = ""
                }
              },
              modifier = Modifier.size(32.dp),
            ) {
              Icon(
                imageVector = Icons.Rounded.Close,
                contentDescription = stringResource(R.string.action_cancel),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp),
              )
            }
          }
        }
      }
    }

    AnimatedVisibility(
      visible = expanded,
      enter = expandVertically() + fadeIn(),
      exit = shrinkVertically() + fadeOut(),
    ) {
      Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (description != null) {
          Text(
            text = description,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
        // fix205: live search keeps a visible loading row
        // even over cached matches, so the sheet never looks
        // finished while sources are still answering.
        if (isLoading &&
          (visibleItems.isEmpty() || loadingText != null)
        ) {
          Text(
            text = loadingText
              ?: stringResource(R.string.filter_no_options_found),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(vertical = 4.dp),
          )
        }
        if (onSelectAll != null || onClearAll != null) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            if (onSelectAll != null && selectAllLabel != null) {
              Surface(
                onClick = {
                  if (selectAllEnabled) onSelectAll()
                },
                shape = RoundedCornerShape(100.dp),
                color = Color.White.copy(
                  alpha = if (selectAllEnabled) 0.08f else 0.03f
                ),
                border = BorderStroke(
                  1.dp,
                  Color.White.copy(
                    alpha = if (selectAllEnabled) 0.14f else 0.06f
                  ),
                ),
                modifier =
                  Modifier.testTag("filter_select_all_$stateKey"),
              ) {
                Text(
                  text = selectAllLabel,
                  style = MaterialTheme.typography.labelLarge,
                  color = MaterialTheme.colorScheme.onSurface
                    .copy(
                      alpha = if (selectAllEnabled) 1f else 0.4f
                    ),
                  modifier = Modifier.padding(
                    horizontal = 14.dp, vertical = 8.dp
                  ),
                )
              }
            }
            if (onClearAll != null && clearAllLabel != null) {
              Surface(
                onClick = {
                  if (clearAllEnabled) onClearAll()
                },
                shape = RoundedCornerShape(100.dp),
                color = Color.White.copy(
                  alpha = if (clearAllEnabled) 0.08f else 0.03f
                ),
                border = BorderStroke(
                  1.dp,
                  Color.White.copy(
                    alpha = if (clearAllEnabled) 0.14f else 0.06f
                  ),
                ),
                modifier =
                  Modifier.testTag("filter_clear_all_$stateKey"),
              ) {
                Text(
                  text = clearAllLabel,
                  style = MaterialTheme.typography.labelLarge,
                  color = MaterialTheme.colorScheme.onSurface
                    .copy(
                      alpha = if (clearAllEnabled) 1f else 0.4f
                    ),
                  modifier = Modifier.padding(
                    horizontal = 14.dp, vertical = 8.dp
                  ),
                )
              }
            }
          }
        }
        if (visibleItems.isEmpty() && !isLoading) {
          Text(
            text = emptyText ?: stringResource(R.string.filter_no_options_found),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(vertical = 4.dp),
          )
        } else if (visibleItems.isNotEmpty()) {
          FilterChipFlow(items = renderedItems)
          if (renderedItems.size < visibleItems.size) {
            Surface(
              onClick = { revealCount += CHIP_REVEAL_PAGE * 2 },
              shape = RoundedCornerShape(100.dp),
              color = Color.White.copy(alpha = 0.08f),
              border =
                BorderStroke(
                  1.dp,
                  Color.White.copy(alpha = 0.14f),
                ),
              modifier =
                Modifier.testTag("filter_show_more_$stateKey"),
            ) {
              Text(
                text =
                  stringResource(
                    R.string.filter_show_more_options,
                    toPersianNumber(
                      visibleItems.size - renderedItems.size
                    ),
                  ),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface,
                modifier =
                  Modifier.padding(
                    horizontal = 14.dp,
                    vertical = 8.dp,
                  ),
              )
            }
          }
        }
      }
    }
  }
}

/** Chips composed per reveal step (rendering only, no cap). */
private const val CHIP_REVEAL_PAGE = 90

/**
 * Search normalization for filter options: case-insensitive, Arabic
 * ي/ك fold to Persian ی/ک, ZWNJ and Arabic vowel marks drop out,
 * and slug separators become spaces — so «علمی تخیلی», «علمی‌تخیلی»
 * and an English key like `science_fiction` are all findable.
 */
private fun normalizeFilterSearchText(text: String): String {
  val builder = StringBuilder(text.length)
  for (char in text.lowercase()) {
    when {
      char == 'ي' -> builder.append('ی')
      char == 'ك' -> builder.append('ک')
      char.code == 0x200C -> Unit
      char.code in 0x064B..0x0652 -> Unit
      char == '_' || char == '-' -> builder.append(' ')
      else -> builder.append(char)
    }
  }
  return builder.toString().trim()
}
