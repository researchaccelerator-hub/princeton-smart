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
    fun `a toggle saves a copy with the switched restriction, and the saved row drives the switch`() {
        installed("com.a")
        rows.value = listOf(row("Alpha", "com.a", restricted = false, id = 7))
        val vm = viewModel()
        val shown = vm.state.value.apps.single()

        vm.onAppToggled(shown)

        coVerify(exactly = 1) { dao.updateRestrictedApp(7, true) }
        assertFalse("the shown row is not changed in place", shown.isUserRestricted)
        // Nothing optimistic: the switch shows the saved value until a reading shows the change.
        assertFalse(vm.state.value.apps.single().isUserRestricted)
        rows.value = listOf(row("Alpha", "com.a", restricted = true, id = 7))
        assertTrue(vm.state.value.apps.single().isUserRestricted)
    }

    @Test
    fun `the switch is disabled while its save runs, and taps meanwhile are ignored`() {
        installed("com.a", "com.b")
        rows.value = listOf(row("Alpha", "com.a"), row("Beta", "com.b"))
        val save = CompletableDeferred<Unit>()
        coEvery { dao.updateRestrictedApp(any(), any()) } coAnswers { save.await() }
        val vm = viewModel()

        vm.onAppToggled(vm.state.value.apps.first())
        assertEquals(setOf("com.a"), vm.state.value.savingPackages)
        assertTrue(vm.state.value.apps.first().isSaving)
        assertFalse("other apps stay usable", vm.state.value.apps.last().isSaving)
        vm.onAppToggled(vm.state.value.apps.first())
        coVerify(exactly = 1) { dao.updateRestrictedApp(any(), any()) }

        save.complete(Unit)
        assertEquals(emptySet<String>(), vm.state.value.savingPackages)
        assertFalse(vm.state.value.apps.first().isSaving)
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
        assertFalse("usable again", vm.state.value.apps.single().isSaving)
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
    fun `an app with no icon is looked up once, not on every reading`() {
        installed("com.a")
        rows.value = listOf(row("Alpha", "com.a"), row("Gone", "com.gone"))
        val vm = viewModel()

        rows.value = listOf(row("Alpha", "com.a", restricted = true), row("Gone", "com.gone"))

        assertEquals(listOf("Alpha"), vm.state.value.names)
        assertEquals(2, appIcons.lookups)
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
