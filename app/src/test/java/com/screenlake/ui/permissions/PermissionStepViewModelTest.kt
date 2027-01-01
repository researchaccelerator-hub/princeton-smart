package com.screenlake.ui.permissions

import app.cash.turbine.test
import com.screenlake.R
import com.screenlake.recorder.utilities.PermissionChecks
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The onboarding permission steps: granted in system settings, so checked again on return. */
class PermissionStepViewModelTest {

    private var usage = false
    private var power = false
    private var accessibility = false
    private val checks = mockk<PermissionChecks> {
        every { hasUsageAccess() } answers { usage }
        every { isIgnoringBatteryOptimizations() } answers { power }
        every { isAccessibilityServiceEnabled() } answers { accessibility }
    }

    @Test
    fun `without access the button asks for it and a tap requests it`() = runTest {
        val vm = UsageAccessViewModel(checks)

        assertFalse(vm.state.value.granted)
        assertEquals(R.string.grant_access, vm.state.value.buttonLabel)
        vm.effects.test {
            vm.onNextClicked()
            assertEquals(PermissionStepEffect.RequestAccess, awaitItem())
        }
    }

    @Test
    fun `access granted in settings is seen on return and the tap moves on`() = runTest {
        val vm = UsageAccessViewModel(checks)

        usage = true
        vm.refresh()

        assertTrue(vm.state.value.granted)
        assertEquals(R.string.next, vm.state.value.buttonLabel)
        vm.effects.test {
            vm.onNextClicked()
            assertEquals(PermissionStepEffect.Continue, awaitItem())
        }
    }

    @Test
    fun `a tap checks again, so access granted without a resume still counts`() = runTest {
        val vm = PowerAccessViewModel(checks)

        power = true
        vm.effects.test {
            vm.onNextClicked()
            assertEquals(PermissionStepEffect.Continue, awaitItem())
        }
    }

    @Test
    fun `access taken away in settings is seen on return`() {
        power = true
        val vm = PowerAccessViewModel(checks)
        assertTrue(vm.state.value.granted)

        power = false
        vm.refresh()

        assertFalse(vm.state.value.granted)
    }

    @Test
    fun `each step checks its own access`() {
        usage = true
        assertTrue(UsageAccessViewModel(checks).state.value.granted)
        assertFalse(PowerAccessViewModel(checks).state.value.granted)
        assertFalse(AccessibilityAccessViewModel(checks).state.value.granted)
    }

    @Test
    fun `the accessibility service turned on in settings is seen on return and moves on`() = runTest {
        val vm = AccessibilityAccessViewModel(checks)
        vm.effects.test {
            vm.onNextClicked()
            assertEquals(PermissionStepEffect.RequestAccess, awaitItem())

            accessibility = true
            vm.refresh()
            assertTrue(vm.state.value.granted)
            vm.onNextClicked()
            assertEquals(PermissionStepEffect.Continue, awaitItem())
        }
    }
}
