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
import io.reactivex.rxjava3.disposables.SerialDisposable
import net.jami.model.AccountCreationModel
import net.jami.mvp.RootPresenter
import net.jami.utils.Log
import javax.inject.Inject
import javax.inject.Named

class ProfileCreationPresenter @Inject constructor(
    @param:Named("UiScheduler") private val uiScheduler: Scheduler
) : RootPresenter<ProfileCreationView>() {
    private lateinit var model: AccountCreationModel
    private lateinit var photoRequest: SerialDisposable
    private var photoLoading = false

    fun init(model: AccountCreationModel) {
        this.model = model
        photoRequest = SerialDisposable()
        setPhotoLoading(false)
        mCompositeDisposable.add(photoRequest)
        mCompositeDisposable.add(model.profileUpdates
            .observeOn(uiScheduler)
            .subscribe { view?.setProfile() })
    }

    fun fullNameUpdated(fullName: String) {
        model.fullName = fullName.trim()
    }

    fun photoUpdated(bitmap: Single<out Any>) {
        setPhotoLoading(true)
        photoRequest.set(bitmap.observeOn(uiScheduler).subscribe({ photo ->
            model.photo = photo
            setPhotoLoading(false)
        }, { e ->
            Log.e(TAG, "Can't load image", e)
            setPhotoLoading(false)
            view?.showPhotoError()
        }))
    }

    fun photoRemoved() {
        photoRequest.set(null)
        model.photo = null
        setPhotoLoading(false)
    }

    private fun setPhotoLoading(loading: Boolean) {
        photoLoading = loading
        view?.enableFinish(!loading)
    }

    fun finish() {
        if (!photoLoading)
            view?.goToNext(model.fullName.isNotEmpty() || model.photo != null)
    }

    companion object {
        val TAG = ProfileCreationPresenter::class.simpleName!!
    }
}