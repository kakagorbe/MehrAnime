package com.example.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import coil.compose.AsyncImage
import com.example.domain.model.repairStoredPosterUrl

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
    AsyncImage(
      model = null,
      contentDescription = contentDescription,
      contentScale = contentScale,
      placeholder = placeholder,
      error = placeholder,
      fallback = placeholder,
      modifier = modifier,
    )
    return
  }

  val currentIndex = index.coerceAtMost(urls.lastIndex)
  AsyncImage(
    model = urls[currentIndex],
    contentDescription = contentDescription,
    contentScale = contentScale,
    placeholder = placeholder,
    error = placeholder,
    fallback = placeholder,
    onError = {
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
    modifier = modifier,
  )
}
