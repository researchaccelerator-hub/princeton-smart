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
import com.screenlake.data.repository.LogRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import java.security.KeyStore
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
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
 * **No Keystore.** When Android Keystore is unusable, Tink keeps the keyset unencrypted in
 * app-private storage instead, as `EncryptedSharedPreferences` (built on the same Tink class) did.
 * Tink never moves such a keyset back under a Keystore key by itself, so the first time the keys
 * are loaded in each process, an unencrypted keyset is replaced by a new one under the Keystore
 * and the stored credentials are encrypted again with it. If the Keystore still cannot be used,
 * the participant stays signed in on the unencrypted keyset and a [KEYS_UNENCRYPTED_EVENT] log
 * event (no personal data) is recorded.
 *
 * These files are excluded from backup and device transfer (`res/xml/backup_rules.xml`,
 * `data_extraction_rules.xml`), because the Keystore key never leaves the phone.
 */
@Singleton
class TinkCredentialStore internal constructor(
    private val preferences: () -> SharedPreferences,
    private val legacy: LegacyCredentials,
    private val loadKeys: () -> CredentialKeys,
    private val deleteKeys: () -> Unit,
    private val onKeysUnencrypted: () -> Unit
) : CredentialStore {

    @Inject
    constructor(
        @ApplicationContext appContext: Context,
        legacy: LegacyCredentials,
        logRepository: LogRepository
    ) : this(
        preferences = { appContext.getSharedPreferences(DATA_FILE, Context.MODE_PRIVATE) },
        legacy = legacy,
        loadKeys = { loadKeystoreKeys(appContext) },
        deleteKeys = { deleteKeystoreKeys(appContext) },
        onKeysUnencrypted = { logRepository.saveLogInBackground(KEYS_UNENCRYPTED_EVENT) }
    )

    /** An AEAD and whether its keyset is encrypted by an Android Keystore key. */
    internal class CredentialKeys(val aead: Aead, val usingKeystore: Boolean)

    private var cachedAead: Aead? = null

    /** Set when moving the old credentials failed in this process, so it is only retried next start. */
    private var moveFailed = false

    override fun getStoredCredentials(): EmailPasswordData = synchronized(lock) {
        if (!moveLegacyCredentials()) return legacy.read()
        readCredentials()
    }

    override fun storeCredentials(email: String, password: String) {
        synchronized(lock) {
            writeCredentials(EmailPasswordData(email, password))
            // Old credentials are out of date after a login, even if the new ones could not be
            // saved: keeping them would let silent sign-in use an earlier account or password.
            if (legacy.exists()) legacy.delete()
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
        if (moveFailed) return false
        val old = legacy.read()
        val hasOld = old.email.isNotEmpty() || old.password.isNotEmpty()
        if (hasOld && !preferences().contains(CREDENTIALS_KEY) && !writeCredentials(old)) {
            Timber.tag(TAG).w("Could not move credentials from the old store; keeping it until the next start")
            moveFailed = true
            return false
        }
        legacy.delete()
        return true
    }

    /** Callers must hold [lock]. */
    private fun readCredentials(): EmailPasswordData {
        if (!preferences().contains(CREDENTIALS_KEY)) return EMPTY
        return try {
            // Load the keys first: loading can re-key and re-encrypt the stored credentials.
            val aead = aead() ?: return EMPTY
            val stored = preferences().getString(CREDENTIALS_KEY, null) ?: return EMPTY
            val plaintext = aead.decrypt(Base64.decode(stored, Base64.NO_WRAP), ASSOCIATED_DATA)
            json.decodeFromString<StoredCredentials>(plaintext.decodeToString()).let {
                EmailPasswordData(it.email, it.password)
            }
        } catch (error: SerializationException) {
            // The message of a parse error quotes the decrypted input, so only the type is logged.
            Timber.tag(TAG).w("Stored credentials could not be parsed (%s); resetting them", error.javaClass.simpleName)
            resetStorage()
            EMPTY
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

    /**
     * The AEAD, loaded once per process and cached, or null when it cannot be loaded. A keyset Tink
     * kept unencrypted is first moved under the Keystore if it can be. Callers must hold [lock].
     */
    private fun aead(): Aead? {
        cachedAead?.let { return it }
        return try {
            val keys = loadKeys()
            val aead = if (keys.usingKeystore) keys.aead else keyUnderKeystore(keys.aead)
            aead.also { cachedAead = it }
        } catch (error: Exception) {
            Timber.tag(TAG).w(error, "Credential keys could not be loaded")
            null
        }
    }

    /**
     * Replaces an unencrypted keyset with new keys, under the Keystore if it can be used now, and
     * encrypts the stored credentials again with them. Callers must hold [lock].
     */
    private fun keyUnderKeystore(unencrypted: Aead): Aead {
        val plaintext = preferences().getString(CREDENTIALS_KEY, null)?.let { stored ->
            runCatching { unencrypted.decrypt(Base64.decode(stored, Base64.NO_WRAP), ASSOCIATED_DATA) }.getOrNull()
        }
        try {
            deleteKeys()
            val fresh = loadKeys()
            if (!fresh.usingKeystore) {
                Timber.tag(TAG).w("Android Keystore is unavailable; the credential keyset is stored unencrypted")
                onKeysUnencrypted()
            }
            preferences().edit(commit = true) {
                if (plaintext == null) {
                    remove(CREDENTIALS_KEY)
                } else {
                    val ciphertext = fresh.aead.encrypt(plaintext, ASSOCIATED_DATA)
                    putString(CREDENTIALS_KEY, Base64.encodeToString(ciphertext, Base64.NO_WRAP))
                }
            }
            return fresh.aead
        } catch (error: Exception) {
            // The old keys are gone, so the stored ciphertext can no longer be read.
            preferences().edit(commit = true) { remove(CREDENTIALS_KEY) }
            throw error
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

        /** Log event when the credential keyset could only be stored unencrypted. */
        const val KEYS_UNENCRYPTED_EVENT = "CREDENTIAL_KEYS_UNENCRYPTED"

        /** Binds each ciphertext to this use, so it cannot be swapped in for other encrypted data. */
        private val ASSOCIATED_DATA = "screenlake.credentials.v1".encodeToByteArray()
        private val EMPTY = EmailPasswordData("", "")
        private val json = Json { ignoreUnknownKeys = true }
        private val lock = Any()

        private fun loadKeystoreKeys(context: Context): CredentialKeys {
            AeadConfig.register()
            val manager = AndroidKeysetManager.Builder()
                .withSharedPref(context, KEYSET_NAME, KEYSET_FILE)
                .withKeyTemplate(KeyTemplates.get("AES256_GCM"))
                .withMasterKeyUri(MASTER_KEY_URI)
                .build()
            val aead = manager.keysetHandle.getPrimitive(RegistryConfiguration.get(), Aead::class.java)
            return CredentialKeys(aead, manager.isUsingKeystore)
        }

        private fun deleteKeystoreKeys(context: Context) {
            context.deleteSharedPreferences(KEYSET_FILE)
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(MASTER_KEY_ALIAS)
        }
    }
}
