package com.example.domain.repository

import com.example.domain.model.AppAudioLanguage
import com.example.domain.model.AppFontStyle
import com.example.domain.model.AppLanguage
import com.example.domain.model.AppThemeMode
import com.example.domain.model.DefaultStreamQuality
import com.example.domain.model.DownloadLocation
import com.example.domain.model.NumberFormatMode
import com.example.domain.model.UserSettings
import kotlinx.coroutines.flow.Flow

interface SettingsRepository {
  val settingsFlow: Flow<UserSettings>

  suspend fun updateThemeMode(themeMode: AppThemeMode)

  suspend fun updateFontStyle(fontStyle: AppFontStyle)

  suspend fun updateLanguage(language: AppLanguage)

  suspend fun updateNumberFormatMode(mode: NumberFormatMode)

  suspend fun updateDefaultQuality(quality: DefaultStreamQuality)

  // 1.0.11: preferred anime audio language (Japanese original by default).
  suspend fun updateAudioLanguage(language: AppAudioLanguage)

  suspend fun updateAutoPlayNextEpisode(enabled: Boolean)

  // 1.0.5 (group E): auto-skip openings/endings in the player.
  suspend fun updateAutoSkipOpenings(enabled: Boolean)

  // 1.0.5 (group H): per-source playback toggles (generic, no brand names).
  suspend fun updatePlaybackSource1Enabled(enabled: Boolean)

  suspend fun updatePlaybackSource2Enabled(enabled: Boolean)

  suspend fun updatePlaybackSource3Enabled(enabled: Boolean)

  // 1.0.25: source 4 = AniVault.
  suspend fun updatePlaybackSource4Enabled(enabled: Boolean)

  suspend fun updateEnableSubtitlesByDefault(enabled: Boolean)

  suspend fun updateDataSaverEnabled(enabled: Boolean)

  suspend fun updateSubtitleFontSize(sizeSp: Float)

  suspend fun updatePlaybackSpeed(speed: Float)

  suspend fun updateSubtitleTextColor(colorName: String)

  suspend fun updateSubtitleBackground(backgroundName: String)

  // 1.0.60: the subtitle style fields that lived in the player-local
  // store — now in the shared store, one store for the player panel
  // and the Settings popup.
  suspend fun updateSubtitleFontFamily(fontFamilyName: String)

  suspend fun updateSubtitleBold(bold: Boolean)

  suspend fun updateSubtitleVerticalPosition(positionName: String)

  suspend fun updateSubtitleOffsetMs(offsetMs: Long)

  // 1.0.60: longest one cue stays on screen (overlap fix), 2..8 s.
  suspend fun updateSubtitleMaxLineMs(maxLineMs: Long)

  // 1.0.18: where finished downloads are placed (private by default).
  suspend fun updateDownloadLocation(location: DownloadLocation)

  // 1.0.18: SAF tree URI of the custom download folder (null clears it).
  suspend fun updateCustomDownloadFolderUri(uriString: String?)

}
