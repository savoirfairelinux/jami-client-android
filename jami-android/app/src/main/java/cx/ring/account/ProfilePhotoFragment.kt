package cx.ring.account

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.view.LifecycleCameraController
import androidx.core.content.ContextCompat
import androidx.core.os.bundleOf
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.setFragmentResult
import cx.ring.R
import cx.ring.databinding.FragAccProfilePhotoBinding
import cx.ring.utils.AndroidFileUtils

class ProfilePhotoFragment : Fragment() {

    private var _binding: FragAccProfilePhotoBinding? = null
    private val binding get() = _binding!!
    private lateinit var cameraController: LifecycleCameraController

    private var isFrontCamera = true
    private var hasFrontCamera = false
    private var hasBackCamera = false
    private var cameraReady = false
    private var cameraStarted = false

    private val requestPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { isGranted: Boolean ->
            if (_binding == null) return@registerForActivityResult
            if (isGranted) {
                startCamera()
            } else {
                Toast.makeText(requireContext(), R.string.camera_permission_denied, Toast.LENGTH_SHORT).show()
                parentFragmentManager.popBackStack()
            }
        }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragAccProfilePhotoBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val controller = LifecycleCameraController(requireContext())
        cameraController = controller
        controller.setEnabledUseCases(LifecycleCameraController.IMAGE_CAPTURE)

        val initializationFuture = controller.initializationFuture
        initializationFuture.addListener({
            if (_binding == null || cameraController !== controller) return@addListener
            try {
                initializationFuture.get()
            } catch (e: Exception) {
                // The default camera selector may be unavailable (e.g. no back camera).
                // Continue so we can fall back to an available camera if possible.
                Log.w(TAG, "Camera initialization completed with error", e)
            }
            onCameraInitialized()
        }, ContextCompat.getMainExecutor(requireContext()))

        binding.captureButton.isEnabled = false
        binding.flipCameraButton.isVisible = false

        if (!checkCameraPermission()) {
            requestPermissionLauncher.launch(Manifest.permission.CAMERA)
        }

        binding.captureButton.setOnClickListener { takePhoto() }
        binding.closeButton.setOnClickListener { parentFragmentManager.popBackStack() }
        binding.flipCameraButton.setOnClickListener { switchCamera() }
    }

    override fun onDestroyView() {
        _binding?.viewFinder?.controller = null
        _binding = null
        cameraReady = false
        cameraStarted = false
        super.onDestroyView()
    }

    private fun checkCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            requireContext(),
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED

    private fun onCameraInitialized() {
        val binding = _binding ?: return
        hasFrontCamera = hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA)
        hasBackCamera = hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)
        binding.flipCameraButton.isVisible = hasFrontCamera && hasBackCamera

        val initialSelector = when {
            hasFrontCamera -> CameraSelector.DEFAULT_FRONT_CAMERA
            hasBackCamera -> CameraSelector.DEFAULT_BACK_CAMERA
            else -> {
                showCameraError()
                return
            }
        }

        try {
            cameraController.cameraSelector = initialSelector
            isFrontCamera = initialSelector == CameraSelector.DEFAULT_FRONT_CAMERA
            cameraReady = true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to set up camera", e)
            showCameraError()
            return
        }

        if (checkCameraPermission()) {
            startCamera()
        }
    }

    private fun hasCamera(selector: CameraSelector): Boolean =
        try {
            cameraController.hasCamera(selector)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to check camera availability", e)
            false
        }

    private fun startCamera() {
        val binding = _binding ?: return
        if (!cameraReady || cameraStarted || !checkCameraPermission()) return
        try {
            if (binding.viewFinder.controller != cameraController) {
                binding.viewFinder.controller = cameraController
            }
            cameraController.bindToLifecycle(viewLifecycleOwner)
            binding.captureButton.isEnabled = true
            cameraStarted = true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start camera", e)
            showCameraError()
        }
    }

    private fun switchCamera() {
        if (!cameraReady || !cameraStarted) return
        val targetSelector = if (isFrontCamera) {
            CameraSelector.DEFAULT_BACK_CAMERA
        } else {
            CameraSelector.DEFAULT_FRONT_CAMERA
        }
        if (!hasCamera(targetSelector)) {
            if (isFrontCamera) hasBackCamera = false else hasFrontCamera = false
            _binding?.flipCameraButton?.isVisible = hasFrontCamera && hasBackCamera
            return
        }
        try {
            cameraController.cameraSelector = targetSelector
            isFrontCamera = targetSelector == CameraSelector.DEFAULT_FRONT_CAMERA
        } catch (e: Exception) {
            Log.e(TAG, "Failed to switch camera", e)
            Toast.makeText(requireContext(), R.string.camera_error, Toast.LENGTH_SHORT).show()
        }
    }

    private fun showCameraError() {
        val context = context ?: return
        Toast.makeText(context, R.string.camera_error, Toast.LENGTH_SHORT).show()
        parentFragmentManager.popBackStack()
    }

    private fun takePhoto() {
        if (!cameraStarted) return
        val photoFile = try {
            AndroidFileUtils.createImageFile(requireContext())
        } catch (e: Exception) {
            Log.e(TAG, "Photo file creation failed", e)
            return
        }

        val metadata = ImageCapture.Metadata().apply {
            isReversedHorizontal = isFrontCamera
        }

        val outputOptions = ImageCapture.OutputFileOptions.Builder(photoFile)
            .setMetadata(metadata)
            .build()

        try {
            cameraController.takePicture(
                outputOptions,
                ContextCompat.getMainExecutor(requireContext()),
                object : ImageCapture.OnImageSavedCallback {
                    override fun onError(exc: ImageCaptureException) {
                        Log.e(TAG, "Photo capture failed: ${exc.message}", exc)
                    }

                    override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                        if (_binding == null) return
                        val savedUri = Uri.fromFile(photoFile)
                        setFragmentResult(
                            REQUEST_KEY_PHOTO,
                            bundleOf(RESULT_URI to savedUri.toString())
                        )
                        parentFragmentManager.popBackStack()
                    }
                }
            )
        } catch (e: Exception) {
            Log.e(TAG, "Photo capture failed", e)
        }
    }

    companion object {
        const val TAG = "ProfilePhotoFragment"
        const val REQUEST_KEY_PHOTO = "profile_photo_result"
        const val RESULT_URI = "photo_uri"
    }
}
