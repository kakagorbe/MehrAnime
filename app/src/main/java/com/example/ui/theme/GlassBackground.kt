package com.example.ui.theme

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.example.domain.model.AppThemeMode
import dev.chrisbanes.haze.ExperimentalHazeApi
import dev.chrisbanes.haze.HazeInputScale
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeEffect

// 1.0.20 (Glass — true blur): the Aurora Glass background.
//
// The samples' Glass theme is a live blurred poster behind everything:
// the current poster, blurred 22px, saturated 1.5x, darkened to 0.75x,
// scaled 1.25x (so the blur's transparent edges stay off-screen), plus
// the exact 160-degree teal/navy/orange gradient overlay. Colours are
// NOT changed here: the fallback background is the theme's own
// colorScheme.background (Glass: #0D1526), and the glass surfaces keep
// their existing translucent tokens.
//
// Two different blur mechanisms, on purpose:
//  - The poster itself is blurred with the built-in Modifier.blur()
//    (a GPU RenderEffect): it blurs the image's OWN pixels, which is
//    exactly what a background image needs. No library needed.
//  - Glass cards / the pill nav blur WHATEVER IS BEHIND THEM (the
//    poster + scrolling content). Modifier.blur() cannot do that — it
//    only blurs a composable's own content — so those use Haze 1.5.4
//    (hazeSource on the NavHost in MainShell + hazeEffect here).
//    Haze 1.5.4 is the last stable Haze built against Compose 1.7
//    (Compose Multiplatform 1.7.3 / Jetpack Compose 1.7.8 / Kotlin
//    2.1.0); every later Haze needs Compose 1.8+ and would crash at
//    runtime on this project's Compose BOM 2024.09.00 (Compose 1.7.x).
//
// API behaviour (no local build exists to catch a runtime surprise,
// so this relies on the libraries' own documented behaviour):
//  - Modifier.blur() is a no-op below API 31 (RenderEffect). There the
//    poster still gets the saturate/brightness colour filter (works on
//    every API) under the gradient overlay, so the screen stays dim
//    and tinted, just sharp — the same graceful look as today.
//  - Haze's own default (HazeDefaults.blurEnabled()) enables the real
//    blur only where it is reliable: API 32+. API 31 is excluded by
//    Haze itself (known RenderNode invalidation issues) and API 24-30
//    get the fallback scrim. This code never forces blurEnabled=true,
//    so the library's own platform judgement applies. On those APIs
//    the cards keep exactly today's translucent fill.
//  - The accent is the FIXED Glass accent #6FF2C4 everywhere (the
//    samples page's prose says "accent follows the poster" but its CSS
//    uses the fixed accent) — no per-poster accent is computed here.
//
// Performance: neither blur re-runs every frame on static content.
// Modifier.blur() is a GPU effect applied once per bitmap. Haze
// captures its source into a GraphicsLayer once and only re-captures
// + re-blurs when the content behind an effect changes (e.g. while
// scrolling); the effects below use inputScale=Auto (Haze downscales
// the capture) and noiseFactor=0 (no grain pass). While a list scrolls
// the visible glass cards each cost one blur pass — if that ever
// janks on a low-end device, the fix is to drop glassBackdropBlur()
// from the per-row cards and keep it on the static panels/nav only.

/**
 * The Haze state shared by the Glass screens. Created once in MainShell
 * (the only place that can see both the screens and the bottom nav bar)
 * and provided for the whole shell; null when the theme is not Glass,
 * so [glassBackdropBlur] is a no-op anywhere else. Screens never create
 * their own state — one source (the NavHost content) feeds every effect.
 */
val LocalGlassHazeState: ProvidableCompositionLocal<HazeState?> =
  compositionLocalOf { null }

/** True only for the Glass theme (AppThemeMode.GLASS_LIGHT). */
@Composable
fun isGlassThemeActive(): Boolean =
  LocalMehrThemeMode.current == AppThemeMode.GLASS_LIGHT

/**
 * Full-screen Glass background. Draws the given poster blurred behind
 * [content], plus the sample's gradient overlay. In any other theme this
 * is a plain pass-through Box — no background, no image, no behaviour
 * change at all. Player and Settings never call this (per the samples:
 * no blurred background there).
 *
 * @param posterUrl the poster/backdrop to blur, or null for the plain
 *   Glass background colour (used while lists are still loading, when a
 *   screen is empty, or when the item has no image at all).
 */
@Composable
fun GlassBackground(
  posterUrl: String?,
  modifier: Modifier = Modifier,
  content: @Composable BoxScope.() -> Unit,
) {
  if (!isGlassThemeActive()) {
    Box(modifier = modifier) { content() }
    return
  }

  // CSS saturate(1.5) + brightness(.75) as one colour matrix, built once:
  // saturation first, then scale the RGB rows by 0.75, alpha untouched.
  // (Blur and per-pixel colour ops commute — both are linear — so doing
  // the colour work here and the blur in the modifier is the same as the
  // CSS filter order blur -> saturate -> brightness.)
  val posterColorFilter = remember {
    ColorFilter.colorMatrix(
      ColorMatrix().apply {
        setToSaturation(1.5f)
        for (row in 0..2) {
          values[row * 5] *= 0.75f
          values[row * 5 + 1] *= 0.75f
          values[row * 5 + 2] *= 0.75f
        }
      }
    )
  }

  // The fallback fill under everything: the theme's own background
  // (Glass: #0D1526), so a missing/slow poster never leaves a hole.
  Box(modifier = modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
    if (!posterUrl.isNullOrBlank()) {
      // fix258: this poster is blurred 22dp behind everything,
      // so decoding it at full-screen size (1080x2400 on a
      // typical phone) only burned memory + GPU/battery. Where
      // the blur actually runs (API 31+ RenderEffect) decode a
      // 360x640 copy instead — after a 22dp blur + 1.25x scale
      // it is visually the same, at ~1/9 the pixels. Below
      // API 31 the blur is a no-op and the poster shows sharp,
      // so those devices keep the full-size decode. The disk
      // cache is keyed by URL, so this never re-downloads a
      // poster the cards already fetched.
      val context = LocalContext.current
      val backgroundModel =
        remember(posterUrl) {
          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ImageRequest.Builder(context)
              .data(posterUrl)
              .size(width = 360, height = 640)
              .build()
          } else {
            posterUrl
          }
        }
      AsyncImage(
        model = backgroundModel,
        contentDescription = null,
        contentScale = ContentScale.Crop,
        colorFilter = posterColorFilter,
        // Blur first, then scale 1.25x: the scale pushes the blur's
        // faded edges off-screen. Below API 31 the blur is a no-op and
        // the (still colour-graded) poster simply shows sharp.
        modifier =
          Modifier.fillMaxSize()
            .blur(22.dp)
            .graphicsLayer {
              scaleX = 1.25f
              scaleY = 1.25f
            },
      )
    }
    // Exact sample overlay: linear-gradient(160deg,
    // rgba(64,224,208,.14), rgba(13,21,38,.35) 55%, rgba(255,140,90,.10)).
    // CSS 160deg points mostly down and slightly right: direction
    // (sin160, -cos160) = (0.342, 0.940). The gradient line runs through
    // the centre, spanning the box's projection onto that direction.
    Box(
      modifier =
        Modifier.fillMaxSize().drawBehind {
          val direction = Offset(0.342f, 0.940f)
          val span = size.width * direction.x + size.height * direction.y
          val half = span / 2f
          val center = Offset(size.width / 2f, size.height / 2f)
          drawRect(
            brush =
              Brush.linearGradient(
                0.0f to Color(0x2440E0D0),
                0.55f to Color(0x590D1526),
                1.0f to Color(0x1AFF8C5A),
                start = center - direction * half,
                end = center + direction * half,
              )
          )
        }
    )
    content()
  }
}

/**
 * Real backdrop blur for a Glass card / pill (Haze 1.5.4). Blurs whatever
 * is behind this composable — the blurred poster and the scrolling
 * content — instead of just painting a translucent fill. No-op in any
 * other theme, and no-op when no Haze state is provided (e.g. previews),
 * so call sites can use it unconditionally.
 *
 * The effect draws ONLY the blur: backgroundColor is transparent and
 * there is no tint, so the Surface's own colour (the existing
 * glassSurface token, white 9%) still provides the fill on top, exactly
 * as today. That is deliberate: if the blur is ever unavailable (old
 * API, no state), the card falls back to precisely today's look.
 *
 * @param blurRadius 10.dp for cards, 14.dp for the floating pill nav.
 * @param shape the card's shape; the blur is clipped to it (Haze draws
 *   in the node's rectangular bounds, so without this a rounded card
 *   would blur square corners). Pass the same shape the Surface uses.
 */
@OptIn(ExperimentalHazeApi::class)
@Composable
fun Modifier.glassBackdropBlur(
  blurRadius: Dp = 10.dp,
  shape: Shape? = null,
): Modifier {
  if (!isGlassThemeActive()) return this
  val hazeState = LocalGlassHazeState.current ?: return this
  val clipped = if (shape != null) this.clip(shape) else this
  return clipped.hazeEffect(state = hazeState) {
    // blurEnabled is intentionally left at Haze's own default: real blur
    // on API 32+, fallback scrim below (see the file header). Forcing it
    // on would re-enable the API 31 RenderNode bug Haze works around.
    this.blurRadius = blurRadius
    backgroundColor = Color.Transparent
    tints = emptyList()
    noiseFactor = 0f
    // Downscale the capture before blurring; Haze picks the scale from
    // the radius. Visually imperceptible at these radii, much cheaper.
    inputScale = HazeInputScale.Auto
  }
}
