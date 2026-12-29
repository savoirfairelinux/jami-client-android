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
package cx.ring.account

import android.graphics.Bitmap
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Toast
import androidx.activity.addCallback
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.activityViewModels
import cx.ring.R
import cx.ring.databinding.FragIdentityProfileBinding
import cx.ring.mvp.BaseSupportFragment
import cx.ring.utils.AndroidFileUtils.loadBitmap
import cx.ring.views.AvatarDrawable
import dagger.hilt.android.AndroidEntryPoint
import net.jami.account.ProfileCreationPresenter
import net.jami.account.ProfileCreationView

@AndroidEntryPoint
class ProfileCreationFragment : BaseSupportFragment<ProfileCreationPresenter, ProfileCreationView>(), ProfileCreationView {
    private val model: AccountCreationViewModel by activityViewModels()
    private var binding: FragIdentityProfileBinding? = null
    private var restoreSystemBars: (() -> Unit)? = null

    private val pickProfilePicture =
        registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
            if (uri != null)
                presenter.photoUpdated(loadBitmap(requireContext(), uri))
        }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        FragIdentityProfileBinding.inflate(inflater, container, false).apply {
            WelcomeStyle.applyHalo(identityTitle, 8f)
            WelcomeStyle.applyHalo(identitySubtitle, 6f)
            identityStep.text = getString(R.string.identity_create_step, 2, 2)
            WelcomeStyle.applyHalo(identityStep, 6f)
            ViewCompat.setAccessibilityHeading(identityTitle, true)

            profilePhoto.setOnClickListener { openGallery() }
            gallery.setOnClickListener { openGallery() }
            camera.setOnClickListener { openCamera() }
            removePhoto.setOnClickListener { presenter.photoRemoved() }
            finishIdentityBtn.setOnClickListener { presenter.finish() }
            displayName.setText(model.model.fullName)
            displayNameBox.placeholderText = model.model.username.ifEmpty { null }
            displayName.doAfterTextChanged { presenter.fullNameUpdated(it?.toString().orEmpty()) }
            displayName.setOnEditorActionListener { _, actionId, _ ->
                actionId == EditorInfo.IME_ACTION_DONE && finishIdentityBtn.isEnabled &&
                    finishIdentityBtn.performClick()
            }
            binding = this
        }.root

    override fun onResume() {
        super.onResume()
        restoreSystemBars = WelcomeStyle.paintSystemBars(requireActivity())
    }

    override fun onPause() {
        restoreSystemBars?.invoke()
        restoreSystemBars = null
        super.onPause()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        binding = null
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner) {}
        presenter.init(model.model)

        parentFragmentManager.setFragmentResultListener(ProfilePhotoFragment.REQUEST_KEY_PHOTO, viewLifecycleOwner) { _, bundle ->
            val uriString = bundle.getString(ProfilePhotoFragment.RESULT_URI)
            if (uriString != null) {
                presenter.photoUpdated(loadBitmap(requireContext(), uriString.toUri()))
            }
        }
    }

    private fun openGallery() {
        pickProfilePicture.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
    }

    private fun openCamera() {
        parentFragmentManager.beginTransaction()
            .replace(R.id.wizard_container, ProfilePhotoFragment())
            .addToBackStack(null)
            .commit()
    }

    override fun goToNext(saveProfile: Boolean) {
        binding?.root?.let {
            ViewCompat.getWindowInsetsController(it)?.hide(WindowInsetsCompat.Type.ime())
        }
        (activity as AccountWizardActivity?)?.profileCreated(saveProfile)
    }

    override fun setProfile() {
        val binding = binding ?: return
        val m = model.model
        binding.profilePhoto.setImageDrawable(
            AvatarDrawable.Builder()
                .withPhoto(m.photo as? Bitmap)
                .withNameData(m.fullName, m.username)
                .apply { m.newAccount?.username?.let { withId(it) } }
                .withCircleCrop(true)
                .withPresence(false)
                .build(requireContext())
        )
        binding.removePhoto.isVisible = m.photo != null
    }

    override fun enableFinish(enabled: Boolean) {
        binding?.finishIdentityBtn?.isEnabled = enabled
    }

    override fun showPhotoError() {
        Toast.makeText(requireContext(), R.string.identity_photo_error, Toast.LENGTH_SHORT).show()
    }

    companion object {
        const val REQUEST_CODE_PHOTO = 1
        const val REQUEST_PERMISSION_CAMERA = 3
    }
}