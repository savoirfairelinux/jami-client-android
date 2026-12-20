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
import android.util.Log
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import cx.ring.R
import io.reactivex.rxjava3.disposables.Disposable
import io.reactivex.rxjava3.disposables.SerialDisposable
import io.reactivex.rxjava3.schedulers.Schedulers
import net.jami.services.AccountService
import net.jami.services.DeviceRuntimeService
import net.jami.services.PreferencesService
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import org.json.JSONObject
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.TimeUnit

internal class PushPings(
    private val accounts: AccountService,
    private val preferences: PreferencesService,
    private val device: DeviceRuntimeService,
    baseClient: OkHttpClient?,
    private val reportTest: (Int) -> Unit
) : DefaultLifecycleObserver {
    private class Ping(val id: String, val accountId: String, val retry: (() -> Unit)?, val call: Call) {
        val deadline = SystemClock.elapsedRealtime() + PONG_TIMEOUT_MS
        val timer = SerialDisposable()

        fun cancel() {
            timer.dispose()
            call.cancel()
        }
    }

    private class PingBody(json: JSONObject) : RequestBody() {
        private val bytes = json.toString().toByteArray()
        private val deadline = SystemClock.elapsedRealtime() + HTTP_CALL_TIMEOUT_MS
        var sent = false
            private set

        override fun contentType() = "application/json; charset=utf-8".toMediaType()
        override fun contentLength() = bytes.size.toLong()
        override fun writeTo(sink: BufferedSink) {
            // Do not upload credentials after sleeping or waiting in the HTTP dispatcher.
            if (SystemClock.elapsedRealtime() >= deadline) throw IOException("Push ping expired before upload")
            sink.write(bytes)
            sink.flush()
            sent = true
        }
    }

    private val client by lazy {
        (baseClient?.newBuilder() ?: OkHttpClient.Builder())
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .connectTimeout(HTTP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .writeTimeout(HTTP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(HTTP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .callTimeout(HTTP_CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .build()
    }

    private val pending = linkedMapOf<String, Ping>()

    fun send(accountId: String, retry: (() -> Unit)? = null): Disposable {
        val id = UUID.randomUUID().toString()
        val account = accounts.getAccount(accountId)
        val server = account?.dhtProxyUsed
        val base = server?.takeIf { it.isNotBlank() }?.let {
            (if (it.contains("://")) it else "https://$it").toHttpUrlOrNull()
        }
        val token = device.pushToken
        val platform = device.pushPlatform
        if (!preferences.isPushAllowed || account?.isDhtProxyEnabled != true || base?.isHttps != true ||
            base.username.isNotEmpty() || base.password.isNotEmpty() || base.query != null || base.fragment != null ||
            token == null || token.first.isBlank() || platform.isBlank()) {
            Log.w(TAG, "Push ping $id unavailable: HTTPS proxy and push registration required")
            if (retry == null) reportTest(R.string.push_test_failed)
            return Disposable.disposed()
        }

        val body = PingBody(JSONObject().apply {
            put("key", token.first)
            put("client_id", accountId)
            put("platform", platform)
            if (token.second.isNotEmpty()) put("topic", token.second)
            put("ping_id", id)
        })
        val request = Request.Builder()
            .url(base.newBuilder().addPathSegments("node/pingPush").build())
            .post(body)
            .build()
        val call = client.newCall(request)
        val ping = Ping(id, accountId, retry, call)
        synchronized(pending) { pending[id] = ping }
        scheduleTimeout(ping, PONG_TIMEOUT_MS)
        call.enqueue(object : Callback {
            override fun onResponse(call: Call, response: Response) {
                response.use {
                    Log.d(TAG, "$platform ping $id HTTP ${it.code}")
                    if (!it.isSuccessful) fail(id, R.string.push_test_failed)
                }
            }

            override fun onFailure(call: Call, e: IOException) {
                if (!synchronized(pending) { pending.containsKey(id) }) return
                // Older proxies send the pong without finishing the HTTP response.
                if (body.sent && e is SocketTimeoutException) {
                    Log.w(TAG, "No HTTP acknowledgement for $platform ping $id")
                    return
                }
                Log.w(TAG, "Cannot send $platform ping $id: ${e.javaClass.simpleName}")
                fail(id, R.string.push_test_failed)
            }
        })
        return object : Disposable {
            override fun isDisposed() = synchronized(pending) { id !in pending }
            override fun dispose() {
                synchronized(pending) { pending.remove(id) }?.cancel()
            }
        }
    }

    private fun scheduleTimeout(ping: Ping, delayMs: Long) {
        ping.timer.set(Schedulers.computation().scheduleDirect({
            fail(ping.id, R.string.push_test_timeout)
        }, delayMs, TimeUnit.MILLISECONDS))
    }

    override fun onResume(owner: LifecycleOwner) = reconcileDeadlines(reschedule = true)

    private fun reconcileDeadlines(reschedule: Boolean = false) {
        // Scheduler delays pause in deep sleep; elapsedRealtime does not.
        val now = SystemClock.elapsedRealtime()
        for (ping in synchronized(pending) { pending.values.toList() }) {
            val remaining = ping.deadline - now
            if (remaining <= 0) fail(ping.id, R.string.push_test_timeout)
            else if (reschedule) scheduleTimeout(ping, remaining)
        }
    }

    private fun fail(id: String, reason: Int) {
        val ping = synchronized(pending) { pending.remove(id) } ?: return
        ping.cancel()
        Log.w(TAG, "Push ping $id failed")
        if (ping.retry == null) reportTest(reason)
    }

    fun receive(data: Map<String, String>, allowServiceStart: Boolean) {
        reconcileDeadlines()
        if (data["pong"] != "true") return
        val accountId = data["to"] ?: return
        val now = SystemClock.elapsedRealtime()
        val ping = synchronized(pending) {
            // A legacy pong can wake one pending service for its account, but cannot verify a test.
            val id = data["ping_id"] ?: pending.entries.firstOrNull {
                it.value.accountId == accountId && it.value.retry != null && now < it.value.deadline
            }?.key ?: return
            val candidate = pending[id] ?: return
            if (candidate.accountId != accountId) return
            if (candidate.retry != null && !allowServiceStart) {
                Log.d(TAG, "Keeping service retry for an eligible pong")
                return
            }
            pending.remove(id) ?: return
        }
        ping.cancel()
        // Scheduled timeouts can still be suspended when a push wakes the device.
        if (now >= ping.deadline) {
            Log.w(TAG, "Late pong for ping ${ping.id}")
            if (ping.retry == null) reportTest(R.string.push_test_timeout)
            return
        }
        Log.d(TAG, "Received pong for ping ${ping.id}")
        if (ping.retry == null) {
            reportTest(R.string.push_test_received)
        } else {
            try {
                ping.retry.invoke()
            } catch (e: RuntimeException) {
                Log.w(TAG, "Unable to retry foreground service", e)
            }
        }
    }

    companion object {
        private const val TAG = "PushPings"
        private const val HTTP_TIMEOUT_MS = 5_000L
        private const val HTTP_CALL_TIMEOUT_MS = 10_000L
        private const val PONG_TIMEOUT_MS = 30_000L
    }
}
