package com.example.ui.settings

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import coil.annotation.ExperimentalCoilApi
import coil.imageLoader
import com.example.R
import com.example.data.remote.common.AdultWorkerManager
import com.example.data.remote.common.ConnectivityProbe
import com.example.data.remote.common.VpnDetector
import com.example.data.remote.common.ConnectivityProbeResult
import com.example.data.remote.common.NetworkResult
import com.example.domain.model.AppAudioLanguage
import com.example.domain.model.AppFontStyle
import com.example.domain.model.AppLanguage
import com.example.domain.model.AppThemeMode
import com.example.domain.model.DefaultStreamQuality
import com.example.domain.model.DownloadLocation
import com.example.domain.model.NumberFormatMode
import com.example.domain.model.UserSettings
import com.example.domain.repository.AnimeRepository
import com.example.domain.repository.ComicDownloadRepository
import com.example.domain.repository.DownloadRepository
import com.example.domain.repository.LibraryRepository
import com.example.domain.repository.SettingsRepository
import com.example.ui.player.PlayerSubtitleStyle
import com.example.ui.player.PlayerSubtitleStyleStore
import com.example.ui.player.migrateSubtitleExtrasToSharedStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SettingsViewModel(
  private val appContext: Context,
  private val settingsRepository: SettingsRepository,
  private val libraryRepository: LibraryRepository,
  private val animeRepository: AnimeRepository,
  private val downloadRepository: DownloadRepository? = null,
  // fix228: comic chapter downloads count toward the storage
  // total and the clear-all action, like in the downloads tab.
  private val comicDownloadRepository: ComicDownloadRepository? = null,
) : ViewModel() {

  val settings: StateFlow<UserSettings> =
    settingsRepository.settingsFlow.stateIn(
      scope = viewModelScope,
      started = SharingStarted.WhileSubscribed(5_000),
      initialValue = UserSettings(),
    )

  private val _imageCacheSizeBytes = MutableStateFlow(0L)
  val imageCacheSizeBytes: StateFlow<Long> = _imageCacheSizeBytes.asStateFlow()

  private val _downloadedStorageBytes = MutableStateFlow(0L)
  val downloadedStorageBytes: StateFlow<Long> = _downloadedStorageBytes.asStateFlow()

  private val _isRefreshingIndex = MutableStateFlow(false)
  val isRefreshingIndex: StateFlow<Boolean> = _isRefreshingIndex.asStateFlow()

  // 1.0.4: connectivity-test results live in the ViewModel, so a rotation
  // does not wipe them. Null = never tested since the app started.
  private val _connectivityResults = MutableStateFlow<List<ConnectivityProbeResult>?>(null)
  val connectivityResults: StateFlow<List<ConnectivityProbeResult>?> =
    _connectivityResults.asStateFlow()

  private val _isTestingConnectivity = MutableStateFlow(false)
  val isTestingConnectivity: StateFlow<Boolean> = _isTestingConnectivity.asStateFlow()

  // Adult traffic (Worker): switch-in-progress flag for Settings.
  private val _isSwitchingWorker = MutableStateFlow(false)
  val isSwitchingWorker: StateFlow<Boolean> = _isSwitchingWorker.asStateFlow()

  // M-P11: one slot of buffer so an event emitted before the screen starts
  // collecting (e.g. right after a rotation) is not lost.
  private val _events = MutableSharedFlow<String>(extraBufferCapacity = 1)
  val events: SharedFlow<String> = _events.asSharedFlow()

  init {
    // 1.0.60: one-time subtitle migration (player-local store ->
    // shared store) so the Settings popup shows the values the
    // player panel already saved. Idempotent; see
    // migrateSubtitleExtrasToSharedStore.
    viewModelScope.launch {
      migrateSubtitleExtrasToSharedStore(
        settingsRepository,
        PlayerSubtitleStyleStore(appContext),
      )
    }
    refreshImageCacheSize()
    refreshDownloadedStorageSize()
    downloadRepository?.let { repo ->
      viewModelScope.launch {
        repo.observeAllDownloads().collect {
          refreshDownloadedStorageSize()
        }
      }
    }
    comicDownloadRepository?.let { repo ->
      viewModelScope.launch {
        repo.observeAll().collect {
          refreshDownloadedStorageSize()
        }
      }
    }
  }

  fun setThemeMode(mode: AppThemeMode) {
    viewModelScope.launch { settingsRepository.updateThemeMode(mode) }
  }

  fun setFontStyle(style: AppFontStyle) {
    viewModelScope.launch { settingsRepository.updateFontStyle(style) }
  }

  fun setLanguage(language: AppLanguage) {
    viewModelScope.launch { settingsRepository.updateLanguage(language) }
  }

  fun setNumberFormatMode(mode: NumberFormatMode) {
    viewModelScope.launch { settingsRepository.updateNumberFormatMode(mode) }
  }

  fun setDefaultQuality(quality: DefaultStreamQuality) {
    viewModelScope.launch { settingsRepository.updateDefaultQuality(quality) }
  }

  // 1.0.11: preferred anime audio language (Japanese original by default).
  fun setAudioLanguage(language: AppAudioLanguage) {
    viewModelScope.launch { settingsRepository.updateAudioLanguage(language) }
  }

  fun setAutoPlayNextEpisode(enabled: Boolean) {
    viewModelScope.launch { settingsRepository.updateAutoPlayNextEpisode(enabled) }
  }

  fun setEnableSubtitlesByDefault(enabled: Boolean) {
    viewModelScope.launch { settingsRepository.updateEnableSubtitlesByDefault(enabled) }
  }

  // 1.0.60: the Settings subtitle popup saves the whole style in one
  // call — the same eight fields the player panel writes one by one
  // (see PlayerActivity.onSubtitleStyleChanged). One shared store, so
  // the two UIs always agree.
  fun setSubtitleStyle(style: PlayerSubtitleStyle) {
    viewModelScope.launch {
      settingsRepository.updateSubtitleFontSize(style.fontSizeSp)
      settingsRepository.updateSubtitleTextColor(style.textColor.name)
      settingsRepository.updateSubtitleBackground(style.background.name)
      settingsRepository.updateSubtitleFontFamily(style.fontFamily.name)
      settingsRepository.updateSubtitleBold(style.bold)
      settingsRepository.updateSubtitleVerticalPosition(style.verticalPosition.name)
      settingsRepository.updateSubtitleOffsetMs(style.subtitleOffsetMs)
      settingsRepository.updateSubtitleMaxLineMs(style.maxLineDurationMs)
    }
  }

  fun setDataSaverEnabled(enabled: Boolean) {
    viewModelScope.launch { settingsRepository.updateDataSaverEnabled(enabled) }
  }

  // 1.0.18: where finished downloads are placed (private by default).
  fun setDownloadLocation(location: DownloadLocation) {
    viewModelScope.launch { settingsRepository.updateDownloadLocation(location) }
  }

  /**
   * 1.0.18: the user picked a custom folder with the system picker (the
   * screen already took the persistable URI permission). Saving the URI
   * also switches the location to CUSTOM_FOLDER, so picking a folder is
   * one tap, not two.
   */
  fun setCustomDownloadFolder(uriString: String) {
    viewModelScope.launch {
      settingsRepository.updateCustomDownloadFolderUri(uriString)
      settingsRepository.updateDownloadLocation(DownloadLocation.CUSTOM_FOLDER)
    }
  }

  // 1.0.5 (group H): generic playback-source toggles.
  fun setPlaybackSource1Enabled(enabled: Boolean) {
    viewModelScope.launch { settingsRepository.updatePlaybackSource1Enabled(enabled) }
  }

  fun setPlaybackSource2Enabled(enabled: Boolean) {
    viewModelScope.launch { settingsRepository.updatePlaybackSource2Enabled(enabled) }
  }

  fun setPlaybackSource3Enabled(enabled: Boolean) {
    viewModelScope.launch { settingsRepository.updatePlaybackSource3Enabled(enabled) }
  }

  // 1.0.25: source 4 = AniVault.
  fun setPlaybackSource4Enabled(enabled: Boolean) {
    viewModelScope.launch { settingsRepository.updatePlaybackSource4Enabled(enabled) }
  }

  /** Refreshes IP/VPN status + worker list for the Settings section. */
  fun refreshAdultTrafficStatus() {
    viewModelScope.launch {
      launch { VpnDetector.refreshIfStale(force = true) }
      AdultWorkerManager.refreshList()
    }
  }

  /** Picks a different healthy worker (never shows which one). */
  fun switchWorker() {
    if (_isSwitchingWorker.value) return
    _isSwitchingWorker.value = true
    viewModelScope.launch {
      try {
        val switched = AdultWorkerManager.switchWorker()
        _events.emit(
          appContext.getString(
            if (switched) R.string.settings_adult_traffic_switched
            else R.string.settings_adult_traffic_switch_failed,
          ),
        )
      } catch (e: CancellationException) {
        throw e
      } catch (_: Exception) {
        _events.emit(
          appContext.getString(R.string.settings_adult_traffic_switch_failed),
        )
      } finally {
        _isSwitchingWorker.value = false
      }
    }
  }

  @OptIn(ExperimentalCoilApi::class)
  fun clearImageCache() {
    viewModelScope.launch {
      withContext(Dispatchers.IO) {
        val loader = appContext.imageLoader
        loader.memoryCache?.clear()
        loader.diskCache?.clear()
      }
      refreshImageCacheSize()
      _events.emit(appContext.getString(R.string.settings_msg_image_cache_cleared))
    }
  }

  fun clearWatchHistory() {
    viewModelScope.launch {
      libraryRepository.clearContinueWatching()
      _events.emit(appContext.getString(R.string.settings_msg_history_cleared))
    }
  }

  fun refreshAnimeIndex() {
    if (_isRefreshingIndex.value) return
    viewModelScope.launch {
      _isRefreshingIndex.value = true
      try {
        // M-P17: a failed list (or a throw) must report failure, not success.
        // 1.0.10: the home feeds are one source call now — refreshing the
        // index re-fetches them. (DESIGN §2: getSourceHomeFeeds takes
        // forceRefresh; the repo's 5-min cache is bypassed for a manual
        // refresh.)
        val result = animeRepository.getSourceHomeFeeds(forceRefresh = true)
        if (result is NetworkResult.Success) {
          _events.emit(appContext.getString(R.string.settings_msg_index_refreshed))
        } else {
          _events.emit(appContext.getString(R.string.settings_msg_index_refresh_failed))
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        _events.emit(appContext.getString(R.string.settings_msg_index_refresh_failed))
      } finally {
        _isRefreshingIndex.value = false
      }
    }
  }

  /**
   * 1.0.4: probes the info server + the 4 playback servers in parallel
   * (see ConnectivityProbe). A second tap while a test is running is
   * ignored. Previous results stay visible until the new ones arrive.
   */
  fun runConnectivityTest() {
    if (_isTestingConnectivity.value) return
    viewModelScope.launch {
      _isTestingConnectivity.value = true
      try {
        _connectivityResults.value = ConnectivityProbe.runAll()
      } catch (e: CancellationException) {
        throw e
      } catch (_: Exception) {
        // Individual probes never throw (each failure is a result), so
        // reaching here means something unexpected broke the whole run.
        // Keep the previous results; the button stays usable for a retry.
      } finally {
        _isTestingConnectivity.value = false
      }
    }
  }

  @OptIn(ExperimentalCoilApi::class)
  fun refreshImageCacheSize() {
    viewModelScope.launch(Dispatchers.IO) {
      val size = appContext.imageLoader.diskCache?.size ?: 0L
      _imageCacheSizeBytes.value = size
    }
  }

  fun refreshDownloadedStorageSize() {
    viewModelScope.launch(Dispatchers.IO) {
      _downloadedStorageBytes.value =
        (downloadRepository?.getTotalDownloadedBytes() ?: 0L) +
          (comicDownloadRepository?.getTotalDownloadedBytes() ?: 0L)
    }
  }

  fun clearAllDownloads() {
    // fix228: "all downloads" includes comic chapters.
    viewModelScope.launch {
      withContext(Dispatchers.IO) {
        downloadRepository?.clearAllDownloads()
        comicDownloadRepository?.clearAllDownloads()
      }
      refreshDownloadedStorageSize()
      _events.emit(appContext.getString(R.string.settings_msg_downloads_cleared))
    }
  }

  class Factory(
    private val appContext: Context,
    private val settingsRepository: SettingsRepository,
    private val libraryRepository: LibraryRepository,
    private val animeRepository: AnimeRepository,
    private val downloadRepository: DownloadRepository? = null,
    private val comicDownloadRepository: ComicDownloadRepository? = null,
  ) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
      if (modelClass.isAssignableFrom(SettingsViewModel::class.java)) {
        return SettingsViewModel(
          appContext.applicationContext,
          settingsRepository,
          libraryRepository,
          animeRepository,
          downloadRepository,
          comicDownloadRepository,
        ) as T
      }
      throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
    }
  }
}
