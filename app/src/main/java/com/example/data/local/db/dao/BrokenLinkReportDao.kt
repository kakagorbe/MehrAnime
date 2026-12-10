package com.example.data.local.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import com.example.data.local.db.entity.BrokenLinkReportEntity
import kotlinx.coroutines.flow.Flow

/**
 * "Broken link" reports (table `broken_link_reports`): the local
 * record of every report; delivery to Amin on Telegram is queued
 * separately by ReportSender. Only [insert] is called today, from
 * [com.example.domain.repository.AnimeRepository.reportBrokenLink];
 * the read/delete methods exist for a future management screen.
 */
@Dao
interface BrokenLinkReportDao {

  @Insert
  suspend fun insert(report: BrokenLinkReportEntity): Long

  @Query("SELECT * FROM broken_link_reports ORDER BY reportedAtEpochMs DESC")
  fun observeAll(): Flow<List<BrokenLinkReportEntity>>

  @Query("SELECT * FROM broken_link_reports ORDER BY reportedAtEpochMs DESC")
  suspend fun getAll(): List<BrokenLinkReportEntity>

  @Query("DELETE FROM broken_link_reports WHERE id = :id")
  suspend fun deleteById(id: Long)
}
