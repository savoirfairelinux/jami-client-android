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
package cx.ring.account

import android.app.Activity
import android.os.Build
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import cx.ring.R

internal object WelcomeStyle {
    fun applyHalo(view: TextView, radiusDp: Float) {
        view.setShadowLayer(
            radiusDp * view.resources.displayMetrics.density,
            0f,
            0f,
            ContextCompat.getColor(view.context, R.color.welcome_background)
        )
    }

    /**
     * Paints behind the bars (including the wizard container's navigation inset)
     * without the three-button contrast scrim, and returns an action to restore the previous appearance.
     */
    @Suppress("DEPRECATION")
    fun paintSystemBars(activity: Activity): () -> Unit {
        val window = activity.window
        val color = ContextCompat.getColor(activity, R.color.welcome_background)
        val luminous = activity.resources.getBoolean(R.bool.welcome_dark)
        val bars = WindowCompat.getInsetsController(window, window.decorView)
        val lightStatus = bars.isAppearanceLightStatusBars
        val lightNavigation = bars.isAppearanceLightNavigationBars
        val container = activity.findViewById<ViewGroup>(R.id.wizard_container)
        val containerBackground = container?.background
        val clipChildren = container?.clipChildren ?: true
        val clipToPadding = container?.clipToPadding ?: true
        val statusColor = window.statusBarColor
        val navigationColor = window.navigationBarColor
        val veiled = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && window.isNavigationBarContrastEnforced
        bars.isAppearanceLightStatusBars = !luminous
        bars.isAppearanceLightNavigationBars = !luminous
        container?.setBackgroundColor(color)
        container?.clipChildren = false
        container?.clipToPadding = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) window.isNavigationBarContrastEnforced = false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            window.statusBarColor = color
            window.navigationBarColor = color
        }
        return {
            bars.isAppearanceLightStatusBars = lightStatus
            bars.isAppearanceLightNavigationBars = lightNavigation
            container?.background = containerBackground
            container?.clipChildren = clipChildren
            container?.clipToPadding = clipToPadding
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) window.isNavigationBarContrastEnforced = veiled
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                window.statusBarColor = statusColor
                window.navigationBarColor = navigationColor
            }
        }
    }
}
