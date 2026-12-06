package com.ytloader.app.data

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Upsert
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * A-03: очередь загрузок в SQLite. Одна строка на задачу — экран и сервис читают её целиком;
 * история попыток лежит отдельно и пишется только при старте/остановке, а не на каждом проценте.
 *
 * Прогресс по-прежнему хранится в памяти отдельным потоком (P-01/P-02), в базу пишутся
 * только чекпойнты — смена статуса, этапа и итог попытки.
 */
@Entity(tableName = "tasks")
data class TaskEntity(
    @PrimaryKey val id: String,
    val url: String,
    val title: String,
    val thumbnail: String?,
    val platform: String,
    val quality: String,
    val selector: String,
    val audioOnly: Boolean,
    val section: String?,
    val infoJson: String?,
    val folder: String?,
    val prefix: String?,
    val referer: String?,
    val startAt: Long,
    val job: String?,
    val status: String,
    val attempt: Int,
    val pendingDest: String?,
    val destinationError: Boolean,
    /** JSON-массив недоступных остатков назначения */
    val deferredDestinations: String,
    val savingSource: String?,
    val interruptedResume: Boolean,
    val stage: String,
    val progress: Float,
    val partProgress: Float,
    val part: Int,
    val parts: Int,
    val downloaded: Long,
    val total: Long,
    val speed: String,
    val speedBps: Long,
    val eta: Long,
    val fragment: String,
    val connections: Int,
    val message: String,
    val createdAt: Long,
    val startedAt: Long,
    val finishedAt: Long,
    val fileSize: Long,
    val resultUri: String?,
    val mime: String?,
    val savedPath: String?,
    val error: String?,
    val noSubs: Boolean,
    val allowMetered: Boolean,
    val expectedSize: Long,
    val actual: String?,
    val preciseCut: Boolean,
    val userAgent: String?,
    val wait: String,
    val sequentialBatch: String?,
    val preferredHeight: Int,
    val allowBestFallback: Boolean,
    /** JSON-массив доступных высот после отказа «формат недоступен» */
    val availableHeights: String,
    val speedLimitKbps: Int = 0,
    val requireWifi: Boolean = false,
    val requireCharging: Boolean = false,
    val windowStartHour: Int = -1,
    val windowEndHour: Int = -1,
    val fileMissing: Boolean = false,
    val targetSizeMb: Int = 0,
    val originalSizeBytes: Long = 0L,
)

/** Одна попытка загрузки: когда началась, когда закончилась и чем. */
@Entity(
    tableName = "attempts",
    primaryKeys = ["taskId", "attempt"],
    foreignKeys = [
        ForeignKey(
            entity = TaskEntity::class,
            parentColumns = ["id"],
            childColumns = ["taskId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("taskId")],
)
data class AttemptEntity(
    val taskId: String,
    val attempt: Int,
    val startedAt: Long,
    /** 0 — попытка ещё идёт */
    val endedAt: Long,
    val status: String,
    val error: String?,
)

@Dao
interface QueueDao {
    @Query("SELECT * FROM tasks ORDER BY createdAt ASC")
    fun tasks(): List<TaskEntity>

    @Query("SELECT COUNT(*) FROM tasks")
    fun count(): Int

    @Upsert
    fun upsert(tasks: List<TaskEntity>)

    @Query("DELETE FROM tasks WHERE id IN (:ids)")
    fun delete(ids: List<String>)

    @Upsert
    fun upsertAttempt(attempt: AttemptEntity)

    @Query(
        "UPDATE attempts SET endedAt = :endedAt, status = :status, error = :error " +
            "WHERE taskId = :taskId AND attempt = :attempt AND endedAt = 0"
    )
    fun finishAttempt(taskId: String, attempt: Int, endedAt: Long, status: String, error: String?)

    @Query("SELECT * FROM attempts WHERE taskId = :taskId ORDER BY attempt")
    fun attempts(taskId: String): List<AttemptEntity>
}

@Entity(tableName = "subscriptions")
data class SubscriptionEntity(
    @PrimaryKey val id: String,
    val url: String,
    val title: String,
    val extractor: String,
    val autoDownload: Boolean,
    val enabled: Boolean,
    val intervalHours: Int,
    val lastCheckedAt: Long,
    val lastAddedCount: Int,
    val lastError: String?,
    val feedCursor: String? = null,
    val qualityPreset: String = "default",
    val maxPerCheck: Int = 2,
    val skipShorts: Boolean = true,
    val useSubfolder: Boolean = true,
    val baselineAt: Long = 0L,
    val seenKeys: String = "",
)

@Entity(tableName = "download_archive")
data class ArchiveEntity(
    @PrimaryKey val archiveKey: String,
    val url: String,
    val title: String,
    val addedAt: Long,
)

@Dao
interface SubscriptionDao {
    @Query("SELECT * FROM subscriptions ORDER BY title ASC")
    fun all(): List<SubscriptionEntity>

    @Upsert
    fun upsert(item: SubscriptionEntity)

    @Query("SELECT * FROM subscriptions WHERE id = :id")
    fun find(id: String): SubscriptionEntity?

    @Query("UPDATE subscriptions SET enabled = :enabled WHERE id = :id AND enabled != :enabled")
    fun setEnabled(id: String, enabled: Boolean)

    @Query("UPDATE subscriptions SET autoDownload = :auto WHERE id = :id AND autoDownload != :auto")
    fun setAutoDownload(id: String, auto: Boolean)

    @Query(
        "UPDATE subscriptions SET feedCursor = :cursor, seenKeys = :seenKeys, baselineAt = :baselineAt, " +
            "lastCheckedAt = :lastCheckedAt, title = :title, extractor = :extractor, lastError = NULL WHERE id = :id",
    )
    fun updateBaseline(
        id: String,
        cursor: String?,
        seenKeys: String,
        baselineAt: Long,
        lastCheckedAt: Long,
        title: String,
        extractor: String,
    )

    @Query("UPDATE subscriptions SET lastCheckedAt = :now, lastAddedCount = :count, lastError = :error WHERE id = :id")
    fun recordCheck(id: String, now: Long, count: Int, error: String?)

    @Query("UPDATE subscriptions SET intervalHours = :hours WHERE id = :id")
    fun setInterval(id: String, hours: Int)

    @Query("UPDATE subscriptions SET feedCursor = :cursor WHERE id = :id AND enabled = 1 AND autoDownload = 1 AND feedCursor IS :previous")
    fun advanceCursor(id: String, previous: String?, cursor: String): Int

    @Query("DELETE FROM subscriptions WHERE id = :id")
    fun delete(id: String)
}

@Dao
interface ArchiveDao {
    @Query("SELECT archiveKey FROM download_archive")
    fun allKeys(): List<String>

    @Query("SELECT COUNT(*) FROM download_archive WHERE archiveKey = :key")
    fun contains(key: String): Int

    @Upsert
    fun upsertAll(entries: List<ArchiveEntity>)
}

@Database(
    entities = [TaskEntity::class, AttemptEntity::class, SubscriptionEntity::class, ArchiveEntity::class],
    version = 4,
    exportSchema = false,
)
abstract class QueueDatabase : RoomDatabase() {
    abstract fun queue(): QueueDao
    abstract fun subscriptions(): SubscriptionDao
    abstract fun archive(): ArchiveDao

    companion object {
        const val FILE_NAME = "queue.db"

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE subscriptions ADD COLUMN qualityPreset TEXT NOT NULL DEFAULT 'default'")
                db.execSQL("ALTER TABLE subscriptions ADD COLUMN maxPerCheck INTEGER NOT NULL DEFAULT 2")
                db.execSQL("ALTER TABLE subscriptions ADD COLUMN skipShorts INTEGER NOT NULL DEFAULT 1")
                db.execSQL("ALTER TABLE subscriptions ADD COLUMN useSubfolder INTEGER NOT NULL DEFAULT 1")
                db.execSQL("ALTER TABLE subscriptions ADD COLUMN baselineAt INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE subscriptions ADD COLUMN seenKeys TEXT NOT NULL DEFAULT ''")
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE subscriptions ADD COLUMN feedCursor TEXT")
            }
        }

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_attempts_taskId` ON `attempts` (`taskId`)")
                db.execSQL("ALTER TABLE tasks ADD COLUMN speedLimitKbps INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE tasks ADD COLUMN requireWifi INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE tasks ADD COLUMN requireCharging INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE tasks ADD COLUMN windowStartHour INTEGER NOT NULL DEFAULT -1")
                db.execSQL("ALTER TABLE tasks ADD COLUMN windowEndHour INTEGER NOT NULL DEFAULT -1")
                db.execSQL("ALTER TABLE tasks ADD COLUMN fileMissing INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE tasks ADD COLUMN targetSizeMb INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE tasks ADD COLUMN originalSizeBytes INTEGER NOT NULL DEFAULT 0")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `subscriptions` (" +
                        "`id` TEXT NOT NULL, `url` TEXT NOT NULL, `title` TEXT NOT NULL, " +
                        "`extractor` TEXT NOT NULL, `autoDownload` INTEGER NOT NULL, " +
                        "`enabled` INTEGER NOT NULL, `intervalHours` INTEGER NOT NULL, " +
                        "`lastCheckedAt` INTEGER NOT NULL, `lastAddedCount` INTEGER NOT NULL, " +
                        "`lastError` TEXT, PRIMARY KEY(`id`))",
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `download_archive` (" +
                        "`archiveKey` TEXT NOT NULL, `url` TEXT NOT NULL, `title` TEXT NOT NULL, " +
                        "`addedAt` INTEGER NOT NULL, PRIMARY KEY(`archiveKey`))",
                )
            }
        }
    }
}
