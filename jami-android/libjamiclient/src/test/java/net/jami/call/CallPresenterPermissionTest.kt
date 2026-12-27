package net.jami.call

import io.reactivex.rxjava3.core.Completable
import io.reactivex.rxjava3.core.Observable
import io.reactivex.rxjava3.schedulers.TestScheduler
import io.reactivex.rxjava3.subjects.BehaviorSubject
import net.jami.model.Call
import net.jami.model.Call.CallStatus
import net.jami.model.Conference
import net.jami.model.Media
import net.jami.model.Uri
import net.jami.services.AccountService
import net.jami.services.CallService
import net.jami.services.ContactService
import net.jami.services.ConversationFacade
import net.jami.services.DeviceRuntimeService
import net.jami.services.HardwareService
import net.jami.services.LogService
import net.jami.services.NotificationService
import net.jami.utils.Log
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockingDetails
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`

/** Incoming video call received before the camera permission was granted. */
class CallPresenterPermissionTest {
    private val hardware = mock(HardwareService::class.java)
    private val calls = mock(CallService::class.java)
    private val view = mock(CallView::class.java)
    private val call = Call("account", "leg", Uri.fromId("peer"), true)
    private val conference = Conference(call)
    private val updates = BehaviorSubject.createDefault(conference)
    private val uiScheduler = TestScheduler()
    private lateinit var presenter: CallPresenter

    @Before
    fun setUp() {
        Log.injectLogService(mock(LogService::class.java))
        `when`(hardware.getCameraEvents()).thenReturn(Observable.never())
        `when`(hardware.isVideoAvailable).thenReturn(true)
        `when`(hardware.initVideo(false)).thenReturn(Completable.complete())
        `when`(hardware.changeCamera(true)).thenReturn("1")
        `when`(calls.getConfUpdates("leg")).thenReturn(updates)
        // The daemon reports no video source: no camera was registered when the call arrived.
        call.setMediaList(listOf(Media.DEFAULT_AUDIO, Media.DEFAULT_VIDEO))
        call.setCallState(CallStatus.RINGING)
        presenter = CallPresenter(
            mock(AccountService::class.java),
            mock(ContactService::class.java),
            hardware,
            calls,
            mock(DeviceRuntimeService::class.java),
            mock(ConversationFacade::class.java),
            mock(NotificationService::class.java),
            uiScheduler
        )
        presenter.bindView(view)
        presenter.initIncomingCall("leg", true)
        uiScheduler.triggerActions()
    }

    @Test
    fun answersWithCameraGrantedWhileRinging() {
        presenter.cameraPermissionChanged(true)

        presenter.acceptCall(true)

        verify(calls).accept("account", "leg", true, "camera://1")
    }

    @Test
    fun establishedCallKeepsMediaNegotiatedInAnswer() {
        presenter.cameraPermissionChanged(true)
        presenter.acceptCall(true)

        call.setCallState(CallStatus.CURRENT)
        updates.onNext(conference)
        uiScheduler.triggerActions()

        val mediaChanges = mockingDetails(calls).invocations
            .filter { it.method.name == "replaceVideoMedia" }
            .map { it.arguments.toList() }
        assertEquals(emptyList<List<Any>>(), mediaChanges)
    }

    @Test
    fun cameraGrantedAfterAutoAnswerIsAddedToEstablishedCall() {
        call.setCallState(CallStatus.CURRENT)
        updates.onNext(conference)
        uiScheduler.triggerActions()

        presenter.cameraPermissionChanged(true)
        presenter.acceptCall(true)

        verify(calls).replaceVideoMedia(conference, "camera://1", false)
    }
}
