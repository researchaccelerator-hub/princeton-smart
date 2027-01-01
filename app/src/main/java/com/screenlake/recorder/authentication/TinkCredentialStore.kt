package com.screenlake.recorder.authentication

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import androidx.core.content.edit
import com.google.crypto.tink.Aead
import com.google.crypto.tink.BinaryKeysetReader
import com.google.crypto.tink.InsecureSecretKeyAccess
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.LegacyKeysetSerialization
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import com.google.crypto.tink.integration.android.AndroidKeysetManager
import com.google.crypto.tink.integration.android.AndroidKeystoreKmsClient
import com.google.crypto.tink.integration.android.SharedPrefKeysetWriter
import com.google.crypto.tink.subtle.Hex
import com.screenlake.data.model.EmailPasswordData
import com.screenlake.data.repository.LogRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.IOException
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
 * Tink never moves such a keyset back under a Keystore key by itself, and its `isUsingKeystore`
 * can be true for a keyset it read unencrypted, so the store checks the saved keyset itself. The
 * first time the keys are loaded in each process, an unencrypted keyset is encrypted under the
 * Keystore master key in one committed write. Its keys do not change, so the stored credentials
 * stay readable whether or not that write happens. If the Keystore still cannot be used, the
 * participant stays signed in on the unencrypted keyset and a [KEYS_UNENCRYPTED_EVENT] log event
 * (no personal data) is recorded.
 *
 * These files are excluded from backup and device transfer (`res/xml/backup_rules.xml`,
 * `data_extraction_rules.xml`), because the Keystore key never leaves the phone.
 */
// Writes use commit, not apply, and the plain editor where the result is needed: a sign-in or
// sign-out must be on disk, and a failed write changes what the store does next.
@SuppressLint("ApplySharedPref", "UseKtx")
@Singleton
class TinkCredentialStore internal constructor(
    private val preferences: () -> SharedPreferences,
    /**
     * A separate small file for the old file's retirement. Resetting this store (and its file
     * delete fallback) never touches it, so a reset cannot bring a retired account back.
     */
    private val meta: () -> SharedPreferences,
    private val legacy: LegacyCredentials,
    private val loadKeys: () -> CredentialKeys,
    private val deleteKeys: () -> Unit,
    private val deleteDataFile: () -> Boolean,
    private val onKeysUnencrypted: () -> Unit
) : CredentialStore {

    @Inject
    constructor(
        @ApplicationContext appContext: Context,
        legacy: LegacyCredentials,
        logRepository: LogRepository
    ) : this(
        preferences = { appContext.getSharedPreferences(DATA_FILE, Context.MODE_PRIVATE) },
        meta = { appContext.getSharedPreferences(META_FILE, Context.MODE_PRIVATE) },
        legacy = legacy,
        loadKeys = { loadKeystoreKeys(appContext) },
        deleteKeys = { deleteKeystoreKeys(appContext) },
        deleteDataFile = { appContext.deleteSharedPreferences(DATA_FILE) },
        onKeysUnencrypted = { logRepository.saveLogInBackground(KEYS_UNENCRYPTED_EVENT) }
    )

    /**
     * An AEAD, whether its saved keyset is encrypted by an Android Keystore key, and how to encrypt
     * the saved keyset under the Keystore without changing its keys (throws if it cannot).
     */
    internal class CredentialKeys(val aead: Aead, val keysetEncrypted: Boolean, val encryptKeyset: () -> Unit)

    private var cachedAead: Aead? = null

    /** Set when moving the old credentials failed in this process, so it is only retried next start. */
    private var moveFailed = false

    /**
     * Set when a commit fails. A failed commit still changes SharedPreferences' in-memory map, so
     * until a later commit succeeds (it writes the whole map, so memory and disk agree again)
     * what this process reads may not be on disk.
     */
    private var unpersisted = false

    /** Set once the old file is retired in this process; it is never moved after that. */
    private var legacyRetired = false

    /** Set once this process has counted a failure to load the keys, so each start counts once. */
    private var loadFailureCounted = false

    override fun getStoredCredentials(): EmailPasswordData =
        (loadCredentials() as? CredentialLoad.Read)?.credentials ?: EMPTY

    override fun loadCredentials(): CredentialLoad = synchronized(lock) {
        moveLegacyCredentials() ?: readCredentials()
    }

    override fun storeCredentials(email: String, password: String) {
        synchronized(lock) {
            // A login replaces whatever the failed move was holding on to.
            moveFailed = false
            // Old credentials are out of date after a login, even if the new ones cannot be saved:
            // keeping them would let silent sign-in use an earlier account or password. First, as
            // in sign-out, so a process killed during the write cannot bring them back.
            retireLegacy()
            writeCredentials(EmailPasswordData(email, password))
        }
    }

    override fun clearCredentials() {
        synchronized(lock) {
            // First, so a process killed during the sign-out cannot leave old credentials to be
            // moved back in on the next start.
            retireLegacy()
            val cleared = try {
                commit { remove(CREDENTIALS_KEY).remove(LOAD_FAILURES_KEY) }
            } catch (error: Exception) {
                Timber.tag(TAG).w(error, "Stored credentials could not be removed")
                false
            }
            if (!cleared) {
                // Without the keys the ciphertext left behind can never be read, so silent
                // sign-in cannot bring the signed-out account back.
                Timber.tag(TAG).w("Removing the credentials failed; deleting the keys instead")
                resetStorage()
            }
        }
    }

    /**
     * The old file is never used again: a committed flag stops any later move, then the file is
     * deleted. Either one alone keeps a signed-out or replaced account from moving back in.
     * Callers must hold [lock].
     */
    private fun retireLegacy() {
        legacyRetired = true
        try {
            if (!legacy.exists()) return
            markLegacyRetired()
            legacy.delete()
        } catch (error: Exception) {
            Timber.tag(TAG).w(error, "The old credential file could not be deleted")
        }
    }

    /**
     * Applies [edits] and commits them, recording whether memory and disk now agree. Callers must
     * hold [lock].
     *
     * @return whether the commit reached the disk.
     */
    private fun commit(edits: SharedPreferences.Editor.() -> Unit): Boolean {
        val committed = try {
            preferences().edit().apply(edits).commit()
        } catch (error: Exception) {
            Timber.tag(TAG).w(error, "Credential storage could not be written")
            false
        }
        unpersisted = !committed
        return committed
    }

    /** Callers must hold [lock]. */
    private fun markLegacyRetired() {
        val marked = try {
            meta().edit().putBoolean(LEGACY_RETIRED_KEY, true).commit()
        } catch (error: Exception) {
            Timber.tag(TAG).w(error, "Could not record that the old credentials are retired")
            false
        }
        if (!marked) Timber.tag(TAG).w("Could not record that the old credentials are retired")
    }

    /**
     * Moves credentials from the old store, then deletes it. Stored credentials here win over the
     * old ones, since they were written later. Callers must hold [lock].
     *
     * @return null when the move is done (or not needed) and this store should be read; otherwise
     *   the result to return now, while the old file is kept for a later start: its credentials
     *   when they could not be written here, or [CredentialLoad.KeysUnavailable] when they could
     *   not be read.
     */
    private fun moveLegacyCredentials(): CredentialLoad? {
        if (!legacy.exists()) return null
        if (legacyRetired) {
            // Retired in this process (a login, sign-out or move): never read again, whatever
            // the preferences say after a failed commit.
            retireLegacy()
            return null
        }
        // Until a write here has been committed, the old file stays the source of truth.
        if (moveFailed) return legacy.read()?.let { CredentialLoad.Read(it) } ?: CredentialLoad.KeysUnavailable
        // After a failed commit the in-memory preferences may hold what never reached the disk,
        // so neither the flag nor credentials here are trusted enough to drop the old file.
        // Only this process writes the flag, and any write sets legacyRetired above first, so here
        // the file's in-memory copy is what is on disk.
        if (meta().getBoolean(LEGACY_RETIRED_KEY, false)) {
            // Already moved or replaced; a file left behind (its delete failed) is never read.
            retireLegacy()
            return null
        }
        if (!unpersisted && preferences().contains(CREDENTIALS_KEY)) {
            // Credentials here were written later than the old ones (a move or login whose
            // retirement did not happen, the process killed in between, say), so they win, and
            // the old file is never read: it may not even be readable.
            retireLegacy()
            return null
        }
        val old = legacy.read()
        if (old == null) {
            // Maybe a passing Keystore failure: keep the old file and try again next start. A
            // file that cannot be read in MAX_LOAD_FAILURES starts never will be, so it is retired.
            if (!countLegacyReadFailure()) {
                moveFailed = true
                return CredentialLoad.KeysUnavailable
            }
            Timber.tag(TAG).w("Old credentials unreadable in %d starts; retiring them", MAX_LOAD_FAILURES)
            retireLegacy()
            return null
        }
        val hasOld = old.email.isNotEmpty() || old.password.isNotEmpty()
        if (hasOld && !writeCredentials(old)) {
            Timber.tag(TAG).w("Could not move credentials from the old store; keeping it until the next start")
            moveFailed = true
            return CredentialLoad.Read(old)
        }
        retireLegacy()
        return null
    }

    /**
     * Counts, once per start, a failure to read the old file. Callers must hold [lock].
     *
     * @return whether it has now failed in [MAX_LOAD_FAILURES] starts.
     */
    private fun countLegacyReadFailure(): Boolean = try {
        val count = preferences().getInt(LEGACY_READ_FAILURES_KEY, 0) + 1
        commit { putInt(LEGACY_READ_FAILURES_KEY, count) }
        count >= MAX_LOAD_FAILURES
    } catch (error: Exception) {
        Timber.tag(TAG).w(error, "Could not count the failure to read the old credentials")
        false
    }

    /** Callers must hold [lock]. */
    private fun readCredentials(): CredentialLoad {
        if (!preferences().contains(CREDENTIALS_KEY)) return CredentialLoad.Read(EMPTY)
        return try {
            val aead = aead() ?: run {
                // Kept for a later start, unless this was the start that reset them.
                return if (onKeysNotLoaded()) CredentialLoad.Read(EMPTY) else CredentialLoad.KeysUnavailable
            }
            val stored = preferences().getString(CREDENTIALS_KEY, null) ?: return CredentialLoad.Read(EMPTY)
            val plaintext = aead.decrypt(Base64.decode(stored, Base64.NO_WRAP), ASSOCIATED_DATA)
            json.decodeFromString<StoredCredentials>(plaintext.decodeToString()).let {
                CredentialLoad.Read(EmailPasswordData(it.email, it.password))
            }
        } catch (error: SerializationException) {
            // The message of a parse error quotes the decrypted input, so only the type is logged.
            Timber.tag(TAG).w("Stored credentials could not be parsed (%s); resetting them", error.javaClass.simpleName)
            resetStorage()
            CredentialLoad.Read(EMPTY)
        } catch (error: Exception) {
            Timber.tag(TAG).w(error, "Stored credentials could not be decrypted; resetting them")
            resetStorage()
            CredentialLoad.Read(EMPTY)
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
                    val saved = commit { putString(CREDENTIALS_KEY, Base64.encodeToString(ciphertext, Base64.NO_WRAP)) }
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
     * kept unencrypted is first encrypted under the Keystore if it can be. Callers must hold [lock].
     */
    private fun aead(): Aead? {
        cachedAead?.let { return it }
        val keys = try {
            loadKeys()
        } catch (error: Exception) {
            Timber.tag(TAG).w(error, "Credential keys could not be loaded")
            return null
        }
        if (!keys.keysetEncrypted) encryptKeysetIfPossible(keys)
        clearLoadFailures()
        return keys.aead.also { cachedAead = it }
    }

    /**
     * Keys that cannot be loaded may be a passing Keystore problem (just after boot, for example),
     * so the credentials are kept. Only when loading has failed in [MAX_LOAD_FAILURES] separate
     * starts is the storage reset, so it does not fail the same way for ever. Callers must hold [lock].
     *
     * @return whether the storage was reset.
     */
    private fun onKeysNotLoaded(): Boolean {
        if (loadFailureCounted) return false
        loadFailureCounted = true
        val failures = try {
            val count = preferences().getInt(LOAD_FAILURES_KEY, 0) + 1
            commit { putInt(LOAD_FAILURES_KEY, count) }
            count
        } catch (error: Exception) {
            Timber.tag(TAG).w(error, "Could not count the failure to load the credential keys")
            return false
        }
        if (failures < MAX_LOAD_FAILURES) return false
        Timber.tag(TAG).w("Credential keys failed to load in %d starts; resetting them", failures)
        resetStorage()
        return true
    }

    /** Callers must hold [lock]. */
    private fun clearLoadFailures() {
        try {
            if (preferences().contains(LOAD_FAILURES_KEY)) commit { remove(LOAD_FAILURES_KEY) }
        } catch (error: Exception) {
            Timber.tag(TAG).w(error, "Could not clear the credential key failure count")
        }
    }

    /**
     * Encrypts an unencrypted keyset under the Keystore. The keys stay the same, so the stored
     * ciphertext stays readable whatever happens; on failure the working unencrypted keyset is
     * kept and the event recorded. Callers must hold [lock].
     */
    private fun encryptKeysetIfPossible(keys: CredentialKeys) {
        try {
            keys.encryptKeyset()
        } catch (error: Exception) {
            Timber.tag(TAG).w(error, "Android Keystore is unavailable; the credential keyset is stored unencrypted")
            onKeysUnencrypted()
        }
    }

    /**
     * Deletes the ciphertext and both keys, so the next use creates new ones. Each step is tried
     * on its own, so one failure does not leave the rest in place: if the ciphertext cannot be
     * removed, its whole file is deleted, and the keys are deleted either way. Callers must hold [lock].
     */
    private fun resetStorage() {
        cachedAead = null
        val removed = try {
            commit { remove(CREDENTIALS_KEY).remove(LOAD_FAILURES_KEY) }
        } catch (error: Exception) {
            Timber.tag(TAG).e(error, "Could not remove the stored credentials")
            false
        }
        if (!removed) {
            val deleted = try {
                deleteDataFile()
            } catch (error: Exception) {
                Timber.tag(TAG).e(error, "Could not delete the credential file")
                false
            }
            if (!deleted) Timber.tag(TAG).e("The stored credentials could not be removed; deleting their keys")
        }
        try {
            deleteKeys()
        } catch (error: Exception) {
            Timber.tag(TAG).e(error, "Could not delete the credential keys")
        }
    }

    @Serializable
    private data class StoredCredentials(val email: String, val password: String)

    companion object {
        private const val TAG = "TinkCredentialStore"
        private const val DATA_FILE = "credentials_store"
        private const val CREDENTIALS_KEY = "credentials"
        private const val LOAD_FAILURES_KEY = "key_load_failures"
        private const val LEGACY_READ_FAILURES_KEY = "legacy_read_failures"

        /** Set once the old store's credentials were moved or replaced: the old file is never read again. */
        private const val LEGACY_RETIRED_KEY = "legacy_retired"
        private const val META_FILE = "credentials_meta"
        private const val MAX_LOAD_FAILURES = 3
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
            // A keyset whose write failed is kept in memory only; credentials saved under it could
            // not be read after a restart, so it is not used until it is on disk.
            requireSaved(context.getSharedPreferences(KEYSET_FILE, Context.MODE_PRIVATE))
            val handle = manager.keysetHandle
            return CredentialKeys(
                aead = handle.getPrimitive(RegistryConfiguration.get(), Aead::class.java),
                keysetEncrypted = !isCleartextKeyset(savedKeyset(context)),
                encryptKeyset = { encryptSavedKeyset(context, handle) }
            )
        }

        /**
         * Throws unless [preferences]' in-memory contents are on disk. A commit with no changes
         * writes the file again only when memory is ahead of it (after a failed commit), so it
         * fails exactly when an earlier write never reached the disk and still cannot.
         */
        internal fun requireSaved(preferences: SharedPreferences) {
            if (!preferences.edit().commit()) throw IOException("The credential keyset is not saved")
        }

        private fun savedKeyset(context: Context): String? =
            context.getSharedPreferences(KEYSET_FILE, Context.MODE_PRIVATE).getString(KEYSET_NAME, null)

        /**
         * Whether a saved keyset (hex, as Tink saves it) is unencrypted. Tink's own test: it parses
         * as a plain keyset. An encrypted keyset does not.
         */
        internal fun isCleartextKeyset(savedHex: String?): Boolean {
            if (savedHex == null) return false
            return try {
                LegacyKeysetSerialization.parseKeyset(
                    BinaryKeysetReader.withBytes(Hex.decode(savedHex)),
                    InsecureSecretKeyAccess.get()
                )
                true
            } catch (error: Exception) {
                // Not a plain keyset. Wrongly saying "encrypted" only skips the re-wrap.
                false
            }
        }

        /**
         * Writes [handle] back encrypted under the Keystore master key (created if missing), in the
         * format Tink reads. One committed write replaces the unencrypted keyset; it throws if the
         * Keystore or the write fails, leaving the unencrypted keyset in place.
         */
        private fun encryptSavedKeyset(context: Context, handle: KeysetHandle) {
            val masterKey = AndroidKeystoreKmsClient.getOrGenerateNewAeadKey(MASTER_KEY_URI)
            LegacyKeysetSerialization.serializeEncryptedKeyset(
                handle,
                SharedPrefKeysetWriter(context, KEYSET_NAME, KEYSET_FILE),
                masterKey,
                ByteArray(0)
            )
        }

        /** Deletes the keyset file and the master key; throws if either could not be deleted. */
        private fun deleteKeystoreKeys(context: Context) {
            // The keyset matters most: when it is unencrypted, deleting the Keystore alias does not
            // invalidate it, so if its file cannot be deleted it is emptied with a committed clear.
            // Each step runs on its own, and a step that throws counts as one that failed.
            val keysetGone = runCatching { context.deleteSharedPreferences(KEYSET_FILE) }.getOrDefault(false) ||
                runCatching {
                    context.getSharedPreferences(KEYSET_FILE, Context.MODE_PRIVATE).edit().clear().commit()
                }.getOrDefault(false)
            val aliasDeleted = runCatching {
                KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(MASTER_KEY_ALIAS)
            }.isSuccess
            if (!keysetGone) throw IOException("The credential keyset could not be deleted or cleared")
            if (!aliasDeleted) throw IOException("The credential master key could not be deleted")
        }
    }
}
