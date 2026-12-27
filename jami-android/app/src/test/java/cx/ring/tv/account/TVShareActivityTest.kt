/*
 *  Copyright (C) 2004-2025 Savoir-faire Linux Inc.
 *
 *  This program is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  This program is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *  along with this program. If not, see <https://www.gnu.org/licenses/>.
 */
package cx.ring.tv.account

import android.content.Intent
import cx.ring.R
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import dagger.hilt.android.testing.HiltTestApplication
import io.reactivex.rxjava3.core.Observable
import net.jami.services.AccountService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.`when`
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import javax.inject.Inject

@HiltAndroidTest
@RunWith(RobolectricTestRunner::class)
@Config(application = HiltTestApplication::class, sdk = [34])
class TVShareActivityTest {
    @get:Rule
    val hilt = HiltAndroidRule(this)

    @Inject lateinit var accounts: AccountService

    @Before
    fun setUp() {
        hilt.inject()
        `when`(accounts.currentAccountSubject).thenReturn(Observable.never())
    }

    @Test
    @Config(qualifiers = "w960dp-h540dp-land")
    fun survivesRecreationInWideLayout() = launchAndRecreate()

    @Test
    @Config(qualifiers = "w540dp-h960dp-port")
    fun survivesRecreationInDefaultLayout() = launchAndRecreate()

    private fun launchAndRecreate() {
        val intent = Intent(RuntimeEnvironment.getApplication(), TVShareActivity::class.java)
            .putExtra(TVShareActivity.KEY_ACCOUNT_URI, "jami:0123456789abcdef0123456789abcdef01234567")
        Robolectric.buildActivity(TVShareActivity::class.java, intent).use { controller ->
            controller.setup()
            assertShareShown(controller.get())
            controller.recreate()
            assertShareShown(controller.get())
        }
    }

    private fun assertShareShown(activity: TVShareActivity) {
        assertEquals(1, activity.supportFragmentManager.fragments.size)
        assertNotNull(activity.findViewById(R.id.qr_image))
    }
}
