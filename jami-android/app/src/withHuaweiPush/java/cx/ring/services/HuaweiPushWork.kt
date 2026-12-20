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

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.util.LruCache
import cx.ring.application.JamiApplicationHuawei
import cx.ring.service.PushForegroundService
import io.reactivex.rxjava3.android.schedulers.AndroidSchedulers
import io.reactivex.rxjava3.core.Observable
import io.reactivex.rxjava3.disposables.Disposable
import io.reactivex.rxjava3.subjects.BehaviorSubject
import java.util.concurrent.FutureTask

internal class HuaweiPushWork(private val app: JamiApplicationHuawei) {
    enum class Kind(val timeoutMs: Long) { CALL(60_000), MESSAGE(30_000), INVITE(30_000), SYNC(30_000) }
    data class Value(val kind: Kind, val id: String?)

    private class Delivery(
        val account: String?,
        val values: MutableList<Value>,
        val receivedAt: Long,
        val lock: PowerManager.WakeLock?
    ) {
        var serviceRequested = false
    }

    private val main = Handler(Looper.getMainLooper())
    private val pending = mutableListOf<Delivery>()
    private val busy = BehaviorSubject.createDefault(false)
    val active: Observable<Boolean> = busy.hide()
    private var handoff: Disposable? = null
    private var events: Disposable? = null
    private val expiry = Runnable { reconcile() }
    private val seenCalls = LruCache<String, Unit>(256)
    private val seenMessages = LruCache<String, Unit>(2048)
    private val Value.cache get() = if (kind == Kind.CALL) seenCalls else seenMessages

    fun track(
        context: Context, account: String?, values: List<Value>, receivedAt: Long, lock: PowerManager.WakeLock?
    ): Disposable {
        // Register before dispatching to the daemon, even when HMS calls us on a worker.
        if (Looper.myLooper() != main.looper) {
            val registration = FutureTask { track(context, account, values, receivedAt, lock) }
            check(main.post(registration))
            return registration.get()
        }
        reconcile()
        val fresh = values.filterTo(mutableListOf()) { value ->
            value.id == null || (value.cache[value.id] == null && pending.none { value in it.values })
        }
        val delivery = Delivery(account, fresh, receivedAt, lock)
        if (fresh.isEmpty()) {
            lock?.releaseIfHeld()
        } else {
            if (events == null) observeDeliveries()
            pending.add(delivery)
            reconcile()
        }
        if (pending.any { !it.serviceRequested } && handoff?.isDisposed != false) {
            handoff = app.whenBackgrounded().subscribe { protect(context) }
        }
        return Disposable.fromAction {
            main.post {
                delivery.values.clear()
                reconcile()
            }
        }
    }

    private fun protect(context: Context) {
        reconcile()
        if (pending.none { !it.serviceRequested }) return
        try {
            if (context.startForegroundService(Intent(context, PushForegroundService::class.java)) == null) {
                Log.w(TAG, "Push foreground service unavailable")
                return
            }
            pending.forEach { it.serviceRequested = true }
        } catch (e: IllegalStateException) {
            Log.w(TAG, "Push foreground service start not allowed", e)
        } catch (e: SecurityException) {
            Log.w(TAG, "Push foreground service permission denied", e)
        }
    }

    private fun observeDeliveries() {
        // The daemon does not expose the DHT value ID in its delivery callbacks. Consume
        // one matching value, not all concurrent work. Sync-only pushes use the safety cap.
        events = Observable.merge(
            app.mCallService.callsUpdates.filter { it.isIncoming && it.isRinging }
                .distinct { it.account to it.id }.map { it.account to Kind.CALL },
            app.mAccountService.incomingSwarmInteractions.map { it.account.orEmpty() to Kind.MESSAGE },
            app.mAccountService.incomingRequests.map { it.accountId to Kind.INVITE }
        ).observeOn(AndroidSchedulers.mainThread()).subscribe({ (account, kind) ->
            val now = SystemClock.elapsedRealtime()
            for (delivery in pending) {
                if (delivery.account != account || now - delivery.receivedAt >= kind.timeoutMs) continue
                val index = delivery.values.indexOfFirst { it.kind == kind }
                if (index >= 0) {
                    // Pending IDs already suppress concurrent duplicates. A timeout must
                    // leave the same ID eligible for a new protected delivery.
                    val value = delivery.values.removeAt(index)
                    if (delivery.serviceRequested) value.id?.let { value.cache.put(it, Unit) }
                    break
                }
            }
            reconcile()
        }, { Log.e(TAG, "Unable to observe push delivery", it) })
    }

    private fun reconcile() {
        main.removeCallbacks(expiry)
        val now = SystemClock.elapsedRealtime()
        var next = Long.MAX_VALUE
        pending.removeAll { delivery ->
            delivery.values.removeAll { value ->
                val remaining = delivery.receivedAt + value.kind.timeoutMs - now
                if (remaining > 0) next = minOf(next, remaining)
                remaining <= 0
            }
            if (delivery.values.isEmpty()) delivery.lock?.releaseIfHeld()
            delivery.values.isEmpty()
        }
        if (pending.isEmpty()) {
            handoff?.dispose()
            handoff = null
            events?.dispose()
            events = null
        } else {
            main.postDelayed(expiry, next)
        }
        if (busy.value != pending.isNotEmpty()) busy.onNext(pending.isNotEmpty())
    }

    companion object {
        private const val TAG = "HuaweiPushWork"
    }
}

internal fun PowerManager.WakeLock.releaseIfHeld() {
    try {
        if (isHeld) release()
    } catch (e: RuntimeException) {
        Log.w("HuaweiPushWork", "Can't release wake lock", e)
    }
}
