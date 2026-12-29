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

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import androidx.activity.OnBackPressedCallback
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.activityViewModels
import com.google.android.material.textfield.TextInputLayout
import cx.ring.R
import cx.ring.databinding.FragAccJamiCreateBinding
import cx.ring.mvp.BaseSupportFragment
import cx.ring.utils.RegisteredNameFilter
import dagger.hilt.android.AndroidEntryPoint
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
    private val preventBack = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = Unit
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = FragAccJamiCreateBinding.inflate(inflater, container, false).apply {
        backBtn.setOnClickListener { activity?.onBackPressedDispatcher?.onBackPressed() }

        WelcomeStyle.applyHalo(identityTitle, 8f)
        WelcomeStyle.applyHalo(identitySubtitle, 6f)
        identityStep.text = getString(R.string.identity_create_step, 1, 2)
        WelcomeStyle.applyHalo(identityStep, 6f)
        ViewCompat.setAccessibilityHeading(identityTitle, true)

        inputUsername.filters = arrayOf(RegisteredNameFilter())
        inputUsername.setText(model.model.username)
        inputUsername.doAfterTextChanged {
            if (!model.model.usernameRegistrationFailed) presenter.userNameChanged(it?.toString().orEmpty())
        }
        inputUsername.setOnEditorActionListener { _, actionId, _ ->
            if (actionId != EditorInfo.IME_ACTION_DONE) false
            else if (encryptIdentitySwitch.isChecked) password.requestFocus()
            else if (createIdentityBtn.isEnabled) createIdentityBtn.performClick()
            else false
        }

        encryptIdentitySwitch.setOnCheckedChangeListener { _, checked ->
            if (!checked) {
                password.text = null
                passwordConfirm.text = null
            }
            passwordSection.isVisible = checked
            presenter.encryptionChanged(checked)
        }
        fun updatePassword() {
            presenter.passwordChanged(password.text?.toString().orEmpty(), passwordConfirm.text?.toString().orEmpty())
        }
        password.doAfterTextChanged { updatePassword() }
        passwordConfirm.doAfterTextChanged { updatePassword() }

        createIdentityBtn.setOnClickListener {
            if (model.model.usernameRegistrationFailed)
                (activity as? AccountWizardActivity)?.goToProfileCreation()
            else
                presenter.createAccount(anonymous = false)
        }
        anonymousIdentityBtn.setOnClickListener { presenter.createAccount(anonymous = true) }

        binding = this
    }.root

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        preventBack.isEnabled = model.model.usernameRegistrationFailed
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, preventBack)
        presenter.init(model.model)
        if (model.model.usernameRegistrationFailed) showRegistrationFailure()
    }

    override fun onViewStateRestored(savedInstanceState: Bundle?) {
        super.onViewStateRestored(savedInstanceState)
        binding?.apply {
            if (!model.model.usernameRegistrationFailed) {
                presenter.encryptionChanged(encryptIdentitySwitch.isChecked)
                presenter.passwordChanged(password.text?.toString().orEmpty(), passwordConfirm.text?.toString().orEmpty())
            }
        }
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
        super.onDestroyView()
        binding = null
    }

    fun showRegistrationFailure() {
        preventBack.isEnabled = true
        binding?.apply {
            usernameSection.isVisible = false
            encryptionSection.isVisible = false
            anonymousIdentityBtn.isVisible = false
            backBtn.isVisible = false
            encryptIdentitySwitch.isChecked = false
            identitySubtitle.setText(R.string.identity_username_registration_failed)
            createIdentityBtn.setText(R.string.identity_continue_without_username)
            enableCreation(named = true, anonymous = false)
        }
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
            UsernameAvailabilityStatus.RESET -> setUsernameError(null)
        }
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

    override fun enableCreation(named: Boolean, anonymous: Boolean) {
        binding?.apply {
            createIdentityBtn.isEnabled = named || model.model.usernameRegistrationFailed
            createIdentityBtn.alpha = if (createIdentityBtn.isEnabled) 1f else 0.45f
            anonymousIdentityBtn.isEnabled = anonymous
            anonymousIdentityBtn.alpha = if (anonymous) 1f else 0.45f
        }
    }

    override fun goToAccountCreation(username: String) {
        val wizardActivity = activity as? AccountWizardActivity ?: return
        binding?.root?.let {
            ViewCompat.getWindowInsetsController(it)?.hide(WindowInsetsCompat.Type.ime())
        }
        wizardActivity.createIdentity(username)
    }

    companion object {
        val TAG = JamiAccountCreationFragment::class.simpleName!!
    }
}