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

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.leanback.app.GuidedStepSupportFragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import cx.ring.R
import cx.ring.account.AccountCreationViewModel
import cx.ring.application.JamiApplication
import cx.ring.databinding.ItemProgressDialogBinding
import cx.ring.mvp.BaseActivity
import dagger.hilt.android.AndroidEntryPoint
import net.jami.account.AccountWizardPresenter
import net.jami.account.AccountWizardView
import net.jami.model.Account
import net.jami.model.AccountConfig
import java.io.File

@AndroidEntryPoint
class TVAccountWizard : BaseActivity<AccountWizardPresenter>(), AccountWizardView {
    private var mProgress: AlertDialog? = null
    private var mAlertDialog: AlertDialog? = null
    private val creation: AccountCreationViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            onBackInvokedDispatcher.registerOnBackInvokedCallback(1) { onBackPressed() }
        JamiApplication.instance?.startDaemon(this)
        if (savedInstanceState == null) {
            GuidedStepSupportFragment.addAsRoot(
                this,
                TVHomeAccountCreationFragment(),
                android.R.id.content
            )
        }
        presenter.init(intent.action ?: AccountConfig.ACCOUNT_TYPE_JAMI)
    }

    override fun onPostResume() {
        super.onPostResume()
        presenter.resumeIdentityCreation(creation.model)
    }

    override fun onPause() {
        presenter.pauseIdentityCreation()
        super.onPause()
    }

    override fun onDestroy() {
        mProgress?.let { progress ->
            progress.dismiss()
            mProgress = null
        }
        super.onDestroy()
    }

    fun createAccount() {
        val viewModel: AccountCreationViewModel by viewModels()
        val model = viewModel.model
        val defaultAccountName = getText(R.string.ring_account_default_name).toString()
        if (!model.managementServer.isNullOrEmpty()) {
            presenter.initJamiAccountConnect(model, defaultAccountName)
        } else if (model.archive != null) {
            presenter.initJamiAccountBackup(model, defaultAccountName)
        } else {
            createIdentity(model.username)
        }
    }

    fun createIdentity(username: String) {
        presenter.initJamiAccountCreation(creation.model, getString(R.string.ring_account_default_name), username)
    }

    override fun goToHomeCreation() {}
    override fun goToSipCreation() {}
    override fun onBackPressed() {
        when (GuidedStepSupportFragment.getCurrentGuidedStepSupportFragment(supportFragmentManager)) {
            is TVHomeAccountCreationFragment -> finishAffinity()
            is TVJamiAccountCreationFragment -> {
                if (creation.model.newAccount == null) supportFragmentManager.popBackStack()
            }
            is TVProfileCreationFragment -> Unit
            is TVJamiAccountConnectFragment -> supportFragmentManager.popBackStack()
            else -> super.onBackPressed()
        }
    }

    override fun goToProfileCreation() {
        if (GuidedStepSupportFragment.getCurrentGuidedStepSupportFragment(supportFragmentManager)
            is TVJamiAccountCreationFragment) {
            GuidedStepSupportFragment.add(supportFragmentManager, TVProfileCreationFragment())
        } else {
            val vm: AccountCreationViewModel by viewModels()
            val archive = vm.model.archive

            if (archive != null && archive.exists() && isAppCacheFile(archive)) {
                runCatching { archive.delete() }
                vm.model.archive = null
            }

            setResult(RESULT_OK, Intent())
            finish()
        }
    }

    private fun isAppCacheFile(file: File): Boolean {
        return runCatching {
            val cache = cacheDir.canonicalFile
            val target = file.canonicalFile
            target.startsWith(cache)
        }.getOrDefault(false)
    }

    override fun displayProgress(display: Boolean) {
        if (display) {
            if (mProgress?.isShowing == true) return
            mProgress = MaterialAlertDialogBuilder(this)
                .setView(ItemProgressDialogBinding.inflate(layoutInflater).root)
                .setTitle(R.string.identity_adding)
                .setMessage(R.string.identity_adding_details)
                .setCancelable(false)
                .show()
        } else {
            mProgress?.let { progress ->
                if (progress.isShowing)
                    progress.dismiss()
                mProgress = null
            }
        }
    }

    override fun displayCreationError() {
        Toast.makeText(
            this@TVAccountWizard,
            getString(R.string.identity_creation_error),
            Toast.LENGTH_SHORT
        ).show()
    }

    override fun displayUsernameRegistrationError() {
        val fragment = GuidedStepSupportFragment.getCurrentGuidedStepSupportFragment(supportFragmentManager)
        (fragment as? TVJamiAccountCreationFragment)?.showRegistrationFailure()
    }

    override fun displayProfileError() {
        Toast.makeText(this, R.string.identity_profile_save_error, Toast.LENGTH_SHORT).show()
    }

    override fun blockOrientation() {
        //Noop on TV
    }

    override fun finish(affinity: Boolean) {
        if (affinity) {
            val fm = fragmentManager
            if (fm.backStackEntryCount >= 1) {
                fm.popBackStack()
            } else {
                finish()
            }
        } else {
            finishAffinity()
        }
    }

    override fun saveProfile(account: Account) = creation.saveProfile { name, image, fileType ->
        presenter.updateProfile(account.accountId, name, image, fileType)
    }

    override fun displayGenericError() {
        if (mAlertDialog != null && mAlertDialog!!.isShowing) {
            return
        }
        mAlertDialog = AlertDialog.Builder(this@TVAccountWizard)
            .setPositiveButton(android.R.string.ok, null)
            .setTitle(R.string.account_cannot_be_found_title)
            .setMessage(R.string.account_cannot_be_found_message)
            .show()
    }

    override fun displayNetworkError() {
        if (mAlertDialog != null && mAlertDialog!!.isShowing) {
            return
        }
        mAlertDialog = AlertDialog.Builder(this@TVAccountWizard)
            .setPositiveButton(android.R.string.ok, null)
            .setTitle(R.string.account_no_network_title)
            .setMessage(R.string.account_no_network_message)
            .show()
    }

    override fun displayCannotBeFoundError(mIsJamsAccount: Boolean) {
        if (mAlertDialog != null && mAlertDialog!!.isShowing) {
            return
        }
        val message = if (mIsJamsAccount == true) {
            getString(R.string.jams_account_cannot_be_found_message)
        } else {
            getString(R.string.account_cannot_be_found_message)
        }
        mAlertDialog = AlertDialog.Builder(this@TVAccountWizard)
            .setPositiveButton(android.R.string.ok, null)
            .setTitle(R.string.account_cannot_be_found_title)
            .setMessage(message)
            .show()
    }

    override fun displaySuccessDialog() {
        if (mAlertDialog != null && mAlertDialog!!.isShowing) {
            return
        }
        setResult(RESULT_OK, Intent())
        //startActivity(new Intent(this, HomeActivity.class));
        finish()
    }

    fun profileCreated(saveProfile: Boolean) {
        presenter.finishIdentityProfile(creation.model, saveProfile)
    }
}