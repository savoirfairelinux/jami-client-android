/*
 *  Copyright (C) 2004-2026 Savoir-faire Linux Inc.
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
package cx.ring.client.wizard

import androidx.leanback.app.GuidedStepSupportFragment
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import cx.ring.R
import cx.ring.tv.account.TVAccountWizard
import cx.ring.tv.account.TVJamiAccountCreationFragment
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TVIdentityCreation {
    @Test
    fun createIdentityOpensUsernameStepFirst() {
        ActivityScenario.launch(TVAccountWizard::class.java).use { scenario ->
            onView(withText(R.string.account_new_get_started)).perform(click())
            scenario.onActivity { activity ->
                val form = GuidedStepSupportFragment.getCurrentGuidedStepSupportFragment(
                    activity.supportFragmentManager
                ) as? TVJamiAccountCreationFragment
                    ?: throw AssertionError("Create an identity did not open the TV username step")
                val titles = form.actions.map { it.title?.toString() }
                assertFalse(activity.getString(R.string.open_the_gallery) in titles)
                assertFalse(activity.getString(R.string.identity_display_name) in titles)
                assertTrue(activity.getString(R.string.identity_username_hint) in titles)
                assertTrue(form.actions.any {
                    it.title == activity.getString(R.string.identity_create_cta) && !it.isEnabled
                })
                assertTrue(form.actions.any {
                    it.title == activity.getString(R.string.identity_create_anonymous) && it.isEnabled
                })
            }
        }
    }
}
