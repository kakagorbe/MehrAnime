package com.example.data.local

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.domain.model.AppAudioLanguage
import com.example.domain.model.AppFontStyle
import com.example.domain.model.AppLanguage
import com.example.domain.model.AppThemeMode
import com.example.domain.model.DefaultStreamQuality
import com.example.domain.model.DownloadLocation
import com.example.domain.model.NumberFormatMode
import com.example.domain.model.UserSettings
import com.example.domain.repository.SettingsRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map

private val Context.settingsDataStore: DataStore<Preferences> by
  preferencesDataStore(name = "mehr_anime_settings")

class SettingsDataStoreRepository(private val context: Context) : SettingsRepository {

  private object Keys {
    val THEME_MODE = stringPreferencesKey("theme_mode")
    val FONT_STYLE = stringPreferencesKey("font_style")
    val LANGUAGE = stringPreferencesKey("app_language")
    val NUMBER_FORMAT = stringPreferencesKey("number_format_mode")
    val DEFAULT_QUALITY = stringPreferencesKey("default_stream_quality")
    // 1.0.11: preferred anime audio language ("ja" / "en").
    val AUDIO_LANGUAGE = stringPreferencesKey("audio_language")
    val AUTO_PLAY_NEXT = booleanPreferencesKey("auto_play_next_episode")
    // 1.0.5 (group E): auto-skip openings/endings. Only the field is
    // added here — the Settings screen toggle is group H's.
    val AUTO_SKIP_OPENINGS = booleanPreferencesKey("auto_skip_openings")
    val ENABLE_SUBTITLES_BY_DEFAULT = booleanPreferencesKey("enable_subtitles_by_default")
    val DATA_SAVER = booleanPreferencesKey("data_saver_enabled")
    // 1.0.5 (group H): per-source playback toggles (generic, no brand names).
    val PLAYBACK_SOURCE_1_ENABLED = booleanPreferencesKey("playback_source_1_enabled")
    val PLAYBACK_SOURCE_2_ENABLED = booleanPreferencesKey("playback_source_2_enabled")
    val PLAYBACK_SOURCE_3_ENABLED = booleanPreferencesKey("playback_source_3_enabled")
    // 1.0.25: source 4 = AniVault.
    val PLAYBACK_SOURCE_4_ENABLED = booleanPreferencesKey("playback_source_4_enabled")
    val SUBTITLE_FONT_SIZE = floatPreferencesKey("subtitle_font_size")
    val PLAYBACK_SPEED = floatPreferencesKey("playback_speed")
    val SUBTITLE_TEXT_COLOR = stringPreferencesKey("subtitle_text_color")
    val SUBTITLE_BACKGROUND = stringPreferencesKey("subtitle_background")
    // 1.0.60: the subtitle fields that lived in the player-local store.
    val SUBTITLE_FONT_FAMILY = stringPreferencesKey("subtitle_font_family")
    val SUBTITLE_BOLD = booleanPreferencesKey("subtitle_bold")
    val SUBTITLE_VERTICAL_POSITION = stringPreferencesKey("subtitle_vertical_position")
    val SUBTITLE_OFFSET_MS = longPreferencesKey("subtitle_offset_ms")
    val SUBTITLE_MAX_LINE_MS = longPreferencesKey("subtitle_max_line_ms")
    // 1.0.18: where finished downloads go ("private" by default).
    val DOWNLOAD_LOCATION = stringPreferencesKey("download_location")
    // 1.0.18: SAF tree URI of the user-picked download folder, if any.
    val CUSTOM_DOWNLOAD_FOLDER_URI = stringPreferencesKey("custom_download_folder_uri")
    // Private-proxy backup address (four Cloudflare-blocked sources
    // only); same key older versions used, so a saved address lives.
    val ADULT_PROXY_ADDRESS = stringPreferencesKey("adult_proxy_address")
  }

  override val settingsFlow: Flow<UserSettings> =
    context.settingsDataStore.data
      .catch {
        // m-P14: a corrupt/odd DataStore read must not crash the app; fall back to defaults
        // for any failure, not only IOException.
        emit(emptyPreferences())
      }
      .map { prefs ->
        UserSettings(
          themeMode = AppThemeMode.fromStorageKey(prefs[Keys.THEME_MODE]),
          fontStyle = AppFontStyle.fromStorageKey(prefs[Keys.FONT_STYLE]),
          language = AppLanguage.fromStorageKey(prefs[Keys.LANGUAGE]),
          numberFormatMode = NumberFormatMode.fromStorageKey(prefs[Keys.NUMBER_FORMAT]),
          defaultQuality = DefaultStreamQuality.fromStorageKey(prefs[Keys.DEFAULT_QUALITY]),
          audioLanguage = AppAudioLanguage.fromStorageKey(prefs[Keys.AUDIO_LANGUAGE]),
          autoPlayNextEpisode = prefs[Keys.AUTO_PLAY_NEXT] ?: true,
          autoSkipOpenings = prefs[Keys.AUTO_SKIP_OPENINGS] ?: false,
          enableSubtitlesByDefault = prefs[Keys.ENABLE_SUBTITLES_BY_DEFAULT] ?: true,
          dataSaverEnabled = prefs[Keys.DATA_SAVER] ?: false,
          playbackSource1Enabled = prefs[Keys.PLAYBACK_SOURCE_1_ENABLED] ?: true,
          playbackSource2Enabled = prefs[Keys.PLAYBACK_SOURCE_2_ENABLED] ?: true,
          playbackSource3Enabled = prefs[Keys.PLAYBACK_SOURCE_3_ENABLED] ?: true,
          playbackSource4Enabled = prefs[Keys.PLAYBACK_SOURCE_4_ENABLED] ?: true,
          // m-P12: clamp the persisted font size into the supported range on load.
          subtitleFontSizeSp = (prefs[Keys.SUBTITLE_FONT_SIZE] ?: 18f).coerceIn(14f, 28f),
          playbackSpeed = (prefs[Keys.PLAYBACK_SPEED] ?: 1.0f).coerceIn(0.5f, 2.0f),
          subtitleTextColorName = prefs[Keys.SUBTITLE_TEXT_COLOR] ?: "WHITE",
          subtitleBackgroundName = prefs[Keys.SUBTITLE_BACKGROUND] ?: "TRANSLUCENT",
          // 1.0.60: consolidated from the player-local store.
          subtitleFontFamilyName = prefs[Keys.SUBTITLE_FONT_FAMILY] ?: "DEFAULT",
          subtitleBold = prefs[Keys.SUBTITLE_BOLD] ?: false,
          subtitleVerticalPositionName = prefs[Keys.SUBTITLE_VERTICAL_POSITION] ?: "DEFAULT",
          subtitleOffsetMs = (prefs[Keys.SUBTITLE_OFFSET_MS] ?: 0L).coerceIn(-10_000L, 10_000L),
          maxLineDurationMs = (prefs[Keys.SUBTITLE_MAX_LINE_MS] ?: 5_000L).coerceIn(2_000L, 8_000L),
          downloadLocation = DownloadLocation.fromStorageKey(prefs[Keys.DOWNLOAD_LOCATION]),
          customDownloadFolderUri = prefs[Keys.CUSTOM_DOWNLOAD_FOLDER_URI],
          adultProxyAddress = prefs[Keys.ADULT_PROXY_ADDRESS] ?: "103.237.102.191:11111",
        )
      }

  override suspend fun updateThemeMode(themeMode: AppThemeMode) {
    context.settingsDataStore.edit { prefs -> prefs[Keys.THEME_MODE] = themeMode.storageKey }
  }

  override suspend fun updateFontStyle(fontStyle: AppFontStyle) {
    context.settingsDataStore.edit { prefs -> prefs[Keys.FONT_STYLE] = fontStyle.storageKey }
  }

  override suspend fun updateLanguage(language: AppLanguage) {
    context.settingsDataStore.edit { prefs -> prefs[Keys.LANGUAGE] = language.storageKey }
  }

  override suspend fun updateNumberFormatMode(mode: NumberFormatMode) {
    context.settingsDataStore.edit { prefs -> prefs[Keys.NUMBER_FORMAT] = mode.storageKey }
  }

  override suspend fun updateDefaultQuality(quality: DefaultStreamQuality) {
    context.settingsDataStore.edit { prefs -> prefs[Keys.DEFAULT_QUALITY] = quality.storageKey }
  }

  // 1.0.11: preferred anime audio language.
  override suspend fun updateAudioLanguage(language: AppAudioLanguage) {
    context.settingsDataStore.edit { prefs -> prefs[Keys.AUDIO_LANGUAGE] = language.storageKey }
  }

  override suspend fun updateAutoPlayNextEpisode(enabled: Boolean) {
    context.settingsDataStore.edit { prefs -> prefs[Keys.AUTO_PLAY_NEXT] = enabled }
  }

  // 1.0.5 (group E): auto-skip openings/endings in the player.
  override suspend fun updateAutoSkipOpenings(enabled: Boolean) {
    context.settingsDataStore.edit { prefs -> prefs[Keys.AUTO_SKIP_OPENINGS] = enabled }
  }

  // 1.0.5 (group H): per-source playback toggles.
  override suspend fun updatePlaybackSource1Enabled(enabled: Boolean) {
    context.settingsDataStore.edit { prefs -> prefs[Keys.PLAYBACK_SOURCE_1_ENABLED] = enabled }
  }

  override suspend fun updatePlaybackSource2Enabled(enabled: Boolean) {
    context.settingsDataStore.edit { prefs -> prefs[Keys.PLAYBACK_SOURCE_2_ENABLED] = enabled }
  }

  override suspend fun updatePlaybackSource3Enabled(enabled: Boolean) {
    context.settingsDataStore.edit { prefs -> prefs[Keys.PLAYBACK_SOURCE_3_ENABLED] = enabled }
  }

  // 1.0.25: source 4 = AniVault.
  override suspend fun updatePlaybackSource4Enabled(enabled: Boolean) {
    context.settingsDataStore.edit { prefs -> prefs[Keys.PLAYBACK_SOURCE_4_ENABLED] = enabled }
  }

  override suspend fun updateEnableSubtitlesByDefault(enabled: Boolean) {
    context.settingsDataStore.edit { prefs -> prefs[Keys.ENABLE_SUBTITLES_BY_DEFAULT] = enabled }
  }

  override suspend fun updateDataSaverEnabled(enabled: Boolean) {
    context.settingsDataStore.edit { prefs -> prefs[Keys.DATA_SAVER] = enabled }
  }

  override suspend fun updateSubtitleFontSize(sizeSp: Float) {
    context.settingsDataStore.edit { prefs ->
      prefs[Keys.SUBTITLE_FONT_SIZE] = sizeSp.coerceIn(14f, 28f)
    }
  }

  override suspend fun updatePlaybackSpeed(speed: Float) {
    context.settingsDataStore.edit { prefs ->
      prefs[Keys.PLAYBACK_SPEED] = speed.coerceIn(0.5f, 2.0f)
    }
  }

  override suspend fun updateSubtitleTextColor(colorName: String) {
    context.settingsDataStore.edit { prefs -> prefs[Keys.SUBTITLE_TEXT_COLOR] = colorName }
  }

  override suspend fun updateSubtitleBackground(backgroundName: String) {
    context.settingsDataStore.edit { prefs -> prefs[Keys.SUBTITLE_BACKGROUND] = backgroundName }
  }

  // 1.0.60: the subtitle fields consolidated from the player-local store.
  override suspend fun updateSubtitleFontFamily(fontFamilyName: String) {
    context.settingsDataStore.edit { prefs -> prefs[Keys.SUBTITLE_FONT_FAMILY] = fontFamilyName }
  }

  override suspend fun updateSubtitleBold(bold: Boolean) {
    context.settingsDataStore.edit { prefs -> prefs[Keys.SUBTITLE_BOLD] = bold }
  }

  override suspend fun updateSubtitleVerticalPosition(positionName: String) {
    context.settingsDataStore.edit { prefs -> prefs[Keys.SUBTITLE_VERTICAL_POSITION] = positionName }
  }

  override suspend fun updateSubtitleOffsetMs(offsetMs: Long) {
    context.settingsDataStore.edit { prefs ->
      prefs[Keys.SUBTITLE_OFFSET_MS] = offsetMs.coerceIn(-10_000L, 10_000L)
    }
  }

  override suspend fun updateSubtitleMaxLineMs(maxLineMs: Long) {
    context.settingsDataStore.edit { prefs ->
      prefs[Keys.SUBTITLE_MAX_LINE_MS] = maxLineMs.coerceIn(2_000L, 8_000L)
    }
  }

  // 1.0.18: where finished downloads are placed.
  override suspend fun updateDownloadLocation(location: DownloadLocation) {
    context.settingsDataStore.edit { prefs -> prefs[Keys.DOWNLOAD_LOCATION] = location.storageKey }
  }

  // 1.0.18: SAF tree URI of the custom download folder (null clears it).
  override suspend fun updateCustomDownloadFolderUri(uriString: String?) {
    context.settingsDataStore.edit { prefs ->
      if (uriString.isNullOrBlank()) prefs.remove(Keys.CUSTOM_DOWNLOAD_FOLDER_URI)
      else prefs[Keys.CUSTOM_DOWNLOAD_FOLDER_URI] = uriString
    }
  }

}
