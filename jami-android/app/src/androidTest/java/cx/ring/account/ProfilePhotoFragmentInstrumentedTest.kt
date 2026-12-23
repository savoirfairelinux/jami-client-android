package cx.ring.account

import android.Manifest
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import androidx.camera.view.PreviewView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import cx.ring.R
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@LargeTest
@RunWith(AndroidJUnit4::class)
class ProfilePhotoFragmentInstrumentedTest {

    @get:Rule
    val grantPermissionRuleCamera: GrantPermissionRule =
        GrantPermissionRule.grant(Manifest.permission.CAMERA)

    private lateinit var scenario: ActivityScenario<AccountWizardActivity>
    private var fragmentResult: Bundle? = null
    private var hasFront = false
    private var hasBack = false

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val manager = context.getSystemService(CameraManager::class.java)
        hasFront = manager.cameraIdList.any {
            manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) ==
                CameraCharacteristics.LENS_FACING_FRONT
        }
        hasBack = manager.cameraIdList.any {
            manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) ==
                CameraCharacteristics.LENS_FACING_BACK
        }
        scenario = ActivityScenario.launch(AccountWizardActivity::class.java)
        scenario.onActivity { activity ->
            activity.supportFragmentManager.setFragmentResultListener(
                ProfilePhotoFragment.REQUEST_KEY_PHOTO,
                activity
            ) { _, bundle -> fragmentResult = bundle }
            activity.supportFragmentManager.beginTransaction()
                .replace(R.id.wizard_container, ProfilePhotoFragment())
                .addToBackStack(null)
                .commit()
        }
    }

    @After
    fun tearDown() {
        scenario.close()
    }

    @Test
    fun cameraSelectionNeverCrashesOnAvailableHardware() {
        val activity = currentActivity()
        if (!hasFront && !hasBack) {
            waitForFragmentRemoved(activity)
            return
        }

        val fragment = waitForFragmentReady(activity)
        val view = fragment.requireView()
        val capture = view.findViewById<View>(R.id.capture_button)
        val flip = view.findViewById<View>(R.id.flip_camera_button)
        val preview = view.findViewById<PreviewView>(R.id.viewFinder)

        assertTrue(capture.isEnabled)
        assertOnMain(activity) { assertNotNull(preview.controller) }
        assertEquals(hasFront && hasBack, flip.visibility == View.VISIBLE)

        repeat(4) {
            activity.runOnUiThread { flip.performClick() }
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            assertTrue(fragment.isAdded)
            assertOnMain(activity) { assertNotNull(preview.controller) }
            assertEquals(hasFront && hasBack, flip.visibility == View.VISIBLE)
        }
        assertNull(fragmentResult)
    }

    @Test
    fun captureProducesPhotoWhenCameraIsAvailable() {
        val activity = currentActivity()
        if (!hasFront && !hasBack) {
            waitForFragmentRemoved(activity)
            return
        }

        waitForFragmentReady(activity)
        onView(withId(R.id.capture_button)).perform(click())

        waitUntil(20_000) { fragmentResult != null }
        val uriString = fragmentResult?.getString(ProfilePhotoFragment.RESULT_URI)
        assertNotNull(uriString)
        val file = File(android.net.Uri.parse(uriString).path!!)
        assertTrue(file.exists())
        assertTrue(file.length() > 0)
        assertTrue(uriString!!.endsWith(".jpg"))

        waitForFragmentRemoved(activity)
        assertTrue(activity.supportFragmentManager.backStackEntryCount == 0)
    }

    @Test
    fun noCameraShowsErrorAndLeavesScreen() {
        if (hasFront || hasBack) return
        val activity = currentActivity()
        waitForFragmentRemoved(activity)
        assertTrue(activity.supportFragmentManager.backStackEntryCount == 0)
    }

    private fun assertOnMain(activity: AccountWizardActivity, block: () -> Unit) {
        var error: Throwable? = null
        activity.runOnUiThread {
            try {
                block()
            } catch (t: Throwable) {
                error = t
            }
        }
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        error?.let { throw it }
    }

    private fun currentActivity(): AccountWizardActivity {
        lateinit var activity: AccountWizardActivity
        scenario.onActivity { activity = it }
        return activity
    }

    private fun waitForFragmentReady(activity: AccountWizardActivity): ProfilePhotoFragment {
        var fragment: ProfilePhotoFragment? = null
        waitUntil(15_000) {
            val current = activity.supportFragmentManager.findFragmentById(R.id.wizard_container)
            if (current is ProfilePhotoFragment && current.view != null &&
                current.requireView().findViewById<View>(R.id.capture_button).isEnabled
            ) {
                fragment = current
                true
            } else false
        }
        return fragment!!
    }

    private fun waitForFragmentRemoved(activity: AccountWizardActivity) {
        waitUntil(10_000) {
            activity.supportFragmentManager.findFragmentById(R.id.wizard_container) !is ProfilePhotoFragment
        }
    }

    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        while (SystemClock.uptimeMillis() < deadline) {
            instrumentation.waitForIdleSync()
            if (condition()) return
            Thread.sleep(100)
        }
        assertTrue("Condition not met within $timeoutMs ms", condition())
    }
}
