package com.screenlake.ui.restricted

import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import androidx.test.core.app.ApplicationProvider
import app.cash.turbine.test
import com.screenlake.BuildConfig
import com.screenlake.data.database.dao.RestrictedAppDao
import com.screenlake.data.database.entity.RestrictedAppPersistentEntity
import com.screenlake.data.repository.CaptureStateRepository
import com.screenlake.data.repository.RestrictedAppRepository
import com.screenlake.recorder.utilities.AppIcons
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = android.app.Application::class)
class RestrictedAppsViewModelTest {

    private val rows = MutableStateFlow<List<RestrictedAppPersistentEntity>>(emptyList())

    // A real repository over a mocked DAO: mocking the final repository class itself was
    // unreliable across the Robolectric suite.
    private val dao = mockk<RestrictedAppDao>(relaxed = true) {
        // Read when the repository is built.
        every { getAllRestrictedAppsFlow() } returns rows
    }
    private val repository = RestrictedAppRepository(
        ApplicationProvider.getApplicationContext(),
        dao,
        CaptureStateRepository(),
        UnconfinedTestDispatcher()
    )
    private val icons = mutableMapOf<String, Drawable?>()
    private val appIcons = object : AppIcons {
        var lookups = 0
        override fun icon(packageName: String): Drawable? {
            lookups++
            return icons[packageName]
        }
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun viewModel() = RestrictedAppsViewModel(repository, appIcons, UnconfinedTestDispatcher())

    private fun row(name: String, pkg: String, restricted: Boolean = false, id: Int = pkg.hashCode()) =
        RestrictedAppPersistentEntity(name, pkg, restricted).apply { this.id = id }

    private fun installed(vararg pkgs: String) = pkgs.forEach { icons[it] = ColorDrawable() }

    private val RestrictedAppsUiState.names get() = apps.map { it.name }

    @Test
    fun `installed apps are listed by name, without this app or apps with no icon`() {
        installed("com.b", "com.a", BuildConfig.APPLICATION_ID)
        val vm = viewModel()

        rows.value = listOf(
            row("Bravo", "com.b"),
            row("Alpha", "com.a"),
            row("Self", BuildConfig.APPLICATION_ID),
            row("Gone", "com.gone")
        )

        assertFalse(vm.state.value.loading)
        assertEquals(listOf("Alpha", "Bravo"), vm.state.value.names)
    }

    @Test
    fun `newly installed apps are added before the list is read`() {
        viewModel()
        // Robolectric reports this test app as installed.
        coVerify(atLeast = 1) { dao.insertRestrictedApp(any()) }
    }

    @Test
    fun `a failure adding new apps still shows the saved list`() {
        coEvery { dao.insertRestrictedApp(any()) } throws IllegalStateException("db")
        installed("com.a")
        val vm = viewModel()

        rows.value = listOf(row("Alpha", "com.a"))

        assertEquals(listOf("Alpha"), vm.state.value.names)
    }

    @Test
    fun `a toggle shows at once and saves a copy with the switched restriction`() {
        installed("com.a")
        rows.value = listOf(row("Alpha", "com.a", restricted = false, id = 7))
        val vm = viewModel()
        val shown = vm.state.value.apps.single()

        vm.onAppToggled(shown)

        assertTrue(vm.state.value.apps.single().isUserRestricted)
        assertFalse("the shown row is not changed in place", shown.isUserRestricted)
        coVerify(exactly = 1) { dao.updateRestrictedApp(7, true) }
    }

    @Test
    fun `two quick toggles save in order and end where the participant left them`() {
        installed("com.a")
        rows.value = listOf(row("Alpha", "com.a"))
        val firstSave = CompletableDeferred<Unit>()
        val saved = mutableListOf<Boolean>()
        coEvery { dao.updateRestrictedApp(any(), any()) } coAnswers {
            saved += secondArg<Boolean>()
            if (saved.size == 1) firstSave.await()
        }
        val vm = viewModel()

        vm.onAppToggled(vm.state.value.apps.single())
        vm.onAppToggled(vm.state.value.apps.single())
        firstSave.complete(Unit)

        assertFalse(vm.state.value.apps.single().isUserRestricted)
        assertEquals(listOf(true, false), saved)
    }

    @Test
    fun `an earlier save's reading cannot show an older choice while a later one is saving`() {
        installed("com.a")
        rows.value = listOf(row("Alpha", "com.a"))
        val firstSave = CompletableDeferred<Unit>()
        val secondSave = CompletableDeferred<Unit>()
        var saves = 0
        coEvery { dao.updateRestrictedApp(any(), any()) } coAnswers {
            if (++saves == 1) firstSave.await() else secondSave.await()
        }
        val vm = viewModel()

        vm.onAppToggled(vm.state.value.apps.single()) // off
        vm.onAppToggled(vm.state.value.apps.single()) // back on
        firstSave.complete(Unit)
        // The rows as the first save left them arrive while the second is still saving.
        rows.value = listOf(row("Alpha", "com.a", restricted = true))

        assertFalse(vm.state.value.apps.single().isUserRestricted)

        secondSave.complete(Unit)
        rows.value = listOf(row("Alpha", "com.a", restricted = false))
        assertFalse(vm.state.value.apps.single().isUserRestricted)
    }

    @Test
    fun `a saved choice stays shown until a reading of the rows shows it`() {
        installed("com.a")
        rows.value = listOf(row("Alpha", "com.a"))
        val vm = viewModel()

        vm.onAppToggled(vm.state.value.apps.single())
        // The save has returned; an older reading of the rows still arrives afterwards.
        // (A new timestamp, so it is a new emission: the id is not part of a row's equality.)
        rows.value = listOf(
            RestrictedAppPersistentEntity("Alpha", "com.a", false, timestamp = "older").apply {
                id = "com.a".hashCode()
            }
        )
        assertTrue(vm.state.value.apps.single().isUserRestricted)

        // A reading that shows the choice ends it; later readings are shown as they are.
        rows.value = listOf(row("Alpha", "com.a", restricted = true))
        rows.value = listOf(row("Alpha", "com.a", restricted = false))
        assertFalse(vm.state.value.apps.single().isUserRestricted)
    }

    @Test
    fun `saves that finish before any new reading are not ended by a reading from before them`() {
        installed("com.a")
        rows.value = listOf(row("Alpha", "com.a"))
        val vm = viewModel()

        // On, then off again: both saves finish while the last reading still shows the first
        // value (off), which equals the latest choice but was taken before the writes.
        vm.onAppToggled(vm.state.value.apps.single())
        vm.onAppToggled(vm.state.value.apps.single())
        assertFalse(vm.state.value.apps.single().isUserRestricted)

        // The first write's reading (on) arrives late: the latest choice still shows.
        rows.value = listOf(row("Alpha", "com.a", restricted = true))
        assertFalse(vm.state.value.apps.single().isUserRestricted)

        // The second write's reading shows it, and ends it.
        rows.value = listOf(row("Alpha", "com.a", restricted = false))
        assertFalse(vm.state.value.apps.single().isUserRestricted)
        rows.value = listOf(row("Alpha", "com.a", restricted = true))
        assertTrue("shown as read once the choice is confirmed", vm.state.value.apps.single().isUserRestricted)
    }

    @Test
    fun `a failed save goes back to the saved value and says so`() = runTest {
        installed("com.a")
        rows.value = listOf(row("Alpha", "com.a"))
        coEvery { dao.updateRestrictedApp(any(), any()) } throws IllegalStateException("db")
        val vm = viewModel()

        vm.effects.test {
            vm.onAppToggled(vm.state.value.apps.single())
            assertEquals(RestrictedAppsEffect.SaveFailed, awaitItem())
        }
        assertFalse(vm.state.value.apps.single().isUserRestricted)
    }

    @Test
    fun `saved changes are shown and icons are looked up once`() {
        installed("com.a")
        rows.value = listOf(row("Alpha", "com.a"))
        val vm = viewModel()

        rows.value = listOf(row("Alpha", "com.a", restricted = true))

        assertTrue(vm.state.value.apps.single().isUserRestricted)
        assertEquals(1, appIcons.lookups)
    }

    @Test
    fun `a failed save does not crash the screen`() {
        installed("com.a")
        rows.value = listOf(row("Alpha", "com.a"))
        coEvery { dao.updateRestrictedApp(any(), any()) } throws IllegalStateException("db")
        val vm = viewModel()

        vm.onAppToggled(vm.state.value.apps.single())

        assertFalse(vm.state.value.apps.single().isUserRestricted)
    }
}
