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

import android.os.Bundle
import android.text.InputType
import android.view.View
import androidx.fragment.app.activityViewModels
import androidx.leanback.widget.GuidanceStylist.Guidance
import androidx.leanback.widget.GuidedAction
import androidx.leanback.widget.GuidedActionsStylist
import cx.ring.R
import cx.ring.account.AccountCreationViewModel
import cx.ring.utils.RegisteredNameFilter
import dagger.hilt.android.AndroidEntryPoint
import net.jami.account.JamiAccountCreationPresenter
import net.jami.account.JamiAccountCreationView
import net.jami.account.JamiAccountCreationView.UsernameAvailabilityStatus
import net.jami.utils.StringUtils.toPassword

@AndroidEntryPoint
class TVJamiAccountCreationFragment : JamiGuidedStepFragment<JamiAccountCreationPresenter, JamiAccountCreationView>(), JamiAccountCreationView {
    private val model: AccountCreationViewModel by activityViewModels()

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        view.setBackgroundResource(R.drawable.onboarding_background_tv)
        presenter.init(model.model)
        presenter.encryptionChanged(false)
        if (model.model.usernameRegistrationFailed) showRegistrationFailure()
    }

    override fun onCreateGuidance(savedInstanceState: Bundle?): Guidance {
        return Guidance(getString(R.string.identity_create_title),
            getString(R.string.identity_create_subtitle), getString(R.string.identity_create_step, 1, 2),
            requireContext().getDrawable(R.drawable.ic_jami))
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
        addEditTextAction(context, actions, USERNAME, R.string.identity_username_hint, R.string.identity_username_helper).apply {
            editTitle = model.model.username
            title = model.model.username.ifEmpty { getString(R.string.identity_username_hint) }
        }
        addDisabledNonFocusableAction(context, actions, CHECK)
        actions.add(GuidedAction.Builder(context)
            .id(ENCRYPT)
            .title(R.string.identity_encrypt)
            .description(R.string.identity_encrypt_warning)
            .checkSetId(GuidedAction.CHECKBOX_CHECK_SET_ID)
            .autoSaveRestoreEnabled(false)
            .build())
        addAction(context, actions, CONTINUE, R.string.identity_create_cta)
        addAction(context, actions, ANONYMOUS, R.string.identity_create_anonymous)
    }

    override fun onGuidedActionEditedAndProceed(action: GuidedAction): Long {
        when (action.id) {
            USERNAME -> {
                val username = action.editTitle?.toString()?.trim().orEmpty()
                action.title = username.ifEmpty { getString(R.string.identity_username_hint) }
                presenter.userNameChanged(username)
            }
            PASSWORD, CONFIRM_PASSWORD -> {
                action.description = toPassword(action.editDescription?.toString().orEmpty())
                presenter.passwordChanged(
                    findActionById(PASSWORD)?.editDescription?.toString().orEmpty(),
                    findActionById(CONFIRM_PASSWORD)?.editDescription?.toString().orEmpty()
                )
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

    override fun enableCreation(named: Boolean, anonymous: Boolean) {
        findActionById(CONTINUE)?.let {
            it.isEnabled = named
            notifyActionChanged(findActionPositionById(CONTINUE))
        }
        findActionById(ANONYMOUS)?.let {
            it.isEnabled = anonymous
            notifyActionChanged(findActionPositionById(ANONYMOUS))
        }
    }

    override fun showNonMatchingPasswordError(show: Boolean) {
        val confirm = findActionById(CONFIRM_PASSWORD) ?: return
        confirm.description = if (show) getString(R.string.error_passwords_not_equals)
        else toPassword(confirm.editDescription?.toString().orEmpty())
        notifyActionChanged(findActionPositionById(CONFIRM_PASSWORD))
    }

    override fun goToAccountCreation(username: String) {
        (activity as? TVAccountWizard)?.createIdentity(username)
    }

    override fun onGuidedActionClicked(action: GuidedAction) {
        when (action.id) {
            CONTINUE -> presenter.createAccount(anonymous = false)
            ANONYMOUS -> presenter.createAccount(anonymous = true)
            ENCRYPT -> setEncrypted(action.isChecked)
            CONTINUE_WITHOUT_USERNAME -> (activity as? TVAccountWizard)?.goToProfileCreation()
        }
    }

    private fun setEncrypted(encrypted: Boolean) {
        val updatedActions = actions.filterNot { it.id == PASSWORD || it.id == CONFIRM_PASSWORD }.toMutableList()
        if (encrypted) {
            val index = updatedActions.indexOfFirst { it.id == ENCRYPT } + 1
            updatedActions.add(index, passwordAction(PASSWORD, R.string.prompt_password))
            updatedActions.add(index + 1, passwordAction(CONFIRM_PASSWORD, R.string.identity_password_confirm))
        }
        actions = updatedActions
        presenter.encryptionChanged(encrypted)
        selectedActionPosition = findActionPositionById(if (encrypted) PASSWORD else ENCRYPT)
    }

    private fun passwordAction(id: Long, title: Int) = GuidedAction.Builder(requireContext())
        .id(id)
        .title(title)
        .editDescription("")
        .descriptionEditInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        .descriptionEditable(true)
        .autoSaveRestoreEnabled(false)
        .build()

    fun showRegistrationFailure() {
        guidanceStylist.descriptionView?.setText(R.string.identity_username_registration_failed)
        actions = listOf(GuidedAction.Builder(requireContext())
            .id(CONTINUE_WITHOUT_USERNAME)
            .title(R.string.identity_continue_without_username)
            .build())
        selectedActionPosition = 0
    }

    private fun displayErrorIconTitle(action: GuidedAction, title: String) {
        action.icon = requireContext().getDrawable(R.drawable.ic_error_red)
        action.title = title
    }

    companion object {
        private const val USERNAME = 0L
        private const val CHECK = 3L
        private const val CONTINUE = 4L
        private const val ANONYMOUS = 7L
        private const val ENCRYPT = 8L
        private const val PASSWORD = 9L
        private const val CONFIRM_PASSWORD = 10L
        private const val CONTINUE_WITHOUT_USERNAME = 11L
    }
}