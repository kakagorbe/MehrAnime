package com.example.ui.webview

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.LocaleHelper
import com.example.R
import com.example.data.local.SettingsDataStoreRepository
import com.example.data.remote.adult.AdultWebViewWorker
import com.example.data.remote.streaming.JsoupStreamingScraper
import com.example.domain.model.UserSettings
import com.example.ui.home.components.toPersianNumber
import com.example.ui.theme.LocalMehrColors
import com.example.ui.theme.MehrAnimeTheme
import java.io.ByteArrayInputStream

class WebViewPlayerActivity : ComponentActivity() {

  // Same locale wrap as MainActivity / PlayerActivity: the embed player
  // keeps the language the user picked in Settings. The activity declares
  // configChanges in the manifest, so the wrap only applies to a fresh
  // creation — that is enough here.
  override fun attachBaseContext(newBase: Context) {
    super.attachBaseContext(LocaleHelper.wrap(newBase))
  }

  private lateinit var settingsRepository: SettingsDataStoreRepository
  private var webViewRef: WebView? = null
  // M-P8: hoisted to an activity field so recomposition can never lose it.
  private var fullscreenContainer: FrameLayout? = null
  private var customVideoView: View? = null
  private var customViewCallback: WebChromeClient.CustomViewCallback? = null

  private var blockedAdsCountState by mutableIntStateOf(0)
  private var isLoadingState by mutableStateOf(true)
  private var isInFullscreenVideoState by mutableStateOf(false)
  // M-P16: set when the main frame fails to load; shows the retry/back card.
  private var webViewErrorState by mutableStateOf(false)
  // M-P6: a WebView state saved across rotation, consumed when the view is built.
  private var savedWebViewState: Bundle? = null
  private val mainHandler = Handler(Looper.getMainLooper())
  // fix267: the original embed URL + Referer, kept so a
  // retry reloads WITH its headers (reload() drops them).
  private var embedUrl: String = ""
  private var embedReferer: String = ""
  private var loadTimeoutRunnable: Runnable? = null

  private fun reloadEmbedWithHeaders() {
    val headers =
      if (embedReferer.isNotBlank()) mapOf("Referer" to embedReferer)
      else emptyMap()
    webViewErrorState = false
    isLoadingState = true
    if (embedUrl.isNotBlank()) {
      webViewRef?.loadUrl(embedUrl, headers)
    } else {
      webViewRef?.reload()
    }
  }

  @SuppressLint("SetJavaScriptEnabled")
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()

    settingsRepository = SettingsDataStoreRepository(applicationContext)

    val initialUrl = intent.getStringExtra(EXTRA_URL).orEmpty()
    // M-P16: never open the player on a blank URL.
    if (initialUrl.isBlank()) {
      finish()
      return
    }
    val pageTitle = intent.getStringExtra(EXTRA_TITLE).orEmpty()
    val sourceName = intent.getStringExtra(EXTRA_SOURCE_NAME).orEmpty()
    val referer = intent.getStringExtra(EXTRA_REFERER).orEmpty()
    embedUrl = initialUrl
    embedReferer = referer
    // M-P6: a WebView state saved across rotation, restored when the view is built.
    savedWebViewState = savedInstanceState?.getBundle(KEY_WEBVIEW_STATE)

    setContent {
      val settings by
        settingsRepository.settingsFlow.collectAsStateWithLifecycle(initialValue = UserSettings())
      val mehrColors = LocalMehrColors.current

      BackHandler {
        when {
          isInFullscreenVideoState -> exitCustomFullscreen(fullscreenContainer)
          webViewRef?.canGoBack() == true -> webViewRef?.goBack()
          else -> finish()
        }
      }

      MehrAnimeTheme(
        themeMode = settings.themeMode,
        fontStyle = settings.fontStyle,
        layoutDirection =
          if (settings.language == com.example.domain.model.AppLanguage.ENGLISH) {
            androidx.compose.ui.unit.LayoutDirection.Ltr
          } else {
            androidx.compose.ui.unit.LayoutDirection.Rtl
          },
        numberFormatMode = settings.numberFormatMode,
        language = settings.language,
      ) {
        Box(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
          Column(modifier = Modifier.fillMaxSize()) {
            // Top Glassmorphic Ad-Blocking Bar (hidden when video is fullscreen)
            if (!isInFullscreenVideoState) {
              Surface(
                modifier = Modifier.fillMaxWidth(),
                color = mehrColors.glassSurface,
                border = BorderStroke(1.dp, mehrColors.glassBorder.copy(alpha = 0.35f)),
              ) {
                Column(modifier = Modifier.fillMaxWidth().statusBarsPadding()) {
                  Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                  ) {
                    Surface(
                      shape = CircleShape,
                      color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    ) {
                      IconButton(
                        onClick = { finish() },
                        modifier =
                          Modifier.minimumInteractiveComponentSize().testTag("webview_back_button"),
                      ) {
                        Icon(
                          imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                          contentDescription = stringResource(R.string.cd_back),
                          tint = MaterialTheme.colorScheme.onSurface,
                        )
                      }
                    }

                    Column(modifier = Modifier.weight(1f)) {
                      Text(
                        text = pageTitle.ifBlank { stringResource(R.string.webview_title) },
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                      )
                      if (sourceName.isNotBlank()) {
                        Text(
                          text = sourceName,
                          style = MaterialTheme.typography.labelSmall,
                          color = MaterialTheme.colorScheme.onSurfaceVariant,
                          maxLines = 1,
                        )
                      }
                    }

                    // Live Ad-Block Counter Pill
                    Surface(
                      shape = RoundedCornerShape(100.dp),
                      color = MaterialTheme.colorScheme.primary.copy(alpha = 0.18f),
                      border =
                        BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)),
                    ) {
                      Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                      ) {
                        Icon(
                          imageVector = Icons.Rounded.Shield,
                          contentDescription = null,
                          tint = MaterialTheme.colorScheme.primary,
                          modifier = Modifier.size(14.dp),
                        )
                        Text(
                          text =
                            stringResource(
                              R.string.webview_ads_blocked,
                              toPersianNumber(blockedAdsCountState),
                            ),
                          style =
                            MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                          color = MaterialTheme.colorScheme.primary,
                          maxLines = 1,
                        )
                      }
                    }

                    Surface(
                      shape = CircleShape,
                      color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    ) {
                      IconButton(
                        onClick = { reloadEmbedWithHeaders() },
                        modifier =
                          Modifier.minimumInteractiveComponentSize()
                            .testTag("webview_reload_button"),
                      ) {
                        Icon(
                          imageVector = Icons.Rounded.Refresh,
                          contentDescription = stringResource(R.string.cd_reload),
                          tint = MaterialTheme.colorScheme.onSurface,
                        )
                      }
                    }
                  }

                  if (isLoadingState) {
                    LinearProgressIndicator(
                      modifier = Modifier.fillMaxWidth(),
                      color = MaterialTheme.colorScheme.primary,
                      trackColor = Color.Transparent,
                    )
                  }
                }
              }
            }

            Box(modifier = Modifier.weight(1f).fillMaxWidth().navigationBarsPadding()) {
              AndroidView(
                modifier = Modifier.fillMaxSize().testTag("webview_container"),
                factory = { ctx ->
                  WebView(ctx).apply {
                    layoutParams =
                      ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                      )
                    configureAdBlockingSettings(this)
                    webViewClient = createAdBlockingWebViewClient(initialUrl)
                    webChromeClient = createFullscreenChromeClient { fullscreenContainer }
                    val headers =
                      if (referer.isNotBlank()) mapOf("Referer" to referer) else emptyMap()
                    // M-P6: restore the saved state instead of reloading after rotation;
                    // if the restore fails, fall back to a fresh load.
                    // 1.0.10: WebView.restoreState() returns the restored
                    // back-forward list, or null when the restore failed —
                    // so `!= null` is the success check and the fresh-load
                    // fallback below runs when it fails.
                    val restored = savedWebViewState?.let { restoreState(it) } != null
                    savedWebViewState = null
                    if (!restored) {
                      loadUrl(initialUrl, headers)
                    }
                    webViewRef = this
                  }
                },
              )
            }
          }

          // M-P16: load-error card with retry / back.
          if (webViewErrorState) {
            WebViewErrorCard(
              onRetry = { reloadEmbedWithHeaders() },
              onBack = { finish() },
            )
          }

          // Fullscreen HTML5 <video> host container
          AndroidView(
            modifier =
              Modifier.fillMaxSize().let {
                if (isInFullscreenVideoState) it.background(Color.Black) else it
              },
            factory = { ctx ->
              FrameLayout(ctx).apply {
                layoutParams =
                  ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                  )
                visibility = View.GONE
                fullscreenContainer = this
              }
            },
          )
        }
      }
    }
  }

  @SuppressLint("SetJavaScriptEnabled")
  private fun configureAdBlockingSettings(webView: WebView) {
    webView.settings.apply {
      javaScriptEnabled = true
      domStorageEnabled = true
      // M-P7: media must wait for a user gesture; never load mixed content.
      mediaPlaybackRequiresUserGesture = true
      setSupportMultipleWindows(false)
      javaScriptCanOpenWindowsAutomatically = false
      useWideViewPort = true
      loadWithOverviewMode = true
      mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
      userAgentString = JsoupStreamingScraper.DEFAULT_BROWSER_USER_AGENT
    }
    // M-P9: no third-party cookies for the embed player.
    CookieManager.getInstance().setAcceptThirdPartyCookies(webView, false)
  }

  private fun createAdBlockingWebViewClient(initialUrl: String): WebViewClient {
    val initialHost = Uri.parse(initialUrl).host.orEmpty().lowercase()
    return object : WebViewClient() {
      override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
        isLoadingState = true
        // A fresh navigation supersedes any earlier load error.
        webViewErrorState = false
        // fix267: a main frame that never finishes is a
        // timeout error card, not an endless spinner.
        loadTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        val timeout = Runnable {
          if (isLoadingState) {
            isLoadingState = false
            webViewErrorState = true
          }
        }
        loadTimeoutRunnable = timeout
        mainHandler.postDelayed(timeout, 30_000L)
        view?.evaluateJavascript(AD_BLOCKER_JS, null)
      }

      override fun onPageFinished(view: WebView?, url: String?) {
        isLoadingState = false
        loadTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        view?.evaluateJavascript(AD_BLOCKER_JS, null)
      }

      // fix267: HTTP errors on the main frame (403/404/5xx)
      // show the same retry/back card as network errors.
      override fun onReceivedHttpError(
        view: WebView?,
        request: WebResourceRequest?,
        errorResponse: WebResourceResponse?,
      ) {
        if (request?.isForMainFrame == true &&
          (errorResponse?.statusCode ?: 0) >= 400
        ) {
          isLoadingState = false
          loadTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
          webViewErrorState = true
        }
      }

      override fun onReceivedError(
        view: WebView?,
        request: WebResourceRequest?,
        error: WebResourceError?,
      ) {
        // M-P16: only main-frame failures show the retry/back card.
        if (request?.isForMainFrame == true) {
          isLoadingState = false
          loadTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
          webViewErrorState = true
        }
      }

      override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
        val targetUri = request?.url ?: return false
        val scheme = targetUri.scheme.orEmpty().lowercase()
        val targetHost = targetUri.host.orEmpty().lowercase()

        // Block external intent/market redirects & ad domains
        if (scheme != "http" && scheme != "https") {
          blockedAdsCountState += 1
          return true
        }
        if (isAdOrTrackerHost(targetHost) || isAdUrl(targetUri.toString())) {
          blockedAdsCountState += 1
          return true
        }
        // Block unexpected off-domain popup redirects triggered from embedded players
        if (request.isRedirect && initialHost.isNotBlank() && !targetHost.endsWith(initialHost)) {
          blockedAdsCountState += 1
          return true
        }
        // M-P10: off-domain top-level navigation that is not a redirect is a
        // genuine external link — open it in the browser, not in the player.
        if (
          !request.isRedirect && initialHost.isNotBlank() &&
            !targetHost.endsWith(initialHost) && !initialHost.endsWith(targetHost)
        ) {
          runCatching { startActivity(Intent(Intent.ACTION_VIEW, targetUri)) }
          return true
        }
        return false
      }

      override fun shouldInterceptRequest(
        view: WebView?,
        request: WebResourceRequest?,
      ): WebResourceResponse? {
        val uri = request?.url ?: return null
        val host = uri.host.orEmpty().lowercase()
        val urlStr = uri.toString()
        if (isAdOrTrackerHost(host) || isAdUrl(urlStr)) {
          // C9: this runs on a background thread — post the Compose state
          // write to the main thread instead of touching it here.
          mainHandler.post { blockedAdsCountState += 1 }
          return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
        }
        // Adult embed hosts go through the Worker (shared OkHttp);
        // normal anime embeds return null and load direct as before.
        AdultWebViewWorker.intercept(request)?.let { return it }
        return super.shouldInterceptRequest(view, request)
      }
    }
  }

  private fun createFullscreenChromeClient(
    containerProvider: () -> FrameLayout?,
  ): WebChromeClient =
    object : WebChromeClient() {
      override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
        val container = containerProvider()
        if (view == null || container == null) {
          callback?.onCustomViewHidden()
          return
        }
        if (customVideoView != null) {
          callback?.onCustomViewHidden()
          return
        }
        customVideoView = view
        customViewCallback = callback
        container.addView(
          view,
          ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
          ),
        )
        container.visibility = View.VISIBLE
        isInFullscreenVideoState = true
        setImmersiveLandscape(true)
      }

      override fun onHideCustomView() {
        exitCustomFullscreen(containerProvider())
      }
    }

  private fun exitCustomFullscreen(container: FrameLayout?) {
    val videoView = customVideoView ?: return
    container?.removeView(videoView)
    container?.visibility = View.GONE
    customVideoView = null
    customViewCallback?.onCustomViewHidden()
    customViewCallback = null
    isInFullscreenVideoState = false
    setImmersiveLandscape(false)
  }

  private fun setImmersiveLandscape(enabled: Boolean) {
    requestedOrientation =
      if (enabled) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
      else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED

    val controller = WindowCompat.getInsetsController(window, window.decorView)
    controller.systemBarsBehavior =
      WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    if (enabled) {
      controller.hide(WindowInsetsCompat.Type.systemBars())
    } else {
      controller.show(WindowInsetsCompat.Type.systemBars())
    }
  }

  private fun isAdOrTrackerHost(host: String): Boolean =
    AD_HOST_KEYWORDS.any { keyword -> host.contains(keyword, ignoreCase = true) }

  private fun isAdUrl(url: String): Boolean =
    AD_URL_KEYWORDS.any { keyword -> url.contains(keyword, ignoreCase = true) }

  // M-P6: pause/resume the WebView with the activity lifecycle so embeds do
  // not keep playing (and using resources) in the background.
  override fun onPause() {
    super.onPause()
    webViewRef?.onPause()
  }

  override fun onResume() {
    super.onResume()
    webViewRef?.onResume()
  }

  override fun onSaveInstanceState(outState: Bundle) {
    super.onSaveInstanceState(outState)
    webViewRef?.let { webView ->
      val webState = Bundle()
      webView.saveState(webState)
      outState.putBundle(KEY_WEBVIEW_STATE, webState)
    }
  }

  override fun onDestroy() {
    customViewCallback?.onCustomViewHidden()
    customViewCallback = null
    customVideoView = null
    webViewRef?.apply {
      stopLoading()
      webChromeClient = null
      (parent as? ViewGroup)?.removeView(this)
      removeAllViews()
      destroy()
    }
    webViewRef = null
    fullscreenContainer = null
    // M-P9: the embed session must not persist past the player.
    CookieManager.getInstance().removeAllCookies(null)
    CookieManager.getInstance().flush()
    super.onDestroy()
  }

  companion object {
    private const val EXTRA_URL = "extra_url"
    private const val EXTRA_TITLE = "extra_title"
    private const val EXTRA_SOURCE_NAME = "extra_source_name"
    private const val EXTRA_REFERER = "extra_referer"
    private const val KEY_WEBVIEW_STATE = "webview_state"

    private val AD_HOST_KEYWORDS =
      listOf(
        "doubleclick",
        "googlesyndication",
        "googleadservices",
        "adservice.google",
        "popads",
        "popcash",
        "propellerads",
        "adsterra",
        "mgid",
        "taboola",
        "outbrain",
        "yektanet",
        "sanjagh",
        "sabavision",
        "tapsell",
        "onclickads",
        "exoclick",
        "juicyads",
        "trafficjunky",
        "mc.yandex",
        "adserver",
      )

    private val AD_URL_KEYWORDS =
      listOf(
        "/ads/",
        "/adserver",
        "popunder",
        "popup.js",
        "vast.xml",
        "adclick",
      )

    private val AD_BLOCKER_JS =
      """
      (function() {
        try {
          window.open = function() { return null; };
          var stripTargets = function() {
            var links = document.querySelectorAll('a[target="_blank"]');
            for (var i = 0; i < links.length; i++) {
              links[i].removeAttribute('target');
            }
            var overlays = document.querySelectorAll(
              '[id*="pop"], [class*="pop"], [id*="ad-overlay"], [class*="ad-overlay"], .ads, .adsbygoogle, ins.adsbygoogle, iframe[src*="ads"], iframe[src*="yektanet"], iframe[src*="doubleclick"]'
            );
            for (var j = 0; j < overlays.length; j++) {
              overlays[j].style.setProperty('display', 'none', 'important');
              overlays[j].style.setProperty('pointer-events', 'none', 'important');
            }
          };
          stripTargets();
          if (!window.__mehrAdObserverAttached && document.documentElement) {
            window.__mehrAdObserverAttached = true;
            new MutationObserver(stripTargets).observe(document.documentElement, {
              childList: true,
              subtree: true
            });
          }
        } catch (e) {}
      })();
      """.trimIndent()

    fun createIntent(
      context: Context,
      url: String,
      title: String,
      sourceName: String = "",
      referer: String = "",
    ): Intent =
      Intent(context, WebViewPlayerActivity::class.java).apply {
        putExtra(EXTRA_URL, url)
        putExtra(EXTRA_TITLE, title)
        putExtra(EXTRA_SOURCE_NAME, sourceName)
        putExtra(EXTRA_REFERER, referer)
      }
  }
}

/** M-P16: retry/back card shown when the embed page fails to load. */
@Composable
private fun WebViewErrorCard(
  onRetry: () -> Unit,
  onBack: () -> Unit,
) {
  Box(
    modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background),
    contentAlignment = Alignment.Center,
  ) {
    Surface(
      modifier = Modifier.fillMaxWidth().padding(24.dp),
      shape = RoundedCornerShape(24.dp),
      color = MaterialTheme.colorScheme.surfaceContainer,
      border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f)),
    ) {
      Column(
        modifier = Modifier.fillMaxWidth().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        Text(
          text = stringResource(R.string.player_error_default),
          style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
          color = MaterialTheme.colorScheme.error,
        )
        Text(
          text = stringResource(R.string.player_error_retry),
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(
          horizontalArrangement = Arrangement.spacedBy(10.dp),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Button(
            onClick = onRetry,
            shape = RoundedCornerShape(100.dp),
            modifier = Modifier.minimumInteractiveComponentSize().testTag("webview_error_retry"),
          ) {
            Icon(
              imageVector = Icons.Rounded.Refresh,
              contentDescription = null,
              modifier = Modifier.size(16.dp),
            )
            Text(text = stringResource(R.string.action_retry))
          }
          TextButton(
            onClick = onBack,
            modifier = Modifier.minimumInteractiveComponentSize().testTag("webview_error_back"),
          ) {
            Text(text = stringResource(R.string.cd_back))
          }
        }
      }
    }
  }
}
