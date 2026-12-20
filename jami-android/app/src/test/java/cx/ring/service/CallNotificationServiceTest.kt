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
package cx.ring.service

import android.Manifest
import android.app.Activity
import android.app.Application
import android.app.Notification
import android.content.Intent
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
import android.os.Looper
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.startup.InitializationProvider
import cx.ring.application.JamiApplication
import cx.ring.services.NotificationServiceImpl
import io.reactivex.rxjava3.core.Single
import io.reactivex.rxjava3.plugins.RxJavaPlugins
import io.reactivex.rxjava3.schedulers.Schedulers
import io.reactivex.rxjava3.subjects.SingleSubject
import net.jami.model.Account
import net.jami.model.Call
import net.jami.model.Conference
import net.jami.model.Contact
import net.jami.model.ContactViewModel
import net.jami.model.Conversation
import net.jami.model.Media
import net.jami.model.Profile
import net.jami.model.Uri
import net.jami.services.AccountService
import net.jami.services.CallService
import net.jami.services.ContactService
import net.jami.services.DeviceRuntimeService
import net.jami.services.HardwareService
import net.jami.services.LogService
import net.jami.services.NotificationService
import net.jami.services.PreferencesService
import net.jami.utils.Log
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.*
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [37])
class CallNotificationServiceTest {
    private val context = RuntimeEnvironment.getApplication()
    private val calls = mock(CallService::class.java)
    private val contacts = mock(ContactService::class.java)
    private val contact = Contact(Uri.fromId("a".repeat(40)))
    private val conversation = Conversation("account", Uri(Uri.SWARM_SCHEME, "test"), Conversation.Mode.OneToOne)
    private val service = spy(Robolectric.buildService(CallNotificationService::class.java).get())
    private val phone = FOREGROUND_SERVICE_TYPE_PHONE_CALL
    private val voice = phone or FOREGROUND_SERVICE_TYPE_MICROPHONE
    private val owner = object : LifecycleOwner {
        override val lifecycle = LifecycleRegistry(this)
    }

    @Before
    fun setUp() {
        RxJavaPlugins.setIoSchedulerHandler { Schedulers.trampoline() }
        Log.injectLogService(mock(LogService::class.java))
        shadowOf(context).grantPermissions(
            Manifest.permission.FOREGROUND_SERVICE_PHONE_CALL, Manifest.permission.FOREGROUND_SERVICE_MICROPHONE,
            Manifest.permission.RECORD_AUDIO, Manifest.permission.FOREGROUND_SERVICE_CAMERA,
            Manifest.permission.CAMERA, Manifest.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION
        )
        val app = mock(JamiApplication::class.java)
        doReturn(app).`when`(service).applicationContext
        doReturn(true).`when`(app).bootstrapDaemon(false)
        val accounts = mock(AccountService::class.java)
        val account = mock(Account::class.java)
        `when`(accounts.getAccount("account")).thenReturn(account)
        `when`(account.getByUri(conversation.uri)).thenReturn(conversation)
        `when`(contacts.getLoadedContact("account", contact))
            .thenReturn(Single.just(ContactViewModel(contact, Profile("Caller", null))))
        service.mNotificationService = NotificationServiceImpl(
            context, accounts, contacts, mock(PreferencesService::class.java),
            mock(DeviceRuntimeService::class.java), calls, mock(HardwareService::class.java)
        )
    }

    @After
    fun tearDown() {
        owner.lifecycle.removeObserver(service)
        RxJavaPlugins.reset()
    }

    private fun becomeVisible() {
        owner.lifecycle.addObserver(service)
        owner.lifecycle.currentState = Lifecycle.State.RESUMED
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun call(id: String, incoming: Boolean = true) =
        Call("account", id, contact.uri, incoming, conversation.uri).apply {
            contact = this@CallNotificationServiceTest.contact
            setMediaList(listOf(Media(Media.MediaType.MEDIA_TYPE_AUDIO, "audio")))
            if (incoming) `when`(calls.requestIncomingCall(this)).thenReturn(CallService.CALL_ALLOWED)
            else setSystemConnection(CallService.CALL_ALLOWED_VAL)
        }

    private fun notify(call: Call, state: Call.CallStatus, share: Boolean = false): Int {
        call.setCallState(state)
        service.mNotificationService.handleCallNotification(Conference(call), state.isOver, share)
            .test().assertComplete().assertNoErrors()
        val start = shadowOf(context).nextStartedService
        assertEquals(CallNotificationService.ACTION_START, start?.action)
        service.onStartCommand(start, 0, 1)
        return service.foregroundServiceType
    }

    @Test
    fun incomingCallOnlyGetsMicrophoneAfterAnswer() {
        val call = call("incoming")
        assertEquals(phone, notify(call, Call.CallStatus.RINGING))
        assertEquals(voice, notify(call, Call.CallStatus.CURRENT))
        assertEquals(voice, notify(call, Call.CallStatus.CURRENT))
        assertEquals(voice or FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION, notify(call, Call.CallStatus.CURRENT, true))
    }

    @Test
    fun microphoneFollowsTheOutgoingCallWhileAnotherCallRings() {
        val outgoing = call("outgoing", incoming = false)
        assertEquals(voice, notify(outgoing, Call.CallStatus.RINGING))
        assertEquals(voice, notify(outgoing, Call.CallStatus.CURRENT))
        assertEquals(voice, notify(call("waiting"), Call.CallStatus.RINGING))
        assertEquals(phone, notify(outgoing, Call.CallStatus.OVER))
    }

    @Test
    fun deniedAudioPermissionKeepsPhoneCallOnly() {
        shadowOf(context).denyPermissions(Manifest.permission.RECORD_AUDIO)
        assertEquals(phone, notify(call("incoming"), Call.CallStatus.CURRENT))
    }

    @Test
    fun permissionGrantWhileVisiblePromotesWithoutLosingScreenShare() {
        becomeVisible()
        shadowOf(context).denyPermissions(Manifest.permission.RECORD_AUDIO)
        assertEquals(phone or FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION, notify(call("active"), Call.CallStatus.CURRENT, true))
        shadowOf(Looper.getMainLooper()).idleFor(5, TimeUnit.SECONDS)
        shadowOf(context).grantPermissions(Manifest.permission.RECORD_AUDIO)
        service.mNotificationService.onMicrophonePermissionGranted()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(voice or FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION, service.foregroundServiceType)
    }

    @Test
    fun scheduledPromotionWaitsIfTheActivityStops() {
        becomeVisible()
        doThrow(SecurityException("Not eligible yet")).doThrow(IllegalStateException("Start denied")).doCallRealMethod()
            .`when`(service).startForeground(eq(NotificationServiceImpl.NOTIF_CALL_ID), any(Notification::class.java), eq(voice))
        assertEquals(phone, notify(call("active"), Call.CallStatus.CURRENT))
        shadowOf(Looper.getMainLooper()).idle()
        owner.lifecycle.currentState = Lifecycle.State.CREATED
        shadowOf(Looper.getMainLooper()).idleFor(3, TimeUnit.SECONDS)
        assertEquals(phone, service.foregroundServiceType)
        owner.lifecycle.currentState = Lifecycle.State.RESUMED
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(voice, service.foregroundServiceType)
    }

    @Test
    fun rejectedMicrophonePromotionFallsBackAndRetriesWhenVisible() {
        doThrow(SecurityException("While-in-use access denied")).doCallRealMethod()
            .`when`(service).startForeground(eq(NotificationServiceImpl.NOTIF_CALL_ID), any(Notification::class.java), eq(voice))
        assertEquals(phone, notify(call("incoming"), Call.CallStatus.CURRENT))
        becomeVisible()
        assertEquals(voice, service.foregroundServiceType)
    }

    @Test
    fun delayedPromotionUsesTheAnsweredCallEvenIfItsStartIsStillQueued() {
        val outgoing = call("outgoing", incoming = false)
        shadowOf(context).denyPermissions(Manifest.permission.RECORD_AUDIO)
        assertEquals(phone, notify(outgoing, Call.CallStatus.RINGING))
        outgoing.setCallState(Call.CallStatus.CURRENT)
        service.mNotificationService.handleCallNotification(Conference(outgoing), false).test().assertComplete()
        shadowOf(context).grantPermissions(Manifest.permission.RECORD_AUDIO)
        becomeVisible()
        assertEquals(voice, service.foregroundServiceType)
        assertEquals(0, shadowOf(service).lastForegroundNotification.flags and Notification.FLAG_INSISTENT)
    }

    @Test
    fun pendingContactLookupDoesNotDropTheActiveMicrophone() {
        val active = call("active").apply { setCallState(Call.CallStatus.CURRENT) }
        service.mNotificationService.handleCallNotification(Conference(active), false).test().assertComplete()
        val start = shadowOf(context).nextStartedService
        `when`(contacts.getLoadedContact("account", contact)).thenReturn(Single.never())
        val waiting = call("waiting").apply { setCallState(Call.CallStatus.RINGING) }
        val pending = service.mNotificationService.handleCallNotification(Conference(waiting), false).test()
        pending.assertNotComplete()
        service.onStartCommand(start, 0, 1)
        pending.dispose()
        assertEquals(voice, service.foregroundServiceType)
    }

    @Test
    fun rejectedPromotionRetriesWithoutLeavingTheVisibleActivity() {
        Robolectric.setupContentProvider(InitializationProvider::class.java)
        val lifecycle = ProcessLifecycleOwner.get().lifecycle
        lifecycle.addObserver(service)
        try {
            Robolectric.buildActivity(Activity::class.java).setup().use {
                assertEquals(Lifecycle.State.RESUMED, lifecycle.currentState)
                doThrow(SecurityException("Not eligible yet")).doThrow(IllegalStateException("Start denied")).doCallRealMethod()
                    .`when`(service).startForeground(eq(NotificationServiceImpl.NOTIF_CALL_ID), any(Notification::class.java), eq(voice))
                assertEquals(phone, notify(call("incoming"), Call.CallStatus.CURRENT))
                shadowOf(Looper.getMainLooper()).idleFor(3, TimeUnit.SECONDS)
                assertEquals(voice, service.foregroundServiceType)
            }
        } finally {
            lifecycle.removeObserver(service)
        }
    }

    @Test
    fun promotionSurvivesVisibilityDuringAContactLookupAndAQueuedStart() {
        doThrow(SecurityException("Not visible")).doCallRealMethod()
            .`when`(service).startForeground(eq(NotificationServiceImpl.NOTIF_CALL_ID), any(Notification::class.java), eq(voice))
        val active = call("incoming")
        assertEquals(phone, notify(active, Call.CallStatus.CURRENT))
        val lookup = SingleSubject.create<ContactViewModel>()
        `when`(contacts.getLoadedContact("account", contact)).thenReturn(lookup)
        val update = service.mNotificationService.handleCallNotification(Conference(active), false).test()
        update.assertNotComplete()
        becomeVisible()
        shadowOf(Looper.getMainLooper()).idleFor(5, TimeUnit.SECONDS)
        assertEquals(phone, service.foregroundServiceType)
        lookup.onSuccess(ContactViewModel(contact, Profile("Updated", null)))
        update.assertComplete()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(voice, service.foregroundServiceType)
    }

    @Test
    fun missingNotificationCancelsDeferredPromotionBeforeDestroy() {
        shadowOf(context).denyPermissions(Manifest.permission.RECORD_AUDIO)
        assertEquals(phone, notify(call("incoming"), Call.CallStatus.CURRENT))
        service.onStartCommand(Intent(CallNotificationService.ACTION_START)
            .putExtra(NotificationService.KEY_NOTIFICATION_ID, -1), 0, 2)
        shadowOf(context).grantPermissions(Manifest.permission.RECORD_AUDIO)
        becomeVisible()
        shadowOf(Looper.getMainLooper()).idleFor(3, TimeUnit.SECONDS)
        verify(service, never()).startForeground(anyInt(), any(Notification::class.java), eq(voice))
    }

    @Test
    @Config(sdk = [36])
    fun android16KeepsItsExistingMediaTypes() {
        assertEquals(voice or FOREGROUND_SERVICE_TYPE_CAMERA, notify(call("incoming"), Call.CallStatus.CURRENT))
    }
}
