package com.example.ui.home.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.ui.components.MehrAnimeLogo
import com.example.ui.components.MehrAnimeLogoSize
import com.example.ui.theme.LocalMehrColors

@Composable
fun AmbientHomeTopBar(
  ambientColorHex: String?,
  dominantColor: Color? = null,
  // fix257: passed as State so HomeScreen never reads the scroll
  // fraction in composition; only this bar reads it.
  scrollFraction: State<Float>,
  // 1.0.44: 2-letter IP country code ("IR", "DE", …) from the 1.0.43
  // VPN detection — shown as a tiny flag. Null until the first
  // successful detection: the bar shows nothing, never a wrong flag.
  countryCode: String? = null,
  onSearchClick: () -> Unit,
  onSettingsClick: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val mehrColors = LocalMehrColors.current
  val fallbackAccent = MaterialTheme.colorScheme.primary
  val targetBleedColor =
    remember(ambientColorHex, dominantColor, fallbackAccent) {
      dominantColor ?: parseHexColorOrNull(ambientColorHex) ?: fallbackAccent
    }

  val animatedBleedColor by
    animateColorAsState(
      targetValue = targetBleedColor,
      animationSpec = tween(durationMillis = 650),
      label = "ambient_header_bleed",
    )

  val animatedScrollFraction by
    animateFloatAsState(
      targetValue = scrollFraction.value.coerceIn(0f, 1f),
      animationSpec = tween(durationMillis = 240),
      label = "ambient_header_scroll",
    )

  val barShape = RoundedCornerShape(22.dp)
  val bleedAlphaTop = 0.20f + (animatedScrollFraction * 0.24f)
  val borderAlpha = 0.28f + (animatedScrollFraction * 0.36f)
  val glassAlpha = 0.84f + (animatedScrollFraction * 0.12f)

  Box(
    modifier =
      modifier
        .fillMaxWidth()
        .padding(horizontal = 16.dp, vertical = 8.dp),
  ) {
    Surface(
      modifier =
        Modifier.fillMaxWidth()
          .heightIn(min = 58.dp)
          .clip(barShape)
          .border(
            width = 1.dp,
            brush =
              Brush.horizontalGradient(
                colors =
                  listOf(
                    animatedBleedColor.copy(alpha = borderAlpha),
                    mehrColors.glassBorder.copy(alpha = 0.45f),
                    animatedBleedColor.copy(alpha = borderAlpha * 0.85f),
                  )
              ),
            shape = barShape,
          ),
      shape = barShape,
      color = mehrColors.glassSurface.copy(alpha = glassAlpha),
      tonalElevation = 4.dp,
    ) {
      Box(
        modifier =
          Modifier.fillMaxWidth()
            .background(
              Brush.verticalGradient(
                colors =
                  listOf(
                    animatedBleedColor.copy(alpha = bleedAlphaTop),
                    animatedBleedColor.copy(alpha = 0.06f + animatedScrollFraction * 0.08f),
                    Color.Transparent,
                  )
              )
            )
            .padding(horizontal = 6.dp, vertical = 4.dp),
      ) {
        // Right side in RTL (Start): Settings + tiny IP-country flag.
        // 1.0.2: the History icon was removed — it opened exactly the same
        // Library > History tab as the bottom Library tab, so it was a
        // duplicate button. History is still reachable from the Library tab.
        // The flag sits at the far edge, well away from the centered
        // logo. Its 28.dp slot is always reserved so the bar never
        // shifts when the flag appears; unknown country → empty slot.
        Row(
          modifier = Modifier.align(Alignment.CenterStart),
          horizontalArrangement = Arrangement.spacedBy(8.dp),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          IconButton(
            onClick = onSettingsClick,
            modifier = Modifier.minimumInteractiveComponentSize().testTag("top_bar_settings"),
          ) {
            Icon(
              imageVector = Icons.Outlined.Settings,
              contentDescription = stringResource(R.string.cd_settings),
              tint = MaterialTheme.colorScheme.onSurface,
            )
          }
          Box(
            modifier = Modifier.width(28.dp),
            contentAlignment = Alignment.Center,
          ) {
            countryCodeToFlagEmoji(countryCode)?.let { flag ->
              Text(
                text = flag,
                fontSize = 16.sp,
                modifier = Modifier.testTag("top_bar_country_flag"),
              )
            }
          }
        }

        // Exact mathematical center: Brand crest + wordmark
        MehrAnimeLogo(
          size = MehrAnimeLogoSize.SMALL,
          showWordmark = true,
          modifier = Modifier.align(Alignment.Center),
        )

        // Left side in RTL (End): Search icon
        IconButton(
          onClick = onSearchClick,
          modifier =
            Modifier.align(Alignment.CenterEnd)
              .minimumInteractiveComponentSize()
              .testTag("top_bar_search"),
        ) {
          Icon(
            imageVector = Icons.Rounded.Search,
            contentDescription = stringResource(R.string.cd_search),
            tint = MaterialTheme.colorScheme.onSurface,
          )
        }
      }
    }
  }
}

/**
 * 1.0.44: maps a 2-letter ISO country code to its flag emoji
 * (regional-indicator pair, U+1F1E6 + letter). Returns null for
 * anything that is not exactly two ASCII letters — the caller then
 * shows nothing, never a wrong flag. Android renders these as
 * colour flags via Noto Color Emoji (stock Android, flags supported
 * since Android 4.4); on a device whose font lacks the flag glyph
 * the two letters show instead, which is still the correct
 * country code.
 */
private fun countryCodeToFlagEmoji(countryCode: String?): String? {
  if (countryCode == null) return null
  val code = countryCode.trim().uppercase()
  if (code.length != 2 || !code.all { it in 'A'..'Z' }) return null
  return buildString {
    code.forEach { letter -> appendCodePoint(0x1F1E6 + (letter - 'A')) }
  }
}
