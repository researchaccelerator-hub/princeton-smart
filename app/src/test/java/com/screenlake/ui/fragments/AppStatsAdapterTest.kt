package com.screenlake.ui.fragments

import android.app.Application
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.screenlake.R
import com.screenlake.data.model.AppStat
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A row of the stats screen's per-app list, bound through ViewBinding. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class AppStatsAdapterTest {

    private val parent = FrameLayout(ApplicationProvider.getApplicationContext())

    @Test
    fun `a row shows the app and its screenshot count`() {
        val adapter = AppStatsAdapter()
        adapter.submitList(listOf(AppStat("Chat", 1), AppStat("Maps", 12)))
        val holder = adapter.onCreateViewHolder(parent, 0)

        adapter.onBindViewHolder(holder, 1)

        assertEquals(2, adapter.itemCount)
        assertEquals("Maps", holder.itemView.findViewById<TextView>(R.id.tv_app_name).text.toString())
        val expected = parent.resources.getQuantityString(R.plurals.stats_screenshot_count, 12, 12)
        assertEquals(expected, holder.itemView.findViewById<TextView>(R.id.tv_count).text.toString())
    }
}
