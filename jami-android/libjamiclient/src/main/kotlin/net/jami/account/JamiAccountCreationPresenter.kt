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

import io.reactivex.rxjava3.core.Scheduler
import io.reactivex.rxjava3.core.Single
import io.reactivex.rxjava3.subjects.PublishSubject
import net.jami.model.AccountCreationModel
import net.jami.mvp.RootPresenter
import net.jami.services.AccountService
import net.jami.services.AccountService.RegisteredName
import net.jami.utils.Log
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Named

class JamiAccountCreationPresenter @Inject constructor(
    private val accountService: AccountService,
    @param:Named("UiScheduler") private val uiScheduler: Scheduler
): RootPresenter<JamiAccountCreationView>() {
    private val contactQuery = PublishSubject.create<String>()

    private lateinit var model: AccountCreationModel
    private var isUsernameAvailable = false
    private var isEncrypted = false
    private var passwordConfirm = ""

    override fun bindView(view: JamiAccountCreationView) {
        super.bindView(view)
        mCompositeDisposable.add(contactQuery
            .switchMapSingle { query: String ->
                if (query.isEmpty())
                    Single.never()
                else
                    Single.timer(TYPING_DELAY, TimeUnit.MILLISECONDS)
                        .flatMap { accountService.findRegistrationByName("", "", query) }
                        .onErrorReturn { e ->
                            Log.e(TAG, "Could not look up username", e)
                            RegisteredName("", query, "", state = AccountService.LookupState.NetworkError)
                        }
                        .observeOn(uiScheduler)
            }
            .subscribe { res: RegisteredName -> onLookupResult(res.query, res.state) })
    }

    fun init(model: AccountCreationModel) {
        this.model = model
        userNameChanged(model.username)
    }

    fun userNameChanged(userName: String) {
        model.username = userName
        isUsernameAvailable = false
        view?.updateUsernameAvailability(
            if (userName.isEmpty()) JamiAccountCreationView.UsernameAvailabilityStatus.RESET
            else JamiAccountCreationView.UsernameAvailabilityStatus.LOADING
        )
        checkForms()
        contactQuery.onNext(userName)
    }

    fun encryptionChanged(encrypted: Boolean) {
        isEncrypted = encrypted
        if (!encrypted)
            passwordChanged("", "")
        else
            checkForms()
    }

    fun passwordChanged(password: String, confirm: String) {
        model.password = if (isEncrypted) password else ""
        passwordConfirm = confirm
        view?.showNonMatchingPasswordError(confirm.isNotEmpty() && password != confirm)
        checkForms()
    }

    fun createAccount(anonymous: Boolean) {
        if (isPasswordValid && (anonymous || isUsernameAvailable))
            view?.goToAccountCreation(if (anonymous) "" else model.username)
    }

    private val isPasswordValid: Boolean
        get() = !isEncrypted || (model.password.isNotEmpty() && model.password == passwordConfirm)

    private fun checkForms() {
        view?.enableCreation(isPasswordValid && isUsernameAvailable, isPasswordValid)
    }

    private fun onLookupResult(name: String, state: AccountService.LookupState) {
        if (name != model.username) return
        isUsernameAvailable = state == AccountService.LookupState.NotFound
        view?.updateUsernameAvailability(when (state) {
            AccountService.LookupState.Success -> JamiAccountCreationView.UsernameAvailabilityStatus.ERROR_USERNAME_TAKEN
            AccountService.LookupState.Invalid -> JamiAccountCreationView.UsernameAvailabilityStatus.ERROR_USERNAME_INVALID
            AccountService.LookupState.NotFound -> JamiAccountCreationView.UsernameAvailabilityStatus.AVAILABLE
            else -> JamiAccountCreationView.UsernameAvailabilityStatus.ERROR
        })
        checkForms()
    }

    companion object {
        private val TAG = JamiAccountCreationPresenter::class.simpleName!!
        const val TYPING_DELAY = 350L
    }
}