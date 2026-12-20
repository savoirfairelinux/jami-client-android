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

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.huawei.hms.push.HmsMessageService
import com.huawei.hms.push.RemoteMessage
import cx.ring.application.JamiApplication
import cx.ring.application.JamiApplicationHuawei
import cx.ring.service.PushForegroundService
import java.util.Locale

class JamiHmsMessagingService : HmsMessageService() {
    override fun onMessageReceived(remoteMessage: RemoteMessage) {
        val app = JamiApplication.instance as? JamiApplicationHuawei ?: return
        if (!app.prepareRuntime()) return
        val deadline = SystemClock.elapsedRealtime() + WAKE_LOCK_MS
        var wakeLock: PowerManager.WakeLock? = null
        try {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "wake:push").apply {
                setReferenceCounted(false)
                acquire(WAKE_LOCK_MS)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Can't acquire wake lock", e)
        }

        val data = remoteMessage.dataOfMap ?: emptyMap()
        // A downgrade does not change the proxy's intent, but only the delivered
        // priority can qualify the app for a background foreground-service start.
        val requested = remoteMessage.originalUrgency
        val delivered = remoteMessage.urgency
        val isRenewal = data.containsKey("timeout")
        val isActionable = isRenewal || requested != RemoteMessage.PRIORITY_NORMAL
        val wakeup = if (isActionable) classifyWakeup(data) else PushWakeup()
        val needsFgs = (wakeup.isCall || wakeup.isMessage) && delivered == RemoteMessage.PRIORITY_HIGH
        val diagnostics = "HMS requested=${priorityName(requested)} delivered=${priorityName(delivered)} " +
                "actionable=$isActionable renewal=$isRenewal call=${wakeup.isCall} message=${wakeup.isMessage}"
        Log.d(TAG, diagnostics)

        // If the last activity stops during the fetch, hand protection over to the service.
        if (needsFgs) {
            val context = applicationContext
            val main = Handler(Looper.getMainLooper())
            main.post {
                val remaining = deadline - SystemClock.elapsedRealtime()
                if (remaining <= 0) return@post
                val handoff = app.whenBackgrounded().subscribe {
                    if (SystemClock.elapsedRealtime() < deadline) wakeup.protect(context)
                }
                if (!handoff.isDisposed) main.postDelayed({ handoff.dispose() }, remaining)
            }
        }

        try {
            app.onMessage(data, delivered, diagnostics)
        } catch (e: Exception) {
            Log.e(TAG, "Error in processing message", e)
        }

        // Presence/expiration push: nothing to do, so release early instead of burning the
        // 10s timeout. Actionable pushes keep the lock for the async fetch they start.
        if (!isActionable) {
            try {
                wakeLock?.let { if (it.isHeld) it.release() }
            } catch (e: Exception) {
                Log.w(TAG, "Can't release wake lock", e)
            }
        }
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
    private fun classifyWakeup(data: Map<String, String>): PushWakeup {
        val wakeup = PushWakeup()
        val pushTypes = data["pt"] ?: return wakeup
        val ids = data["ids"]?.split(',') ?: emptyList()
        // Scope the dedupe key by destination client id and DHT key: value ids are random
        // 64-bit values, unique in practice but not across keys. Missing fields degrade to
        // coarser scoping, never to dropping a wakeup.
        val scope = "${data["to"] ?: ""}:${data["key"] ?: ""}"
        pushTypes.splitToSequence(',').forEachIndexed { i, rawType ->
            val type = rawType.trim().lowercase(Locale.ROOT)
            val isCall = type == "audiocall" || type == "videocall"
            // Exact type or explicit separator only, so unrelated future types cannot match.
            val isMessage = type == "application/im-gitmessage-id"
                    || type.startsWith("application/im-gitmessage-id/")
                    || type == "application/invite"
                    || type.startsWith("application/invite+")
                    || type == "sync"
            if (!isCall && !isMessage) return@forEachIndexed
            val id = ids.getOrNull(i)?.trim()?.takeIf { it.isNotEmpty() }
            val target = if (isCall) wakeup.calls else wakeup.messages
            target.add(id?.let { "$scope:$it" })
        }
        return wakeup
    }

    private class PushWakeup {
        val calls = mutableListOf<String?>()
        val messages = mutableListOf<String?>()
        val isCall get() = calls.isNotEmpty()
        val isMessage get() = messages.isNotEmpty()

        // Main looper only. A missing id or a rejected start must allow redelivery.
        fun protect(context: Context) {
            if (calls.all { it != null && seenCallIds[it] != null } &&
                messages.all { it != null && seenMessageIds[it] != null }) return
            try {
                if (context.startForegroundService(Intent(context, PushForegroundService::class.java)) == null) {
                    Log.w(TAG, "Push foreground service unavailable")
                    return
                }
                calls.filterNotNull().forEach { seenCallIds[it] = Unit }
                messages.filterNotNull().forEach { seenMessageIds[it] = Unit }
            } catch (e: IllegalStateException) {
                Log.w(TAG, "Push foreground service start not allowed", e)
            } catch (e: SecurityException) {
                Log.w(TAG, "Push foreground service permission denied", e)
            }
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

        // Value ids already handled by this process, to drop proxy catch-up re-deliveries.
        // Two bounded LRU caches so frequent message ids cannot evict call dedupe state.
        private const val SEEN_CALL_IDS_MAX = 256
        private const val SEEN_MESSAGE_IDS_MAX = 2048
        private val seenCallIds = object : LinkedHashMap<String, Unit>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Unit>) =
                size > SEEN_CALL_IDS_MAX
        }
        private val seenMessageIds = object : LinkedHashMap<String, Unit>(256, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Unit>) =
                size > SEEN_MESSAGE_IDS_MAX
        }
    }
}
