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
package cx.ring.application

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.huawei.hms.push.HmsMessaging
import com.huawei.hms.push.RemoteMessage
import com.huawei.hms.push.ups.UPSService
import cx.ring.services.HuaweiPushWork
import dagger.hilt.android.HiltAndroidApp
import io.reactivex.rxjava3.schedulers.Schedulers
import java.io.IOException
import java.time.Instant

@HiltAndroidApp
class JamiApplicationHuawei : JamiApplication() {
    private val mainHandler = Handler(Looper.getMainLooper())
    override val pushPlatform: String = PUSH_PLATFORM
    internal val pushWork by lazy { HuaweiPushWork(this) }
    override val pendingPushWork get() = pushWork.active

    @Volatile
    override var pushToken: Pair<String, String>? = null
        private set

    internal fun onNewToken(token: String, initial: Boolean = false) {
        if (token.isBlank()) {
            Log.w(TAG, "Ignoring empty HMS token")
            return
        }
        mainHandler.post {
            // A rotation from HMS Core takes precedence over a pending startup lookup.
            if (pushToken?.first == token || (initial && pushToken != null)) return@post
            pushToken = token to ""
            if (isRuntimeReady && isDaemonRunning && mPreferencesService.settings.enablePushNotifications) {
                mAccountService.setPushNotificationConfig(token, "", PUSH_PLATFORM)
            }
        }
    }

    override fun onRuntimeReady() {
        super.onRuntimeReady()
        hardwareService.startTime = Instant.now().toString()
        // UPSService calls the blocking HmsInstanceId.getToken even with a callback.
        Schedulers.io().scheduleDirect {
            try {
                HmsMessaging.getInstance(this).isAutoInitEnabled = true
                if (pushToken != null) return@scheduleDirect
                UPSService.registerToken(this, "", HmsMessaging.DEFAULT_TOKEN_SCOPE, "") { result ->
                    val token = result.token
                    if (result.returnCode == 0 && !token.isNullOrBlank()) {
                        onNewToken(token, initial = true)
                    } else {
                        Log.w(TAG, "HMS token unavailable (code=${result.returnCode})")
                    }
                }
            } catch (e: RuntimeException) {
                Log.e(TAG, "Can't start HMS push: ${e.javaClass.simpleName}")
            }
        }
    }

    override fun activityInit(activityContext: Context) {
        // Nothing to select at runtime: the token comes from HMS Core on the device.
    }

    internal fun onMessage(remoteMessage: Map<String, String>, delivered: Int, diagnostics: String) {
        mAccountService.pushNotificationReceived("", remoteMessage)
        mNotificationService.processPush()
        mainHandler.post {
            when (delivered) {
                RemoteMessage.PRIORITY_HIGH -> hardwareService.highPriorityPushCount++
                RemoteMessage.PRIORITY_NORMAL -> hardwareService.normalPriorityPushCount++
                else -> hardwareService.unknownPriorityPushCount++
            }
        }
        if (hardwareService.loggingStatus) {
            val entry = "[${Instant.now()}] $diagnostics"
            Schedulers.single().scheduleDirect {
                try {
                    hardwareService.pushLogMessage(entry)
                } catch (e: IOException) {
                    Log.w(TAG, "Unable to write HMS push diagnostics", e)
                }
            }
        }
    }

    companion object {
        // The DHT proxy registers the token under this platform name.
        private const val PUSH_PLATFORM = "huawei"
        private val TAG = JamiApplicationHuawei::class.simpleName
    }
}
