package com.screenlake.data.repository

import com.screenlake.data.database.dao.ScreenshotZipDao
import com.screenlake.data.database.entity.ScreenshotZipEntity
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Zip files waiting to be uploaded. Split out of GeneralOperationsRepository (AC-1564) with no
 * change in behavior.
 */
interface ScreenshotZipRepository {

    fun insertScreenshotZip(screenshotZip: ScreenshotZipEntity)

    fun deleteScreenshotZip(screenshotZip: ScreenshotZipEntity)

    suspend fun deleteZip(id: Int)

    suspend fun getZipCount(): Int

    suspend fun getZipsToUpload(): List<ScreenshotZipEntity>

    suspend fun deleteAll()
}

@Singleton
class RoomScreenshotZipRepository @Inject constructor(private val screenshotZipDao: ScreenshotZipDao) :
    ScreenshotZipRepository {

    override fun insertScreenshotZip(screenshotZip: ScreenshotZipEntity) {
        screenshotZipDao.insertZipObj(screenshotZip)
    }

    override fun deleteScreenshotZip(screenshotZip: ScreenshotZipEntity) {
        screenshotZipDao.deleteZipObjSync(screenshotZip)
    }

    override suspend fun deleteZip(id: Int) {
        screenshotZipDao.delete(id)
    }

    override suspend fun getZipCount(): Int = screenshotZipDao.getZipCount()

    override suspend fun getZipsToUpload(): List<ScreenshotZipEntity> = screenshotZipDao.getAllZipObjs()

    override suspend fun deleteAll() {
        screenshotZipDao.nukeTable()
    }
}
