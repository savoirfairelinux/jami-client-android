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

interface JamiAccountCreationView {
    enum class UsernameAvailabilityStatus {
        ERROR_USERNAME_TAKEN, ERROR_USERNAME_INVALID, ERROR, LOADING, AVAILABLE, RESET
    }

    fun updateUsernameAvailability(status: UsernameAvailabilityStatus)
    fun showPhotoError()
    fun enableNextButton(enabled: Boolean)

    /**
     * Asks for an available username before creating a non-anonymous identity.
     * @param missing true when no username was entered at all
     */
    fun showUsernameRequired(missing: Boolean)
    fun showNonMatchingPasswordError(show: Boolean) {}
    fun goToAccountCreation()
    fun cancel()
}