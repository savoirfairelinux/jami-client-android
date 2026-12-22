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
import androidx.leanback.widget.GuidedActionsStylist
import cx.ring.R
import cx.ring.account.AccountCreationViewModel
import cx.ring.tv.camera.CustomCameraActivity
import cx.ring.utils.AndroidFileUtils.loadBitmap
import cx.ring.utils.ContentUri.getUri
import cx.ring.utils.RegisteredNameFilter
import cx.ring.views.AvatarDrawable
import dagger.hilt.android.AndroidEntryPoint
import net.jami.account.JamiAccountCreationPresenter
import net.jami.account.JamiAccountCreationView
import net.jami.account.JamiAccountCreationView.UsernameAvailabilityStatus
import io.reactivex.rxjava3.android.schedulers.AndroidSchedulers
import io.reactivex.rxjava3.disposables.CompositeDisposable

@AndroidEntryPoint
class TVJamiAccountCreationFragment : JamiGuidedStepFragment<JamiAccountCreationPresenter, JamiAccountCreationView>(), JamiAccountCreationView {
    private val model: AccountCreationViewModel by activityViewModels()
    private val disposables = CompositeDisposable()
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

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        view.setBackgroundResource(R.drawable.onboarding_background_tv)
        presenter.init(model.model)
        disposables.add(model.model.profileUpdates
            .observeOn(AndroidSchedulers.mainThread())
            .subscribe {
                guidanceStylist.iconView?.setImageDrawable(avatar())
                findActionById(REMOVE)?.let { action ->
                    action.isEnabled = model.model.photo != null
                    notifyActionChanged(findActionPositionById(REMOVE))
                }
            })
    }

    override fun onDestroyView() {
        disposables.clear()
        super.onDestroyView()
    }

    private fun avatar() = AvatarDrawable.Builder()
        .withPhoto(model.model.photo as? Bitmap)
        .withNameData(model.model.fullName, model.model.username)
        .withCircleCrop(true)
        .withPresence(false)
        .build(requireContext())

    override fun onCreateGuidance(savedInstanceState: Bundle?): Guidance {
        return Guidance(getString(R.string.identity_create_title),
            getString(R.string.identity_create_subtitle), "", avatar())
    }

    override fun onCreateActionsStylist(): GuidedActionsStylist = object : GuidedActionsStylist() {
        private val usernameFilter = RegisteredNameFilter()

        override fun onBindViewHolder(viewHolder: ViewHolder, action: GuidedAction) {
            clearUsernameFilter(viewHolder)
            super.onBindViewHolder(viewHolder, action)
        }

        override fun onEditingModeChange(viewHolder: ViewHolder, editing: Boolean, withTransition: Boolean) {
            // The same title view displays the localized label when not editing.
            if (!editing) clearUsernameFilter(viewHolder)
            super.onEditingModeChange(viewHolder, editing, withTransition)
            if (editing && viewHolder.action?.id == USERNAME) {
                viewHolder.editableTitleView?.let { it.filters = it.filters + usernameFilter }
            }
        }

        private fun clearUsernameFilter(viewHolder: ViewHolder) {
            viewHolder.editableTitleView?.let { title ->
                if (usernameFilter in title.filters)
                    title.filters = title.filters.filterNot { it === usernameFilter }.toTypedArray()
            }
        }
    }

    override fun onCreateActions(actions: MutableList<GuidedAction>, savedInstanceState: Bundle?) {
        val context = requireContext()
        if (context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY))
            addAction(context, actions, CAMERA, R.string.take_a_photo)
        addAction(context, actions, GALLERY, R.string.open_the_gallery)
        actions.add(GuidedAction.Builder(context)
            .id(REMOVE)
            .title(R.string.identity_photo_remove)
            .enabled(model.model.photo != null)
            .build())
        addEditTextAction(context, actions, USERNAME, R.string.identity_username_hint, R.string.identity_username_helper).apply {
            editTitle = model.model.username
            title = model.model.username.ifEmpty { getString(R.string.identity_username_hint) }
        }
        addDisabledNonFocusableAction(context, actions, CHECK)
        actions.add(GuidedAction.Builder(context)
            .id(DISPLAY_NAME)
            .title(R.string.identity_display_name)
            .description(model.model.fullName)
            .editDescription(model.model.fullName)
            .descriptionEditable(true)
            .descriptionEditInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PERSON_NAME)
            .build())
        addAction(context, actions, CONTINUE, R.string.identity_create_cta)
        actions.add(GuidedAction.Builder(context)
            .id(ANONYMOUS)
            .title(R.string.identity_create_anonymous)
            .checkSetId(GuidedAction.CHECKBOX_CHECK_SET_ID)
            .build())
    }

    override fun onGuidedActionEditedAndProceed(action: GuidedAction): Long {
        when (action.id) {
            DISPLAY_NAME -> {
                presenter.fullNameUpdated(action.editDescription?.toString().orEmpty())
                action.description = model.model.fullName
            }
            USERNAME -> {
                val username = action.editTitle?.toString()?.trim().orEmpty()
                action.title = username.ifEmpty { getString(R.string.identity_username_hint) }
                presenter.userNameChanged(username)
            }
        }
        notifyActionChanged(findActionPositionById(action.id))
        return GuidedAction.ACTION_ID_NEXT
    }

    override fun onProvideTheme(): Int {
        return R.style.Theme_Ring_Leanback_GuidedStep_First
    }

    override fun updateUsernameAvailability(status: UsernameAvailabilityStatus) {
        val actionCheck = findActionById(CHECK) ?: return
        when (status) {
            UsernameAvailabilityStatus.ERROR -> {
                actionCheck.title = resources.getString(R.string.generic_error)
                displayErrorIconTitle(actionCheck, getString(R.string.unknown_error))
            }
            UsernameAvailabilityStatus.ERROR_USERNAME_INVALID -> {
                displayErrorIconTitle(actionCheck, getString(R.string.invalid_username))
            }
            UsernameAvailabilityStatus.ERROR_USERNAME_TAKEN -> {
                displayErrorIconTitle(
                    actionCheck,
                    getString(R.string.username_already_taken)
                )
            }
            UsernameAvailabilityStatus.LOADING -> {
                actionCheck.icon = null
                actionCheck.title = resources.getString(R.string.looking_for_username_availability)
            }
            UsernameAvailabilityStatus.AVAILABLE -> {
                actionCheck.title = getString(R.string.username_available)
                actionCheck.icon = requireContext().getDrawable(R.drawable.ic_good_green)
            }
            UsernameAvailabilityStatus.RESET -> {
                actionCheck.icon = null
                actionCheck.title = ""
            }
        }
        notifyActionChanged(findActionPositionById(CHECK))
    }

    override fun showPhotoError() {
        Toast.makeText(requireContext(), R.string.identity_photo_error, Toast.LENGTH_SHORT).show()
    }

    override fun enableNextButton(enabled: Boolean) {
        val actionContinue = findActionById(CONTINUE) ?: return
        actionContinue.isEnabled = enabled
        notifyActionChanged(findActionPositionById(CONTINUE))
    }

    override fun showUsernameRequired(missing: Boolean) {
        if (missing) {
            findActionById(CHECK)?.let { check ->
                displayErrorIconTitle(check, getString(R.string.error_field_required))
                notifyActionChanged(findActionPositionById(CHECK))
            }
        }
        selectedActionPosition = findActionPositionById(USERNAME)
    }

    override fun goToAccountCreation() {
        (activity as TVAccountWizard?)?.createAccount()
    }

    override fun cancel() {
        activity?.onBackPressedDispatcher?.onBackPressed()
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
                CONTINUE -> presenter.createAccount()
                ANONYMOUS -> setAnonymous(action.isChecked)
            }
        } catch (_: android.content.ActivityNotFoundException) {
            showPhotoError()
        }
    }

    private fun setAnonymous(anonymous: Boolean) {
        findActionById(USERNAME)?.let { username ->
            username.editTitle = ""
            username.title = getString(R.string.identity_username_hint)
            username.isEnabled = !anonymous
            username.isFocusable = !anonymous
            notifyActionChanged(findActionPositionById(USERNAME))
        }
        guidanceStylist.descriptionView?.setText(
            if (anonymous) R.string.identity_create_anonymous_subtitle else R.string.identity_create_subtitle)
        presenter.anonymousChanged(anonymous)
    }

    private fun launchCamera() {
        takePhoto.launch(Intent(requireContext(), CustomCameraActivity::class.java))
    }

    private fun displayErrorIconTitle(action: GuidedAction, title: String) {
        action.icon = requireContext().getDrawable(R.drawable.ic_error_red)
        action.title = title
    }

    companion object {
        private const val USERNAME = 0L
        private const val DISPLAY_NAME = 1L
        private const val CAMERA = 2L
        private const val CHECK = 3L
        private const val CONTINUE = 4L
        private const val GALLERY = 5L
        private const val REMOVE = 6L
        private const val ANONYMOUS = 7L
    }
}