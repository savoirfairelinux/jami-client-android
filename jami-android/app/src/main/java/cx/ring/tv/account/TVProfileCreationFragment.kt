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
package cx.ring.tv.account

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Bundle
import android.provider.MediaStore
import android.text.InputType
import android.view.View
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.fragment.app.activityViewModels
import androidx.leanback.widget.GuidanceStylist.Guidance
import androidx.leanback.widget.GuidedAction
import cx.ring.R
import cx.ring.account.AccountCreationViewModel
import cx.ring.tv.camera.CustomCameraActivity
import cx.ring.utils.AndroidFileUtils.loadBitmap
import cx.ring.utils.ContentUri.getUri
import cx.ring.views.AvatarDrawable
import dagger.hilt.android.AndroidEntryPoint
import net.jami.account.ProfileCreationPresenter
import net.jami.account.ProfileCreationView

@AndroidEntryPoint
class TVProfileCreationFragment :
    JamiGuidedStepFragment<ProfileCreationPresenter, ProfileCreationView>(), ProfileCreationView {
    private val model: AccountCreationViewModel by activityViewModels()
    private val pickPhoto = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        uri?.let { presenter.photoUpdated(loadBitmap(requireContext(), it)) }
    }
    private val takePhoto = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            result.data?.extras?.getUri(MediaStore.EXTRA_OUTPUT)?.let {
                presenter.photoUpdated(loadBitmap(requireContext(), it))
            }
        }
    }
    private val requestCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) launchCamera()
    }

    override fun onProvideTheme() = R.style.Theme_Ring_Leanback_GuidedStep_First

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        view.setBackgroundResource(R.drawable.onboarding_background_tv)
        presenter.init(model.model)
    }

    override fun onCreateGuidance(savedInstanceState: Bundle?) = Guidance(
        getString(R.string.identity_create_profile_title),
        getString(R.string.identity_create_profile_subtitle),
        getString(R.string.identity_create_step, 2, 2),
        avatar()
    )

    override fun onCreateActions(actions: MutableList<GuidedAction>, savedInstanceState: Bundle?) {
        val context = requireContext()
        actions.add(GuidedAction.Builder(context)
            .id(DISPLAY_NAME)
            .title(R.string.identity_display_name)
            .description(model.model.fullName.ifEmpty { model.model.username })
            .editDescription(model.model.fullName)
            .descriptionEditable(true)
            .descriptionEditInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PERSON_NAME)
            .build())
        if (context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY))
            addAction(context, actions, CAMERA, R.string.take_a_photo)
        addAction(context, actions, GALLERY, R.string.open_the_gallery)
        actions.add(GuidedAction.Builder(context)
            .id(REMOVE)
            .title(R.string.identity_photo_remove)
            .enabled(model.model.photo != null)
            .build())
        addAction(context, actions, FINISH, R.string.identity_create_finish)
    }

    override fun onGuidedActionEditedAndProceed(action: GuidedAction): Long {
        if (action.id == DISPLAY_NAME) {
            presenter.fullNameUpdated(action.editDescription?.toString().orEmpty())
            action.description = model.model.fullName.ifEmpty { model.model.username }
            notifyActionChanged(findActionPositionById(DISPLAY_NAME))
        }
        return GuidedAction.ACTION_ID_NEXT
    }

    override fun onGuidedActionClicked(action: GuidedAction) {
        try {
            when (action.id) {
                CAMERA -> {
                    if (ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.CAMERA) ==
                        PackageManager.PERMISSION_GRANTED) {
                        launchCamera()
                    } else {
                        requestCamera.launch(Manifest.permission.CAMERA)
                    }
                }
                GALLERY -> pickPhoto.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                REMOVE -> presenter.photoRemoved()
                FINISH -> presenter.finish()
            }
        } catch (_: ActivityNotFoundException) {
            showPhotoError()
        }
    }

    private fun launchCamera() {
        takePhoto.launch(Intent(requireContext(), CustomCameraActivity::class.java))
    }

    private fun avatar() = AvatarDrawable.Builder()
        .withPhoto(model.model.photo as? Bitmap)
        .withNameData(model.model.fullName, model.model.username)
        .apply { model.model.newAccount?.username?.let { withId(it) } }
        .withCircleCrop(true)
        .withPresence(false)
        .build(requireContext())

    override fun setProfile() {
        guidanceStylist.iconView?.setImageDrawable(avatar())
        findActionById(REMOVE)?.let {
            it.isEnabled = model.model.photo != null
            notifyActionChanged(findActionPositionById(REMOVE))
        }
    }

    override fun enableFinish(enabled: Boolean) {
        findActionById(FINISH)?.let {
            it.isEnabled = enabled
            notifyActionChanged(findActionPositionById(FINISH))
        }
    }

    override fun showPhotoError() {
        Toast.makeText(requireContext(), R.string.identity_photo_error, Toast.LENGTH_SHORT).show()
    }

    override fun goToNext(saveProfile: Boolean) {
        (activity as? TVAccountWizard)?.profileCreated(saveProfile)
    }

    companion object {
        private const val DISPLAY_NAME = 1L
        private const val CAMERA = 2L
        private const val FINISH = 4L
        private const val GALLERY = 5L
        private const val REMOVE = 6L
    }
}
