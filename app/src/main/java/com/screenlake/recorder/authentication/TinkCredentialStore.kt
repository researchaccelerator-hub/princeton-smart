package com.screenlake.recorder.authentication

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import androidx.core.content.edit
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import com.google.crypto.tink.integration.android.AndroidKeysetManager
import com.screenlake.data.model.EmailPasswordData
import dagger.hilt.android.qualifiers.ApplicationContext
import java.security.KeyStore
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import timber.log.Timber

/**
 * The [CredentialStore] from 1.56.0 (AC-1557 step 4.4): the email and password are kept as one
 * Tink AEAD (AES-256-GCM) ciphertext in the private [DATA_FILE] preferences. The AEAD keyset is
 * kept in [KEYSET_FILE], encrypted by an Android Keystore master key ([MASTER_KEY_URI]).
 *
 * **Migration.** On first use, credentials still in the old [EncryptedCredentialsStore] file
 * ([LegacyCredentials]) are written here and the old file is deleted. If they cannot be written
 * (for example, the Keystore fails), the old file is kept and its credentials are still returned,
 * so the participant stays signed in and the move is retried next time.
 *
 * **Failures.** Like the old store, this never throws: missing or unreadable credentials read back
 * as empty strings, so silent sign-in falls back to asking the participant to sign in again. A
 * keyset or master key that can no longer be used (for example, after a Keystore reset) is deleted
 * with the stored ciphertext and recreated. Every operation holds one lock, so creating the keyset
 * on first use cannot race (the cause of the old store's corrupted keysets). Writes use `commit`,
 * so a sign-in or sign-out is on disk before the app can be killed.
 *
 * When Android Keystore is unusable on a device, Tink keeps the keyset unencrypted in app-private
 * storage instead, as `EncryptedSharedPreferences` (built on the same Tink class) already did.
 * These files are excluded from backup and device transfer (`res/xml/backup_rules.xml`,
 * `data_extraction_rules.xml`), because the Keystore key never leaves the phone.
 */
@Singleton
class TinkCredentialStore internal constructor(
    private val preferences: () -> SharedPreferences,
    private val legacy: LegacyCredentials,
    private val createAead: () -> Aead,
    private val deleteKeys: () -> Unit
) : CredentialStore {

    @Inject
    constructor(@ApplicationContext appContext: Context, legacy: LegacyCredentials) : this(
        preferences = { appContext.getSharedPreferences(DATA_FILE, Context.MODE_PRIVATE) },
        legacy = legacy,
        createAead = { createKeystoreAead(appContext) },
        deleteKeys = { deleteKeystoreKeys(appContext) }
    )

    private var cachedAead: Aead? = null

    override fun getStoredCredentials(): EmailPasswordData = synchronized(lock) {
        if (!moveLegacyCredentials()) return legacy.read()
        readCredentials()
    }

    override fun storeCredentials(email: String, password: String) {
        synchronized(lock) {
            if (writeCredentials(EmailPasswordData(email, password)) && legacy.exists()) legacy.delete()
        }
    }

    override fun clearCredentials() {
        synchronized(lock) {
            preferences().edit(commit = true) { remove(CREDENTIALS_KEY) }
            if (legacy.exists()) legacy.delete()
        }
    }

    /**
     * Moves credentials from the old store, then deletes it. Stored credentials here win over the
     * old ones, since they were written later. Callers must hold [lock].
     *
     * @return false when the old credentials could not be written here, so the old file was kept.
     */
    private fun moveLegacyCredentials(): Boolean {
        if (!legacy.exists()) return true
        val old = legacy.read()
        val hasOld = old.email.isNotEmpty() || old.password.isNotEmpty()
        if (hasOld && !preferences().contains(CREDENTIALS_KEY) && !writeCredentials(old)) {
            Timber.tag(TAG).w("Could not move credentials from the old store; keeping it for now")
            return false
        }
        legacy.delete()
        return true
    }

    /** Callers must hold [lock]. */
    private fun readCredentials(): EmailPasswordData {
        val stored = preferences().getString(CREDENTIALS_KEY, null) ?: return EMPTY
        return try {
            val aead = aead() ?: return EMPTY
            val plaintext = aead.decrypt(Base64.decode(stored, Base64.NO_WRAP), ASSOCIATED_DATA)
            json.decodeFromString<StoredCredentials>(plaintext.decodeToString()).let {
                EmailPasswordData(it.email, it.password)
            }
        } catch (error: Exception) {
            Timber.tag(TAG).w(error, "Stored credentials could not be decrypted; resetting them")
            resetStorage()
            EMPTY
        }
    }

    /**
     * Encrypts and saves the credentials, recreating the keys once if they cannot be used.
     * Callers must hold [lock].
     *
     * @return whether they were saved.
     */
    private fun writeCredentials(credentials: EmailPasswordData): Boolean {
        val plaintext = json.encodeToString(StoredCredentials(credentials.email, credentials.password))
        repeat(2) { attempt ->
            try {
                val aead = aead()
                if (aead != null) {
                    val ciphertext = aead.encrypt(plaintext.encodeToByteArray(), ASSOCIATED_DATA)
                    val saved = preferences().edit()
                        .putString(CREDENTIALS_KEY, Base64.encodeToString(ciphertext, Base64.NO_WRAP))
                        .commit()
                    if (saved) return true
                }
            } catch (error: Exception) {
                Timber.tag(TAG).w(error, "Credentials could not be encrypted")
            }
            if (attempt == 0) resetStorage()
        }
        Timber.tag(TAG).e("Could not store credentials after recreating the keys")
        return false
    }

    /** The AEAD, created once and cached, or null when it cannot be created. Callers must hold [lock]. */
    private fun aead(): Aead? {
        cachedAead?.let { return it }
        return try {
            createAead().also { cachedAead = it }
        } catch (error: Exception) {
            Timber.tag(TAG).w(error, "Credential keys could not be loaded")
            null
        }
    }

    /** Deletes the ciphertext and both keys, so the next use creates new ones. Callers must hold [lock]. */
    private fun resetStorage() {
        cachedAead = null
        try {
            preferences().edit(commit = true) { remove(CREDENTIALS_KEY) }
            deleteKeys()
        } catch (error: Exception) {
            Timber.tag(TAG).e(error, "Could not reset credential storage")
        }
    }

    @Serializable
    private data class StoredCredentials(val email: String, val password: String)

    companion object {
        private const val TAG = "TinkCredentialStore"
        private const val DATA_FILE = "credentials_store"
        private const val CREDENTIALS_KEY = "credentials"
        private const val KEYSET_FILE = "credentials_keyset"
        private const val KEYSET_NAME = "credentials_keyset"
        private const val MASTER_KEY_ALIAS = "screenlake_credentials_master_key"
        private const val MASTER_KEY_URI = "android-keystore://$MASTER_KEY_ALIAS"

        /** Binds each ciphertext to this use, so it cannot be swapped in for other encrypted data. */
        private val ASSOCIATED_DATA = "screenlake.credentials.v1".encodeToByteArray()
        private val EMPTY = EmailPasswordData("", "")
        private val json = Json { ignoreUnknownKeys = true }
        private val lock = Any()

        private fun createKeystoreAead(context: Context): Aead {
            AeadConfig.register()
            val manager = AndroidKeysetManager.Builder()
                .withSharedPref(context, KEYSET_NAME, KEYSET_FILE)
                .withKeyTemplate(KeyTemplates.get("AES256_GCM"))
                .withMasterKeyUri(MASTER_KEY_URI)
                .build()
            if (!manager.isUsingKeystore) {
                Timber.tag(TAG).w("Android Keystore is unavailable; the credential keyset is stored unencrypted")
            }
            return manager.keysetHandle.getPrimitive(RegistryConfiguration.get(), Aead::class.java)
        }

        private fun deleteKeystoreKeys(context: Context) {
            context.deleteSharedPreferences(KEYSET_FILE)
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(MASTER_KEY_ALIAS)
        }
    }
}
