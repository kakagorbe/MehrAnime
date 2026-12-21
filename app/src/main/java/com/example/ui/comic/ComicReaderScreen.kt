package com.example.ui.comic

import android.app.Activity
import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.FormatListBulleted
import androidx.compose.material.icons.rounded.AutoStories
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.example.R
import com.example.data.remote.common.NetworkFailure
import com.example.domain.model.ComicChapterContent
import com.example.domain.model.ComicDownloadItem
import com.example.domain.model.ComicPageImage
import com.example.ui.components.MehrLottieLoadingBadge
import com.example.ui.home.components.rememberPosterPlaceholderPainter
import com.example.ui.home.components.toPersianNumber
import com.example.ui.theme.LocalMehrColors
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * 1.0.71: the comic reader — Amin's approved combined sample.
 * Core is the vertical webtoon scroll; the professional layer on
 * top: page thumbnail strip with jump + live highlight, settings
 * sheet (brightness / vertical-or-page-flip / background / display
 * mode / reading direction / page spacing), chapter list, progress
 * bar and the end-of-chapter card. Tap toggles the chrome;
 * double-tap zooms a page. Settings persist across chapters.
 */
private enum class ReaderMode { VERTICAL, PAGER }
private enum class ReaderBackground { BLACK, DARK_GRAY, WHITE, SEPIA }
private enum class ReaderDisplay { FIT_WIDTH, FIT_SCREEN, ORIGINAL }
private enum class ReaderDirection { LTR, RTL }

private data class ReaderSettings(
  val brightness: Float = 1f,
  val mode: ReaderMode = ReaderMode.VERTICAL,
  val background: ReaderBackground = ReaderBackground.BLACK,
  val display: ReaderDisplay = ReaderDisplay.FIT_WIDTH,
  val direction: ReaderDirection = ReaderDirection.LTR,
  val spacingDp: Float = 0f,
)

private fun loadReaderSettings(context: Context): ReaderSettings {
  val prefs = context.getSharedPreferences("comic_reader", Context.MODE_PRIVATE)
  fun <T : Enum<T>> enumValue(name: String, values: Array<T>, fallback: T): T =
    values.firstOrNull { it.name == prefs.getString(name, fallback.name) } ?: fallback
  return ReaderSettings(
    brightness = prefs.getFloat("brightness", 1f).coerceIn(0.1f, 1f),
    mode = enumValue("mode", ReaderMode.entries.toTypedArray(), ReaderMode.VERTICAL),
    background =
      enumValue("background", ReaderBackground.entries.toTypedArray(), ReaderBackground.BLACK),
    display =
      enumValue("display", ReaderDisplay.entries.toTypedArray(), ReaderDisplay.FIT_WIDTH),
    direction =
      enumValue("direction", ReaderDirection.entries.toTypedArray(), ReaderDirection.LTR),
    spacingDp = prefs.getFloat("spacing", 0f).coerceIn(0f, 32f),
  )
}

private fun saveReaderSettings(context: Context, settings: ReaderSettings) {
  context.getSharedPreferences("comic_reader", Context.MODE_PRIVATE).edit()
    .putFloat("brightness", settings.brightness)
    .putString("mode", settings.mode.name)
    .putString("background", settings.background.name)
    .putString("display", settings.display.name)
    .putString("direction", settings.direction.name)
    .putFloat("spacing", settings.spacingDp)
    .apply()
}

private fun ReaderBackground.color(): Color =
  when (this) {
    ReaderBackground.BLACK -> Color.Black
    ReaderBackground.DARK_GRAY -> Color(0xFF1A1A1A)
    ReaderBackground.WHITE -> Color.White
    ReaderBackground.SEPIA -> Color(0xFFF3E5C8)
  }

@Composable
fun ComicReaderScreen(
  viewModel: ComicReaderViewModel,
  onBackClick: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val uiState by viewModel.uiState.collectAsStateWithLifecycle()
  val context = LocalContext.current
  var settings by remember { mutableStateOf(loadReaderSettings(context)) }
  var chromeVisible by remember { mutableStateOf(true) }
  var settingsOpen by remember { mutableStateOf(false) }
  var chaptersOpen by remember { mutableStateOf(false) }
  var thumbnailsVisible by remember { mutableStateOf(false) }
  var currentPage by remember { mutableIntStateOf(uiState.initialPage) }

  fun updateSettings(next: ReaderSettings) {
    settings = next
    saveReaderSettings(context, next)
  }

  // Window brightness override while reading; restored on exit.
  DisposableEffect(settings.brightness) {
    val activity = context as? Activity
    val window = activity?.window
    val original = window?.attributes?.screenBrightness
    if (window != null) {
      val attrs = window.attributes
      attrs.screenBrightness = settings.brightness
      window.attributes = attrs
    }
    onDispose {
      if (window != null && original != null) {
        val attrs = window.attributes
        attrs.screenBrightness = original
        window.attributes = attrs
      }
    }
  }

  val content = uiState.content
  LaunchedEffect(content?.chapter?.id) {
    currentPage = uiState.initialPage
  }
  LaunchedEffect(currentPage, content?.chapter?.id) {
    if (content != null) viewModel.onPageChanged(currentPage)
  }

  Box(
    modifier =
      modifier.fillMaxSize().background(settings.background.color())
        .testTag("comic_reader"),
  ) {
    when {
      uiState.isLoading && content == null -> {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
          MehrLottieLoadingBadge()
        }
      }
      content == null -> {
        Column(
          modifier =
            Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 24.dp),
          horizontalAlignment = Alignment.CenterHorizontally,
          verticalArrangement = Arrangement.Center,
        ) {
          Surface(
            shape = RoundedCornerShape(100.dp),
            color = LocalMehrColors.current.goldAccent.copy(alpha = 0.12f),
            border =
              BorderStroke(
                width = 1.dp,
                color = LocalMehrColors.current.goldAccent.copy(alpha = 0.5f),
              ),
          ) {
            Text(
              text =
                stringResource(
                  if (uiState.isNotFound) R.string.err_not_found
                  else R.string.adults_vpn_message
                ),
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onBackground,
              modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
            )
          }
          Spacer(modifier = Modifier.height(16.dp))
          Button(onClick = viewModel::retry) {
            Text(text = stringResource(R.string.action_retry))
          }
        }
      }
      else -> {
        ReaderPages(
          content = content,
          settings = settings,
          initialPage = uiState.initialPage,
          currentPage = currentPage,
          onPageChanged = { currentPage = it },
          onToggleChrome = { chromeVisible = !chromeVisible },
          onNextChapter = {
            content.nextChapterId?.let { viewModel.openChapter(it, 0) }
          },
          onBackClick = onBackClick,
        )
      }
    }

    // fix267: chapter-switch failure banner over the current
    // chapter, message by failure kind, with retry.
    if (content != null && uiState.chapterError != null) {
      Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        modifier = Modifier.align(Alignment.BottomCenter)
          .padding(horizontal = 16.dp, vertical = 72.dp)
          .testTag("comic_chapter_error"),
      ) {
        Row(
          modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
          Text(
            text = stringResource(
              when (uiState.chapterError) {
                is NetworkFailure.NotFound -> R.string.err_not_found
                is NetworkFailure.Timeout -> R.string.err_timeout
                is NetworkFailure.NoInternet -> R.string.err_no_internet
                is NetworkFailure.RateLimited -> R.string.err_rate_limited
                else -> R.string.comic_reader_chapter_failed
              },
            ),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onErrorContainer,
            modifier = Modifier.weight(1f),
          )
          Button(onClick = viewModel::retry) {
            Text(text = stringResource(R.string.action_retry))
          }
        }
      }
    }

    if (content != null && content.pages.isNotEmpty()) {
      LinearProgressIndicator(
        progress = { (currentPage + 1).toFloat() / content.pages.size.toFloat() },
        modifier =
          Modifier.fillMaxWidth().align(Alignment.TopCenter)
            .statusBarsPadding().height(3.dp),
      )
    }

    AnimatedVisibility(
      visible = chromeVisible && content != null,
      enter = fadeIn(),
      exit = fadeOut(),
      modifier = Modifier.align(Alignment.TopCenter),
    ) {
      ReaderTopBar(
        title = uiState.details?.summary?.title.orEmpty(),
        chapterTitle = content?.chapter?.title.orEmpty(),
        // fix220: offline badge + current chapter download state.
        isOfflineChapter = uiState.isOfflineChapter,
        downloadItem =
          content?.chapter?.id?.let { uiState.downloadsByChapter[it] },
        onDownloadClick = viewModel::downloadCurrentChapter,
        onPauseDownload = viewModel::pauseCurrentChapterDownload,
        onResumeDownload = viewModel::resumeCurrentChapterDownload,
        onBackClick = onBackClick,
        onChaptersClick = { chaptersOpen = true },
        onSettingsClick = { settingsOpen = true },
      )
    }

    AnimatedVisibility(
      visible = chromeVisible && content != null,
      enter = fadeIn(),
      exit = fadeOut(),
      modifier = Modifier.align(Alignment.BottomCenter),
    ) {
      Column {
        if (thumbnailsVisible && content != null) {
          ReaderThumbnailStrip(
            content = content,
            currentPage = currentPage,
            onJump = { page -> currentPage = page },
          )
        }
        ReaderBottomBar(
          currentPage = currentPage,
          pageCount = content?.pages?.size ?: 0,
          hasPreviousChapter = content?.previousChapterId != null,
          hasNextChapter = content?.nextChapterId != null,
          thumbnailsVisible = thumbnailsVisible,
          onPageSelected = { currentPage = it },
          onPreviousChapter = {
            content?.previousChapterId?.let { viewModel.openChapter(it, 0) }
          },
          onNextChapter = {
            content?.nextChapterId?.let { viewModel.openChapter(it, 0) }
          },
          onToggleThumbnails = { thumbnailsVisible = !thumbnailsVisible },
        )
      }
    }
  }

  if (settingsOpen) {
    ReaderSettingsSheet(
      settings = settings,
      onSettingsChange = ::updateSettings,
      onDismiss = { settingsOpen = false },
    )
  }
  if (chaptersOpen) {
    ReaderChaptersSheet(
      chapters = uiState.details?.chapters.orEmpty(),
      currentChapterId = content?.chapter?.id,
      onSelectChapter = { chapterId ->
        chaptersOpen = false
        viewModel.openChapter(chapterId, 0)
      },
      onDismiss = { chaptersOpen = false },
    )
  }
}

@Composable
private fun ReaderPages(
  content: ComicChapterContent,
  settings: ReaderSettings,
  initialPage: Int,
  currentPage: Int,
  onPageChanged: (Int) -> Unit,
  onToggleChrome: () -> Unit,
  onNextChapter: () -> Unit,
  onBackClick: () -> Unit,
) {
  when (settings.mode) {
    ReaderMode.VERTICAL -> {
      val listState =
        rememberLazyListState(
          initialFirstVisibleItemIndex =
            initialPage.coerceIn(0, (content.pages.size - 1).coerceAtLeast(0))
        )
      LaunchedEffect(listState, content.chapter.id) {
        snapshotFlow { listState.firstVisibleItemIndex }
          .distinctUntilChanged()
          .collect { index ->
            if (index in content.pages.indices) onPageChanged(index)
          }
      }
      // External jumps (thumbnail strip / progress slider).
      LaunchedEffect(currentPage) {
        if (
          currentPage in content.pages.indices &&
            listState.firstVisibleItemIndex != currentPage &&
            !listState.isScrollInProgress
        ) {
          listState.scrollToItem(currentPage)
        }
      }
      LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize().testTag("comic_reader_vertical"),
        verticalArrangement = Arrangement.spacedBy(settings.spacingDp.dp),
      ) {
        itemsIndexed(
          items = content.pages,
          key = { _, page -> "reader_page_${page.index}" },
        ) { _, page ->
          ReaderPageImage(
            page = page,
            settings = settings,
            onTap = { _, _ -> onToggleChrome() },
          )
        }
        item(key = "reader_end_card") {
          ReaderEndCard(
            hasNextChapter = content.nextChapterId != null,
            onNextChapter = onNextChapter,
            onBackClick = onBackClick,
          )
        }
      }
    }
    ReaderMode.PAGER -> {
      val pagerState =
        rememberPagerState(
          initialPage =
            initialPage.coerceIn(0, (content.pages.size - 1).coerceAtLeast(0)),
          pageCount = { content.pages.size + 1 },
        )
      val scope = rememberCoroutineScope()
      LaunchedEffect(pagerState.currentPage) {
        if (pagerState.currentPage in content.pages.indices) {
          onPageChanged(pagerState.currentPage)
        }
      }
      LaunchedEffect(currentPage) {
        if (
          currentPage in content.pages.indices &&
            pagerState.currentPage != currentPage &&
            !pagerState.isScrollInProgress
        ) {
          pagerState.scrollToPage(currentPage)
        }
      }
      HorizontalPager(
        state = pagerState,
        reverseLayout = settings.direction == ReaderDirection.RTL,
        pageSpacing = settings.spacingDp.dp,
        modifier = Modifier.fillMaxSize().testTag("comic_reader_pager"),
      ) { pageIndex ->
        if (pageIndex >= content.pages.size) {
          ReaderEndCard(
            hasNextChapter = content.nextChapterId != null,
            onNextChapter = onNextChapter,
            onBackClick = onBackClick,
            modifier = Modifier.fillMaxSize(),
          )
        } else {
          ReaderPageImage(
            page = content.pages[pageIndex],
            settings = settings,
            pager = true,
            onTap = { offset, width ->
              val fraction = if (width > 0) offset.x / width else 0.5f
              val forwardZone =
                if (settings.direction == ReaderDirection.RTL) {
                  fraction < 0.33f
                } else {
                  fraction > 0.67f
                }
              val backwardZone =
                if (settings.direction == ReaderDirection.RTL) {
                  fraction > 0.67f
                } else {
                  fraction < 0.33f
                }
              when {
                forwardZone ->
                  scope.launch {
                    pagerState.animateScrollToPage(
                      (pagerState.currentPage + 1)
                        .coerceAtMost(content.pages.size)
                    )
                  }
                backwardZone ->
                  scope.launch {
                    pagerState.animateScrollToPage(
                      (pagerState.currentPage - 1).coerceAtLeast(0)
                    )
                  }
                else -> onToggleChrome()
              }
            },
          )
        }
      }
    }
  }
}

@Composable
private fun ReaderPageImage(
  page: ComicPageImage,
  settings: ReaderSettings,
  onTap: (Offset, Int) -> Unit,
  pager: Boolean = false,
) {
  var scale by remember(page.index) { mutableFloatStateOf(1f) }
  var offset by remember(page.index) { mutableStateOf(Offset.Zero) }
  val placeholder = rememberPosterPlaceholderPainter()
  val context = LocalContext.current
  // 1.0.77: most sources do not report page dimensions, so the
  // old fixed 2:3 box made tall webtoon strips overflow onto the
  // next page (and hid the page spacing under the overlap). The
  // real aspect is learned from the loaded image; until then the
  // reported dimensions or 2:3 reserve space, and the box clips
  // its content so a page can never paint over its neighbour.
  var loadedAspect by remember(page.imageUrl) { mutableStateOf<Float?>(null) }
  val aspect =
    loadedAspect
      ?: if (page.width != null && page.height != null && page.width > 0) {
        page.width.toFloat() / page.height.toFloat()
      } else {
        2f / 3f
      }
  // Bound the decode size so a very tall strip cannot allocate a
  // screen-width bitmap thousands of pixels high; Coil keeps the
  // aspect inside these bounds and the draw scales it back up.
  // fix230: full image first; the same page's thumbnail
  // only after the full image failed — a broken page CDN
  // no longer leaves a placeholder hole in the chapter.
  val pageCandidates =
    remember(page.imageUrl, page.thumbnailUrl) {
      // fix267: alternate-extension fallbacks (hentaiera webp
      // vs jpg) after the real URLs, before giving up.
      fun extVariants(url: String?): List<String> {
        val clean = url?.takeIf { it.isNotBlank() } ?: return emptyList()
        if ("hentaiera" !in clean) return listOf(clean)
        val base = clean.substringBefore("?")
        val query = clean.substringAfter("?", "")
        val stem = base.substringBeforeLast(".")
        return listOf(clean) + listOf("webp", "jpg", "png")
          .map { ext ->
            stem + "." + ext + if (query.isBlank()) "" else "?$query"
          }
      }
      (extVariants(page.imageUrl) + extVariants(page.thumbnailUrl))
        .distinct()
    }
  var candidateIndex by remember(page.imageUrl, page.thumbnailUrl) {
    mutableStateOf(0)
  }
  var pageFailed by remember(page.imageUrl, page.thumbnailUrl) {
    mutableStateOf(false)
  }
  var retryNonce by remember(page.imageUrl, page.thumbnailUrl) {
    mutableStateOf(0)
  }
  val currentPageUrl =
    pageCandidates.getOrNull(candidateIndex) ?: page.imageUrl
  val onPageError: (coil.compose.AsyncImagePainter.State.Error) -> Unit =
    {
      if (candidateIndex < pageCandidates.lastIndex) {
        candidateIndex += 1
      } else {
        // fix267: a broken page is visible, with retry —
        // never a silent placeholder hole.
        pageFailed = true
      }
    }
  val request =
    remember(currentPageUrl, retryNonce) {
      ImageRequest.Builder(context)
        .data(currentPageUrl)
        .size(1440, 8192)
        .build()
    }
  val onLoaded: (coil.compose.AsyncImagePainter.State.Success) -> Unit = { state ->
    val drawable = state.result.drawable
    if (drawable.intrinsicWidth > 0 && drawable.intrinsicHeight > 0) {
      loadedAspect =
        drawable.intrinsicWidth.toFloat() / drawable.intrinsicHeight.toFloat()
    }
  }
  Box(
    modifier =
      Modifier.fillMaxWidth()
        .then(
          when {
            // A tall strip cannot keep its true aspect inside one
            // pager page; fit the whole page on screen instead.
            pager -> Modifier.fillMaxHeight()
            settings.display == ReaderDisplay.FIT_WIDTH ->
              Modifier.aspectRatio(aspect)
            settings.display == ReaderDisplay.FIT_SCREEN ->
              Modifier.heightIn(max = 760.dp).aspectRatio(aspect)
            else -> Modifier.aspectRatio(aspect)
          }
        )
        .clipToBounds()
        .pointerInput(page.index) {
          detectTapGestures(
            onTap = { tapOffset -> onTap(tapOffset, size.width) },
            onDoubleTap = {
              if (scale > 1f) {
                scale = 1f
                offset = Offset.Zero
              } else {
                scale = 2.2f
              }
            },
          )
        }
        .testTag("reader_page_${page.index}"),
    contentAlignment = Alignment.Center,
  ) {
    if (!pager && settings.display == ReaderDisplay.ORIGINAL) {
      Box(modifier = Modifier.horizontalScroll(rememberScrollState())) {
        AsyncImage(
          model = request,
          contentDescription = null,
          contentScale = ContentScale.None,
          placeholder = placeholder,
          error = placeholder,
          fallback = placeholder,
          onSuccess = onLoaded,
          onError = onPageError,
          modifier =
            Modifier.width(900.dp).aspectRatio(aspect)
              .graphicsLayer(
                scaleX = scale,
                scaleY = scale,
                translationX = offset.x,
                translationY = offset.y,
                clip = true,
              ),
        )
      }
    } else {
      AsyncImage(
        model = request,
        contentDescription = null,
        contentScale =
          if (pager || settings.display == ReaderDisplay.FIT_SCREEN) {
            ContentScale.Fit
          } else {
            ContentScale.FillWidth
          },
        placeholder = placeholder,
        error = placeholder,
        fallback = placeholder,
        onSuccess = onLoaded,
        onError = onPageError,
        modifier =
          Modifier.fillMaxSize()
            .graphicsLayer(
              scaleX = scale,
              scaleY = scale,
              translationX = offset.x,
              translationY = offset.y,
              clip = true,
            ),
      )
    }
    if (pageFailed) {
      Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.align(Alignment.Center)
          .testTag("comic_page_error_${page.index}"),
      ) {
        Text(
          text = stringResource(R.string.comic_reader_page_failed),
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.error,
        )
        Button(
          onClick = {
            pageFailed = false
            candidateIndex = 0
            retryNonce += 1
          },
        ) {
          Text(text = stringResource(R.string.action_retry))
        }
      }
    }
  }
}

@Composable
private fun ReaderEndCard(
  hasNextChapter: Boolean,
  onNextChapter: () -> Unit,
  onBackClick: () -> Unit,
  modifier: Modifier = Modifier,
) {
  Box(
    modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 32.dp),
    contentAlignment = Alignment.Center,
  ) {
    Surface(
      shape = RoundedCornerShape(20.dp),
      color = MaterialTheme.colorScheme.surfaceContainer,
      border =
        BorderStroke(
          width = 1.dp,
          color = LocalMehrColors.current.goldAccent.copy(alpha = 0.45f),
        ),
      modifier = Modifier.fillMaxWidth().widthIn(max = 420.dp),
    ) {
      Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp),
      ) {
        Icon(
          imageVector = Icons.Rounded.CheckCircle,
          contentDescription = null,
          tint = LocalMehrColors.current.goldAccent,
          modifier = Modifier.size(40.dp),
        )
        Text(
          text = stringResource(R.string.comic_chapter_finished),
          style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
          color = MaterialTheme.colorScheme.onSurface,
        )
        if (hasNextChapter) {
          Button(
            onClick = onNextChapter,
            shape = RoundedCornerShape(100.dp),
            modifier = Modifier.fillMaxWidth().testTag("reader_next_chapter"),
          ) {
            Icon(
              imageVector = Icons.Rounded.AutoStories,
              contentDescription = null,
              modifier = Modifier.size(20.dp),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(text = stringResource(R.string.comic_next_chapter))
          }
        }
        Button(
          onClick = onBackClick,
          shape = RoundedCornerShape(100.dp),
          modifier = Modifier.fillMaxWidth(),
        ) {
          Text(text = stringResource(R.string.comic_back_to_details))
        }
      }
    }
  }
}


@Composable
private fun ReaderTopBar(
  title: String,
  chapterTitle: String,
  onBackClick: () -> Unit,
  onChaptersClick: () -> Unit,
  onSettingsClick: () -> Unit,
  // fix220: current chapter download state (details has delete;
  // in the reader a completed chapter just shows its check).
  isOfflineChapter: Boolean = false,
  downloadItem: ComicDownloadItem? = null,
  onDownloadClick: () -> Unit = {},
  onPauseDownload: () -> Unit = {},
  onResumeDownload: () -> Unit = {},
) {
  Surface(
    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
    modifier = Modifier.fillMaxWidth(),
  ) {
    Row(
      modifier =
        Modifier.fillMaxWidth().statusBarsPadding()
          .padding(horizontal = 8.dp, vertical = 4.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      IconButton(onClick = onBackClick) {
        Icon(
          imageVector = Icons.AutoMirrored.Filled.ArrowBack,
          contentDescription = stringResource(R.string.cd_back),
        )
      }
      Column(modifier = Modifier.weight(1f)) {
        Text(
          text = title,
          style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
          color = MaterialTheme.colorScheme.onSurface,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
        val subtitle = listOf(
          chapterTitle,
          if (isOfflineChapter) {
            stringResource(R.string.comic_download_offline_badge)
          } else {
            ""
          },
        ).filter { it.isNotBlank() }.joinToString(" • ")
        if (subtitle.isNotBlank()) {
          Text(
            text = subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }
      }
      // fix220: download this chapter / watch its progress /
      // pause / resume, without leaving the reader.
      ComicChapterDownloadButton(
        item = downloadItem,
        onDownload = onDownloadClick,
        onPause = onPauseDownload,
        onResume = onResumeDownload,
        onDeleteRequest = {},
      )
      IconButton(
        onClick = onChaptersClick,
        modifier = Modifier.testTag("reader_chapters_button"),
      ) {
        Icon(
          imageVector = Icons.AutoMirrored.Rounded.FormatListBulleted,
          contentDescription = stringResource(R.string.comic_chapters),
        )
      }
      IconButton(
        onClick = onSettingsClick,
        modifier = Modifier.testTag("reader_settings_button"),
      ) {
        Icon(
          imageVector = Icons.Rounded.Settings,
          contentDescription = stringResource(R.string.comic_reader_settings),
        )
      }
    }
  }
}

@Composable
private fun ReaderBottomBar(
  currentPage: Int,
  pageCount: Int,
  hasPreviousChapter: Boolean,
  hasNextChapter: Boolean,
  thumbnailsVisible: Boolean,
  onPageSelected: (Int) -> Unit,
  onPreviousChapter: () -> Unit,
  onNextChapter: () -> Unit,
  onToggleThumbnails: () -> Unit,
) {
  Surface(
    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
    modifier = Modifier.fillMaxWidth(),
  ) {
    Column(
      modifier =
        Modifier.fillMaxWidth().navigationBarsPadding()
          .padding(horizontal = 12.dp, vertical = 8.dp),
      verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        IconButton(
          onClick = onPreviousChapter,
          enabled = hasPreviousChapter,
          modifier = Modifier.testTag("reader_prev_chapter_button"),
        ) {
          Icon(
            imageVector = Icons.Rounded.SkipPrevious,
            contentDescription = stringResource(R.string.comic_previous_chapter),
          )
        }
        Slider(
          value = currentPage.toFloat(),
          onValueChange = { onPageSelected(it.toInt()) },
          valueRange = 0f..(pageCount - 1).coerceAtLeast(0).toFloat(),
          modifier = Modifier.weight(1f).testTag("reader_progress_slider"),
        )
        IconButton(
          onClick = onNextChapter,
          enabled = hasNextChapter,
          modifier = Modifier.testTag("reader_next_chapter_button"),
        ) {
          Icon(
            imageVector = Icons.Rounded.SkipNext,
            contentDescription = stringResource(R.string.comic_next_chapter),
          )
        }
        IconButton(
          onClick = onToggleThumbnails,
          modifier = Modifier.testTag("reader_thumbnails_button"),
        ) {
          Icon(
            imageVector = Icons.Rounded.PhotoLibrary,
            contentDescription = stringResource(R.string.comic_reader_thumbnails),
            tint =
              if (thumbnailsVisible) {
                LocalMehrColors.current.goldAccent
              } else {
                MaterialTheme.colorScheme.onSurface
              },
          )
        }
      }
      Text(
        text =
          stringResource(
            R.string.comic_reader_page_of,
            toPersianNumber(currentPage + 1),
            toPersianNumber(pageCount),
          ),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.align(Alignment.CenterHorizontally),
      )
    }
  }
}

@Composable
private fun ReaderThumbnailStrip(
  content: ComicChapterContent,
  currentPage: Int,
  onJump: (Int) -> Unit,
) {
  val stripState = rememberLazyListState()
  LaunchedEffect(currentPage) {
    if (currentPage in content.pages.indices) {
      stripState.animateScrollToItem(currentPage)
    }
  }
  Surface(
    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
    modifier = Modifier.fillMaxWidth(),
  ) {
    LazyRow(
      state = stripState,
      contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
      horizontalArrangement = Arrangement.spacedBy(8.dp),
      modifier = Modifier.fillMaxWidth().testTag("reader_thumbnail_strip"),
    ) {
      itemsIndexed(
        items = content.pages,
        key = { _, page -> "reader_thumb_${page.index}" },
      ) { index, page ->
        val selected = index == currentPage
        Surface(
          onClick = { onJump(index) },
          shape = RoundedCornerShape(10.dp),
          color = MaterialTheme.colorScheme.surfaceContainerLow,
          border =
            BorderStroke(
              width = if (selected) 2.dp else 1.dp,
              color =
                if (selected) {
                  LocalMehrColors.current.goldAccent
                } else {
                  LocalMehrColors.current.glassBorder.copy(alpha = 0.3f)
                },
            ),
          modifier = Modifier.width(54.dp).aspectRatio(2f / 3f),
        ) {
          // fix230: thumbnail first, full image only on
          // its error — the strip twin of the page rule.
          ComicCoverImage(
            candidates = listOf(page.thumbnailUrl, page.imageUrl),
            contentDescription = null,
            modifier = Modifier.fillMaxSize(),
          )
        }
      }
    }
  }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReaderSettingsSheet(
  settings: ReaderSettings,
  onSettingsChange: (ReaderSettings) -> Unit,
  onDismiss: () -> Unit,
) {
  ModalBottomSheet(
    onDismissRequest = onDismiss,
    containerColor = MaterialTheme.colorScheme.surfaceContainer,
  ) {
    LazyColumn(
      modifier = Modifier.fillMaxWidth().navigationBarsPadding(),
      contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
      verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
      item(key = "reader_settings_title") {
        Text(
          text = stringResource(R.string.comic_reader_settings),
          style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
          color = MaterialTheme.colorScheme.onSurface,
        )
      }
      item(key = "reader_settings_brightness") {
        ReaderSettingSlider(
          label = stringResource(R.string.comic_reader_brightness),
          value = settings.brightness,
          valueRange = 0.1f..1f,
          onValueChange = { onSettingsChange(settings.copy(brightness = it)) },
        )
      }
      item(key = "reader_settings_mode") {
        ReaderSettingChips(
          label = stringResource(R.string.comic_reader_mode),
          options =
            listOf(
              ReaderMode.VERTICAL to stringResource(R.string.comic_reader_mode_vertical),
              ReaderMode.PAGER to stringResource(R.string.comic_reader_mode_pager),
            ),
          selected = settings.mode,
          onSelect = { onSettingsChange(settings.copy(mode = it)) },
        )
      }
      item(key = "reader_settings_background") {
        ReaderSettingChips(
          label = stringResource(R.string.comic_reader_background),
          options =
            listOf(
              ReaderBackground.BLACK to
                stringResource(R.string.comic_reader_background_black),
              ReaderBackground.DARK_GRAY to
                stringResource(R.string.comic_reader_background_dark_gray),
              ReaderBackground.WHITE to
                stringResource(R.string.comic_reader_background_white),
              ReaderBackground.SEPIA to
                stringResource(R.string.comic_reader_background_sepia),
            ),
          selected = settings.background,
          onSelect = { onSettingsChange(settings.copy(background = it)) },
        )
      }
      item(key = "reader_settings_display") {
        ReaderSettingChips(
          label = stringResource(R.string.comic_reader_display),
          options =
            listOf(
              ReaderDisplay.FIT_WIDTH to
                stringResource(R.string.comic_reader_display_fit_width),
              ReaderDisplay.FIT_SCREEN to
                stringResource(R.string.comic_reader_display_fit_screen),
              ReaderDisplay.ORIGINAL to
                stringResource(R.string.comic_reader_display_original),
            ),
          selected = settings.display,
          onSelect = { onSettingsChange(settings.copy(display = it)) },
        )
      }
      item(key = "reader_settings_direction") {
        ReaderSettingChips(
          label = stringResource(R.string.comic_reader_direction),
          options =
            listOf(
              ReaderDirection.LTR to stringResource(R.string.comic_reader_direction_ltr),
              ReaderDirection.RTL to stringResource(R.string.comic_reader_direction_rtl),
            ),
          selected = settings.direction,
          onSelect = { onSettingsChange(settings.copy(direction = it)) },
        )
      }
      item(key = "reader_settings_spacing") {
        ReaderSettingSlider(
          label = stringResource(R.string.comic_reader_spacing),
          value = settings.spacingDp,
          valueRange = 0f..32f,
          onValueChange = { onSettingsChange(settings.copy(spacingDp = it)) },
        )
      }
    }
  }
}

@Composable
private fun ReaderSettingSlider(
  label: String,
  value: Float,
  valueRange: ClosedFloatingPointRange<Float>,
  onValueChange: (Float) -> Unit,
) {
  Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
    Text(
      text = label,
      style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
      color = MaterialTheme.colorScheme.onSurface,
    )
    Slider(
      value = value,
      onValueChange = onValueChange,
      valueRange = valueRange,
      modifier = Modifier.fillMaxWidth(),
    )
  }
}

@Composable
private fun <T> ReaderSettingChips(
  label: String,
  options: List<Pair<T, String>>,
  selected: T,
  onSelect: (T) -> Unit,
) {
  Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    Text(
      text = label,
      style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
      color = MaterialTheme.colorScheme.onSurface,
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      options.forEach { (value, text) ->
        val isSelected = value == selected
        Surface(
          onClick = { onSelect(value) },
          shape = RoundedCornerShape(100.dp),
          color =
            if (isSelected) {
              MaterialTheme.colorScheme.primary
            } else {
              MaterialTheme.colorScheme.surfaceContainerLow
            },
          border =
            BorderStroke(
              width = 1.dp,
              color =
                if (isSelected) {
                  MaterialTheme.colorScheme.primary
                } else {
                  LocalMehrColors.current.glassBorder.copy(alpha = 0.4f)
                },
            ),
        ) {
          Text(
            text = text,
            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
            color =
              if (isSelected) {
                MaterialTheme.colorScheme.onPrimary
              } else {
                MaterialTheme.colorScheme.onSurface
              },
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
          )
        }
      }
    }
  }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReaderChaptersSheet(
  chapters: List<com.example.domain.model.ComicChapter>,
  currentChapterId: String?,
  onSelectChapter: (String) -> Unit,
  onDismiss: () -> Unit,
) {
  ModalBottomSheet(
    onDismissRequest = onDismiss,
    containerColor = MaterialTheme.colorScheme.surfaceContainer,
  ) {
    Column(
      modifier = Modifier.fillMaxWidth().navigationBarsPadding(),
    ) {
      Text(
        text = stringResource(R.string.comic_chapters),
        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
        color = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
      )
      LazyColumn(
        modifier = Modifier.fillMaxWidth().heightIn(max = 480.dp),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        items(
          items = chapters,
          key = { chapter -> "reader_chapter_${chapter.id}" },
        ) { chapter ->
          val isCurrent = chapter.id == currentChapterId
          Surface(
            onClick = { onSelectChapter(chapter.id) },
            shape = RoundedCornerShape(14.dp),
            color =
              if (isCurrent) {
                MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
              } else {
                MaterialTheme.colorScheme.surfaceContainerLow
              },
            border =
              BorderStroke(
                width = 1.dp,
                color =
                  if (isCurrent) {
                    LocalMehrColors.current.goldAccent.copy(alpha = 0.6f)
                  } else {
                    LocalMehrColors.current.glassBorder.copy(alpha = 0.3f)
                  },
              ),
            modifier = Modifier.fillMaxWidth(),
          ) {
            Row(
              modifier =
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
              Text(
                text =
                  chapter.title.ifBlank {
                    stringResource(
                      R.string.comic_chapter_number,
                      toPersianNumber(chapter.number.toInt()),
                    )
                  },
                style =
                  MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
              )
              if (isCurrent) {
                Icon(
                  imageVector = Icons.Rounded.AutoStories,
                  contentDescription = null,
                  tint = LocalMehrColors.current.goldAccent,
                  modifier = Modifier.size(20.dp),
                )
              }
            }
          }
        }
      }
    }
  }
}
