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
package cx.ring.services

import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.huawei.hms.push.HmsMessageService
import com.huawei.hms.push.RemoteMessage
import cx.ring.application.JamiApplication
import cx.ring.application.JamiApplicationHuawei
import cx.ring.services.HuaweiPushWork.Kind
import cx.ring.services.HuaweiPushWork.Value
import java.util.Locale
import java.util.concurrent.ExecutionException

class JamiHmsMessagingService : HmsMessageService() {
    override fun onMessageReceived(remoteMessage: RemoteMessage) {
        val app = JamiApplication.instance as? JamiApplicationHuawei ?: return
        if (!app.bootstrapDaemon(deferUntilAfterBackup = false)) return
        val data = remoteMessage.dataOfMap ?: emptyMap()
        // A downgrade does not change the proxy's intent, but only the delivered
        // priority can qualify the app for a background foreground-service start.
        val requested = remoteMessage.originalUrgency
        val delivered = remoteMessage.urgency
        val isRenewal = data.containsKey("timeout")
        val isActionable = isRenewal || requested != RemoteMessage.PRIORITY_NORMAL
        val values = if (isActionable) classifyWakeup(data) else emptyList()
        val track = values.isNotEmpty() && delivered == RemoteMessage.PRIORITY_HIGH
        val diagnostics = "HMS requested=${priorityName(requested)} delivered=${priorityName(delivered)} " +
                "actionable=$isActionable renewal=$isRenewal call=${values.any { it.kind == Kind.CALL }} " +
                "message=${values.any { it.kind != Kind.CALL }}"
        Log.d(TAG, diagnostics)

        val receivedAt = SystemClock.elapsedRealtime()
        val wakeLock = try {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "wake:push").apply {
                setReferenceCounted(false)
                acquire(if (track) values.maxOf { it.kind.timeoutMs } else WAKE_LOCK_MS)
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "Can't acquire wake lock", e)
            null
        }

        val pending = try {
            if (track) app.pushWork.track(applicationContext, data["to"], values, receivedAt, wakeLock) else null
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            Log.w(TAG, "Interrupted while registering push work", e)
            null
        } catch (e: ExecutionException) {
            Log.e(TAG, "Unable to register push work on the main thread", e.cause)
            null
        } catch (e: RuntimeException) {
            Log.e(TAG, "Unable to track push work", e)
            null
        }
        try {
            app.onMessage(data, delivered, diagnostics)
        } catch (e: RuntimeException) {
            pending?.dispose()
            wakeLock?.releaseIfHeld()
            Log.e(TAG, "Error in processing message", e)
            return
        }

        if (!isActionable) wakeLock?.releaseIfHeld()
    }

    private fun priorityName(priority: Int): String = when (priority) {
        RemoteMessage.PRIORITY_HIGH -> "HIGH"
        RemoteMessage.PRIORITY_NORMAL -> "NORMAL"
        else -> "UNKNOWN"
    }

    /**
     * Classifies an actionable proxy wakeup from the "pt" field (the connection request
     * type the proxy copies in): audioCall/videoCall for calls, application/im-gitmessage-id
     * or application/invite for swarm messages and invitations, and sync for multi-device
     * account sync. Classification alone does not mean the fetch was protected.
     */
    private fun classifyWakeup(data: Map<String, String>): List<Value> {
        val pushTypes = data["pt"] ?: return emptyList()
        val ids = data["ids"]?.split(',') ?: emptyList()
        // Scope the dedupe key by destination client id and DHT key: value ids are random
        // 64-bit values, unique in practice but not across keys. Missing fields degrade to
        // coarser scoping, never to dropping a wakeup.
        val scope = "${data["to"] ?: ""}:${data["key"] ?: ""}"
        return pushTypes.split(',').mapIndexedNotNull { i, rawType ->
            val type = rawType.trim().lowercase(Locale.ROOT)
            val kind = when {
                type == "audiocall" || type == "videocall" -> Kind.CALL
                type == "application/im-gitmessage-id" || type.startsWith("application/im-gitmessage-id/") -> Kind.MESSAGE
                type == "application/invite" || type.startsWith("application/invite+") -> Kind.INVITE
                type == "sync" -> Kind.SYNC
                else -> return@mapIndexedNotNull null
            }
            val id = ids.getOrNull(i)?.trim()?.takeIf { it.isNotEmpty() }
            Value(kind, id?.let { "$scope:$it" })
        }
    }

    override fun onNewToken(token: String) {
        (JamiApplication.instance as? JamiApplicationHuawei)?.onNewToken(token)
    }

    override fun onTokenError(e: Exception) {
        Log.e(TAG, "HMS token error: ${e.javaClass.simpleName}")
    }

    override fun onDeletedMessages() {
        Log.w(TAG, "onDeletedMessages")
    }

    companion object {
        private const val TAG = "JamiHmsMessaging"
        private const val WAKE_LOCK_MS = 10_000L
    }
}
