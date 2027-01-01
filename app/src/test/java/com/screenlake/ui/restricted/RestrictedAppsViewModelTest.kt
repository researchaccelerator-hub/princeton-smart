package com.screenlake.ui.restricted

import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import com.screenlake.BuildConfig
import com.screenlake.data.database.entity.RestrictedAppPersistentEntity
import com.screenlake.data.model.RestrictedApp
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
    private val repository = mockk<RestrictedAppRepository>(relaxed = true)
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
        every { repository.allApps } returns rows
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
        coVerify(exactly = 1) { repository.insertRestrictedApps() }
    }

    @Test
    fun `a failure adding new apps still shows the saved list`() {
        coEvery { repository.insertRestrictedApps() } throws IllegalStateException("db")
        installed("com.a")
        val vm = viewModel()

        rows.value = listOf(row("Alpha", "com.a"))

        assertEquals(listOf("Alpha"), vm.state.value.names)
    }

    @Test
    fun `a toggle shows at once and saves a copy with the switched restriction`() {
        installed("com.a")
        rows.value = listOf(row("Alpha", "com.a", restricted = false, id = 7))
        val saved = mutableListOf<RestrictedApp>()
        coEvery { repository.saveUserRestriction(capture(saved)) } returns Unit
        val vm = viewModel()
        val shown = vm.state.value.apps.single()

        vm.onAppToggled(shown)

        assertTrue(vm.state.value.apps.single().isUserRestricted)
        assertFalse("the shown row is not changed in place", shown.isUserRestricted)
        assertEquals(7, saved.single().id)
        assertTrue(saved.single().isUserRestricted)
    }

    @Test
    fun `two quick toggles save in order and end where the participant left them`() {
        installed("com.a")
        rows.value = listOf(row("Alpha", "com.a"))
        val firstSave = CompletableDeferred<Unit>()
        val saved = mutableListOf<Boolean>()
        coEvery { repository.saveUserRestriction(any()) } coAnswers {
            saved += firstArg<RestrictedApp>().isUserRestricted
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
        coEvery { repository.saveUserRestriction(any()) } throws IllegalStateException("db")
        val vm = viewModel()

        vm.onAppToggled(vm.state.value.apps.single())

        assertTrue(vm.state.value.apps.single().isUserRestricted)
    }
}
