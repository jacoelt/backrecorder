package com.backrecorderapp.data.db

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface SegmentDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(segment: SegmentEntity)

    @Update
    suspend fun update(segment: SegmentEntity)

    @Delete
    suspend fun delete(segment: SegmentEntity)

    @Query("SELECT * FROM segments ORDER BY startTime ASC")
    fun getAllSegments(): Flow<List<SegmentEntity>>

    @Query("SELECT COUNT(*) FROM segments")
    fun observeSegmentCount(): Flow<Int>

    @Query("SELECT * FROM segments WHERE id = :id")
    suspend fun getById(id: String): SegmentEntity?

    @Query("SELECT * FROM segments WHERE isComplete = 1 ORDER BY startTime ASC")
    suspend fun getCompleteSegments(): List<SegmentEntity>

    @Query("SELECT * FROM segments WHERE isComplete = 0")
    suspend fun getIncompleteSegments(): List<SegmentEntity>

    @Query("SELECT * FROM segments WHERE startTime <= :endTime AND (endTime >= :startTime OR isComplete = 0) ORDER BY startTime ASC")
    suspend fun getSegmentsInRange(startTime: Long, endTime: Long): List<SegmentEntity>

    @Query("SELECT * FROM segments WHERE isComplete = 1 AND cloudUploaded = 0 AND id NOT IN (:excludedIds) ORDER BY startTime DESC LIMIT 1")
    suspend fun getNewestPendingUpload(excludedIds: Collection<String>): SegmentEntity?

    @Query("SELECT * FROM segments WHERE isComplete = 1 AND cloudUploaded = 0 AND id NOT IN (:excludedIds) ORDER BY startTime ASC LIMIT 1")
    suspend fun getOldestPendingUpload(excludedIds: Collection<String>): SegmentEntity?
}
