package com.example.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import coil.compose.AsyncImage
import com.example.domain.model.repairStoredPosterUrl

/**
 * fix251: poster loading placeholder chosen by Amin (red ring
 * sample) — dark manga-dot surface, a spinning red ring and the
 * crescent-moon app logo in the middle, instead of the old
 * white/blank image while a poster loads. Shown while loading,
 * when there is no URL, and after every candidate failed, so a
 * missing poster never falls back to a white card. Surface and
 * track colours come from the theme; only the ring and the
 * moon's red dot keep the brand red.
 */
@Composable
fun PosterLoadingPlaceholder(modifier: Modifier = Modifier) {
  val surface = MaterialTheme.colorScheme.surfaceContainerLow
  val dotColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)
  Box(
    modifier = modifier.background(surface),
    contentAlignment = Alignment.Center,
  ) {
    Canvas(modifier = Modifier.fillMaxSize()) {
      val step = 14.dp.toPx()
      var y = step / 2f
      while (y < size.height) {
        var x = step / 2f
        while (x < size.width) {
          drawCircle(color = dotColor, radius = 1.dp.toPx(), center = Offset(x, y))
          x += step
        }
        y += step
      }
    }
    BoxWithConstraints(contentAlignment = Alignment.Center) {
      val ringSize = min(44.dp, min(maxWidth, maxHeight) * 0.45f)
      CircularProgressIndicator(
        modifier = Modifier.size(ringSize),
        color = Color(0xFFE53935),
        trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
        strokeWidth = 3.dp,
      )
      Canvas(modifier = Modifier.size(ringSize * 0.52f)) {
        val radius = size.minDimension / 2f
        val center = Offset(size.width / 2f, size.height / 2f)
        drawCircle(color = Color(0xFFF5F0E6), radius = radius, center = center)
        // Offset cut-out turns the disc into the crescent logo.
        drawCircle(
          color = surface,
          radius = radius * 0.82f,
          center = Offset(center.x + radius * 0.42f, center.y - radius * 0.28f),
        )
        drawCircle(
          color = Color(0xFFE53935),
          radius = radius * 0.16f,
          center = Offset(center.x + radius * 0.55f, center.y - radius * 0.45f),
        )
      }
    }
  }
}

/**
 * fix230: sequential poster with cross-source fallback.
 * [candidates] are tried in order — each one repaired
 * ([repairStoredPosterUrl]), blanks/duplicates dropped —
 * and a load error (HTTP, decode, anything Coil reports)
 * advances to the next candidate instead of leaving a
 * black/placeholder card while another source's poster
 * for the same item was already known. The healthy path
 * is exactly one request: the next candidate is only
 * touched after a real error. [onAllFailed] fires once
 * when every candidate failed (or there were none), so
 * the caller can borrow a poster from another source.
 * fix251: until a candidate actually loads (and if none
 * does), [PosterLoadingPlaceholder] covers the card.
 */
@Composable
fun PosterImage(
  candidates: List<String?>,
  contentDescription: String?,
  modifier: Modifier = Modifier,
  contentScale: ContentScale = ContentScale.Crop,
  placeholder: Painter? = null,
  onAllFailed: (() -> Unit)? = null,
) {
  val urls =
    remember(candidates) {
      candidates
        .mapNotNull { repairStoredPosterUrl(it) }
        .filter { it.isNotBlank() }
        .distinct()
    }
  var index by remember(urls) { mutableIntStateOf(0) }
  var notified by remember(urls) { mutableStateOf(false) }

  fun notifyAllFailed() {
    if (!notified) {
      notified = true
      onAllFailed?.invoke()
    }
  }

  if (urls.isEmpty()) {
    LaunchedEffect(urls) { notifyAllFailed() }
    Box(modifier = modifier) {
      PosterLoadingPlaceholder(modifier = Modifier.fillMaxSize())
    }
    return
  }

  val currentIndex = index.coerceAtMost(urls.lastIndex)
  var loaded by remember(urls, currentIndex) { mutableStateOf(false) }
  Box(modifier = modifier) {
    AsyncImage(
      model = urls[currentIndex],
      contentDescription = contentDescription,
      contentScale = contentScale,
      placeholder = placeholder,
      error = placeholder,
      fallback = placeholder,
      onLoading = { loaded = false },
      onSuccess = { loaded = true },
      onError = {
        loaded = false
        // Guard on the captured index so a repeated error
        // callback for the same model cannot skip a candidate.
        if (index == currentIndex) {
          if (currentIndex < urls.lastIndex) {
            index = currentIndex + 1
          } else {
            notifyAllFailed()
          }
        }
      },
      modifier = Modifier.fillMaxSize(),
    )
    if (!loaded) {
      PosterLoadingPlaceholder(modifier = Modifier.fillMaxSize())
    }
  }
}
