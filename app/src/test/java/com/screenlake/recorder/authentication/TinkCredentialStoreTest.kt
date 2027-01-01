package com.screenlake.recorder.authentication

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import com.google.crypto.tink.Aead
import com.google.crypto.tink.BinaryKeysetWriter
import com.google.crypto.tink.InsecureSecretKeyAccess
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.LegacyKeysetSerialization
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import com.google.crypto.tink.subtle.Hex
import com.screenlake.data.model.EmailPasswordData
import java.io.ByteArrayOutputStream
import java.security.GeneralSecurityException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import timber.log.Timber

/**
 * [TinkCredentialStore] (AC-1557 step 4.4) with real Tink and real SharedPreferences. Unit tests
 * cannot reach the Android Keystore, so the AEAD comes from a keyset generated in memory, and
 * "deleting the keys" makes the next AEAD a new one. Upgrades on a real phone are checked by hand.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class TinkCredentialStoreTest {

    private lateinit var prefs: SharedPreferences
    private val legacy = FakeLegacy()
    private var aead: Aead = newAead()
    private val aeadsCreated = AtomicInteger()
    private var keysDeleted = 0
    private var failAead = 0
    private var keystoreWorks = true

    // Like Tink: a keyset is encrypted by the Keystore or not when it is created, and stays so.
    private var keysetEncrypted: Boolean? = null
    private var unencryptedEvents = 0
    private var keysetsEncrypted = 0
    private var dataFileDeletes = 0
    private var dataFileDeletable = true
    private var failKeyDeletion = false

    /** When set, every SharedPreferences commit reports failure and writes nothing. */
    private var commitsFail = false

    /** Set to end the "process" in the middle of loading the keys. */
    private var dieOnKeyLoad = false

    private class ProcessKilled : Error()

    @Before
    fun setUp() {
        prefs = ApplicationProvider.getApplicationContext<Context>()
            .getSharedPreferences("credentials_store_test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
    }

    private val metaPrefs: SharedPreferences by lazy {
        ApplicationProvider.getApplicationContext<Context>()
            .getSharedPreferences("credentials_meta_test", Context.MODE_PRIVATE).apply { edit().clear().commit() }
    }

    private val flakyPrefs: SharedPreferences by lazy { FlakyPreferences(prefs) { commitsFail } }

    private fun store(preferences: SharedPreferences? = null, meta: SharedPreferences? = null) = TinkCredentialStore(
        preferences = { preferences ?: flakyPrefs },
        meta = { meta ?: metaPrefs },
        legacy = legacy,
        loadKeys = {
            if (dieOnKeyLoad) throw ProcessKilled()
            aeadsCreated.incrementAndGet()
            if (failAead > 0) {
                failAead--
                throw GeneralSecurityException("Keystore unavailable")
            }
            val encrypted = keysetEncrypted ?: keystoreWorks.also { keysetEncrypted = it }
            TinkCredentialStore.CredentialKeys(aead, encrypted) {
                // Re-wraps the same keyset: the AEAD, and so the stored ciphertext, is unchanged.
                if (!keystoreWorks) throw GeneralSecurityException("Keystore unavailable")
                keysetEncrypted = true
                keysetsEncrypted++
            }
        },
        deleteKeys = {
            if (failKeyDeletion) throw java.io.IOException("keyset file not deleted")
            keysDeleted++
            aead = newAead()
            keysetEncrypted = null
        },
        deleteDataFile = {
            dataFileDeletes++
            dataFileDeletable && prefs.edit().clear().commit()
        },
        onKeysUnencrypted = { unencryptedEvents++ }
    )

    @Test
    fun `stored credentials read back and are not kept in plain text`() {
        val store = store()

        store.storeCredentials("participant@example.com", "hunter2")

        assertEquals("participant@example.com" to "hunter2", store.getStoredCredentials().pair())
        val raw = prefs.all.values.joinToString()
        assertFalse(raw.contains("participant@example.com"))
        assertFalse(raw.contains("hunter2"))
    }

    @Test
    fun `a later login replaces the stored credentials`() {
        val store = store()
        store.storeCredentials("participant@example.com", "registered-password")
        store.storeCredentials("participant@example.com", "reset-password")

        assertEquals("reset-password", store.getStoredCredentials().password)
    }

    @Test
    fun `nothing stored reads back as empty`() {
        assertEquals("" to "", store().getStoredCredentials().pair())
    }

    @Test
    fun `cleared credentials read back as empty and the old file is deleted too`() {
        legacy.stored = EmailPasswordData("old@example.com", "old")
        val store = store()
        store.storeCredentials("participant@example.com", "hunter2")
        legacy.stored = EmailPasswordData("old@example.com", "old")

        store.clearCredentials()

        assertEquals("" to "", store.getStoredCredentials().pair())
        assertFalse(legacy.exists())
    }

    @Test
    fun `credentials in the old store are moved on first read and the old file is deleted`() {
        legacy.stored = EmailPasswordData("participant@example.com", "hunter2")

        val creds = store().getStoredCredentials()

        assertEquals("participant@example.com" to "hunter2", creds.pair())
        assertFalse(legacy.exists())
        // A new instance (the next app start) reads them from the new store alone.
        assertEquals(creds.pair(), store().getStoredCredentials().pair())
    }

    @Test
    fun `an old file with no credentials is deleted`() {
        legacy.stored = EmailPasswordData("", "")

        assertEquals("" to "", store().getStoredCredentials().pair())
        assertFalse(legacy.exists())
    }

    @Test
    fun `when the move cannot be written the old file is kept and still used`() {
        legacy.stored = EmailPasswordData("participant@example.com", "hunter2")
        failAead = 2

        val creds = store().getStoredCredentials()

        assertEquals("participant@example.com" to "hunter2", creds.pair())
        assertTrue(legacy.exists())

        // The next start, with the Keystore working again, finishes the move.
        assertEquals(creds.pair(), store().getStoredCredentials().pair())
        assertFalse(legacy.exists())
    }

    @Test
    fun `credentials already in the new store win over a leftover old file`() {
        store().storeCredentials("new@example.com", "new")
        legacy.stored = EmailPasswordData("old@example.com", "old")

        assertEquals("new@example.com" to "new", store().getStoredCredentials().pair())
        assertFalse(legacy.exists())
    }

    @Test
    fun `a login before the move deletes the old file`() {
        legacy.stored = EmailPasswordData("old@example.com", "old")

        val store = store()
        store.storeCredentials("new@example.com", "new")

        assertFalse(legacy.exists())
        assertEquals("new@example.com" to "new", store.getStoredCredentials().pair())
    }

    @Test
    fun `credentials that cannot be decrypted are reset and read back as empty`() {
        store().storeCredentials("participant@example.com", "hunter2")
        aead = newAead() // the keys changed under the stored ciphertext

        val store = store()
        assertEquals("" to "", store.getStoredCredentials().pair())
        assertEquals(1, keysDeleted)

        // The recreated keys work for the next login.
        store.storeCredentials("participant@example.com", "hunter2")
        assertEquals("hunter2", store.getStoredCredentials().password)
    }

    @Test
    fun `a write that fails recreates the keys and retries once`() {
        failAead = 1
        val store = store()

        store.storeCredentials("participant@example.com", "hunter2")

        assertEquals(1, keysDeleted)
        assertEquals("hunter2", store.getStoredCredentials().password)
    }

    @Test
    fun `keys that cannot be created give empty credentials instead of crashing`() {
        failAead = Int.MAX_VALUE
        val store = store()

        store.storeCredentials("participant@example.com", "hunter2")

        assertEquals("" to "", store.getStoredCredentials().pair())
    }

    @Test
    fun `concurrent first use creates the keys once`() {
        val store = store()
        val start = CountDownLatch(1)
        val threads = (1..8).map { i ->
            thread {
                start.await(5, TimeUnit.SECONDS)
                if (i % 2 == 0) store.getStoredCredentials() else store.storeCredentials("a@b.com", "pw")
            }
        }
        start.countDown()
        threads.forEach { it.join(5_000) }

        assertEquals(1, aeadsCreated.get())
        assertEquals("a@b.com" to "pw", store.getStoredCredentials().pair())
    }

    @Test
    fun `an unencrypted keyset is encrypted under the Keystore without changing its keys`() {
        keystoreWorks = false
        store().storeCredentials("participant@example.com", "hunter2")
        val stored = prefs.getString("credentials", null)

        keystoreWorks = true
        val store = store()

        assertEquals("participant@example.com" to "hunter2", store.getStoredCredentials().pair())
        assertEquals(1, keysetsEncrypted)
        assertEquals(true, keysetEncrypted)
        // Same keys: nothing deleted and the ciphertext was not rewritten.
        assertEquals(0, keysDeleted)
        assertEquals(stored, prefs.getString("credentials", null))
        // Recorded once, by the start that could only keep the keyset unencrypted.
        assertEquals(1, unencryptedEvents)
    }

    @Test
    fun `a start killed before the keyset is encrypted loses nothing`() {
        keystoreWorks = false
        store().storeCredentials("participant@example.com", "hunter2")
        // A start that dies before the keyset write commits leaves exactly this state behind:
        // the same unencrypted keyset and the same ciphertext. The next start finishes the job.
        keystoreWorks = true

        assertEquals("participant@example.com" to "hunter2", store().getStoredCredentials().pair())
        assertEquals(true, keysetEncrypted)
    }

    @Test
    fun `when the Keystore upgrade fails the working unencrypted keyset is kept`() {
        keystoreWorks = false
        val store = store()
        store.storeCredentials("participant@example.com", "hunter2")

        assertEquals("participant@example.com" to "hunter2", store.getStoredCredentials().pair())
        assertEquals(0, keysDeleted)
        assertEquals(false, keysetEncrypted)
        // New logins are still saved on the unencrypted keyset.
        store.storeCredentials("participant@example.com", "new-password")
        assertEquals("new-password", store().getStoredCredentials().password)
    }

    @Test
    fun `keys that fail to load in one start keep the credentials for the next`() {
        store().storeCredentials("participant@example.com", "hunter2")
        failAead = 1

        assertEquals("" to "", store().getStoredCredentials().pair())
        assertEquals(0, keysDeleted)
        assertEquals("participant@example.com" to "hunter2", store().getStoredCredentials().pair())
        // A successful load clears the count, so later passing failures start from zero.
        assertFalse(prefs.contains("key_load_failures"))
    }

    @Test
    fun `keys that fail to load are reported as unavailable until the reset`() {
        store().storeCredentials("participant@example.com", "hunter2")
        failAead = Int.MAX_VALUE

        repeat(2) {
            val store = store()
            // Every read in a start that keeps the credentials says so, not just the first.
            repeat(3) { assertEquals(CredentialLoad.KeysUnavailable, store.loadCredentials()) }
        }
        // The third start resets them: from then on there is nothing stored.
        val third = store()
        assertEquals(CredentialLoad.Read(EmailPasswordData("", "")).pair(), third.loadCredentials().pair())
        assertEquals("" to "", third.getStoredCredentials().pair())
    }

    @Test
    fun `an old file left behind after a sign-out is never moved back in`() {
        legacy.stored = EmailPasswordData("participant@example.com", "hunter2")
        legacy.deletable = false
        val store = store()
        store.getStoredCredentials()

        store.clearCredentials()

        assertTrue(legacy.exists())
        assertEquals("" to "", store().getStoredCredentials().pair())
        assertEquals("" to "", store().getStoredCredentials().pair())
    }

    @Test
    fun `an old file left behind after a new login is never moved back in`() {
        legacy.stored = EmailPasswordData("old@example.com", "old")
        legacy.deletable = false

        store().storeCredentials("new@example.com", "new")
        prefs.edit().remove("credentials").commit()

        assertEquals("" to "", store().getStoredCredentials().pair())
    }

    @Test
    fun `an old file that cannot be read is kept and moved in a later start`() {
        legacy.stored = EmailPasswordData("participant@example.com", "hunter2")
        legacy.unreadable = true

        val first = store()
        assertEquals(CredentialLoad.KeysUnavailable, first.loadCredentials())
        assertEquals(CredentialLoad.KeysUnavailable, first.loadCredentials())
        assertTrue(legacy.exists())

        legacy.unreadable = false
        assertEquals("participant@example.com" to "hunter2", store().getStoredCredentials().pair())
        assertFalse(legacy.exists())
    }

    @Test
    fun `a move killed after saving but before retiring the old file does not block on an unreadable old file`() {
        // The move saved the credentials here, then the process died before the old file was retired.
        store().storeCredentials("participant@example.com", "hunter2")
        legacy.stored = EmailPasswordData("participant@example.com", "hunter2")
        metaPrefs.edit().remove("legacy_retired").commit()
        // On the next start the old file cannot be read.
        legacy.unreadable = true

        assertEquals("participant@example.com" to "hunter2", store().loadCredentials().pair())
        assertFalse(legacy.exists())
    }

    @Test
    fun `failed commits that still change memory never cost the old credentials`() {
        // Like Android: a failed commit updates the in-memory map but not the file.
        val disk = mutableMapOf<String, Any?>()
        legacy.stored = EmailPasswordData("participant@example.com", "hunter2")
        var failing = true
        val first = store(MemoryDiskPreferences(disk) { failing })

        // Both move attempts fail; the old credentials are still returned, and kept.
        assertEquals("participant@example.com" to "hunter2", first.getStoredCredentials().pair())
        // Memory now holds a ciphertext and maybe the retired flag that never reached the disk:
        // later reads in this process must not take them for a finished move.
        assertEquals("participant@example.com" to "hunter2", first.getStoredCredentials().pair())
        assertTrue(legacy.exists())
        assertFalse(disk.containsKey("credentials"))

        // Next start, with a working disk: the move happens for real.
        failing = false
        assertEquals(
            "participant@example.com" to "hunter2",
            store(
                MemoryDiskPreferences(disk) {
                    failing
                }
            ).getStoredCredentials().pair()
        )
        assertTrue(disk.containsKey("credentials"))
        assertFalse(legacy.exists())
    }

    @Test
    fun `a login after a failed move stops using the old credentials`() {
        val disk = mutableMapOf<String, Any?>()
        legacy.stored = EmailPasswordData("old@example.com", "old")
        legacy.deletable = false
        var failing = true
        val store = store(MemoryDiskPreferences(disk) { failing })
        assertEquals("old@example.com" to "old", store.getStoredCredentials().pair())

        failing = false
        store.storeCredentials("new@example.com", "new")

        assertEquals("new@example.com" to "new", store.getStoredCredentials().pair())
    }

    @Test
    fun `a reset that deletes the whole data file keeps the old file retired`() {
        // Signed out; the old file could not be deleted, so only the retired flag stops a move.
        legacy.stored = EmailPasswordData("old@example.com", "old")
        legacy.deletable = false
        store().clearCredentials()
        // Later the data file is deleted whole (the reset's fallback when removing fails)...
        prefs.edit().clear().commit()

        // ...and after a restart the signed-out account is not moved back in.
        assertEquals("" to "", store().getStoredCredentials().pair())
        assertTrue(legacy.exists())
    }

    @Test
    fun `an old file unreadable in three starts is retired`() {
        legacy.stored = EmailPasswordData("participant@example.com", "hunter2")
        legacy.unreadable = true

        repeat(2) { assertEquals(CredentialLoad.KeysUnavailable, store().loadCredentials()) }
        assertTrue(legacy.exists())

        assertEquals("" to "", store().loadCredentials().pair())
        assertFalse(legacy.exists())
    }

    @Test
    fun `keys that fail to load in three starts reset the storage`() {
        store().storeCredentials("participant@example.com", "hunter2")
        failAead = Int.MAX_VALUE

        repeat(2) {
            val store = store()
            // Several reads in one start count once.
            repeat(3) { assertEquals("" to "", store.getStoredCredentials().pair()) }
            assertTrue(prefs.contains("credentials"))
        }
        assertEquals(0, keysDeleted)

        store().getStoredCredentials()

        assertFalse(prefs.contains("credentials"))
        assertEquals(1, keysDeleted)
    }

    @Test
    fun `a sign-out whose commit fails deletes the keys so the account cannot come back`() {
        store().storeCredentials("participant@example.com", "hunter2")
        val store = store()
        store.getStoredCredentials()

        commitsFail = true
        store.clearCredentials()
        commitsFail = false

        // Its file was deleted instead, and the keys too.
        assertFalse(prefs.contains("credentials"))
        assertEquals(1, keysDeleted)
        assertEquals("" to "", store().getStoredCredentials().pair())
    }

    @Test
    fun `a sign-out that can neither remove nor delete the ciphertext still deletes the keys`() {
        store().storeCredentials("participant@example.com", "hunter2")
        val store = store()
        store.getStoredCredentials()

        commitsFail = true
        dataFileDeletable = false
        store.clearCredentials()
        commitsFail = false

        assertEquals(1, dataFileDeletes)
        assertEquals(1, keysDeleted)
        // The ciphertext is left, but no key can read it.
        assertTrue(prefs.contains("credentials"))
        assertEquals("" to "", store().getStoredCredentials().pair())
    }

    @Test
    fun `a failing key deletion does not stop the rest of a reset`() {
        store().storeCredentials("participant@example.com", "hunter2")
        aead = newAead() // the keys changed under the stored ciphertext
        failKeyDeletion = true

        assertEquals("" to "", store().getStoredCredentials().pair())
        assertFalse(prefs.contains("credentials"))
    }

    @Test
    fun `a sign-out that commits keeps the keys`() {
        val store = store()
        store.storeCredentials("participant@example.com", "hunter2")

        store.clearCredentials()

        assertEquals(0, keysDeleted)
        assertFalse(prefs.contains("credentials"))
    }

    @Test
    fun `a saved keyset is recognized as unencrypted or encrypted the way Tink writes it`() {
        AeadConfig.register()
        val handle = KeysetHandle.generateNew(KeyTemplates.get("AES256_GCM"))
        val cleartext = ByteArrayOutputStream().also {
            LegacyKeysetSerialization.serializeKeyset(
                handle,
                BinaryKeysetWriter.withOutputStream(it),
                InsecureSecretKeyAccess.get()
            )
        }.toByteArray()
        val encrypted = ByteArrayOutputStream().also {
            LegacyKeysetSerialization.serializeEncryptedKeyset(
                handle,
                BinaryKeysetWriter.withOutputStream(it),
                newAead(),
                ByteArray(0)
            )
        }.toByteArray()

        assertTrue(TinkCredentialStore.isCleartextKeyset(Hex.encode(cleartext)))
        assertFalse(TinkCredentialStore.isCleartextKeyset(Hex.encode(encrypted)))
        assertFalse(TinkCredentialStore.isCleartextKeyset(null))
        assertFalse(TinkCredentialStore.isCleartextKeyset("not hex"))
    }

    @Test
    fun `without a Keystore the credentials still work and each start records the event once`() {
        keystoreWorks = false
        val first = store()
        first.storeCredentials("participant@example.com", "hunter2")
        first.getStoredCredentials()
        assertEquals(1, unencryptedEvents)

        assertEquals("participant@example.com" to "hunter2", store().getStoredCredentials().pair())
        assertEquals(2, unencryptedEvents)
    }

    @Test
    fun `a process killed during a login does not bring the earlier account back`() {
        legacy.stored = EmailPasswordData("earlier@example.com", "earlier")
        legacy.deletable = false
        dieOnKeyLoad = true

        assertThrows(ProcessKilled::class.java) { store().storeCredentials("new@example.com", "new") }

        // The next start: the earlier account is not moved in.
        dieOnKeyLoad = false
        assertEquals("" to "", store().getStoredCredentials().pair())
    }

    @Test
    fun `a keyset whose write never reached the disk is not used`() {
        val disk = mutableMapOf<String, Any?>()
        var failing = true
        val keysetPrefs = MemoryDiskPreferences(disk) { failing }
        keysetPrefs.edit().putString("credentials_keyset", "new keyset").commit()

        // Only in memory: refused, so nothing is saved under keys a restart would lose.
        assertThrows(java.io.IOException::class.java) { TinkCredentialStore.requireSaved(keysetPrefs) }

        // Once a write gets through, memory and disk agree and the keyset is used.
        failing = false
        TinkCredentialStore.requireSaved(keysetPrefs)
        assertEquals("new keyset", disk["credentials_keyset"])
    }

    @Test
    fun `a login that cannot be saved still deletes the old file`() {
        legacy.stored = EmailPasswordData("earlier@example.com", "earlier")
        failAead = Int.MAX_VALUE

        store().storeCredentials("new@example.com", "new")

        assertFalse(legacy.exists())
    }

    @Test
    fun `a move that failed is not retried until the next start`() {
        legacy.stored = EmailPasswordData("participant@example.com", "hunter2")
        failAead = 2
        val store = store()
        store.getStoredCredentials()
        val loads = aeadsCreated.get()

        assertEquals("participant@example.com" to "hunter2", store.getStoredCredentials().pair())
        assertEquals(loads, aeadsCreated.get())
        assertTrue(legacy.exists())
    }

    @Test
    fun `credentials that decrypt but do not parse are reset without logging their contents`() {
        val logged = mutableListOf<String>()
        val tree = object : Timber.Tree() {
            override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
                logged += message
                t?.let { logged += it.toString() }
            }
        }
        Timber.plant(tree)
        try {
            val ciphertext = aead.encrypt("{\"email\":\"secret-email\",".encodeToByteArray(), ASSOCIATED_DATA)
            prefs.edit().putString("credentials", Base64.encodeToString(ciphertext, Base64.NO_WRAP)).commit()

            assertEquals("" to "", store().getStoredCredentials().pair())
            assertTrue(logged.isNotEmpty())
            assertFalse(logged.any { it.contains("secret-email") })
        } finally {
            Timber.uproot(tree)
        }
    }

    private fun EmailPasswordData.pair() = email to password

    private fun CredentialLoad.pair() = (this as CredentialLoad.Read).credentials.pair()

    /** Delegates to [real], except that every commit fails (and writes nothing) while [failing]. */
    private class FlakyPreferences(private val real: SharedPreferences, private val failing: () -> Boolean) :
        SharedPreferences by real {
        override fun edit(): SharedPreferences.Editor = FlakyEditor(real.edit())

        private inner class FlakyEditor(private val editor: SharedPreferences.Editor) :
            SharedPreferences.Editor by editor {
            override fun putString(key: String?, value: String?) = apply { editor.putString(key, value) }

            override fun remove(key: String?) = apply { editor.remove(key) }

            override fun putInt(key: String?, value: Int) = apply { editor.putInt(key, value) }

            override fun commit(): Boolean = if (failing()) false else editor.commit()
        }
    }

    /**
     * SharedPreferences as Android keeps them: edits always change the in-memory map, and a commit
     * writes the whole map to [disk] unless [failing]. A new instance is a new process.
     */
    private class MemoryDiskPreferences(
        private val disk: MutableMap<String, Any?>,
        private val failing: () -> Boolean
    ) : SharedPreferences {
        private val memory = disk.toMutableMap()

        override fun getAll(): MutableMap<String, *> = memory.toMutableMap()
        override fun getString(key: String?, defValue: String?) = memory[key] as String? ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?) = defValues
        override fun getInt(key: String?, defValue: Int) = memory[key] as Int? ?: defValue
        override fun getLong(key: String?, defValue: Long) = memory[key] as Long? ?: defValue
        override fun getFloat(key: String?, defValue: Float) = memory[key] as Float? ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean) = memory[key] as Boolean? ?: defValue
        override fun contains(key: String?) = memory.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) =
            Unit
        override fun unregisterOnSharedPreferenceChangeListener(
            l: SharedPreferences.OnSharedPreferenceChangeListener?
        ) = Unit

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val changes = mutableListOf<(MutableMap<String, Any?>) -> Unit>()
            private fun change(block: (MutableMap<String, Any?>) -> Unit) = apply { changes += block }
            override fun putString(key: String, value: String?) = change { it[key] = value }
            override fun putStringSet(key: String, values: MutableSet<String>?) = change { it[key] = values }
            override fun putInt(key: String, value: Int) = change { it[key] = value }
            override fun putLong(key: String, value: Long) = change { it[key] = value }
            override fun putFloat(key: String, value: Float) = change { it[key] = value }
            override fun putBoolean(key: String, value: Boolean) = change { it[key] = value }
            override fun remove(key: String) = change { it.remove(key) }
            override fun clear() = change { it.clear() }
            override fun commit(): Boolean {
                changes.forEach { it(memory) }
                if (failing()) return false
                disk.clear()
                disk.putAll(memory)
                return true
            }
            override fun apply() {
                commit()
            }
        }
    }

    private class FakeLegacy : LegacyCredentials {
        var stored: EmailPasswordData? = null

        /** When false, delete fails silently and the file stays, as a failed deleteSharedPreferences does. */
        var deletable = true

        override fun exists() = stored != null

        /** When set, read fails as a passing Keystore error would. */
        var unreadable = false

        override fun read() = if (unreadable) null else stored ?: EmailPasswordData("", "")

        override fun delete() {
            if (deletable) stored = null
        }
    }

    private companion object {
        val ASSOCIATED_DATA = "screenlake.credentials.v1".encodeToByteArray()

        fun newAead(): Aead {
            AeadConfig.register()
            return KeysetHandle.generateNew(KeyTemplates.get("AES256_GCM"))
                .getPrimitive(RegistryConfiguration.get(), Aead::class.java)
        }
    }
}
