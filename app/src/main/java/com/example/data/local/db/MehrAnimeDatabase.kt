package com.example.data.local.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.example.data.local.db.dao.BrokenLinkReportDao
import com.example.data.local.db.dao.ComicChapterProgressDao
import com.example.data.local.db.dao.ComicContinueReadingDao
import com.example.data.local.db.dao.ComicDownloadDao
import com.example.data.local.db.dao.ContinueWatchingDao
import com.example.data.local.db.dao.DownloadDao
import com.example.data.local.db.dao.EpisodeProgressDao
import com.example.data.local.db.dao.TitleMappingDao
import com.example.data.local.db.dao.WatchlistDao
import com.example.data.local.db.entity.BrokenLinkReportEntity
import com.example.data.local.db.entity.ComicChapterProgressEntity
import com.example.data.local.db.entity.ComicContinueReadingEntity
import com.example.data.local.db.entity.ComicDownloadEntity
import com.example.data.local.db.entity.ContinueWatchingItemEntity
import com.example.data.local.db.entity.DownloadItemEntity
import com.example.data.local.db.entity.EpisodeProgressEntity
import com.example.data.local.db.entity.TitleMappingEntity
import com.example.data.local.db.entity.WatchlistItemEntity

@Database(
  entities =
    [
      WatchlistItemEntity::class,
      ContinueWatchingItemEntity::class,
      TitleMappingEntity::class,
      DownloadItemEntity::class,
      // 1.0.2: per-episode playback progress (new table).
      EpisodeProgressEntity::class,
      // 1.0.2: "broken link" reports (new table, local only).
      BrokenLinkReportEntity::class,
      // 1.0.71: comics reading progress (two new tables).
      ComicContinueReadingEntity::class,
      ComicChapterProgressEntity::class,
      // fix220: comic chapter downloads (one new table).
      ComicDownloadEntity::class,
    ],
  version = 9,
  exportSchema = false,
)
abstract class MehrAnimeDatabase : RoomDatabase() {

  abstract fun watchlistDao(): WatchlistDao

  abstract fun continueWatchingDao(): ContinueWatchingDao

  abstract fun titleMappingDao(): TitleMappingDao

  abstract fun downloadDao(): DownloadDao

  // 1.0.2: per-episode progress DAO.
  abstract fun episodeProgressDao(): EpisodeProgressDao

  // 1.0.2: "broken link" reports DAO.
  abstract fun brokenLinkReportDao(): BrokenLinkReportDao

  // 1.0.71: comics progress DAOs (Library history + chapter ticks).
  abstract fun comicContinueReadingDao(): ComicContinueReadingDao

  abstract fun comicChapterProgressDao(): ComicChapterProgressDao

  // fix220: comic chapter downloads DAO (own queue, own table).
  abstract fun comicDownloadDao(): ComicDownloadDao

  companion object {
    private const val DATABASE_NAME = "mehr_anime.db"

    val MIGRATION_1_2 =
      object : Migration(1, 2) {
        override fun migrate(db: SupportSQLiteDatabase) {
          db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `downloads` (
              `id` TEXT NOT NULL,
              `animeId` INTEGER NOT NULL,
              `animeTitle` TEXT NOT NULL,
              `coverImageUrl` TEXT,
              `episodeNumber` INTEGER NOT NULL,
              `episodeTitle` TEXT NOT NULL,
              `qualityLabel` TEXT NOT NULL,
              `audioType` TEXT NOT NULL,
              `sourceName` TEXT NOT NULL,
              `streamUrl` TEXT NOT NULL,
              `referer` TEXT NOT NULL,
              `userAgent` TEXT NOT NULL,
              `localFilePath` TEXT,
              `downloadedBytes` INTEGER NOT NULL,
              `totalBytes` INTEGER NOT NULL,
              `progressPercent` INTEGER NOT NULL,
              `status` TEXT NOT NULL,
              `errorMessage` TEXT,
              `createdAtEpochMs` INTEGER NOT NULL,
              `updatedAtEpochMs` INTEGER NOT NULL,
              PRIMARY KEY(`id`)
            )
            """.trimIndent()
          )
          db.execSQL("CREATE INDEX IF NOT EXISTS `index_downloads_animeId` ON `downloads` (`animeId`)")
          db.execSQL("CREATE INDEX IF NOT EXISTS `index_downloads_status` ON `downloads` (`status`)")
        }
      }

    /**
     * 1.0.2: adds the new `episode_progress` table only. This is the safe
     * migration shape for this app: it touches no existing table and deletes
     * no data — users upgrading from v2 keep their watchlist, continue
     * watching, title mappings and downloads untouched, and the new table
     * simply starts empty. (A destructive fallback was deliberately NOT
     * used: losing the library on upgrade would be worse than a new empty
     * table.) Follows the same CREATE TABLE IF NOT EXISTS + index style as
     * MIGRATION_1_2.
     */
    val MIGRATION_2_3 =
      object : Migration(2, 3) {
        override fun migrate(db: SupportSQLiteDatabase) {
          db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `episode_progress` (
              `animeId` INTEGER NOT NULL,
              `seasonNumber` INTEGER NOT NULL,
              `episodeNumber` INTEGER NOT NULL,
              `positionMs` INTEGER NOT NULL,
              `durationMs` INTEGER NOT NULL,
              `updatedAtEpochMs` INTEGER NOT NULL,
              PRIMARY KEY(`animeId`, `seasonNumber`, `episodeNumber`)
            )
            """.trimIndent()
          )
          db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_episode_progress_animeId` " +
              "ON `episode_progress` (`animeId`)"
          )
          db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_episode_progress_animeId_updatedAtEpochMs` " +
              "ON `episode_progress` (`animeId`, `updatedAtEpochMs`)"
          )
        }
      }

    /**
     * 1.0.2: adds the new `broken_link_reports` table only. Same safe shape
     * as MIGRATION_2_3: it touches no existing table and deletes no data —
     * users upgrading from v3 keep everything, and the new table simply
     * starts empty.
     */
    val MIGRATION_3_4 =
      object : Migration(3, 4) {
        override fun migrate(db: SupportSQLiteDatabase) {
          db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `broken_link_reports` (
              `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
              `animeId` INTEGER NOT NULL,
              `animeTitle` TEXT NOT NULL,
              `seasonNumber` INTEGER,
              `episodeNumber` INTEGER NOT NULL,
              `sourceName` TEXT,
              `streamUrl` TEXT,
              `reportedAtEpochMs` INTEGER NOT NULL
            )
            """.trimIndent()
          )
          db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_broken_link_reports_animeId` " +
              "ON `broken_link_reports` (`animeId`)"
          )
          db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_broken_link_reports_reportedAtEpochMs` " +
              "ON `broken_link_reports` (`reportedAtEpochMs`)"
          )
        }
      }

    /**
     * 1.0.5: adds the `libraryStatus` column to `watchlist_items` only.
     * The FIRST ALTER on an existing table: MIGRATION_2_3 / MIGRATION_3_4
     * only CREATE TABLE new tables and never ALTER one. Same incremental
     * pattern otherwise — one additive ALTER TABLE, no table is rebuilt
     * and no row is deleted — users upgrading from v4 keep their whole
     * watchlist, and every existing row reads as 'PLANNING' (the NOT
     * NULL DEFAULT). No destructive fallback is used anywhere: losing
     * the library on upgrade would be worse than a default status.
     */
    val MIGRATION_4_5 =
      object : Migration(4, 5) {
        override fun migrate(db: SupportSQLiteDatabase) {
          db.execSQL(
            "ALTER TABLE `watchlist_items` " +
              "ADD COLUMN `libraryStatus` TEXT NOT NULL DEFAULT 'PLANNING'"
          )
        }
      }

    /**
     * 1.0.11: adds the `filmjooSlug` column to `title_mappings` only.
     * Same incremental pattern as MIGRATION_4_5 — one additive ALTER
     * TABLE, no table is rebuilt and no row is deleted — users
     * upgrading from v5 keep their whole library, and every existing
     * row reads as null (no slug saved yet; the next search saves one).
     * No destructive fallback is used anywhere: losing the library on
     * upgrade would be worse than a null column.
     */
    val MIGRATION_5_6 =
      object : Migration(5, 6) {
        override fun migrate(db: SupportSQLiteDatabase) {
          db.execSQL(
            "ALTER TABLE `title_mappings` ADD COLUMN `filmjooSlug` TEXT"
          )
        }
      }

    /**
     * 1.0.70: adds the `subtitleUrl` column to `downloads` only.
     * Same incremental pattern as MIGRATION_5_6 — one additive ALTER
     * TABLE, no table is rebuilt and no row is deleted — users
     * upgrading from v6 keep their whole library and their downloads,
     * and every existing row reads as null (no separate subtitle saved
     * yet; the next enqueue saves one). No destructive fallback is
     * used anywhere: losing the library on upgrade would be worse
     * than a null column.
     */
    val MIGRATION_6_7 =
      object : Migration(6, 7) {
        override fun migrate(db: SupportSQLiteDatabase) {
          db.execSQL(
            "ALTER TABLE `downloads` ADD COLUMN `subtitleUrl` TEXT"
          )
        }
      }

    /**
     * 1.0.71: adds the two comics progress tables only. Same safe
     * shape as MIGRATION_2_3: no existing table is touched and no
     * row is deleted — users upgrading from v7 keep their whole
     * library and downloads, and the comics tables start empty.
     * The CREATE TABLE text and index names mirror the entities
     * exactly (exportSchema=false, so Room verifies the identity
     * hash against them on upgrade).
     */
    val MIGRATION_7_8 =
      object : Migration(7, 8) {
        override fun migrate(db: SupportSQLiteDatabase) {
          db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `comic_continue_reading` (
              `comicId` TEXT NOT NULL,
              `title` TEXT NOT NULL,
              `coverUrl` TEXT,
              `chapterId` TEXT NOT NULL,
              `chapterTitle` TEXT NOT NULL,
              `pageIndex` INTEGER NOT NULL,
              `pageCount` INTEGER NOT NULL,
              `updatedAtEpochMs` INTEGER NOT NULL,
              PRIMARY KEY(`comicId`)
            )
            """.trimIndent()
          )
          db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `comic_chapter_progress` (
              `comicId` TEXT NOT NULL,
              `chapterId` TEXT NOT NULL,
              `pageIndex` INTEGER NOT NULL,
              `pageCount` INTEGER NOT NULL,
              `updatedAtEpochMs` INTEGER NOT NULL,
              PRIMARY KEY(`comicId`, `chapterId`)
            )
            """.trimIndent()
          )
          db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_comic_chapter_progress_comicId` " +
              "ON `comic_chapter_progress` (`comicId`)"
          )
          db.execSQL(
            "CREATE INDEX IF NOT EXISTS " +
              "`index_comic_chapter_progress_comicId_updatedAtEpochMs` " +
              "ON `comic_chapter_progress` (`comicId`, `updatedAtEpochMs`)"
          )
        }
      }

    /**
     * fix220: adds the `comic_downloads` table only. Same safe
     * shape as MIGRATION_7_8: no existing table is touched and no
     * row is deleted — users upgrading from v8 keep their whole
     * library, video downloads and comic progress, and the comic
     * downloads table starts empty. The CREATE TABLE text and
     * index names mirror ComicDownloadEntity exactly
     * (exportSchema=false, so Room verifies the identity hash
     * against them on upgrade).
     */
    val MIGRATION_8_9 =
      object : Migration(8, 9) {
        override fun migrate(db: SupportSQLiteDatabase) {
          db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `comic_downloads` (
              `id` TEXT NOT NULL,
              `comicId` TEXT NOT NULL,
              `chapterId` TEXT NOT NULL,
              `comicTitle` TEXT NOT NULL,
              `chapterTitle` TEXT NOT NULL,
              `chapterNumber` REAL NOT NULL,
              `coverUrl` TEXT,
              `comicType` TEXT NOT NULL,
              `comicCountry` TEXT NOT NULL,
              `comicStatus` TEXT NOT NULL,
              `localDirPath` TEXT,
              `downloadedPages` INTEGER NOT NULL,
              `totalPages` INTEGER NOT NULL,
              `downloadedBytes` INTEGER NOT NULL,
              `progressPercent` INTEGER NOT NULL,
              `status` TEXT NOT NULL,
              `errorMessage` TEXT,
              `createdAtEpochMs` INTEGER NOT NULL,
              `updatedAtEpochMs` INTEGER NOT NULL,
              PRIMARY KEY(`id`)
            )
            """.trimIndent()
          )
          db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_comic_downloads_comicId` " +
              "ON `comic_downloads` (`comicId`)"
          )
          db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_comic_downloads_status` " +
              "ON `comic_downloads` (`status`)"
          )
          db.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS " +
              "`index_comic_downloads_comicId_chapterId` " +
              "ON `comic_downloads` (`comicId`, `chapterId`)"
          )
        }
      }

    @Volatile private var instance: MehrAnimeDatabase? = null

    fun getInstance(context: Context): MehrAnimeDatabase {
      return instance
        ?: synchronized(this) {
          instance
            ?: Room.databaseBuilder(
                context.applicationContext,
                MehrAnimeDatabase::class.java,
                DATABASE_NAME,
              )
              .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9)
              .build()
              .also { instance = it }
        }
    }
  }
}
