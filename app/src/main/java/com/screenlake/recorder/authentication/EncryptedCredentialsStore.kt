package com.screenlake.recorder.authentication

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKeys
import com.screenlake.data.model.EmailPasswordData
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import timber.log.Timber

/**
 * The credential store used before 1.56.0: credentials persisted in Android Keystore-backed
 * encrypted shared preferences. From 1.56.0 the app reads and writes [TinkCredentialStore], which
 * uses this class only as [LegacyCredentials], to move existing credentials across once and then
 * delete this file. Kept for one release; remove it with the `security-crypto` dependency after.
 *
 * The sole owner of the "encrypted_prefs" file and its backing MasterKey/Tink keyset -- every
 * reader and writer of stored credentials must go through this class. [CloudAuthentication] and
 * [AuthRecoveryManager] both read via this singleton; registration and manual login write via this
 * singleton too (see [storeCredentials]), and sign-out clears via it (see [clearCredentials]), so
 * there is exactly one file name and one keyset in play.
 *
 * The underlying [SharedPreferences] instance is created at most once and cached: the first
 * ever call to `EncryptedSharedPreferences.create()` on a device also creates the Keystore
 * master key and Tink keyset, and calling it concurrently from multiple threads on that first
 * call is known to corrupt the keyset (Tink then fails to parse it back, surfacing as
 * `InvalidProtocolBufferException: Protocol message contained an invalid tag (zero)`).
 * Serializing creation behind a lock and reusing the cached instance for every subsequent call
 * eliminates that race. Reads and writes hold the same lock, so a failure on one caller can never
 * reset a store that another caller has just recovered and written to.
 *
 * Devices whose keyset was already corrupted (for example, by the race above on an older build)
 * keep failing to create or decrypt the file. In that case the file is deleted and recreated, and
 * the credentials are reported as missing so silent reauth falls back to asking the participant
 * to sign in again.
 */
@Singleton
class EncryptedCredentialsStore @Inject constructor(@ApplicationContext private val appContext: Context) :
    CredentialStore,
    LegacyCredentials {

    @Volatile
    private var cachedPreferences: SharedPreferences? = null

    override fun getStoredCredentials(): EmailPasswordData = synchronized(lock) {
        val sharedPreferences = getEncryptedSharedPreference()
            ?: return EmailPasswordData("", "")
        return try {
            val email = sharedPreferences.getString("email", "") ?: ""
            val password = sharedPreferences.getString("password", "") ?: ""
            EmailPasswordData(email, password)
        } catch (error: Exception) {
            Timber.tag(TAG).w(error, "Stored credentials could not be decrypted; resetting them")
            resetPreferences()
            EmailPasswordData("", "")
        }
    }

    override fun storeCredentials(email: String, password: String) = synchronized(lock) {
        try {
            writeCredentials(getEncryptedSharedPreference() ?: return, email, password)
        } catch (error: Exception) {
            Timber.tag(TAG).w(error, "Stored credentials could not be updated; recreating them")
            val recoveredPreferences = resetPreferences() ?: return
            try {
                writeCredentials(recoveredPreferences, email, password)
            } catch (retryError: Exception) {
                Timber.tag(TAG).e(retryError, "Could not store credentials after recreating storage")
            }
        }
    }

    override fun clearCredentials() {
        synchronized(lock) {
            // Committed and checked: when this is the fallback for a file that could not be
            // deleted, credentials left in it could be moved back in after a sign-out.
            val cleared = try {
                getEncryptedSharedPreference()?.edit()?.remove("email")?.remove("password")?.commit() == true
            } catch (error: Exception) {
                Timber.tag(TAG).w(error, "Stored credentials could not be cleared")
                false
            }
            if (!cleared) {
                Timber.tag(TAG).w("Stored credentials could not be cleared; recreating storage")
                resetPreferences()
            }
        }
    }

    /**
     * True when the file or its backup is on the phone: an interrupted write can leave only
     * `<name>.xml.bak`, which Android restores when the preferences are next opened. Both are
     * removed by [delete] (deleteSharedPreferences deletes the file and its backup).
     */
    override fun exists(): Boolean {
        val prefsDir = File(appContext.applicationInfo.dataDir, "shared_prefs")
        return File(prefsDir, "$FILE_NAME.xml").exists() || File(prefsDir, "$FILE_NAME.xml.bak").exists()
    }

    override fun read(): EmailPasswordData? = synchronized(lock) {
        try {
            val preferences = cachedPreferences ?: createPreferences().also { cachedPreferences = it }
            EmailPasswordData(preferences.getString("email", "") ?: "", preferences.getString("password", "") ?: "")
        } catch (error: Exception) {
            // Unlike getStoredCredentials, nothing is reset: the move tries again next start.
            Timber.tag(TAG).w(error, "Old credentials could not be read; keeping them for a later start")
            null
        }
    }

    override fun delete() {
        synchronized(lock) {
            cachedPreferences = null
            val deleted = try {
                appContext.deleteSharedPreferences(FILE_NAME)
            } catch (error: Exception) {
                Timber.tag(TAG).w(error, "Old credential storage could not be deleted")
                false
            }
            if (!deleted) {
                // A file left behind must not move a signed-out account back in on the next
                // start, so empty it instead.
                Timber.tag(TAG).w("Old credential file not deleted; emptying it")
                clearCredentials()
            }
        }
    }

    private fun writeCredentials(preferences: SharedPreferences, email: String, password: String) {
        preferences.edit()
            .putString("email", email)
            .putString("password", password)
            .apply()
    }

    /**
     * Retrieves the encrypted shared preferences, creating (and caching) them on first use.
     * Callers must hold [lock].
     *
     * @return The encrypted shared preferences, or null if they cannot be created.
     */
    private fun getEncryptedSharedPreference(): SharedPreferences? {
        cachedPreferences?.let { return it }

        return try {
            createPreferences().also { cachedPreferences = it }
        } catch (error: Exception) {
            Timber.tag(TAG).w(error, "Encrypted credential storage is invalid; recreating it")
            resetPreferences()
        }
    }

    /**
     * Deletes the encrypted file, which also holds its Tink keysets, and creates a fresh one.
     * Callers must hold [lock].
     *
     * @return The recreated preferences, or null if they still cannot be deleted or created.
     */
    private fun resetPreferences(): SharedPreferences? {
        cachedPreferences = null
        return try {
            appContext.deleteSharedPreferences(FILE_NAME)
            createPreferences().also { cachedPreferences = it }
        } catch (error: Exception) {
            Timber.tag(TAG).e(error, "Could not recreate encrypted credential storage")
            null
        }
    }

    private fun createPreferences(): SharedPreferences = EncryptedSharedPreferences.create(
        FILE_NAME,
        MasterKeys.getOrCreate(MasterKeys.AES256_GCM_SPEC),
        appContext,
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )

    companion object {
        private const val TAG = "EncryptedCredentialsStore"
        private const val FILE_NAME = "encrypted_prefs"
        private val lock = Any()
    }
}
