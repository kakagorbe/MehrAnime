package com.example.ui.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.BuildConfig
import com.example.R
import com.example.ui.home.components.HomeSectionHeader
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONObject

// fix246: in-app self-update. The app checks the latest GitHub
// release of its own public repo in the background (light, once per
// launch). A release counts as an update only when its tag carries a
// versionCode newer than the installed one (tag form: vc136) and it
// has an .apk asset. No release / no network / bad data never breaks
// the app: Settings shows an honest state and a retry button.

enum class AppUpdateStatus {
  IDLE,
  CHECKING,
  UP_TO_DATE,
  AVAILABLE,
  DOWNLOADING,
  DOWNLOADED,
  ERROR,
}

data class AppUpdateState(
  val status: AppUpdateStatus = AppUpdateStatus.IDLE,
  val latestVersionCode: Int? = null,
  val progressPercent: Int = 0,
  val errorKind: String? = null,
  val releaseNotes: String? = null,
) {
  val updateAvailable: Boolean
    get() =
      status == AppUpdateStatus.AVAILABLE ||
        status == AppUpdateStatus.DOWNLOADING ||
        status == AppUpdateStatus.DOWNLOADED
}

object AppUpdateManager {
  private const val LATEST_RELEASE_URL =
    "https://api.github.com/repos/kakagorbe/MehrAnime/releases/latest"

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val _state = MutableStateFlow(AppUpdateState())
  val state: StateFlow<AppUpdateState> = _state.asStateFlow()

  @Volatile private var checkedThisLaunch = false
  @Volatile private var apkUrl: String? = null
  @Volatile private var downloadedFile: File? = null

  fun check(context: Context, force: Boolean = false) {
    val current = _state.value.status
    if (current == AppUpdateStatus.CHECKING ||
      current == AppUpdateStatus.DOWNLOADING
    ) {
      return
    }
    if (checkedThisLaunch && !force) return
    checkedThisLaunch = true
    _state.update { it.copy(status = AppUpdateStatus.CHECKING, errorKind = null) }
    scope.launch {
      val result = runCatching { fetchLatest() }
      result.onSuccess { (code, url, notes) ->
        apkUrl = url
        if (code != null && url != null && code > BuildConfig.VERSION_CODE) {
          _state.update {
            it.copy(
              status = AppUpdateStatus.AVAILABLE,
              latestVersionCode = code,
              errorKind = null,
              releaseNotes = notes,
            )
          }
        } else {
          _state.update {
            it.copy(
              status = AppUpdateStatus.UP_TO_DATE,
              latestVersionCode = code,
              errorKind = null,
              releaseNotes = null,
            )
          }
        }
      }.onFailure {
        _state.update {
          it.copy(status = AppUpdateStatus.ERROR, errorKind = "check")
        }
      }
    }
  }

  private fun fetchLatest(): Triple<Int?, String?, String?> {
    val connection =
      (URL(LATEST_RELEASE_URL).openConnection() as HttpURLConnection).apply {
        connectTimeout = 10_000
        readTimeout = 15_000
        setRequestProperty("Accept", "application/vnd.github+json")
        setRequestProperty("User-Agent", "MehrAnime-Android")
      }
    try {
      // 404 = no release published yet: honest "up to date" is wrong,
      // so surface it as a check error with retry in Settings.
      if (connection.responseCode == 404) {
        throw IllegalStateException("no_release")
      }
      if (connection.responseCode !in 200..299) {
        throw IllegalStateException("http_" + connection.responseCode)
      }
      val body = connection.inputStream.bufferedReader().use { it.readText() }
      val json = JSONObject(body)
      val tag = json.optString("tag_name")
      var apk: String? = null
      var apkName = ""
      val assets = json.optJSONArray("assets")
      if (assets != null) {
        for (i in 0 until assets.length()) {
          val asset = assets.optJSONObject(i) ?: continue
          val name = asset.optString("name")
          if (name.lowercase().endsWith(".apk")) {
            apkName = name
            apk = asset.optString("browser_download_url").ifBlank { null }
            break
          }
        }
      }
      val code = parseVersionCode(tag) ?: parseVersionCode(apkName)
      val notes = cleanReleaseNotes(json.optString("body"))
      return Triple(code, apk, notes)
    } finally {
      connection.disconnect()
    }
  }

  // Release notes written by Amin on GitHub, shown in Settings so
  // the user knows what the update is for. Empty stays empty: no
  // invented text. Light markdown cleanup, hard length cap.
  internal fun cleanReleaseNotes(raw: String?): String? {
    val text = raw.orEmpty()
      .replace("\r\n", "\n")
      .lines()
      .map { line ->
        line.trim()
          .removePrefix("### ").removePrefix("## ").removePrefix("# ")
          .removePrefix("- ").removePrefix("* ")
          .replace("**", "").replace("__", "").replace("`", "")
      }
      .joinToString("\n")
      .replace(Regex("\n{3,}"), "\n\n")
      .trim()
    if (text.isBlank()) return null
    return if (text.length > 2000) text.take(2000).trimEnd() + "…" else text
  }

  // Tag form is vc136 (the app versionCode). A plain number tag also
  // works. Anything else is not trusted as a version.
  internal fun parseVersionCode(text: String): Int? {
    val vc = Regex("vc(\\d+)").find(text.lowercase())
    if (vc != null) return vc.groupValues[1].toIntOrNull()
    val plain = Regex("^v?(\\d+)\$").find(text.trim().lowercase())
    return plain?.groupValues?.get(1)?.toIntOrNull()
  }

  fun download(context: Context) {
    val url = apkUrl
    if (url.isNullOrBlank()) {
      _state.update { it.copy(status = AppUpdateStatus.ERROR, errorKind = "check") }
      return
    }
    if (_state.value.status == AppUpdateStatus.DOWNLOADING) return
    val appContext = context.applicationContext
    _state.update {
      it.copy(
        status = AppUpdateStatus.DOWNLOADING,
        progressPercent = 0,
        errorKind = null,
      )
    }
    scope.launch {
      val result = runCatching {
        val dir = File(appContext.cacheDir, "updates").apply { mkdirs() }
        val target = File(dir, "mehr-update.apk")
        val tmp = File(dir, "mehr-update.apk.part")
        val connection =
          (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 60_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "MehrAnime-Android")
          }
        try {
          if (connection.responseCode !in 200..299) {
            throw IllegalStateException("http_" + connection.responseCode)
          }
          val total = connection.contentLengthLong
          var done = 0L
          var lastPercent = -1
          connection.inputStream.use { input ->
            tmp.outputStream().use { output ->
              val buffer = ByteArray(64 * 1024)
              while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                output.write(buffer, 0, read)
                done += read
                if (total > 0) {
                  val percent = ((done * 100) / total).toInt().coerceIn(0, 100)
                  if (percent != lastPercent) {
                    lastPercent = percent
                    _state.update { it.copy(progressPercent = percent) }
                  }
                }
              }
            }
          }
        } finally {
          connection.disconnect()
        }
        if (tmp.length() <= 0L) throw IllegalStateException("empty_apk")
        // APK is a zip: refuse anything that is not one.
        val magic = ByteArray(2)
        tmp.inputStream().use { it.read(magic) }
        if (magic[0] != 'P'.code.toByte() || magic[1] != 'K'.code.toByte()) {
          tmp.delete()
          throw IllegalStateException("bad_apk")
        }
        if (target.exists()) target.delete()
        if (!tmp.renameTo(target)) {
          tmp.copyTo(target, overwrite = true)
          tmp.delete()
        }
        target
      }
      result.onSuccess { file ->
        downloadedFile = file
        _state.update {
          it.copy(status = AppUpdateStatus.DOWNLOADED, progressPercent = 100)
        }
      }.onFailure {
        _state.update {
          it.copy(status = AppUpdateStatus.ERROR, errorKind = "download")
        }
      }
    }
  }

  fun install(context: Context) {
    val file = downloadedFile
      ?: File(context.cacheDir, "updates/mehr-update.apk").takeIf { it.exists() }
    if (file == null || !file.exists()) {
      _state.update { it.copy(status = AppUpdateStatus.ERROR, errorKind = "download") }
      return
    }
    // Android 8+: the user must allow installs from this app once.
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
      !context.packageManager.canRequestPackageInstalls()
    ) {
      _state.update { it.copy(errorKind = "install_permission") }
      runCatching {
        context.startActivity(
          Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:" + context.packageName),
          ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
      }
      return
    }
    val uri = FileProvider.getUriForFile(
      context,
      context.packageName + ".fileprovider",
      file,
    )
    val intent = Intent(Intent.ACTION_VIEW).apply {
      setDataAndType(uri, "application/vnd.android.package-archive")
      addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
      addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    runCatching { context.startActivity(intent) }.onFailure {
      _state.update { it.copy(status = AppUpdateStatus.ERROR, errorKind = "install") }
    }
  }
}

// Sample 1: floating bubble at the bottom, only when an update is
// waiting. Tap goes to Settings; the close mark hides it for this
// launch while the red dot in Settings stays.
@Composable
fun AppUpdateBubble(
  onOpenSettings: () -> Unit,
  onDismiss: () -> Unit,
  modifier: Modifier = Modifier,
) {
  Surface(
    shape = RoundedCornerShape(100.dp),
    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f),
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)),
    shadowElevation = 8.dp,
    modifier = modifier.testTag("app_update_bubble"),
  ) {
    Row(
      modifier = Modifier.padding(start = 16.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Box(
        modifier =
          Modifier.size(8.dp)
            .clip(CircleShape)
            .background(Color(0xFFE53935))
      )
      Spacer(Modifier.width(8.dp))
      Text(
        text = stringResource(R.string.app_update_bubble),
        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
        color = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.clickable { onOpenSettings() }.padding(vertical = 6.dp),
      )
      Spacer(Modifier.width(4.dp))
      Text(
        text = "×",
        style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier =
          Modifier.clip(CircleShape)
            .clickable { onDismiss() }
            .padding(horizontal = 10.dp, vertical = 4.dp)
            .testTag("app_update_bubble_close"),
      )
    }
  }
}

// Sample 4: every other state lives in Settings, with the red dot on
// the section while an update is waiting.
@Composable
fun AppUpdateSettingsSection(modifier: Modifier = Modifier) {
  val context = LocalContext.current
  val state by AppUpdateManager.state.collectAsStateWithLifecycle()
  Column(
    modifier = modifier,
    verticalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      Box(modifier = Modifier.weight(1f)) {
        HomeSectionHeader(
          title = stringResource(R.string.app_update_section),
          showSeeAll = false,
        )
      }
      if (state.updateAvailable) {
        Box(
          modifier =
            Modifier.padding(end = 16.dp)
              .size(10.dp)
              .clip(CircleShape)
              .background(Color(0xFFE53935))
              .testTag("app_update_red_dot")
        )
      }
    }
    Surface(
      shape = RoundedCornerShape(20.dp),
      color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
      border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)),
      modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
    ) {
      Column(
        modifier = Modifier.fillMaxWidth().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        val statusText = when (state.status) {
          AppUpdateStatus.IDLE, AppUpdateStatus.CHECKING ->
            stringResource(R.string.app_update_checking)
          AppUpdateStatus.UP_TO_DATE ->
            stringResource(R.string.app_update_up_to_date)
          AppUpdateStatus.AVAILABLE ->
            stringResource(R.string.app_update_available)
          AppUpdateStatus.DOWNLOADING ->
            stringResource(R.string.app_update_downloading, state.progressPercent)
          AppUpdateStatus.DOWNLOADED ->
            if (state.errorKind == "install_permission") {
              stringResource(R.string.app_update_install_permission)
            } else {
              stringResource(R.string.app_update_downloaded)
            }
          AppUpdateStatus.ERROR ->
            stringResource(R.string.app_update_error)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
          if (state.status == AppUpdateStatus.CHECKING) {
            CircularProgressIndicator(modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(10.dp))
          }
          Text(
            text = statusText,
            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold),
            color = MaterialTheme.colorScheme.onSurface,
          )
        }
        val notes = state.releaseNotes
        if (state.updateAvailable && !notes.isNullOrBlank()) {
          var notesOpen by remember(state.latestVersionCode) {
            mutableStateOf(false)
          }
          Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier =
              Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .clickable { notesOpen = !notesOpen }
                .padding(horizontal = 4.dp, vertical = 6.dp)
                .testTag("app_update_notes_trigger"),
          ) {
            Text(
              text = stringResource(R.string.app_update_notes),
              style = MaterialTheme.typography.labelLarge.copy(
                fontWeight = FontWeight.Bold
              ),
              color = MaterialTheme.colorScheme.onSurface,
              modifier = Modifier.weight(1f),
            )
            Text(
              text = if (notesOpen) "▴" else "▾",
              style = MaterialTheme.typography.titleMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
          if (notesOpen) {
            Surface(
              shape = RoundedCornerShape(14.dp),
              color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
              border = BorderStroke(
                1.dp,
                MaterialTheme.colorScheme.outline.copy(alpha = 0.30f)
              ),
              modifier = Modifier.fillMaxWidth().testTag("app_update_notes_body"),
            ) {
              Text(
                text = notes,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(12.dp),
              )
            }
          }
        }
        if (state.status == AppUpdateStatus.DOWNLOADING) {
          LinearProgressIndicator(
            progress = { state.progressPercent / 100f },
            modifier = Modifier.fillMaxWidth(),
          )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          when (state.status) {
            AppUpdateStatus.AVAILABLE -> {
              Button(
                onClick = { AppUpdateManager.download(context) },
                modifier = Modifier.testTag("app_update_download"),
              ) {
                Text(stringResource(R.string.app_update_download_button))
              }
            }
            AppUpdateStatus.DOWNLOADED -> {
              Button(
                onClick = { AppUpdateManager.install(context) },
                modifier = Modifier.testTag("app_update_install"),
              ) {
                Text(stringResource(R.string.app_update_install_button))
              }
            }
            AppUpdateStatus.ERROR -> {
              Button(
                onClick = {
                  if (state.errorKind == "download" || state.errorKind == "install") {
                    AppUpdateManager.download(context)
                  } else {
                    AppUpdateManager.check(context, force = true)
                  }
                },
                modifier = Modifier.testTag("app_update_retry"),
              ) {
                Text(stringResource(R.string.app_update_retry_button))
              }
            }
            AppUpdateStatus.UP_TO_DATE, AppUpdateStatus.IDLE -> {
              TextButton(
                onClick = { AppUpdateManager.check(context, force = true) },
                modifier = Modifier.testTag("app_update_check"),
              ) {
                Text(stringResource(R.string.app_update_check_button))
              }
            }
            else -> Unit
          }
        }
        Spacer(Modifier.height(0.dp))
      }
    }
  }
}
