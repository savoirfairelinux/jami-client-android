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

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.util.Log
import android.view.View
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.leanback.widget.GuidanceStylist.Guidance
import androidx.leanback.widget.GuidedAction
import cx.ring.R
import cx.ring.account.ProfileCreationFragment
import cx.ring.tv.camera.CustomCameraActivity
import cx.ring.utils.AndroidFileUtils
import cx.ring.utils.ContentUri.getUri
import cx.ring.views.AvatarDrawable
import dagger.hilt.android.AndroidEntryPoint
import net.jami.navigation.HomeNavigationPresenter
import net.jami.navigation.HomeNavigationView
import net.jami.navigation.HomeNavigationViewModel
import net.jami.services.AccountService
import net.jami.utils.VCardUtils
import java.lang.Exception
import javax.inject.Inject

@AndroidEntryPoint
class TVProfileEditingFragment : JamiGuidedStepFragment<HomeNavigationPresenter, HomeNavigationView>(), HomeNavigationView {
    @Inject lateinit var accountService: AccountService

    private val isJamiIdentity: Boolean
        get() = accountService.currentAccount?.isJami == true

    private var iconSize = -1

    private val pickProfilePicture =
        registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
            if (uri != null)
                setProfilePicture(uri)
        }

    private val requestCameraPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            presenter.cameraPermissionChanged(granted)
            if (granted)
                presenter.cameraClicked()
        }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        when (requestCode) {
            ProfileCreationFragment.REQUEST_CODE_PHOTO -> if (resultCode == Activity.RESULT_OK && data != null) {
                val extras = data.extras
                if (extras == null) {
                    Log.e(TAG, "onActivityResult: Not able to get picture from extra")
                    return
                }
                extras.getUri(MediaStore.EXTRA_OUTPUT)?.let {
                    setProfilePicture(it)
                }
            }
            else -> {
            }
        }
    }

    private fun setProfilePicture(uri: Uri) {
        val displayName = getCurrentDisplayname() ?: ""
        AndroidFileUtils.getCacheFile(requireContext(), uri)
            .subscribe({ file ->
                val fileType = VCardUtils.pictureTypeFromMime(AndroidFileUtils.getMimeType(requireContext().contentResolver, uri))
                presenter.updateProfile(displayName, file, fileType)
            }) {
                presenter.updateProfile(displayName)
            }
    }

    private fun getCurrentDisplayname(): String? {
        val usernameAction = actions.find { it.id == USER_NAME }
        return (if (isJamiIdentity) usernameAction?.editDescription else usernameAction?.editTitle)?.toString()
    }


    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        iconSize = resources.getDimension(R.dimen.tv_avatar_size).toInt()
    }

    override fun onCreateGuidance(savedInstanceState: Bundle?) = Guidance(
        getString(if (isJamiIdentity) R.string.identity_manage else R.string.profile),
        if (isJamiIdentity) "" else getString(R.string.profile_message_warning),
        "",
        requireContext().getDrawable(R.drawable.ic_contact_picture_fallback)
    )

    override fun onProvideTheme(): Int = R.style.Theme_Ring_Leanback_GuidedStep_First

    override fun onCreateActions(actions: MutableList<GuidedAction>, savedInstanceState: Bundle?) {
        val context = requireContext()
        if (isJamiIdentity) {
            actions.add(GuidedAction.Builder(context)
                .id(ENABLE_IDENTITY)
                .title(R.string.identity_enable)
                .checkSetId(GuidedAction.CHECKBOX_CHECK_SET_ID)
                .checked(accountService.currentAccount?.isEnabled == true)
                .build())
            addAction(context, actions, CAMERA, R.string.take_a_photo)
            addAction(context, actions, GALLERY, R.string.open_the_gallery)
            actions.add(GuidedAction.Builder(context)
                .id(USER_NAME)
                .title(R.string.identity_display_name)
                .descriptionEditable(true)
                .build())
        } else {
            addEditTextAction(context, actions, USER_NAME, R.string.account_edit_profile, R.string.profile_name_hint)
            addAction(context, actions, CAMERA, R.string.take_a_photo)
            addAction(context, actions, GALLERY, R.string.open_the_gallery)
        }
    }

    override fun onGuidedActionEditedAndProceed(action: GuidedAction): Long {
        when (action.id) {
            USER_NAME -> presenter.updateProfile(getCurrentDisplayname().orEmpty())
            CAMERA -> presenter.cameraClicked()
            GALLERY -> presenter.galleryClicked()
        }
        return super.onGuidedActionEditedAndProceed(action)
    }

    override fun onGuidedActionClicked(action: GuidedAction) {
        when (action.id) {
            ENABLE_IDENTITY -> accountService.currentAccount?.takeIf { it.isJami }?.let {
                it.isEnabled = action.isChecked
                accountService.setAccountEnabled(it.accountId, action.isChecked)
            }
            CAMERA -> presenter.cameraClicked()
            GALLERY -> presenter.galleryClicked()
        }
    }

    override fun showViewModel(viewModel: HomeNavigationViewModel) {
        val name = viewModel.profile.displayName.orEmpty()
        findActionById(USER_NAME)?.let { action ->
            if (viewModel.account.isJami) {
                action.description = name
                action.editDescription = name
            } else if (name.isEmpty()) {
                action.editTitle = ""
                action.title = getString(R.string.account_edit_profile)
            } else {
                action.editTitle = name
                action.title = name
            }
            notifyActionChanged(findActionPositionById(USER_NAME))
        }
        findActionById(ENABLE_IDENTITY)?.let { action ->
            action.isChecked = viewModel.account.isEnabled
            notifyActionChanged(findActionPositionById(ENABLE_IDENTITY))
        }
        if (viewModel.account.isJami)
            guidanceStylist.titleView?.setText(R.string.identity_manage)
        else if (name.isEmpty())
            guidanceStylist.titleView?.setText(R.string.profile)
        else guidanceStylist.titleView?.text = name
        guidanceStylist.iconView?.setImageDrawable(AvatarDrawable.build(requireContext(), viewModel.account, viewModel.profile, true)
            .apply { setInSize(iconSize) })
    }

    @Suppress("DEPRECATION")
    override fun gotToImageCapture() {
        startActivityForResult(Intent(activity, CustomCameraActivity::class.java), ProfileCreationFragment.REQUEST_CODE_PHOTO)
    }

    override fun askCameraPermission() {
        requestCameraPermission.launch(Manifest.permission.CAMERA)
    }

    override fun goToGallery() {
        try {
            pickProfilePicture.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        } catch (e: Exception) {
            Toast.makeText(requireContext(), R.string.conversation_open_file_error, Toast.LENGTH_SHORT).show()
        }
    }

    companion object {
        private const val USER_NAME = 1L
        private const val GALLERY = 2L
        private const val CAMERA = 3L
        private const val ENABLE_IDENTITY = 4L
        private val TAG = TVProfileEditingFragment::class.simpleName!!
    }
}