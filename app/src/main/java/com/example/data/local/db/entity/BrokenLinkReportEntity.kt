package com.example.data.local.db.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * 1.0.2: a user report that an episode would not play ("گزارش لینک خراب").
 *
 * The row is the on-device record; the same report is also queued by
 * ReportSender for delivery to Amin on Telegram via the subscription
 * Worker. [sourceName] is internal only: it records which source was
 * active when playback failed, and must never be shown in the UI
 * (source names are not named in the app).
 */
@Entity(
  tableName = "broken_link_reports",
  indices = [
    Index(value = ["animeId"]),
    Index(value = ["reportedAtEpochMs"]),
  ],
)
data class BrokenLinkReportEntity(
  @PrimaryKey(autoGenerate = true) val id: Long = 0L,
  val animeId: Int,
  val animeTitle: String,
  val seasonNumber: Int?,
  val episodeNumber: Int,
  val sourceName: String?,
  val streamUrl: String?,
  val reportedAtEpochMs: Long = System.currentTimeMillis(),
)
