package cx.ring.service

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import cx.ring.R
import cx.ring.application.JamiApplication
import cx.ring.backup.RuntimeServiceGuard
import cx.ring.services.NotificationServiceImpl.Companion.NOTIF_CHANNEL_PUSH_SYNC
import io.reactivex.rxjava3.disposables.Disposable

class PushForegroundService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private var completion: Disposable? = null
    private var stopRunnable: Runnable? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!RuntimeServiceGuard.canInitialize(this)) return RuntimeServiceGuard.rejectStart(this, startId)
        val notification = NotificationCompat.Builder(this, NOTIF_CHANNEL_PUSH_SYNC)
            .setContentTitle(getString(R.string.notif_reconnect_title))
            .setSmallIcon(R.drawable.ic_ring_logo_white)
            .setOngoing(true)
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setVibrate(null)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING
            )
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        stopRunnable?.let(handler::removeCallbacks)
        completion?.dispose()
        val stop = Runnable {
            if (stopSelfResult(startId)) stopForeground(STOP_FOREGROUND_REMOVE)
        }
        stopRunnable = stop
        val work = JamiApplication.from(this)?.pendingPushWork
        if (work == null) {
            // Providers without per-delivery tracking retain their existing grace period.
            handler.postDelayed(stop, 5_000L)
        } else {
            completion = work.filter { !it }.take(1).subscribe({ stop.run() }, { error ->
                Log.e("PushForegroundService", "Unable to observe push completion", error)
                stop.run()
            })
        }

        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopRunnable?.let(handler::removeCallbacks)
        completion?.dispose()
        super.onDestroy()
    }

    companion object {
        private const val NOTIFICATION_ID = 2001
    }
}

