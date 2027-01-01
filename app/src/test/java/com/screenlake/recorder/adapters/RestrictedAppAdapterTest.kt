package com.screenlake.recorder.adapters

import android.app.Application
import android.graphics.drawable.ColorDrawable
import android.view.ContextThemeWrapper
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import com.screenlake.R
import com.screenlake.data.model.RestrictedApp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What a restricted app's row shows, now set in code rather than by data binding. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class RestrictedAppAdapterTest {

    private val parent = FrameLayout(
        ContextThemeWrapper(ApplicationProvider.getApplicationContext(), R.style.Theme_Screenlake)
    )

    private fun app(restricted: Boolean, saving: Boolean = false) = RestrictedApp(
        packageName = "com.example.chat",
        name = "Chat",
        isUserRestricted = restricted,
        iconDrawable = ColorDrawable(),
        isSaving = saving
    )

    @Test
    fun `a captured app shows its icon and name with the switch on`() {
        val holder = RestrictedAppAdapter.WordViewHolder.create(parent)
        val app = app(restricted = false)

        holder.bind(app)

        assertSame(app.iconDrawable, holder.binding.appIcon.drawable)
        assertEquals("Chat", holder.binding.appName.text.toString())
        assertTrue(holder.binding.checkBox.isChecked)
        assertTrue(holder.binding.checkBox.isEnabled)
    }

    @Test
    fun `a restricted app shows the switch off, and a reused row follows the new app`() {
        val holder = RestrictedAppAdapter.WordViewHolder.create(parent)
        holder.bind(app(restricted = false))

        holder.bind(app(restricted = true, saving = true))

        assertFalse(holder.binding.checkBox.isChecked)
        // Off while the change is saved.
        assertFalse(holder.binding.checkBox.isEnabled)
    }
}
