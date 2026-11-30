package com.farminos.print.queue

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

enum class PrintJobState {
    PENDING_PREVIEW,
    PENDING,
    RENDERING,
    WAITING,
    CONNECTING,
    PRINTING,
    COMPLETED,
    RETRYING,
    FAILED,
    CANCELLED,
}

@Entity(tableName = "print_jobs")
data class PrintJobEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val sourcePath: String,
    val sourceUri: String? = null,
    val printerId: String,
    val copies: Int = 1,
    val paperWidthMm: Int = 0,
    val state: String = PrintJobState.PENDING.name,
    val retryCount: Int = 0,
    val maxRetries: Int = 3,
    val errorMessage: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val contentHash: String? = null,
)

@Dao
interface PrintJobDao {
    @Insert
    suspend fun insert(job: PrintJobEntity): Long

    @Update
    suspend fun update(job: PrintJobEntity)

    @Query("SELECT * FROM print_jobs WHERE id = :id")
    suspend fun getById(id: Long): PrintJobEntity?

    @Query(
        """
        SELECT * FROM print_jobs
        WHERE state IN (:states)
        ORDER BY createdAt ASC
        LIMIT 1
        """,
    )
    suspend fun getNextJob(states: List<String>): PrintJobEntity?

    @Query("SELECT COUNT(*) FROM print_jobs WHERE state IN (:states)")
    fun observeActiveCount(states: List<String>): Flow<Int>

    @Query("SELECT * FROM print_jobs ORDER BY createdAt DESC LIMIT 50")
    fun observeRecentJobs(): Flow<List<PrintJobEntity>>

    @Query("SELECT * FROM print_jobs WHERE contentHash = :hash AND state NOT IN ('FAILED', 'CANCELLED', 'COMPLETED') LIMIT 1")
    suspend fun findActiveByHash(hash: String): PrintJobEntity?

    @Query("UPDATE print_jobs SET state = :state, updatedAt = :updatedAt, errorMessage = :error WHERE id = :id")
    suspend fun updateState(
        id: Long,
        state: String,
        updatedAt: Long = System.currentTimeMillis(),
        error: String? = null,
    )

    @Query("DELETE FROM print_jobs WHERE state = 'COMPLETED' AND createdAt < :before")
    suspend fun purgeCompleted(before: Long)

    @Query("SELECT * FROM print_jobs WHERE state IN ('COMPLETED', 'FAILED', 'CANCELLED') AND updatedAt < :before")
    suspend fun getOldTerminalJobs(before: Long): List<PrintJobEntity>

    @Query("DELETE FROM print_jobs WHERE id = :id")
    suspend fun deleteById(id: Long)
}
