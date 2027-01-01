package com.screenlake.data.repository

import com.screenlake.data.database.dao.UserDao
import com.screenlake.data.database.entity.UserEntity
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class UserRepository @Inject constructor(
    private val userDao: UserDao,
    private val captureState: CaptureStateRepository
) {

    suspend fun userExists() = userDao.userExists()

    suspend fun getUser() = userDao.getUser()

    /** Null when no participant is signed in. */
    suspend fun getUserOrNull(): UserEntity? = userDao.getUserOrNull()

    /** Also the participant stamped on what is collected from now on (login, registration). */
    suspend fun insertUser(user: UserEntity) {
        userDao.insertUserObj(user)
        captureState.setUser(user)
    }

    suspend fun deleteUser() {
        userDao.deleteUser()
        captureState.clearUser()
    }
}
