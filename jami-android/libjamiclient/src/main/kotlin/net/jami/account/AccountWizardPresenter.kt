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
package net.jami.account

import io.reactivex.rxjava3.core.Observable
import io.reactivex.rxjava3.core.Scheduler
import io.reactivex.rxjava3.core.Single
import io.reactivex.rxjava3.disposables.SerialDisposable
import io.reactivex.rxjava3.subjects.BehaviorSubject
import net.jami.model.Account
import net.jami.model.AccountConfig
import net.jami.model.ConfigKey
import net.jami.model.AccountCreationModel
import net.jami.mvp.RootPresenter
import net.jami.services.AccountService
import net.jami.services.DeviceRuntimeService
import net.jami.services.PreferencesService
import net.jami.utils.Log
import java.util.*
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Named

class AccountWizardPresenter @Inject constructor(
    val mAccountService: AccountService,
    private val mPreferences: PreferencesService,
    private val mDeviceService: DeviceRuntimeService,
    @param:Named("UiScheduler") private val mUiScheduler: Scheduler
) : RootPresenter<AccountWizardView>() {
    private var mCreatingAccount = false
    private var mAccountType: String? = null
    private var newAccount: Observable<Account>? = null
    private val identityCreationObserver = SerialDisposable()

    fun init(accountType: String, showStartPage: Boolean = true) {
        mAccountType = accountType
        if (!showStartPage) return

        if (AccountConfig.ACCOUNT_TYPE_SIP == mAccountType) {
            view?.goToSipCreation()
        } else {
            view?.goToHomeCreation()
        }
    }

    private fun setProxyDetails(accountCreationModel: AccountCreationModel, details: MutableMap<String, String>) {
        if (accountCreationModel.isPush) {
            details[ConfigKey.PROXY_ENABLED.key] = AccountConfig.TRUE_STR
            val pushToken = mDeviceService.pushToken
            if (pushToken != null) {
                details[ConfigKey.PROXY_PUSH_TOKEN.key] = pushToken.first
                details[ConfigKey.PROXY_PUSH_TOPIC.key] = pushToken.second
                details[ConfigKey.PROXY_PUSH_PLATFORM.key] = mDeviceService.pushPlatform
            }
        }
    }

    fun initJamiAccountConnect(accountCreationModel: AccountCreationModel, defaultAccountName: String) {
        val newAccount = initJamiAccountDetails(defaultAccountName)
            .map<Map<String, String>> { accountDetails ->
                if (!accountCreationModel.managementServer.isNullOrBlank()) {
                    accountDetails[ConfigKey.MANAGER_URI.key] = accountCreationModel.managementServer!!
                    if (accountCreationModel.username.isNotBlank()) {
                        accountDetails[ConfigKey.MANAGER_USERNAME.key] = accountCreationModel.username
                    }
                } else if (accountCreationModel.username.isNotBlank()) {
                    accountDetails[ConfigKey.ACCOUNT_USERNAME.key] = accountCreationModel.username
                }
                if (accountCreationModel.password.isNotEmpty()) {
                    accountDetails[ConfigKey.ARCHIVE_PASSWORD.key] = accountCreationModel.password
                }
                setProxyDetails(accountCreationModel, accountDetails)
                accountDetails
            }
        createAccount(accountCreationModel, newAccount)
    }

    fun initJamiAccountCreation(model: AccountCreationModel, defaultAccountName: String, username: String) {
        if (model.identityCreation != null || model.newAccount != null) return
        val password = model.password
        model.identityCreation = initJamiAccountDetails(defaultAccountName)
            .map<Map<String, String>> { accountDetails ->
                if (password.isNotEmpty()) {
                    accountDetails[ConfigKey.ARCHIVE_PASSWORD.key] = password
                }
                setProxyDetails(model, accountDetails)
                accountDetails
            }
            .flatMap { details ->
                mAccountService.addAccount(details)
                    .filter { it.registrationState != AccountConfig.RegistrationState.INITIALIZING }
                    .firstOrError()
            }
            .flatMap { account ->
                when {
                    account.username.isNullOrEmpty() ->
                        Single.error(IllegalStateException("The new identity has no Jami ID"))
                    username.isEmpty() -> Single.just(AccountCreationModel.IdentityCreation(account, ""))
                    else -> mAccountService.registerNameWithResult(account, username, password)
                        .timeout(60, TimeUnit.SECONDS)
                        .onErrorReturn { e ->
                            Log.e(TAG, "Could not register username", e)
                            false
                        }
                        .map { registered ->
                            AccountCreationModel.IdentityCreation(account, username.takeIf { registered })
                        }
                }
            }
            .cache()
        resumeIdentityCreation(model)
    }

    fun resumeIdentityCreation(model: AccountCreationModel) {
        val creation = model.identityCreation ?: return
        val v = view ?: return
        v.displayProgress(true)
        identityCreationObserver.set(creation.observeOn(mUiScheduler).subscribe({ (account, registeredUsername) ->
            model.identityCreation = null
            model.username = registeredUsername.orEmpty()
            model.password = ""
            model.newAccount = account
            model.usernameRegistrationFailed = registeredUsername == null
            selectNewAccount(account, model.isPush)
            v.displayProgress(false)
            if (model.usernameRegistrationFailed) v.displayUsernameRegistrationError()
            else v.goToProfileCreation()
        }, { e ->
            Log.e(TAG, "Error creating identity", e)
            model.identityCreation = null
            v.displayProgress(false)
            v.displayCreationError()
        }))
    }

    fun pauseIdentityCreation() {
        identityCreationObserver.set(null)
    }

    override fun unbindView() {
        pauseIdentityCreation()
        super.unbindView()
    }

    fun initJamiAccountBackup(
        accountCreationModel: AccountCreationModel,
        defaultAccountName: String
    ) {
        val newAccount = initJamiAccountDetails(defaultAccountName)
            .map<Map<String, String>> { accountDetails ->
                val settings = mPreferences.settings
                if (settings.enablePushNotifications) {
                    accountCreationModel.isPush = true
                    setProxyDetails(accountCreationModel, accountDetails)
                }
                if (accountCreationModel.password.isNotEmpty()) {
                    accountDetails[ConfigKey.ARCHIVE_PASSWORD.key] = accountCreationModel.password
                }
                if (accountCreationModel.archive != null) {
                    accountDetails[ConfigKey.ARCHIVE_PATH.key] =
                        accountCreationModel.archive!!.absolutePath
                } else if (accountCreationModel.pin.isNotEmpty()) {
                    accountDetails[ConfigKey.ARCHIVE_PIN.key] = accountCreationModel.pin
                }
                accountDetails
            }
        createAccount(accountCreationModel, newAccount)
    }

    private fun createAccount(
        accountCreationModel: AccountCreationModel,
        details: Single<Map<String, String>>
    ) {
        val newAccount = details.flatMapObservable { accountDetails ->
            createNewAccount(accountCreationModel, accountDetails)
        }
        accountCreationModel.accountObservable = newAccount

        mCompositeDisposable.add(newAccount
            .observeOn(mUiScheduler)
            .subscribe({ account: Account -> accountCreationModel.newAccount = account })
            { e -> Log.e(TAG, "Can't create account", e) })

        if (accountCreationModel.archive != null) {
            view!!.displayProgress(true)
            mCompositeDisposable.add(newAccount
                .filter { a: Account -> a.registrationState != AccountConfig.RegistrationState.INITIALIZING }
                .firstOrError()
                .observeOn(mUiScheduler)
                .subscribe({ acc: Account ->
                    accountCreationModel.newAccount = acc
                    val view = view
                    if (view != null) {
                        view.displayProgress(false)
                        val newState = acc.registrationState
                        if (newState == AccountConfig.RegistrationState.ERROR_GENERIC) {
                            mCreatingAccount = false
                            view.displayGenericError()
                        } else {
                            view.goToProfileCreation()
                        }
                    }
                }) {
                    mCreatingAccount = false
                    view!!.displayProgress(false)
                    view!!.displayCannotBeFoundError(
                        accountCreationModel.managementServer.isNullOrEmpty())
                })
        } else {
            view?.goToProfileCreation()
        }
    }

    fun successDialogClosed() {
        view?.finish(true)
    }

    private fun initJamiAccountDetails(defaultAccountName: String): Single<HashMap<String, String>> =
        initAccountDetails().map { accountDetails: HashMap<String, String> ->
            accountDetails[ConfigKey.ACCOUNT_ALIAS.key] = mAccountService.getNewAccountName(defaultAccountName)
            accountDetails[ConfigKey.ACCOUNT_UPNP_ENABLE.key] = AccountConfig.TRUE_STR
            accountDetails
        }

    private fun initAccountDetails(): Single<HashMap<String, String>> {
        return if (mAccountType == null) Single.error(IllegalStateException())
        else mAccountService.getAccountTemplate(mAccountType!!)
            .map { accountDetails: HashMap<String, String> ->
                accountDetails[ConfigKey.VIDEO_ENABLED.key] = true.toString()
                accountDetails[ConfigKey.ACCOUNT_DTMF_TYPE.key] = "sipinfo"
                accountDetails
            }
    }

    @Synchronized
    private fun createNewAccount(model: AccountCreationModel, accountDetails: Map<String, String>): Observable<Account> {
        if (mCreatingAccount) {
            return newAccount!!
        }
        mCreatingAccount = true
        //mCreationError = false;
        val account = BehaviorSubject.create<Account>()
        account.onErrorComplete()
            .filter { a: Account -> a.registrationState != AccountConfig.RegistrationState.INITIALIZING }
            .firstElement()
            .subscribe { a: Account ->
                if (model.archive == null && a.isJami && model.username.isNotEmpty())
                    mAccountService.registerName(a, model.username, AccountService.ACCOUNT_SCHEME_PASSWORD, model.password)
                selectNewAccount(a, model.isPush)
            }
        mAccountService.addAccount(accountDetails)
            .subscribe(account)
        newAccount = account
        return account
    }

    private fun selectNewAccount(account: Account, enablePush: Boolean) {
        mAccountService.currentAccount = account
        if (enablePush) {
            mPreferences.settings = mPreferences.settings.copy(enablePushNotifications = true)
        }
    }

    fun finishIdentityProfile(model: AccountCreationModel, saveProfile: Boolean) {
        val v = view ?: return
        val account = model.newAccount
        if (account == null) {
            Log.w(TAG, "Identity profile no longer has a setup session")
            v.finish(true)
            return
        }
        v.blockOrientation()
        if (!saveProfile) {
            v.displaySuccessDialog()
            return
        }
        v.displayProgress(true)
        mCompositeDisposable.add(v.saveProfile(account).observeOn(mUiScheduler).subscribe({
            v.displayProgress(false)
            v.displaySuccessDialog()
        }, { e ->
            Log.e(TAG, "Error saving identity profile", e)
            v.displayProgress(false)
            v.displayProfileError()
        }))
    }

    fun finishImportedAccount(model: AccountCreationModel) {
        val v = view ?: return
        val accountObservable = model.accountObservable
        if (accountObservable == null) {
            Log.e(TAG, "No imported account to finish; restarting")
            v.goToHomeCreation()
            return
        }
        v.blockOrientation()
        v.displayProgress(true)
        val newAccount = accountObservable
            .filter { it.registrationState != AccountConfig.RegistrationState.INITIALIZING }
            .firstOrError()
        mCompositeDisposable.add(newAccount
            .observeOn(mUiScheduler)
            .subscribe({ account: Account ->
                mCreatingAccount = false
                val view = view
                if (view != null) {
                    view.displayProgress(false)
                    when (account.registrationState) {
                        AccountConfig.RegistrationState.ERROR_GENERIC -> view.displayGenericError()
                        AccountConfig.RegistrationState.UNREGISTERED -> { }
                        AccountConfig.RegistrationState.ERROR_NETWORK -> view.displayNetworkError()
                        else -> {}
                    }
                    view.displaySuccessDialog()
                }
            }) { e ->
                Log.e(TAG, "Error creating account", e);
                mCreatingAccount = false
                //mCreationError = true;
                view?.displayProgress(false)
                view?.displayGenericError()
            })
    }

    fun updateProfile(accountId:String, displayName: String, avatar: String, fileType: String) {
        mAccountService.updateProfile(accountId, displayName, avatar, fileType)
    }

    fun errorDialogClosed() {
        view!!.goToHomeCreation()
    }

    companion object {
        val TAG = AccountWizardPresenter::class.simpleName!!
    }
}