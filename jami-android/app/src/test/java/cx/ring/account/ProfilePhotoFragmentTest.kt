package cx.ring.account

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.os.Looper
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.view.LifecycleCameraController
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import com.google.android.material.button.MaterialButton
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import cx.ring.R
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.mockito.MockedConstruction
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.util.concurrent.Executor

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class ProfilePhotoFragmentTest {

    private lateinit var controller: ActivityController<HostActivity>
    private val activity get() = controller.get()
    private lateinit var cameraMocks: MockedConstruction<LifecycleCameraController>
    private lateinit var camera: LifecycleCameraController
    private val selectors = mutableListOf<CameraSelector>()
    private val boundControllers = mutableListOf<LifecycleCameraController>()

    private var frontAvailable = true
    private var backAvailable = true
    private var hasCameraThrows = false
    private var selectorFailure: RuntimeException? = null
    private var bindFailure: RuntimeException? = null
    private var takePictureFailure: RuntimeException? = null
    private var initFuture: SettableFuture<Void?> = SettableFuture.create()
    private var lastOutputOptions: ImageCapture.OutputFileOptions? = null
    private var lastCallback: ImageCapture.OnImageSavedCallback? = null
    private var fragmentResult: android.os.Bundle? = null

    @Before
    fun setUp() {
        cameraMocks = mockConstruction(LifecycleCameraController::class.java) { mock, _ ->
            camera = mock
            @Suppress("UNCHECKED_CAST")
            `when`(mock.initializationFuture).thenAnswer { initFuture as ListenableFuture<Void> }
            `when`(mock.hasCamera(any())).thenAnswer { invocation ->
                if (hasCameraThrows) throw IllegalStateException("camera info unavailable")
                when (invocation.getArgument<CameraSelector>(0)) {
                    CameraSelector.DEFAULT_FRONT_CAMERA -> frontAvailable
                    CameraSelector.DEFAULT_BACK_CAMERA -> backAvailable
                    else -> false
                }
            }
            doAnswer { invocation ->
                val selector = invocation.getArgument<CameraSelector>(0)
                selectorFailure?.let { throw it }
                selectors.add(selector)
                null
            }.`when`(mock).setCameraSelector(any())
            doAnswer { invocation ->
                bindFailure?.let { throw it }
                boundControllers.add(mock)
                null
            }.`when`(mock).bindToLifecycle(any())
            doAnswer { invocation ->
                takePictureFailure?.let { throw it }
                lastOutputOptions = invocation.getArgument(0)
                lastCallback = invocation.getArgument(2)
                null
            }.`when`(mock).takePicture(
                any<ImageCapture.OutputFileOptions>(),
                any<Executor>(),
                any<ImageCapture.OnImageSavedCallback>()
            )
        }
        controller = Robolectric.buildActivity(HostActivity::class.java)
        activity.setTheme(R.style.AppTheme)
        activity.supportFragmentManager.setFragmentResultListener(
            ProfilePhotoFragment.REQUEST_KEY_PHOTO,
            activity
        ) { _, bundle -> fragmentResult = bundle }
        controller.setup()
    }

    @After
    fun tearDown() {
        if (::cameraMocks.isInitialized) cameraMocks.close()
        if (::controller.isInitialized) controller.pause().stop().destroy()
        ShadowToast.reset()
    }

    @Test
    fun onlyFrontCameraSelectsFrontAndStartsCapture() {
        backAvailable = false
        grantCamera()
        initFuture.set(null)
        val fragment = launchFragment()
        idle()

        assertEquals(listOf(CameraSelector.DEFAULT_FRONT_CAMERA), selectors)
        assertEquals(listOf(camera), boundControllers)
        assertTrue(captureButton(fragment).isEnabled)
        assertFalse(flipButton(fragment).isVisible)
        assertSame(camera, viewFinder(fragment).controller)

        captureButton(fragment).performClick()
        idle()
        assertNotNull(lastOutputOptions)
        assertTrue(lastOutputOptions!!.metadata.isReversedHorizontal)
        assertNotNull(lastCallback)

        lastCallback!!.onImageSaved(ImageCapture.OutputFileResults(null))
        idle()
        assertNotNull(fragmentResult)
        assertTrue(fragmentResult!!.getString(ProfilePhotoFragment.RESULT_URI)!!.endsWith(".jpg"))
        assertTrue(activity.supportFragmentManager.backStackEntryCount == 0)
    }

    @Test
    fun onlyBackCameraFallsBackToBackAndDoesNotMirror() {
        frontAvailable = false
        grantCamera()
        initFuture.set(null)
        val fragment = launchFragment()
        idle()

        assertEquals(listOf(CameraSelector.DEFAULT_BACK_CAMERA), selectors)
        assertTrue(captureButton(fragment).isEnabled)
        assertFalse(flipButton(fragment).isVisible)

        captureButton(fragment).performClick()
        idle()
        assertNotNull(lastOutputOptions)
        assertFalse(lastOutputOptions!!.metadata.isReversedHorizontal)
    }

    @Test
    fun bothCamerasShowFlipAndSwitchUpdatesMirroring() {
        grantCamera()
        initFuture.set(null)
        val fragment = launchFragment()
        idle()

        assertTrue(flipButton(fragment).isVisible)
        assertEquals(listOf(CameraSelector.DEFAULT_FRONT_CAMERA), selectors)

        flipButton(fragment).performClick()
        idle()
        assertEquals(
            listOf(CameraSelector.DEFAULT_FRONT_CAMERA, CameraSelector.DEFAULT_BACK_CAMERA),
            selectors
        )

        captureButton(fragment).performClick()
        idle()
        assertFalse(lastOutputOptions!!.metadata.isReversedHorizontal)

        flipButton(fragment).performClick()
        idle()
        assertEquals(
            listOf(
                CameraSelector.DEFAULT_FRONT_CAMERA,
                CameraSelector.DEFAULT_BACK_CAMERA,
                CameraSelector.DEFAULT_FRONT_CAMERA
            ),
            selectors
        )
        captureButton(fragment).performClick()
        idle()
        assertTrue(lastOutputOptions!!.metadata.isReversedHorizontal)
    }

    @Test
    fun noCameraShowsErrorAndPopsBack() {
        frontAvailable = false
        backAvailable = false
        grantCamera()
        val fragment = launchFragment()
        val button = captureButton(fragment)
        initFuture.set(null)
        idle()

        assertEquals(activity.getString(R.string.camera_error), ShadowToast.getTextOfLatestToast())
        assertTrue(activity.supportFragmentManager.backStackEntryCount == 0)
        assertTrue(selectors.isEmpty())
        assertTrue(boundControllers.isEmpty())
        assertFalse(button.isEnabled)
    }

    @Test
    fun flipIsHiddenWhenTargetCameraIsUnavailable() {
        grantCamera()
        initFuture.set(null)
        val fragment = launchFragment()
        idle()
        assertTrue(flipButton(fragment).isVisible)

        backAvailable = false
        flipButton(fragment).performClick()
        idle()

        assertEquals(listOf(CameraSelector.DEFAULT_FRONT_CAMERA), selectors)
        assertFalse(flipButton(fragment).isVisible)

        captureButton(fragment).performClick()
        idle()
        assertTrue(lastOutputOptions!!.metadata.isReversedHorizontal)
    }

    @Test
    fun flipFailureKeepsCurrentCameraAndShowsError() {
        grantCamera()
        initFuture.set(null)
        val fragment = launchFragment()
        idle()

        selectorFailure = IllegalStateException("no back camera")
        flipButton(fragment).performClick()
        idle()

        assertEquals(activity.getString(R.string.camera_error), ShadowToast.getTextOfLatestToast())
        assertEquals(listOf(CameraSelector.DEFAULT_FRONT_CAMERA), selectors)
        assertTrue(flipButton(fragment).isVisible)

        captureButton(fragment).performClick()
        idle()
        assertTrue(lastOutputOptions!!.metadata.isReversedHorizontal)
    }

    @Test
    fun initialSelectorFailureShowsErrorAndPopsBack() {
        grantCamera()
        selectorFailure = IllegalStateException("cannot select camera")
        val fragment = launchFragment()
        val button = captureButton(fragment)
        initFuture.set(null)
        idle()

        assertEquals(activity.getString(R.string.camera_error), ShadowToast.getTextOfLatestToast())
        assertTrue(activity.supportFragmentManager.backStackEntryCount == 0)
        assertTrue(boundControllers.isEmpty())
        assertFalse(button.isEnabled)
    }

    @Test
    fun bindFailureShowsErrorAndKeepsCaptureDisabled() {
        grantCamera()
        bindFailure = IllegalStateException("cannot bind camera")
        val fragment = launchFragment()
        val button = captureButton(fragment)
        initFuture.set(null)
        idle()

        assertEquals(activity.getString(R.string.camera_error), ShadowToast.getTextOfLatestToast())
        assertTrue(activity.supportFragmentManager.backStackEntryCount == 0)
        assertFalse(button.isEnabled)

        button.isEnabled = true
        button.performClick()
        idle()
        verify(camera, never()).takePicture(
            any<ImageCapture.OutputFileOptions>(),
            any<Executor>(),
            any<ImageCapture.OnImageSavedCallback>()
        )
    }

    @Test
    fun permissionDeniedShowsToastAndPopsBack() {
        denyCamera()
        initFuture.set(null)
        val fragment = launchFragment()
        idle()

        val request = shadowOf(activity).lastRequestedPermission
        assertNotNull(request)
        assertEquals(listOf(Manifest.permission.CAMERA), request.requestedPermissions.toList())
        assertFalse(captureButton(fragment).isEnabled)
        assertTrue(boundControllers.isEmpty())

        activity.onRequestPermissionsResult(
            request.requestCode,
            arrayOf(Manifest.permission.CAMERA),
            intArrayOf(PackageManager.PERMISSION_DENIED)
        )
        idle()

        assertEquals(
            activity.getString(R.string.camera_permission_denied),
            ShadowToast.getTextOfLatestToast()
        )
        assertTrue(activity.supportFragmentManager.backStackEntryCount == 0)
    }

    @Test
    fun permissionGrantedStartsCameraAfterInitialization() {
        denyCamera()
        initFuture.set(null)
        val fragment = launchFragment()
        idle()
        val request = shadowOf(activity).lastRequestedPermission
        assertNotNull(request)
        assertTrue(boundControllers.isEmpty())

        shadowOf(activity.application).grantPermissions(Manifest.permission.CAMERA)
        activity.onRequestPermissionsResult(
            request.requestCode,
            arrayOf(Manifest.permission.CAMERA),
            intArrayOf(PackageManager.PERMISSION_GRANTED)
        )
        idle()

        assertEquals(listOf(camera), boundControllers)
        assertTrue(captureButton(fragment).isEnabled)
    }

    @Test
    fun permissionGrantedBeforeInitializationFinishesStartsCamera() {
        denyCamera()
        val fragment = launchFragment()
        idle()
        val request = shadowOf(activity).lastRequestedPermission
        assertNotNull(request)
        shadowOf(activity.application).grantPermissions(Manifest.permission.CAMERA)
        activity.onRequestPermissionsResult(
            request.requestCode,
            arrayOf(Manifest.permission.CAMERA),
            intArrayOf(PackageManager.PERMISSION_GRANTED)
        )
        idle()
        assertTrue(boundControllers.isEmpty())

        initFuture.set(null)
        idle()
        assertEquals(listOf(camera), boundControllers)
        assertTrue(captureButton(fragment).isEnabled)
    }

    @Test
    fun captureIsIgnoredBeforeCameraIsStarted() {
        grantCamera()
        val fragment = launchFragment()
        idle()
        assertFalse(captureButton(fragment).isEnabled)

        captureButton(fragment).isEnabled = true
        captureButton(fragment).performClick()
        idle()
        verify(camera, never()).takePicture(
            any<ImageCapture.OutputFileOptions>(),
            any<Executor>(),
            any<ImageCapture.OnImageSavedCallback>()
        )
    }

    @Test
    fun initializationFailureStillFallsBackToAvailableCamera() {
        grantCamera()
        initFuture.setException(IllegalStateException("initialization failed"))
        val fragment = launchFragment()
        idle()

        assertEquals(listOf(CameraSelector.DEFAULT_FRONT_CAMERA), selectors)
        assertEquals(listOf(camera), boundControllers)
        assertTrue(captureButton(fragment).isEnabled)
    }

    @Test
    fun hasCameraExceptionIsTreatedAsUnavailable() {
        grantCamera()
        hasCameraThrows = true
        val fragment = launchFragment()
        val button = captureButton(fragment)
        initFuture.set(null)
        idle()

        assertEquals(activity.getString(R.string.camera_error), ShadowToast.getTextOfLatestToast())
        assertTrue(activity.supportFragmentManager.backStackEntryCount == 0)
        assertTrue(selectors.isEmpty())
        assertFalse(button.isEnabled)
    }

    @Test
    fun lateInitializationAfterViewDestroyedIsIgnored() {
        grantCamera()
        val fragment = launchFragment()
        idle()
        assertTrue(selectors.isEmpty())

        activity.supportFragmentManager.beginTransaction().remove(fragment).commitNow()
        idle()
        initFuture.set(null)
        idle()

        assertTrue(selectors.isEmpty())
        assertTrue(boundControllers.isEmpty())
        verify(camera, never()).hasCamera(any())
    }

    @Test
    fun takePictureExceptionDoesNotCrash() {
        grantCamera()
        takePictureFailure = IllegalStateException("capture failed")
        initFuture.set(null)
        val fragment = launchFragment()
        idle()

        captureButton(fragment).performClick()
        idle()
        assertNull(fragmentResult)
        assertTrue(fragment.isAdded)
    }

    @Test
    fun imageSavedAfterViewDestroyedIsIgnored() {
        grantCamera()
        initFuture.set(null)
        val fragment = launchFragment()
        idle()
        captureButton(fragment).performClick()
        idle()
        val callback = lastCallback
        assertNotNull(callback)

        activity.supportFragmentManager.beginTransaction().remove(fragment).commitNow()
        idle()
        callback!!.onImageSaved(ImageCapture.OutputFileResults(null))
        idle()

        assertNull(fragmentResult)
    }

    @Test
    fun closeButtonPopsBack() {
        grantCamera()
        initFuture.set(null)
        val fragment = launchFragment()
        idle()

        fragment.requireView().findViewById<MaterialButton>(R.id.close_button).performClick()
        idle()
        assertTrue(activity.supportFragmentManager.backStackEntryCount == 0)
    }

    @Test
    fun viewRecreationUsesNewControllerAndIgnoresOldFuture() {
        grantCamera()
        val fragment = launchFragment()
        idle()
        val oldController = camera
        val oldFuture = initFuture

        initFuture = SettableFuture.create()
        activity.supportFragmentManager.beginTransaction().detach(fragment).commitNow()
        idle()
        activity.supportFragmentManager.beginTransaction().attach(fragment).commitNow()
        idle()
        val newController = camera
        assertTrue(oldController !== newController)
        assertTrue(selectors.isEmpty())

        oldFuture.set(null)
        idle()
        assertTrue(selectors.isEmpty())

        initFuture.set(null)
        idle()
        assertEquals(listOf(CameraSelector.DEFAULT_FRONT_CAMERA), selectors)
        assertEquals(listOf(newController), boundControllers)
    }

    private fun launchFragment(): ProfilePhotoFragment {
        val fragment = ProfilePhotoFragment()
        activity.supportFragmentManager.beginTransaction()
            .replace(android.R.id.content, fragment)
            .addToBackStack(null)
            .commit()
        activity.supportFragmentManager.executePendingTransactions()
        shadowOf(Looper.getMainLooper()).idle()
        return fragment
    }

    private fun idle() {
        shadowOf(Looper.getMainLooper()).idle()
        activity.supportFragmentManager.executePendingTransactions()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun grantCamera() {
        shadowOf(activity.application).grantPermissions(Manifest.permission.CAMERA)
        assertTrue(
            ContextCompat.checkSelfPermission(
                activity,
                Manifest.permission.CAMERA
            ) == PackageManager.PERMISSION_GRANTED
        )
    }

    private fun denyCamera() {
        shadowOf(activity.application).denyPermissions(Manifest.permission.CAMERA)
        assertTrue(
            ContextCompat.checkSelfPermission(
                activity,
                Manifest.permission.CAMERA
            ) == PackageManager.PERMISSION_DENIED
        )
    }

    private fun captureButton(fragment: Fragment): MaterialButton =
        fragment.requireView().findViewById(R.id.capture_button)

    private fun flipButton(fragment: Fragment): MaterialButton =
        fragment.requireView().findViewById(R.id.flip_camera_button)

    private fun viewFinder(fragment: Fragment): PreviewView =
        fragment.requireView().findViewById(R.id.viewFinder)

    class HostActivity : AppCompatActivity()
}
