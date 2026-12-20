package cx.ring.services

import android.app.Application
import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.ProcessLifecycleOwner
import cx.ring.R
import cx.ring.application.JamiApplication
import cx.ring.service.DRingService
import fi.iki.elonen.NanoHTTPD
import io.reactivex.rxjava3.core.Single
import io.reactivex.rxjava3.plugins.RxJavaPlugins
import io.reactivex.rxjava3.schedulers.Schedulers
import io.reactivex.rxjava3.schedulers.TestScheduler
import net.jami.model.Account
import net.jami.model.Call
import net.jami.model.Conference
import net.jami.model.Contact
import net.jami.model.ContactViewModel
import net.jami.model.Conversation
import net.jami.model.Media
import net.jami.model.Profile
import net.jami.model.Uri
import net.jami.model.interaction.DataTransfer
import net.jami.model.interaction.Interaction.TransferStatus
import net.jami.services.AccountService
import net.jami.services.CallService
import net.jami.services.ContactService
import net.jami.services.DeviceRuntimeService
import net.jami.services.HardwareService
import net.jami.services.LogService
import net.jami.services.NotificationService
import net.jami.services.PreferencesService
import net.jami.utils.Log
import okhttp3.OkHttpClient
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.*
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.util.ReflectionHelpers
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class PushPingsTest {
    private val context = RuntimeEnvironment.getApplication()
    private val clock = TestScheduler()
    private val accounts = mock(AccountService::class.java)
    private val account = mock(Account::class.java)
    private val preferences = mock(PreferencesService::class.java)
    private val device = mock(DeviceRuntimeService::class.java)
    private val hardware = mock(HardwareService::class.java)
    private lateinit var notifications: NotificationServiceImpl
    private lateinit var client: OkHttpClient
    private val requests = LinkedBlockingQueue<JSONObject>()
    private val paths = LinkedBlockingQueue<String>()
    @Volatile private var status = NanoHTTPD.Response.Status.ACCEPTED
    @Volatile private var responseGate: CountDownLatch? = null
    private val proxy = object : NanoHTTPD("127.0.0.1", 0) {
        override fun serve(session: IHTTPSession): Response {
            paths.add(session.uri)
            if (session.uri != "/node/pingPush" || session.method != Method.POST)
                return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "")
            val files = hashMapOf<String, String>()
            session.parseBody(files)
            requests.add(JSONObject(files.getValue("postData")))
            responseGate?.await(10, TimeUnit.SECONDS)
            return newFixedLengthResponse(status, "application/json", "{}").apply {
                if (status == Response.Status.REDIRECT) addHeader("Location", "/redirected")
            }
        }
    }

    @Before
    fun setUp() {
        val certificate = HeldCertificate.Builder().addSubjectAlternativeName("127.0.0.1").build()
        val server = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        val trust = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
        proxy.makeSecure(server.sslContext().serverSocketFactory, null)
        client = OkHttpClient.Builder().sslSocketFactory(trust.sslSocketFactory(), trust.trustManager).build()
        proxy.start()
        RxJavaPlugins.setIoSchedulerHandler { Schedulers.trampoline() }
        RxJavaPlugins.setSingleSchedulerHandler { Schedulers.trampoline() }
        RxJavaPlugins.setComputationSchedulerHandler { clock }
        `when`(account.isDhtProxyEnabled).thenReturn(true)
        `when`(account.dhtProxyUsed).thenReturn("127.0.0.1:${proxy.listeningPort}")
        `when`(accounts.getAccount("account")).thenReturn(account)
        `when`(preferences.isPushAllowed).thenReturn(true)
        `when`(device.pushPlatform).thenReturn("huawei")
        `when`(device.pushToken).thenReturn("test-token" to "")
        notifications = NotificationServiceImpl(
            context, accounts, mock(ContactService::class.java),
            preferences, device, mock(CallService::class.java), hardware, client
        )
    }

    @After
    fun tearDown() {
        responseGate?.countDown()
        client.dispatcher.cancelAll()
        RxJavaPlugins.reset()
        proxy.stop()
    }

    @Test
    fun pingUsesTheActiveProviderAndADistinctIdPerTest() {
        val first = ping()
        assertEquals("huawei", first.getString("platform"))
        assertEquals("account", first.getString("client_id"))
        assertEquals("test-token", first.getString("key"))
        assertNotEquals(first.getString("ping_id"), ping().getString("ping_id"))
    }

    @Test
    fun unifiedPushIncludesTheEndpointTopic() {
        `when`(account.dhtProxyUsed).thenReturn("https://127.0.0.1:${proxy.listeningPort}/")
        `when`(device.pushPlatform).thenReturn("unifiedpush")
        `when`(device.pushToken).thenReturn("https://push.invalid/test" to "public|auth")
        val request = ping()
        assertEquals("unifiedpush", request.getString("platform"))
        assertEquals("public|auth", request.getString("topic"))
    }

    @Test
    fun redirectsCannotResubmitThePing() {
        status = NanoHTTPD.Response.Status.REDIRECT
        ping()
        verify(hardware).pushLogMessage(contains(context.getString(R.string.push_test_failed)))
        assertEquals(listOf("/node/pingPush"), paths.toList())
    }

    @Test
    fun expiryCancelsAnOutstandingHttpCall() {
        responseGate = CountDownLatch(1)
        notifications.testPushNotification("account")
        takeRequest()
        val call = client.dispatcher.runningCalls().single()
        clock.advanceTimeBy(1, TimeUnit.MINUTES)
        assertTrue(call.isCanceled())
        verify(hardware).pushLogMessage(contains(context.getString(R.string.push_test_timeout)))
    }

    @Test
    fun anExplicitHttpProxyNeverReceivesUnifiedPushCredentials() {
        `when`(account.dhtProxyUsed).thenReturn("http://127.0.0.1:${proxy.listeningPort}")
        `when`(device.pushPlatform).thenReturn("unifiedpush")
        `when`(device.pushToken).thenReturn("https://push.invalid/test" to "public|auth")
        notifications.testPushNotification("account")
        assertTrue(requests.isEmpty())
        verify(hardware).pushLogMessage(contains(context.getString(R.string.push_test_failed)))
    }

    @Test
    fun resumingAfterDeepSleepExpiresAnUnansweredPingWithoutAnotherPush() {
        val results = LinkedBlockingQueue<PushPings.Result>()
        val pings = PushPings(accounts, preferences, device, client) { _, result -> results.add(result) }
        awaitHttp { pings.send("account") }
        ShadowSystemClock.simulateDeepSleep(Duration.ofMinutes(1))
        pings.onResume(ProcessLifecycleOwner.get())
        assertEquals(listOf(PushPings.Result.TIMEOUT), results.toList())
        clock.advanceTimeBy(1, TimeUnit.MINUTES)
        assertEquals(1, results.size)
    }

    @Test
    fun onlyTheMatchingPongCanConfirmEachTestOnce() {
        val first = ping().getString("ping_id")
        val second = ping().getString("ping_id")
        val pong = mapOf("to" to "account", "pong" to "true", "ping_id" to second)
        notifications.processPush(pong - "pong")
        notifications.processPush(pong + ("to" to "other"))
        notifications.processPush(pong - "ping_id")
        notifications.processPush(pong + ("ping_id" to "unknown"))
        verify(hardware, never()).pushLogMessage(anyString())
        notifications.processPush(pong)
        notifications.processPush(pong)
        verify(hardware).pushLogMessage(contains(second))
        verify(hardware, never()).pushLogMessage(contains(first))
        notifications.processPush(pong + ("ping_id" to first))
        verify(hardware).pushLogMessage(contains(first))
        verify(hardware, times(2)).pushLogMessage(contains(context.getString(android.R.string.ok)))
    }

    @Test
    @Config(qualifiers = "cs-rCZ")
    fun rejectedAndTimedOutTestsIgnoreLatePongs() {
        val entries = LinkedBlockingQueue<String>()
        doAnswer { entries.add(it.getArgument(0)); null }.`when`(hardware).pushLogMessage(anyString())
        val unanswered = ping().getString("ping_id")
        status = NanoHTTPD.Response.Status.SERVICE_UNAVAILABLE
        val rejected = ping().getString("ping_id")
        val failure = entries.remove()
        assertTrue(failure.contains(context.getString(R.string.push_test_failed)))
        assertFalse(failure.contains(context.getString(R.string.message_failed)))
        assertTrue(failure.contains(rejected))
        clock.advanceTimeBy(1, TimeUnit.MINUTES)
        val timeout = entries.remove()
        assertTrue(timeout.contains(context.getString(R.string.push_test_timeout)))
        assertTrue(timeout.contains(unanswered))
        for (line in listOf(failure, timeout)) {
            Instant.parse(line.substringAfter('[').substringBefore(']'))
            assertFalse(line.contains("test-token"))
            assertFalse(line.contains("account"))
        }
        for (id in listOf(unanswered, rejected))
            notifications.processPush(mapOf("to" to "account", "pong" to "true", "ping_id" to id))
        assertTrue(entries.isEmpty())
    }

    @Test
    fun aPongThatWakesTheDeviceAfterTheDeadlineIsNotASuccess() {
        val id = ping().getString("ping_id")
        ShadowSystemClock.simulateDeepSleep(Duration.ofMinutes(1))
        notifications.processPush(mapOf("to" to "account", "pong" to "true", "ping_id" to id))
        clock.advanceTimeBy(1, TimeUnit.MINUTES)
        verify(hardware).pushLogMessage(contains(context.getString(R.string.push_test_timeout)))
        verify(hardware, never()).pushLogMessage(contains(context.getString(android.R.string.ok)))
    }

    @Test
    fun legacyPongsOnlyRetryServicesForTheirOwnAccount() {
        val results = LinkedBlockingQueue<PushPings.Result>()
        val pings = PushPings(accounts, preferences, device, client) { _, result -> results.add(result) }
        var retries = 0
        awaitHttp { pings.send("account") }
        awaitHttp { pings.send("account") { retries++ } }
        val legacy = mapOf("to" to "account", "pong" to "true")
        pings.receive(legacy + ("to" to "other"), true)
        pings.receive(legacy + ("ping_id" to "unknown"), true)
        assertEquals(0, retries)
        pings.receive(legacy, true)
        pings.receive(legacy, true)
        assertEquals(1, retries)
        assertTrue(results.isEmpty())
    }

    @Test
    fun expiredRetriesCannotConsumeALegacyPongAfterSleep() {
        val pings = PushPings(accounts, preferences, device, client) { _, _ -> fail("Unexpected test result") }
        var retries = 0
        awaitHttp { pings.send("account") { fail("Expired service retry") } }
        ShadowSystemClock.simulateDeepSleep(Duration.ofMinutes(1))
        awaitHttp { pings.send("account") { retries++ } }
        pings.receive(mapOf("to" to "account", "pong" to "true"), true)
        assertEquals(1, retries)
    }

    private inner class Transfers : ContextWrapper(context) {
        var allowed = false
        val started = mutableListOf<Int>()
        val callStarts = mutableListOf<Intent>()
        val calls = mock(CallService::class.java)
        val contacts = mock(ContactService::class.java)
        val author = mock(ContactViewModel::class.java)
        val conversation = Conversation("account", Uri(Uri.SWARM_SCHEME, "test"), Conversation.Mode.OneToOne)
        val service = NotificationServiceImpl(
            this, accounts, contacts, preferences, device, calls, hardware, client
        )

        init {
            `when`(contacts.getLoadedContact("account", "author")).thenReturn(Single.just(author))
            `when`(contacts.getLoadedConversation(conversation)).thenReturn(Single.error(IllegalStateException("No avatar")))
        }

        override fun startForegroundService(service: Intent): ComponentName? {
            if (!allowed) throw ForegroundServiceStartNotAllowedException("Background")
            started.add(service.getIntExtra(NotificationService.KEY_NOTIFICATION_ID, -1))
            if (service.hasExtra(NotificationService.KEY_CALL_ID)) callStarts.add(service)
            return service.component
        }

        fun show(file: String = "file", progress: Long = 50) {
            val transfer = DataTransfer(file, "account", "author", "file.txt", false, 0, 100, progress)
            transfer.transferStatus = TransferStatus.TRANSFER_ONGOING
            service.showFileTransferNotification(conversation, transfer)
        }

        fun stop() = service.removeTransferNotification("account", conversation.uri, "file")

        fun call(id: String, incoming: Boolean = false): Call {
            Log.injectLogService(mock(LogService::class.java))
            val peer = Contact(Uri.fromId("a".repeat(40)))
            `when`(account.getByUri(conversation.uri)).thenReturn(conversation)
            `when`(contacts.getLoadedContact("account", peer))
                .thenReturn(Single.just(ContactViewModel(peer, Profile("Caller", null))))
            return Call("account", id, peer.uri, incoming, conversation.uri).apply {
                contact = peer
                setMediaList(listOf(Media(Media.MediaType.MEDIA_TYPE_AUDIO, "audio")))
                setCallState(if (incoming) Call.CallStatus.RINGING else Call.CallStatus.CURRENT)
                if (incoming) `when`(calls.requestIncomingCall(this)).thenReturn(CallService.CALL_ALLOWED)
                else setSystemConnection(CallService.CALL_ALLOWED_VAL)
            }
        }

        fun pong(id: String? = null) {
            allowed = true
            val data = mutableMapOf("to" to "account", "pong" to "true")
            if (id != null) data["ping_id"] = id
            service.processPush(data)
        }
    }

    @Test
    fun aPongCannotRestartAStoppedTransfer() {
        val transfers = Transfers()
        awaitHttp { transfers.show() }
        transfers.stop()
        transfers.pong(takeRequest().getString("ping_id"))
        assertTrue(transfers.started.isEmpty())
    }

    @Test
    fun stopInvalidatesAQueuedNotificationBeforeLookup() {
        val io = TestScheduler()
        RxJavaPlugins.setIoSchedulerHandler { io }
        val transfers = Transfers()
        transfers.allowed = true
        transfers.show()
        transfers.stop()
        io.triggerActions()
        assertTrue(transfers.started.isEmpty())
    }

    @Test
    fun stopDuringContactLookupCannotRestartTheTransfer() {
        val transfers = Transfers()
        transfers.allowed = true
        `when`(transfers.contacts.getLoadedContact("account", "author")).thenReturn(Single.fromCallable {
            transfers.stop()
            transfers.author
        })
        transfers.show()
        assertTrue(transfers.started.isEmpty())
    }

    @Test
    fun slowPongStartsTheTransferWithItsLatestProgress() {
        val transfers = Transfers()
        awaitHttp { transfers.show() }
        val id = takeRequest().getString("ping_id")
        transfers.show(progress = 75)
        transfers.pong(id)
        assertEquals(1, transfers.started.size)
        val notification = transfers.service.getDataTransferNotification(transfers.started.single())
        assertEquals(75, notification?.extras?.getInt(Notification.EXTRA_PROGRESS))
        assertTrue(requests.isEmpty())
    }

    @Test
    fun stoppedTransferCannotConsumeAnotherTransfersLegacyPong() {
        val transfers = Transfers()
        awaitHttp { transfers.show() }
        transfers.stop()
        awaitHttp { transfers.show("other") }
        transfers.pong()
        assertEquals(1, transfers.started.size)
    }

    @Test
    fun endedCallCannotConsumeATransfersLegacyPong() {
        val transfers = Transfers()
        val call = transfers.call("outgoing")
        val conference = Conference(call)
        awaitHttp { transfers.service.handleCallNotification(conference, false).test().assertComplete() }
        call.setCallState(Call.CallStatus.OVER)
        transfers.service.handleCallNotification(conference, true).test().assertComplete()
        awaitHttp { transfers.show() }
        transfers.pong()
        assertEquals(1, transfers.started.size)
    }

    @Test
    fun aLateCallRetryCannotCoverANewerIncomingCall() {
        val transfers = Transfers()
        val ongoing = Conference(transfers.call("ongoing"))
        awaitHttp { transfers.service.handleCallNotification(ongoing, false).test().assertComplete() }
        val id = takeRequest().getString("ping_id")
        transfers.allowed = true
        val incoming = Conference(transfers.call("waiting", incoming = true))
        transfers.service.handleCallNotification(incoming, false).test().assertComplete()
        assertEquals(1, transfers.started.size)
        transfers.pong(id)
        assertEquals(1, transfers.started.size)
    }

    @Test
    fun endingTheActiveCallKeepsTheWaitingCallsActionsAndDropsScreenShare() {
        val transfers = Transfers()
        transfers.allowed = true
        val active = transfers.call("active")
        val waiting = transfers.call("waiting", incoming = true)
        transfers.service.handleCallNotification(Conference(active), false, true).test().assertComplete()
        transfers.service.handleCallNotification(Conference(waiting), false).test().assertComplete()
        transfers.callStarts.clear()

        active.setCallState(Call.CallStatus.OVER)
        transfers.service.handleCallNotification(Conference(active), true, true).test().assertComplete()
        assertEquals(1, transfers.callStarts.size)
        val start = transfers.callStarts.single()
        assertEquals("waiting", start.getStringExtra(NotificationService.KEY_CALL_ID))
        assertFalse(start.getBooleanExtra(NotificationService.KEY_SCREENSHARE, false))
        val id = start.getIntExtra(NotificationService.KEY_NOTIFICATION_ID, -1)
        val notification = transfers.service.showCallNotification(id) as Notification
        val actions = notification.actions.associate {
            val intent = shadowOf(it.actionIntent).savedIntent
            intent.action to intent.getStringExtra(NotificationService.KEY_CALL_ID)
        }
        assertEquals("waiting", actions[DRingService.ACTION_CALL_ACCEPT])
        assertEquals("waiting", actions[DRingService.ACTION_CALL_REFUSE])
    }

    @Test
    fun stopBeforeAnyStartDoesNotLeaveAnIdleTransferService() {
        val service = spy(Robolectric.buildService(DataTransferService::class.java).get())
        val app = mock(JamiApplication::class.java)
        doReturn(app).`when`(service).applicationContext
        doReturn(true).`when`(app).bootstrapDaemon(false)
        service.mNotificationService = notifications
        ReflectionHelpers.setField(service, "notificationManager", NotificationManagerCompat.from(context))
        val intent = Intent(DataTransferService.ACTION_STOP).putExtra(NotificationService.KEY_NOTIFICATION_ID, 81)
        service.onStartCommand(intent, 0, 1)
        assertTrue(shadowOf(service).isStoppedBySelf)
    }

    @Test
    fun queuedStartCanReadItsNotificationUntilTheStopIsHandled() {
        val transfers = Transfers()
        transfers.allowed = true
        transfers.show()
        val id = transfers.started.single()
        transfers.stop()
        assertNotNull(transfers.service.getDataTransferNotification(id))
        transfers.service.cancelFileNotification(id)
        assertNull(transfers.service.getDataTransferNotification(id))
    }

    @Test
    fun downgradedPongsLeaveTheRetryForAHighPriorityDelivery() {
        val pings = PushPings(accounts, preferences, device, client) { _, _ -> fail("Unexpected test result") }
        var retries = 0
        awaitHttp { pings.send("account") { retries++ } }
        val id = takeRequest().getString("ping_id")
        val legacy = mapOf("to" to "account", "pong" to "true")
        pings.receive(legacy, false)
        pings.receive(legacy + ("ping_id" to id), false)
        assertEquals(0, retries)
        pings.receive(legacy, true)
        assertEquals(1, retries)
    }

    private fun ping(): JSONObject {
        awaitHttp { notifications.testPushNotification("account") }
        return takeRequest()
    }

    private fun awaitHttp(send: () -> Unit) {
        val done = CountDownLatch(1)
        client.dispatcher.idleCallback = Runnable { done.countDown() }
        try {
            send()
            assertTrue(done.await(5, TimeUnit.SECONDS))
        } finally {
            client.dispatcher.idleCallback = null
        }
    }

    private fun takeRequest() = checkNotNull(requests.poll(5, TimeUnit.SECONDS))
}
