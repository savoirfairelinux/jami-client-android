/*
 *  Copyright (C) 2004-2026 Savoir-faire Linux Inc.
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

import android.os.SystemClock
import android.util.JsonWriter
import android.util.Log
import io.reactivex.rxjava3.schedulers.Schedulers
import net.jami.services.AccountService
import net.jami.services.DeviceRuntimeService
import net.jami.services.PreferencesService
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.util.UUID
import java.util.concurrent.TimeUnit

internal class PushPings(
    private val accounts: AccountService,
    private val preferences: PreferencesService,
    private val device: DeviceRuntimeService,
    private val reportTest: (String, Result) -> Unit
) {
    enum class Result { RECEIVED, FAILED, TIMEOUT }

    private class Ping(val accountId: String, val retry: (() -> Unit)?) {
        val id = UUID.randomUUID().toString()
        val deadline = SystemClock.elapsedRealtime() + PONG_TIMEOUT_MS
    }

    private val pending = linkedMapOf<String, Ping>()

    fun send(accountId: String, retry: (() -> Unit)? = null) {
        val ping = Ping(accountId, retry)
        val id = ping.id
        val account = accounts.getAccount(accountId)
        val server = account?.dhtProxyUsed
        val token = device.pushToken
        val platform = device.pushPlatform
        if (!preferences.isPushAllowed || account?.isDhtProxyEnabled != true || server.isNullOrBlank() ||
            token == null || token.first.isBlank() || platform.isBlank()) {
            Log.w(TAG, "Push ping $id unavailable")
            if (retry == null) reportTest(id, Result.FAILED)
            return
        }

        synchronized(pending) { pending[id] = ping }
        Schedulers.computation().scheduleDirect({ fail(id, Result.TIMEOUT) }, PONG_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        Schedulers.io().scheduleDirect {
            try {
                post(server, platform, token, ping)
            } catch (e: IOException) {
                Log.w(TAG, "Cannot send $platform ping $id: ${e.javaClass.simpleName}")
                fail(id, Result.FAILED)
            }
        }
    }

    private fun post(server: String, platform: String, token: Pair<String, String>, ping: Ping) {
        val base = if (server.startsWith("http://") || server.startsWith("https://")) server else "http://$server"
        val connection = URL("${base.trimEnd('/')}/node/pingPush").openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = HTTP_TIMEOUT_MS
            connection.readTimeout = HTTP_TIMEOUT_MS
            connection.instanceFollowRedirects = false
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            JsonWriter(connection.outputStream.bufferedWriter()).use { json ->
                json.beginObject()
                json.name("key").value(token.first)
                json.name("client_id").value(ping.accountId)
                json.name("platform").value(platform)
                if (token.second.isNotEmpty()) json.name("topic").value(token.second)
                json.name("ping_id").value(ping.id)
                json.endObject()
            }
            val status = try {
                connection.responseCode
            } catch (e: SocketTimeoutException) {
                // Older proxies send the pong without finishing the HTTP response.
                Log.w(TAG, "No HTTP acknowledgement for $platform ping ${ping.id}")
                return
            }
            Log.d(TAG, "$platform ping ${ping.id} HTTP $status")
            if (status !in 200..299) fail(ping.id, Result.FAILED)
        } finally {
            connection.disconnect()
        }
    }

    private fun fail(id: String, reason: Result) {
        val ping = synchronized(pending) { pending.remove(id) } ?: return
        Log.w(TAG, "Push ping $id: $reason")
        if (ping.retry == null) reportTest(id, reason)
    }

    fun receive(data: Map<String, String>, allowServiceStart: Boolean) {
        if (data["pong"] != "true") return
        val accountId = data["to"] ?: return
        val now = SystemClock.elapsedRealtime()
        val ping = synchronized(pending) {
            // A legacy pong can wake one pending service for its account, but cannot verify a test.
            val id = data["ping_id"] ?: pending.entries.firstOrNull {
                it.value.accountId == accountId && it.value.retry != null && now < it.value.deadline
            }?.key ?: return
            if (pending[id]?.accountId != accountId) return
            pending.remove(id) ?: return
        }
        // Scheduled timeouts can still be suspended when a push wakes the device.
        if (now >= ping.deadline) {
            Log.w(TAG, "Late pong for ping ${ping.id}")
            if (ping.retry == null) reportTest(ping.id, Result.TIMEOUT)
            return
        }
        Log.d(TAG, "Received pong for ping ${ping.id}")
        if (ping.retry == null) {
            reportTest(ping.id, Result.RECEIVED)
        } else if (allowServiceStart) {
            try {
                ping.retry.invoke()
            } catch (e: RuntimeException) {
                Log.w(TAG, "Unable to retry foreground service", e)
            }
        } else {
            Log.w(TAG, "Skipping foreground service retry for low-priority pong")
        }
    }

    companion object {
        private const val TAG = "PushPings"
        private const val HTTP_TIMEOUT_MS = 5_000
        private const val PONG_TIMEOUT_MS = 30_000L
    }
}
