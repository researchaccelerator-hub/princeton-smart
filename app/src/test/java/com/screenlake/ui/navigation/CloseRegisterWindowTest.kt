package com.screenlake.ui.navigation

import android.app.Application
import androidx.lifecycle.ViewModelStore
import androidx.navigation.NavDestination
import androidx.navigation.NavHostController
import androidx.navigation.Navigator
import androidx.navigation.navOptions
import androidx.test.core.app.ApplicationProvider
import com.screenlake.R
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The account flows' Cancel and Close (closeRegisterWindow), on the app's real navigation graph. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class CloseRegisterWindowTest {

    /** Records destinations without creating fragments. */
    private class StubNavigator(private val name: String) : Navigator<NavDestination>() {
        override fun createDestination() = NavDestination(name)
    }

    private fun controller() = NavHostController(ApplicationProvider.getApplicationContext()).apply {
        setViewModelStore(ViewModelStore())
        listOf("fragment", "dialog", "activity").forEach { navigatorProvider.addNavigator(it, StubNavigator(it)) }
        setGraph(R.navigation.nav_graph)
    }

    private val NavHostController.stack get() = currentBackStack.value.mapNotNull {
        it.destination.id.takeIf { id -> id != R.id.nav_graph }
    }

    @Test
    fun `closing a flow that Home opened leaves only the chooser`() {
        val nav = controller()
        // As the app opens Home: nothing behind it, not even the chooser.
        nav.navigate(R.id.screenRecordFragment, null, navOptions { popUpTo(R.id.nav_graph) { inclusive = true } })
        assertEquals(listOf(R.id.screenRecordFragment), nav.stack)
        nav.navigate(R.id.loginFragment)
        nav.navigate(R.id.registerNameEmailFragment)

        nav.navigate(R.id.closeRegisterWindow)

        assertEquals(listOf(R.id.registerOrLoginFragment), nav.stack)
    }

    @Test
    fun `closing a flow begun at the chooser leaves only a new chooser`() {
        val nav = controller()
        nav.navigate(R.id.registerNameEmailFragment)

        nav.navigate(R.id.closeRegisterWindow)

        assertEquals(listOf(R.id.registerOrLoginFragment), nav.stack)
    }
}
