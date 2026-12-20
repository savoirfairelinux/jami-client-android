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
package cx.ring.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import cx.ring.backup.RuntimeServiceGuard
import cx.ring.services.NotificationServiceImpl
import dagger.hilt.android.AndroidEntryPoint
import io.reactivex.rxjava3.android.schedulers.AndroidSchedulers
import io.reactivex.rxjava3.disposables.Disposable
import net.jami.services.NotificationService
import javax.inject.Inject

@AndroidEntryPoint
class CallNotificationService : Service(), DefaultLifecycleObserver {
    private val microphoneHandler = Handler(Looper.getMainLooper())
    private var visible = false
    private var pendingMicrophone: Disposable? = null
    private var retryCount = 0

    private fun PackageManager.hasPermission(permission: String, pn: String = packageName): Boolean =
        checkPermission(permission, pn) == PackageManager.PERMISSION_GRANTED

    private fun PackageManager.hasPermissions(vararg permissions: String): Boolean {
        val pn = packageName
        return permissions.all { checkPermission(it, pn) == PackageManager.PERMISSION_GRANTED }
    }

    @Inject
    lateinit var mNotificationService: NotificationService

    override fun onStartCommand(intent: Intent, flags: Int, startId: Int): Int {
        if (!::mNotificationService.isInitialized || !RuntimeServiceGuard.canInitialize(this)) {
            cancelMicrophoneRetry()
            return RuntimeServiceGuard.rejectStart(this, startId)
        }
        super.onStartCommand(intent, flags, startId)
        if (ACTION_START == intent.action) {
            cancelMicrophoneRetry()
            val confId = intent.getStringExtra(NotificationService.KEY_CALL_ID)
            val notification = mNotificationService.showCallNotification(intent.getIntExtra(NotificationService.KEY_NOTIFICATION_ID, -1)) as Notification?
            val startScreenshare = intent.getBooleanExtra(NotificationService.KEY_SCREENSHARE, false)
            try {
                // We were started with startForegroundService(), so startForeground() must be
                // called even if the call is already gone, otherwise the system kills the process.
                if (notification == null) {
                    startCallForeground(mNotificationService.serviceNotification as Notification, false)
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf(startId)
                } else {
                    val needsMicrophone = Build.VERSION.SDK_INT >= 37 && mNotificationService.hasCallRequiringMicrophone()
                    startCallForeground(notification, startScreenshare, needsMicrophone)
                    if (startScreenshare && confId != null)
                        mNotificationService.startPendingScreenshare(confId)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start foreground service", e)
            }
        } else if (ACTION_STOP == intent.action && mNotificationService.tryCancelCallNotification()) {
            cancelMicrophoneRetry()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    @SuppressLint("ForegroundServiceType")
    private fun startCallForeground(notification: Notification, startScreenshare: Boolean, needsMicrophone: Boolean = false) {
        if (Build.VERSION.SDK_INT >= 37) {
            // A push may start the ringing service before the app can use the microphone.
            // Once answered, phoneCall alone does not keep capture alive with the screen off.
            val pm = packageManager
            val callServiceType =
                if (pm.hasPermission(Manifest.permission.FOREGROUND_SERVICE_PHONE_CALL))
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL else 0
            val screenShareType = if (startScreenshare && pm.hasPermission(Manifest.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION))
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0
            val types = callServiceType or screenShareType
            if (needsMicrophone && startWithMicrophone(notification, types)) return
            startForeground(NotificationServiceImpl.NOTIF_CALL_ID, notification, types)
            if (needsMicrophone) {
                pendingMicrophone = mNotificationService.microphoneUpdates
                    .observeOn(AndroidSchedulers.mainThread())
                    .subscribe({ requestMicrophoneRetry() }, { error ->
                        Log.e(TAG, "Unable to observe microphone updates", error)
                        cancelMicrophoneRetry()
                    })
                requestMicrophoneRetry()
            }
            // Since API 34, foreground services
            // should not be specified before user grants permission.
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pm = packageManager
            val cameraServiceType = if (pm.hasPermissions(Manifest.permission.FOREGROUND_SERVICE_CAMERA, Manifest.permission.CAMERA))
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA else 0
            val microphoneServiceType = if (pm.hasPermissions(Manifest.permission.FOREGROUND_SERVICE_MICROPHONE, Manifest.permission.RECORD_AUDIO))
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
            val callServiceType = if (pm.hasPermission(Manifest.permission.FOREGROUND_SERVICE_PHONE_CALL))
                ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL else 0
            val screenShareType = if (startScreenshare && pm.hasPermission(Manifest.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION))
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0
            startForeground(
                NotificationServiceImpl.NOTIF_CALL_ID,
                notification,
                callServiceType
                        or microphoneServiceType
                        or cameraServiceType
                        or screenShareType
            )
            // Since API 30, microphone and camera should be specified for app to use them.
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
            startForeground(
                NotificationServiceImpl.NOTIF_CALL_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
                        or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                        or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                        or (if (startScreenshare) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0)
            )
        // Since API 29, should specify foreground service type.
        else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
            startForeground(
                NotificationServiceImpl.NOTIF_CALL_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
                        or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        else // Before API 29, just start foreground service.
            startForeground(NotificationServiceImpl.NOTIF_CALL_ID, notification)
    }

    @RequiresApi(37)
    private fun startWithMicrophone(notification: Notification, types: Int): Boolean {
        if (!packageManager.hasPermission(Manifest.permission.FOREGROUND_SERVICE_MICROPHONE) ||
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            return false
        return try {
            startForeground(
                NotificationServiceImpl.NOTIF_CALL_ID,
                notification,
                types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
            true
        } catch (e: SecurityException) {
            // A Telecom answer can precede the while-in-use grant even with RECORD_AUDIO.
            Log.w(TAG, "Microphone service type unavailable, deferring until foreground", e)
            false
        } catch (e: IllegalStateException) {
            Log.w(TAG, "Microphone foreground start not allowed yet", e)
            false
        }
    }

    override fun onStart(owner: LifecycleOwner) {
        visible = true
        requestMicrophoneRetry()
    }

    override fun onStop(owner: LifecycleOwner) {
        visible = false
        microphoneHandler.removeCallbacksAndMessages(null)
    }

    private fun cancelMicrophoneRetry() {
        microphoneHandler.removeCallbacksAndMessages(null)
        pendingMicrophone?.dispose()
        pendingMicrophone = null
    }

    private fun requestMicrophoneRetry() {
        if (pendingMicrophone == null) return
        microphoneHandler.removeCallbacksAndMessages(null)
        retryCount = 0
        if (!mNotificationService.hasCallRequiringMicrophone()) cancelMicrophoneRetry()
        else if (visible) microphoneHandler.post { retryMicrophone() }
    }

    private fun retryMicrophone() {
        if (Build.VERSION.SDK_INT < 37 || !visible || pendingMicrophone == null) return
        if (!mNotificationService.hasCallRequiringMicrophone()) {
            cancelMicrophoneRetry()
            return
        }
        // An active call can have no notification while its contact is loading.
        // The ready event or a permission grant will retry even without another onStart.
        val notification = mNotificationService.getCallNotificationForMicrophone() as Notification? ?: return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        if (startWithMicrophone(notification, foregroundServiceType)) {
            cancelMicrophoneRetry()
        } else if (retryCount < RETRY_DELAYS_MS.size) {
            microphoneHandler.postDelayed({ retryMicrophone() }, RETRY_DELAYS_MS[retryCount++])
        }
    }

    override fun onBind(intent: Intent): IBinder? = null

    override fun onCreate() {
        if (!RuntimeServiceGuard.canInitialize(this)) return
        super<Service>.onCreate()
        ActiveServiceMonitor.onServiceStarted()
        if (Build.VERSION.SDK_INT >= 37) ProcessLifecycleOwner.get().lifecycle.addObserver(this)
    }

    override fun onDestroy() {
        cancelMicrophoneRetry()
        if (Build.VERSION.SDK_INT >= 37) ProcessLifecycleOwner.get().lifecycle.removeObserver(this)
        if (::mNotificationService.isInitialized) ActiveServiceMonitor.onServiceStopped()
        super<Service>.onDestroy()
    }

    companion object {
        private const val TAG = "CallNotificationService"
        private val RETRY_DELAYS_MS = longArrayOf(250, 500, 1_000)
        const val ACTION_START = "START"
        const val ACTION_STOP = "STOP"
    }
}
