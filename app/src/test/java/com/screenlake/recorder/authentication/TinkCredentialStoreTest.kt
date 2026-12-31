package com.screenlake.recorder.authentication

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import com.screenlake.data.model.EmailPasswordData
import java.security.GeneralSecurityException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    @Before
    fun setUp() {
        prefs = ApplicationProvider.getApplicationContext<Context>()
            .getSharedPreferences("credentials_store_test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
    }

    private fun store() = TinkCredentialStore(
        preferences = { prefs },
        legacy = legacy,
        loadKeys = {
            aeadsCreated.incrementAndGet()
            if (failAead > 0) {
                failAead--
                throw GeneralSecurityException("Keystore unavailable")
            }
            val encrypted = keysetEncrypted ?: keystoreWorks.also { keysetEncrypted = it }
            TinkCredentialStore.CredentialKeys(aead, encrypted)
        },
        deleteKeys = {
            keysDeleted++
            aead = newAead()
            keysetEncrypted = null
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
    fun `an unencrypted keyset is replaced under the Keystore and the credentials survive`() {
        keystoreWorks = false
        store().storeCredentials("participant@example.com", "hunter2")
        val deletesBefore = keysDeleted

        keystoreWorks = true
        val store = store()

        assertEquals("participant@example.com" to "hunter2", store.getStoredCredentials().pair())
        assertEquals(deletesBefore + 1, keysDeleted)
        // Recorded once, by the start that could only keep the keyset unencrypted.
        assertEquals(1, unencryptedEvents)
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

    private class FakeLegacy : LegacyCredentials {
        var stored: EmailPasswordData? = null

        override fun exists() = stored != null

        override fun read() = stored ?: EmailPasswordData("", "")

        override fun delete() {
            stored = null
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
