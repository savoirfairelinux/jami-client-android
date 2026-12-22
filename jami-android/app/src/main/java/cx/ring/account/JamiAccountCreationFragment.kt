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
package cx.ring.account

import android.content.Context
import android.graphics.Bitmap
import android.os.Bundle
import android.text.Editable
import android.text.InputFilter
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.fragment.app.activityViewModels
import com.google.android.material.textfield.TextInputLayout
import cx.ring.R
import cx.ring.databinding.FragAccJamiCreateBinding
import cx.ring.mvp.BaseSupportFragment
import cx.ring.utils.AndroidFileUtils.loadBitmap
import cx.ring.utils.RegisteredNameFilter
import cx.ring.views.AvatarDrawable
import dagger.hilt.android.AndroidEntryPoint
import io.reactivex.rxjava3.android.schedulers.AndroidSchedulers
import io.reactivex.rxjava3.disposables.CompositeDisposable
import net.jami.account.JamiAccountCreationPresenter
import net.jami.account.JamiAccountCreationView
import net.jami.account.JamiAccountCreationView.UsernameAvailabilityStatus

@AndroidEntryPoint
class JamiAccountCreationFragment :
    BaseSupportFragment<JamiAccountCreationPresenter, JamiAccountCreationView>(),
    JamiAccountCreationView {

    private val model: AccountCreationViewModel by activityViewModels()
    private var binding: FragAccJamiCreateBinding? = null
    private var restoreSystemBars: (() -> Unit)? = null
    private var imm: InputMethodManager? = null
    private val disposables = CompositeDisposable()
    private var usernameRequired = false

    private val pickProfilePicture =
        registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
            if (uri != null) {
                presenter.photoUpdated(loadBitmap(requireContext(), uri))
            }
        }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = FragAccJamiCreateBinding.inflate(inflater, container, false).apply {
        backBtn.setOnClickListener { activity?.onBackPressedDispatcher?.onBackPressed() }

        WelcomeStyle.applyHalo(identityTitle, 8f)
        WelcomeStyle.applyHalo(identitySubtitle, 6f)
        ViewCompat.setAccessibilityHeading(identityTitle, true)

        profilePhoto.setOnClickListener { openGallery() }
        gallery.setOnClickListener { openGallery() }
        camera.setOnClickListener { openCamera() }
        removePhoto.setOnClickListener { presenter.photoRemoved() }

        displayName.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable) {
                presenter.fullNameUpdated(s.toString())
                updateAvatar()
            }
        })

        inputUsername.filters = arrayOf<InputFilter>(RegisteredNameFilter())
        inputUsername.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable) {
                if (usernameRequired) {
                    usernameRequired = false
                    setUsernameError(null)
                }
                presenter.userNameChanged(s.toString())
                updateAvatar()
            }
        })
        displayName.setOnEditorActionListener { v, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE && createIdentityBtn.isEnabled) {
                imm?.hideSoftInputFromWindow(v.windowToken, 0)
                presenter.createAccount()
                true
            } else {
                false
            }
        }

        encryptIdentitySwitch.setOnCheckedChangeListener { _, checked ->
            if (!checked) {
                password.text = null
                passwordConfirm.text = null
            }
            passwordSection.isVisible = checked
            presenter.encryptionChanged(checked)
        }
        val passwordWatcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable) {
                presenter.passwordChanged(password.text?.toString().orEmpty(), passwordConfirm.text?.toString().orEmpty())
            }
        }
        password.addTextChangedListener(passwordWatcher)
        passwordConfirm.addTextChangedListener(passwordWatcher)

        anonymousIdentitySwitch.setOnCheckedChangeListener { _, checked ->
            if (checked) inputUsername.text = null
            usernameSection.isVisible = !checked
            identitySubtitle.setText(if (checked) R.string.identity_create_anonymous_subtitle else R.string.identity_create_subtitle)
            presenter.anonymousChanged(checked)
        }

        createIdentityBtn.setOnClickListener {
            imm?.hideSoftInputFromWindow(root.windowToken, 0)
            presenter.createAccount()
        }

        binding = this
    }.root

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        imm = context?.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager?

        requireActivity().supportFragmentManager.setFragmentResultListener(
            ProfilePhotoFragment.REQUEST_KEY_PHOTO,
            viewLifecycleOwner
        ) { _, bundle ->
            val uriString = bundle.getString(ProfilePhotoFragment.RESULT_URI)
            if (uriString != null) {
                presenter.photoUpdated(loadBitmap(requireContext(), uriString.toUri()))
            }
        }

        presenter.init(model.model)
        presenter.setPush(true)

        disposables.add(
            model.model.profileUpdates
                .observeOn(AndroidSchedulers.mainThread())
                .subscribe { updateAvatar() }
        )

        // Restore any existing values from the model (e.g. after returning from camera capture)
        val b = binding ?: return
        if (b.displayName.text.isNullOrEmpty() && model.model.fullName.isNotEmpty()) {
            b.displayName.setText(model.model.fullName)
        }
        if (b.inputUsername.text.isNullOrEmpty() && model.model.username.isNotEmpty()) {
            b.inputUsername.setText(model.model.username)
        }
        updateAvatar()
    }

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
        disposables.clear()
        super.onDestroyView()
        binding = null
        imm = null
    }

    private fun openGallery() {
        pickProfilePicture.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
    }

    private fun openCamera() {
        requireActivity().supportFragmentManager.beginTransaction()
            .replace(R.id.wizard_container, ProfilePhotoFragment())
            .addToBackStack(null)
            .commit()
    }

    private fun updateAvatar() {
        val b = binding ?: return
        val ctx = context ?: return
        val m = model.model
        val seed = m.fullName.ifBlank { m.username }
        val builder = AvatarDrawable.Builder()
            .withPhoto(m.photo as? Bitmap)
            .withNameData(m.fullName, m.username)
            .withCircleCrop(true)
            .withPresence(false)
        if (seed.isNotBlank()) {
            builder.withId(seed)
        }
        b.profilePhoto.setImageDrawable(builder.build(ctx))
        b.removePhoto.visibility = if (m.photo != null) View.VISIBLE else View.GONE
    }

    override fun updateUsernameAvailability(status: UsernameAvailabilityStatus) {
        val b = binding ?: return
        val box = b.inputUsernameTxtBox
        b.ringUsernameAvailabilitySpinner.visibility = View.GONE
        box.endIconMode = TextInputLayout.END_ICON_NONE
        when (status) {
            UsernameAvailabilityStatus.ERROR -> setUsernameError(getString(R.string.unknown_error))
            UsernameAvailabilityStatus.ERROR_USERNAME_INVALID -> setUsernameError(getString(R.string.invalid_username))
            UsernameAvailabilityStatus.ERROR_USERNAME_TAKEN -> setUsernameError(getString(R.string.username_already_taken))
            UsernameAvailabilityStatus.LOADING -> {
                setUsernameError(null)
                b.ringUsernameAvailabilitySpinner.visibility = View.VISIBLE
            }
            UsernameAvailabilityStatus.AVAILABLE -> {
                setUsernameError(null)
                box.endIconMode = TextInputLayout.END_ICON_CUSTOM
                box.setEndIconDrawable(R.drawable.ic_good_green)
                box.setEndIconTintList(null)
            }
            UsernameAvailabilityStatus.RESET -> if (!usernameRequired) setUsernameError(null)
        }
    }

    override fun showUsernameRequired(missing: Boolean) {
        val b = binding ?: return
        val box = b.inputUsernameTxtBox
        if (missing) {
            usernameRequired = true
            setUsernameError(getString(R.string.error_field_required))
        } else if (box.error.isNullOrEmpty()) {
            // The lookup of the current text has not completed yet.
            setUsernameError(getString(R.string.looking_for_username_availability))
        }
        b.inputUsername.requestFocus()
        imm?.showSoftInput(b.inputUsername, InputMethodManager.SHOW_IMPLICIT)
    }

    override fun showNonMatchingPasswordError(show: Boolean) {
        binding?.passwordConfirmBox?.error = if (show) getString(R.string.error_passwords_not_equals) else null
    }

    /** Shows [error] on the username field, in place of its helper text. */
    private fun setUsernameError(error: String?) {
        val b = binding ?: return
        b.inputUsernameTxtBox.error = error
        b.inputUsernameTxtBox.isErrorEnabled = error != null
        b.usernameHelper.isVisible = error == null
    }

    override fun showPhotoError() {
        Toast.makeText(requireContext(), R.string.identity_photo_error, Toast.LENGTH_SHORT).show()
    }

    override fun enableNextButton(enabled: Boolean) {
        binding?.createIdentityBtn?.apply {
            isEnabled = enabled
            alpha = if (enabled) 1.0f else 0.45f
        }
    }

    override fun goToAccountCreation() {
        val wizardActivity = activity as? AccountWizardActivity ?: return
        wizardActivity.createAccount()
    }

    override fun cancel() {
        activity?.onBackPressedDispatcher?.onBackPressed()
    }

    companion object {
        val TAG = JamiAccountCreationFragment::class.simpleName!!
    }
}