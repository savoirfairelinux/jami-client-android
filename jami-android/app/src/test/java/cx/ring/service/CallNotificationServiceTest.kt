package cx.ring.service

import android.Manifest
import android.app.Application
import android.app.Notification
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
import androidx.lifecycle.ProcessLifecycleOwner
import cx.ring.application.JamiApplication
import cx.ring.services.NotificationServiceImpl
import io.reactivex.rxjava3.core.Single
import io.reactivex.rxjava3.plugins.RxJavaPlugins
import io.reactivex.rxjava3.schedulers.Schedulers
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

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [37])
class CallNotificationServiceTest {
    private val context = RuntimeEnvironment.getApplication()
    private val calls = mock(CallService::class.java)
    private val contact = Contact(Uri.fromId("a".repeat(40)))
    private val conversation = Conversation("account", Uri(Uri.SWARM_SCHEME, "test"), Conversation.Mode.OneToOne)
    private val service = spy(Robolectric.buildService(CallNotificationService::class.java).get())
    private val phone = FOREGROUND_SERVICE_TYPE_PHONE_CALL
    private val voice = phone or FOREGROUND_SERVICE_TYPE_MICROPHONE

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
        val contacts = mock(ContactService::class.java)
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
        RxJavaPlugins.reset()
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
    fun rejectedMicrophonePromotionFallsBackAndRetriesWhenVisible() {
        doThrow(SecurityException("While-in-use access denied")).doCallRealMethod()
            .`when`(service).startForeground(eq(NotificationServiceImpl.NOTIF_CALL_ID), any(Notification::class.java), eq(voice))
        assertEquals(phone, notify(call("incoming"), Call.CallStatus.CURRENT))
        service.onStart(ProcessLifecycleOwner.get())
        assertEquals(voice, service.foregroundServiceType)
    }

    @Test
    @Config(sdk = [36])
    fun android16KeepsItsExistingMediaTypes() {
        assertEquals(voice or FOREGROUND_SERVICE_TYPE_CAMERA, notify(call("incoming"), Call.CallStatus.CURRENT))
    }
}
