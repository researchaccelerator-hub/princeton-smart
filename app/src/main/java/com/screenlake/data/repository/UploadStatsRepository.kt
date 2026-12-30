package com.screenlake.data.repository

import com.screenlake.data.database.dao.UploadDailyDao
import com.screenlake.data.database.dao.UploadHistoryDao
import com.screenlake.data.database.entity.UploadDailyEntity
import com.screenlake.data.database.entity.UploadHistoryEntity
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Upload counts per day and in total, shown on the Stats screen. Split out of
 * GeneralOperationsRepository (AC-1564) with no change in behavior.
 */
interface UploadStatsRepository {

    suspend fun getUploadDaily(id: String): UploadDailyEntity

    suspend fun getUploadTotal(): UploadHistoryEntity

    suspend fun upsertDaily(uploadDaily: UploadDailyEntity)

    suspend fun upsertHistory(uploadHistory: UploadHistoryEntity)
}

@Singleton
class RoomUploadStatsRepository @Inject constructor(
    private val uploadDailyDao: UploadDailyDao,
    private val uploadHistoryDao: UploadHistoryDao
) : UploadStatsRepository {

    override suspend fun getUploadDaily(id: String): UploadDailyEntity = uploadDailyDao.get(id)

    override suspend fun getUploadTotal(): UploadHistoryEntity = uploadHistoryDao.get()

    override suspend fun upsertDaily(uploadDaily: UploadDailyEntity) {
        uploadDailyDao.upsert(uploadDaily)
    }

    override suspend fun upsertHistory(uploadHistory: UploadHistoryEntity) {
        uploadHistoryDao.upsert(uploadHistory)
    }
}
